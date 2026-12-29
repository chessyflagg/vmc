package io.wasteland.progression;

import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;

/**
 * Root-owned, read-only view of the single shared C4 composed runtime that C8 is allowed to reuse.
 *
 * <p>This is deliberately only a getter contract, not a second runtime. Root must implement it in
 * {@code SeasonC4RuntimeSupport} (or an adapter owned by the composition root) and return the exact
 * same objects that are registered in Bukkit ServicesManager. C8 never constructs its own
 * SpawnBalance, RegionManager, DifficultyProfiles or SeasonEraTransitionAdapter.
 *
 * <p>{@link #c4DefenseClosedForC8()} is an explicit auditable assertion that C4's own
 * {@code SeasonDefenseRuntime} has been closed (or was never started) and that no other defense
 * listener is active. C8 support fails closed before registering its own defense runtime unless this
 * is true, so there can never be two DefenseEvent listeners or two active-leasing defense tasks.
 */
interface SeasonC8SharedRuntime {
    /** Exact RegionQueryService instance registered by the shared runtime. */
    RegionQueryService regionQuery();

    /** Exact SpawnBalance instance registered as RegionSpawnBudget by the shared runtime. */
    SpawnBalance spawnBudget();

    /** Exact DifficultyProfiles instance owned by the shared runtime. */
    DifficultyProfiles difficultyProfiles();

    /** Exact SeasonEraTransitionAdapter instance owned by the shared runtime. */
    SeasonEraTransitionAdapter eraTransitionAdapter();

    /** True only when C4's own defense runtime/listener is closed (or never started). */
    boolean c4DefenseClosedForC8();

    /** Read-only health of the single shared Era II runtime (never creates/replaces services). */
    boolean c5RuntimeHealthy();

    /** Read-only native era=1/difficulty=1 prerequisite verification for opening C5. */
    boolean verifyC5PrerequisiteDifficulty();
}
