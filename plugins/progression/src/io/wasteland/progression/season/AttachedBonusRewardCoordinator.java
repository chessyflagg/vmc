package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Task-37 pure-Java coordinator for the independent TPA attached-contribution-bonus receipts.
 *
 * Contract (no Bukkit dependency, no public grant API, no arbitrary caller-supplied goods):
 * - Bonus receipts are derived ONLY from real frozen chapter settlements (exact rational scores).
 * - Receipt identity is unique: {@code <seasonId>:c<chapter>:<player>:bonus}; nothing reuses the
 *   legacy choice / pool / memento namespaces and nothing is derived from an old choice.
 * - The granted coupons come strictly from the immutable persisted receipt (fixed 9 / 18 TPA),
 *   never from caller arguments.
 * - State machine is durable: AVAILABLE -> IN_FLIGHT -> DONE with idempotent
 *   AccountEntitlementLedger readback recovery, so a crash between grant and DONE never
 *   re-grants on restart (grant is keyed by receiptId + ":ent").
 * - Claiming a tier choice and the attached bonus are fully independent: choosing any
 *   equipment/material option never consumes the bonus.
 */
public final class AttachedBonusRewardCoordinator {

    public enum BonusClaimCode {
        COMPLETED,
        ALREADY_DONE,
        NOT_FOUND,
        NOT_AVAILABLE,
        GRANT_FAILED_IN_FLIGHT,
        RECONCILED_WITHOUT_GRANT
    }

    public record BonusClaimOutcome(
            BonusClaimCode code,
            String receiptId,
            long grantedCoupons,
            long accountBalanceAfter,
            String detail) {}

    private final SeasonLedger seasonLedger;
    private final AccountEntitlementLedger accountLedger;

    public AttachedBonusRewardCoordinator(SeasonLedger seasonLedger, AccountEntitlementLedger accountLedger) {
        this.seasonLedger = Objects.requireNonNull(seasonLedger, "seasonLedger");
        this.accountLedger = Objects.requireNonNull(accountLedger, "accountLedger");
    }

    /** Claims (or idempotently recovers) the player's own chapter contribution bonus. */
    public BonusClaimOutcome claimBonus(int chapterId, UUID player) {
        Objects.requireNonNull(player, "player");
        Optional<TypedChapterRewardModels.PersistedBonusReceipt> opt = seasonLedger.bonusReceipt(chapterId, player);
        if (opt.isEmpty()) {
            return new BonusClaimOutcome(BonusClaimCode.NOT_FOUND, "", 0L,
                    accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                    "no bonus receipt for player in chapter " + chapterId);
        }
        TypedChapterRewardModels.PersistedBonusReceipt rec = opt.get();
        if (rec.status() == ReceiptStatus.DONE) {
            return new BonusClaimOutcome(BonusClaimCode.ALREADY_DONE, rec.receiptId(), 0L,
                    accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                    "bonus already claimed");
        }
        if (rec.status() != ReceiptStatus.AVAILABLE && rec.status() != ReceiptStatus.IN_FLIGHT) {
            return new BonusClaimOutcome(BonusClaimCode.NOT_AVAILABLE, rec.receiptId(), 0L,
                    accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                    "status=" + rec.status());
        }
        if (seasonLedger.fault().isPresent() || accountLedger.fault().isPresent()) {
            return new BonusClaimOutcome(BonusClaimCode.GRANT_FAILED_IN_FLIGHT, rec.receiptId(), 0L,
                    accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                    "ledger sticky fault active; refusing claim");
        }

        // Phase 1: durable reservation (AVAILABLE -> IN_FLIGHT). In-flight receipts stay IN_FLIGHT.
        if (rec.status() == ReceiptStatus.AVAILABLE) {
            boolean begun;
            try {
                begun = seasonLedger.beginBonusClaim(chapterId, player);
            } catch (RuntimeException ex) {
                return new BonusClaimOutcome(BonusClaimCode.GRANT_FAILED_IN_FLIGHT, rec.receiptId(), 0L,
                        accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                        "beginBonusClaim persist failed (" + ex.getClass().getSimpleName() + "); receipt remains AVAILABLE");
            }
            if (!begun) {
                return new BonusClaimOutcome(BonusClaimCode.NOT_AVAILABLE, rec.receiptId(), 0L,
                        accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                        "beginBonusClaim returned false (state changed)");
            }
        }

        // Phase 2: durable idempotent grant keyed by receiptId + ":ent" (never re-grants after restart).
        try {
            accountLedger.grantFromVerifiedReceipt(rec.receiptId() + ":ent", player, rec.coupons());
        } catch (RuntimeException ex) {
            return new BonusClaimOutcome(BonusClaimCode.GRANT_FAILED_IN_FLIGHT, rec.receiptId(), 0L,
                    accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                    "grant threw " + ex.getClass().getSimpleName() + "; left IN_FLIGHT for retry");
        }
        if (accountLedger.fault().isPresent()
                || !accountLedger.hasAppliedGrant(rec.receiptId() + ":ent", player, rec.coupons())) {
            return new BonusClaimOutcome(BonusClaimCode.GRANT_FAILED_IN_FLIGHT, rec.receiptId(), 0L,
                    accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                    "account ledger readback did not verify grant; left IN_FLIGHT");
        }

        // Phase 3: durable DONE commit with verified readback (crash-safe: re-claim reconciles).
        boolean reconciled;
        try {
            reconciled = seasonLedger.reconcileBonusInFlight(chapterId, player, accountLedger, true);
        } catch (RuntimeException ex) {
            return new BonusClaimOutcome(BonusClaimCode.RECONCILED_WITHOUT_GRANT, rec.receiptId(),
                    rec.coupons().getOrDefault(AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON, 0L),
                    accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                    "grant applied, DONE commit threw " + ex.getClass().getSimpleName() + "; retried claim reconciles");
        }
        if (!reconciled) {
            return new BonusClaimOutcome(BonusClaimCode.RECONCILED_WITHOUT_GRANT, rec.receiptId(),
                    rec.coupons().getOrDefault(AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON, 0L),
                    accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                    "grant applied but SeasonLedger DONE commit refused; retried claim reconciles to DONE");
        }
        long granted = rec.coupons().getOrDefault(AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON, 0L);
        return new BonusClaimOutcome(BonusClaimCode.COMPLETED, rec.receiptId(), granted,
                accountLedger.balance(player, AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON),
                "completed");
    }
}
