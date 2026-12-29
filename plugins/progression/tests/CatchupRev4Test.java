package io.wasteland.progression;
import io.wasteland.progression.era1.*;
import io.wasteland.progression.season.*;
import io.wasteland.progression.season.SeasonModels.*;
import java.nio.file.*;
import java.util.*;
public final class CatchupRev4Test {
 static void ok(boolean b,String m){if(!b)throw new AssertionError(m);}
 static final UUID A=QaSeasonFixtureBuilder.QA_P3_WARP1, B=QaSeasonFixtureBuilder.QA_P3_WARP2, C=UUID.fromString("33333333-0000-4000-8000-000000000003");
 static final String HASH="a".repeat(32);
 public static void main(String[] args)throws Exception{
  Path tmp=Path.of(args[0]);if(Files.exists(tmp))throw new IllegalArgumentException("new synthetic ledger only");
  var rules=Era1Compiler.compile(Era1JsonLoader.load(Path.of(args[1]))).chapters().get(1).frozenRules();
  try(var sl=SeasonLedger.createNew(tmp,rules.seasonId(),rules)){
    ok(sl.restoreMissedMementoFromActivity(B,HASH)==0,"unfinished chapter no grant");
    int i=0;
    for(var g:rules.goals())if(g.mandatory()){
      if(g.requiresSideEffectTx()){var tx=sl.reserveDonationTx("tx-"+(++i),1,g.goalId(),A,g.target()).orElseThrow();ok(sl.resolveDonationTx(tx.txId(),true),"tx");}
      else ok(sl.creditObservation(1,g.goalId(),A,"ev-"+(++i),g.target())==g.target(),"credit");
    }
    ok(sl.isChapterCompleted(1),"completed");
    var before=sl.settledScoresForChapter(1);
    ok(sl.mementoReceipt(1,A).isPresent(),"regular reward");
    ok(sl.restoreMissedMementoFromActivity(B,"bad")==0,"bad source");
    ok(sl.restoreMissedMementoFromActivity(B,HASH)==1,"first verified activity restores missed ordinary chapter");
    ok(sl.mementoReceipt(1,B).orElseThrow().status()==ReceiptStatus.AVAILABLE,"memento available");
    ok(sl.choiceReceipt(1,B).isEmpty()&&sl.bonusReceipt(1,B).isEmpty()&&sl.receiptItems(1,B).isEmpty(),"no pools/choice/bonus");
    ok(sl.settledScoresForChapter(1).equals(before),"no season score change");
    ok(sl.restoreMissedMementoFromActivity(B,HASH)==0&&sl.restoreMissedMementoFromActivity(B,"b".repeat(32))==0,"no duplicate or other incomplete");
    ok(sl.restoreMissedMementoFromActivity(A,"c".repeat(32))==0,"regular reward cannot reissue");
    ok(sl.beginMementoClaim(1,B)&&sl.reconcileMementoInFlight(1,B,true),"normal native receipt state machine");
  }
  try(var sl=SeasonLedger.openExisting(tmp,rules.seasonId())){
    ok(sl.fault().isEmpty()&&sl.mementoReceipt(1,B).orElseThrow().status()==ReceiptStatus.DONE,"cold reload");
    ok(sl.restoreMissedMementoFromActivity(B,HASH)==0,"cold replay refused");
    ok(sl.choiceReceipt(1,B).isEmpty()&&sl.bonusReceipt(1,B).isEmpty(),"cold no contribution rewards");
  }
  System.out.println("CATCHUP_REV4_LEDGER_PASS");
 }
}
