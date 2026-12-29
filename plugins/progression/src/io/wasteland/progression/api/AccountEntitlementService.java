package io.wasteland.progression.api;

import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.ConsumeTx;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.PlayerAccountView;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveOutcome;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveResult;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Narrow read + consume-only account entitlement bridge API for future P3-C2/C3 consumers
 * (e.g. 23 TPA cooldown coupon wrapper).
 *
 * Security invariants:
 * - NO public grant method! Rewards may ONLY be granted internally from verified, frozen
 *   settlement receipts or confirmed era rank plans, never via an open Bukkit service call.
 * - Passing a UUID parameter enforces caller-scoped ownership (tx.player().equals(player)),
 *   which is NOT standalone user authentication; callers must pass the authenticated online
 *   player UUID on the server main thread.
 * - In QA mode, the Bukkit-registered bridge enforces main-thread, active opt-in gate,
 *   zero sticky fault, and synthetic QA whitelist identity on every operation.
 */
public interface AccountEntitlementService {
    boolean isLedgerAvailable();
    Optional<PlayerAccountView> viewOwnAccount(UUID player);
    long availableBalance(UUID player, EntitlementKind kind);
    default Optional<ConsumeTx> ownConsumeTransaction(String txId,UUID player){return Optional.empty();}
    ReserveResult reserveConsumableCoupon(String txId, UUID player, EntitlementKind kind, long amount, String purpose);
    boolean commitConsumableCoupon(String txId, UUID player, boolean verifiedSuccess);
    boolean releaseConsumableCoupon(String txId, UUID player, String reason);

    /**
     * Builds a guarded bridge backed by an AccountEntitlementLedger.
     *
     * @param ledger              active ledger (null when inactive/read-only)
     * @param allowedPlayerFilter whitelist predicate restricting which player UUIDs may access/mutate
     * @param runtimeGuard        checks main-thread, opt-in authorization, and service non-fault state
     */
    static AccountEntitlementService backedBy(
            AccountEntitlementLedger ledger,
            Predicate<UUID> allowedPlayerFilter,
            BooleanSupplier runtimeGuard) {
        Predicate<UUID> playerCheck = allowedPlayerFilter != null ? allowedPlayerFilter : Objects::nonNull;
        BooleanSupplier guard = runtimeGuard != null ? runtimeGuard : () -> true;
        return new AccountEntitlementService() {
            private boolean canOperate(UUID player) {
                return ledger != null
                        && ledger.fault().isEmpty()
                        && guard.getAsBoolean()
                        && player != null
                        && playerCheck.test(player);
            }

            @Override
            public boolean isLedgerAvailable() {
                return ledger != null && ledger.fault().isEmpty() && guard.getAsBoolean();
            }

            @Override
            public Optional<PlayerAccountView> viewOwnAccount(UUID player) {
                if (!canOperate(player)) return Optional.empty();
                return Optional.of(ledger.playerView(player));
            }

            @Override
            public long availableBalance(UUID player, EntitlementKind kind) {
                if (!canOperate(player) || kind == null) return 0L;
                return ledger.available(player, kind);
            }

            @Override
            public ReserveResult reserveConsumableCoupon(
                    String txId, UUID player, EntitlementKind kind, long amount, String purpose) {
                if (!canOperate(player)) {
                    throw new IllegalStateException("account entitlement service unavailable or player not authorized");
                }
                if (kind == null || !kind.isConsumable()) {
                    return new ReserveResult(ReserveOutcome.NOT_CONSUMABLE, null, 0L);
                }
                return ledger.reserveConsume(txId, player, kind, amount, purpose);
            }

            @Override
            public Optional<ConsumeTx> ownConsumeTransaction(String txId,UUID player){if(!canOperate(player)||txId==null)return Optional.empty();return ledger.consumeTx(txId).filter(t->player.equals(t.player()));}
            @Override
            public boolean commitConsumableCoupon(String txId, UUID player, boolean verifiedSuccess) {
                if (!canOperate(player) || !verifiedSuccess) return false;
                Optional<ConsumeTx> tx = ledger.consumeTx(txId);
                if (tx.isEmpty() || !player.equals(tx.get().player())) return false;
                return ledger.commitConsume(txId, true);
            }

            @Override
            public boolean releaseConsumableCoupon(String txId, UUID player, String reason) {
                if (!canOperate(player)) return false;
                Optional<ConsumeTx> tx = ledger.consumeTx(txId);
                if (tx.isEmpty() || !player.equals(tx.get().player())) return false;
                return ledger.releaseConsume(txId, reason);
            }
        };
    }
}
