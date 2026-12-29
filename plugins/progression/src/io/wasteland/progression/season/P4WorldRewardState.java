package io.wasteland.progression.season;
import com.google.gson.Gson;
import java.util.*;
import java.nio.charset.StandardCharsets;
import static io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import static io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;

/** P4 receipts extend the existing season ledger. No second player ledger, no legacy receipt repricing. */
public final class P4WorldRewardState {
    private static final Gson JSON=new Gson();
    private static final String PREFIX="p4w.";
    private P4WorldRewardState(){}
    public record Claim(int chapter, UUID player,String kind,String receiptId,ReceiptStatus status,String locked,
                 P4WorldRewardPolicy.PlayerPlan playerPlan) {
        public Map<String,Integer> items(){return kind.equals("auto")?playerPlan.automatic():selected().map(P4WorldRewardPolicy.Choice::items).orElse(Map.of());}
        public Map<String,Integer> coupons(){return kind.equals("auto")?playerPlan.coupons():Map.of();}
        public List<P4WorldRewardPolicy.Choice> options(){return kind.equals("rank")?playerPlan.rankChoices():kind.equals("tier")?playerPlan.tierChoices():List.of();}
        public Optional<P4WorldRewardPolicy.Choice> selected(){return options().stream().filter(x->x.id().equals(locked)).findFirst();}
    }
    static boolean active(Map<String,String> kv){return kv.containsKey(PREFIX+"policy.sha");}
    private record Cached(String encoded,P4WorldRewardPolicy policy){}
    private static final Map<String,Cached> CACHE=new LinkedHashMap<>();
    private static synchronized P4WorldRewardPolicy storedPolicy(String encoded,String sha){
        if(encoded==null||sha==null||!sha.matches("[a-f0-9]{64}"))throw new IllegalStateException("missing P4 policy");
        var old=CACHE.get(sha);if(old!=null&&old.encoded().equals(encoded))return old.policy();
        var p=P4WorldRewardPolicy.parse(Base64.getDecoder().decode(encoded),sha);
        if(CACHE.size()>=8)CACHE.remove(CACHE.keySet().iterator().next());CACHE.put(sha,new Cached(encoded,p));return p;
    }
    static P4WorldRewardPolicy policy(Map<String,String> kv) {
        if(!active(kv))throw new IllegalStateException("P4 policy not active");
        return storedPolicy(kv.get(PREFIX+"policy.bytes"),kv.get(PREFIX+"policy.sha"));
    }
    private static final String REV=PREFIX+"revision.";
    private static final String CURRENT=PREFIX+"pendingRevision.sha";
    private static String revisionKey(String hash,String key){return REV+hash+"."+key;}
    private static String bindingKey(int ch){return cp(ch)+"policy.sha";}
    private static int chapterStateMax(Map<String,String> kv){int last=0;for(int ch=1;ch<=16;ch++)if(kv.containsKey("chapter."+ch+".state"))last=ch;return last;}
    private static Map<String,Integer> revisionStarts(Map<String,String> kv){
        var r=new TreeMap<String,Integer>();for(var e:kv.entrySet())if(e.getKey().startsWith(REV)&&e.getKey().endsWith(".start")){
            String hash=e.getKey().substring(REV.length(),e.getKey().length()-6);if(!hash.matches("[a-f0-9]{64}"))throw new IllegalStateException("bad revision hash key");
            int n=Integer.parseInt(e.getValue());if(!e.getValue().equals(""+n)||n<Math.max(4,boundary(kv))||n>16)throw new IllegalStateException("bad revision boundary");r.put(hash,n);
        }return r;
    }
    private static P4WorldRewardPolicy version(Map<String,String> kv,String hash){
        if(policy(kv).hash().equals(hash))return policy(kv);
        if(hash==null||!revisionStarts(kv).containsKey(hash))throw new IllegalStateException("unknown P4 chapter policy");
        return storedPolicy(kv.get(revisionKey(hash,"bytes")),hash);
    }
    private static int firstRevision(Map<String,String> kv){return revisionStarts(kv).values().stream().mapToInt(x->x).min().orElse(17);}
    static int activateRevision(TreeMap<String,String> kv,P4WorldRewardPolicy p,int proposedFirst,String season){
        if(!active(kv)||!P4WorldRewardPolicy.approvedRevision(p,season))throw new IllegalArgumentException("unapproved P4 revision");p.verifyRevisionOf(policy(kv));
        int boundary=Math.max(Math.max(4,boundary(kv)),chapterStateMax(kv)+1);
        if(proposedFirst!=boundary)throw new IllegalStateException("P4 revision opening boundary changed");
        String hash=p.hash();var existing=revisionStarts(kv).get(hash);
        if(existing!=null){if(!version(kv,hash).hash().equals(hash))throw new IllegalStateException("revision rebound");kv.put(CURRENT,hash);return existing;}
        if(boundary>16)return 17;
        kv.put(revisionKey(hash,"start"),""+boundary);kv.put(revisionKey(hash,"bytes"),Base64.getEncoder().encodeToString(p.bytes()));kv.put(CURRENT,hash);return boundary;
    }
    static boolean useBaseForFuture(TreeMap<String,String> kv){
        if(!active(kv)||revisionStarts(kv).isEmpty())return false;
        return !Objects.equals(kv.put(CURRENT,policy(kv).hash()),policy(kv).hash());
    }
    static void bindAtOpen(TreeMap<String,String> kv,int ch){
        if(!active(kv)||ch<firstRevision(kv))return;
        if(!"OPEN".equals(kv.get("chapter."+ch+".state"))||!future(kv,ch)||kv.containsKey(bindingKey(ch)))throw new IllegalStateException("P4 chapter already bound/closed");
        String hash=kv.get(CURRENT);if(hash==null)throw new IllegalStateException("P4 missing approved future policy");
        if(!hash.equals(policy(kv).hash())&&revisionStarts(kv).getOrDefault(hash,17)>ch)throw new IllegalStateException("P4 revision not yet effective");version(kv,hash);kv.put(bindingKey(ch),hash);
    }
    static P4WorldRewardPolicy policyForChapter(Map<String,String> kv,int ch){
        if(ch<1||ch>16)throw new IllegalArgumentException("bad P4 chapter");
        String bound=kv.get(bindingKey(ch));if(bound!=null)return version(kv,bound);
        if(kv.containsKey("chapter."+ch+".state")){
            if(ch>=firstRevision(kv))throw new IllegalStateException("opened chapter missing P4 revision binding");return policy(kv);
        }
        String proposed=kv.get(CURRENT);if(proposed!=null&&ch>=revisionStarts(kv).getOrDefault(proposed,17))return version(kv,proposed);
        return policy(kv);
    }
    static int boundary(Map<String,String> kv){return Integer.parseInt(kv.get(PREFIX+"firstChapter"));}
    static boolean future(Map<String,String> kv,int ch){return active(kv)&&ch>=boundary(kv);}
    static void activate(TreeMap<String,String> kv,P4WorldRewardPolicy p,int first,String season){
        if(active(kv)){
            if(!policy(kv).hash().equals(p.hash()))throw new IllegalStateException("P4 policy already frozen");
            return;
        }
        if(p.isRevision()||!p.seasonId().equals(season)||first<1||first>17)throw new IllegalArgumentException("P4 activation identity");
        kv.put(PREFIX+"policy.sha",p.hash());
        kv.put(PREFIX+"policy.bytes",Base64.getEncoder().encodeToString(p.bytes()));
        kv.put(PREFIX+"firstChapter",""+first);
    }
    private static String cp(int ch){return PREFIX+"c"+ch+".";}
    private static String planKey(int ch){return cp(ch)+"plan";}
    private static String ordinaryKey(int ch){return cp(ch)+"ordinary";}
    private static String rp(int ch,UUID u,String kind){if(!Set.of("auto","rank","tier").contains(kind))throw new IllegalArgumentException("bad P4 receipt kind");return cp(ch)+u+"."+kind+".";}
    private static String catchupPrefix(int era,UUID player){return PREFIX+"catchup.e"+era+"."+player+".";}
    private static String prefixFor(Map<String,String> kv,int ch,UUID u,String kind){
        String p=rp(ch,u,kind);
        if(kv.containsKey(p+"status")||!kind.equals("auto"))return p;
        String c=catchupPrefix((ch-1)/4,u);
        return (""+ch).equals(kv.get(c+"chapter"))?c:p;
    }
    static boolean addCatchup(TreeMap<String,String> kv,UUID u){
        if(!active(kv))return false;boolean changed=false;
        for(int era=0;era<4;era++){
            String c=catchupPrefix(era,u);if(kv.containsKey(c+"chapter"))continue;
            int latest=0;boolean participated=false;
            for(int ch=era*4+1;ch<=era*4+4;ch++){
                if(!future(kv,ch))continue;var p=plan(kv,ch);if(p==null)continue;
                latest=ch;if(p.players().containsKey(u))participated=true;
            }
            if(latest>0&&!participated){kv.put(c+"chapter",""+latest);kv.put(c+"status",ReceiptStatus.AVAILABLE.name());kv.put(c+"locked","-");changed=true;}
        }return changed;
    }
    private static String pack(Object v){return Base64.getEncoder().encodeToString(JSON.toJson(v).getBytes(StandardCharsets.UTF_8));}
    private static String unpack(String raw){return new String(Base64.getDecoder().decode(raw),StandardCharsets.UTF_8);}
    private static String encodeIds(Set<UUID> ids){return String.join(",",ids.stream().map(UUID::toString).sorted().toList());}
    private static Set<UUID> decodeIds(String s){Set<UUID>x=new HashSet<>();if(s==null)throw new IllegalArgumentException("missing ordinary snapshot");if(s.isEmpty())return Set.of();for(String v:s.split(",")){if(!x.add(UUID.fromString(v)))throw new IllegalArgumentException("duplicate ordinary");}if(!encodeIds(x).equals(s))throw new IllegalArgumentException("ordinary canonical");return Set.copyOf(x);}
    static Map<UUID,RationalScore> scores(Map<String,String> kv,int ch) {
        var out=new TreeMap<UUID,RationalScore>(Comparator.comparing(UUID::toString));
        String prefix="settled.c"+ch+".score.";
        for(var e:kv.entrySet())if(e.getKey().startsWith(prefix))out.put(UUID.fromString(e.getKey().substring(prefix.length())),RationalScore.parse(e.getValue()));
        return out;
    }
    static Map<UUID,P4WorldRewardPolicy.LegacyAward> legacy(Map<String,String> kv,int ch){
        Map<UUID,P4WorldRewardPolicy.LegacyAward> out=new HashMap<>();
        for(UUID u:scores(kv,ch).keySet()){
            String cp="choice.c"+ch+"."+u+".",bp="bonus.c"+ch+"."+u+".";
            String t=kv.getOrDefault(cp+"tier",kv.getOrDefault(bp+"tier","NONE"));
            int tier=t.equals("TIER_35")?30:t.equals("TIER_10")?10:0;
            Map<String,Integer> owed=new TreeMap<>();
            if(kv.containsKey(bp+"entitlements"))AccountEntitlementLedger.decodeEntitlements(kv.get(bp+"entitlements")).forEach((k,n)->owed.put(k.name(),Math.toIntExact(n)));
            out.put(u,new P4WorldRewardPolicy.LegacyAward(tier,owed));
        }return Map.copyOf(out);
    }
    static P4WorldRewardPolicy.ChapterPlan plan(Map<String,String> kv,int ch){
        String raw=kv.get(planKey(ch));
        return raw==null?null:JSON.fromJson(unpack(raw),P4WorldRewardPolicy.ChapterPlan.class);
    }
    static boolean freezeSettlement(TreeMap<String,String> kv,int ch,Set<UUID> ordinary) {
        if(!active(kv)||kv.containsKey(planKey(ch)))return false;
        if(!"COMPLETED".equals(kv.get("chapter."+ch+".state")))throw new IllegalStateException("not completed");
        boolean historic=!future(kv,ch);
        if(historic)ordinary=Set.of();
        var p=policyForChapter(kv,ch).plan(ch,scores(kv,ch),ordinary,historic,historic?legacy(kv,ch):Map.of());
        kv.put(planKey(ch),pack(p));kv.put(ordinaryKey(ch),encodeIds(ordinary));
        for(var e:p.players().entrySet()){
            UUID u=e.getKey();var r=e.getValue();
            if(!r.automatic().isEmpty()||!r.coupons().isEmpty())create(kv,ch,u,"auto");
            if(!r.rankChoices().isEmpty())create(kv,ch,u,"rank");
            if(!r.tierChoices().isEmpty())create(kv,ch,u,"tier");
        }return true;
    }
    private static void create(TreeMap<String,String> kv,int ch,UUID u,String k){
        String p=rp(ch,u,k);kv.put(p+"status",ReceiptStatus.AVAILABLE.name());kv.put(p+"locked","-");
    }
    static List<Claim> claims(Map<String,String> kv,String season,UUID u) {
        List<Claim> out=new ArrayList<>();
        if(!active(kv))return out;
        for(int ch=1;ch<=16;ch++){
            for(String k:List.of("auto","rank","tier"))claim(kv,season,ch,u,k).ifPresent(out::add);
        }return List.copyOf(out);
    }
    static Optional<Claim> claim(Map<String,String> kv,String season,int ch,UUID u,String kind){
        String p=prefixFor(kv,ch,u,kind),st=kv.get(p+"status");if(st==null)return Optional.empty();
        var plan=plan(kv,ch);
        P4WorldRewardPolicy.PlayerPlan playerPlan;
        String receipt=season+":c"+ch+":"+u+":p4-"+kind;
        if(p.startsWith(PREFIX+"catchup.")){
            if(plan==null||!future(kv,ch)||!kind.equals("auto"))throw new IllegalStateException("orphan P4 catchup");
            playerPlan=new P4WorldRewardPolicy.PlayerPlan(u,new RationalScore(java.math.BigInteger.ZERO,java.math.BigInteger.ONE),0,0,false,false,policyForChapter(kv,ch).ordinaryPack(ch),Map.of(),List.of(),List.of());
            receipt=season+":e"+((ch-1)/4)+":"+u+":p4-catchup";
        }else{
            if(plan==null||!plan.players().containsKey(u))throw new IllegalStateException("orphan P4 claim");
            playerPlan=plan.players().get(u);
        }
        String l=kv.get(p+"locked");if(l==null)throw new IllegalStateException("P4 lock absent");
        var c=new Claim(ch,u,kind,receipt,ReceiptStatus.valueOf(st),l.equals("-")?null:l,playerPlan);
        if(c.locked()!=null&&c.selected().isEmpty()||kind.equals("auto")&&c.locked()!=null)throw new IllegalStateException("P4 choice lock mismatch");
        return Optional.of(c);
    }
    static boolean begin(TreeMap<String,String> kv,String season,int ch,UUID u,String kind,String choice){
        var c=claim(kv,season,ch,u,kind).orElse(null);if(c==null||c.status()!=ReceiptStatus.AVAILABLE)return false;
        if(kind.equals("auto")){if(choice!=null&&!choice.isBlank())return false;}
        else if(choice==null||c.options().stream().noneMatch(x->x.id().equals(choice))||(c.locked()!=null&&!c.locked().equals(choice)))return false;
        String p=prefixFor(kv,ch,u,kind);if(choice!=null&&!choice.isBlank())kv.put(p+"locked",choice);kv.put(p+"status",ReceiptStatus.IN_FLIGHT.name());return true;
    }
    static boolean finish(TreeMap<String,String> kv,String season,int ch,UUID u,String kind,boolean delivered) {
        var c=claim(kv,season,ch,u,kind).orElse(null);if(c==null||c.status()!=ReceiptStatus.IN_FLIGHT)return false;
        kv.put(prefixFor(kv,ch,u,kind)+"status",(delivered?ReceiptStatus.DONE:ReceiptStatus.AVAILABLE).name());return true;
    }
    static void validate(Map<String,String> kv,String season){
        if(!active(kv)){
            if(kv.keySet().stream().anyMatch(k->k.startsWith(PREFIX)))throw new IllegalStateException("orphan P4 state");
            return;
        }
        var p=policy(kv);if(p.isRevision()||!p.seasonId().equals(season)||boundary(kv)<1||boundary(kv)>17)throw new IllegalStateException("P4 policy identity");
        Set<String> seen=new HashSet<>(List.of(PREFIX+"policy.sha",PREFIX+"policy.bytes",PREFIX+"firstChapter"));
        var revisions=revisionStarts(kv);if(!revisions.isEmpty()){
            String selected=kv.get(CURRENT);if(selected==null||!selected.equals(p.hash())&&!revisions.containsKey(selected))throw new IllegalStateException("P4 revision future pointer");seen.add(CURRENT);
            for(var e:revisions.entrySet()){
                var revision=version(kv,e.getKey());if(!P4WorldRewardPolicy.approvedRevision(revision,season))throw new IllegalStateException("unapproved persisted P4 revision");revision.verifyRevisionOf(p);
                seen.add(revisionKey(e.getKey(),"bytes"));seen.add(revisionKey(e.getKey(),"start"));
            }
        }
        int firstRevision=firstRevision(kv);
        for(int ch=1;ch<=16;ch++){
            var bound=kv.get(bindingKey(ch));boolean opened=kv.containsKey("chapter."+ch+".state");
            if(bound!=null){
                if(!opened||ch<firstRevision||(!bound.equals(p.hash())&&revisions.getOrDefault(bound,17)>ch))throw new IllegalStateException("invalid P4 chapter binding "+ch);
                version(kv,bound);seen.add(bindingKey(ch));
            }else if(opened&&ch>=firstRevision)throw new IllegalStateException("missing P4 chapter binding "+ch);
            var actual=plan(kv,ch);if(actual==null)continue;
            if(!"COMPLETED".equals(kv.get("chapter."+ch+".state")))throw new IllegalStateException("P4 receipt before completion");
            Set<UUID> ordinary=decodeIds(kv.get(ordinaryKey(ch)));
            if(!future(kv,ch)&&!ordinary.isEmpty())throw new IllegalStateException("historical ordinary pack");
            var expected=policyForChapter(kv,ch).plan(ch,scores(kv,ch),ordinary,!future(kv,ch),future(kv,ch)?Map.of():legacy(kv,ch));
            if(!expected.equals(actual))throw new IllegalStateException("frozen P4 plan drift c"+ch);
            seen.add(planKey(ch));seen.add(ordinaryKey(ch));
            for(var x:actual.players().values()){
                for(String kind:List.of("auto","rank","tier")){
                    boolean expectedReceipt=switch(kind){case "auto"->!x.automatic().isEmpty()||!x.coupons().isEmpty();case "rank"->!x.rankChoices().isEmpty();default->!x.tierChoices().isEmpty();};
                    var a=claim(kv,season,ch,x.player(),kind);
                    if(a.isPresent()!=expectedReceipt)throw new IllegalStateException("P4 receipt completeness");
                    if(a.isPresent()){
                        var r=a.get();if(r.status()==ReceiptStatus.EMPTY||(!kind.equals("auto")&&r.status()!=ReceiptStatus.AVAILABLE&&r.locked()==null))throw new IllegalStateException("P4 claim state");
                        seen.add(rp(ch,x.player(),kind)+"status");seen.add(rp(ch,x.player(),kind)+"locked");
                    }
                }
            }
        }
        for(var key:kv.keySet())if(key.startsWith(PREFIX+"catchup.")&&key.endsWith(".chapter")){
            String rest=key.substring((PREFIX+"catchup.e").length(),key.length()-".chapter".length());
            int split=rest.indexOf('.');int era=Integer.parseInt(rest.substring(0,split));UUID uid=UUID.fromString(rest.substring(split+1));
            int ch=Integer.parseInt(kv.get(key));
            if(era<0||era>3||(ch-1)/4!=era||!future(kv,ch)||plan(kv,ch)==null)throw new IllegalStateException("invalid P4 catchup source");
            String pref=catchupPrefix(era,uid);
            if(!key.equals(pref+"chapter")||!"-".equals(kv.get(pref+"locked"))||ReceiptStatus.valueOf(kv.get(pref+"status"))==ReceiptStatus.EMPTY)throw new IllegalStateException("invalid catchup receipt");
            seen.add(key);seen.add(pref+"status");seen.add(pref+"locked");
        }
        // Future chapters must never have a legacy bonus or an unrestricted legacy choice.
        // The only allowed legacy choice is a single selected original box child.
        for(var k:kv.keySet()){
            if(!(k.startsWith("choice.c")||k.startsWith("bonus.c"))||!k.endsWith(".status"))continue;
            String base=k.startsWith("choice.c")?"choice.c":"bonus.c";
            String rest=k.substring(base.length(),k.length()-".status".length());int split=rest.indexOf('.');
            int ch=Integer.parseInt(rest.substring(0,split));if(!future(kv,ch))continue;
            UUID u=UUID.fromString(rest.substring(split+1));
            if(base.equals("bonus.c"))throw new IllegalStateException("legacy bonus in P4 chapter");
            var c=claim(kv,season,ch,u,"tier").orElseThrow();
            var box=c.selected().filter(P4WorldRewardPolicy.Choice::box).orElseThrow();
            if(!TypedChapterRewardModels.decodeChoiceOptions(kv.get("choice.c"+ch+"."+u+".options")).keySet().equals(Set.of(box.legacyId())))
                throw new IllegalStateException("P4 box choice binding");
        }
        if(kv.keySet().stream().anyMatch(k->k.startsWith(PREFIX)&&!seen.contains(k)))throw new IllegalStateException("unknown P4 state key");
    }
}
