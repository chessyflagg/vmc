package io.wasteland.progression;
import java.nio.file.*;
import java.time.*;
import java.util.*;
/** Durable daily attempt/repair/all-wave defense settlement using pre-existing reward format. */
public final class WorkshopDefenseLedgerCheck {
 static int n;static void ok(boolean b,String label){if(!b)throw new AssertionError(label);n++;System.out.println("PASS "+label);}
 public static void main(String[] args)throws Exception{
  var path=Files.createTempDirectory("qa-workshop-ledger").resolve("expansion.properties");var db=new ExpansionLedger(path);
  long first=Instant.parse("2026-12-31T15:55:00Z").toEpochMilli();UUID id=UUID.randomUUID(),a=UUID.randomUUID(),b=UUID.randomUUID(),outsider=UUID.randomUUID();
  String firstKey=WorkshopDefensePolicy.key(first);ok(firstKey.endsWith("2026-12-31")&&db.workshopMayStart(firstKey,first),"Beijing day key/initial availability");
  ok(db.workshopBegin(firstKey,id,first)&&!db.workshopBegin(firstKey,UUID.randomUUID(),first),"persist unique STARTED");
  db=new ExpansionLedger(path);ok(db.workshopAttempt().orElseThrow().eventId().equals(id)&&!db.workshopMayStart(firstKey,first+1000),"startup stale attempt not replayed");
  db.workshopAbort(firstKey,UUID.randomUUID(),first+1000);ok(db.workshopAttempt().orElseThrow().phase().equals("STARTED"),"wrong event abort denied");
  db.workshopAbort(firstKey,id,first+1000);
  long midnight=Instant.parse("2026-12-31T16:00:00Z").toEpochMilli();ok(!db.workshopMayStart(WorkshopDefensePolicy.key(midnight),midnight),"15-minute fail cooldown crosses midnight");
  long opened=first+DefensePlan.RETRY_MS+1001;String key=WorkshopDefensePolicy.key(opened);UUID event=UUID.randomUUID();
  ok(key.endsWith("2027-01-01")&&db.workshopBegin(key,event,opened),"next valid retry daily key");
  var plan=DefensePlan.of(0,2);var state=new B1DefenseState(plan,Set.of(a,b),opened);var round=new SceneCombatRound(Set.of(a,b),plan.total());
  long t=opened+DefensePlan.JOIN_MS;List<UUID> wave=new ArrayList<>();for(int i=0;i<plan.perWave();i++){var z=UUID.randomUUID();wave.add(z);ok(round.add(z,20),"wave1 real mob bound");}
  ok(state.startWave(t,wave,wave.getFirst()),"first exact own wave");
  for(int i=0;i<=3;i++)state.observeBreacher(t+i*1000,wave.getFirst(),true,true);
  ok(state.integrity()==2&&state.beginRepair(t+3000,b,true),"only damaged core allows repair");
  for(int i=4;i<=6;i++)state.observeRepair(t+i*1000,b,true,false);
  ok(state.integrity()==3&&state.repair().isPresent()&&state.repair().get().actor().equals(b),"actual uninterrupted repair evidence");
  for(var z:wave){round.hit(z,a,20);ok(round.kill(z,a)&&state.verifiedKill(t+7000,z),"wave1 actual kill");}
  ok(!round.complete()&&state.phase()==B1DefenseState.Phase.INTERMISSION,"wave1 no settlement");
  t+=7000+DefensePlan.NEXT_WAVE_MS;wave.clear();for(int i=0;i<plan.perWave();i++){var z=UUID.randomUUID();wave.add(z);ok(round.add(z,20),"wave2 real mob bound");}
  ok(state.startWave(t,wave,wave.getFirst()),"second exact wave");
  for(var z:wave){round.hit(z,a,20);ok(round.kill(z,a)&&state.verifiedKill(t+1000,z),"wave2 actual kill");}
  ok(round.complete()&&state.phase()==B1DefenseState.Phase.CLEARED&&state.integrity()>0,"two-wave complete");
  var settlement=state.settle(round.points());ok(settlement.points().get(a)==950&&settlement.points().get(b)==50,"one repair reallocates 50 of same 1000");
  var c=new ExpansionLedger.Cycle(key,WorkshopDefensePolicy.TITLE,"defense",opened,t+1000,0,"GRAY_BANNER",1,List.of(new ExpansionLedger.Goal("i2_defend","kill","defense-event",1000)),plan.pool(),Map.of("GRAY_BANNER",1,"BREAD",12),8,"");
  ok(!db.createCompletedWorkshopDefense(c,UUID.randomUUID(),"lease",state,round)&&db.createCompletedWorkshopDefense(c,event,"lease",state,round)&&!db.createCompletedWorkshopDefense(c,event,"lease",state,round),"atomic completion exact operation/unique receipt");
  db=new ExpansionLedger(path);ok(db.cycle(key).orElseThrow().equals(c)&&db.workshopAttempt().orElseThrow().phase().equals("DONE")&&db.complete(c),"restart reads existing defense snapshot format");
  ok(!db.workshopMayStart(key,t+2000)&&db.legacyQualified(c,a.toString())&&!db.legacyQualified(c,b.toString())&&!db.qualified(c,outsider.toString()),"once/day, repair-only not personal threshold");
  ok(db.rewardDelivery(c,b.toString()).share()!=null&&db.rewardDelivery(c,b.toString()).pack().isEmpty()&&!db.couponEligible(c,b.toString()),"repair participant shares pool only");
  var tx=db.beginClaim(c,a.toString(),t+2000).orElseThrow();ok(db.resolve(tx.id(),true)&&db.beginClaim(c,a.toString(),t+2000).isEmpty(),"native old claim idempotence");
  System.out.println("WORKSHOP_LEDGER_CHECK_PASS "+n);
 }
}
