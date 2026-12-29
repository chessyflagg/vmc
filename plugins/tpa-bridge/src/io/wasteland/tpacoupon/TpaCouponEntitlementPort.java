package io.wasteland.tpacoupon;

import java.util.UUID;

/**
 * Small independent entitlement interface compatible with 21 AccountEntitlementLedger.
 * Does NOT modify or depend on 21's mutable source directly; Root wires the real implementation
 * after 21 hardening completes.
 *
 * Semantics:
 * - Permanent account balance with NO holding cap (checked long arithmetic).
 * - reserve() MUST durably record a PENDING reservation before native /tpa runs.
 * - commit() MUST finalize the reservation exactly once after verified arrival.
 * - release() MUST release ONLY when proven no request was created or no arrival occurred.
 * - Ambiguous crash/exception states stay PENDING_AMBIGUOUS for manual/console reconciliation.
 */
public interface TpaCouponEntitlementPort {
    String COUPON_TYPE = "tpa_cooldown_coupon";

    enum OpStatus {
        OK,
        INSUFFICIENT_BALANCE,
        ALREADY_FINALIZED,
        ERROR_AMBIGUOUS
    }

    record LedgerResult(OpStatus status, String txId, long availableAfter, long reservedAfter, String detail) {}

    long getAvailableBalance(UUID playerId);

    long getReservedBalance(UUID playerId);

    LedgerResult reserve(String txId, UUID playerId, String couponType, long amount, String sourceReceipt);

    LedgerResult commit(String txId, UUID playerId);

    LedgerResult release(String txId, UUID playerId, String reason);

    void markAmbiguous(String txId, UUID playerId, String reason);
}
