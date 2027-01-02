package io.wasteland.progression.season;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.math.BigInteger;
import java.util.*;
import static io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;

/** Pure P4 settlement planner. The chapter policy is frozen before opening; never a live reward lookup. */
public final class P4WorldRewardPolicy {
    public static final String VERSION="p4-world-reward-policy-v3";
    public static final String REVISION_VERSION="p4-world-reward-policy-v4";
    // Keep all historical approved hashes in future releases; never delete a bound version.
    public static final String EXPECTED_REVISION_SHA="155b70bfe0cf000bbc9889457ea4bc1acf1de8aca3edbe1a8e9ea1a843c55226";
    public static final String XP21="P4_XP_RESEARCH", XP42="P4_XP_REFINED";
    public static final String EXPECTED_SHA="9cd5eebec2ba3323d7886a43bd7f671c6b488206d1b02d98936ca68b45df936a";
    public record Threshold(int low,int mid,int high) {
        public int tier(RationalScore s) {return s.compareTo(score(high))>=0?30:s.compareTo(score(mid))>=0?20:s.compareTo(score(low))>=0?10:0;}
    }
    public record Choice(String id,String label,Map<String,Integer> items,Set<String> sf,boolean box,String legacyId) {
        public Choice {items=Map.copyOf(items);sf=Set.copyOf(sf); if(!id.matches("[a-zA-Z0-9_:-]{1,96}")||label.isBlank()||!items.keySet().containsAll(sf))throw new IllegalArgumentException("bad P4 choice "+id);}
    }
    public record PlayerPlan(UUID player,RationalScore score,int rank,int tier,boolean historic,boolean memento,
                             Map<String,Integer> automatic, Map<String,Integer> coupons,
                             List<Choice> rankChoices,List<Choice> tierChoices) {
        public PlayerPlan {automatic=Map.copyOf(automatic);coupons=Map.copyOf(coupons);rankChoices=List.copyOf(rankChoices);tierChoices=List.copyOf(tierChoices);}
    }
    public record ChapterPlan(int chapter,Threshold thresholds,Map<UUID,PlayerPlan> players) {
        public ChapterPlan {players=Collections.unmodifiableMap(new LinkedHashMap<>(players));}
    }
    private final JsonObject root;private final String hash;private final byte[] bytes;
    private P4WorldRewardPolicy(JsonObject root,String hash,byte[] bytes) {this.root=root;this.hash=hash;this.bytes=bytes.clone();validate();}
    public static P4WorldRewardPolicy load() throws IOException {
        try(InputStream in=P4WorldRewardPolicy.class.getResourceAsStream("/p4-world-reward-policy.json")) {
            if(in==null)throw new IOException("P4 policy absent");return parse(in.readAllBytes(),EXPECTED_SHA);
        }
    }
    public static P4WorldRewardPolicy loadRevision() throws IOException {
        try(InputStream in=P4WorldRewardPolicy.class.getResourceAsStream("/p4-world-reward-policy-v4.json")) {
            if(in==null)throw new IOException("P4 revision absent");return parse(in.readAllBytes(),EXPECTED_REVISION_SHA);
        }
    }
    public static final String EXPECTED_MIDGAME_SHA="40b0b6ba7f79e7bfb0b641979f111672c0ce9287e8c69b03fc59885364e2ea5c";
    public static P4WorldRewardPolicy loadMidgameRevision() throws IOException {
        try(InputStream in=P4WorldRewardPolicy.class.getResourceAsStream("/p4-world-reward-policy-v4-midgame.json")) {
            if(in==null)throw new IOException("P4 midgame revision absent");return parse(in.readAllBytes(),EXPECTED_MIDGAME_SHA);
        }
    }
    public static final String EXPECTED_SCARCITY_SHA="26caba015efdfc4d9e37e62af1b90daf443ab2e73a54c81c68017f089381a5d0";
    public static P4WorldRewardPolicy loadScarcityRevision() throws IOException {
        try(InputStream in=P4WorldRewardPolicy.class.getResourceAsStream("/p4-world-reward-policy-v4-scarcity.json")) {
            if(in==null)throw new IOException("P4 scarcity revision absent");return parse(in.readAllBytes(),EXPECTED_SCARCITY_SHA);
        }
    }
    public boolean isRevision(){return REVISION_VERSION.equals(root.get("schema").getAsString());}
    // Explicit allowlist from this build; QA transforms only seasonId, not content.
    static boolean approvedRevision(P4WorldRewardPolicy p,String season){
        if(!p.isRevision()||!p.seasonId().equals(season))return false;
        if(p.hash().equals(EXPECTED_REVISION_SHA)||p.hash().equals(EXPECTED_MIDGAME_SHA)||p.hash().equals(EXPECTED_SCARCITY_SHA))return true;
        if(!season.startsWith("qa-"))return false;
        try{return (p.hash().equals(loadRevision().forIsolatedQa(season).hash())||p.hash().equals(loadMidgameRevision().forIsolatedQa(season).hash())||p.hash().equals(loadScarcityRevision().forIsolatedQa(season).hash()));}catch(IOException|RuntimeException ex){return false;}
    }
    void verifyRevisionOf(P4WorldRewardPolicy old){
        if(old.isRevision()||!isRevision())throw new IllegalArgumentException("P4 revision version");
        for(String k:List.of("baseline_catalog_sha256","seasonId","effectiveMin","thresholds","rankFactors","preservedPolicies","resourceRecurring"))
            if(!Objects.equals(old.root.get(k),root.get(k)))throw new IllegalArgumentException("P4 revision changed protected key "+k);
        for(int ch=1;ch<=16;ch++){
            var a=old.chapter(ch);var b=chapter(ch);
            if(ch<=3&&!a.equals(b))throw new IllegalArgumentException("P4 historical chapter changed "+ch);
            for(String k:List.of("chapter","title","freeze","legacyShared","existingFloor","legacyFloor","ordinaryIfAbsent","legacyMemento"))
                if(!Objects.equals(a.get(k),b.get(k)))throw new IllegalArgumentException("P4 protected chapter key "+ch+"/"+k);
            for(var e:items(a,"shared").entrySet())if(items(b,"shared").getOrDefault(e.getKey(),0)<e.getValue())throw new IllegalArgumentException("P4 legacy or base shared pool decreased");
            if(ch>=4)for(int t:List.of(10,20,30)){
                var u=a.getAsJsonObject("tierCombined").getAsJsonObject(""+t);var v=b.getAsJsonObject("tierCombined").getAsJsonObject(""+t);
                for(String k:List.of("TPA_COOLDOWN_COUPON","PUBLIC_ROUTE_COUPON"))if(!Objects.equals(items(u,"attachedVouchers").get(k),items(v,"attachedVouchers").get(k)))throw new IllegalArgumentException("P4 base transport voucher drift");
                var oldBoxes=tierOptions(u,t).stream().filter(Choice::box).map(Choice::legacyId).collect(java.util.stream.Collectors.toSet());
                var newBoxes=tierOptions(v,t).stream().filter(Choice::box).map(Choice::legacyId).collect(java.util.stream.Collectors.toSet());
                if(!oldBoxes.equals(newBoxes))throw new IllegalArgumentException("P4 existing research box binding drift");
            }
        }
    }
    public record GearSpec(String material,String name,Map<String,Integer> enchants){public GearSpec{enchants=Map.copyOf(enchants);}}
    private static final Map<String,Integer> SAFE_ENCHANT_LEVELS=Map.ofEntries(
            Map.entry("efficiency",5),Map.entry("unbreaking",3),Map.entry("protection",4),Map.entry("sharpness",5),Map.entry("quick_charge",3),Map.entry("piercing",4),Map.entry("feather_falling",4),Map.entry("frost_walker",2),Map.entry("respiration",3),Map.entry("aqua_affinity",1),Map.entry("projectile_protection",4),Map.entry("fortune",3));
    public Optional<GearSpec> gear(String id){
        if(!isRevision()||!id.startsWith("P4_GEAR_"))return Optional.empty();
        var catalog=root.getAsJsonObject("specialGear");if(!catalog.has(id))return Optional.empty();
        var o=catalog.getAsJsonObject(id);var es=new TreeMap<String,Integer>();o.getAsJsonObject("enchants").entrySet().forEach(e->es.put(e.getKey(),e.getValue().getAsInt()));
        return Optional.of(new GearSpec(o.get("material").getAsString(),o.get("name").getAsString(),es));
    }
    public Optional<String> extraHonorJson(int ch){return extraJson("extraHonors",ch);}
    public Optional<String> extraDecorJson(int ch){return extraJson("extraDecor",ch);}
    private Optional<String> extraJson(String k,int ch){
        if(!isRevision())return Optional.empty();var o=root.getAsJsonObject(k);return o.has(""+ch)?Optional.of(o.get(""+ch).toString()):Optional.empty();
    }
    public static P4WorldRewardPolicy parse(byte[] bytes,String expectedHash) {
        String h=DurableCanonicalStore.sha256Hex(bytes);
        if(!h.equals(expectedHash))throw new IllegalArgumentException("P4 reward policy hash mismatch");
        return new P4WorldRewardPolicy(JsonParser.parseString(new String(bytes,StandardCharsets.UTF_8)).getAsJsonObject(),h,bytes);
    }
    P4WorldRewardPolicy forIsolatedQa(String id){
        if(!id.startsWith("qa-"))throw new IllegalArgumentException("not isolated season");
        if(id.equals(seasonId()))return this;
        JsonObject copy=root.deepCopy();copy.addProperty("seasonId",id);
        byte[] raw=(copy.toString()+"\n").getBytes(StandardCharsets.UTF_8);
        return parse(raw,DurableCanonicalStore.sha256Hex(raw));
    }
    public String hash(){return hash;}
    public byte[] bytes(){return bytes.clone();}
    public String baseCatalogHash(){return root.get("baseline_catalog_sha256").getAsString();}
    public String seasonId(){return root.get("seasonId").getAsString();}
    public String chapterJson(int ch){return chapter(ch).toString();}
    public Map<String,Integer> ordinaryPack(int ch){return asXp(items(chapter(ch),"ordinaryIfAbsent"),21);}
    /** Earliest chapter whose frozen policy has a full prospective tier table (not just historic compensation). */
    public int firstFullTierChapter() {
        for(int ch=1;ch<=16;ch++){
            JsonElement tier=chapter(ch).get("tierCombined");
            if(tier!=null&&tier.isJsonObject())return ch;
        }
        return 17;
    }
    private JsonObject chapter(int ch) {
        if(ch<1||ch>16)throw new IllegalArgumentException("bad chapter");
        JsonObject o=root.getAsJsonArray("chapters").get(ch-1).getAsJsonObject();
        if(o.get("chapter").getAsInt()!=ch)throw new IllegalArgumentException("chapter sequence");return o;
    }
    private static RationalScore score(int n){return new RationalScore(BigInteger.valueOf(n),BigInteger.ONE);}
    public Threshold nominalThresholds(int n){
        n=Math.max(1,Math.min(n,20));JsonArray a=root.getAsJsonObject("thresholds").getAsJsonArray(Integer.toString(Math.min(n,10)));
        if(n>10){int avg=100/n,mid=Math.min(6,Math.max(5,avg-1));return new Threshold(5,mid,Math.max(mid+1,Math.min(10,avg)));}
        return new Threshold(a.get(0).getAsInt(),a.get(1).getAsInt(),a.get(2).getAsInt());
    }
    public Threshold thresholds(Collection<RationalScore> values) {
        var effective=values.stream().filter(s->s.compareTo(score(5))>=0).toList();
        if(effective.isEmpty())return new Threshold(15,30,45);
        int n=effective.size();if(n>20)throw new IllegalArgumentException("effective count exceeds valid 100/5 total");
        JsonArray a=root.getAsJsonObject("thresholds").getAsJsonArray(Integer.toString(Math.min(n,10)));
        int lo=a.get(0).getAsInt(),mid=a.get(1).getAsInt(),hi=a.get(2).getAsInt();
        RationalScore sum=score(0);for(var s:effective)sum=sum.add(s);
        int avg=sum.num().divide(sum.den().multiply(BigInteger.valueOf(n))).intValueExact();
        // 10 simultaneous slots are not the maximum number of per-chapter contributors.
        // A chapter can have up to 20 distinct >=5 contributors. Keep the minimum
        // score meaningful; at exact 5-point equality all receive 20 and rank, not 30.
        if(n>10){mid=Math.min(6,Math.max(5,avg-1));return new Threshold(5,mid,Math.max(mid+1,Math.min(10,avg)));}
        return new Threshold(lo,mid,Math.min(hi,Math.max(mid+1,avg)));
    }
    private static Map<String,Integer> items(JsonObject o,String key) {
        TreeMap<String,Integer> m=new TreeMap<>();if(!o.has(key)||o.get(key).isJsonNull())return m;
        for(var e:o.getAsJsonObject(key).entrySet()){
            if(!e.getKey().matches("[A-Z0-9_]{1,96}")||!e.getValue().isJsonPrimitive())throw new IllegalArgumentException("invalid item id");
            int count=e.getValue().getAsInt();if(count<=0||count>10000||!e.getValue().getAsString().equals(Integer.toString(count)))throw new IllegalArgumentException("invalid count");
            m.put(e.getKey(),count);
        }return m;
    }
    private static void merge(Map<String,Integer> into,Map<String,Integer> m){m.forEach((k,v)->into.merge(k,v,Math::addExact));}
    private static void max(Map<String,Integer> into,Map<String,Integer> m){m.forEach((k,v)->into.merge(k,v,Math::max));}
    private static Map<String,Integer> asXp(Map<String,Integer> m,int xp) {
        TreeMap<String,Integer> r=new TreeMap<>(m);Integer n=r.remove("EXPERIENCE_BOTTLE");
        if(n!=null)r.merge(xp==42?XP42:XP21,n,Math::addExact);return r;
    }
    private static Map<String,Integer> growth(JsonObject o){return asXp(items(o,"guaranteedGrowth"),o.get("experiencePerBottle").getAsInt());}
    private static Map<String,Integer> mean(List<Map<String,Integer>> parts) {
        TreeMap<String,Integer> sum=new TreeMap<>();for(var p:parts)merge(sum,p);
        int n=parts.size();sum.replaceAll((k,v)->(2*v+n)/(2*n));sum.values().removeIf(x->x==0);return sum;
    }
    private static List<Choice> rankOptions(JsonObject ranks,int rank,int tied) {
        List<Choice> out=new ArrayList<>();
        for(int j=0;j<3;j++){
            final int idx=j;var groups=new ArrayList<Map<String,Integer>>();
            for(int r=rank;r<rank+tied;r++)groups.add(items(ranks.getAsJsonObject(""+Math.min(r,10)).getAsJsonArray("chooseOne").get(idx).getAsJsonObject(),"items"));
            var opt=ranks.getAsJsonObject(""+Math.min(rank,10)).getAsJsonArray("chooseOne").get(j).getAsJsonObject();
            out.add(new Choice("rank-"+(j+1),opt.get("name").getAsString(),mean(groups),Set.of(),false,""));
        }return List.copyOf(out);
    }
    private static List<Choice> tierOptions(JsonObject t,int tier){
        var result=new ArrayList<Choice>();int idx=0;
        for(var el:t.getAsJsonArray("chooseOnePractical")){
            JsonObject o=el.getAsJsonObject();Set<String> sf=new TreeSet<>();
            if(o.has("nativeSF"))for(var s:o.getAsJsonArray("nativeSF"))sf.add(s.getAsString());
            String legacy=o.has("sourceChoiceId")?o.get("sourceChoiceId").getAsString():"";
            boolean box=o.has("techBoxPreserved")&&o.get("techBoxPreserved").getAsBoolean();
            result.add(new Choice("tier"+tier+"-"+(++idx),o.get("name").getAsString(),items(o,"items"),sf,box,legacy));
        }return List.copyOf(result);
    }
    // Original native pool is already owed on its original receipt. Only the additional policy delta is delivered by P4.
    private Map<String,Integer> sharedAdditions(JsonObject o){
        TreeMap<String,Integer> additions=new TreeMap<>(items(o,"shared"));
        items(o,"legacyShared").forEach((k,v)->{
            int diff=additions.getOrDefault(k,0)-v;
            if(diff<0||(!isRevision()&&diff!=0))throw new IllegalArgumentException("P4 legacy shared amount drift "+k);
            if(diff==0)additions.remove(k);else additions.put(k,diff);
        });
        return additions;
    }
    /** Largest-remainder over exact fractions; V4 may add a same-material nonnegative delta. */
    static Map<UUID,Map<String,Integer>> distribute(Map<String,Integer> additions,Map<UUID,RationalScore> scores) {
        var ids=new ArrayList<>(scores.keySet());ids.sort(Comparator.comparing(UUID::toString));
        var out=new LinkedHashMap<UUID,Map<String,Integer>>();for(UUID u:ids)out.put(u,new TreeMap<>());
        for(var e:additions.entrySet()){
            int left=e.getValue(); Map<UUID,RationalScore> rem=new HashMap<>();
            for(UUID u:ids){var s=scores.get(u);BigInteger n=s.num().multiply(BigInteger.valueOf(e.getValue())),d=s.den().multiply(BigInteger.valueOf(100));var qr=n.divideAndRemainder(d);
                int q=qr[0].intValueExact();left-=q;if(q>0)out.get(u).put(e.getKey(),q);rem.put(u,new RationalScore(qr[1],d));}
            var order=new ArrayList<>(ids);order.sort((a,b)->{int c=rem.get(b).compareTo(rem.get(a));return c!=0?c:a.toString().compareTo(b.toString());});
            if(left<0||left>order.size())throw new IllegalArgumentException("incomplete exact shared total");
            for(int i=0;i<left;i++)out.get(order.get(i)).merge(e.getKey(),1,Integer::sum);
        }return out;
    }
    public record LegacyAward(int tier,Map<String,Integer> owedCoupons){public LegacyAward{owedCoupons=Map.copyOf(owedCoupons);}}
    public ChapterPlan plan(int ch,Map<UUID,RationalScore> scores,Set<UUID> ordinary,boolean historic) {
        // Pure preview defaults to the old nominal tier. Runtime uses exact persisted obligations.
        Map<UUID,LegacyAward> nominal=new HashMap<>();
        if(historic)for(var e:scores.entrySet()){
            int old=e.getValue().compareTo(score(35))>=0?30:e.getValue().compareTo(score(10))>=0?10:0;
            int n=old==30?18:old==10?9:0;nominal.put(e.getKey(),new LegacyAward(old,n==0?Map.of():Map.of("TPA_COOLDOWN_COUPON",n,"PUBLIC_ROUTE_COUPON",n)));
        }
        return plan(ch,scores,ordinary,historic,nominal);
    }
    public ChapterPlan plan(int ch,Map<UUID,RationalScore> scores,Set<UUID> ordinary,boolean historic,Map<UUID,LegacyAward> legacy) {
        JsonObject o=chapter(ch);RationalScore total=score(0);
        for(var s:scores.values()){if(s.compareTo(score(0))<0||s.compareTo(score(100))>0)throw new IllegalArgumentException("bad contribution");total=total.add(s);}
        if(total.compareTo(score(100))!=0)throw new IllegalArgumentException("chapter contribution must total 100");
        Threshold th=thresholds(scores.values());
        var effective=scores.entrySet().stream().filter(e->e.getValue().compareTo(score(5))>=0)
            .sorted(Map.Entry.<UUID,RationalScore>comparingByValue().reversed().thenComparing(e->e.getKey().toString())).toList();
        var rankRules=o.getAsJsonObject("rankCombined");
        Map<String,Integer> additions=sharedAdditions(o);
        Map<UUID,Map<String,Integer>> share=historic?Map.of():distribute(additions,scores);
        var plans=new LinkedHashMap<UUID,PlayerPlan>();
        for(int i=0;i<effective.size();){
            int end=i+1;while(end<effective.size()&&effective.get(end).getValue().compareTo(effective.get(i).getValue())==0)end++;
            int rank=i+1,tied=end-i;
            List<Map<String,Integer>> gr=new ArrayList<>(),de=new ArrayList<>();
            for(int r=rank;r<rank+tied;r++){
                var rr=rankRules.getAsJsonObject(""+Math.min(r,10));gr.add(growth(rr));de.add(items(rr,"independentDisplay"));
            }
            var rc=rankOptions(rankRules,rank,tied);
            for(int j=i;j<end;j++){
                UUID u=effective.get(j).getKey();var s=effective.get(j).getValue();int t=th.tier(s);
                TreeMap<String,Integer> auto=new TreeMap<>(mean(gr)),display=new TreeMap<>(mean(de)),coupons=new TreeMap<>();
                List<Choice> tc=List.of();boolean memento=!historic;
                if(!historic){
                    merge(auto,share.getOrDefault(u,Map.of()));
                    if(s.compareTo(score(10))<0)merge(auto,asXp(items(o,"existingFloor"),21));
                    if(t>0){
                        var tierRule=o.getAsJsonObject("tierCombined").getAsJsonObject(""+t);
                        merge(auto,growth(tierRule));max(display,items(tierRule,"independentDisplay"));max(display,items(tierRule,"existingMementoGuard"));
                        merge(coupons,items(tierRule,"attachedVouchers"));tc=tierOptions(tierRule,t);
                    }
                }else{
                    var owed=legacy.getOrDefault(u,new LegacyAward(0,Map.of()));int old=owed.tier();
                    if(t>old&&o.has("historicTierCompensation")){
                        var ht=o.getAsJsonObject("historicTierCompensation").getAsJsonObject(""+t);
                        merge(auto,items(ht,"growth"));auto.merge(XP21,ht.get("researchBottles").getAsInt(),Integer::sum);max(display,items(ht,"display"));
                        List<Choice> tmp=new ArrayList<>();for(var el:ht.getAsJsonArray("options")){var p=el.getAsJsonObject();
                            tmp.add(new Choice(p.get("id").getAsString(),p.get("name").getAsString(),items(p,"items"),Set.of(),false,""));}
                        tc=List.copyOf(tmp);
                    } else if(t>old && ch>=4) {
                        var ht=o.getAsJsonObject("tierCombined").getAsJsonObject(""+t);
                        merge(auto,growth(ht));max(display,items(ht,"independentDisplay"));max(display,items(ht,"existingMementoGuard"));
                        // Historical legacy tech boxes remain on their original earned receipt, never re-issued.
                        tc=tierOptions(ht,t).stream().filter(c->!c.box()).toList();
                    }
                    int goal=t==30?18:t==20?15:t==10?9:0;
                    for(String id:List.of("TPA_COOLDOWN_COUPON","PUBLIC_ROUTE_COUPON")){
                        int delta=Math.max(0,goal-owed.owedCoupons().getOrDefault(id,0));
                        if(delta>0)coupons.put(id,delta);
                    }
                }
                merge(auto,display);
                plans.put(u,new PlayerPlan(u,s,rank,t,historic,memento,auto,coupons,rc,tc));
            }i=end;
        }
        if(!historic) {
            Set<UUID> low=new TreeSet<>(Comparator.comparing(UUID::toString));low.addAll(ordinary);low.addAll(scores.keySet());low.removeAll(plans.keySet());
            for(UUID u:low){
                var s=scores.getOrDefault(u,score(0));var auto=new TreeMap<>(share.getOrDefault(u,Map.of()));
                if(ordinary.contains(u))merge(auto,asXp(items(o,"ordinaryIfAbsent"),21));
                if(!auto.isEmpty())plans.put(u,new PlayerPlan(u,s,0,0,false,false,auto,Map.of(),List.of(),List.of()));
            }
        }
        return new ChapterPlan(ch,th,plans);
    }
    private void validate(){
        if((!VERSION.equals(root.get("schema").getAsString())&&!isRevision())||root.getAsJsonArray("chapters").size()!=16||root.get("effectiveMin").getAsInt()!=5)throw new IllegalArgumentException("policy schema");
        Set<String> gearTokens=new HashSet<>();
        if(isRevision()){
            var defs=root.getAsJsonObject("specialGear");if(defs==null||defs.size()>64||defs.isEmpty())throw new IllegalArgumentException("P4 special gear catalog size");
            for(var e:defs.entrySet()){
                String id=e.getKey();if(!id.matches("P4_GEAR_[A-Z0-9_]{1,80}"))throw new IllegalArgumentException("special gear id");
                var obj=e.getValue().getAsJsonObject();if(!obj.keySet().equals(Set.of("material","name","enchants")))throw new IllegalArgumentException("special gear fields");
                GearSpec spec=gear(id).orElseThrow();if(!spec.material().matches("[A-Z0-9_]{1,64}")||spec.name().isBlank()||spec.name().length()>40||spec.enchants().isEmpty()||spec.enchants().size()>4)throw new IllegalArgumentException("special gear spec");
                for(var x:spec.enchants().entrySet())if(x.getValue()<1||x.getValue()>SAFE_ENCHANT_LEVELS.getOrDefault(x.getKey(),0)||!obj.getAsJsonObject("enchants").get(x.getKey()).getAsString().equals(""+x.getValue()))throw new IllegalArgumentException("special gear enchant");
            }
            var honors=root.getAsJsonObject("extraHonors");var decor=root.getAsJsonObject("extraDecor");if(honors==null||decor==null)throw new IllegalArgumentException("missing extra chapter display");
            Set<Integer> ids=new HashSet<>();Set<String> pets=new HashSet<>();
            for(var e:honors.entrySet()){
                int ch=Integer.parseInt(e.getKey());var h=e.getValue().getAsJsonObject();int id=h.get("titleId").getAsInt();
                if(ch<4||ch>16||h.get("chapter").getAsInt()!=ch||id<=14||!ids.add(id)||h.get("title").getAsString().isBlank()||!h.get("particle").getAsString().matches("[A-Z0-9_]{1,32}"))throw new IllegalArgumentException("extra honor spec");
                if(h.has("petId")){String p=h.get("petId").getAsString();if(!p.matches("pats\\.pets\\.head\\.[0-9]+")||!pets.add(p)||h.get("petName").getAsString().isBlank())throw new IllegalArgumentException("extra pet");}
            }
            for(var e:decor.entrySet()){
                int ch=Integer.parseInt(e.getKey());var row=e.getValue().getAsJsonObject();var m=items(row,"items");if(ch<4||ch>16||row.get("chapter").getAsInt()!=ch||m.isEmpty()||m.size()>3||m.values().stream().anyMatch(x->x>8))throw new IllegalArgumentException("extra decor spec");
            }
        }
        for(int ch=1;ch<=16;ch++){
            var c=chapter(ch);var r=c.getAsJsonObject("rankCombined");for(int rank=1;rank<=10;rank++){
                var x=r.getAsJsonObject(""+rank);growth(x);items(x,"independentDisplay");if(x.getAsJsonArray("chooseOne").size()!=3)throw new IllegalArgumentException("rank options");
                for(var opt:x.getAsJsonArray("chooseOne"))checkGearTokens(items(opt.getAsJsonObject(),"items"),gearTokens);
            }
            if(ch>=4){
                for(int tier:List.of(10,20,30)){
                    var t=c.getAsJsonObject("tierCombined").getAsJsonObject(""+tier);growth(t);items(t,"independentDisplay");
                    for(var x:tierOptions(t,tier)){checkGearTokens(x.items(),gearTokens);if(x.sf().stream().anyMatch(k->k.startsWith("P4_GEAR_")))throw new IllegalArgumentException("special gear cannot be SF");}
                }
            }
        }
        if(isRevision()&&!gearTokens.equals(root.getAsJsonObject("specialGear").keySet()))throw new IllegalArgumentException("special gear use mismatch");
        for(int ch=1;ch<=16;ch++){
            var c=chapter(ch);
            sharedAdditions(c);
            for(String k:List.of("shared","legacyShared","existingFloor","legacyFloor","ordinaryIfAbsent"))rejectGearInAutomatic(items(c,k));
            var ranks=c.getAsJsonObject("rankCombined");for(int r=1;r<=10;r++)for(String k:List.of("guaranteedGrowth","independentDisplay"))rejectGearInAutomatic(items(ranks.getAsJsonObject(""+r),k));
            if(ch>=4)for(int t:List.of(10,20,30))for(String k:List.of("guaranteedGrowth","independentDisplay","attachedVouchers","existingMementoGuard"))rejectGearInAutomatic(items(c.getAsJsonObject("tierCombined").getAsJsonObject(""+t),k));
        }
    }
    private static void rejectGearInAutomatic(Map<String,Integer> m){if(m.keySet().stream().anyMatch(k->k.startsWith("P4_GEAR_")))throw new IllegalArgumentException("special gear cannot be automatic");}
    private void checkGearTokens(Map<String,Integer> m,Set<String> found){
        for(var e:m.entrySet())if(e.getKey().startsWith("P4_GEAR_")){
            if(e.getValue()!=1||gear(e.getKey()).isEmpty())throw new IllegalArgumentException("unknown or excessive special gear "+e.getKey());found.add(e.getKey());
        }
    }
}
