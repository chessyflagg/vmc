package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
public final class EventUpgradeCompatibilityTest {
 static final UUID LEAD=UUID.fromString("00000000-0000-1000-8000-000000000001"), ASSIST=UUID.fromString("00000000-0000-1000-8000-000000000002"), MINOR=UUID.fromString("00000000-0000-1000-8000-000000000003"), AFK=UUID.fromString("00000000-0000-1000-8000-000000000004");
 static int n; static void ok(boolean x){n++;if(!x)throw new AssertionError("compat check "+n);}
 static ExpansionLedger.Cycle cycle(ExpansionLedger l,String k){return l.cycle(k).orElseThrow();}
 static void claim(ExpansionLedger l,ExpansionLedger.Cycle c,UUID p)throws Exception{var tx=l.beginClaim(c,p.toString(),100).orElseThrow();ok(l.resolve(tx.id(),true));}
 static ExpansionLedger.Cycle roam(long now){return NativeRoamingEncounter.roleCycle(now,1,"merchant","QA","s,1,72,1",null);}
 public static void main(String[] args)throws Exception {
  String mode=args[0];Path f=Path.of(args[1]);var l=new ExpansionLedger(f);
  ok(EventUpgradePolicy.createV2()!=mode.equals("rollback"));
  if(mode.equals("forward")){
   var c=new ExpansionLedger.Cycle("new-defense","test","defense",1,1000,0,"BREAD",1,List.of(new ExpansionLedger.Goal("i2_defend","kill","defense-event",1000)),Map.of("IRON_INGOT",100),Map.of("BREAD",5),8L,"");
   var r=new DefensePlan.Round(DefensePlan.of(0,4),Set.of(LEAD,ASSIST,MINOR,AFK));
   for(int w=0;w<r.plan.waves();w++){List<UUID> mobs=new ArrayList<>();for(int i=0;i<r.plan.perWave();i++)mobs.add(UUID.randomUUID());ok(r.next(mobs));for(UUID m:mobs){r.recordDamage(m,LEAD,12);r.recordDamage(m,ASSIST,6);r.recordDamage(m,MINOR,2);ok(r.killed(m,LEAD));}}
   ok(r.rewardPoints().equals(Map.of(LEAD,720,ASSIST,210,MINOR,70)));ok(l.createCompletedDefensePoints(c,r));ok(l.legacyQualified(c,LEAD.toString()));ok(l.legacyQualified(c,ASSIST.toString()));ok(!l.legacyQualified(c,MINOR.toString()));ok(!l.couponEligible(c,AFK.toString()));
   claim(l,c,LEAD);ok(l.beginCouponClaim(c,LEAD.toString()));ok(l.couponStatus(c,LEAD.toString()).equals("IN_FLIGHT"));
   var active=new ExpansionLedger.Cycle("new-incident","active","incident",10,2700010,0,"BREAD",1,List.of(new ExpansionLedger.Goal("i2_visit","visit","1,2,3,8",1),new ExpansionLedger.Goal("i2_kill","kill","managed_local",2)),Map.of("IRON_INGOT",12),Map.of("BREAD",2),6L,"");
   ok(l.create(active));ok(l.creditBatch(List.of(new ExpansionLedger.Credit(active.key(),"i2_visit",MINOR.toString(),"v1",1)),20,0)==1);ok(!l.complete(active));ok(l.open(active,50,0));
   var legacy=new ExpansionLedger.Cycle("legacy-incident","legacy","incident",10,1800010,0,"BREAD",1,List.of(new ExpansionLedger.Goal("visit","visit","1,2,3,8",1)),Map.of("IRON_INGOT",4),Map.of("BREAD",2),3L,"");ok(l.create(legacy));ok(l.creditBatch(List.of(new ExpansionLedger.Credit(legacy.key(),"visit",MINOR.toString(),"legacyv",1)),20,0)==1);ok(l.couponEligible(legacy,MINOR.toString()));
   var roam=roam(30);ok(roam.end()-roam.start()==2700000&&roam.pack().get("EXPERIENCE_BOTTLE")==4&&roam.goals().getFirst().id().startsWith("i2_"));ok(l.create(roam));
  }else if(mode.equals("rollback")){
   var c=cycle(l,"new-defense");ok(c.goals().getFirst().type().equals("kill"));ok(ExpansionLedger.defenseScoreGoal(c.goals().getFirst()));ok(l.complete(c));ok(l.receipt(c,LEAD.toString()).equals("DONE"));ok(l.couponStatus(c,LEAD.toString()).equals("IN_FLIGHT"));ok(l.beginClaim(c,LEAD.toString(),100).isEmpty());
   ok(l.rewardDelivery(c,ASSIST.toString()).pack().get("BREAD")==5);ok(l.rewardDelivery(c,MINOR.toString()).pack().isEmpty());ok(l.rewardDelivery(c,MINOR.toString()).bonus().get("IRON_INGOT")==7);ok(!l.couponEligible(c,MINOR.toString()));
   claim(l,c,ASSIST);ok(l.beginCouponClaim(c,ASSIST.toString()));ok(l.finishCouponClaim(c,ASSIST.toString()));claim(l,c,MINOR);ok(!l.beginCouponClaim(c,MINOR.toString()));ok(new LoopRewardCoupons(l,null,true).claim(c.key(),MINOR).code()==LoopRewardCoupons.Code.NOT_APPLICABLE);
   var active=cycle(l,"new-incident");ok(active.end()==2700010&&l.open(active,50,0));ok(l.creditBatch(List.of(new ExpansionLedger.Credit(active.key(),"i2_kill",ASSIST.toString(),"k1",2)),50,0)==2);ok(l.complete(active));ok(!l.couponEligible(active,MINOR.toString()));ok(l.couponEligible(active,ASSIST.toString()));claim(l,active,MINOR);ok(!l.beginCouponClaim(active,MINOR.toString()));
   var legacy=cycle(l,"legacy-incident");ok(l.couponEligible(legacy,MINOR.toString()));claim(l,legacy,MINOR);
   var oldRoam=cycle(l,"roam-30");ok(oldRoam.end()-oldRoam.start()==2700000&&oldRoam.pack().get("EXPERIENCE_BOTTLE")==4&&oldRoam.goals().getFirst().id().startsWith("i2_"));
   var generated=roam(4000000);ok(generated.end()-generated.start()==1800000&&!generated.pack().containsKey("EXPERIENCE_BOTTLE")&&!generated.goals().getFirst().id().startsWith("i2_"));ok(l.create(generated));
   var legacyDef=new ExpansionLedger.Cycle("old-defense","old","defense",1,1000,0,"BREAD",1,List.of(new ExpansionLedger.Goal("defend","kill","defense-event",2)),Map.of("IRON_INGOT",4),Map.of("BREAD",2),3L,"");
   ok(l.createCompletedDefense(legacyDef,Map.of(UUID.randomUUID(),ASSIST,UUID.randomUUID(),ASSIST)));ok(l.couponEligible(legacyDef,ASSIST.toString()));
  }else if(mode.equals("reenable")){
   var c=cycle(l,"new-defense");ok(l.receipt(c,LEAD.toString()).equals("DONE")&&l.couponStatus(c,LEAD.toString()).equals("IN_FLIGHT"));ok(l.receipt(c,ASSIST.toString()).equals("DONE")&&l.couponStatus(c,ASSIST.toString()).equals("DONE"));ok(l.receipt(c,MINOR.toString()).equals("DONE")&&!l.couponEligible(c,MINOR.toString()));
   ok(l.beginClaim(c,ASSIST.toString(),100).isEmpty());ok(!l.beginCouponClaim(c,ASSIST.toString()));ok(!l.beginCouponClaim(c,MINOR.toString()));
   var active=cycle(l,"new-incident");ok(active.end()==2700010&&l.complete(active)&&l.receipt(active,MINOR.toString()).equals("DONE")&&!l.couponEligible(active,MINOR.toString()));
   ok(l.receipt(cycle(l,"legacy-incident"),MINOR.toString()).equals("DONE"));
   var legacyRoam=cycle(l,"roam-4000000");ok(legacyRoam.end()-legacyRoam.start()==1800000&&!legacyRoam.pack().containsKey("EXPERIENCE_BOTTLE"));
   ok(l.couponEligible(cycle(l,"old-defense"),ASSIST.toString()));
  }else throw new IllegalArgumentException("mode");
  System.out.println("EVENT_COMPAT_"+mode.toUpperCase()+"_PASS checks="+n);
 }
}
