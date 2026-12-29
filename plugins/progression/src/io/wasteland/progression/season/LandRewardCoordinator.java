package io.wasteland.progression.season;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable P3 land entitlement core + online-only native projection orchestration.
 * QA runtime reuses this core and the typed service's account ledger. No CAS, native DB write, arbitrary grant,
 * quantity input, force-success or administrative bypass API exists here.
 */
public final class LandRewardCoordinator {
    public static final String FROZEN_POLICY_VERSION = LandRewardState.VERSION;
    public static final String TIE_POLICY = LandRewardState.TIE_POLICY;
    private final SeasonLedger season;
    private final AccountEntitlementLedger accounts;
    private final NativeLandEntitlementPort port;

    public record ProjectionOutcome(String status, int node, int effectiveTotal, long earnedUnits) {
        public boolean projected() { return "PROJECTED".equals(status); }
    }
    public LandRewardCoordinator(SeasonLedger season, AccountEntitlementLedger accounts, NativeLandEntitlementPort port) {
        this.season = Objects.requireNonNull(season);
        this.accounts = Objects.requireNonNull(accounts);
        this.port = Objects.requireNonNull(port);
    }
    /** Plan first and book the whole chapter atomically. Uses ONLY trusted baselines already in the ledger. */
    public AccountEntitlementLedger.LandReserveOutcome reserveChapter(int chapter) {
        if (!port.planningAvailable()) throw new IllegalStateException("LAND_SERVICE_DISABLED_OR_NATIVE_UNAVAILABLE");
        accounts.verifyLandSources(season);
        return accounts.reserveLand(season, chapter);
    }

    /**
     * Lightweight login/claim/contribution/command refresh. Reads live external rights + real bonus,
     * records the verified baseline (filling a pending chapter request, never granting by itself),
     * then projects min(25, external + earned). A pending chapter plan still requires reserveChapter.
     * Quantity is never an argument and never comes from the previous attachment.
     */
    public ProjectionOutcome refreshOnline(UUID player) { return refreshOnline(player, false); }

    /** Planning uses a full detached baseline, including externally masked same-name nodes. */
    public ProjectionOutcome refreshOnline(UUID player, boolean fullBaseline) {
        Objects.requireNonNull(player);
        long earned = accounts.landEarnedUnits(player);
        if (accounts.fault().isPresent()) return new ProjectionOutcome("ACCOUNT_FAULT", 0, -1, earned);
        try { accounts.verifyLandSources(season); }
        catch (RuntimeException ex) { return new ProjectionOutcome("PENDING_SOURCE", 0, -1, earned); }
        try {
            var baseline = accounts.landBaseline(player);
            if (!fullBaseline && baseline.isPresent()) {
                int effective = port.unchangedEffective(player, baseline.get(), earned);
                if (effective >= 0) return new ProjectionOutcome("UNCHANGED", 0, effective, earned);
            }
        } catch (RuntimeException | LinkageError ignored) { /* full trusted read below */ }
        NativeLandEntitlementPort.Observe observed;
        try {
            observed = port.observe(player);
        } catch (RuntimeException ex) {
            return new ProjectionOutcome("UNTRUSTED_READ", 0, -1, earned);
        }
        if (observed == null) return new ProjectionOutcome("PROJECTION_FAILED", 0, -1, earned);
        if (observed.status() != NativeLandEntitlementPort.Status.OK) {
            if (observed.status() == NativeLandEntitlementPort.Status.UNTRUSTED) restoreQuietly(player, observed.previousNode());
            return new ProjectionOutcome(observed.status().name(), 0, -1, earned);
        }
        NativeLandEntitlementPort.Snapshot snapshot = observed.snapshot();
        if (!player.equals(snapshot.player())) {
            restoreQuietly(player, observed.previousNode());
            return new ProjectionOutcome("UNTRUSTED_READ", 0, -1, earned);
        }
        try {
            accounts.recordLandSnapshot(snapshot);
        } catch (RuntimeException ex) {
            restoreQuietly(player, observed.previousNode());
            return new ProjectionOutcome("LEDGER_FAILED", 0, -1, earned);
        }
        earned = accounts.landEarnedUnits(player);
        if (snapshot.total() >= LandRewardAllocator.CAP) {
            if (!clearQuietly(player)) return new ProjectionOutcome("CLEANUP_FAILED", 0, -1, earned);
            // existing rights already at/over cap: ROOT keeps them, P3 adds nothing
            return new ProjectionOutcome("CAPPED_EXISTING", 0, snapshot.total(), earned);
        }
        if (earned <= 0) {
            if (!clearQuietly(player)) return new ProjectionOutcome("CLEANUP_FAILED", 0, -1, earned);
            return new ProjectionOutcome("NO_EARNED", 0, snapshot.total(), 0);
        }
        int target = (int) Math.min(LandRewardAllocator.CAP, (long) snapshot.total() + earned);
        int node = target - snapshot.bonus();
        if (node <= 0) {
            if (!clearQuietly(player)) return new ProjectionOutcome("CLEANUP_FAILED", 0, -1, earned);
            return new ProjectionOutcome("CAPPED_EXISTING", 0, snapshot.total(), earned);
        }
        int actual;
        try {
            actual = port.apply(player, node, snapshot);
        } catch (RuntimeException ex) {
            actual = -1;
        }
        if (actual != target) {
            restoreQuietly(player, observed.previousNode()); // ledger entitlements remain; no fake success
            return new ProjectionOutcome("PROJECTION_FAILED", 0, -1, earned);
        }
        return new ProjectionOutcome("PROJECTED", node, actual, earned);
    }

    private void restoreQuietly(UUID player, int previousNode) {
        try { port.restore(player, previousNode); } catch (RuntimeException | LinkageError ignored) {}
    }
    private boolean clearQuietly(UUID player) {
        try { port.clear(player); return true; }
        catch (RuntimeException | LinkageError ignored) { return false; }
    }
    /** On quit/unload/disable: clear ONLY our own attachment. Ledger and all other nodes stay untouched. */
    public void clearOwn(UUID player) {
        Objects.requireNonNull(player);
        port.clear(player);
    }
    public long earnedUnits(UUID player) { return accounts.landEarnedUnits(player); }
    public Optional<NativeLandEntitlementPort.Snapshot> lastVerifiedBaseline(UUID player) {
        return accounts.landBaseline(player);
    }
    // No arbitrary UUID+quantity grant, CAS write, force-DONE, rollback of earned units or admin bypass.
}
