package io.wasteland.progression.season;
import java.nio.file.*;
import java.util.*;
import static io.wasteland.progression.season.SeasonModels.*;
public final class OptionalBountyRegression{
 static int checks=0; static void ok(boolean cond,String name){checks++;if(!cond)throw new AssertionError(name);}
 static UUID A=QaSeasonFixtureBuilder.SYNTH_ALICE,B=QaSeasonFixtureBuilder.SYNTH_BOB;
 static FrozenChapterRules chapter(String id,int ch){
  List<GoalSpec> goals=new ArrayList<>();goals.add(new GoalSpec("g"+ch,1,true,"kill",10,100));
  OptionalBountyPolicy.spec(ch).ifPresent(s->goals.add(new GoalSpec(s.goal(),1,false,"kill",s.target(),0)));
  return FrozenChapterRules.freeze(id,1,ch,0,ch==1?List.of():List.of(ch-1),goals,Map.of("COAL",10));
 }
 public static void main(String[] args)throws Exception{
  ok(OptionalBountyPolicy.specs().size()==14,"all future optional targets");
  var spec=OptionalBountyPolicy.spec(7).orElseThrow();var divided=OptionalBountyPolicy.allocate(spec,Map.of(A,1,B,1),Map.of());
  ok(divided.get(A).routeCoupons()==2&&divided.get(A).items().get("RESEARCH_XP_BOTTLE")==6,"per real unit");
  var def=OptionalBountyPolicy.spec(4).orElseThrow();
  var team=OptionalBountyPolicy.allocate(def,Map.of(A,1),Map.of(A,4,B,2));
  ok(team.size()==2&&team.values().stream().mapToLong(OptionalBountyPolicy.Goods::routeCoupons).sum()==8,"shared fixed pool");
  for(var e:def.items().entrySet())ok(team.values().stream().mapToInt(g->g.items().getOrDefault(e.getKey(),0)).sum()==e.getValue(),"conservation "+e.getKey());
  ok(OptionalBountyPolicy.allocate(def,Map.of(),Map.of(A,4,B,2)).isEmpty(),"no zero core evidence no bounty");
  Path path=Path.of(args[0]);Files.createDirectories(path.getParent());String season="qa-optional-v1";
  try(var sl=SeasonLedger.createNew(path,season,chapter(season,1))){
   ok(sl.enableOptionalBounties()==3,"start only future ch3");
   ok(sl.creditObservation(1,"g1",A,"real1",10)==10,"first chapter");
   sl.openChapter(chapter(season,2));ok(sl.creditObservation(2,"g2",A,"real2",10)==10,"second chapter");
   sl.openChapter(chapter(season,3));ok(sl.allOptionalBounties().isEmpty(),"no fake objective");
   var s=OptionalBountyPolicy.spec(3).orElseThrow();
   ok(sl.creditObservation(3,s.goal(),B,"optional3",1)==1,"record real optional");
   ok(sl.allOptionalBounties().size()==1&&sl.allOptionalBounties().getFirst().player().equals(B),"only contributor");
   ok(sl.beginOptionalBounty(3,B),"durable receipt begin");
   ok(!sl.beginOptionalBounty(3,B),"double click denied");
   ok(!sl.beginOptionalBounty(3,A),"other player denied");
   ok(sl.reconcileOptionalBounty(3,B,true),"durable completed");
   ok(sl.creditObservation(3,"g3",A,"real3",10)==10,"main completion unchanged");
   ok(sl.settledScoresForChapter(3).size()==1&&sl.settledScoresForChapter(3).get(A).num().divide(sl.settledScoresForChapter(3).get(A).den()).intValue()==100,"optional contributes zero");
  }
  try(var sl=SeasonLedger.openExisting(path,season)){
   ok(sl.enableOptionalBounties()==3,"pin survives");
   ok(sl.allOptionalBounties().getFirst().status()==ReceiptStatus.DONE,"receipt survives");
   ok(!sl.beginOptionalBounty(3,B),"restart no duplicate");
   ok(sl.allOptionalBounties().getFirst().routeCoupons()==2,"stable coupon amount");
  }
  try(var account=AccountEntitlementLedger.openOrCreate(path.resolveSibling("account.ledger"))){
   var grants=Map.of(AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON,2L);
   String grant=season+":bounty-v1:c3:"+B;
   account.grantFromVerifiedReceipt(grant,B,grants);
   account.grantFromVerifiedReceipt(grant,B,grants);
   ok(account.hasAppliedGrant(grant,B,grants)&&account.balance(B,AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON)==2,"coupon idempotent");
  }
  try(var account=AccountEntitlementLedger.openExisting(path.resolveSibling("account.ledger"))){
   ok(account.balance(B,AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON)==2,"coupon restart");
  }
  Path late=path.resolveSibling("late.ledger");String id="qa-optional-late";
  try(var sl=SeasonLedger.createNew(late,id,chapter(id,1))){
   sl.creditObservation(1,"g1",A,"l1",10);sl.openChapter(chapter(id,2));sl.creditObservation(2,"g2",A,"l2",10);sl.openChapter(chapter(id,3));
   ok(sl.enableOptionalBounties()==4,"already open ch3 excluded");
   sl.creditObservation(3,OptionalBountyPolicy.spec(3).orElseThrow().goal(),B,"lopt",1);
   ok(sl.allOptionalBounties().isEmpty(),"no retroactive bounty");
  }
  System.out.println("OPTIONAL_BOUNTY_PASS "+checks);
 }
}
