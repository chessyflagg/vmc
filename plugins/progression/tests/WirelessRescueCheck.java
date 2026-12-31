package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
/** A2 representative durable phases, actual contribution arithmetic, and pure medic limits. */
public final class WirelessRescueCheck {
 static int n;static void ok(boolean b,String s){if(!b)throw new AssertionError(s);n++;System.out.println("PASS "+s);}
 static ExpansionLedger.Cycle cycle(String k,long now){
  var g=WirelessRescuePolicy.goals();return ActivityPolicy.freeze(new ExpansionLedger.Cycle(k,WirelessRescuePolicy.TITLE,"incident",now-1000,now+10000,0,"BREAD",5,g,Map.of("BREAD",16,"COAL",12,"COPPER_INGOT",8,"TORCH",16,"EXPERIENCE_BOTTLE",8,"STRING",4),Map.of("BREAD",8,"TORCH",12,"COAL",6,"COOKED_BEEF",4,"EXPERIENCE_BOTTLE",5,"STRING",2,"BONE",2,"GLASS_BOTTLE",4,"HONEY_BOTTLE",1),6,""),WirelessRescuePolicy.TEMPLATE);
 }
 static SceneCombatRound battle(UUID a,UUID b){
  var r=new SceneCombatRound(Set.of(a,b),3);UUID z1=UUID.randomUUID(),z2=UUID.randomUUID(),z3=UUID.randomUUID();
  if(!r.add(z1,20)||!r.add(z2,20)||!r.add(z3,20))throw new AssertionError("spawn");
  r.hit(z1,a,18);r.hit(z1,b,10); // healed HP contributes at most 20 in total; second receives only 2.
  if(!r.kill(z1,b))throw new AssertionError("kill");
  r.hit(z2,a,20);if(!r.kill(z2,a))throw new AssertionError("kill");
  r.hit(z3,b,20);if(!r.kill(z3,b))throw new AssertionError("kill");return r;
 }
 public static void main(String[] args)throws Exception{
  Path path=Files.createTempDirectory("rescue-check-").resolve("expansion.properties");var db=new ExpansionLedger(path);long now=System.currentTimeMillis();
  UUID a=UUID.randomUUID(),b=UUID.randomUUID(),donor=UUID.randomUUID(),outsider=UUID.randomUUID(),event=UUID.randomUUID();
  var c=cycle("qa-wireless",now);var old=SupplyInvestigationCheck.cycle("qa-a1-frozen",now);var goals=c.goals();var food=goals.get(2);var medicine=goals.get(3);
  ok(SceneKind.of(c)==SceneKind.RESCUE&&SceneKind.of(old)==SceneKind.SUPPLY,"two distinct strict v2 contracts");
  ok(c.weights().equals(WirelessRescuePolicy.weights()),"phase weights 15/45/12/13/15");
  try{new ExpansionLedger.Cycle("bad","wrong","incident",c.start(),c.end(),0,"BREAD",5,c.goals(),c.bonusPool(),c.pack(),c.coupons(),"",c.policy(),c.weights());throw new AssertionError("wrong title accepted");}catch(IllegalArgumentException expected){n++;}
  ok(db.create(c)&&db.create(old)&&!db.create(c),"frozen A1 and A2 unchanged, unique slot");
  ok(db.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),goals.get(0).id(),a.toString(),"fake",1),new ExpansionLedger.Credit(c.key(),goals.get(1).id(),a.toString(),"fake2",1000)),now,0)==0&&db.reserve(c,food,a.toString(),8,now,0).isEmpty(),"no generic phase/donation bypass");
  ok(!db.rescueStart(c,event,now,0)&&!db.rescueEvacuate(c,a,now,0),"out-of-order rejected");
  ok(db.rescueSignal(c,a,now,0)&&!db.rescueSignal(c,b,now,0)&&db.rescueStart(c,event,now,0)&&!db.rescueStart(c,UUID.randomUUID(),now,0),"actual signal then unique event");
  ok(db.reserve(c,medicine,donor.toString(),4,now,0).isEmpty(),"cannot donate before fight");
  var round=battle(a,b);ok(round.complete()&&round.damage.get(a)==3800&&round.damage.get(b)==2200,"healed duplicate HP cannot inflate contribution");
  ok(round.points().values().stream().mapToInt(Integer::intValue).sum()==1000&&round.points().get(a)==543&&round.points().get(b)==457,"shared actual damage and kill score 1000 conserved");
  ok(!db.rescueCombat(c,UUID.randomUUID(),"lease",round,now,0)&&db.rescueCombat(c,event,"lease",round,now,0)&&!db.rescueCombat(c,event,"lease",round,now,0)&&db.rescueState(c).equals("CLEARED"),"exact battle receipt once");
  ok(!db.rescueEvacuate(c,a,now,0),"evacuation blocked missing real supplies");
  var bad=new ExpansionLedger.Goal(food.id(),"donate","BREAD",8);ok(db.reserve(c,bad,donor.toString(),8,now,0).isEmpty(),"forged same-id material denied at ledger");
  var pending=db.reserve(c,food,donor.toString(),4,now,0).orElseThrow();db=new ExpansionLedger(path);
  ok(db.pending().orElseThrow().equals(pending)&&db.count(c,food)==0&&db.resolve(pending.id(),false)&&db.count(c,food)==0,"restart pending rollback no invented donation");
  pending=db.reserve(c,food,donor.toString(),4,now,0).orElseThrow();db=new ExpansionLedger(path);ok(db.resolve(pending.id(),true)&&!db.resolve(pending.id(),true)&&db.count(c,food)==4,"restart applied donation exactly once");
  var more=db.reserve(c,food,b.toString(),99,now,0).orElseThrow();ok(more.amount()==4&&db.resolve(more.id(),true)&&db.reserve(c,food,b.toString(),1,now,0).isEmpty(),"food split and remaining cap");
  var meds=db.reserve(c,medicine,a.toString(),4,now,0).orElseThrow();ok(db.resolve(meds.id(),true)&&db.rescueState(c).equals("STABILIZED")&&db.count(c,medicine)==4,"last material atomically stabilizes");
  db=new ExpansionLedger(path);ok(db.cycle(c.key()).orElseThrow().equals(c)&&db.cycle(old.key()).orElseThrow().equals(old)&&db.rescueState(c).equals("STABILIZED"),"restart keeps A1 immutable and A2 stabilized");
  ok(!db.rescueEvacuate(c,outsider,now,0)&&db.rescueEvacuate(c,donor,now,0)&&!db.rescueEvacuate(c,a,now,0)&&db.complete(c),"non-fighter donor eligible; outsider/repeat denied");
  ok(db.legacyQualified(c,a.toString())&&db.legacyQualified(c,b.toString())&&db.legacyQualified(c,donor.toString())&&!db.qualified(c,outsider.toString()),"actual collaborative base and shared entitlement");
  var tx=db.beginClaim(c,donor.toString(),now).orElseThrow();ok(db.resolve(tx.id(),true)&&db.beginClaim(c,donor.toString(),now).isEmpty(),"native claim receipt exact once");
  var stopped=cycle("qa-rescue-stop",now);db.create(stopped);db.rescueSignal(stopped,a,now,0);db.rescueStart(stopped,event,now,0);
  db.rescueAbort(stopped,event,false,round,now);ok(db.rescueState(stopped).equals("ABORTED")&&!db.claimableFailure(stopped,a,now+10001)&&!db.rescueStart(stopped,event,now,0),"safety abort noncompensated/no replay");
  var partial=cycle("qa-rescue-natural",now);db.create(partial);db.rescueSignal(partial,a,now,0);db.rescueStart(partial,event,now,0);var rr=new SceneCombatRound(Set.of(a),3);
  var x=UUID.randomUUID();rr.add(x,20);rr.add(UUID.randomUUID(),20);rr.add(UUID.randomUUID(),20);rr.hit(x,a,20);rr.kill(x,a);
  db.rescueAbort(partial,event,true,rr,now);ok(db.count(partial,partial.goals().get(1))>0&&db.count(partial,partial.goals().get(1))<1000&&db.claimableFailure(partial,a,now+10001),"natural departure partial bounded compensation");
  var med=UUID.randomUUID();var m1=UUID.randomUUID();var m2=UUID.randomUUID();var far=UUID.randomUUID();var down=UUID.randomUUID();
  var pulse=new RescueMedicPulse(0);List<RescueMedicPulse.Sample> samples=List.of(new RescueMedicPulse.Sample(med,true,0,0,0,19,20),
   new RescueMedicPulse.Sample(m1,false,1,0,0,5,20),new RescueMedicPulse.Sample(m2,false,0,0,5,8,20),
   new RescueMedicPulse.Sample(far,false,7,0,0,1,20),new RescueMedicPulse.Sample(down,false,1,0,1,0,20));
  ok(pulse.due(5999,samples).isEmpty()&&pulse.due(6000,samples).equals(List.of(m1,m2)),"medic bounded by time/range and no self or resurrection");
  ok(pulse.due(6001,samples).isEmpty()&&pulse.due(35000,samples).size()==2&&pulse.pulses()==2,"lag no catchup");
  ok(pulse.due(41000,samples).size()==2&&pulse.due(99999,samples).isEmpty()&&pulse.pulses()==3,"3 pulses at most 6HP");
  var deadMedic=new RescueMedicPulse(0);ok(deadMedic.due(6000,samples.subList(1,samples.size())).isEmpty(),"no medic no heals");
  System.out.println("WIRELESS_RESCUE_CHECK_PASS "+n);
 }
}
