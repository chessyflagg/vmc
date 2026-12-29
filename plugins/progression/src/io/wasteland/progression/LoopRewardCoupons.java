package io.wasteland.progression;

import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Supplier;

/**
 * P3-E loop-activity TPA coupon grants.
 *
 * <p>Hard boundaries:
 * <ul>
 *   <li>Grantable only from a persisted, canonical frozen cycle whose per-player item receipt is
 *       already durably DONE. No caller-supplied UUID list, amount, or entitlement kind exists.</li>
 *   <li>The account ledger is the existing NativeTypedRewardService-owned AccountEntitlementLedger;
 *       its source-receipt idempotency is keyed by a deterministic id derived from (cycle key, player).
 *       TPA coupons have no holding cap (checked long addition inside the account ledger).</li>
 *   <li>Crash recovery: item receipt DONE -> coupon state IN_FLIGHT -> account grant -> coupon DONE.
 *       A retry/reconcile after a crash verifies hasAppliedGrant before finishing DONE, never re-grants.</li>
 *   <li>Default OFF unless the explicit Root gate enables the coordinator AND an active account ledger
 *       is supplied; otherwise no state or balance is written.</li>
 * </ul>
 */
final class LoopRewardCoupons {
    enum Code {
        COMPLETED, ALREADY_DONE, NOT_APPLICABLE, NOT_DONE, DISABLED, NOT_AVAILABLE,
        ACCOUNT_INACTIVE, ACCOUNT_FAULT, LEDGER_UNAVAILABLE, GRANT_FAILED_IN_FLIGHT,
        DONE_COMMIT_PENDING, LEDGER_ERROR
    }
    record Outcome(Code code,String cycleKey,long coupons,long balanceAfter,String detail){}

    private final ExpansionLedger ledger;
    private final Supplier<AccountEntitlementLedger> accounts;
    private final boolean enabled;

    LoopRewardCoupons(ExpansionLedger ledger,Supplier<AccountEntitlementLedger> accounts,boolean enabled){
        this.ledger=Objects.requireNonNull(ledger,"ledger");
        this.accounts=accounts;
        this.enabled=enabled;
    }

    /** Deterministic idempotency key derived from the canonical cycle key and player UUID. */
    static String sourceReceiptId(String cycleKey,UUID player){
        Objects.requireNonNull(cycleKey,"cycleKey");Objects.requireNonNull(player,"player");
        UUID id=UUID.nameUUIDFromBytes(("loop-tpa|"+cycleKey+"|"+player).getBytes(StandardCharsets.UTF_8));
        return "loop-tpa-"+id;
    }

    Outcome claim(String cycleKey,UUID player){
        Objects.requireNonNull(player,"player");
        String key=cycleKey==null?"":cycleKey;
        if(!enabled)return new Outcome(Code.DISABLED,key,0L,0L,"loop reward coupon gate off");
        ExpansionLedger.Cycle c;
        try{c=ledger.cycle(key).orElse(null);}catch(RuntimeException ex){return new Outcome(Code.LEDGER_ERROR,key,0L,0L,"cycle read failed");}
        if(c==null||c.coupons()<=0L)return new Outcome(Code.NOT_APPLICABLE,key,0L,0L,"no frozen coupon grant");
        String pid=player.toString();
        if(!ledger.couponEligible(c,pid))return new Outcome(Code.NOT_APPLICABLE,key,0L,0L,"individual base threshold not reached");
        if(ledger.paused())return new Outcome(Code.LEDGER_UNAVAILABLE,c.key(),c.coupons(),0L,"expansion ledger paused or faulted");
        if(!ledger.receipt(c,pid).equals("DONE"))return new Outcome(Code.NOT_DONE,c.key(),c.coupons(),0L,"reward receipt not DONE");
        String status=ledger.couponStatus(c,pid);
        if(status.equals("DONE"))return new Outcome(Code.ALREADY_DONE,c.key(),c.coupons(),balance(accounts==null?null:accounts.get(),player),"already granted");
        AccountEntitlementLedger acct=accounts==null?null:accounts.get();
        if(acct==null)return new Outcome(Code.ACCOUNT_INACTIVE,c.key(),c.coupons(),0L,"account entitlement ledger inactive");
        long bal=balance(acct,player);
        if(acct.fault().isPresent())return new Outcome(Code.ACCOUNT_FAULT,c.key(),c.coupons(),bal,"account ledger fault active");
        if(status.equals("NONE")){
            try{
                if(!ledger.beginCouponClaim(c,pid))return new Outcome(Code.NOT_AVAILABLE,c.key(),c.coupons(),bal,"coupon receipt state changed");
            }catch(RuntimeException|IOException ex){
                return new Outcome(Code.LEDGER_ERROR,c.key(),c.coupons(),bal,"begin coupon claim failed");
            }
        }else if(!status.equals("IN_FLIGHT")){
            return new Outcome(Code.LEDGER_ERROR,c.key(),c.coupons(),bal,"unexpected coupon state "+status);
        }
        Map<EntitlementKind,Long> grants=Map.of(EntitlementKind.TPA_COOLDOWN_COUPON,c.coupons());
        String src=sourceReceiptId(c.key(),player);
        try{
            if(!acct.hasAppliedGrant(src,player,grants))acct.grantFromVerifiedReceipt(src,player,grants);
        }catch(RuntimeException ex){
            return new Outcome(Code.GRANT_FAILED_IN_FLIGHT,c.key(),c.coupons(),balance(acct,player),"account grant failed; kept IN_FLIGHT");
        }
        bal=balance(acct,player);
        if(acct.fault().isPresent()||!acct.hasAppliedGrant(src,player,grants)){
            return new Outcome(Code.GRANT_FAILED_IN_FLIGHT,c.key(),c.coupons(),bal,"account grant readback unverified; kept IN_FLIGHT");
        }
        try{
            if(!ledger.finishCouponClaim(c,pid))return new Outcome(Code.DONE_COMMIT_PENDING,c.key(),c.coupons(),bal,"grant durable; DONE commit refused; retry reconciles");
        }catch(RuntimeException|IOException ex){
            return new Outcome(Code.DONE_COMMIT_PENDING,c.key(),c.coupons(),bal,"grant durable; DONE commit threw; retry reconciles");
        }
        return new Outcome(Code.COMPLETED,c.key(),c.coupons(),bal,"granted");
    }

    /** Low-frequency startup/tick reconciliation for durable IN_FLIGHT coupon receipts. */
    int reconcilePending(){
        if(!enabled)return 0;int done=0;
        List<ExpansionLedger.CouponPending> pending;
        try{pending=ledger.pendingCoupons();}catch(RuntimeException ex){return 0;}
        for(ExpansionLedger.CouponPending p:pending){
            try{
                Outcome o=claim(p.cycleKey(),UUID.fromString(p.player()));
                if(o.code()==Code.COMPLETED||o.code()==Code.ALREADY_DONE)done++;
            }catch(RuntimeException ignored){}
        }
        return done;
    }

    private static long balance(AccountEntitlementLedger acct,UUID player){
        if(acct==null)return 0L;
        try{return acct.balance(player,EntitlementKind.TPA_COOLDOWN_COUPON);}catch(RuntimeException ex){return 0L;}
    }
}
