package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;

/** Production overload, not legacy deterministic helper. Focused v3 salvage invariants. */
public final class CombatLootSalvageV3Test {
  static int checks;
  static void ok(boolean a,String m){ checks++; if(!a)throw new AssertionError(m); }
  static final Set<String> ALLOWED=Set.of("STRING","BONE","ARROW","GUNPOWDER","SPIDER_EYE","FERMENTED_SPIDER_EYE");
  static final Random R=new Random(20261227L);
  static UUID uuid(){return new UUID(R.nextLong(),R.nextLong());}
  static final UUID P=new UUID(78,91);
  static SplittableRandom oldRoll(UUID mob,UUID player,long ordinal){
    return new SplittableRandom(mob.getMostSignificantBits()^Long.rotateLeft(mob.getLeastSignificantBits(),17)^player.getMostSignificantBits()^Long.rotateLeft(player.getLeastSignificantBits(),31)^ordinal*0x9E3779B97F4A7C15L);
  }
  static List<CombatLootPolicy.Drop> oldOrdinary(String v,long n,UUID m,UUID p){
    var rng=oldRoll(m,p,n); var profile=CombatLootPolicy.profile(v); var old=new ArrayList<CombatLootPolicy.Drop>();
    if(rng.nextDouble()<.15)old.add(new CombatLootPolicy.Drop(profile.common(),profile.commonAmount()));
    if(n%profile.pityEvery()==0||rng.nextDouble()<.05)old.add(new CombatLootPolicy.Drop(profile.rare(),profile.rareAmount()));
    return old;
  }
  static List<CombatLootPolicy.Drop> oldElite(boolean boss,String v,UUID m,UUID p){
    var old=new ArrayList<CombatLootPolicy.Drop>();
    for(var x:CombatLootPolicy.forElite(boss,v)){
      if(x.material().equals("EXPERIENCE_BOTTLE"))old.add(new CombatLootPolicy.Drop(boss?"REFINED_XP_BOTTLE":"RESEARCH_XP_BOTTLE",boss?4:3));
      else if(boss&&x.material().equals("DIAMOND"))old.add(new CombatLootPolicy.Drop("DIAMOND",3));
      else old.add(x);
    }
    old.add(new CombatLootPolicy.Drop(boss?"GOLDEN_APPLE":"COOKED_BEEF",boss?1:6));
    if(oldRoll(m,p,1).nextDouble()<.25&&old.size()<6)old.add(new CombatLootPolicy.Drop(boss?"GOLD_INGOT":"AMETHYST_SHARD",boss?3:2));
    return old;
  }
  static Map<String,Integer> sums(List<CombatLootPolicy.Drop> drops){
    var x=new HashMap<String,Integer>();for(var d:drops)x.merge(d.material(),d.amount(),Integer::sum);return x;
  }
  static Map<String,Integer> delta(List<CombatLootPolicy.Drop> after,List<CombatLootPolicy.Drop> before){
    var a=sums(after);var b=sums(before);var diff=new TreeMap<String,Integer>();
    for(var e:b.entrySet())ok(a.getOrDefault(e.getKey(),0)>=e.getValue(),"old loot lost "+e);
    for(var e:a.entrySet()){
      int n=e.getValue()-b.getOrDefault(e.getKey(),0);
      if(n>0)diff.put(e.getKey(),n);
    }
    ok(diff.size()<=1,"at most one extra theme");
    ok(ALLOWED.containsAll(diff.keySet()),"only approved vanilla extras");
    ok(after.size()==a.size(),"identical materials merged");
    ok(after.size()<=6&&after.stream().allMatch(d->d.amount()<=64),"receipt bound");
    return diff;
  }
  static void ordinary(){
    for(var v:CombatLootPolicy.knownVariants()){
      var sp=CombatLootPolicy.salvageProfile(v).orElse(null);int found=0;
      Map<String,Integer> weights=new HashMap<>();
      for(int i=0;i<2000;i++){
        UUID m=uuid();var a=CombatLootPolicy.forOrdinary(v,1,m,P);
        ok(a.equals(CombatLootPolicy.forOrdinary(v,1,m,P)),"deterministic live identity");
        var d=delta(a,oldOrdinary(v,1,m,P));ok(a.size()<=3,"ordinary max three");
        if(!d.isEmpty()){
          found++;
          var e=d.entrySet().iterator().next();weights.merge(e.getKey(),1,Integer::sum);
          var o=sp.options().stream().filter(x->x.material().equals(e.getKey())).findFirst().orElseThrow();
          ok(e.getValue()>=o.min()&&e.getValue()<=o.max(),"ordinary option bounds");
        }
      }
      if(sp==null){ok(found==0,"unverified variant no additional loot");continue;}
      double got=found/2000.0;
      ok(Math.abs(got-sp.chancePercent()/100.0)<.06,"ordinary sample frequency "+v+":"+got);
      for(var o:sp.options())ok(Math.abs(weights.getOrDefault(o.material(),0)/(double)found-o.weight()/100.0)<.08,"weighted options "+v+":"+o.material());
      for(int n=1;n<=60;n++){
        long ord=(long)n*sp.pityEvery();UUID m=uuid();
        var d=delta(CombatLootPolicy.forOrdinary(v,ord,m,P),oldOrdinary(v,ord,m,P));
        ok(d.size()==1,"same ordinal pity guarantee "+v);
      }
      System.out.printf(Locale.ROOT,"ORDINARY %s expected=%d%% sampled=%.2f%% pity=%d%n",v,sp.chancePercent(),100*got,sp.pityEvery());
    }
    UUID m=uuid();ok(delta(CombatLootPolicy.forOrdinary("UNKNOWN",8,m,P),oldOrdinary("UNKNOWN",8,m,P)).isEmpty(),"unknown no theme");
  }
  static void event() {
    int eliteDouble=0,bossDouble=0,bossFull=0,bossSalvage=0;
    for(String v:CombatLootPolicy.knownVariants()){
      boolean supported=CombatLootPolicy.salvageProfile(v).isPresent();
      for(boolean boss:List.of(false,true))for(int i=0;i<300;i++){
        UUID m=uuid();var a=CombatLootPolicy.forElite(boss,v,m,P);
        ok(a.equals(CombatLootPolicy.forElite(boss,v,m,P)),"deterministic event identity");
        var old=oldElite(boss,v,m,P);var d=delta(a,old);
        if(!supported){ok(d.isEmpty(),"legacy variant unchanged");continue;}
        if(!boss)ok(d.size()==1,"elite guaranteed theme");
        if(boss&&d.isEmpty()){bossFull++;ok(sums(old).size()==6,"only full boss can omit theme");}
        if(!d.isEmpty()){
          var e=d.entrySet().iterator().next();
          int max=switch(e.getKey()){case "ARROW"->boss?20:16;case "SPIDER_EYE"->boss?6:5;case "FERMENTED_SPIDER_EYE"->boss?4:3;default->boss?16:10;};
          ok(e.getValue()<=max*2,"double bonus bounded");
          if(boss){bossSalvage++;if(e.getValue()>max)bossDouble++;}
          else if(e.getValue()>max)eliteDouble++;
        }
      }
    }
    ok(eliteDouble>0&&bossDouble>0&&bossFull>0&&bossSalvage>0,"event variety exercised");
    System.out.println("EVENT eliteObservedDouble="+eliteDouble+" bossObservedDouble="+bossDouble+" bossFull="+bossFull+" bossSalvage="+bossSalvage);
  }
  static void roam() {
    var roles=List.of("merchant","medic","engineer","explorer");
    for(var role:roles){
      var c=NativeRoamingEncounter.roleCycle(123456L,1,role,"QA","s,1,72,1","100,72,100,12");
      ok(c.coupons()==6&&c.end()-c.start()==30*60000L&&c.pack().containsKey(c.display()),"roaming old bounds");
      switch(role){
        case "merchant" -> ok(c.pack().get("STRING")==4&&c.pack().get("BONE")==4&&c.bonusPool().get("ARROW")==8,"merchant pack");
        case "medic" -> ok(c.pack().get("STRING")==6&&c.pack().get("SPIDER_EYE")==2&&c.bonusPool().get("FERMENTED_SPIDER_EYE")==4,"medic pack");
        case "engineer" -> ok(c.pack().get("STRING")==6&&c.pack().get("GUNPOWDER")==3&&c.bonusPool().get("STRING")==16,"engineer pack");
        case "explorer" -> ok(c.pack().get("ARROW")==8&&c.pack().get("STRING")==4&&c.bonusPool().get("GUNPOWDER")==4,"explorer pack");
      }
    }
  }
  public static void main(String[] args)throws Exception{
    ordinary();event();roam();
    ok(CombatLootPolicy.DAILY_CAP_DEFAULT==40&&CombatLootPolicy.ELITE_DAILY_CAP_DEFAULT==12,"existing caps unchanged");
    ok(CombatLootPolicy.MIN_PLAYER_DAMAGE_SHARE==.6&&CombatLootPolicy.ELITE_POINT_COST==2&&CombatLootPolicy.BOSS_POINT_COST==4,"existing eligibility weights unchanged");
    System.out.println("SALVAGE_V3_PASS assertions="+checks);
  }
}
