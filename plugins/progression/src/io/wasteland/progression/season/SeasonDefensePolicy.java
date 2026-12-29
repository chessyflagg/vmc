package io.wasteland.progression.season;

import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;

import java.util.UUID;

/**
 * Pure, zero-Bukkit policy predicates shared by the isolated season defense runtime and tests.
 * Every authorization predicate is fail-closed: missing/unregistered/unsurveyed or uncleared
 * evidence returns false rather than falling back to guessed coordinates or legacy rewards.
 */
public final class SeasonDefensePolicy {
    /** Horizontal radius (blocks) around the registered public-core center counted as a virtual core breach. */
    public static final double CORE_BREACH_RADIUS = 3.0;
    /** Vertical tolerance (blocks) around the registered public-core center. */
    public static final double CORE_BREACH_VERTICAL = 3.0;
    /** The only frozen Era-1 controlled-defense goal id; never accepts an arbitrary configured goal. */
    public static final String DEFENSE_GOAL_C4 = "c4_defense_hold";
    /**
     * Frozen C8 independent signal-station defense goal. It is NOT added to the legacy C4-only
     * {@link #AUTHORIZED_DEFENSE_GOAL_IDS} allowlist so {@code SeasonDefenseRuntime.tryStart} behaviour
     * remains unchanged; only the explicit C8 factory and the explicit SeasonLedger C4/C8 pair allowlist
     * accept it.
     */
    public static final String DEFENSE_GOAL_C8 = "c8_signal_station_defense";
    /**
     * Frozen later-chapter controlled defense goals (C13/C16). Like C8 they are deliberately NOT
     * added to the C4-only {@link #AUTHORIZED_DEFENSE_GOAL_IDS}; only the explicit C13/C16 factory
     * ({@code SeasonDefenseRuntime.tryStartLater}) and the explicit shared ledger target allowlist
     * accept them.
     */
    public static final String DEFENSE_GOAL_C13 = "c13_grid_crisis_drill";
    public static final String DEFENSE_GOAL_C16 = "c16_dawn_defense_phase";
    public static final java.util.Set<String> AUTHORIZED_DEFENSE_GOAL_IDS = java.util.Set.of(DEFENSE_GOAL_C4);

    /** Mirrors the bounded old DefensePlan contract (2..4 waves, 2..6 per wave, max 24 mobs). */
    public static final int MIN_WAVES = 2;
    public static final int MAX_WAVES = 4;
    public static final int MIN_PER_WAVE = 2;
    public static final int MAX_PER_WAVE = 6;
    public static final int MAX_MOBS = 24;
    public static final int MAX_PARTICIPANTS = 4;
    public static final long MAX_DEFENSE_DURATION_MS = 240_000L;
    public static final String GOAL_TOKEN_REGEX = "[a-z0-9_]{1,48}";
    public static final String ID_TOKEN_REGEX = "[A-Za-z0-9_.:-]{1,128}";

    private SeasonDefensePolicy() {}

    public static boolean isValidGoalToken(String token) {
        return token != null && token.matches(GOAL_TOKEN_REGEX);
    }

    public static boolean isValidReceiptToken(String token) {
        return token != null && token.matches(ID_TOKEN_REGEX);
    }

    /**
     * Strict final-hit attribution: the actual last damaging entity (projectile shooter resolved)
     * must be a real participating player whose UUID is exactly {@code killer}. A stale Bukkit
     * killer UUID, a non-participant hit, or an environmental final damage is invalid. This is used
     * only by the new-season mode; legacy DefenseEvent behavior is left untouched.
     */
    public static boolean isValidPlayerKill(UUID lastDamagePlayer, UUID killer, java.util.Set<UUID> participants) {
        return lastDamagePlayer != null
                && killer != null
                && lastDamagePlayer.equals(killer)
                && participants != null
                && participants.contains(killer);
    }

    public static boolean isDefenseGoalId(String goalId) {
        return goalId != null && AUTHORIZED_DEFENSE_GOAL_IDS.contains(goalId);
    }

    /** Current season difficulty is capped at the existing DefensePlan era range 0..3. */
    public static int cappedDifficulty(int rawDifficulty) {
        return Math.max(0, Math.min(3, rawDifficulty));
    }

    /** Virtual core-breach marker: never reads or mutates blocks; uses the registered core center. */
    public static boolean insideCore(String siteWorld, double centerX, double centerY, double centerZ,
                                     String world, double x, double y, double z) {
        if (siteWorld == null || world == null || !siteWorld.equals(world)) return false;
        double dx = x - (centerX + 0.5);
        double dz = z - (centerZ + 0.5);
        double dy = y - centerY;
        return dx * dx + dz * dz <= CORE_BREACH_RADIUS * CORE_BREACH_RADIUS
                && Math.abs(dy) <= CORE_BREACH_VERTICAL;
    }

    /**
     * Only tracking=true with positive observation and no observed breach yields false.
     * If the core was not observable (not a registered protected core chunk, unloaded, or
     * observation was lost) the result is conservatively true so the optional zero-core-damage
     * bonus can never be granted from missing evidence.
     */
    public static boolean receiptCoreBreached(boolean trackingEnabled, boolean breachObserved,
                                              boolean observationLost, boolean observableAtCompletion) {
        if (!trackingEnabled) return false;
        return breachObserved || observationLost || !observableAtCompletion;
    }

    /**
     * Short-circuit overload for the legacy path: when trackingEnabled=false the supplier MUST NOT
     * be invoked at all (legacy receipt computation must not perform new core-observation work).
     */
    public static boolean receiptCoreBreached(boolean trackingEnabled, boolean breachObserved,
                                              boolean observationLost,
                                              java.util.function.BooleanSupplier observableAtCompletion) {
        if (!trackingEnabled) return false;
        if (observableAtCompletion == null) return true;
        return breachObserved || observationLost || !observableAtCompletion.getAsBoolean();
    }

    /** All gates must hold simultaneously; any false/missing native dependency fails closed. */
    public static boolean admitted(boolean qaAuthorized, boolean regionBusinessAvailable,
                                   boolean siteAuthorized, boolean budgetMatchesDifficulty,
                                   boolean objectiveOpen, boolean receiptPortAvailable,
                                   boolean mainThread) {
        return qaAuthorized && regionBusinessAvailable && siteAuthorized && budgetMatchesDifficulty
                && objectiveOpen && receiptPortAvailable && mainThread;
    }

    /**
     * A season defense site must be the explicitly configured, actually registered/ready
     * public region whose center chunk is a registered protected core chunk in the expected world.
     * The center comes exclusively from RegionQueryService; no coordinate config is accepted.
     */
    public static boolean isAuthorizedSite(RegionSnapshot region, String authorizedSiteId,
                                           String expectedWorld, boolean protectedCoreChunk) {
        if (region == null || authorizedSiteId == null || authorizedSiteId.isBlank()
                || expectedWorld == null || expectedWorld.isBlank()) {
            return false;
        }
        return authorizedSiteId.equals(region.id())
                && expectedWorld.equals(region.world())
                && region.publicVisible()
                && region.state() != RegionState.UNDISCOVERED
                && !region.isPaused()
                && region.verifiedReady()
                && "NONE".equals(region.transitionState())
                && protectedCoreChunk;
    }

    /**
     * True only for a genuinely completed, in-bounds plan: 1..4 participants, 2..4 waves,
     * 2..6 per wave, max 24 mobs, and a defense duration within the old TTL bound.
     * Mirrors the stricter receipt/port contract without duplicating DefensePlan internals.
     */
    public static boolean isValidReceiptShape(int participants, int waves, int perWave,
                                              long startedAtMs, long completedAtMs) {
        if (participants < 1 || participants > MAX_PARTICIPANTS) return false;
        if (waves < MIN_WAVES || waves > MAX_WAVES) return false;
        if (perWave < MIN_PER_WAVE || perWave > MAX_PER_WAVE) return false;
        if ((long) waves * (long) perWave > MAX_MOBS) return false;
        if (startedAtMs <= 0L || completedAtMs < startedAtMs) return false;
        return completedAtMs - startedAtMs <= MAX_DEFENSE_DURATION_MS;
    }
}
