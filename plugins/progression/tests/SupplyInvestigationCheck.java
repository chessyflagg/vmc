package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
/** Real persistent ledger, pure phase and evidence checks (does not touch production directory). */
public final class SupplyInvestigationCheck {
 static int n;static void ok(boolean b,String s){if(!b)throw new AssertionError(s);n++;System.out.println("PASS "+s);}
 static ExpansionLedger.Cycle cycle(String key,long now){
  return ActivityPolicy.freeze(new ExpansionLedger.Cycle(key,SupplyInvestigationPolicy.TITLE,"incident",now-1000,now+100000,0,
   "TORCH",8,List.of(new ExpansionLedger.Goal("i2_clue","action",SupplyInvestigationPolicy.NEAR,1),new ExpansionLedger.Goal("i2_intercept","combat",SupplyInvestigationPolicy.ARENA,1000),new ExpansionLedger.Goal("i2_recover","action",SupplyInvestigationPolicy.NEAR,1)),
   Map.of("IRON_INGOT",16),Map.of("BREAD",8),6,""),SupplyInvestigationPolicy.TEMPLATE);
 }
 public static void main(String[] args)throws Exception{
  var dir=Files.createTempDirectory("p2-a1-check");var path=dir.resolve("expansion.properties");var db=new ExpansionLedger(path);long now=System.currentTimeMillis();
  UUID a=UUID.randomUUID(),b=UUID.randomUUID(),outsider=UUID.randomUUID(),event=UUID.randomUUID();
  var c=cycle("qa-case",now);ok(SupplyInvestigationPolicy.isCycle(c)&&ActivityPolicy.V2.equals(c.policy()),"strict v2 frozen");
  var old=ActivityPolicy.freeze(new ExpansionLedger.Cycle("old","营地巡查 · 失联路标","incident",now-1000,now+100000,0,"TORCH",8,List.of(new ExpansionLedger.Goal("i2_memorial","visit","10,73,12,6",1),new ExpansionLedger.Goal("i2_signal","visit","36,72,36,8",1),new ExpansionLedger.Goal("i2_infected","kill","managed_local",4)),Map.of("BREAD",16),Map.of("TORCH",12),6,""),"roadwatch");
  ok(db.create(old)&&db.create(c)&&!db.create(c),"immutable old/new cycle keys");
  ok(db.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),"i2_clue",a.toString(),"fake",1),new ExpansionLedger.Credit(c.key(),"i2_intercept",a.toString(),"fake2",1000)),now,0)==0,"ordinary credit cannot spoof action/combat");
  ok(!db.supplyStart(c,event,now,0)&&!db.supplyRecover(c,a,now,0),"out-of-order phase rejected");
  ok(db.supplyClue(c,a,now,0)&&!db.supplyClue(c,b,now,0),"one clue receipt");
  ok(db.supplyStart(c,event,now,0)&&!db.supplyStart(c,UUID.randomUUID(),now,0),"one slot start durable");
  var round=new SupplyInvestigationRound(Set.of(a,b));var z1=UUID.randomUUID();var z2=UUID.randomUUID();var z3=UUID.randomUUID();
  ok(round.add(z1,30)&&round.add(z2,20)&&round.add(z3,20)&&!round.add(UUID.randomUUID(),20),"fixed 3 bounded enemies");
  round.hit(z1,outsider,30);ok(round.damage.isEmpty()&&!round.kill(z1,outsider),"invalid participant ignored");
  round.hit(z1,a,100);round.hit(z1,b,100);ok(round.damage.get(a)==3000&&!round.damage.containsKey(b),"per-mob effective HP cap");
  ok(round.kill(z1,a)&&!round.kill(z1,a),"actual kill one time");
  round.hit(z2,b,20);ok(round.kill(z2,b),"player two kill");
  round.hit(z3,b,20);ok(round.kill(z3,b)&&round.complete(),"battle complete");
  ok(round.points().values().stream().mapToInt(Integer::intValue).sum()==1000&&round.points().get(a)==400&&round.points().get(b)==600,"70/30 contribution conserved");
  ok(!db.supplyCombat(c,UUID.randomUUID(),"lease",round,now,0)&&db.supplyCombat(c,event,"lease",round,now,0)&&!db.supplyCombat(c,event,"lease",round,now,0),"event receipt replay rejected");
  db=new ExpansionLedger(path);ok(db.cycle(old.key()).orElseThrow().equals(old)&&db.cycle(c.key()).orElseThrow().equals(c)&&db.supplyState(c).equals("CLEARED"),"restart preserves frozen snapshots/phase");
  ok(!db.supplyRecover(c,outsider,now,0)&&db.supplyRecover(c,a,now,0)&&!db.supplyRecover(c,b,now,0)&&db.complete(c),"only combat contributor can recover once");
  ok(db.legacyQualified(c,a.toString())&&db.legacyQualified(c,b.toString())&&!db.qualified(c,outsider.toString()),"personal entitlement threshold");
  var tx=db.beginClaim(c,a.toString(),now).orElseThrow();ok(db.resolve(tx.id(),true)&&db.beginClaim(c,a.toString(),now).isEmpty(),"reward idempotent");
  var fail=cycle("qa-fail",now);db.create(fail);db.supplyClue(fail,a,now,0);db.supplyStart(fail,event,now,0);
  var partial=new SupplyInvestigationRound(Set.of(a));partial.add(z1,30);partial.add(z2,20);partial.add(z3,20);partial.hit(z1,a,30);partial.kill(z1,a);
  ok(partial.partialPoints().get(a)==400,"partial combat bounded and proportional");
  db.supplyAbort(fail,event,true,partial,now);ok(db.supplyState(fail).equals("ABORTED")&&!db.complete(fail)&&!db.supplyStart(fail,UUID.randomUUID(),now,0)&&db.claimableFailure(fail,a,now+100001),"natural withdrawal compensation once");
  var safe=cycle("qa-safe",now);db.create(safe);db.supplyClue(safe,a,now,0);db.supplyStart(safe,event,now,0);db.pause(true);db.supplyAbort(safe,event,true,partial,now);db.pause(false);
  ok(db.supplyState(safe).equals("ABORTED")&&!db.claimableFailure(safe,a,now+100001),"safety/admin pause terminal and noncompensated");
  System.out.println("SUPPLY_INVESTIGATION_CHECK_PASS "+n);
 }
}
