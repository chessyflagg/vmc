package io.wasteland.progression;
import java.nio.file.*;
public final class EventUpgradeBaselineReadTest {
 public static void main(String[] args)throws Exception{
  var l=new ExpansionLedger(Path.of(args[0]));var c=l.cycle("new-defense").orElseThrow();
  if(!c.goals().getFirst().type().equals("kill")||c.goals().getFirst().target()!=1000||!l.complete(c)||l.cycle("new-incident").isEmpty()||l.cycle("roam-30").isEmpty())throw new AssertionError("old encoding read");
  // Read-only proof ONLY; naked old reward semantics are not authorized for rollback.
  System.out.println("EVENT_BASELINE_LEDGER_READ_PASS");
 }
}
