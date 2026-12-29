package io.wasteland.progression;
import io.wasteland.progression.season.*;
import io.wasteland.progression.season.SeasonModels.*;
import java.nio.file.*;
import java.util.*;
import java.math.*;
public class Rev4BalanceAttachmentTest {
 static void ok(boolean a,String b){if(!a)throw new AssertionError(b);}
 public static void main(String[] args)throws Exception{
  Path season=Path.of(args[0]), catPath=Path.of(args[1]),ledger=Path.of(args[2]),account=Path.of(args[3]);
  var cat=ApprovedSeasonRewardCatalog.loadPinned(catPath,"90cc3a69bfea8be8b3f31670465b400bb576deb60a3b8da66760313d7335e81a");
  var r=P3PhysicalCatalogPreflight.compile(season).get(1);
  var overlay=ChapterRewardOverlay.bind(r,cat.chapter(1).canonicalOverlayJson());
  var rules=r.withRewardOverlay(overlay);
  UUID A=QaSeasonFixtureBuilder.QA_P3_WARP1,B=QaSeasonFixtureBuilder.QA_P3_WARP2;
  var tpa=AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON;var route=AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON;
  try(var sl=SeasonLedger.createNew(ledger,rules.seasonId(),rules);var a=AccountEntitlementLedger.createNew(account)){
   int i=0;for(var g:rules.goals())if(g.mandatory()){
     UUID who=g.goalId().contains("_npc_")?A:B;
     if(g.requiresSideEffectTx()){var tx=sl.reserveDonationTx("rev4-tx-"+(++i),1,g.goalId(),who,g.target()).orElseThrow();ok(sl.resolveDonationTx(tx.txId(),true),"donation");}
     else ok(sl.creditObservation(1,g.goalId(),who,"rev4-ev-"+(++i),g.target())==g.target(),"observation");
   }
   ok(sl.isChapterCompleted(1),"actual stage settled");
   var scores=sl.settledScoresForChapter(1);
   var as=scores.get(A);var bs=scores.get(B);
   ok(as.num().equals(as.den().multiply(BigInteger.valueOf(5)))&&bs.num().equals(bs.den().multiply(BigInteger.valueOf(95))),"effective score 5/95");
   ok(sl.bonusReceipt(1,A).isEmpty(),"NPC no tier claim");
   ok(sl.bonusReceipt(1,B).orElseThrow().coupons().equals(Map.of(tpa,18L,route,18L)),"frozen tier actual bonus");
   var c=new AttachedBonusRewardCoordinator(sl,a); c.claimBonus(1,B);
   ok(a.balance(B,tpa)==18&&a.balance(B,route)==18,"both ledger entitlements");
   c.claimBonus(1,B);ok(a.balance(B,tpa)==18&&a.balance(B,route)==18,"no regrant");
   var port=new NativeLandEntitlementPort(){
    int node;
    public boolean planningAvailable(){return true;}
    public Observe observe(UUID id){return new Observe(Status.OK,node,new Snapshot(id,9,9,0,9));}
    public int unchangedEffective(UUID id,Snapshot b,long earned){return -1;}
    public int apply(UUID id,int n,Snapshot b){node=n;return n;}
    public void restore(UUID id,int n){node=n;}
    public void clear(UUID id){node=0;}
    public void clearAll(){node=0;}
   };
   var land=new LandRewardCoordinator(sl,a,port);
   land.refreshOnline(B,true);
   var result=land.reserveChapter(1);
   ok(result.plan()!=null&&result.plan().units().equals(Map.of(B,1))&&a.landEarnedUnits(B)==1,"actual era I land settlement");
   ok(land.refreshOnline(B).effectiveTotal()==10,"9 to 10 entitlement projection");
   try{land.reserveChapter(1);throw new AssertionError("land duplicate accepted");}catch(IllegalStateException expected){ok(expected.getMessage().contains("ALREADY_RESERVED")&&a.landEarnedUnits(B)==1,"land duplicate rejected");}
  }
  try(var sl=SeasonLedger.openExisting(ledger,rules.seasonId());var a=AccountEntitlementLedger.openExisting(account)){
   ok(sl.fault().isEmpty()&&sl.bonusReceipt(1,B).orElseThrow().status()==ReceiptStatus.DONE,"cold attached");
   ok(a.balance(B,tpa)==18&&a.balance(B,route)==18&&a.landEarnedUnits(B)==1,"cold exact");
  }
  System.out.println("REV4_ACTUAL_SCORE_5_95_AND_ATTACHED_18_18_PASS");
 }
}
