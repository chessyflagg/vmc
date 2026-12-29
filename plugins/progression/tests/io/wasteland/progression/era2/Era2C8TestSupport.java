package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1Catalog;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1Models.CompiledEra1Bundle;
import io.wasteland.progression.era1.Era1Models.Era1Manifest;
import io.wasteland.progression.era2.Era2C5Models.CompiledC5;
import io.wasteland.progression.era2.Era2C6Models.CompiledC6;
import io.wasteland.progression.era2.Era2C7Models.CompiledC7;
import io.wasteland.progression.era2.Era2C8Models.CompiledC8;
import io.wasteland.progression.era2.Era2C8Models.Era2C8Content;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/**
 * Shared pure-test fixtures for C8 catalog/gate/engine regression suites.
 *
 * <p>Every ledger in these helpers is the REAL {@link SeasonLedger}; every chapter is compiled and
 * opened through the REAL C5/C6/C7/C8 catalogs and gates. Only the physical identities/coordinates
 * are synthetic QA fixtures. No test in this package is executed by the task author.
 */
final class Era2C8TestSupport {
    private Era2C8TestSupport() {}

    static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    static final String SEASON_ID = "TEST_ONLY_c8_catalog_gate";
    static final String WORLD = "wasteland";
    static final String ENGINEER_NPC_ID = "engineer-c6-qa-0001";
    static final String MEDIC_NPC_ID = "medic-c7-qa-0001";
    static final UUID MEDIC_NPC_UUID = UUID.fromString("33333333-3333-4333-8333-333333333333");
    static final String TERMINAL_NPC_ID = "signal-c8-qa-0001";
    static final UUID TERMINAL_NPC_UUID = UUID.fromString("44444444-4444-4444-8444-444444444444");

    static final double HUB_X = -53.5, HUB_Y = 76.0, HUB_Z = 34.5;
    static final double TERMINAL_X = 36.5, TERMINAL_Y = 72.0, TERMINAL_Z = 36.5;
    static final double EAST_CAMP_X = 59.0, EAST_CAMP_Y = 62.0, EAST_CAMP_Z = 43.0;

    private static final Era1Manifest SYNTHETIC = syntheticManifest();
    private static final CompiledEra1Bundle SYNTHETIC_BUNDLE = Era1Compiler.compile(SYNTHETIC);

    static Era1Manifest syntheticManifest() {
        return Era1Catalog.buildTestOnlySyntheticManifest(
                SEASON_ID, 1,
                WORLD, WORLD,
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0,
                84.0, 64.0, 39.0,
                1020.0, 70.0, 1020.0);
    }

    static Era2C5SiteFixture c5Fixture() {
        return Era2C5SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                -50.5, 76.0, 34.5,
                HUB_X, HUB_Y, HUB_Z);
    }

    static Era2C6SiteFixture c6Fixture() {
        return Era2C6SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                -50.5, 76.0, 34.5,
                HUB_X, HUB_Y, HUB_Z,
                TERMINAL_X, TERMINAL_Y, TERMINAL_Z);
    }

    static Era2C7SiteFixture c7Fixture() {
        return Era2C7SiteFixture.of(WORLD, MEDIC_NPC_ID, MEDIC_NPC_UUID,
                -50.5, 76.0, 34.5,
                HUB_X, HUB_Y, HUB_Z,
                EAST_CAMP_X, EAST_CAMP_Y, EAST_CAMP_Z);
    }

    static Era2C8SiteFixture c8Fixture() {
        return new Era2C8SiteFixture(
                WORLD, true,
                TERMINAL_NPC_ID, TERMINAL_NPC_UUID, Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                TERMINAL_X, TERMINAL_Y, TERMINAL_Z,
                Era2C8Models.ROUTE_CHECKPOINTS,
                Era2C8Models.ROUTE_VOYAGE_BOUNDS,
                Era2C8Models.GENERATOR_X, Era2C8Models.GENERATOR_Y, Era2C8Models.GENERATOR_Z);
    }

    static CompiledC5 compiledC5(Path fullSeason) {
        return Era2C5Catalog.compileFromFullSeason(fullSeason, SEASON_ID, c5Fixture());
    }

    static CompiledC6 compiledC6(Path c6Content, Path fullSeason) {
        return Era2C6Catalog.compile(c6Content, fullSeason, SEASON_ID, c6Fixture());
    }

    static CompiledC7 compiledC7(Path c7Source, Path fullSeason) {
        return Era2C7Catalog.compile(c7Source, fullSeason, SEASON_ID, c7Fixture());
    }

    static CompiledC8 compiledC8(Path c8Source, Path fullSeason) {
        return Era2C8Catalog.compile(c8Source, fullSeason, SEASON_ID, c8Fixture());
    }

    static Era2C5OpenGate.OpenProof validC5Proof() {
        return new Era2C5OpenGate.OpenProof(true, true, true, 1, 1, "synthetic native difficulty proof");
    }

    static Era2C6OpenGate.OpenProof validC6Proof() {
        return new Era2C6OpenGate.OpenProof(true, true, true, 1, 1, "synthetic native difficulty proof");
    }

    static Era2C7OpenGate.OpenProof validC7Proof() {
        return new Era2C7OpenGate.OpenProof(true, true, true, 1, 1, "synthetic native difficulty proof");
    }

    static Era2C8OpenGate.OpenProof validC8Proof() {
        return new Era2C8OpenGate.OpenProof(true, true, true, 1, 1, "synthetic native difficulty proof");
    }

    static void completeMandatoryThroughStage(SeasonLedger ledger, int chapter, int lastStage) {
        FrozenChapterRules rules = ledger.frozenRules(chapter)
                .orElseThrow(() -> new IllegalStateException("missing rules for chapter " + chapter));
        for (GoalSpec goal : rules.goals()) {
            if (!goal.mandatory() || goal.stageIndex() > lastStage) continue;
            int remaining = goal.target() - ledger.goalCount(chapter, goal.goalId());
            if (remaining <= 0) continue;
            if (goal.isHybridGoal()) {
                int guard = 0;
                while (ledger.goalCount(chapter, goal.goalId()) < goal.target() && guard++ < 1024) {
                    int credited = ledger.creditHybridKill(chapter, goal.goalId(), QA1,
                            "setup:hybrid:" + chapter + ":" + goal.goalId() + ":" + guard, "entity_attack");
                    if (credited <= 0) throw new IllegalStateException("setup hybrid credit failed: " + goal.goalId());
                }
            } else if (goal.requiresSideEffectTx()) {
                String txId = "setup:donate:" + chapter + ":" + goal.goalId();
                ledger.reserveDonationTx(txId, chapter, goal.goalId(), QA1, remaining).orElseThrow();
                if (!ledger.resolveDonationTx(txId, true)) {
                    throw new IllegalStateException("setup donation resolve failed: " + goal.goalId());
                }
            } else {
                int credited = ledger.creditObservation(chapter, goal.goalId(), QA1,
                        "setup:obs:" + chapter + ":" + goal.goalId(), remaining);
                if (credited != remaining) {
                    throw new IllegalStateException("setup observation credit failed: " + goal.goalId()
                            + " expected " + remaining + " got " + credited);
                }
            }
        }
    }

    /** Creates a real ledger with C1-C4 complete and confirmed era=1 / difficulty=1 via the real adapter. */
    static SeasonLedger openEraOneLedger(Path path) throws Exception {
        Files.createDirectories(path.toAbsolutePath().getParent());
        SeasonLedger ledger = SeasonLedger.createNew(path, SEASON_ID, SYNTHETIC_BUNDLE.frozenRulesFor(1));
        try {
            for (int ch = 1; ch <= 3; ch++) {
                if (ch > 1) ledger.openChapter(SYNTHETIC_BUNDLE.frozenRulesFor(ch));
                completeMandatoryThroughStage(ledger, ch, Integer.MAX_VALUE);
                if (!ledger.isChapterCompleted(ch)) throw new IllegalStateException("setup C" + ch + " not completed");
            }
            ledger.openChapter(SYNTHETIC_BUNDLE.frozenRulesFor(4));
            completeMandatoryThroughStage(ledger, 4, Integer.MAX_VALUE);
            if (!ledger.isChapterCompleted(4)) throw new IllegalStateException("setup C4 not completed");

            InMemoryDifficulty difficulty = new InMemoryDifficulty(0);
            SeasonEraTransitionAdapter adapter = new SeasonEraTransitionAdapter(ledger, difficulty);
            var request = adapter.requestAdvance(QA1);
            if (request.code() != SeasonEraTransitionAdapter.TransitionOutcomeCode.REQUESTED) {
                throw new IllegalStateException("setup era request failed: " + request.code());
            }
            var applied = adapter.executeApplyAndConfirm(0);
            if (applied.code() != SeasonEraTransitionAdapter.TransitionOutcomeCode.APPLIED_AND_CONFIRMED) {
                throw new IllegalStateException("setup era apply failed: " + applied.code());
            }
            if (ledger.currentEra() != 1 || ledger.currentDifficulty() != 1 || difficulty.difficulty() != 1
                    || ledger.eraTransitionState() != EraTransitionState.NONE
                    || !ledger.isChapterCompleted(4) || ledger.isChapterOpen(5)
                    || ledger.frozenRules(5).isPresent() || ledger.nextChapterToOpen() != 5) {
                throw new IllegalStateException("setup era=1/cold prerequisite state mismatch");
            }
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    static SeasonLedger openC5Ledger(Path path, Path fullSeason) throws Exception {
        CompiledC5 compiled = compiledC5(fullSeason);
        SeasonLedger ledger = openEraOneLedger(path);
        try {
            var d = Era2C5OpenGate.tryOpen(ledger, compiled.frozenRules(), validC5Proof());
            if (!d.opened()) throw new IllegalStateException("setup C5 open failed: " + d.code() + " " + d.message());
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    static SeasonLedger completedC5Ledger(Path path, Path fullSeason) throws Exception {
        SeasonLedger ledger = openC5Ledger(path, fullSeason);
        try {
            completeMandatoryThroughStage(ledger, 5, Integer.MAX_VALUE);
            if (!ledger.isChapterCompleted(5)) throw new IllegalStateException("setup C5 not completed");
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    static SeasonLedger completedC6Ledger(Path path, Path fullSeason, Path c6Content) throws Exception {
        SeasonLedger ledger = completedC5Ledger(path, fullSeason);
        try {
            CompiledC6 compiled = compiledC6(c6Content, fullSeason);
            var d = Era2C6OpenGate.tryOpen(ledger, compiled.frozenRules(), validC6Proof());
            if (!d.opened()) throw new IllegalStateException("setup C6 open failed: " + d.code() + " " + d.message());
            completeMandatoryThroughStage(ledger, 6, Integer.MAX_VALUE);
            if (!ledger.isChapterCompleted(6)) throw new IllegalStateException("setup C6 not completed");
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    static SeasonLedger completedC7Ledger(Path path, Path fullSeason, Path c6Content, Path c7Source)
            throws Exception {
        SeasonLedger ledger = completedC6Ledger(path, fullSeason, c6Content);
        try {
            CompiledC7 compiled = compiledC7(c7Source, fullSeason);
            var d = Era2C7OpenGate.tryOpen(ledger, compiled.frozenRules(), validC7Proof());
            if (!d.opened()) throw new IllegalStateException("setup C7 open failed: " + d.code() + " " + d.message());
            completeMandatoryThroughStage(ledger, 7, Integer.MAX_VALUE);
            if (!ledger.isChapterCompleted(7)) throw new IllegalStateException("setup C7 not completed");
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    static SeasonLedger openC8Ledger(Path path, Path fullSeason, Path c6Content, Path c7Source, Path c8Source)
            throws Exception {
        SeasonLedger ledger = completedC7Ledger(path, fullSeason, c6Content, c7Source);
        try {
            CompiledC8 compiled = compiledC8(c8Source, fullSeason);
            var d = Era2C8OpenGate.tryOpen(ledger, compiled.frozenRules(), validC8Proof());
            if (!d.opened()) throw new IllegalStateException("setup C8 open failed: " + d.code() + " " + d.message());
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    static Era2C8Content decodeC8(SeasonLedger ledger) {
        return Era2C8Catalog.decodeFromLedger(ledger);
    }

    private static final class InMemoryDifficulty implements SeasonEraTransitionAdapter.DifficultyTarget {
        private int difficulty;
        InMemoryDifficulty(int initial) { this.difficulty = initial; }
        int difficulty() { return difficulty; }
        @Override public int readEffectiveDifficulty() { return difficulty; }
        @Override public void applyDifficulty(int targetDifficulty) { this.difficulty = targetDifficulty; }
        @Override public boolean verifyDifficultyMatches(int expectedDifficulty) { return difficulty == expectedDifficulty; }
    }
}
