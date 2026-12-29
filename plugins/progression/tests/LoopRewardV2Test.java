package io.wasteland.progression;

import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.DurableCanonicalStore;
import java.nio.file.*;
import java.util.*;

/** Focused NEW-boundary tests for P3-E loop reward v2 snapshots and DONE-receipt TPA coupon grants. */
public final class LoopRewardV2Test {
    static int assertions;
    static void ok(boolean cond,String msg){assertions++;if(!cond)throw new AssertionError("ASSERTION FAILED: "+msg);}
    static UUID U(int i){return new UUID(0x1250L,i);}
    static final long NOW=10000L;

    static ExpansionLedger.Cycle legacy(String key,long now){
        return new ExpansionLedger.Cycle(key,"Legacy","weekly",now-100,now+100000,0,"BREAD",4,
                List.of(new ExpansionLedger.Goal("kill","kill","managed",4)));
    }
    static ExpansionLedger.Cycle rich(String key,long now,int target,Map<String,Integer> pack,Map<String,Integer> bonus,long coupons,String display){
        return new ExpansionLedger.Cycle(key,"Rich","weekly",now-100,now+100000,0,"BREAD",2,
                List.of(new ExpansionLedger.Goal("kill","kill","managed",target)),bonus,pack,coupons,display);
    }

    public static void main(String[] args)throws Exception{
        Path root=args.length>0?Path.of(args[0]):Files.createTempDirectory("loop-reward-v2-");
        Files.createDirectories(root);
        legacyFreezeAndNoRetroactiveCoupons(root.resolve("freeze"));
        couponDoneIdempotencyAndCrashRecovery(root.resolve("coupons"));
        System.out.println("LOOP_REWARD_V2_TEST_OK assertions="+assertions);
    }

    static void legacyFreezeAndNoRetroactiveCoupons(Path dir)throws Exception{
        Files.createDirectories(dir);
        Path f=dir.resolve("expansion.properties");
        UUID a=U(1),b=U(2);String A=a.toString(),B=b.toString();
        Map<String,Integer> pack=Map.of("BREAD",2,"TORCH",4,"WHITE_BANNER",1);
        Map<String,Integer> bonus=Map.of("IRON_INGOT",8);
        var old=legacy("old",NOW);
        var v2=rich("new",NOW,4,pack,bonus,6,"WHITE_BANNER");
        Path acctFile=dir.resolve("account.ledger");
        try(AccountEntitlementLedger acct=AccountEntitlementLedger.createNew(acctFile)){
            ExpansionLedger l=new ExpansionLedger(f);
            ok(l.create(old),"legacy create");ok(l.create(v2),"v2 create");
            ok(l.creditBatch(List.of(new ExpansionLedger.Credit("old","kill",A,"old-1",4)),NOW,0)==4,"legacy complete");
            var oldDelivery=l.rewardDelivery(old,A);
            ok(oldDelivery.base()&&oldDelivery.bonus().isEmpty()&&oldDelivery.pack().equals(Map.of("BREAD",4))&&oldDelivery.coupons()==0L,
                    "legacy delivery unchanged single BREAD x4, zero coupons");
            var oldTx=l.beginClaim(old,A,NOW).orElseThrow();ok(oldTx.amount()==4&&l.resolve(oldTx.id(),true),"legacy receipt DONE");
            ok(l.creditBatch(List.of(new ExpansionLedger.Credit("new","kill",A,"new-a",3),new ExpansionLedger.Credit("new","kill",B,"new-b",1)),NOW,0)==4,"v2 complete");
            var da=l.rewardDelivery(v2,A);var db=l.rewardDelivery(v2,B);
            ok(da.base()&&da.pack().equals(pack)&&da.coupons()==6L&&"WHITE_BANNER".equals(da.display()),"v2 base pack + coupons + display for qualified");
            ok(!db.base()&&db.pack().isEmpty()&&db.coupons()==6L,"v2 bonus-only contributor gets no base pack");
            ok(da.bonus().getOrDefault("IRON_INGOT",0)+db.bonus().getOrDefault("IRON_INGOT",0)==8,"v2 bonus pool conserved");
            var coord=new LoopRewardCoupons(l,()->acct,true);
            ok(coord.claim("old",a).code()==LoopRewardCoupons.Code.NOT_APPLICABLE,"legacy DONE receipt never retroactively grants coupons");
            ok(coord.claim("new",a).code()==LoopRewardCoupons.Code.NOT_DONE,"no coupon before v2 item receipt DONE");
            ok(acct.balance(a,EntitlementKind.TPA_COOLDOWN_COUPON)==0L&&l.couponStatus(v2,A).equals("NONE"),"pre-DONE attempt writes nothing");
            var forged=rich("new",NOW,4,Map.of("DIAMOND",1),bonus,64,"DIAMOND");
            ok(!l.create(forged),"existing cycle key cannot be repriced");
            boolean threw=false;try{l.rewardDelivery(forged,B);}catch(IllegalArgumentException ex){threw=true;}
            ok(threw,"forged noncanonical cycle rejected");

            l=new ExpansionLedger(f);
            ok(l.cycle("old").orElseThrow().equals(old)&&l.cycle("new").orElseThrow().equals(v2),"old + v2 snapshots survive reopen unchanged");
            ok(l.rewardDelivery(v2,A).equals(da),"v2 delivery recomputes identically");
            ok(l.couponStatus(v2,A).equals("NONE"),"coupon state absent after reopen");
            coord=new LoopRewardCoupons(l,()->acct,true);
            var ta=l.beginClaim(v2,A,NOW).orElseThrow();
            ok(ta.amount()==pack.values().stream().mapToInt(Integer::intValue).sum()+da.bonus().values().stream().mapToInt(Integer::intValue).sum(),"v2 claim amount = pack + allocated bonus");
            ok(l.resolve(ta.id(),true)&&l.receipt(v2,A).equals("DONE"),"v2 item receipt DONE");
            var out=coord.claim("new",a);
            ok(out.code()==LoopRewardCoupons.Code.COMPLETED&&out.coupons()==6L&&out.balanceAfter()==6L,"DONE receipt grants exactly 6 TPA coupons");
            ok(acct.balance(a,EntitlementKind.TPA_COOLDOWN_COUPON)==6L,"account balance 6");
            ok(coord.claim("new",a).code()==LoopRewardCoupons.Code.ALREADY_DONE&&acct.balance(a,EntitlementKind.TPA_COOLDOWN_COUPON)==6L,"duplicate coupon claim idempotent");
            var tb=l.beginClaim(v2,B,NOW).orElseThrow();
            ok(tb.amount()==db.bonus().values().stream().mapToInt(Integer::intValue).sum(),"bonus-only claim amount equals bonus only");
            ok(l.resolve(tb.id(),true)&&l.receipt(v2,B).equals("DONE"),"bonus-only receipt DONE");
            ok(coord.claim("new",b).code()==LoopRewardCoupons.Code.COMPLETED&&acct.balance(b,EntitlementKind.TPA_COOLDOWN_COUPON)==6L,"bonus-only contributor gets own DONE-receipt coupons");
            ok(coord.claim("new",U(9)).code()==LoopRewardCoupons.Code.NOT_DONE&&acct.balance(U(9),EntitlementKind.TPA_COOLDOWN_COUPON)==0L,"unrelated player cannot claim");
        }
    }

    static void couponDoneIdempotencyAndCrashRecovery(Path dir)throws Exception{
        Files.createDirectories(dir);
        Path f=dir.resolve("expansion.properties"),acctFile=dir.resolve("account.ledger");
        UUID c=U(3),d=U(4),e=U(5);String C=c.toString(),D=d.toString(),E=e.toString();
        var cycle=rich("crash",NOW,8,Map.of("BREAD",2,"TORCH",4),Map.of("IRON_INGOT",8),6,"");
        ExpansionLedger l=new ExpansionLedger(f);l.create(cycle);
        ok(l.creditBatch(List.of(new ExpansionLedger.Credit("crash","kill",C,"c-1",4),new ExpansionLedger.Credit("crash","kill",D,"d-1",4)),NOW,0)==8,"crash cycle complete");
        var tc=l.beginClaim(cycle,C,NOW).orElseThrow();ok(l.resolve(tc.id(),true),"C items DONE");
        var td=l.beginClaim(cycle,D,NOW).orElseThrow();ok(l.resolve(td.id(),true),"D items DONE");
        Map<EntitlementKind,Long> grants=Map.of(EntitlementKind.TPA_COOLDOWN_COUPON,6L);
        try(AccountEntitlementLedger acct=AccountEntitlementLedger.createNew(acctFile)){
            // C: simulate crash AFTER account grant was durable but BEFORE coupon state DONE.
            ok(l.beginCouponClaim(cycle,C),"C coupon IN_FLIGHT persisted");
            acct.grantFromVerifiedReceipt(LoopRewardCoupons.sourceReceiptId("crash",c),c,grants);
            ok(acct.balance(c,EntitlementKind.TPA_COOLDOWN_COUPON)==6L,"C account grant already durable");
            // D: account write fault after coupon IN_FLIGHT reservation.
            acct.setFaultHook((pt,path)->{if(pt==DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE)throw new java.io.IOException("SIM_ACCOUNT_GRANT_FAULT");});
            var outD=new LoopRewardCoupons(l,()->acct,true).claim("crash",d);
            ok(outD.code()==LoopRewardCoupons.Code.GRANT_FAILED_IN_FLIGHT,"D grant fault leaves receipt IN_FLIGHT: "+outD);
            ok(acct.balance(d,EntitlementKind.TPA_COOLDOWN_COUPON)==0L&&l.couponStatus(cycle,D).equals("IN_FLIGHT"),"D not granted, durable IN_FLIGHT");
        }
        ExpansionLedger l2=new ExpansionLedger(f);
        try(AccountEntitlementLedger acct2=AccountEntitlementLedger.openExisting(acctFile)){
            ok(l2.couponStatus(cycle,C).equals("IN_FLIGHT")&&l2.couponStatus(cycle,D).equals("IN_FLIGHT"),"both IN_FLIGHT survive cold reopen");
            var coord=new LoopRewardCoupons(l2,()->acct2,true);
            var outC=coord.claim("crash",c);
            ok(outC.code()==LoopRewardCoupons.Code.COMPLETED&&outC.balanceAfter()==6L&&acct2.balance(c,EntitlementKind.TPA_COOLDOWN_COUPON)==6L,
                    "C recovery detects applied grant, completes DONE without double grant");
            ok(l2.couponStatus(cycle,C).equals("DONE"),"C coupon DONE after recovery");
            ok(coord.claim("crash",c).code()==LoopRewardCoupons.Code.ALREADY_DONE&&acct2.balance(c,EntitlementKind.TPA_COOLDOWN_COUPON)==6L,"C repeated claim never doubles");
            ok(coord.reconcilePending()==1,"pending reconcile completes D whose grant was not durable");
            ok(l2.couponStatus(cycle,D).equals("DONE")&&acct2.balance(d,EntitlementKind.TPA_COOLDOWN_COUPON)==6L,"D granted exactly once and DONE");
            ok(coord.reconcilePending()==0&&acct2.balance(d,EntitlementKind.TPA_COOLDOWN_COUPON)==6L,"second reconcile no-op");
        }
        // Disabled gate and inactive account ledger never write.
        ExpansionLedger l3=new ExpansionLedger(f);
        try(AccountEntitlementLedger acct3=AccountEntitlementLedger.openExisting(acctFile)){
            var noAcct=new LoopRewardCoupons(l3,()->null,true);
            ok(noAcct.claim("crash",e).code()==LoopRewardCoupons.Code.NOT_DONE,"unrelated player not DONE");
            // mark E DONE on a separate cycle to test ACCOUNT_INACTIVE/DISABLED without touching existing players
            var cyc2=rich("gateoff",NOW,4,Map.of("BREAD",2),Map.of(),4,"");
            l3.create(cyc2);l3.creditBatch(List.of(new ExpansionLedger.Credit("gateoff","kill",E,"e-1",4)),NOW,0);
            var te=l3.beginClaim(cyc2,E,NOW).orElseThrow();l3.resolve(te.id(),true);
            ok(new LoopRewardCoupons(l3,()->acct3,false).claim("gateoff",e).code()==LoopRewardCoupons.Code.DISABLED,"disabled gate writes nothing");
            ok(l3.couponStatus(cyc2,E).equals("NONE")&&acct3.balance(e,EntitlementKind.TPA_COOLDOWN_COUPON)==0L,"disabled leaves state/balance untouched");
            ok(new LoopRewardCoupons(l3,()->null,true).claim("gateoff",e).code()==LoopRewardCoupons.Code.ACCOUNT_INACTIVE,"inactive account ledger fails closed");
            ok(l3.couponStatus(cyc2,E).equals("NONE")&&acct3.balance(e,EntitlementKind.TPA_COOLDOWN_COUPON)==0L,"inactive account ledger leaves state/balance untouched");
        }
    }
}
