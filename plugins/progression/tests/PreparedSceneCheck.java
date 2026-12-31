package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
/** Exact B2/B3 frozen contracts and native receipt state; no player/server data. */
public final class PreparedSceneCheck{
 static int checks;static void ok(boolean b,String s){if(!b)throw new AssertionError(s);checks++;System.out.println("PASS "+s);}
 static ExpansionLedger.Cycle cycle(String id,PreparedScenePolicy k,long now){
  return ActivityPolicy.freeze(new ExpansionLedger.Cycle(id,k.title,"incident",now-1000,now+45000,k.era,"COAL",6,k.goals,Map.of("IRON_INGOT",24,"COAL",16,"REDSTONE",16),Map.of("COAL",8,"TORCH",12),0,""),k.template);
 }
 static SceneCombatRound round(UUID a){
  var r=new SceneCombatRound(Set.of(a),3);for(int i=0;i<3;i++){var z=UUID.randomUUID();if(!r.add(z,20))throw new AssertionError("add");r.hit(z,a,20);if(!r.kill(z,a))throw new AssertionError("kill");}return r;
 }
 static void donate(ExpansionLedger db,ExpansionLedger.Cycle c,ExpansionLedger.Goal g,UUID owner,int amount,long now)throws Exception{
  var tx=db.reserve(c,g,owner.toString(),amount,now,c.era()).orElseThrow();if(!db.resolve(tx.id(),true))throw new AssertionError("donate");}
 static void prepare(ExpansionLedger db,ExpansionLedger.Cycle c,UUID owner,long now)throws Exception{
  if(!db.preparedInspect(c,owner,now,c.era()))throw new AssertionError("inspect");for(var g:c.goals())if(g.type().equals("donate"))donate(db,c,g,owner,g.target(),now);
 }
 public static void main(String[] args)throws Exception{
  Path path=Files.createTempDirectory("prepared-scene-check-").resolve("expansion.properties");long now=System.currentTimeMillis();var db=new ExpansionLedger(path);
  UUID a=UUID.randomUUID(),b=UUID.randomUUID(),out=UUID.randomUUID(),ev=UUID.randomUUID();
  for(var k:List.of(PreparedScenePolicy.GRID,PreparedScenePolicy.FROST)){
   var c=cycle("qa-"+k.prefix,k,now);ok(PreparedScenePolicy.of(c)==k&&c.weights().equals(k.weights)&&SceneKind.of(c).prepared()==k,"exact "+k.prefix+" frozen identity and weights");
   ok(db.create(c)&&!db.create(c),"unique "+k.prefix+" slot");
   var first=c.goals().getFirst();var donation=c.goals().get(1);
   ok(db.reserve(c,donation,b.toString(),4,now,k.era).isEmpty()&&!db.preparedStart(c,ev,now,k.era)&&!db.preparedRecover(c,a,now,k.era),"no phase skipping");
   ok(db.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),first.id(),a.toString(),"fake",1),new ExpansionLedger.Credit(c.key(),k.battle().id(),a.toString(),"fake2",1000)),now,k.era)==0,"no generic action/combat credit");
   ok(db.preparedInspect(c,a,now,k.era)&&!db.preparedInspect(c,b,now,k.era)&&!db.preparedStart(c,ev,now,k.era),"only one inspection then materials");
   var bad=new ExpansionLedger.Goal(donation.id(),"donate","BREAD",donation.target());ok(db.reserve(c,bad,b.toString(),4,now,k.era).isEmpty(),"forged material blocked");
   var tx=db.reserve(c,donation,b.toString(),4,now,k.era).orElseThrow();db=new ExpansionLedger(path);
   ok(db.pending().orElseThrow().equals(tx)&&db.resolve(tx.id(),false)&&db.count(c,donation)==0,"pending rollback after restart");
   tx=db.reserve(c,donation,b.toString(),4,now,k.era).orElseThrow();db=new ExpansionLedger(path);
   ok(db.resolve(tx.id(),true)&&!db.resolve(tx.id(),true)&&db.count(c,donation)==4,"pending applied once after restart");
   for(var g:c.goals())if(g.type().equals("donate")&&db.count(c,g)<g.target())donate(db,c,g,b,999,now);
   ok(db.preparedDonationCount(c,b)>=4&&db.preparedStart(c,ev,now,k.era)&&!db.preparedStart(c,ev,now,k.era),"all real materials then one battle");
   ok(db.reserve(c,donation,b.toString(),4,now,k.era).isEmpty()&&!db.preparedCombat(c,UUID.randomUUID(),"lease",round(a),now,k.era),"no post-start donation or forged battle token");
   ok(db.preparedCombat(c,ev,"lease",round(a),now,k.era)&&!db.preparedCombat(c,ev,"lease",round(a),now,k.era)&&db.preparedState(c).equals("CLEARED"),"actual bounded battle receipt once");
   db=new ExpansionLedger(path);ok(db.cycle(c.key()).orElseThrow().equals(c)&&db.preparedState(c).equals("CLEARED"),"durable cleared state after restart");
   ok(!db.preparedRecover(c,out,now,k.era)&&db.preparedRecover(c,b,now,k.era)&&!db.preparedRecover(c,a,now,k.era),"support-only material donor closes; outsider/repeat denied");
   ok(db.complete(c)&&db.legacyQualified(c,a.toString())&&db.legacyQualified(c,b.toString())&&!db.qualified(c,out.toString()),"real fighters/donors qualify");
   var claim=db.beginClaim(c,b.toString(),now).orElseThrow();ok(db.resolve(claim.id(),true)&&db.beginClaim(c,b.toString(),now).isEmpty(),"one native personal claim");
   var stop=cycle("qa-"+k.prefix+"-stop",k,now);db.create(stop);prepare(db,stop,b,now);db.preparedStart(stop,ev,now,k.era);db.preparedAbort(stop,ev,false,null,now);
   ok(db.preparedState(stop).equals("ABORTED")&&!db.claimableFailure(stop,b,now+46000)&&!db.preparedStart(stop,ev,now,k.era),"safety abort terminal no compensation");
   var natural=cycle("qa-"+k.prefix+"-natural",k,now);db.create(natural);prepare(db,natural,b,now);db.preparedStart(natural,ev,now,k.era);db.preparedAbort(natural,ev,true,null,now);
   ok(db.claimableFailure(natural,b,now+46000)&&!db.claimableFailure(natural,out,now+46000),"natural donor partial compensation only");
  }
  ok(PreparedScenePulse.calibrationMs(false)==6000&&PreparedScenePulse.calibrationMs(true)==3000,"ordinary/technology calibration durations");
  var old=SupplyInvestigationCheck.cycle("qa-old-a1",now);var rescue=WirelessRescueCheck.cycle("qa-old-a2",now);
  ok(db.create(old)&&db.create(rescue)&&new ExpansionLedger(path).cycle(old.key()).orElseThrow().equals(old)&&new ExpansionLedger(path).cycle(rescue.key()).orElseThrow().equals(rescue),"A1/A2 frozen readers unchanged");
  System.out.println("PREPARED_SCENE_CHECK_PASS "+checks);
 }
}
