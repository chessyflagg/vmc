package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1Catalog;
import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.ActionResult;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityPrecheck;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1Models.CompiledEra1Bundle;
import io.wasteland.progression.era1.Era1Models.Era1Manifest;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.era2.Era2C5Engine.C5Result;
import io.wasteland.progression.era2.Era2C5Models.C5Goal;
import io.wasteland.progression.era2.Era2C5Models.C5MachineRegistration;
import io.wasteland.progression.era2.Era2C5Models.C5MachineSnapshot;
import io.wasteland.progression.era2.Era2C5Models.CompiledC5;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.TypedChapterRewardModels;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Pure/vertical regression suite for the isolated Era II C5 (Smelting Workshop) native slice.
 *
 * <p>Usage: {@code Era2NativeC5VerticalTest <tmpDir> <reference/full-season-candidate.json>}
 *
 * <p>This suite never claims Paper/Bukkit runtime execution. Root performs the actual compile, Paper
 * runtime and non-OP client QA. It exercises the real {@link SeasonLedger}, real C1-C4 synthetic frozen
 * rules, real C5 compilation from chapter 5 of the full-season candidate, and strict mock boundaries for
 * Slimefun machine evidence (no Bukkit objects are available in a pure test).
 */
public final class Era2NativeC5VerticalTest {
    private static int pass = 0;

    private static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID QA2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID OUTSIDER = UUID.fromString("00000000-0000-4000-8000-00000000dead");
    private static final String SEASON_ID = "TEST_ONLY_c5_native";
    private static final String WORLD = "wasteland";
    private static final String ENGINEER_NPC_ID = "engineer-qa-0001";
    private static final double ENGINEER_X = -50.5, ENGINEER_Y = 76.0, ENGINEER_Z = 34.5;
    private static final double WORKSHOP_X = -53.5, WORKSHOP_Y = 76.0, WORKSHOP_Z = 34.5;
    private static final int FURNACE_X = -51, FURNACE_Y = 76, FURNACE_Z = 35;
    private static final int GRINDER_X = -55, GRINDER_Y = 76, GRINDER_Z = 35;

    private static final Era1Manifest SYNTHETIC = syntheticManifest();
    private static final CompiledEra1Bundle SYNTHETIC_BUNDLE = Era1Compiler.compile(SYNTHETIC);

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        pass++;
    }

    private static void expectThrows(Class<? extends Throwable> expected, ThrowingRunnable runnable, String message) {
        try {
            runnable.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                pass++;
                return;
            }
            throw new AssertionError("FAIL(" + message + "): expected " + expected.getSimpleName() + " got " + t, t);
        }
        throw new AssertionError("FAIL(" + message + "): expected " + expected.getSimpleName() + " but nothing thrown");
    }

    public static void main(String[] args) throws Exception {
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Path.of("build", "test-tmp", "era2c5native");
        Path fullSeason = args.length > 1 ? Path.of(args[1]) : Path.of("reference", "full-season-candidate.json");
        Files.createDirectories(tmpDir);
        Files.createDirectories(tmpDir.resolve("catalog"));
        check(Files.isRegularFile(fullSeason), "full-season candidate exists: " + fullSeason);

        testCatalogFreezeAndStrictCandidate(tmpDir.resolve("catalog"), fullSeason);
        testOpenGateAndColdRestart(tmpDir.resolve("gate"), fullSeason);
        testFullC5VerticalStagesAttributionAndNoC6(tmpDir.resolve("vertical"), fullSeason);
        testDonationAbortUncertainAndReconcile(tmpDir.resolve("donation"), fullSeason);
        testFaultRestartAndRecipePolicy(tmpDir.resolve("fault"), fullSeason);

        System.out.println("ERA2_NATIVE_C5_VERTICAL_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------ fixtures & helpers

    private static Era1Manifest syntheticManifest() {
        return Era1Catalog.buildTestOnlySyntheticManifest(
                SEASON_ID, 1,
                WORLD, WORLD,
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0,
                84.0, 64.0, 39.0,
                1020.0, 70.0, 1020.0);
    }

    private static Era2C5SiteFixture fixture() {
        return Era2C5SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                ENGINEER_X, ENGINEER_Y, ENGINEER_Z,
                WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z);
    }

    private static void completeMandatoryThroughStage(SeasonLedger ledger, int chapter, int lastStage) {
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

    /** Creates a real ledger with C1-C4 complete but era still 0 (NO era request/advance). */
    private static SeasonLedger createEraZeroC4CompletedLedger(Path path) throws Exception {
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
            if (ledger.currentEra() != 0 || ledger.currentDifficulty() != 0) {
                throw new IllegalStateException("setup expected era=0 before advance");
            }
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    /** Creates a real ledger with C1-C4 complete AND confirmed era=1 / difficulty=1 via the real adapter. */
    private static SeasonLedger openEraOneLedger(Path path) throws Exception {
        SeasonLedger ledger = createEraZeroC4CompletedLedger(path);
        try {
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

    private static Era2C5OpenGate.OpenProof validProof(SeasonLedger ledger) {
        return new Era2C5OpenGate.OpenProof(true, true, true, 1, 1, "native difficulty verified");
    }

    private static SeasonLedger openC5Ledger(Path path, CompiledC5 compiled) throws Exception {
        SeasonLedger ledger = openEraOneLedger(path);
        Era2C5OpenGate.Decision decision = Era2C5OpenGate.tryOpen(ledger, compiled.frozenRules(), validProof(ledger));
        if (!decision.opened()) {
            ledger.close();
            throw new IllegalStateException("setup C5 open failed: " + decision.code() + " " + decision.message());
        }
        if (ledger.currentActiveStage(5) != 1) throw new IllegalStateException("setup C5 stage1 not active");
        return ledger;
    }

    private static CompiledC5 compiledC5(Path fullSeason) {
        return Era2C5Catalog.compileFromFullSeason(fullSeason, SEASON_ID, fixture());
    }

    private static final class InMemoryDifficulty implements SeasonEraTransitionAdapter.DifficultyTarget {
        private int difficulty;
        InMemoryDifficulty(int initial) { this.difficulty = initial; }
        int difficulty() { return difficulty; }
        @Override public int readEffectiveDifficulty() { return difficulty; }
        @Override public void applyDifficulty(int targetDifficulty) { difficulty = targetDifficulty; }
        @Override public boolean verifyDifficultyMatches(int expectedDifficulty) { return difficulty == expectedDifficulty; }
    }

    private static final class FakeInventory implements DonationInventoryGateway {
        private final Map<String, Integer> stock = new HashMap<>();
        private boolean abortNextDebit;
        private boolean throwAfterDebit;

        void put(UUID player, String material, int amount) {
            stock.merge(key(player, material), amount, Integer::sum);
        }

        void setAbortNextDebit(boolean value) { abortNextDebit = value; }
        void setThrowAfterDebit(boolean value) { throwAfterDebit = value; }

        @Override
        public int countPlainMaterial(UUID player, String materialName) {
            return stock.getOrDefault(key(player, materialName), 0);
        }

        @Override
        public boolean debitAndSave(UUID player, String materialName, int amount) throws UncertainDebitException {
            int have = countPlainMaterial(player, materialName);
            if (abortNextDebit) {
                abortNextDebit = false;
                return false;
            }
            if (have < amount) return false;
            stock.put(key(player, materialName), have - amount);
            if (throwAfterDebit) {
                throwAfterDebit = false;
                throw new UncertainDebitException("simulated uncertain inventory save", null);
            }
            return true;
        }

        private static String key(UUID player, String material) {
            return player + "|" + material;
        }
    }

    private static C5MachineSnapshot snapshot(String token, int x, int y, int z, String machine,
                                              List<RecipeItem> inputs, List<RecipeItem> outputs, long ts) {
        return new C5MachineSnapshot(WORLD, x, y, z, machine, token, ts, inputs, outputs);
    }

    private static List<RecipeItem> items(RecipeItem... items) {
        return List.of(items);
    }

    private static boolean scoreEquals(TypedChapterRewardModels.RationalScore actual, long expected) {
        return actual != null && actual.compareTo(new TypedChapterRewardModels.RationalScore(
                BigInteger.valueOf(expected), BigInteger.ONE)) == 0;
    }

    private static Path mutatedCandidate(Path dir, String name, Path fullSeason,
                                         Consumer<Map<String, Object>> mutation) throws Exception {
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeason);
        @SuppressWarnings("unchecked")
        Map<String, Object> copy = (Map<String, Object>) FullSeasonJson.deepCopy(manifest.root());
        mutation.accept(copy);
        Path out = dir.resolve(name);
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, FullSeasonJson.canonicalize(copy), StandardCharsets.UTF_8);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> chapterRoot(Map<String, Object> root, int chapterId) {
        return (Map<String, Object>) ((List<Object>) root.get("chapters")).get(chapterId - 1);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> goalRoot(Map<String, Object> root, int chapterId, String goalId) {
        for (Object o : (List<Object>) chapterRoot(root, chapterId).get("goals")) {
            Map<String, Object> g = (Map<String, Object>) o;
            if (goalId.equals(g.get("goalId"))) return g;
        }
        throw new AssertionError("goal not found: " + goalId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> siteRoot(Map<String, Object> root, String refId) {
        return (Map<String, Object>) ((Map<String, Object>) root.get("siteRegistry")).get(refId);
    }

    private static FullSeasonJson.Num num(int value) {
        return new FullSeasonJson.Num(Integer.toString(value));
    }

    // ------------------------------------------------------------------ 1. catalog / freeze / strict candidate

    private static void testCatalogFreezeAndStrictCandidate(Path dir, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC5 compiled = compiledC5(fullSeason);
        FrozenChapterRules rules = compiled.frozenRules();
        check(rules.chapterId() == 5 && rules.era() == 1 && rules.prerequisites().equals(List.of(4)),
                "C5 frozen rules identify chapter 5 / era 1 / prerequisite 4");
        check(rules.goals().size() == 12, "C5 has 12 frozen goals (11 mandatory + 1 optional)");
        check(rules.goals().stream().filter(GoalSpec::mandatory).mapToInt(GoalSpec::weightPct).sum() == 100,
                "C5 mandatory frozen weights sum to 100");
        check(rules.hasContentBinding() && Era2C5Models.FORMAT_VERSION.equals(rules.contentBinding().contentFormat()),
                "C5 has its own content binding format without touching C4 era1 format");
        check(rules.sharedPool().isEmpty(), "unreviewed C5 reward pool is inactive (empty core sharedPool)");
        check(compiled.contentSignature().matches("[0-9a-f]{64}"), "C5 content signature is sha256 hex");
        check(compiled.content().mode().equals(Era2C5Models.MODE_TEST_ONLY_SYNTHETIC),
                "C5 frozen content is explicitly TEST_ONLY synthetic");
        check(compiled.content().seasonId().equals(SEASON_ID), "C5 frozen content binds the ledger season id");
        check(compiled.content().sourceSeasonId().equals("p3_full_season_candidate"),
                "C5 frozen content records source full-season season id");
        check(compiled.content().engineerNpcId().equals(ENGINEER_NPC_ID), "explicit fixture engineer NPC id frozen");
        check(compiled.content().sites().get(Era2C5Models.ENGINEER_SITE_ID).x() == ENGINEER_X
                        && compiled.content().sites().get(Era2C5Models.WORKSHOP_SITE_ID).z() == WORKSHOP_Z,
                "explicit fixture coordinates frozen, never candidate TBD values");
        check(compiled.content().sites().get(Era2C5Models.ENGINEER_SITE_ID).displayName().equals("营地工程师")
                        && compiled.content().sites().get(Era2C5Models.WORKSHOP_SITE_ID).displayName().equals("营地冶炼工坊"),
                "player-facing site labels contain no TBD/test markers");
        check(compiled.canonicalJson().contains("\"sourceRewardDefinition\""),
                "candidate C5 reward definition retained for later review");
        check(!compiled.canonicalJson().contains("\"rewardDefinition\""),
                "frozen C5 payload exposes no active root rewardDefinition");
        check(TypedChapterRewardModels.parseFrozenRewardSpec(compiled.canonicalJson()).isEmpty(),
                "existing typed reward parser sees no C5 choice/memento receipts");
        check(TypedChapterRewardModels.parseAttachedEntitlements(compiled.canonicalJson()).isEmpty(),
                "existing 9/18 attached coupon parser sees no C5 bonus authorization");
        check(compiled.canonicalJson().contains("\"IRON_INGOT\":36"),
                "candidate source shared pool content is preserved in the read-only source field");

        CompiledC5 again = compiledC5(fullSeason);
        check(compiled.contentSignature().equals(again.contentSignature())
                        && compiled.canonicalJson().equals(again.canonicalJson())
                        && compiled.frozenRules().rulesHash().equals(again.frozenRules().rulesHash()),
                "C5 compile is deterministic across repeated reads");
        check(compiled.content().goals().stream().mapToInt(C5Goal::stageIndex).distinct().count() == 4,
                "all four C5 stages are frozen");

        // Strict candidate mutations must fail closed, never silently correct or rewrite.
        Path wrongTarget = mutatedCandidate(dir, "wrong-target.json", fullSeason,
                r -> goalRoot(r, 5, Era2C5Models.GOAL_TEAM_FURNACE_BATCH).put("target", num(1)));
        expectThrows(IllegalStateException.class,
                () -> Era2C5Catalog.compileFromFullSeason(wrongTarget, SEASON_ID, fixture()),
                "candidate furnace target mutation rejected");
        Path wrongComponents = mutatedCandidate(dir, "wrong-components.json", fullSeason,
                r -> goalRoot(r, 5, Era2C5Models.GOAL_VERIFY_SMELT_RIG).put("slimefunComponents", new ArrayList<>()));
        expectThrows(IllegalStateException.class,
                () -> Era2C5Catalog.compileFromFullSeason(wrongComponents, SEASON_ID, fixture()),
                "candidate missing Slimefun components rejected");
        Path wrongSiteRef = mutatedCandidate(dir, "wrong-site-ref.json", fullSeason,
                r -> goalRoot(r, 5, Era2C5Models.GOAL_NPC_BRIEF).put("siteRefs", List.of("npc_signal_terminal")));
        expectThrows(IllegalStateException.class,
                () -> Era2C5Catalog.compileFromFullSeason(wrongSiteRef, SEASON_ID, fixture()),
                "candidate NPC goal siteRef mutation rejected");
        Path weakGuard = mutatedCandidate(dir, "weak-guard.json", fullSeason,
                r -> goalRoot(r, 5, Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE).put("disallowCoordCouponShortcut", false));
        expectThrows(IllegalStateException.class,
                () -> Era2C5Catalog.compileFromFullSeason(weakGuard, SEASON_ID, fixture()),
                "candidate dropped coupon shortcut guard rejected");
        Path inventedTbd = mutatedCandidate(dir, "invented-tbd.json", fullSeason,
                r -> siteRoot(r, Era2C5Models.ENGINEER_SITE_ID).put("x", num(12)));
        expectThrows(IllegalStateException.class,
                () -> Era2C5Catalog.compileFromFullSeason(inventedTbd, SEASON_ID, fixture()),
                "candidate TBD site carrying invented coordinates rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C5SiteFixture.of("world", ENGINEER_NPC_ID, 1, 2, 3, 4, 5, 6),
                "explicit fixture in foreign world rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C5SiteFixture.of(WORLD, "", 1, 2, 3, 4, 5, 6),
                "explicit fixture without NPC id rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C5SiteFixture.of(WORLD, ENGINEER_NPC_ID, Double.NaN, 2, 3, 4, 5, 6),
                "explicit fixture with NaN coordinate rejected");
    }

    // ------------------------------------------------------------------ 2. opening gate & cold restart

    private static void testOpenGateAndColdRestart(Path dir, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC5 compiled = compiledC5(fullSeason);
        Path earlyPath = dir.resolve("early-era0.ledger");
        try (SeasonLedger early = createEraZeroC4CompletedLedger(earlyPath)) {
            Era2C5OpenGate.Decision d = Era2C5OpenGate.tryOpen(early, compiled.frozenRules(), validProof(early));
            check(!d.allowed() && "ERA_NOT_CONFIRMED".equals(d.code()),
                    "C4-complete but era=0 ledger cannot open C5");
            check(early.frozenRules(5).isEmpty() && !early.isChapterOpen(5),
                    "denied C5 open leaves ledger untouched");
        }

        Path ledgerPath = dir.resolve("gate.ledger");
        String c4RulesHash;
        String c4ContentHash;
        String c4BindingHash;
        CompiledC5 fresh = compiledC5(fullSeason);
        try (SeasonLedger ledger = openEraOneLedger(ledgerPath)) {
            FrozenChapterRules c4 = ledger.frozenRules(4).orElseThrow();
            c4RulesHash = c4.rulesHash();
            c4ContentHash = c4.contentBinding().contentHash();
            c4BindingHash = c4.contentBinding().combinedBindingHash();

            check(Era2C5OpenGate.evaluate(ledger, fresh.frozenRules(), validProof(ledger)).allowed(),
                    "pure gate evaluation allows valid era=1/C4-complete/native-difficulty proof");
            check("NOT_MAIN_THREAD".equals(Era2C5OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C5OpenGate.OpenProof(false, true, true, 1, 1, "")).code()),
                    "off-main-thread C5 open denied");
            check("C5_NOT_AUTHORIZED".equals(Era2C5OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C5OpenGate.OpenProof(true, false, true, 1, 1, "")).code()),
                    "missing explicit C5 QA authorization denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C5OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C5OpenGate.OpenProof(true, true, false, 1, 1, "")).code()),
                    "missing native difficulty proof denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C5OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C5OpenGate.OpenProof(true, true, true, 1, 0, "")).code()),
                    "effective difficulty mismatch denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C5OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C5OpenGate.OpenProof(true, true, true, 0, 1, "")).code()),
                    "stale proof era mismatch denied");
            ledger.setPaused(true);
            check("LEDGER_BLOCKED".equals(Era2C5OpenGate.evaluate(ledger, fresh.frozenRules(), validProof(ledger)).code()),
                    "paused ledger denies C5 open");
            ledger.setPaused(false);
            FrozenChapterRules wrongPoolRules = FrozenChapterRules.freezeWithContent(
                    SEASON_ID, 1, 5, 1, List.of(4), fresh.frozenRules().goals(),
                    Map.of("IRON_INGOT", 1), fresh.frozenRules().contentBinding().manifestVersion(),
                    Era2C5Models.FORMAT_VERSION,
                    fresh.canonicalJson().getBytes(StandardCharsets.UTF_8));
            check("INVALID_C5_FROZEN_CONTENT".equals(Era2C5OpenGate.evaluate(ledger, wrongPoolRules, validProof(ledger)).code()),
                    "tampered/non-empty C5 reward pool rejected by gate");
            FrozenChapterRules wrongSeasonRules = FrozenChapterRules.freezeWithContent(
                    "other_season", 1, 5, 1, List.of(4), fresh.frozenRules().goals(), Map.of(),
                    fresh.frozenRules().contentBinding().manifestVersion(), Era2C5Models.FORMAT_VERSION,
                    fresh.canonicalJson().getBytes(StandardCharsets.UTF_8));
            check("INVALID_C5_FROZEN_CONTENT".equals(Era2C5OpenGate.evaluate(ledger, wrongSeasonRules, validProof(ledger)).code()),
                    "wrong-season frozen C5 rules rejected by gate");

            Era2C5OpenGate.Decision opened = Era2C5OpenGate.tryOpen(ledger, fresh.frozenRules(), validProof(ledger));
            check(opened.opened() && "OPENED".equals(opened.code()), "valid C5 open succeeds exactly once");
            check(ledger.isChapterOpen(5) && ledger.currentActiveStage(5) == 1,
                    "C5 is OPEN at stage 1 after opening");
            for (GoalSpec g : ledger.frozenRules(5).orElseThrow().goals()) {
                check(ledger.goalCount(5, g.goalId()) == 0, "C5 opening fabricates zero contribution: " + g.goalId());
            }
            check(ledger.trackedChapters().equals(List.of(1, 2, 3, 4, 5)), "tracked chapters become exactly 1..5");
            FrozenChapterRules c4After = ledger.frozenRules(4).orElseThrow();
            check(c4After.rulesHash().equals(c4RulesHash)
                            && c4After.contentBinding().contentHash().equals(c4ContentHash)
                            && c4After.contentBinding().combinedBindingHash().equals(c4BindingHash),
                    "C4 frozen rules/content binding remain byte-identical after C5 open");
            Era2C5OpenGate.Decision replay = Era2C5OpenGate.tryOpen(ledger, fresh.frozenRules(), validProof(ledger));
            check(!replay.allowed() && "ALREADY_OPEN".equals(replay.code()),
                    "replayed C5 open denied and does not re-freeze");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, SEASON_ID)) {
            check(reopened.currentEra() == 1 && reopened.currentDifficulty() == 1,
                    "cold restart preserves confirmed era=1 and difficulty=1");
            check(reopened.isChapterCompleted(4) && reopened.isChapterOpen(5),
                    "cold restart preserves C4 completed and C5 open (not auto-completed)");
            check(reopened.eraTransitionState() == EraTransitionState.NONE,
                    "cold restart has no lingering era transition");
            check(reopened.trackedChapters().equals(List.of(1, 2, 3, 4, 5)),
                    "cold restart preserves tracked chapters 1..5");
            FrozenChapterRules c4 = reopened.frozenRules(4).orElseThrow();
            check(c4.rulesHash().equals(c4RulesHash)
                            && c4.contentBinding().contentHash().equals(c4ContentHash)
                            && c4.contentBinding().combinedBindingHash().equals(c4BindingHash),
                    "cold restart preserves C4 frozen hashes/binding unchanged");
            FrozenChapterRules c5 = reopened.frozenRules(5).orElseThrow();
            check(c5.contentBinding().contentHash().equals(fresh.contentSignature())
                            && c5.contentBinding().contentFormat().equals(Era2C5Models.FORMAT_VERSION),
                    "cold restart preserves exact frozen C5 content signature/format");
            check("ALREADY_OPEN".equals(Era2C5OpenGate.evaluate(reopened, fresh.frozenRules(), validProof(reopened)).code()),
                    "gate still refuses already-open C5 after restart");
            for (GoalSpec g : c5.goals()) {
                check(reopened.goalCount(5, g.goalId()) == 0, "cold restart C5 still zero contribution: " + g.goalId());
            }
            Era2C5Engine engine = new Era2C5Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            check(engine.primaryWorld().equals(WORLD)
                            && engine.engineerNpcId().equals(ENGINEER_NPC_ID)
                            && engine.workshopSite().x() == WORKSHOP_X,
                    "cold restart engine decodes frozen C5 fixture/content from ledger only");
            check(engine.currentlyOpenC5Goals().size() == 2,
                    "cold restart engine exposes the two open stage-1 goals");
        }
    }

    // ------------------------------------------------------------------ 3. full vertical slice

    private static void testFullC5VerticalStagesAttributionAndNoC6(Path dir, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC5 compiled = compiledC5(fullSeason);
        Path ledgerPath = dir.resolve("vertical.ledger");
        C5RecipePolicy policy = C5RecipePolicy.builder()
                .allow(Era2C5Models.MACHINE_ELECTRIC_FURNACE, Map.of("IRON_ORE", 1), Map.of("IRON_INGOT", 1))
                .allow(Era2C5Models.MACHINE_ELECTRIC_FURNACE, Map.of("COPPER_ORE", 1), Map.of("COPPER_INGOT", 1))
                .allow(Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER, Map.of("IRON_ORE", 1), Map.of("IRON_DUST", 2))
                .build();

        String pathForRestart = ledgerPath.toString();
        String c4RulesHash, c4ContentHash;
        try (SeasonLedger ledger = openC5Ledger(ledgerPath, compiled)) {
            c4RulesHash = ledger.frozenRules(4).orElseThrow().rulesHash();
            c4ContentHash = ledger.frozenRules(4).orElseThrow().contentBinding().contentHash();
            TerritoryPolicy territory = (world, x, y, z, player) ->
                    WORLD.equals(world) && x == (int) Math.floor(WORKSHOP_X) && z == (int) Math.floor(WORKSHOP_Z)
                            && QA2.equals(player) ? FacilityScope.foreignClaim() : FacilityScope.unclaimed();
            Era2C5Engine engine = new Era2C5Engine(ledger, territory, policy);
            check(ledger.currentActiveStage(5) == 1, "vertical starts at C5 stage 1");

            FakeInventory inv = new FakeInventory();
            inv.put(QA1, "IRON_INGOT", 24);
            inv.put(QA1, "COAL", 32);
            inv.put(QA2, "COPPER_INGOT", 24);
            inv.put(QA2, "REDSTONE", 24);
            inv.put(QA2, "SMOOTH_STONE", 16);

            // Stage order: stage 2 delivery / facility and stage 3 production are closed during stage 1.
            C5Result earlyDonate = engine.onDonate(QA1, "iron", 24, inv);
            check(!earlyDonate.credited() && "STAGE_NOT_OPEN".equals(earlyDonate.code()),
                    "stage-2 delivery denied during stage 1");
            check(inv.countPlainMaterial(QA1, "IRON_INGOT") == 24, "denied early delivery deducted nothing");
            FacilityPrecheck earlyRig = engine.precheckFacilityVerify(
                    QA1, Era2C5Models.GOAL_VERIFY_SMELT_RIG, WORLD, (int) Math.floor(WORKSHOP_X), 76, (int) Math.floor(WORKSHOP_Z), 1000L);
            check(!earlyRig.allowed() && "STAGE_NOT_OPEN".equals(earlyRig.denial().code()),
                    "stage-2 facility verify denied during stage 1");
            C5MachineRegistration furnaceReg = new C5MachineRegistration(
                    WORLD, FURNACE_X, FURNACE_Y, FURNACE_Z, Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                    "team-smelt", QA1, java.util.Set.of(QA1, QA2));
            C5MachineRegistration grinderReg = new C5MachineRegistration(
                    WORLD, GRINDER_X, GRINDER_Y, GRINDER_Z, Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER,
                    "team-smelt", QA1, java.util.Set.of(QA1, QA2));
            C5MachineSnapshot f1 = snapshot("f1", FURNACE_X, FURNACE_Y, FURNACE_Z,
                    Era2C5Models.MACHINE_ELECTRIC_FURNACE, items(new RecipeItem("IRON_ORE", 1)),
                    items(new RecipeItem("IRON_INGOT", 1)), 500_000L);
            check("STAGE_NOT_OPEN".equals(engine.onTeamProductionSnapshot(f1, furnaceReg).code()),
                    "stage-3 production denied during stage 1");

            // NPC exact binding boundaries.
            check("NOT_WHITELISTED".equals(engine.onNpcInteract(OUTSIDER, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).code()),
                    "non-whitelisted NPC interaction denied");
            check("UNREGISTERED_NPC".equals(engine.onNpcInteract(QA1, false, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).code()),
                    "unregistered FancyNpcs NPC denied");
            check("UNLINKED_NPC".equals(engine.onNpcInteract(QA1, true, "营地工程师", "decoy-engineer",
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).code()),
                    "decoy engineer NPC id denied");
            check("WRONG_WORLD".equals(engine.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID,
                    "other-world", ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).code()),
                    "engineer NPC in wrong world denied");
            check("NPC_OUT_OF_SITE".equals(engine.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X + 7, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 7, ENGINEER_Y, ENGINEER_Z).code()),
                    "engineer NPC outside frozen site denied");
            check("PLAYER_TOO_FAR".equals(engine.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X, ENGINEER_Y + 7, ENGINEER_Z).code()),
                    "far player cannot talk to engineer");
            C5Result brief = engine.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z);
            check(brief.credited() && ledger.goalCount(5, Era2C5Models.GOAL_NPC_BRIEF) == 1,
                    "valid engineer brief credited once");
            check("STAGE_NOT_OPEN".equals(engine.onNpcInteract(QA2, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).code()),
                    "brief cannot be repeated by another player; signoff not open yet");

            // Walking site visit boundaries, including teleport landing guard.
            check("WRONG_WORLD".equals(engine.onInspectWorkshopSite(QA1, "other-world",
                    WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z, false, true, 10_000L).code()),
                    "workshop visit in wrong world denied");
            check("TOO_FAR".equals(engine.onInspectWorkshopSite(QA1, WORLD,
                    WORKSHOP_X + 7, WORKSHOP_Y, WORKSHOP_Z, false, true, 10_000L).code()),
                    "workshop visit outside 6 blocks denied");
            check("CHUNK_NOT_LOADED".equals(engine.onInspectWorkshopSite(QA1, WORLD,
                    WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z, false, false, 10_000L).code()),
                    "workshop visit with unloaded chunk denied without force-load");
            check("COORD_COUPON_SHORTCUT".equals(engine.onInspectWorkshopSite(QA1, WORLD,
                    WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z, true, true, 10_000L).code()),
                    "coordinate coupon shortcut denied at workshop visit");
            engine.recordTeleportDestination(QA1, 10_000L, WORLD, WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z);
            check("TELEPORT_ARRIVAL_GUARD".equals(engine.onInspectWorkshopSite(QA1, WORLD,
                    WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z, false, true, 30_000L).code()),
                    "teleport landing inside site cannot report even after waiting");
            engine.clearTeleportArrivalIfOutside(QA1, WORLD, WORKSHOP_X + 20, WORKSHOP_Y, WORKSHOP_Z);
            check("TELEPORT_SHORTCUT".equals(engine.onInspectWorkshopSite(QA1, WORLD,
                    WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z, false, true, 12_000L).code()),
                    "5-second post-teleport guard still blocks early report after walking out");
            C5Result visit = engine.onInspectWorkshopSite(QA1, WORLD,
                    WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z, false, true, 16_000L);
            check(visit.credited() && ledger.goalCount(5, Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE) == 1,
                    "walked-in site registration credited after leaving teleport landing and guard");
            check(ledger.currentActiveStage(5) == 2, "stage 1 mandatory goals advance C5 to stage 2");
            check("STAGE_NOT_OPEN".equals(engine.onInspectWorkshopSite(QA2, WORLD,
                    WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z, false, true, 20_000L).code()),
                    "completed workshop visit cannot be repeated by another player");

            // Stage 2 actual two-phase delivery and deduction.
            check("UNKNOWN_GOAL".equals(engine.onDonate(QA1, "gold", 1, inv).code()),
                    "unknown delivery goal rejected");
            check("INVALID_AMOUNT".equals(engine.onDonate(QA1, "iron", 0, inv).code()),
                    "zero delivery amount rejected without debit");
            check(inv.countPlainMaterial(QA1, "IRON_INGOT") == 24, "invalid amount deducted nothing");
            C5Result ironPart = engine.onDonate(QA1, "iron", 10, inv);
            check(ironPart.credited() && ironPart.delta() == 10 && ironPart.newCount() == 10,
                    "partial iron delivery credited 10");
            check(inv.countPlainMaterial(QA1, "IRON_INGOT") == 14, "partial iron delivery deducted exactly 10");
            C5Result ironRest = engine.onDonate(QA1, "iron", null, inv);
            check(ironRest.credited() && ironRest.delta() == 14 && ironRest.newCount() == 24,
                    "remaining iron auto-offer clamped to exact remaining 14");
            check(inv.countPlainMaterial(QA1, "IRON_INGOT") == 0, "iron delivery deducted exactly 24 total");
            check("STAGE_NOT_OPEN".equals(engine.onDonate(QA1, "iron", 1, inv).code()),
                    "completed iron goal cannot debit again");
            check(inv.countPlainMaterial(QA1, "IRON_INGOT") == 0, "repeated iron attempt removed no extra items");
            check(engine.onDonate(QA2, "copper", 24, inv).credited() && inv.countPlainMaterial(QA2, "COPPER_INGOT") == 0,
                    "QA2 copper delivery deducted exactly 24 and credited QA2");
            check(engine.onDonate(QA1, "coal", 32, inv).credited() && inv.countPlainMaterial(QA1, "COAL") == 0,
                    "QA1 coal delivery deducted exactly 32");
            check(engine.onDonate(QA2, "redstone", 24, inv).credited()
                            && inv.countPlainMaterial(QA2, "REDSTONE") == 0,
                    "QA2 redstone delivery deducted exactly 24");
            check("STAGE_NOT_OPEN".equals(engine.onDonate(QA2, "smooth_stone", 16, inv).code()),
                    "stage-4 smooth stone delivery denied during stage 2");
            check(inv.countPlainMaterial(QA2, "SMOOTH_STONE") == 16, "denied stage-4 delivery deducted nothing");

            // Stage 2 atomic read-only Slimefun facility verification (scope/throttle/missing components).
            int wsx = (int) Math.floor(WORKSHOP_X), wsy = (int) Math.floor(WORKSHOP_Y), wsz = (int) Math.floor(WORKSHOP_Z);
            FacilityPrecheck foreign = engine.precheckFacilityVerify(QA2, Era2C5Models.GOAL_VERIFY_SMELT_RIG,
                    WORLD, wsx, wsy, wsz, 1000L);
            check(!foreign.allowed() && "FOREIGN_PRIVATE_CLAIM".equals(foreign.denial().code()),
                    "facility verify in foreign claim denied");
            FacilityPrecheck outside = engine.precheckFacilityVerify(QA1, Era2C5Models.GOAL_VERIFY_SMELT_RIG,
                    WORLD, wsx - 30, wsy, wsz, 1000L);
            check(!outside.allowed() && "OUTSIDE_WORKSHOP".equals(outside.denial().code()),
                    "facility verify outside registered workshop denied");
            FacilityPrecheck preRig = engine.precheckFacilityVerify(QA1, Era2C5Models.GOAL_VERIFY_SMELT_RIG,
                    WORLD, wsx, wsy, wsz, 4000L);
            check(preRig.allowed() && preRig.scope().kind() == Era1C1Engine.ScopeKind.PUBLIC_ZONE,
                    "unclaimed workshop center resolves to public workshop scope");
            check("THROTTLED".equals(engine.precheckFacilityVerify(QA1, Era2C5Models.GOAL_VERIFY_SMELT_RIG,
                    WORLD, wsx, wsy, wsz, 4500L).denial().code()), "facility verify throttle enforced");
            check(!engine.columnMatchesFacilityScope(preRig.scope(), WORLD, wsx + 30, wsy, wsz, QA1),
                    "column outside workshop public scope rejected");
            check("INVALID_COMPONENT_COUNTS".equals(engine.completeFacilityVerify(QA1, Era2C5Models.GOAL_VERIFY_SMELT_RIG,
                    preRig.scope(), WORLD, wsx, wsy, wsz, Map.of("COAL_GENERATOR", -1)).code()),
                    "negative facility count rejected");
            check("MISSING_SLIMEFUN_COMPONENTS".equals(engine.completeFacilityVerify(QA1, Era2C5Models.GOAL_VERIFY_SMELT_RIG,
                    preRig.scope(), WORLD, wsx, wsy, wsz,
                    Map.of("COAL_GENERATOR", 1, "ENERGY_REGULATOR", 1)).code()),
                    "partial facility (missing electric furnace) rejected atomically");
            Map<String, Integer> rigCounts = new LinkedHashMap<>();
            rigCounts.put("COAL_GENERATOR", 1);
            rigCounts.put("ENERGY_REGULATOR", 1);
            rigCounts.put("ELECTRIC_FURNACE", 1);
            C5Result rig = engine.completeFacilityVerify(QA1, Era2C5Models.GOAL_VERIFY_SMELT_RIG,
                    preRig.scope(), WORLD, wsx, wsy, wsz, rigCounts);
            check(rig.credited() && ledger.goalCount(5, Era2C5Models.GOAL_VERIFY_SMELT_RIG) == 1,
                    "complete same-scope read-only smelt rig verified");
            check("ALREADY_CREDITED".equals(engine.completeFacilityVerify(QA1, Era2C5Models.GOAL_VERIFY_SMELT_RIG,
                    preRig.scope(), WORLD, wsx, wsy, wsz, rigCounts).code()),
                    "replayed facility verify cannot credit again");
            FacilityPrecheck preSolar = engine.precheckFacilityVerify(QA1, Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY,
                    WORLD, wsx, wsy, wsz, 7000L);
            check(preSolar.allowed(), "optional solar verify precheck allowed");
            C5Result solar = engine.completeFacilityVerify(QA1, Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY,
                    preSolar.scope(), WORLD, wsx, wsy, wsz, Map.of("SOLAR_GENERATOR", 1));
            check(solar.credited() && ledger.goalCount(5, Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY) == 1,
                    "optional read-only solar existence verified");
            check("ALREADY_CREDITED".equals(engine.precheckFacilityVerify(QA1, Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY,
                    WORLD, wsx, wsy, wsz, 10000L).denial().code()),
                    "optional solar verification cannot be repeated");
            check(ledger.currentActiveStage(5) == 3,
                    "stage 2 mandatory goals advance C5 to stage 3 (optional solar not required for stage)");

            // Stage 3: strict machine/world/team/recipe/asynchronous boundaries.
            check("WRONG_WORLD".equals(engine.onTeamProductionSnapshot(
                    new C5MachineSnapshot("other-world", FURNACE_X, FURNACE_Y, FURNACE_Z,
                            Era2C5Models.MACHINE_ELECTRIC_FURNACE, "wrong-world", 500_001L,
                            items(new RecipeItem("IRON_ORE", 1)), items(new RecipeItem("IRON_INGOT", 1))),
                    furnaceReg).code()), "machine snapshot in wrong world rejected");
            check("OUTSIDE_WORKSHOP".equals(engine.onTeamProductionSnapshot(
                    snapshot("outside", FURNACE_X - 40, FURNACE_Y, FURNACE_Z, Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                            items(new RecipeItem("IRON_ORE", 1)), items(new RecipeItem("IRON_INGOT", 1)), 500_002L),
                    new C5MachineRegistration(WORLD, FURNACE_X - 40, FURNACE_Y, FURNACE_Z,
                            Era2C5Models.MACHINE_ELECTRIC_FURNACE, "team-smelt", QA1, java.util.Set.of(QA1))).code()),
                    "machine outside registered workshop area rejected");
            check("INVALID_MACHINE_SNAPSHOT".equals(engine.onTeamProductionSnapshot(
                    snapshot("bad-machine", FURNACE_X, FURNACE_Y, FURNACE_Z, "COAL_GENERATOR",
                            items(new RecipeItem("COAL", 1)), items(new RecipeItem("COAL", 1)), 500_003L),
                    furnaceReg).code()), "non-production machine id rejected at snapshot boundary");
            check("TEAM_OWNERSHIP_UNVERIFIED".equals(engine.onTeamProductionSnapshot(
                    snapshot("no-team", FURNACE_X, FURNACE_Y, FURNACE_Z, Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                            items(new RecipeItem("IRON_ORE", 1)), items(new RecipeItem("IRON_INGOT", 1)), 500_004L),
                    null).code()), "unregistered machine has no guessed owner");
            C5MachineRegistration wrongMachineReg = new C5MachineRegistration(
                    WORLD, GRINDER_X, GRINDER_Y, GRINDER_Z, Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER,
                    "team-smelt", QA1, java.util.Set.of(QA1));
            check("FACILITY_MISMATCH".equals(engine.onTeamProductionSnapshot(f1, wrongMachineReg).code()),
                    "registration for another machine/coord rejected");
            C5MachineRegistration blankTeam = new C5MachineRegistration(
                    WORLD, FURNACE_X, FURNACE_Y, FURNACE_Z, Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                    "", QA1, java.util.Set.of(QA1));
            check("TEAM_OWNERSHIP_UNVERIFIED".equals(engine.onTeamProductionSnapshot(f1, blankTeam).code()),
                    "blank team id rejected");
            C5MachineRegistration repNotMember = new C5MachineRegistration(
                    WORLD, FURNACE_X, FURNACE_Y, FURNACE_Z, Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                    "team-smelt", QA2, java.util.Set.of(QA1));
            check("TEAM_OWNERSHIP_UNVERIFIED".equals(engine.onTeamProductionSnapshot(f1, repNotMember).code()),
                    "representative not in explicit member set rejected");
            C5MachineRegistration outsiderRep = new C5MachineRegistration(
                    WORLD, FURNACE_X, FURNACE_Y, FURNACE_Z, Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                    "team-smelt", OUTSIDER, java.util.Set.of(OUTSIDER));
            check("NON_WHITELISTED_PARTICIPANT".equals(engine.onTeamProductionSnapshot(f1, outsiderRep).code()),
                    "non-whitelisted representative rejected");
            C5MachineRegistration outsiderMember = new C5MachineRegistration(
                    WORLD, FURNACE_X, FURNACE_Y, FURNACE_Z, Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                    "team-smelt", QA1, java.util.Set.of(QA1, OUTSIDER));
            check("UNAUTHORIZED_TEAM_MEMBER".equals(engine.onTeamProductionSnapshot(f1, outsiderMember).code()),
                    "registered team containing unauthorized member rejected");
            C5MachineSnapshot wrongRecipe = snapshot("wrong-recipe", FURNACE_X, FURNACE_Y, FURNACE_Z,
                    Era2C5Models.MACHINE_ELECTRIC_FURNACE, items(new RecipeItem("STONE", 1)),
                    items(new RecipeItem("IRON_INGOT", 1)), 500_005L);
            check("RECIPE_MISMATCH".equals(engine.onTeamProductionSnapshot(wrongRecipe, furnaceReg).code()),
                    "low-cost wrong recipe rejected");
            C5MachineSnapshot wrongOutput = snapshot("wrong-output", FURNACE_X, FURNACE_Y, FURNACE_Z,
                    Era2C5Models.MACHINE_ELECTRIC_FURNACE, items(new RecipeItem("IRON_ORE", 1)),
                    items(new RecipeItem("IRON_INGOT", 2)), 500_006L);
            check("RECIPE_MISMATCH".equals(engine.onTeamProductionSnapshot(wrongOutput, furnaceReg).code()),
                    "recipe output amount mismatch rejected");
            C5MachineSnapshot emptyInput = new C5MachineSnapshot(WORLD, FURNACE_X, FURNACE_Y, FURNACE_Z,
                    Era2C5Models.MACHINE_ELECTRIC_FURNACE, "empty-input", 500_007L,
                    List.of(), items(new RecipeItem("IRON_INGOT", 1)));
            check(!engine.enqueueAsyncMachineSnapshot(emptyInput),
                    "empty-input snapshot rejected at async queue boundary");
            check(ledger.goalCount(5, Era2C5Models.GOAL_TEAM_FURNACE_BATCH) == 0
                            && ledger.goalCount(5, Era2C5Models.GOAL_TEAM_GRINDER_BATCH) == 0,
                    "all invalid machine/team/recipe attempts leave production counts at zero");

            // Async boundary: off-thread enqueue only copies into bounded queue; zero ledger progress until main processing.
            AtomicBoolean enqueued = new AtomicBoolean(false);
            Thread worker = new Thread(() -> enqueued.set(engine.enqueueAsyncMachineSnapshot(f1)));
            worker.start();
            worker.join(5000L);
            check(!worker.isAlive() && enqueued.get(), "worker thread enqueues immutable machine snapshot");
            check(engine.pendingMachineSnapshotCount() == 1, "async snapshot only queued");
            check(ledger.goalCount(5, Era2C5Models.GOAL_TEAM_FURNACE_BATCH) == 0,
                    "async enqueue alone sets zero progress");
            List<C5Result> processed = engine.processPendingTeamOrders(Map.of(furnaceReg.facilityKey(), furnaceReg));
            check(processed.size() == 1 && processed.get(0).credited()
                            && ledger.goalCount(5, Era2C5Models.GOAL_TEAM_FURNACE_BATCH) == 1,
                    "explicit main processing credits first real furnace batch");
            check("DUPLICATE_OR_BLOCKED".equals(engine.onTeamProductionSnapshot(f1, furnaceReg).code()),
                    "replayed furnace event token denied");
            check(ledger.goalCount(5, Era2C5Models.GOAL_TEAM_FURNACE_BATCH) == 1,
                    "replayed furnace token did not add progress");
            C5MachineSnapshot crossToken = snapshot("f1", GRINDER_X, GRINDER_Y, GRINDER_Z,
                    Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER, items(new RecipeItem("IRON_ORE", 1)),
                    items(new RecipeItem("IRON_DUST", 2)), 500_008L);
            check("DUPLICATE_OR_BLOCKED".equals(engine.onTeamProductionSnapshot(crossToken, grinderReg).code()),
                    "same native event token cannot be reused for another machine goal");
            check(ledger.goalCount(5, Era2C5Models.GOAL_TEAM_GRINDER_BATCH) == 0,
                    "cross-goal token replay added no grinder progress");

            for (int i = 2; i <= 8; i++) {
                C5MachineSnapshot s = snapshot("f" + i, FURNACE_X, FURNACE_Y, FURNACE_Z,
                        Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                        items(new RecipeItem("IRON_ORE", 1)), items(new RecipeItem("IRON_INGOT", 1)), 500_100L + i);
                C5Result r = engine.onTeamProductionSnapshot(s, furnaceReg);
                check(r.credited() && ledger.goalCount(5, Era2C5Models.GOAL_TEAM_FURNACE_BATCH) == i,
                        "furnace batch " + i + " credited exactly once");
            }
            check("ALREADY_CREDITED".equals(engine.onTeamProductionSnapshot(
                    snapshot("f9", FURNACE_X, FURNACE_Y, FURNACE_Z, Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                            items(new RecipeItem("IRON_ORE", 1)), items(new RecipeItem("IRON_INGOT", 1)), 500_200L),
                    furnaceReg).code()), "ninth furnace batch blocked at target 8");
            for (int i = 1; i <= 4; i++) {
                C5MachineSnapshot s = snapshot("g" + i, GRINDER_X, GRINDER_Y, GRINDER_Z,
                        Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER,
                        items(new RecipeItem("IRON_ORE", 1)), items(new RecipeItem("IRON_DUST", 2)), 500_300L + i);
                C5Result r = engine.onTeamProductionSnapshot(s, grinderReg);
                check(r.credited() && ledger.goalCount(5, Era2C5Models.GOAL_TEAM_GRINDER_BATCH) == i,
                        "grinder batch " + i + " credited exactly once");
            }
            check("ALREADY_CREDITED".equals(engine.onTeamProductionSnapshot(
                    snapshot("g5", GRINDER_X, GRINDER_Y, GRINDER_Z, Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER,
                            items(new RecipeItem("IRON_ORE", 1)), items(new RecipeItem("IRON_DUST", 2)), 500_400L),
                    grinderReg).code()), "fifth grinder batch blocked at target 4");
            check(ledger.goalCount(5, Era2C5Models.GOAL_TEAM_FURNACE_BATCH) == 8
                            && ledger.goalCount(5, Era2C5Models.GOAL_TEAM_GRINDER_BATCH) == 4,
                    "furnace 8/8 and grinder 4/4 exact production counts");
            check(ledger.currentActiveStage(5) == 4, "stage 3 production advances C5 to stage 4");

            // Sign-off is blocked until the last mandatory smooth stone delivery is real.
            check("PREREQUISITES_INCOMPLETE".equals(engine.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).code()),
                    "NPC sign-off blocked while smooth stone prerequisite is incomplete");
            check(!ledger.isChapterCompleted(5), "blocked sign-off did not complete C5");
            C5Result smooth = engine.onDonate(QA2, "smooth_stone", 16, inv);
            check(smooth.credited() && inv.countPlainMaterial(QA2, "SMOOTH_STONE") == 0
                            && ledger.goalCount(5, Era2C5Models.GOAL_DELIVER_SMOOTH_STONE) == 16,
                    "QA2 smooth stone delivery deducted exactly 16");
            C5Result signoff = engine.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z);
            check(signoff.credited() && signoff.chapterCompleted() && !signoff.c6Opened(),
                    "final sign-off completes C5 but does not open C6");
            check(!Era2C5Engine.C6_NATIVE_WIRING_AVAILABLE && !ledger.isChapterOpen(6)
                            && ledger.frozenRules(6).isEmpty(),
                    "C6 remains unopened/unfrozen because native C6 wiring is absent");
            check(signoff.message().contains("第 6 章"), "sign-off message truthfully explains C6 is not yet playable");
            check("CHAPTER_NOT_OPEN".equals(engine.onNpcInteract(QA2, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).code()),
                    "replayed sign-off after completion rejected");

            // Exact rational attribution: machine orders belong ONLY to explicit team representative QA1.
            Map<UUID, TypedChapterRewardModels.RationalScore> scores = ledger.settledScoresForChapter(5);
            check(scores.size() == 2, "C5 settlement has exactly two real contributors");
            check(scoreEquals(scores.get(QA1), 84L),
                    "QA1 score 84 = brief5+visit5+iron8+coal6+rig10+furnace20+grinder15+signoff15");
            check(scoreEquals(scores.get(QA2), 16L),
                    "QA2 score 16 = copper6+redstone5+smooth_stone5; no online-count split of machine orders");
            check(ledger.receiptStatus(5, QA1) == ReceiptStatus.EMPTY
                            && ledger.receiptItems(5, QA1).isEmpty()
                            && ledger.receiptStatus(5, QA2) == ReceiptStatus.EMPTY,
                    "C5 unreviewed shared pool creates no payable item receipt");
            check(ledger.allChoiceReceipts().stream().noneMatch(c -> c.chapterId() == 5)
                            && ledger.allMementoReceipts().stream().noneMatch(m -> m.chapterId() == 5)
                            && ledger.allBonusReceipts().stream().noneMatch(b -> b.chapterId() == 5),
                    "C5 creates no choice/memento/attached-bonus receipts in this slice");
            FrozenChapterRules c4After = ledger.frozenRules(4).orElseThrow();
            check(c4After.rulesHash().equals(c4RulesHash)
                            && c4After.contentBinding().contentHash().equals(c4ContentHash),
                    "C4 frozen rules/content unchanged after full C5 completion");
            check(ledger.currentEra() == 1 && ledger.eraTransitionState() == EraTransitionState.NONE,
                    "C5 completion does not auto-advance era or era transition");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(Path.of(pathForRestart), SEASON_ID)) {
            check(reopened.isChapterCompleted(5) && !reopened.isChapterOpen(5) && !reopened.isChapterOpen(6),
                    "cold restart preserves C5 completed and C6 unopened");
            Map<UUID, TypedChapterRewardModels.RationalScore> scores = reopened.settledScoresForChapter(5);
            check(scoreEquals(scores.get(QA1), 84L) && scoreEquals(scores.get(QA2), 16L),
                    "cold restart preserves exact C5 attribution scores");
            FrozenChapterRules c4 = reopened.frozenRules(4).orElseThrow();
            check(c4.rulesHash().equals(c4RulesHash) && c4.contentBinding().contentHash().equals(c4ContentHash),
                    "cold restart preserves C4 frozen hashes after C5 completion");
            Era2C5Engine restarted = new Era2C5Engine(reopened, TerritoryPolicy.NO_LANDCLAIM, policy);
            check(restarted.currentlyOpenC5Goals().isEmpty(), "completed cold-restarted C5 exposes no open goals");
            check("CHAPTER_NOT_OPEN".equals(restarted.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID,
                    WORLD, ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).code()),
                    "completed cold-restarted C5 rejects replayed sign-off");
        }
    }

    // ------------------------------------------------------------------ 4. donation abort / uncertain / reconcile

    private static void testDonationAbortUncertainAndReconcile(Path dir, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC5 compiled = compiledC5(fullSeason);
        try (SeasonLedger ledger = openC5Ledger(dir.resolve("donation.ledger"), compiled)) {
            Era2C5Engine engine = new Era2C5Engine(ledger, TerritoryPolicy.NO_LANDCLAIM);
            check(engine.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID, WORLD,
                    ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).credited(),
                    "donation setup brief credited");
            check(engine.onInspectWorkshopSite(QA1, WORLD, WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z,
                    false, true, 10_000L).credited(), "donation setup workshop visit credited");
            check(ledger.currentActiveStage(5) == 2, "donation setup reached stage 2");

            FakeInventory inv = new FakeInventory();
            inv.put(QA1, "IRON_INGOT", 24);
            inv.setAbortNextDebit(true);
            check("DEBIT_ABORTED".equals(engine.onDonate(QA1, "iron", 24, inv).code()),
                    "aborted debit safely releases reservation");
            check(ledger.pendingDonationTx().isEmpty(), "aborted debit leaves no pending tx");
            check(ledger.goalCount(5, Era2C5Models.GOAL_DELIVER_IRON_INGOT) == 0, "aborted debit credited zero");
            check(inv.countPlainMaterial(QA1, "IRON_INGOT") == 24, "aborted debit removed no items");

            inv.setThrowAfterDebit(true);
            check("UNCERTAIN_PENDING".equals(engine.onDonate(QA1, "iron", 24, inv).code()),
                    "uncertain debit leaves explicit pending tx");
            var pending = ledger.pendingDonationTx().orElseThrow();
            check(pending.chapterId() == 5 && Era2C5Models.GOAL_DELIVER_IRON_INGOT.equals(pending.goalId()),
                    "pending tx belongs to C5 iron goal");
            check(inv.countPlainMaterial(QA1, "IRON_INGOT") == 0, "uncertain debit happened exactly once");
            check("LEDGER_BLOCKED".equals(engine.onDonate(QA1, "copper", 1, inv).code()),
                    "pending tx blocks further C5 donations");
            check("NOT_FOUND".equals(engine.reconcilePendingDonation("wrong-tx", true).code()),
                    "wrong tx id cannot reconcile");
            check(engine.reconcilePendingDonation(pending.txId(), false).credited(),
                    "confirmed not-debited reconciliation accepted");
            check(ledger.pendingDonationTx().isEmpty()
                            && ledger.goalCount(5, Era2C5Models.GOAL_DELIVER_IRON_INGOT) == 0,
                    "not-debited reconciliation credits zero and clears pending");

            inv.put(QA1, "IRON_INGOT", 24);
            inv.setThrowAfterDebit(true);
            check("UNCERTAIN_PENDING".equals(engine.onDonate(QA1, "iron", 24, inv).code()),
                    "second uncertain debit pending");
            var uncertain = ledger.pendingDonationTx().orElseThrow();
            check(engine.reconcilePendingDonation(uncertain.txId(), true).credited(),
                    "audited debited reconciliation credits exact amount");
            check(ledger.goalCount(5, Era2C5Models.GOAL_DELIVER_IRON_INGOT) == 24,
                    "reconciled iron count exact 24");
            check(ledger.pendingDonationTx().isEmpty(), "reconciled pending tx cleared");
            check("NOT_FOUND".equals(engine.reconcilePendingDonation(uncertain.txId(), true).code()),
                    "replayed reconciliation rejected");
            check("STAGE_NOT_OPEN".equals(engine.onDonate(QA1, "iron", 1, inv).code()),
                    "completed iron goal cannot debit after reconciliation");
            check(inv.countPlainMaterial(QA1, "IRON_INGOT") == 0, "replayed donation removed no extra items");

            check(ledger.reserveDonationTx("outsider-c5-tx", 5, Era2C5Models.GOAL_DELIVER_COAL, OUTSIDER, 4).isPresent(),
                    "seeded outsider pending tx for audit test");
            check("NON_WHITELISTED_PLAYER".equals(engine.reconcilePendingDonation("outsider-c5-tx", true).code()),
                    "reconcile refuses non-whitelisted tx owner");
            check(ledger.resolveDonationTx("outsider-c5-tx", false), "cleanup outsider pending tx");

            ledger.setPaused(true);
            inv.put(QA1, "COAL", 32);
            check("LEDGER_BLOCKED".equals(engine.onDonate(QA1, "coal", 32, inv).code()),
                    "paused ledger blocks delivery");
            check(inv.countPlainMaterial(QA1, "COAL") == 32, "paused ledger deducted nothing");
            ledger.setPaused(false);
        }
    }

    // ------------------------------------------------------------------ 5. fault / restart / recipe policy

    private static void testFaultRestartAndRecipePolicy(Path dir, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        C5RecipePolicy deny = C5RecipePolicy.denyAll();
        check(!deny.configured(Era2C5Models.MACHINE_ELECTRIC_FURNACE)
                        && deny.match(Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                        items(new RecipeItem("IRON_ORE", 1)), items(new RecipeItem("IRON_INGOT", 1))).isEmpty(),
                "empty recipe policy is fail-closed");
        C5RecipePolicy parsed = C5RecipePolicy.parseConfig(
                "IRON_ORE>IRON_INGOT;COPPER_ORE+COAL*2>COPPER_INGOT*2",
                "IRON_ORE>IRON_DUST*2");
        check(parsed.configured(Era2C5Models.MACHINE_ELECTRIC_FURNACE)
                        && parsed.recipeCount(Era2C5Models.MACHINE_ELECTRIC_FURNACE) == 2
                        && parsed.recipeCount(Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER) == 1,
                "explicit recipe config parsed without inventing recipe IDs");
        check(parsed.match(Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                        items(new RecipeItem("COAL", 2), new RecipeItem("COPPER_ORE", 1)),
                        items(new RecipeItem("COPPER_INGOT", 2))).isPresent(),
                "multi-input recipe matches regardless of snapshot order");
        check(parsed.match(Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                        items(new RecipeItem("COPPER_ORE", 1), new RecipeItem("COAL", 1)),
                        items(new RecipeItem("COPPER_INGOT", 2))).isEmpty(),
                "wrong input amount does not match recipe");
        check(parsed.match(Era2C5Models.MACHINE_ELECTRIC_FURNACE,
                        items(new RecipeItem("COPPER_ORE", 1), new RecipeItem("COAL", 2)),
                        items(new RecipeItem("COPPER_INGOT", 1))).isEmpty(),
                "wrong output amount does not match recipe");
        check(parsed.match(Era2C5Models.MACHINE_ELECTRIC_FURNACE, List.of(),
                        items(new RecipeItem("IRON_INGOT", 1))).isEmpty(),
                "empty input cannot match");
        expectThrows(IllegalArgumentException.class,
                () -> C5RecipePolicy.parseConfig("IRON_ORE->IRON_INGOT", ""),
                "malformed recipe arrow rejected");
        expectThrows(IllegalArgumentException.class,
                () -> C5RecipePolicy.parseConfig("AIR>IRON_INGOT", ""),
                "air-like recipe input rejected");
        expectThrows(IllegalArgumentException.class,
                () -> C5RecipePolicy.builder().allow("COAL_GENERATOR", Map.of("COAL", 1), Map.of("COAL", 1)),
                "unsupported production machine in recipe policy rejected");

        C5RecipePolicy nativeDust = C5RecipePolicy.parseConfig("RAW_IRON>IRON_INGOT", "RAW_IRON>SF:IRON_DUST;RAW_COPPER>SF:COPPER_DUST");
        check(nativeDust.match(Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER,items(new RecipeItem("RAW_IRON",1)),items(new RecipeItem("SF:IRON_DUST",1))).isPresent(),
                "exact verified native Slimefun dust ID accepted");
        check(nativeDust.match(Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER,items(new RecipeItem("RAW_IRON",1)),items(new RecipeItem("GUNPOWDER",1))).isEmpty(),
                "vanilla material collision cannot count as Slimefun dust");
        check(nativeDust.match(Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER,items(new RecipeItem("RAW_COPPER",1)),items(new RecipeItem("SF:GOLD_DUST",1))).isEmpty(),
                "copper dust and gold dust cannot collide via shared vanilla material");
        CompiledC5 compiled = compiledC5(fullSeason);
        Path path = dir.resolve("fault.ledger");
        String c4Hash, c4ContentHash, c4Binding;
        try (SeasonLedger ledger = openC5Ledger(path, compiled)) {
            c4Hash = ledger.frozenRules(4).orElseThrow().rulesHash();
            c4Binding = ledger.frozenRules(4).orElseThrow().contentBinding().combinedBindingHash();
            c4ContentHash = ledger.frozenRules(4).orElseThrow().contentBinding().contentHash();
            Era2C5Engine engine = new Era2C5Engine(ledger, TerritoryPolicy.NO_LANDCLAIM);
            check(engine.onNpcInteract(QA1, true, "营地工程师", ENGINEER_NPC_ID, WORLD,
                    ENGINEER_X, ENGINEER_Y, ENGINEER_Z, ENGINEER_X + 1, ENGINEER_Y, ENGINEER_Z).credited(),
                    "fault setup brief persisted");
            ledger.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) {
                    throw new IOException("SIMULATED_C5_STORE_FAULT");
                }
            });
            C5Result faulted = engine.onInspectWorkshopSite(QA1, WORLD, WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z,
                    false, true, 10_000L);
            check(!faulted.credited() && "LEDGER_FAULT".equals(faulted.code()),
                    "simulated store fault returns explicit LEDGER_FAULT, never success");
            check(ledger.fault().isPresent(), "store fault becomes sticky ledger fault");
            check(ledger.goalCount(5, Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE) == 0,
                    "faulted visit left zero progress");
            C5Result whileFaulted = engine.onInspectWorkshopSite(QA1, WORLD, WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z,
                    false, true, 20_000L);
            check(!whileFaulted.credited() && "LEDGER_FAULT".equals(whileFaulted.code()),
                    "subsequent action under sticky fault stays blocked");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(path, SEASON_ID)) {
            check(reopened.currentEra() == 1 && reopened.isChapterOpen(5)
                            && !reopened.isChapterCompleted(5)
                            && reopened.currentActiveStage(5) == 1,
                    "restart after fault preserves era=1, C5 open, stage 1");
            check(reopened.goalCount(5, Era2C5Models.GOAL_NPC_BRIEF) == 1
                            && reopened.goalCount(5, Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE) == 0,
                    "restart after fault preserves prior brief and zero uncommitted visit");
            check(reopened.frozenRules(4).orElseThrow().rulesHash().equals(c4Hash)
                            && reopened.frozenRules(4).orElseThrow().contentBinding().contentHash().equals(c4ContentHash)
                            && reopened.frozenRules(4).orElseThrow().contentBinding().combinedBindingHash().equals(c4Binding),
                    "restart after fault preserves C4 frozen rules/binding unchanged");
            Era2C5Engine restarted = new Era2C5Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            C5Result recovered = restarted.onInspectWorkshopSite(QA1, WORLD, WORKSHOP_X, WORKSHOP_Y, WORKSHOP_Z,
                    false, true, 30_000L);
            check(recovered.credited() && reopened.currentActiveStage(5) == 2,
                    "restart after fault can resume and credit the uncommitted visit once");
        }
    }
}
