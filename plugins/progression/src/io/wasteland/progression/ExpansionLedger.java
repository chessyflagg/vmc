package io.wasteland.progression;

import java.nio.file.*;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import static java.nio.file.StandardCopyOption.*;

final class ExpansionLedger {
    record Goal(String id,String type,String arg,int target) {
        Goal { token(id); if(!Set.of("donate","visit","kill","research","npc","harvest","boat","action","combat").contains(type)||arg==null||arg.isBlank()||target<1||target>4096)throw new IllegalArgumentException("bad goal "+id); }
    }
    /**
     * Immutable per-cycle snapshot. The last three components are the optional v2 reward fields:
     * pack = deterministic base pack, coupons = fixed TPA coupons granted only from a persisted DONE
     * receipt, display = optional commemorative display material. Legacy cycles decode to empty/0 and
     * keep their original single reward + bonus pool semantics forever.
     */
    record Cycle(String key,String title,String category,long start,long end,int era,String reward,int amount,List<Goal> goals,Map<String,Integer> bonusPool,Map<String,Integer> pack,long coupons,String display,String policy,Map<String,Integer> weights) {
        Cycle(String key,String title,String category,long start,long end,int era,String reward,int amount,List<Goal> goals,Map<String,Integer> bonusPool,Map<String,Integer> pack,long coupons,String display){this(key,title,category,start,end,era,reward,amount,goals,bonusPool,pack,coupons,display,"",Map.of());}
        Cycle(String key,String title,String category,long start,long end,int era,String reward,int amount,List<Goal> goals){this(key,title,category,start,end,era,reward,amount,goals,Map.of(),Map.of(),0L,"");}
        Cycle(String key,String title,String category,long start,long end,int era,String reward,int amount,List<Goal> goals,Map<String,Integer> bonusPool){this(key,title,category,start,end,era,reward,amount,goals,bonusPool,Map.of(),0L,"");}
        Cycle {
            token(key);token(category);
            if(title==null||title.isBlank()||start>=end||era<0||era>3||amount<1||amount>64||goals.isEmpty()||goals.stream().map(Goal::id).distinct().count()!=goals.size())throw new IllegalArgumentException("bad cycle "+key);
            goals=List.copyOf(goals);bonusPool=validatedBonus(bonusPool);pack=validatedBonus(pack);policy=policy==null?"":policy;weights=ActivityPolicy.validate(goals,policy,weights);
            if(ActivityPolicy.V2.equals(policy)&&!(category.equals("incident")&&(title.equals(SupplyInvestigationPolicy.TITLE)&&SupplyInvestigationPolicy.validGoals(goals,weights)||title.equals(WirelessRescuePolicy.TITLE)&&WirelessRescuePolicy.validGoals(goals,weights))||PreparedScenePolicy.validIdentity(category,title,era,goals,weights)||BossPolicy.validIdentity(category,title,goals,weights)))throw new IllegalArgumentException("invalid frozen scene identity");
            if(ActivityPolicy.V2.equals(policy)&&"boss".equals(category)&&(!BossPolicy.validKey(key,start)||end>BossPolicy.windowEnd(start)))throw new IllegalArgumentException("invalid boss window");
            if(coupons<0L||coupons>64L)throw new IllegalArgumentException("bad coupons "+key);
            display=display==null?"":display;
            if(!display.isEmpty()&&!display.matches("[A-Z0-9_]{1,80}"))throw new IllegalArgumentException("bad display "+key);
        }
        boolean rich(){return !pack.isEmpty()||coupons>0L||!display.isEmpty();}
    }
    record Tx(String id,String key,String goal,String player,int amount,String kind){}
    record RewardDelivery(boolean base,Map<String,Integer> bonus,EventRewardPool.Share share,Map<String,Integer> pack,long coupons,String display){
        RewardDelivery{bonus=Collections.unmodifiableMap(new TreeMap<>(bonus));pack=Collections.unmodifiableMap(new TreeMap<>(pack));display=display==null?"":display;}
        RewardDelivery(boolean base,Map<String,Integer> bonus,EventRewardPool.Share share){this(base,bonus,share,Map.of(),0L,"");}
        boolean eligible(){return base||!bonus.isEmpty()||!pack.isEmpty();}
    }
    record CouponPending(String cycleKey,String player,long coupons){}
    static Map<String,Integer> validatedBonus(Map<String,Integer> raw){
        if(raw==null||raw.size()>EventRewardPool.MAX_MATERIALS)throw new IllegalArgumentException("bonus pool bounds");
        TreeMap<String,Integer> out=new TreeMap<>();for(var e:raw.entrySet()){if(e.getKey()==null||!e.getKey().matches("[A-Z0-9_]{1,80}")||e.getValue()==null||e.getValue()<1||e.getValue()>EventRewardPool.MAX_UNITS)throw new IllegalArgumentException("bonus pool material");out.put(e.getKey(),e.getValue());}return Collections.unmodifiableMap(out);
    }
    private static String encodeBonus(Map<String,Integer> m){return String.join(",",m.entrySet().stream().map(e->e.getKey()+":"+e.getValue()).toList());}
    private static Map<String,Integer> decodeBonus(Properties p,String b){
        String ver=p.getProperty(b+"bonus-version"),value=p.getProperty(b+"bonus-pool");
        if(ver==null&&value==null)return Map.of();if(!"1".equals(ver)||value==null||value.isBlank())throw new IllegalStateException("invalid bonus snapshot");
        TreeMap<String,Integer> out=new TreeMap<>();for(String pair:value.split(",",-1)){String[] f=pair.split(":",-1);if(f.length!=2||out.putIfAbsent(f[0],Integer.parseInt(f[1]))!=null)throw new IllegalArgumentException("invalid bonus entry");}return validatedBonus(out);
    }
    private static Map<String,Integer> decodePack(Properties p,String b){
        String ver=p.getProperty(b+"reward-version");
        if(ver==null||"1".equals(ver))return Map.of();
        if(!"2".equals(ver))throw new IllegalStateException("invalid reward snapshot version");
        String value=p.getProperty(b+"pack","");
        if(value.isBlank())return Map.of();
        TreeMap<String,Integer> out=new TreeMap<>();for(String pair:value.split(",",-1)){String[] f=pair.split(":",-1);if(f.length!=2||out.putIfAbsent(f[0],Integer.parseInt(f[1]))!=null)throw new IllegalArgumentException("invalid pack entry");}return validatedBonus(out);
    }
    private static long decodeCoupons(Properties p,String b){
        String v=p.getProperty(b+"coupons");if(v==null)return 0L;long n=Long.parseLong(v);if(n<0L||n>64L)throw new IllegalArgumentException("invalid reward coupons");return n;
    }
    private static String decodeDisplay(Properties p,String b){return p.getProperty(b+"display","");}
    record Credit(String key,String goal,String player,String event,int amount){}
    static final long GRACE=7L*86400000;
    private final Path file; private Properties p=new Properties(); private boolean fault; private List<Cycle> cache;private final Map<String,EventRewardPool.Settlement> settlements=new HashMap<>();
    ExpansionLedger(Path file)throws IOException {
        this.file=file;
        if(Files.exists(file))try(InputStream in=Files.newInputStream(file)){p.load(in);if(!"1".equals(p.getProperty("schema")))throw new IOException("invalid expansion schema");cycles();pending();}
        else {p.setProperty("schema","1");save(p);}
    }
    static String token(String s){if(s==null||!s.matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("invalid id");return s;}
    static String who(String s){return UUID.fromString(s).toString();}
    static String base(String k){return "cycle."+token(k)+".";}
    private static int n(Properties s,String k){return Integer.parseInt(s.getProperty(k,"0"));}
    private static long l(Properties s,String k){return Long.parseLong(s.getProperty(k));}
    private void save(Properties s)throws IOException{
        Path t=Files.createTempFile(file.getParent(),"expansion-",".tmp");
        try {try(FileOutputStream out=new FileOutputStream(t.toFile())){s.store(out,"Wasteland expansion schema 1");out.getFD().sync();}Files.move(t,file,ATOMIC_MOVE,REPLACE_EXISTING);}
        finally{Files.deleteIfExists(t);}
    }
    private void commit(Consumer<Properties> change)throws IOException{
        if(fault)throw new IOException("expansion storage fault");
        Properties q=new Properties();q.putAll(p);change.accept(q);
        try{save(q);p=q;}catch(IOException e){fault=true;throw e;}
    }
    boolean paused(){return fault||Boolean.parseBoolean(p.getProperty("paused","false"));}
    void pause(boolean b)throws IOException{long now=System.currentTimeMillis();List<Cycle> affected=b?cycles().stream().filter(c->ActivityPolicy.active(c)&&now>=c.start()&&now<c.end()&&!complete(c)).toList():List.of();commit(q->{q.setProperty("paused",Boolean.toString(b));for(var c:affected)q.setProperty(base(c.key())+"admin-paused","true");});}
    List<Cycle> cycles(){if(cache!=null)return cache;
        List<Cycle> list=new ArrayList<>();
        for(String field:p.stringPropertyNames())if(field.startsWith("cycle.")&&field.endsWith(".title")){
            String key=field.substring(6,field.length()-6),b=base(key);
            List<Goal> goals=new ArrayList<>();
            for(String id:p.getProperty(b+"goals").split(",")){
                String g=b+"goal."+token(id)+".";
                goals.add(new Goal(id,p.getProperty(g+"type"),p.getProperty(g+"arg"),n(p,g+"target")));
            }
            list.add(new Cycle(key,p.getProperty(b+"title"),p.getProperty(b+"category"),l(p,b+"start"),l(p,b+"end"),n(p,b+"era"),p.getProperty(b+"reward"),n(p,b+"amount"),goals,decodeBonus(p,b),decodePack(p,b),decodeCoupons(p,b),decodeDisplay(p,b),p.getProperty(b+"activity-policy",""),p.containsKey(b+"activity-weights")?ActivityPolicy.parse(p.getProperty(b+"activity-weights")):Map.of()));
        }
        list.sort(Comparator.comparing(Cycle::key));cache=List.copyOf(list);return cache;
    }
    Optional<Cycle> cycle(String key){return cycles().stream().filter(c->c.key.equals(key)).findFirst();}
    boolean open(Cycle c,long now,int era){return !paused()&&now>=c.start&&now<c.end&&era>=c.era&&!complete(c);}
    boolean complete(Cycle c){return c.goals.stream().allMatch(g->count(c,g)>=g.target);}
    int count(Cycle c,Goal g){return n(p,base(c.key)+"count."+g.id);}
    int contribution(Cycle c,String player){return n(p,base(c.key)+"contrib."+who(player));}
    static boolean defenseScoreGoal(Goal g){return g.id().equals("i2_defend")&&g.type().equals("kill")&&g.arg().equals("defense-event")&&g.target()==1000;}
    static boolean newContributionRules(Cycle c){return ActivityPolicy.active(c)||NewYear2027.isCycle(c)||(Set.of("incident","roam").contains(c.category())&&c.goals().getFirst().id().startsWith("i2_"))||(c.category().equals("defense")&&c.goals().size()==1&&defenseScoreGoal(c.goals().getFirst()));}
    boolean legacyQualified(Cycle c,String player){
        String b=base(c.key)+"detail."+who(player)+".";
        if(ActivityPolicy.active(c))return ActivityPolicy.qualified(c,g->n(p,b+g.id()));
        if(NewYear2027.isCycle(c)||newContributionRules(c)&&Set.of("incident","roam").contains(c.category())){
            int visit=0,donated=0,killed=0;
            for(Goal g:c.goals()){
                int count=n(p,b+g.id);if(count<=0)continue;
                if(g.type.equals("donate")){donated+=count;if(count>=Math.min(4,g.target))return true;}
                else if(g.type.equals("kill")){killed+=count;if(count>=Math.min(2,g.target))return true;}
                else if(Set.of("visit","npc","research").contains(g.type)&&count>=g.target)visit++;
            }
            return visit>=2||donated>=4||killed>=2;
        }
        return c.goals.stream().anyMatch(g->n(p,b+g.id)>=Math.min(g.target,defenseScoreGoal(g)?100:g.type.equals("donate")?4:Set.of("kill","harvest","boat").contains(g.type)?2:1));
    }
    boolean couponEligible(Cycle c,String player){return !newContributionRules(c)||legacyQualified(c,player);}
    boolean qualified(Cycle c,String player){return c.bonusPool().isEmpty()||!complete(c)?legacyQualified(c,player):rewardDelivery(c,player).eligible();}
    RewardDelivery rewardDelivery(Cycle c,String player){
        boolean base=legacyQualified(c,player);
        Map<String,Integer> pack=base?(c.pack().isEmpty()?Map.of(c.reward(),c.amount()):c.pack()):Map.of();
        if(c.bonusPool().isEmpty()||!complete(c))return new RewardDelivery(base,Map.of(),null,pack,c.coupons(),c.display());
        if(!cycle(c.key()).filter(c::equals).isPresent())throw new IllegalArgumentException("noncanonical cycle");
        var settled=settlements.computeIfAbsent(c.key(),k->{
            String prefix=base(c.key())+"detail.";Map<String,Map<UUID,Integer>> details=new HashMap<>();for(var g:c.goals())details.put(g.id(),new HashMap<>());
            for(String field:p.stringPropertyNames())if(field.startsWith(prefix)){
                String tail=field.substring(prefix.length());int dot=tail.indexOf('.');if(dot<1)throw new IllegalStateException("invalid detail key");UUID id=UUID.fromString(tail.substring(0,dot));String goal=tail.substring(dot+1);Map<UUID,Integer> map=details.get(goal);if(map==null||map.putIfAbsent(id,n(p,field))!=null)throw new IllegalStateException("invalid detail goal");
            }
            return EventRewardPool.allocate(c.goals().stream().map(g->new EventRewardPool.GoalShare(g.id(),g.target(),details.get(g.id()))).toList(),c.bonusPool(),NewYear2027.isCycle(c)?NewYear2027.WEIGHTS:c.weights());
        });var share=settled.forPlayer(UUID.fromString(who(player))).orElse(null);return new RewardDelivery(base,share==null?Map.of():share.items(),share,pack,c.coupons(),c.display());
    }
    String receipt(Cycle c,String player){return p.getProperty(base(c.key)+"receipt."+who(player),"NONE");}
    // Optional personal loop tech box extension. Existing cycle snapshots and chapter receipts never mutate.
    record LoopBox(String source,String status,int era,String specHash,String lines){}
    private static String boxPrefix(UUID player){return "loopbox."+player+".";}
    private static String boxKey(UUID player,String source){return boxPrefix(player)+token(source);}
    private static String boxEncode(LoopBox box){return box.status()+"|"+box.era()+"|"+box.specHash()+"|"+box.lines();}
    private static LoopBox boxDecode(String source,String raw){
        String[] f=raw.split("\\|",-1);
        if(f.length!=4||!Set.of("AVAILABLE","LOCKED","IN_FLIGHT","DONE").contains(f[0])||!f[2].matches("[0-9a-f]{64}"))throw new IllegalArgumentException("invalid loopbox");
        int era=Integer.parseInt(f[1]);if(era<0||era>3)throw new IllegalArgumentException("loopbox era");
        if(f[0].equals("AVAILABLE")?!f[3].equals("-"):f[3].equals("-"))throw new IllegalArgumentException("loopbox result state");
        return new LoopBox(token(source),f[0],era,f[2],f[3]);
    }
    List<LoopBox> loopBoxes(UUID owner){
        String prefix=boxPrefix(owner);List<LoopBox> out=new ArrayList<>();
        for(String k:p.stringPropertyNames())if(k.startsWith(prefix)){
            var r=boxDecode(k.substring(prefix.length()),p.getProperty(k));if(!r.status().equals("DONE"))out.add(r);
        }
        out.sort(Comparator.comparing(LoopBox::source));return List.copyOf(out);
    }
    int loopBoxPity(UUID owner){int v=n(p,"loopboxpity."+owner);if(v<0||v>2)throw new IllegalStateException("loop box pity");return v;}
    boolean issueLoopBox(Cycle c,UUID owner,long activation,int era,String hash)throws IOException{
        if(paused()||activation<=0||c.start()<activation||!c.rich()||!Set.of("weekly","expedition","exploration").contains(c.category())||!cycle(c.key()).filter(c::equals).isPresent()||!complete(c)||!receipt(c,owner.toString()).equals("DONE")||era<0||era>3||hash==null||!hash.matches("[0-9a-f]{64}"))return false;
        String key=boxKey(owner,c.key());if(p.containsKey(key))return false;
        // Finite retention: one non-replayable record per verified activity source. Retain all unclaimed and completed until explicit archive.
        if(p.stringPropertyNames().stream().filter(k->k.startsWith("loopbox.")).count()>=20000)return false;
        commit(q->q.setProperty(key,boxEncode(new LoopBox(c.key(),"AVAILABLE",era,hash,"-"))));return true;
    }
    boolean lockLoopBox(UUID owner,LoopBox expected,String lines,int pityBefore,int pityAfter)throws IOException{
        if(paused()||expected==null||!expected.status().equals("AVAILABLE")||lines==null||!lines.matches("[A-Z_]+:[A-Z0-9_]{1,80}:[1-9][0-9]?(,[A-Z_]+:[A-Z0-9_]{1,80}:[1-9][0-9]?)*")||pityBefore!=loopBoxPity(owner)||pityAfter<0||pityAfter>2)return false;
        String key=boxKey(owner,expected.source());if(!boxEncode(expected).equals(p.getProperty(key)))return false;
        commit(q->{q.setProperty(key,boxEncode(new LoopBox(expected.source(),"LOCKED",expected.era(),expected.specHash(),lines)));q.setProperty("loopboxpity."+owner,Integer.toString(pityAfter));});return true;
    }
    boolean changeLoopBox(UUID owner,LoopBox expected,String next)throws IOException{
        if(paused()||expected==null||!Set.of("LOCKED:IN_FLIGHT","IN_FLIGHT:LOCKED","IN_FLIGHT:DONE").contains(expected.status()+":"+next))return false;
        String key=boxKey(owner,expected.source());if(!boxEncode(expected).equals(p.getProperty(key)))return false;
        commit(q->q.setProperty(key,boxEncode(new LoopBox(expected.source(),next,expected.era(),expected.specHash(),expected.lines()))));return true;
    }
    String couponStatus(Cycle c,String player){return p.getProperty(base(c.key)+"coupon."+who(player),"NONE");}
    private void requireCanonical(Cycle c){if(c==null||!cycle(c.key()).filter(c::equals).isPresent())throw new IllegalArgumentException("noncanonical cycle");}
    /** Two-phase coupon receipt state, only after the item receipt itself is durably DONE. */
    boolean beginCouponClaim(Cycle c,String player)throws IOException{
        requireCanonical(c);String id=who(player);String r=base(c.key)+"coupon."+id;
        if(paused()||!complete(c)||!receipt(c,id).equals("DONE")||c.coupons()<=0L||!couponEligible(c,id)||!p.getProperty(r,"NONE").equals("NONE"))return false;
        commit(q->q.setProperty(r,"IN_FLIGHT"));return true;
    }
    boolean finishCouponClaim(Cycle c,String player)throws IOException{
        requireCanonical(c);String id=who(player);String r=base(c.key)+"coupon."+id;
        if(!p.getProperty(r,"NONE").equals("IN_FLIGHT"))return false;
        commit(q->q.setProperty(r,"DONE"));return true;
    }
    List<CouponPending> pendingCoupons(){
        List<CouponPending> out=new ArrayList<>();
        for(String field:p.stringPropertyNames()){
            int idx=field.lastIndexOf(".coupon.");if(!field.startsWith("cycle.")||idx<=6)continue;
            if(!p.getProperty(field,"").equals("IN_FLIGHT"))continue;
            String key=field.substring(6,idx);String id=field.substring(idx+".coupon.".length());
            Cycle c=cycle(key).orElse(null);if(c==null||c.coupons()<=0L)continue;
            out.add(new CouponPending(key,UUID.fromString(id).toString(),c.coupons()));
        }
        out.sort(Comparator.comparing(CouponPending::cycleKey).thenComparing(CouponPending::player));return List.copyOf(out);
    }
    private static void writeCycle(Properties q,Cycle c){
        String b=base(c.key);
        q.setProperty(b+"title",c.title);q.setProperty(b+"category",c.category);q.setProperty(b+"start",Long.toString(c.start));q.setProperty(b+"end",Long.toString(c.end));q.setProperty(b+"era",Integer.toString(c.era));q.setProperty(b+"reward",c.reward);q.setProperty(b+"amount",Integer.toString(c.amount));q.setProperty(b+"goals",String.join(",",c.goals.stream().map(Goal::id).toList()));if(!c.bonusPool().isEmpty()){q.setProperty(b+"bonus-version","1");q.setProperty(b+"bonus-pool",encodeBonus(c.bonusPool()));}
        if(ActivityPolicy.active(c)){q.setProperty(b+"activity-policy",c.policy());q.setProperty(b+"activity-weights",ActivityPolicy.encode(c.weights()));}
        if(c.rich()){q.setProperty(b+"reward-version","2");q.setProperty(b+"pack",encodeBonus(c.pack()));q.setProperty(b+"coupons",Long.toString(c.coupons()));if(!c.display().isEmpty())q.setProperty(b+"display",c.display());}
            for(Goal g:c.goals){String k=b+"goal."+g.id+".";q.setProperty(k+"type",g.type);q.setProperty(k+"arg",g.arg);q.setProperty(k+"target",Integer.toString(g.target));}
    }
    boolean create(Cycle c)throws IOException{
        if(cycle(c.key).isPresent())return false;
        commit(q->writeCycle(q,c));cache=null;return true;
    }
    /** New Year check-in is born complete with its owner credit, in one native commit. */
    boolean createCompletedNewYearSignIn(Cycle shared,UUID owner,long now,int era)throws IOException{
        return createCompletedFestivalSignIn(FestivalSignIn.NEWYEAR,shared,owner,now,era);
    }
    boolean createCompletedFestivalSignIn(FestivalSignIn festival,Cycle shared,UUID owner,long now,int era)throws IOException{
        if(festival==null||owner==null||paused()||pending().isPresent()||!festival.valid(shared)||!festival.within(now)||era<shared.era()||!cycle(shared.key()).filter(shared::equals).isPresent())return false;
        Cycle c=festival.personalCycle(owner);if(cycle(c.key()).isPresent())return false;
        commit(q->{writeCycle(q,c);add(q,c,c.goals().getFirst(),owner.toString(),festival.proof(),1);});cache=null;return true;
    }
    Map<String,Integer> failurePack(Cycle c,UUID owner,long now){
        if(owner==null||paused()||!ActivityPolicy.active(c)||now<c.end()||now>=c.end()+GRACE||complete(c)||!cycle(c.key()).filter(c::equals).isPresent()||Boolean.parseBoolean(p.getProperty(base(c.key())+"admin-paused","false"))||!receipt(c,owner.toString()).equals("NONE"))return Map.of();
        if(SupplyInvestigationPolicy.isCycle(c)&&supplyState(c).equals("STARTED")||WirelessRescuePolicy.isCycle(c)&&rescueState(c).equals("STARTED")||PreparedScenePolicy.of(c)!=null&&preparedState(c).equals("STARTED"))return Map.of();
        return ActivityPolicy.compensation(c,g->n(p,base(c.key())+"detail."+owner+"."+g.id()));
    }
    Optional<Cycle> failureCycle(Cycle source,UUID owner){return cycle(ActivityPolicy.privateKey(source,owner)).filter(ActivityPolicy::synthetic);}
    boolean claimableFailure(Cycle source,UUID owner,long now){return !failurePack(source,owner,now).isEmpty()&&failureCycle(source,owner).map(c->receipt(c,owner.toString()).equals("NONE")).orElse(true);}
    Optional<Cycle> createFailure(Cycle source,UUID owner,long now)throws IOException{
        var pack=failurePack(source,owner,now);if(pack.isEmpty()||pending().isPresent())return Optional.empty();var existing=failureCycle(source,owner);if(existing.isPresent())return existing;
        Cycle c=ActivityPolicy.compensationCycle(source,owner,pack);if(cycle(c.key()).isPresent())throw new IllegalStateException("failure identity collision");commit(q->{writeCycle(q,c);add(q,c,c.goals().getFirst(),owner.toString(),"failure-v1",1);});cache=null;return Optional.of(c);
    }
    /** Complete a defense once, with its exact kills in the same durable commit. */
    boolean createCompletedDefense(Cycle c,Map<UUID,UUID> kills)throws IOException{
        if(paused()||pending().isPresent()||cycle(c.key).isPresent())return false;
        if(!c.category.equals("defense")||c.goals.size()!=1||defenseScoreGoal(c.goals.getFirst())||!c.goals.getFirst().type.equals("kill")||!c.goals.getFirst().arg.equals("defense-event")||kills.size()!=c.goals.getFirst().target||kills.size()>24||kills.entrySet().stream().anyMatch(e->e.getKey()==null||e.getValue()==null))throw new IllegalArgumentException("defense result");
        Goal g=c.goals.getFirst();
        commit(q->{writeCycle(q,c);kills.forEach((mob,player)->add(q,c,g,player.toString(),mob.toString(),1));});
        cache=null;return true;
    }
    /** New standalone defense settlement; keep legacy cycle parser and receipts unchanged. */
    boolean createCompletedDefensePoints(Cycle c,DefensePlan.Round round)throws IOException{
        if(paused()||pending().isPresent()||cycle(c.key).isPresent())return false;
        if(!c.category.equals("defense")||c.goals.size()!=1||!defenseScoreGoal(c.goals.getFirst())||!round.complete()||round.kills.size()>24)throw new IllegalArgumentException("defense contribution result");
        Map<UUID,Integer> points=round.rewardPoints();if(points.values().stream().mapToInt(Integer::intValue).sum()!=DefensePlan.SCORE_TOTAL)throw new IllegalArgumentException("defense score conservation");
        Goal g=c.goals.getFirst();String b=base(c.key);
        commit(q->{writeCycle(q,c);q.setProperty(b+"defense-evidence-version","2");
            round.kills.forEach((mob,p)->q.setProperty(b+"defense-kill."+mob,p.toString()));
            round.damageUnits.forEach((p,n)->q.setProperty(b+"defense-damage."+p,Integer.toString(n)));
            points.forEach((p,n)->add(q,c,g,p.toString(),"defense-points-"+p,n));
        });cache=null;return true;
    }
    // Current B1 attempt marker stays independent of the immutable successful defense cycle.
    // One durable marker only; completed cycles use the existing defense reward receipt format.
    record WorkshopAttempt(String key,UUID eventId,long opened,String phase,long retryAt){}
    Optional<WorkshopAttempt> workshopAttempt(){
        if(!p.containsKey("workshop-attempt.key"))return Optional.empty();
        String key=token(p.getProperty("workshop-attempt.key"));long opened=l(p,"workshop-attempt.opened"),retry=l(p,"workshop-attempt.retry");
        UUID event=UUID.fromString(p.getProperty("workshop-attempt.event"));String phase=p.getProperty("workshop-attempt.phase");
        if(!WorkshopDefensePolicy.validKey(key,opened)||!Set.of("STARTED","ABORTED","DONE").contains(phase)||opened<0||retry<0)throw new IllegalStateException("invalid workshop marker");
        return Optional.of(new WorkshopAttempt(key,event,opened,phase,retry));
    }
    boolean workshopMayStart(String key,long now){
        return !paused()&&pending().isEmpty()&&WorkshopDefensePolicy.validKey(key,now)&&cycle(key).isEmpty()
                &&workshopAttempt().filter(x->x.phase().equals("STARTED")||x.retryAt()>now).isEmpty();
    }
    boolean workshopBegin(String key,UUID eventId,long now)throws IOException{
        if(eventId==null||!workshopMayStart(key,now))return false;
        commit(q->{q.setProperty("workshop-attempt.key",key);q.setProperty("workshop-attempt.event",eventId.toString());
            q.setProperty("workshop-attempt.opened",Long.toString(now));q.setProperty("workshop-attempt.phase","STARTED");q.setProperty("workshop-attempt.retry","0");});return true;
    }
    void workshopAbort(String key,UUID id,long now)throws IOException{
        if(workshopAttempt().filter(x->x.key().equals(key)&&x.eventId().equals(id)&&x.phase().equals("STARTED")).isEmpty())return;
        commit(q->{q.setProperty("workshop-attempt.phase","ABORTED");q.setProperty("workshop-attempt.retry",Long.toString(Math.addExact(now,DefensePlan.RETRY_MS)));});
    }
    /** Atomic success cycle, real all-wave combat and single repair evidence. Old defense readers can still decode reward. */
    boolean createCompletedWorkshopDefense(Cycle c,UUID eventId,String leaseId,B1DefenseState state,SceneCombatRound round)throws IOException{
        if(paused()||pending().isPresent()||cycle(c.key()).isPresent()||eventId==null||leaseId==null||leaseId.isBlank()||state==null||round==null)return false;
        var attempt=workshopAttempt().orElse(null);
        if(attempt==null||!attempt.key().equals(c.key())||!attempt.eventId().equals(eventId)||!attempt.phase().equals("STARTED")
                ||attempt.opened()!=c.start()||state.openedAt()!=c.start()||c.end()>=state.deadline()||c.era()!=0||!c.title().equals(WorkshopDefensePolicy.TITLE)
                ||!c.category().equals("defense")||!c.policy().isEmpty()||c.goals().size()!=1||!defenseScoreGoal(c.goals().getFirst())
                ||state.phase()!=B1DefenseState.Phase.CLEARED||state.integrity()<1||!round.complete()||round.expectedMobs!=state.plan().total()
                ||!round.players.equals(state.members())||!round.kills.keySet().equals(state.seen()))return false;
        var actual=round.points();var settlement=state.settle(actual);var points=settlement.points();
        if(points.values().stream().mapToInt(Integer::intValue).sum()!=DefensePlan.SCORE_TOTAL)throw new IllegalArgumentException("workshop conservation");
        String b=base(c.key());Goal goal=c.goals().getFirst();
        commit(q->{writeCycle(q,c);q.setProperty(b+"defense-evidence-version","3");q.setProperty(b+"defense-event-id",eventId.toString());
            q.setProperty(b+"defense-lease",leaseId);q.setProperty(b+"defense-integrity",Integer.toString(state.integrity()));
            q.setProperty(b+"defense-waves",Integer.toString(state.wave()));q.setProperty(b+"defense-roster",String.join(",",state.members().stream().map(UUID::toString).sorted().toList()));
            round.kills.forEach((mob,player)->q.setProperty(b+"defense-kill."+mob,player.toString()));
            round.damage.forEach((player,units)->q.setProperty(b+"defense-damage."+player,Integer.toString(units)));
            actual.forEach((player,n)->q.setProperty(b+"defense-combat-points."+player,Integer.toString(n)));
            if(settlement.repair()!=null){var repair=settlement.repair();q.setProperty(b+"defense-repair.actor",repair.actor().toString());
                q.setProperty(b+"defense-repair.start",Long.toString(repair.started()));q.setProperty(b+"defense-repair.end",Long.toString(repair.completed()));
                q.setProperty(b+"defense-repair.before",Integer.toString(repair.before()));q.setProperty(b+"defense-repair.after",Integer.toString(repair.after()));}
            points.forEach((player,n)->add(q,c,goal,player.toString(),"defense-points-"+player,n));
            q.setProperty("workshop-attempt.phase","DONE");q.setProperty("workshop-attempt.retry","0");});cache=null;return true;
    }
    record BossAttempt(String key,UUID eventId,long opened,String phase,long retryAt){}
    Optional<BossAttempt> bossAttempt(){
        if(!p.containsKey("boss-attempt.key"))return Optional.empty();
        String key=token(p.getProperty("boss-attempt.key"));long opened=l(p,"boss-attempt.opened"),retry=l(p,"boss-attempt.retry");UUID event=UUID.fromString(p.getProperty("boss-attempt.event"));
        String phase=p.getProperty("boss-attempt.phase");if(!BossPolicy.validKey(key,opened)||!Set.of("STARTED","ABORTED","DONE").contains(phase)||opened<0||retry<0)throw new IllegalStateException("invalid boss marker");
        return Optional.of(new BossAttempt(key,event,opened,phase,retry));
    }
    boolean bossMayStart(String key,long now){return !paused()&&pending().isEmpty()&&BossPolicy.validKey(key,now)&&cycle(key).isEmpty()&&
        bossAttempt().filter(a->a.phase().equals("STARTED")||a.retryAt()>now).isEmpty();}
    boolean bossBegin(String key,UUID event,long now)throws IOException{
        if(event==null||!bossMayStart(key,now))return false;
        commit(q->{q.setProperty("boss-attempt.key",key);q.setProperty("boss-attempt.event",event.toString());q.setProperty("boss-attempt.opened",Long.toString(now));q.setProperty("boss-attempt.retry","0");q.setProperty("boss-attempt.phase","STARTED");});return true;
    }
    void bossAbort(String key,UUID event,long now)throws IOException{
        if(bossAttempt().filter(a->a.key().equals(key)&&a.eventId().equals(event)&&a.phase().equals("STARTED")).isEmpty())return;
        commit(q->{q.setProperty("boss-attempt.phase","ABORTED");q.setProperty("boss-attempt.retry",Long.toString(now+15*60000L));});
    }
    boolean createCompletedBoss(Cycle c,UUID event,String leaseId,BossCombatRound round,long opened,long ended)throws IOException{
        var a=bossAttempt().orElse(null);if(paused()||pending().isPresent()||cycle(c.key()).isPresent()||!BossPolicy.isCycle(c)||a==null||!a.phase().equals("STARTED")||!a.key().equals(c.key())||!a.eventId().equals(event)||a.opened()!=opened||ended<=opened||ended>BossPolicy.windowEnd(opened)||leaseId==null||leaseId.isBlank()||round==null||!round.complete())return false;
        var points=round.points();if(points.values().stream().mapToInt(Integer::intValue).sum()!=1000)throw new IllegalArgumentException("boss points conservation");
        commit(q->{writeCycle(q,c);String b=base(c.key());q.setProperty(b+"boss-evidence","1");q.setProperty(b+"boss-lease",leaseId);
            round.kills.forEach((mob,player)->q.setProperty(b+"boss-kill."+mob,player.toString()));round.damage.forEach((player,n)->q.setProperty(b+"boss-damage."+player,Integer.toString(n)));
            points.forEach((player,n)->add(q,c,c.goals().getFirst(),player.toString(),"boss-points-"+player,n));q.setProperty("boss-attempt.phase","DONE");q.setProperty("boss-attempt.retry","0");});cache=null;return true;
    }
    Optional<Tx> pending(){
        if(!p.containsKey("tx.id"))return Optional.empty();
        return Optional.of(new Tx(token(p.getProperty("tx.id")),token(p.getProperty("tx.key")),token(p.getProperty("tx.goal")),who(p.getProperty("tx.player")),n(p,"tx.amount"),p.getProperty("tx.kind")));
    }
    private static void setTx(Properties q,Tx t){q.setProperty("tx.id",t.id);q.setProperty("tx.key",t.key);q.setProperty("tx.goal",t.goal);q.setProperty("tx.player",t.player);q.setProperty("tx.amount",Integer.toString(t.amount));q.setProperty("tx.kind",t.kind);}
    private static void clearTx(Properties q){for(String s:List.of("id","key","goal","player","amount","kind"))q.remove("tx."+s);}
    private Goal goal(Cycle c,String goal){return c.goals.stream().filter(g->g.id.equals(goal)).findFirst().orElseThrow(()->new IllegalArgumentException("unknown goal"));}
    private void add(Properties q,Cycle c,Goal g,String player,String event,int amount){
        String b=base(c.key), ck=b+"count."+g.id, pk=b+"contrib."+who(player);
        q.setProperty(ck,Integer.toString(n(q,ck)+amount));q.setProperty(pk,Integer.toString(n(q,pk)+amount));
        String dk=b+"detail."+who(player)+"."+g.id;q.setProperty(dk,Integer.toString(n(q,dk)+amount));q.setProperty(b+"event."+token(event),"1");
    }
    Optional<Tx> reserve(Cycle c,Goal g,String player,int offered,long now,int era)throws IOException{
        if(pending().isPresent()||!open(c,now,era)||!g.type.equals("donate")||offered<1||!cycle(c.key()).filter(c::equals).isPresent()||!c.goals().contains(g))return Optional.empty();
        if(WirelessRescuePolicy.isCycle(c)&&(!cycle(c.key()).filter(c::equals).isPresent()||!WirelessRescuePolicy.donationGoal(g)||!rescueState(c).equals("CLEARED")))return Optional.empty();
        if(PreparedScenePolicy.of(c)!=null&&!preparedDonationAllowed(c,g))return Optional.empty();
        int amount=Math.min(offered,g.target-count(c,g));if(amount<1)return Optional.empty();
        Tx t=new Tx(UUID.randomUUID().toString(),c.key,g.id,who(player),amount,"donate");commit(q->setTx(q,t));return Optional.of(t);
    }
    Optional<Tx> beginClaim(Cycle c,String player,long now)throws IOException{
        if(paused()||pending().isPresent()||!complete(c)||now>=c.end+GRACE||!qualified(c,player)||!receipt(c,player).equals("NONE"))return Optional.empty();
        RewardDelivery delivery=rewardDelivery(c,player);int amount=0;for(int v:delivery.pack().values())amount=Math.addExact(amount,v);for(int v:delivery.bonus().values())amount=Math.addExact(amount,v);if(amount<=0)return Optional.empty();
        Tx t=new Tx(UUID.randomUUID().toString(),c.key,"reward",who(player),amount,"claim");
        commit(q->{setTx(q,t);q.setProperty(base(c.key)+"receipt."+who(player),"IN_FLIGHT");});return Optional.of(t);
    }
    boolean resolve(String tx,boolean applied)throws IOException{
        Optional<Tx> pend=pending();if(pend.isEmpty()||!pend.get().id.equals(tx))return false;
        Tx t=pend.get();Cycle c=cycle(t.key).orElseThrow();
        commit(q->{if(t.kind.equals("donate")){if(applied){
                Goal donation=goal(c,t.goal);
                if(WirelessRescuePolicy.isCycle(c)){
                    if(!WirelessRescuePolicy.donationGoal(donation)||!rescueState(c).equals("CLEARED")||t.amount<1||t.amount>donation.target()-count(c,donation))throw new IllegalStateException("rescue donation receipt mismatch");
                    add(q,c,donation,t.player,t.id,t.amount);
                    if(n(q,base(c.key())+"count."+WirelessRescuePolicy.FOOD)==WirelessRescuePolicy.FOOD_COUNT&&n(q,base(c.key())+"count."+WirelessRescuePolicy.MEDICINE)==WirelessRescuePolicy.MEDICINE_COUNT)
                        q.setProperty(base(c.key())+"rescue-state","STABILIZED");
                }else if(PreparedScenePolicy.of(c)!=null){
                    if(!preparedDonationAllowed(c,donation)||t.amount<1||t.amount>donation.target()-count(c,donation))throw new IllegalStateException("prepared scene donation receipt mismatch");
                    add(q,c,donation,t.player,t.id,t.amount);
                }else add(q,c,donation,t.player,t.id,t.amount);
            }}
            else if(t.kind.equals("claim")){String r=base(c.key)+"receipt."+t.player;if(applied)q.setProperty(r,"DONE");else q.remove(r);}
            else throw new IllegalStateException("unknown tx");clearTx(q);});return true;
    }
    int creditBatch(List<Credit> entries,long now,int era)throws IOException{
        if(paused()||pending().isPresent()||entries.isEmpty())return 0;
        Map<String,Cycle> map=new HashMap<>();for(Cycle c:cycles())map.put(c.key,c);
        int[] total={0};Properties q=new Properties();q.putAll(p);
        for(Credit e:entries){Cycle c=map.get(e.key);if(c==null||!open(c,now,era)||e.amount<1)continue;
            Goal g=goal(c,e.goal);if(Set.of("donate","action","combat").contains(g.type)||defenseScoreGoal(g)||BossPolicy.isCycle(c))continue;
            if(NewYear2027.isFinal(c,g)&&c.goals().stream().filter(other->!other.equals(g)).anyMatch(other->n(q,base(c.key)+"count."+other.id())<other.target()))continue;
            String b=base(c.key),ek=b+"event."+token(e.event);
            if(q.containsKey(ek))continue;int amount=Math.min(e.amount,g.target-n(q,b+"count."+g.id));
            if(amount>0){add(q,c,g,e.player,e.event,amount);total[0]+=amount;}
        }
        if(total[0]>0)try{save(q);p=q;}catch(IOException ex){fault=true;throw ex;}
        return total[0];
    }
    int activePlayers(String prefix){Set<String> players=new HashSet<>();for(String key:p.stringPropertyNames())if(key.startsWith("cycle."+prefix)&&key.contains(".contrib."))players.add(key.substring(key.lastIndexOf('.')+1));return players.size();}
    // Supply action phase transitions and battle evidence use explicit, canonical atomic commits.
    private boolean supplyOpen(Cycle c,long now,int era){return SupplyInvestigationPolicy.isCycle(c)&&open(c,now,era)&&pending().isEmpty()&&cycle(c.key()).filter(c::equals).isPresent();}
    int supplyPlayerPoints(Cycle c,UUID player){requireCanonical(c);return n(p,base(c.key())+"detail."+player+"."+SupplyInvestigationPolicy.COMBAT);}
    String supplyState(Cycle c){requireCanonical(c);return p.getProperty(base(c.key())+"supply-state","NONE");}
    UUID supplyEvent(Cycle c){requireCanonical(c);return UUID.fromString(p.getProperty(base(c.key())+"supply-event"));}
    boolean supplyClue(Cycle c,UUID owner,long now,int era)throws IOException{
        if(!supplyOpen(c,now,era)||owner==null||!supplyState(c).equals("NONE")||count(c,c.goals().get(0))!=0)return false;
        commit(q->add(q,c,c.goals().get(0),owner.toString(),"supply-clue",1));return true;
    }
    boolean supplyStart(Cycle c,UUID eventId,long now,int era)throws IOException{
        if(!supplyOpen(c,now,era)||eventId==null||!supplyState(c).equals("NONE")||count(c,c.goals().get(0))!=1||count(c,c.goals().get(1))!=0)return false;
        commit(q->{q.setProperty(base(c.key())+"supply-state","STARTED");q.setProperty(base(c.key())+"supply-event",eventId.toString());});return true;
    }
    boolean supplyCombat(Cycle c,UUID eventId,String leaseId,SceneCombatRound round,long now,int era)throws IOException{
        if(!supplyOpen(c,now,era)||eventId==null||leaseId==null||leaseId.isBlank()||!supplyState(c).equals("STARTED")||!eventId.toString().equals(p.getProperty(base(c.key())+"supply-event"))||count(c,c.goals().get(1))!=0||round==null||round.expectedMobs!=SupplyInvestigationPolicy.MOB_COUNT||!round.complete())return false;
        var points=round.points();if(points.values().stream().mapToInt(Integer::intValue).sum()!=SupplyInvestigationPolicy.SCORE)throw new IllegalArgumentException("supply conservation");
        commit(q->{String b=base(c.key());q.setProperty(b+"supply-state","CLEARED");q.setProperty(b+"supply-lease",leaseId);
            round.kills.forEach((mob,player)->q.setProperty(b+"supply-kill."+mob,player.toString()));
            round.damage.forEach((player,units)->q.setProperty(b+"supply-damage."+player,Integer.toString(units)));
            points.forEach((player,n)->add(q,c,c.goals().get(1),player.toString(),"supply-combat-"+player,n));});return true;
    }
    void supplyAbort(Cycle c,UUID eventId,boolean natural,SceneCombatRound round,long now)throws IOException{
        if(!SupplyInvestigationPolicy.isCycle(c)||!cycle(c.key()).filter(c::equals).isPresent()||!supplyState(c).equals("STARTED")||eventId==null||!eventId.toString().equals(p.getProperty(base(c.key())+"supply-event")))return;
        // A safely interrupted battle is terminal for this slot, never compensated or replayed.
        // On actual player timeout/withdrawal only, record bounded partial real combat, never >=1000.
        boolean ordinary=natural&&!paused()&&pending().isEmpty();var partial=ordinary&&round!=null&&round.expectedMobs==SupplyInvestigationPolicy.MOB_COUNT?round.partialPoints():Map.<UUID,Integer>of();
        commit(q->{String b=base(c.key());q.setProperty(b+"supply-state","ABORTED");
            if(!ordinary)q.setProperty(b+"admin-paused","true");
            partial.forEach((player,n)->add(q,c,c.goals().get(1),player.toString(),"supply-partial-"+player,n));});
    }
    boolean supplyRecover(Cycle c,UUID owner,long now,int era)throws IOException{
        if(!supplyOpen(c,now,era)||owner==null||!supplyState(c).equals("CLEARED")||count(c,c.goals().get(1))!=SupplyInvestigationPolicy.SCORE||n(p,base(c.key())+"detail."+owner+"."+c.goals().get(1).id())<=0||count(c,c.goals().get(2))!=0)return false;
        commit(q->{add(q,c,c.goals().get(2),owner.toString(),"supply-recover",1);q.setProperty(base(c.key())+"supply-state","RECOVERED");});return true;
    }
    // A2 keeps its exact phase fields separate: never reinterpret the persisted A1 supply-state or old v1 cycles.
    private boolean rescueOpen(Cycle c,long now,int era){return WirelessRescuePolicy.isCycle(c)&&open(c,now,era)&&pending().isEmpty()&&cycle(c.key()).filter(c::equals).isPresent();}
    String rescueState(Cycle c){requireCanonical(c);return p.getProperty(base(c.key())+"rescue-state","NONE");}
    UUID rescueEvent(Cycle c){requireCanonical(c);return UUID.fromString(p.getProperty(base(c.key())+"rescue-event"));}
    int rescuePlayerPoints(Cycle c,UUID owner){requireCanonical(c);return n(p,base(c.key())+"detail."+owner+"."+WirelessRescuePolicy.COMBAT);}
    int rescueDonationCount(Cycle c,UUID owner){requireCanonical(c);String b=base(c.key())+"detail."+owner+".";return n(p,b+WirelessRescuePolicy.FOOD)+n(p,b+WirelessRescuePolicy.MEDICINE);}
    boolean rescueSignal(Cycle c,UUID owner,long now,int era)throws IOException{
        if(!rescueOpen(c,now,era)||owner==null||!rescueState(c).equals("NONE")||count(c,c.goals().get(0))!=0)return false;
        commit(q->add(q,c,c.goals().get(0),owner.toString(),"rescue-signal",1));return true;
    }
    boolean rescueStart(Cycle c,UUID eventId,long now,int era)throws IOException{
        if(!rescueOpen(c,now,era)||eventId==null||!rescueState(c).equals("NONE")||count(c,c.goals().get(0))!=1||count(c,c.goals().get(1))!=0)return false;
        commit(q->{q.setProperty(base(c.key())+"rescue-state","STARTED");q.setProperty(base(c.key())+"rescue-event",eventId.toString());});return true;
    }
    boolean rescueCombat(Cycle c,UUID eventId,String leaseId,SceneCombatRound round,long now,int era)throws IOException{
        if(!rescueOpen(c,now,era)||eventId==null||leaseId==null||leaseId.isBlank()||!rescueState(c).equals("STARTED")||!eventId.toString().equals(p.getProperty(base(c.key())+"rescue-event"))||count(c,c.goals().get(1))!=0||round==null||round.expectedMobs!=3||!round.complete())return false;
        var points=round.points();if(points.values().stream().mapToInt(Integer::intValue).sum()!=WirelessRescuePolicy.SCORE)throw new IllegalArgumentException("rescue conservation");
        commit(q->{String b=base(c.key());q.setProperty(b+"rescue-state","CLEARED");q.setProperty(b+"rescue-lease",leaseId);
            round.kills.forEach((mob,player)->q.setProperty(b+"rescue-kill."+mob,player.toString()));
            round.damage.forEach((player,units)->q.setProperty(b+"rescue-damage."+player,Integer.toString(units)));
            points.forEach((player,n)->add(q,c,c.goals().get(1),player.toString(),"rescue-combat-"+player,n));});return true;
    }
    void rescueAbort(Cycle c,UUID eventId,boolean natural,SceneCombatRound round,long now)throws IOException{
        if(!WirelessRescuePolicy.isCycle(c)||!cycle(c.key()).filter(c::equals).isPresent()||!rescueState(c).equals("STARTED")||eventId==null||!eventId.toString().equals(p.getProperty(base(c.key())+"rescue-event")))return;
        boolean ordinary=natural&&!paused()&&pending().isEmpty();var partial=ordinary&&round!=null&&round.expectedMobs==3?round.partialPoints():Map.<UUID,Integer>of();
        commit(q->{String b=base(c.key());q.setProperty(b+"rescue-state","ABORTED");
            if(!ordinary)q.setProperty(b+"admin-paused","true");
            partial.forEach((player,n)->add(q,c,c.goals().get(1),player.toString(),"rescue-partial-"+player,n));});
    }
    boolean rescueEvacuate(Cycle c,UUID owner,long now,int era)throws IOException{
        if(!rescueOpen(c,now,era)||owner==null||!rescueState(c).equals("STABILIZED")||count(c,c.goals().get(1))!=WirelessRescuePolicy.SCORE||
           count(c,c.goals().get(2))!=WirelessRescuePolicy.FOOD_COUNT||count(c,c.goals().get(3))!=WirelessRescuePolicy.MEDICINE_COUNT||
           rescuePlayerPoints(c,owner)+rescueDonationCount(c,owner)<=0||count(c,c.goals().get(4))!=0)return false;
        commit(q->{add(q,c,c.goals().get(4),owner.toString(),"rescue-evacuate",1);q.setProperty(base(c.key())+"rescue-state","EVACUATED");});return true;
    }
    private boolean preparedOpen(Cycle c,long now,int era){return PreparedScenePolicy.of(c)!=null&&open(c,now,era)&&pending().isEmpty()&&cycle(c.key()).filter(c::equals).isPresent();}
    private String preparedBase(Cycle c){requireCanonical(c);var k=Objects.requireNonNull(PreparedScenePolicy.of(c));return base(c.key())+k.prefix+"-";}
    String preparedState(Cycle c){return p.getProperty(preparedBase(c)+"state","NONE");}
    UUID preparedEvent(Cycle c){return UUID.fromString(p.getProperty(preparedBase(c)+"event"));}
    private int preparedDetail(Cycle c,UUID owner,Goal g){return n(p,base(c.key())+"detail."+owner+"."+g.id());}
    int preparedPlayerPoints(Cycle c,UUID owner){return preparedDetail(c,owner,Objects.requireNonNull(PreparedScenePolicy.of(c)).battle());}
    int preparedDonationCount(Cycle c,UUID owner){return Objects.requireNonNull(PreparedScenePolicy.of(c)).donated(g->preparedDetail(c,owner,g));}
    boolean preparedDonationAllowed(Cycle c,Goal g){var k=PreparedScenePolicy.of(c);return k!=null&&k.donationGoal(g)&&preparedState(c).equals("NONE")&&count(c,k.goals.getFirst())==1&&(k!=PreparedScenePolicy.RELAY||count(c,k.goals.get(1))==1);}
    boolean relayRoute(Cycle c,UUID owner,long now,int era){
        if(PreparedScenePolicy.of(c)!=PreparedScenePolicy.RELAY||!preparedOpen(c,now,era)||owner==null||!preparedState(c).equals("NONE")||count(c,c.goals().getFirst())!=1||count(c,c.goals().get(1))!=0)return false;return true;
    }
    boolean relayRouteCredit(Cycle c,UUID owner,long now,int era)throws IOException{
        if(!relayRoute(c,owner,now,era))return false;commit(q->add(q,c,c.goals().get(1),owner.toString(),"relay-route",1));return true;
    }
    int relayAttempts(Cycle c){return PreparedScenePolicy.of(c)==PreparedScenePolicy.RELAY?n(p,preparedBase(c)+"attempts"):0;}
    long relayRetry(Cycle c){return PreparedScenePolicy.of(c)==PreparedScenePolicy.RELAY?Long.parseLong(p.getProperty(preparedBase(c)+"retry","0")):0;}
    boolean relayMayBattle(Cycle c,long now){return PreparedScenePolicy.of(c)!=PreparedScenePolicy.RELAY||relayAttempts(c)<3&&now>=relayRetry(c);}

    boolean preparedInspect(Cycle c,UUID owner,long now,int era)throws IOException{
        if(!preparedOpen(c,now,era)||owner==null||!preparedState(c).equals("NONE")||count(c,c.goals().getFirst())!=0)return false;
        commit(q->add(q,c,c.goals().getFirst(),owner.toString(),PreparedScenePolicy.of(c).prefix+"-inspect",1));return true;
    }
    boolean preparedStart(Cycle c,UUID eventId,long now,int era)throws IOException{
        var k=PreparedScenePolicy.of(c);
        if(!preparedOpen(c,now,era)||eventId==null||!preparedState(c).equals("NONE")||!relayMayBattle(c,now)||!k.prepared(g->count(c,g))||count(c,k.battle())!=0)return false;
        String b=preparedBase(c);int attempts=relayAttempts(c);commit(q->{q.setProperty(b+"state","STARTED");q.setProperty(b+"event",eventId.toString());if(k==PreparedScenePolicy.RELAY)q.setProperty(b+"attempts",Integer.toString(attempts+1));});return true;
    }
    boolean preparedCombat(Cycle c,UUID eventId,String leaseId,SceneCombatRound round,long now,int era)throws IOException{
        var k=PreparedScenePolicy.of(c);
        if(!preparedOpen(c,now,era)||eventId==null||leaseId==null||leaseId.isBlank()||!preparedState(c).equals("STARTED")||!eventId.equals(preparedEvent(c))||count(c,k.battle())!=0||round==null||round.expectedMobs!=3||!round.complete())return false;
        var points=round.points();if(points.values().stream().mapToInt(Integer::intValue).sum()!=1000)throw new IllegalArgumentException("prepared scene conservation");
        String b=preparedBase(c);commit(q->{q.setProperty(b+"state","CLEARED");q.setProperty(b+"lease",leaseId);
            round.kills.forEach((mob,player)->q.setProperty(b+"kill."+mob,player.toString()));round.damage.forEach((player,units)->q.setProperty(b+"damage."+player,Integer.toString(units)));
            points.forEach((player,n)->add(q,c,k.battle(),player.toString(),k.prefix+"-combat-"+player,n));});return true;
    }
    void preparedAbort(Cycle c,UUID eventId,boolean natural,SceneCombatRound round,long now)throws IOException{
        var k=PreparedScenePolicy.of(c);if(k==null||!cycle(c.key()).filter(c::equals).isPresent()||!preparedState(c).equals("STARTED")||eventId==null||!eventId.equals(preparedEvent(c)))return;
        String b=preparedBase(c);boolean ordinary=natural&&!paused()&&pending().isEmpty();var partial=ordinary&&round!=null&&round.expectedMobs==3?round.partialPoints():Map.<UUID,Integer>of();
        if(k==PreparedScenePolicy.RELAY){int attempts=relayAttempts(c);boolean retry=attempts<3&&now+15*60000L<c.end();
            commit(q->{q.setProperty(b+"state",retry?"NONE":"ABORTED");q.setProperty(b+"retry",Long.toString(now+15*60000L));
                if(!ordinary&&!retry)q.setProperty(base(c.key())+"admin-paused","true");});return;}
        commit(q->{q.setProperty(b+"state","ABORTED");if(!ordinary)q.setProperty(base(c.key())+"admin-paused","true");partial.forEach((player,n)->add(q,c,k.battle(),player.toString(),k.prefix+"-partial-"+player,n));});
    }
    boolean preparedCanRecover(Cycle c,UUID owner,long now,int era){
        var k=PreparedScenePolicy.of(c);return preparedOpen(c,now,era)&&owner!=null&&preparedState(c).equals("CLEARED")&&count(c,k.battle())==1000&&k.prepared(g->count(c,g))&&preparedPlayerPoints(c,owner)+preparedDonationCount(c,owner)>0&&count(c,k.finalGoal())==0;
    }
    boolean preparedRecover(Cycle c,UUID owner,long now,int era)throws IOException{
        if(!preparedCanRecover(c,owner,now,era))return false;var k=PreparedScenePolicy.of(c);String b=preparedBase(c);
        commit(q->{add(q,c,k.finalGoal(),owner.toString(),k.prefix+"-recover",1);q.setProperty(b+"state","RECOVERED");});return true;
    }
    void prune(long now)throws IOException{
        String pendingKey=pending().map(Tx::key).orElse("");
        Set<String> protectedCoupons=new HashSet<>();for(CouponPending cp:pendingCoupons())protectedCoupons.add(cp.cycleKey());
        List<String> old=cycles().stream().filter(c->now>c.end+GRACE+21L*86400000&&!c.key.equals(pendingKey)&&!protectedCoupons.contains(c.key)).map(c->base(c.key)).toList();
        if(!old.isEmpty()){commit(q->q.keySet().removeIf(k->{String key=k.toString();if(old.stream().anyMatch(key::startsWith))return true;if(key.startsWith("loopbox.")){int dot=key.lastIndexOf('.');return dot>0&&q.getProperty(key,"").startsWith("DONE|")&&old.contains(base(key.substring(dot+1)));}return false;}));cache=null;for(String key:old)settlements.remove(key.substring(6,key.length()-1));}
    }
}
