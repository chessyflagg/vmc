package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
public final class BossRelayLedgerCheck {
 static int checks;static void ok(boolean b,String s){if(!b)throw new AssertionError(s);checks++;System.out.println("PASS "+s);}
 static SceneCombatRound relayRound(UUID a){var r=new SceneCombatRound(Set.of(a),3);for(int i=0;i<3;i++){var z=UUID.randomUUID();r.add(z,20);r.hit(z,a,20);r.kill(z,a);}return r;}
 static BossCombatRound bossRound(UUID a,UUID b){var r=new BossCombatRound(Set.of(a,b));for(int i=0;i<3;i++){var z=UUID.randomUUID();double hp=i==0?68:20;UUID owner=i==0?a:b;ok(r.add(z,hp),"real boss/guard slot "+i);r.hit(z,owner,hp);r.kill(z,owner);}return r;}
 static ExpansionLedger.Cycle relay(String id,long now){var k=PreparedScenePolicy.RELAY;return ActivityPolicy.freeze(new ExpansionLedger.Cycle(id,k.title,"expedition",now-1000,now+7*86400000L,k.era,"GOLDEN_CARROT",6,k.goals,Map.of("IRON_INGOT",48,"COPPER_INGOT",48),Map.of("COPPER_INGOT",20,"COMPASS",1),16,"COMPASS"),k.template);}
 public static void main(String[] args)throws Exception{
  long now=System.currentTimeMillis();Path file=Files.createTempDirectory("boss-relay-check-").resolve("expansion.properties");var db=new ExpansionLedger(file);
  UUID a=UUID.randomUUID(),b=UUID.randomUUID(),out=UUID.randomUUID(),ev=UUID.randomUUID();var c=relay("exp-relay-test",now);var k=PreparedScenePolicy.RELAY;
  ok(PreparedScenePolicy.of(c)==k&&SceneKind.of(c)==SceneKind.RELAY&&c.weights().equals(k.weights),"exact relay expedition v2 goals");
  ok(db.create(c)&&!db.create(c),"immutable reused weekly key");
  ok(!db.relayRouteCredit(c,b,now,1)&&db.preparedInspect(c,a,now,1),"first station required");
  ok(db.reserve(c,c.goals().get(2),b.toString(),12,now,1).isEmpty()&&db.relayRouteCredit(c,b,now,1)&&!db.relayRouteCredit(c,a,now,1),"second station distinct prerequisite");
  for(var g:c.goals())if(g.type().equals("donate")){var t=db.reserve(c,g,b.toString(),g.target(),now,1).orElseThrow();ok(db.resolve(t.id(),true),"durable actual material "+g.arg());}
  ok(db.preparedStart(c,ev,now,1)&&db.relayAttempts(c)==1,"first paid attempt");
  db.preparedAbort(c,ev,true,null,now);db=new ExpansionLedger(file);
  ok(db.preparedState(c).equals("NONE")&&db.relayAttempts(c)==1&&db.preparedDonationCount(c,b)==20&&db.count(c,k.battle())==0,"failed battle retains preparation no combat credit after restart");
  ok(!db.preparedStart(c,ev,now+1000,1)&&db.preparedStart(c,ev,now+15*60000L,1),"cooldown then retry once");
  db.preparedAbort(c,ev,false,null,now+15*60000L);
  ok(db.preparedStart(c,ev,now+30*60000L,1)&&db.relayAttempts(c)==3,"third and final attempt");
  ok(db.preparedCombat(c,ev,"lease",relayRound(a),now+30*60000L,1)&&!db.preparedRecover(c,out,now+30*60000L,1)&&db.preparedRecover(c,b,now+30*60000L,1),"real final battle plus support donor recovery");
  db=new ExpansionLedger(file);ok(db.complete(c)&&db.legacyQualified(c,a.toString())&&db.legacyQualified(c,b.toString())&&!db.qualified(c,out.toString()),"native exact relay contribution entitlement");
  var tx=db.beginClaim(c,b.toString(),now+30*60000L).orElseThrow();ok(db.resolve(tx.id(),true)&&db.beginClaim(c,b.toString(),now).isEmpty(),"once-only relay claim");
  String key=BossPolicy.key(now);ok(db.bossMayStart(key,now)&&db.bossBegin(key,ev,now)&&!db.bossBegin(key,UUID.randomUUID(),now),"real window attempt durable unique");
  db.bossAbort(key,ev,now);db=new ExpansionLedger(file);ok(db.bossAttempt().orElseThrow().phase().equals("ABORTED")&&!db.bossMayStart(key,now+1000),"boss failure cooldown survives restart, no success period");
  long retry=now+15*60000L;if(retry>=BossPolicy.windowEnd(now))retry=BossPolicy.windowEnd(now)+1000L;key=BossPolicy.key(retry);
  var id=UUID.randomUUID();ok(db.bossBegin(key,id,retry),"next eligible window/retry begins");
  var boss=new ExpansionLedger.Cycle(key,BossPolicy.TITLE,"boss",retry,retry+1000L,0,"IRON_INGOT",16,BossPolicy.goals(),BossPolicy.bonus(),BossPolicy.pack(),8,"IRON_NUGGET",ActivityPolicy.V2,BossPolicy.weights());
  var rr=bossRound(a,b);ok(rr.points().get(a)==700&&rr.points().get(b)==300,"exact boss/guard contribution conservation");
  ok(!db.createCompletedBoss(boss,ev,"lease",rr,retry,retry+1000L)&&db.createCompletedBoss(boss,id,"lease",rr,retry,retry+1000L),"exact attempt event consumes unique success");
  db=new ExpansionLedger(file);ok(db.complete(boss)&&!db.bossMayStart(key,retry+2000L)&&db.legacyQualified(boss,a.toString())&&db.legacyQualified(boss,b.toString())&&!db.qualified(boss,out.toString()),"boss success prevents repeat and pays both contributors");
  var claim=db.beginClaim(boss,a.toString(),retry+2000L).orElseThrow();ok(db.resolve(claim.id(),true)&&db.beginClaim(boss,a.toString(),retry+2001L).isEmpty(),"boss once-only personal and shared claim");
  System.out.println("BOSS_RELAY_LEDGER_CHECK_PASS "+checks);
 }
}
