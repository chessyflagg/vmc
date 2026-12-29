package io.wasteland.progression;

import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import java.util.Objects;

/**
 * P3-109 read-only view over the EXACT shared service instances already created by the P3-103
 * production composition root (single SpawnBalance, RegionManager, DifficultyProfiles and
 * SeasonEraTransitionAdapter). It never creates a region/database/listener/lease and never
 * opens the legacy campaign/P2A ledgers. C5-C8 task supports consume this view instead of
 * constructing a second SeasonC4RuntimeSupport.
 */
final class ProductionSeasonSharedRuntime implements SeasonC8SharedRuntime {
    private final SeasonLedger ledger;
    private final SpawnBalance spawn;
    private final RegionQueryService regions;
    private final DifficultyProfiles difficulty;
    private final SeasonEraTransitionAdapter transition;
    private final java.util.function.BooleanSupplier runtimeHealthy;
    private volatile boolean c4DefenseClosed;

    ProductionSeasonSharedRuntime(SeasonLedger ledger, SpawnBalance spawn, RegionQueryService regions,
                                  DifficultyProfiles difficulty, SeasonEraTransitionAdapter transition,
                                  java.util.function.BooleanSupplier runtimeHealthy) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.spawn = Objects.requireNonNull(spawn, "spawn");
        this.regions = Objects.requireNonNull(regions, "regions");
        this.difficulty = Objects.requireNonNull(difficulty, "difficulty");
        this.transition = Objects.requireNonNull(transition, "transition");
        this.runtimeHealthy = runtimeHealthy == null ? () -> true : runtimeHealthy;
    }

    void markC4DefenseClosedForC8(boolean closed) {
        this.c4DefenseClosed = closed;
    }

    @Override public RegionQueryService regionQuery() { return regions; }
    @Override public SpawnBalance spawnBudget() { return spawn; }
    @Override public DifficultyProfiles difficultyProfiles() { return difficulty; }
    @Override public SeasonEraTransitionAdapter eraTransitionAdapter() { return transition; }
    @Override public boolean c4DefenseClosedForC8() { return c4DefenseClosed; }

    @Override public boolean c5RuntimeHealthy() {
        return healthyBase();
    }

    private boolean healthyBase() {
        try {
            return runtimeHealthy.getAsBoolean() && !ledger.fault().isPresent()
                    && ledger.currentEra() == 1 && ledger.currentDifficulty() == 1
                    && ledger.eraTransitionState() == EraTransitionState.NONE;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    @Override public boolean verifyC5PrerequisiteDifficulty() {
        try {
            if (!runtimeHealthy.getAsBoolean() || ledger.currentEra() != 1 || ledger.currentDifficulty() != 1
                    || ledger.eraTransitionState() != EraTransitionState.NONE || ledger.fault().isPresent()) {
                return false;
            }
            if (!difficulty.matches(1)) return false;
            var check = transition.handleStartupRecoveryCheck();
            return check != null
                    && check.code() == SeasonEraTransitionAdapter.TransitionOutcomeCode.HEALTHY_NO_TRANSITION;
        } catch (Exception | LinkageError ex) {
            return false;
        }
    }
}
