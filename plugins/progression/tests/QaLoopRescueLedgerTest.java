package io.wasteland.progression;
import java.nio.file.*;import java.util.*;import io.wasteland.progression.season.AccountEntitlementLedger;import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
public final class QaLoopRescueLedgerTest {
 static void test(boolean v,String name){if(!v)throw new IllegalStateException(name);}
 public static void main(String[] args)throws Exception{
  Path p=Path.of(args[0]).toAbsolutePath();
  test(p.getFileName().toString().startsWith("qa-rescue-loop-"),"QA specific file required");test(!Files.exists(p),"new synthetic ledger only");UUID u=UUID.nameUUIDFromBytes("qa-only-rescue".getBytes(java.nio.charset.StandardCharsets.UTF_8));
  try(var a=AccountEntitlementLedger.openOrCreate(p)){
   for(String c:List.of("weekly","expedition","festival")){
    test(!NativeMountRecovery.issueLoopRescueVoucher(a,false,"test-"+c,c,true,true,u),"closed gate");
    test(!NativeMountRecovery.issueLoopRescueVoucher(a,true,"test-"+c,c,true,false,u),"not DONE");
    test(!NativeMountRecovery.issueLoopRescueVoucher(a,true,"test-"+c,c,false,true,u),"not rich");
    test(NativeMountRecovery.issueLoopRescueVoucher(a,true,"test-"+c,c,true,true,u),"real confirmed grant "+c);
    test(!NativeMountRecovery.issueLoopRescueVoucher(a,true,"test-"+c,c,true,true,u),"replay "+c);
   }
   test(!NativeMountRecovery.issueLoopRescueVoucher(a,true,"test-daily","daily",true,true,u),"daily not eligible");
   test(!NativeMountRecovery.issueLoopRescueVoucher(a,true,"test-incident","incident",true,true,u),"incident not eligible");
   test(a.balance(u,EntitlementKind.MOUNT_RESCUE_COUPON)==3,"exact attached coupons");
  }
  try(var a=AccountEntitlementLedger.openExisting(p)){
   test(a.balance(u,EntitlementKind.MOUNT_RESCUE_COUPON)==3,"restart persistence");
   test(!NativeMountRecovery.issueLoopRescueVoucher(a,true,"test-festival","festival",true,true,u),"restart replay");
  }
  System.out.println("LOOP_RESCUE_LEDGER_PASS: weekly+expedition+festival=3; no daily/incident, no closed/not-DONE/replay grants; persistence verified");
 }
}