package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;
public final class EventUpgradeCandidateTest {
 static int n; static void ok(boolean x){n++;if(!x)throw new AssertionError("check "+n);}
 public static void main(String[] a)throws Exception {
  UUID a1=UUID.randomUUID(),a2=UUID.randomUUID(),afk=UUID.randomUUID();
  var round=new DefensePlan.Round(DefensePlan.of(0,3),Set.of(a1,a2,afk));
  for(int w=0;w<round.plan.waves();w++){
   List<UUID> mobs=new ArrayList<>();for(int i=0;i<round.plan.perWave();i++)mobs.add(UUID.randomUUID());
   ok(round.next(mobs)); for(UUID id:mobs){round.recordDamage(id,a1,18);round.recordDamage(id,a2,2);ok(round.killed(id,a2));round.recordDamage(id,a2,1000);round.recordDamage(id,afk,1000);ok(!round.killed(id,a2));}
  }
  var capRound=new DefensePlan.Round(DefensePlan.of(0,1),Set.of(a1));
  UUID capMob=UUID.randomUUID(),capOther=UUID.randomUUID();
  ok(capRound.next(List.of(capMob,capOther)));capRound.recordDamage(capMob,afk,200);capRound.recordDamage(capMob,a1,-1);capRound.recordDamage(capMob,a1,Double.NaN);
  ok(capRound.damageUnits.isEmpty());capRound.recordDamage(capMob,a1,1e9);capRound.recordDamage(capMob,a1,1e9);
  ok(capRound.damageUnits.get(a1)==io.wasteland.progression.season.SeasonDefenseReceipt.MAX_DAMAGE_PER_MOB);
  ok(capRound.mobDamageUnits.get(capMob)==io.wasteland.progression.season.SeasonDefenseReceipt.MAX_DAMAGE_PER_MOB);
  var points=round.rewardPoints();ok(points.get(a1)==630);ok(points.get(a2)==370);ok(!points.containsKey(afk));ok(points.values().stream().mapToInt(Integer::intValue).sum()==1000);
  Path f=Files.createTempDirectory("event-upgrade").resolve("ledger.properties");
  var l=new ExpansionLedger(f);
  var c=new ExpansionLedger.Cycle("defense-v2","test","defense",1,2,0,"BREAD",1,List.of(new ExpansionLedger.Goal("i2_defend","kill","defense-event",1000)),Map.of("IRON_INGOT",20),Map.of("BREAD",5),8L,"");
  ok(l.createCompletedDefensePoints(c,round));ok(l.complete(c));ok(!l.createCompletedDefensePoints(c,round));ok(l.rewardDelivery(c,a1.toString()).share().score().intValue()==63);
  ok(l.rewardDelivery(c,a2.toString()).share().score().intValue()==37);ok(l.rewardDelivery(c,afk.toString()).pack().isEmpty());ok(!l.couponEligible(c,afk.toString()));
  l=new ExpansionLedger(f);ok(l.cycle(c.key()).orElseThrow().equals(c));ok(l.rewardDelivery(c,a1.toString()).bonus().get("IRON_INGOT")==13);
  var legacy=new ExpansionLedger.Cycle("legacy-incident","legacy","incident",10,10000,0,"BREAD",1,List.of(new ExpansionLedger.Goal("visit","visit","1,2,3,8",1),new ExpansionLedger.Goal("kill","kill","managed",2)),Map.of("IRON_INGOT",12),Map.of("BREAD",2),3L,"");
  ok(l.create(legacy));var changedLegacy=new ExpansionLedger.Cycle(legacy.key(),"new template","incident",10,2700010,0,"BREAD",1,List.of(new ExpansionLedger.Goal("i2_visit","visit","1,2,3,8",1)),Map.of("IRON_INGOT",12),Map.of("BREAD",5),6L,"");
  byte[] frozen=Files.readAllBytes(f);ok(!l.create(changedLegacy));ok(Arrays.equals(frozen,Files.readAllBytes(f)));ok(l.cycle(legacy.key()).orElseThrow().end()==10000);ok(l.creditBatch(List.of(new ExpansionLedger.Credit(legacy.key(),"visit",a1.toString(),"v1",1),new ExpansionLedger.Credit(legacy.key(),"kill",a2.toString(),"k1",2)),20,0)==3);ok(l.legacyQualified(legacy,a1.toString()));ok(l.couponEligible(legacy,a1.toString()));
  var fresh=new ExpansionLedger.Cycle("new-incident","fresh","incident",10,10000,0,"BREAD",1,List.of(new ExpansionLedger.Goal("i2_visit","visit","1,2,3,8",1),new ExpansionLedger.Goal("i2_kill","kill","managed_local",2)),Map.of("IRON_INGOT",12),Map.of("BREAD",2),6L,"");
  ok(l.create(fresh));ok(l.creditBatch(List.of(new ExpansionLedger.Credit(fresh.key(),"i2_visit",a1.toString(),"v2",1),new ExpansionLedger.Credit(fresh.key(),"i2_kill",a2.toString(),"k2",2)),20,0)==3);
  ok(l.complete(fresh));ok(!l.legacyQualified(fresh,a1.toString()));ok(l.rewardDelivery(fresh,a1.toString()).eligible());ok(!l.couponEligible(fresh,a1.toString()));ok(l.couponEligible(fresh,a2.toString()));
  var tx=l.beginClaim(fresh,a1.toString(),21).orElseThrow();ok(l.resolve(tx.id(),true));ok(!l.beginCouponClaim(fresh,a1.toString()));ok(l.beginClaim(fresh,a1.toString(),22).isEmpty());
  l=new ExpansionLedger(f);ok(l.cycle(legacy.key()).orElseThrow().equals(legacy));ok(l.couponEligible(legacy,a1.toString()));ok(!l.couponEligible(fresh,a1.toString()));ok(l.receipt(fresh,a1.toString()).equals("DONE"));
  Files.delete(f);Files.delete(f.getParent());
  System.out.println("EVENT_UPGRADE_CANDIDATE_PASS checks="+n);
 }
}
