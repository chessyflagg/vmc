package io.wasteland.progression.season;
import java.util.*;
import static io.wasteland.progression.season.SeasonModels.ReceiptStatus;
public final class P4WorldRewardStateTest {
 static void ck(boolean x,String msg){if(!x)throw new AssertionError(msg);}
 static UUID u(int i){return new UUID(0,i);}
 static void settled(TreeMap<String,String> s,int ch,Map<UUID,String> scores){
  s.put("chapter."+ch+".state","COMPLETED");
  for(var e:scores.entrySet())s.put("settled.c"+ch+".score."+e.getKey(),e.getValue());
 }
 public static void main(String[]args)throws Exception{
  var p=P4WorldRewardPolicy.load();String season=p.seasonId();
  TreeMap<String,String> s=new TreeMap<>();
  settled(s,2,Map.of(u(1),"3058/100",u(2),"23/1",u(3),"2268/100",u(4),"1589/100",u(5),"5/1",u(6),"285/100"));
  s.put("choice.c2."+u(1)+".tier","TIER_10");
  s.put("bonus.c2."+u(1)+".tier","TIER_10");
  s.put("bonus.c2."+u(1)+".entitlements",AccountEntitlementLedger.encodeEntitlements(Map.of(AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON,9L)));
  s.put("bonus.c2."+u(1)+".status","AVAILABLE");
  P4WorldRewardState.activate(s,p,4,season);
  ck(P4WorldRewardState.freezeSettlement(s,2,Set.of()),"historic freeze");
  ck(!P4WorldRewardState.freezeSettlement(s,2,Set.of()),"not replayed");
  var hist=P4WorldRewardState.claim(s,season,2,u(1),"auto").orElseThrow();
  ck(hist.coupons().get("TPA_COOLDOWN_COUPON")==9&&hist.coupons().get("PUBLIC_ROUTE_COUPON")==18,"actual owed coupons");
  settled(s,4,Map.of(u(1),"45/1",u(2),"35/1",u(3),"20/1"));
  ck(P4WorldRewardState.freezeSettlement(s,4,Set.of(u(4))),"future freeze");
  P4WorldRewardState.validate(s,season);
  ck(P4WorldRewardState.begin(s,season,4,u(1),"rank","rank-1"),"reserve rank");
  ck(!P4WorldRewardState.begin(s,season,4,u(1),"rank","rank-2"),"reject repeated");
  ck(P4WorldRewardState.finish(s,season,4,u(1),"rank",true),"finish");
  ck(!P4WorldRewardState.begin(s,season,4,u(1),"rank","rank-1"),"done no repeated");
  ck(P4WorldRewardState.begin(s,season,4,u(1),"tier","tier30-1"),"separate tier");
  ck(P4WorldRewardState.finish(s,season,4,u(1),"tier",false),"audited no delivery");
  ck(!P4WorldRewardState.begin(s,season,4,u(1),"tier","tier30-2"),"locked alternative rejected");
  ck(P4WorldRewardState.addCatchup(s,u(5)),"late arrival catchup");
  ck(!P4WorldRewardState.addCatchup(s,u(5)),"one per era");
  ck(!P4WorldRewardState.addCatchup(s,u(4)),"ordinary already captured");
  var late=P4WorldRewardState.claim(s,season,4,u(5),"auto").orElseThrow();
  ck(late.receiptId().endsWith("p4-catchup")&&!late.items().isEmpty(),"catchup payload");
  ck(P4WorldRewardState.begin(s,season,4,u(5),"auto",null)&&P4WorldRewardState.finish(s,season,4,u(5),"auto",true),"catchup claim");
  // Canonical byte round trip: no loose field edits, locked choices still exact.
  String body=CanonicalKV.encode("P4-TEST|1",s);
  var cold=CanonicalKV.decode("P4-TEST|1",body);P4WorldRewardState.validate(cold,season);
  ck(P4WorldRewardState.claim(cold,season,4,u(1),"rank").orElseThrow().status()==ReceiptStatus.DONE,"cold rank");
  ck(P4WorldRewardState.claim(cold,season,4,u(5),"auto").orElseThrow().status()==ReceiptStatus.DONE,"cold catchup");
  System.out.println("P4_WORLD_DURABLE_PASS original owed rights, both choices, catchup, cold state and no duplicates");
 }
}