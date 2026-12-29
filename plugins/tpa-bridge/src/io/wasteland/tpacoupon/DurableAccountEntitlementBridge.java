package io.wasteland.tpacoupon;

import io.wasteland.progression.api.AccountEntitlementService;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveOutcome;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveResult;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Consume-only durable adapter binding 23's TpaCouponEntitlementPort to 25's
 * AccountEntitlementService (backed by 21 AccountEntitlementLedger).
 *
 * Invariants:
 * - ZERO grant methods, ZERO independent database, ZERO fallback in-memory wallet.
 * - Strictly EntitlementKind.TPA_COOLDOWN_COUPON and amount == 1.
 * - Fails closed when service is absent, unavailable, or throws.
 * - markAmbiguous leaves the transaction durably PENDING in the 21 ledger and logs an
 *   explicit audit record (txId + reason); never discards or auto-releases.
 */
public final class DurableAccountEntitlementBridge implements TpaCouponEntitlementPort {
    private static final Pattern SAFE_TX_ID = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final Pattern SAFE_PURPOSE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");

    private final Supplier<AccountEntitlementService> serviceSupplier;
    private final Consumer<String> auditLogger;

    public DurableAccountEntitlementBridge(
            Supplier<AccountEntitlementService> serviceSupplier,
            Consumer<String> auditLogger
    ) {
        this.serviceSupplier = Objects.requireNonNull(serviceSupplier, "serviceSupplier");
        this.auditLogger = auditLogger != null ? auditLogger : s -> {};
    }

    public boolean isServiceAvailable() {
        AccountEntitlementService svc = safeGetService();
        if (svc == null) return false;
        try {
            return svc.isLedgerAvailable();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    @Override
    public long getAvailableBalance(UUID playerId) {
        if (playerId == null) return 0L;
        AccountEntitlementService svc = safeGetService();
        if (svc == null) return 0L;
        try {
            if (!svc.isLedgerAvailable()) return 0L;
            return svc.availableBalance(playerId, EntitlementKind.TPA_COOLDOWN_COUPON);
        } catch (RuntimeException | LinkageError ex) {
            return 0L;
        }
    }

    @Override
    public long getReservedBalance(UUID playerId) {
        if (playerId == null) return 0L;
        AccountEntitlementService svc = safeGetService();
        if (svc == null) return 0L;
        try {
            if (!svc.isLedgerAvailable()) return 0L;
            return svc.viewOwnAccount(playerId)
                    .map(v -> v.reservedBalances().getOrDefault(EntitlementKind.TPA_COOLDOWN_COUPON, 0L))
                    .orElse(0L);
        } catch (RuntimeException | LinkageError ex) {
            return 0L;
        }
    }

    @Override
    public LedgerResult reserve(String txId, UUID playerId, String couponType, long amount, String sourceReceipt) {
        if (!COUPON_TYPE.equals(couponType) || amount != 1L) {
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "only TPA_COOLDOWN_COUPON amount=1 permitted");
        }
        if (playerId == null || txId == null || !SAFE_TX_ID.matcher(txId).matches()) {
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "invalid txId or playerId");
        }
        String purpose = sanitizePurpose(sourceReceipt, "tpa_coupon");
        AccountEntitlementService svc = safeGetService();
        if (svc == null) {
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "AccountEntitlementService unavailable");
        }
        try {
            if (!svc.isLedgerAvailable()) {
                return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "AccountEntitlementService ledger unavailable");
            }
            ReserveResult res = svc.reserveConsumableCoupon(txId, playerId, EntitlementKind.TPA_COOLDOWN_COUPON, 1L, purpose);
            if (res == null) {
                return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, getAvailableBalance(playerId), getReservedBalance(playerId), "null reserve result");
            }
            if (res.outcome() == ReserveOutcome.RESERVED) {
                return new LedgerResult(OpStatus.OK, txId, res.availableAfter(), getReservedBalance(playerId), "reserved");
            }
            if (res.outcome() == ReserveOutcome.INSUFFICIENT_BALANCE) {
                return new LedgerResult(OpStatus.INSUFFICIENT_BALANCE, txId, res.availableAfter(), getReservedBalance(playerId), "insufficient");
            }
            if (res.outcome() == ReserveOutcome.DUPLICATE_TX) {
                return new LedgerResult(OpStatus.ALREADY_FINALIZED, txId, res.availableAfter(), getReservedBalance(playerId), "duplicate tx");
            }
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, res.availableAfter(), getReservedBalance(playerId), "reserve outcome=" + res.outcome());
        } catch (RuntimeException | LinkageError ex) {
            auditLogger.accept("TPA_COUPON_RESERVE_ERROR tx=" + txId + " err=" + ex.getClass().getSimpleName());
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "reserve exception: " + ex.getClass().getSimpleName());
        }
    }

    @Override
    public LedgerResult commit(String txId, UUID playerId) {
        if (playerId == null || txId == null || !SAFE_TX_ID.matcher(txId).matches()) {
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "invalid txId or playerId");
        }
        AccountEntitlementService svc = safeGetService();
        if (svc == null) {
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "service unavailable on commit");
        }
        try {
            if (!svc.isLedgerAvailable()) {
                return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "ledger unavailable on commit");
            }
            boolean ok = svc.commitConsumableCoupon(txId, playerId, true);
            if (ok) {
                return new LedgerResult(OpStatus.OK, txId, getAvailableBalance(playerId), getReservedBalance(playerId), "committed");
            }
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, getAvailableBalance(playerId), getReservedBalance(playerId), "commit returned false (left PENDING)");
        } catch (RuntimeException | LinkageError ex) {
            auditLogger.accept("TPA_COUPON_COMMIT_ERROR tx=" + txId + " err=" + ex.getClass().getSimpleName());
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "commit exception: " + ex.getClass().getSimpleName());
        }
    }

    @Override
    public LedgerResult release(String txId, UUID playerId, String reason) {
        if (playerId == null || txId == null || !SAFE_TX_ID.matcher(txId).matches()) {
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "invalid txId or playerId");
        }
        String safeReason = sanitizePurpose(reason, "released");
        AccountEntitlementService svc = safeGetService();
        if (svc == null) {
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "service unavailable on release");
        }
        try {
            if (!svc.isLedgerAvailable()) {
                return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "ledger unavailable on release");
            }
            boolean ok = svc.releaseConsumableCoupon(txId, playerId, safeReason);
            if (ok) {
                return new LedgerResult(OpStatus.OK, txId, getAvailableBalance(playerId), getReservedBalance(playerId), "released");
            }
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, getAvailableBalance(playerId), getReservedBalance(playerId), "release returned false (left PENDING)");
        } catch (RuntimeException | LinkageError ex) {
            auditLogger.accept("TPA_COUPON_RELEASE_ERROR tx=" + txId + " err=" + ex.getClass().getSimpleName());
            return new LedgerResult(OpStatus.ERROR_AMBIGUOUS, txId, 0L, 0L, "release exception: " + ex.getClass().getSimpleName());
        }
    }

    @Override
    public void markAmbiguous(String txId, UUID playerId, String reason) {
        // Leave the transaction durably PENDING in 21 AccountEntitlementLedger; emit explicit audit ID & reason only.
        auditLogger.accept("TPA_COUPON_PENDING_AMBIGUOUS tx=" + txId
                + " player=" + playerId
                + " reason=" + sanitizePurpose(reason, "ambiguous"));
    }

    private AccountEntitlementService safeGetService() {
        try {
            return serviceSupplier.get();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    static String sanitizePurpose(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String cleaned = raw.replaceAll("[^A-Za-z0-9_.:-]", "_");
        if (cleaned.length() > 64) cleaned = cleaned.substring(0, 64);
        return SAFE_PURPOSE.matcher(cleaned).matches() ? cleaned : fallback;
    }
}
