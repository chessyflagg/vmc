package io.wasteland.progression.season;
import java.util.*;
import static io.wasteland.progression.season.SeasonModels.ReceiptStatus;
public final class P4WorldRevisionStateTest {
 static void ck(boolean x,String msg){if(!x)throw new AssertionError(msg);}
 static UUID u(int n){return new UUID(0,n);}
 static void completed(TreeMap<String,String> s,int ch){s.put("chapter."+ch+".state","COMPLETED");s.put("settled.c"+ch+".score."+u(1),"40/1");s.put("settled.c"+ch+".score."+u(2),"35/1");s.put("settled.c"+ch+".score."+u(3),"25/1");}
 static void open(TreeMap<String,String> s,int ch){s.put("chapter."+ch+".state","OPEN");P4WorldRewardState.bindAtOpen(s,ch);}
 static void rejects(Runnable r,String m){try{r.run();throw new AssertionError(m);}catch(IllegalArgumentException|IllegalStateException expected){}}
 public static void main(String[]a)throws Exception{
  var base=P4WorldRewardPolicy.load();var rev=P4WorldRewardPolicy.loadRevision();String season=base.seasonId();rev.verifyRevisionOf(base);
  TreeMap<String,String> s=new TreeMap<>();completed(s,1);completed(s,2);open(s,3);P4WorldRewardState.activate(s,base,4,season);
  P4WorldRewardState.freezeSettlement(s,1,Set.of());P4WorldRewardState.freezeSettlement(s,2,Set.of());var oldPlan=P4WorldRewardState.plan(s,2);String basePin=s.get("p4w.policy.sha");String oldBytes=s.get("p4w.policy.bytes");
  String oldC3=P4WorldRewardState.policyForChapter(s,3).hash();ck(oldC3.equals(basePin),"C3 original");
  ck(P4WorldRewardState.activateRevision(s,rev,4,season)==4,"first locked revision");P4WorldRewardState.validate(s,season);
  ck(s.get("p4w.policy.sha").equals(basePin)&&s.get("p4w.policy.bytes").equals(oldBytes),"old bytes untouched");
  ck(P4WorldRewardState.policyForChapter(s,3).hash().equals(basePin),"opened C3 not repriced");ck(P4WorldRewardState.policyForChapter(s,4).hash().equals(rev.hash()),"locked C4 preview");
  completed(s,3);P4WorldRewardState.freezeSettlement(s,3,Set.of());ck(P4WorldRewardState.plan(s,2).equals(oldPlan),"history no rewrite");
  open(s,4);ck(P4WorldRewardState.policyForChapter(s,4).hash().equals(rev.hash()),"C4 binds revision");
  rejects(()->P4WorldRewardState.bindAtOpen(s,4),"cannot rebind opened chapter");
  ck(P4WorldRewardState.activateRevision(s,rev,5,season)==4,"restart pin not reprice");
  ck(P4WorldRewardState.useBaseForFuture(s),"future rollback");ck(P4WorldRewardState.policyForChapter(s,4).hash().equals(rev.hash()),"rollback leaves C4 bound");ck(P4WorldRewardState.policyForChapter(s,5).hash().equals(base.hash()),"future fallback preview");
  completed(s,4);P4WorldRewardState.freezeSettlement(s,4,Set.of(u(4)));var plan=P4WorldRewardState.plan(s,4);var rec=P4WorldRewardState.claim(s,season,4,u(1),"rank").orElseThrow();ck(rec.options().get(0).items().containsKey("P4_GEAR_SIGNAL_AXE"),"special gear choice frozen");
  ck(P4WorldRewardState.begin(s,season,4,u(1),"rank","rank-1"),"rank reserve");ck(P4WorldRewardState.finish(s,season,4,u(1),"rank",true),"rank delivered");ck(!P4WorldRewardState.begin(s,season,4,u(1),"rank","rank-1"),"no replay");
  ck(P4WorldRewardState.addCatchup(s,u(9)),"late catchup");var catchup=P4WorldRewardState.claim(s,season,4,u(9),"auto").orElseThrow();
  open(s,5);ck(P4WorldRewardState.policyForChapter(s,5).hash().equals(base.hash()),"C5 rollback base bound");
  var cold=CanonicalKV.decode("P4-REV-TEST|1",CanonicalKV.encode("P4-REV-TEST|1",s));P4WorldRewardState.validate(cold,season);
  ck(P4WorldRewardState.plan(cold,4).equals(plan),"cold new plan exact");ck(P4WorldRewardState.plan(cold,2).equals(oldPlan),"cold history exact");ck(P4WorldRewardState.claim(cold,season,4,u(9),"auto").orElseThrow().items().equals(catchup.items()),"cold catchup exact");
  var missing=new TreeMap<>(cold);missing.remove("p4w.c4.policy.sha");rejects(()->P4WorldRewardState.validate(missing,season),"missing bound must fail");
  var corrupt=new TreeMap<>(cold);corrupt.put("p4w.revision."+rev.hash()+".bytes","e30=");rejects(()->P4WorldRewardState.validate(corrupt,season),"tampered revision bytes fail even after cache");
  var rebind=new TreeMap<>(cold);rebind.put("p4w.c4.policy.sha",base.hash());rejects(()->P4WorldRewardState.validate(rebind,season),"rewritten settled binding fail");
  System.out.println("P4_REVISION_STATE_PASS old history, open boundary, append revision, rollback, choices, catchup, cold, tamper");
 }
}
