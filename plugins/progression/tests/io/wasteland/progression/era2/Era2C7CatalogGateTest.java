package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1Catalog;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1Models.CompiledEra1Bundle;
import io.wasteland.progression.era1.Era1Models.Era1Manifest;
import io.wasteland.progression.era2.Era2C5Models.CompiledC5;
import io.wasteland.progression.era2.Era2C6Models.CompiledC6;
import io.wasteland.progression.era2.Era2C7Models.C7Goal;
import io.wasteland.progression.era2.Era2C7Models.C7Track;
import io.wasteland.progression.era2.Era2C7Models.CompiledC7;
import io.wasteland.progression.era2.Era2C7Models.Era2C7Content;
import io.wasteland.progression.era2.Era2C7Models.GoalOperation;
import io.wasteland.progression.era2.Era2C7Models.TrackOperation;
import io.wasteland.progression.fullseason.FullSeasonCompiler;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels.ChapterView;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.TypedChapterRewardModels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Pure catalog/gate regression suite for the isolated Era II C7 ("工匠与医疗队") slice.
 *
 * <p>Usage: {@code Era2C7CatalogGateTest <tmpDir> <C7-CANONICAL-SOURCE.json> <reference/full-season-candidate.json>}
 *
 * <p>This suite exercises ONLY frozen-model compile/decode and the pure opening gate against the real
 * {@link SeasonLedger}. It does not implement or invoke any C7 runtime/event/command/reward action. Root
 * performs the actual compile, Paper runtime and non-OP client QA; this task intentionally does not claim
 * compile or test execution.
 */
public final class Era2C7CatalogGateTest {
    private static int pass = 0;

    private static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final String SEASON_ID = "TEST_ONLY_c7_catalog_gate";
    private static final String WORLD = "wasteland";
    private static final String ENGINEER_NPC_ID = "engineer-c7-qa-0001";
    private static final String MEDIC_NPC_ID = "medic-c7-qa-0001";
    private static final UUID MEDIC_UUID = UUID.fromString("00000000-0000-4000-8000-00000000c701");
    private static final double MEDIC_X = -50.5, MEDIC_Y = 76.0, MEDIC_Z = 34.5;
    private static final double HUB_X = -53.5, HUB_Y = 76.0, HUB_Z = 34.5;
    private static final double EAST_X = 59.0, EAST_Y = 62.0, EAST_Z = 43.0;
    private static final double TERMINAL_X = 36.5, TERMINAL_Y = 72.0, TERMINAL_Z = 36.5;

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
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Path.of("build", "test-tmp", "era2c7gate");
        Path c7Source = args.length > 1 ? Path.of(args[1]) : Path.of("C7-CANONICAL-SOURCE.json");
        Path fullSeason = args.length > 2 ? Path.of(args[2]) : Path.of("reference", "full-season-candidate.json");
        Files.createDirectories(tmpDir);
        check(Files.isRegularFile(c7Source), "C7-CANONICAL-SOURCE.json exists: " + c7Source);
        check(Files.isRegularFile(fullSeason), "full-season candidate exists: " + fullSeason);

        testCatalogFreezeAndStrictDecode(tmpDir.resolve("catalog"), c7Source, fullSeason);
        testOpenGateAndColdRestart(tmpDir.resolve("gate"), c7Source, fullSeason);

        System.out.println("ERA2_C7_CATALOG_GATE_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------ fixtures & helpers

    private static Era1Manifest syntheticManifest(double eastX, double eastY, double eastZ) {
        return Era1Catalog.buildTestOnlySyntheticManifest(
                SEASON_ID, 1,
                WORLD, WORLD,
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                eastX, eastY, eastZ,
                84.0, 64.0, 39.0,
                1020.0, 70.0, 1020.0);
    }

    private static Era2C7SiteFixture fixture() {
        return Era2C7SiteFixture.of(WORLD, MEDIC_NPC_ID, MEDIC_UUID,
                MEDIC_X, MEDIC_Y, MEDIC_Z,
                HUB_X, HUB_Y, HUB_Z,
                EAST_X, EAST_Y, EAST_Z);
    }

    private static Era2C7SiteFixture fixtureWithHub(double hubX, double hubY, double hubZ) {
        return Era2C7SiteFixture.of(WORLD, MEDIC_NPC_ID, MEDIC_UUID,
                MEDIC_X, MEDIC_Y, MEDIC_Z,
                hubX, hubY, hubZ,
                EAST_X, EAST_Y, EAST_Z);
    }

    private static Era2C5SiteFixture c5Fixture() {
        return Era2C5SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                -50.5, 76.0, 34.5,
                HUB_X, HUB_Y, HUB_Z);
    }

    private static Era2C6SiteFixture c6Fixture() {
        return Era2C6SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                -50.5, 76.0, 34.5,
                HUB_X, HUB_Y, HUB_Z,
                TERMINAL_X, TERMINAL_Y, TERMINAL_Z);
    }

    private static CompiledC7 compiledC7(Path c7Source, Path fullSeason) {
        return Era2C7Catalog.compile(c7Source, fullSeason, SEASON_ID, fixture());
    }

    private static CompiledC5 compiledC5(Path fullSeason) {
        return Era2C5Catalog.compileFromFullSeason(fullSeason, SEASON_ID, c5Fixture());
    }

    private static CompiledC6 compiledC6(Path fullSeason) {
        return Era2C6Catalog.compileFromFullSeason(fullSeason, SEASON_ID, c6Fixture());
    }

    private static Era2C7OpenGate.OpenProof validC7Proof() {
        return new Era2C7OpenGate.OpenProof(true, true, true, 1, 1, "native difficulty verified");
    }

    private static Era2C5OpenGate.OpenProof validC5Proof() {
        return new Era2C5OpenGate.OpenProof(true, true, true, 1, 1, "native difficulty verified");
    }

    private static Era2C6OpenGate.OpenProof validC6Proof() {
        return new Era2C6OpenGate.OpenProof(true, true, true, 1, 1, "native difficulty verified");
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

    /** Creates a real ledger with C1-C4 complete AND confirmed era=1 / difficulty=1 via the real adapter. */
    private static SeasonLedger openEraOneLedger(Path path, double eastX, double eastY, double eastZ) throws Exception {
        Files.createDirectories(path.toAbsolutePath().getParent());
        CompiledEra1Bundle bundle = Era1Compiler.compile(syntheticManifest(eastX, eastY, eastZ));
        SeasonLedger ledger = SeasonLedger.createNew(path, SEASON_ID, bundle.frozenRulesFor(1));
        try {
            for (int ch = 1; ch <= 4; ch++) {
                if (ch > 1) ledger.openChapter(bundle.frozenRulesFor(ch));
                completeMandatoryThroughStage(ledger, ch, Integer.MAX_VALUE);
                if (!ledger.isChapterCompleted(ch)) throw new IllegalStateException("setup C" + ch + " not completed");
            }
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
                    || ledger.eraTransitionState() != EraTransitionState.NONE) {
                throw new IllegalStateException("setup era=1/cold prerequisite state mismatch");
            }
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static SeasonLedger completedC5Ledger(Path path, Path fullSeason) throws Exception {
        CompiledC5 compiledC5 = compiledC5(fullSeason);
        SeasonLedger ledger = openEraOneLedger(path, EAST_X, EAST_Y, EAST_Z);
        try {
            Era2C5OpenGate.Decision decision = Era2C5OpenGate.tryOpen(ledger, compiledC5.frozenRules(), validC5Proof());
            if (!decision.opened()) throw new IllegalStateException("setup C5 open failed: " + decision.code());
            completeMandatoryThroughStage(ledger, 5, Integer.MAX_VALUE);
            if (!ledger.isChapterCompleted(5)) throw new IllegalStateException("setup C5 not completed");
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static SeasonLedger openC6IncompleteLedger(Path path, Path fullSeason) throws Exception {
        CompiledC6 compiledC6 = compiledC6(fullSeason);
        SeasonLedger ledger = completedC5Ledger(path, fullSeason);
        try {
            Era2C6OpenGate.Decision decision = Era2C6OpenGate.tryOpen(ledger, compiledC6.frozenRules(), validC6Proof());
            if (!decision.opened()) throw new IllegalStateException("setup C6 open failed: " + decision.code());
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static SeasonLedger completedC6Ledger(Path path, Path fullSeason,
                                                   double eastX, double eastY, double eastZ) throws Exception {
        CompiledC5 compiledC5 = compiledC5(fullSeason);
        CompiledC6 compiledC6 = compiledC6(fullSeason);
        SeasonLedger ledger = openEraOneLedger(path, eastX, eastY, eastZ);
        try {
            if (!Era2C5OpenGate.tryOpen(ledger, compiledC5.frozenRules(), validC5Proof()).opened()) {
                throw new IllegalStateException("setup C5 open failed");
            }
            completeMandatoryThroughStage(ledger, 5, Integer.MAX_VALUE);
            if (!Era2C6OpenGate.tryOpen(ledger, compiledC6.frozenRules(), validC6Proof()).opened()) {
                throw new IllegalStateException("setup C6 open failed");
            }
            completeMandatoryThroughStage(ledger, 6, Integer.MAX_VALUE);
            if (!ledger.isChapterCompleted(6) || !ledger.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6))) {
                throw new IllegalStateException("setup C6 not completed");
            }
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static SeasonLedger completedC6Ledger(Path path, Path fullSeason) throws Exception {
        return completedC6Ledger(path, fullSeason, EAST_X, EAST_Y, EAST_Z);
    }

    private static final class InMemoryDifficulty implements SeasonEraTransitionAdapter.DifficultyTarget {
        private int difficulty;
        InMemoryDifficulty(int initial) { this.difficulty = initial; }
        int difficulty() { return difficulty; }
        @Override public int readEffectiveDifficulty() { return difficulty; }
        @Override public void applyDifficulty(int targetDifficulty) { this.difficulty = targetDifficulty; }
        @Override public boolean verifyDifficultyMatches(int expectedDifficulty) { return difficulty == expectedDifficulty; }
    }

    private static Path mutatedSource(Path dir, String name, Path source,
                                      Consumer<Map<String, Object>> mutation) throws Exception {
        Map<String, Object> raw = FullSeasonJson.readObjectFile(source);
        @SuppressWarnings("unchecked")
        Map<String, Object> copy = (Map<String, Object>) FullSeasonJson.deepCopy(raw);
        mutation.accept(copy);
        Path out = dir.resolve(name);
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, FullSeasonJson.canonicalize(copy), StandardCharsets.UTF_8);
        return out;
    }

    private static Path mutatedFullSeason(Path dir, String name, Path fullSeason,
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
    private static Map<String, Object> sourceChapter(Map<String, Object> sourceRoot) {
        return (Map<String, Object>) sourceRoot.get("chapter");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> goalInChapter(Map<String, Object> chapter, String goalId) {
        for (Object o : (List<Object>) chapter.get("goals")) {
            Map<String, Object> g = (Map<String, Object>) o;
            if (goalId.equals(g.get("goalId"))) return g;
        }
        throw new AssertionError("goal not found: " + goalId);
    }

    private static Map<String, Object> sourceGoal(Map<String, Object> sourceRoot, String goalId) {
        return goalInChapter(sourceChapter(sourceRoot), goalId);
    }

    private static Map<String, Object> goalRoot(Map<String, Object> fullRoot, int chapterId, String goalId) {
        return goalInChapter(chapterRoot(fullRoot, chapterId), goalId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> siteRoot(Map<String, Object> fullRoot, String refId) {
        return (Map<String, Object>) ((Map<String, Object>) fullRoot.get("siteRegistry")).get(refId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sourceSiteRoot(Map<String, Object> sourceRoot, String refId) {
        return (Map<String, Object>) ((Map<String, Object>) sourceRoot.get("relevantSites")).get(refId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> trackInGoal(Map<String, Object> goal, String trackId) {
        for (Object o : (List<Object>) goal.get("oneOfTracks")) {
            Map<String, Object> t = (Map<String, Object>) o;
            if (trackId.equals(t.get("trackId"))) return t;
        }
        throw new AssertionError("track not found: " + trackId);
    }

    private static C7Goal goal(Era2C7Content content, String goalId) {
        for (C7Goal g : content.goals()) if (g.goalId().equals(goalId)) return g;
        throw new AssertionError("C7 goal not found: " + goalId);
    }

    private static Map<String, Object> canonicalRoot(CompiledC7 compiled) {
        return FullSeasonJson.parseObject(compiled.canonicalJson(), "test-c7-frozen");
    }

    private static FrozenChapterRules refrozen(CompiledC7 base, String canonicalJson, Map<String, Integer> pool) {
        return FrozenChapterRules.freezeWithContent(
                base.content().seasonId(), 1, Era2C7Models.CHAPTER_ID, Era2C7Models.ERA,
                List.of(6), base.frozenRules().goals(), pool,
                base.content().manifestVersion(), Era2C7Models.FORMAT_VERSION,
                canonicalJson.getBytes(StandardCharsets.UTF_8));
    }

    private static FrozenChapterRules refrozen(CompiledC7 base, String canonicalJson) {
        return refrozen(base, canonicalJson, Map.of());
    }

    private static FullSeasonJson.Num num(int value) {
        return new FullSeasonJson.Num(Integer.toString(value));
    }

    // ------------------------------------------------------------------ 1. catalog / freeze / strict decode

    private static void testCatalogFreezeAndStrictDecode(Path dir, Path c7Source, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC7 compiled = compiledC7(c7Source, fullSeason);
        FrozenChapterRules rules = compiled.frozenRules();
        Era2C7Content content = compiled.content();

        check(rules.chapterId() == 7 && rules.era() == 1 && rules.prerequisites().equals(List.of(6)),
                "C7 frozen rules identify chapter 7 / era 1 / prerequisite 6");
        check(rules.goals().size() == 11
                        && rules.goals().stream().filter(GoalSpec::mandatory).count() == 10
                        && rules.goals().stream().filter(g -> !g.mandatory()).count() == 1,
                "C7 freezes all 11 goals (10 mandatory + 1 optional)");
        check(rules.goals().stream().filter(GoalSpec::mandatory).mapToInt(GoalSpec::weightPct).sum() == 100,
                "C7 mandatory frozen weights sum to 100");
        check(content.goals().stream().mapToInt(C7Goal::stageIndex).distinct().count() == 4,
                "all four C7 stages are represented by frozen goals");
        check(Era2C7Models.STAGE_IDS.equals(content.stageIds()), "frozen stage IDs preserve the real four stages");
        check(rules.hasContentBinding() && Era2C7Models.FORMAT_VERSION.equals(rules.contentBinding().contentFormat()),
                "C7 has its own content binding format without touching C1-C6");
        check(!Era2C6Models.FORMAT_VERSION.equals(Era2C7Models.FORMAT_VERSION),
                "C7 format identity differs from C6 format");
        check(rules.sharedPool().isEmpty(), "unreviewed C7 reward pool is inactive (empty core sharedPool)");
        check(compiled.contentSignature().matches("[0-9a-f]{64}"), "C7 content signature is sha256 hex");
        check(Era2C7Models.MODE_TEST_ONLY_SYNTHETIC.equals(content.mode()),
                "C7 frozen content is explicitly TEST_ONLY synthetic");
        check(SEASON_ID.equals(content.seasonId()), "C7 frozen content binds the ledger season id");
        check(Era2C7Models.SOURCE_SEASON_ID.equals(content.sourceSeasonId()),
                "C7 frozen content records the source full-season season id");
        check(Era2C7Models.MANIFEST_VERSION.equals(content.manifestVersion()),
                "C7 frozen content records the normalized manifest version");
        check(MEDIC_NPC_ID.equals(content.medicNpcId()) && MEDIC_UUID.equals(content.medicNpcUuid()),
                "explicit fixture medic NPC id and UUID frozen");

        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeason);
        ChapterView chapter7 = manifest.chapters().stream().filter(c -> c.chapterId() == 7).findFirst().orElseThrow();
        String compilerSig = FullSeasonCompiler.chapterSignature(manifest, chapter7);
        check(compiled.sourceCanonicalSignature().equals(compilerSig)
                        && content.sourceCanonicalSignature().equals(compilerSig),
                "C7 frozen source signature equals FullSeasonCompiler chapter 7 signature");
        check(content.sourceSignatureInputCanonicalJson().startsWith("{\"chapter\":"),
                "C7 frozen signature source archive is canonical signature input");
        check(FullSeasonJson.sha256Hex(content.sourceSignatureInputCanonicalJson())
                        .equals(content.sourceCanonicalSignature()),
                "C7 source signature input hashes to frozen sourceCanonicalSignature");

        check(content.sites().size() == 3 && content.sites().keySet().equals(Set.of(
                        Era2C7Models.MEDIC_SITE_ID, Era2C7Models.HUB_SITE_ID,
                        Era2C7Models.EAST_CAMP_A_SITE_ID)),
                "C7 freezes exactly the three referenced explicit fixture sites");
        check(content.sites().get(Era2C7Models.MEDIC_SITE_ID).x() == MEDIC_X
                        && content.sites().get(Era2C7Models.MEDIC_SITE_ID).y() == MEDIC_Y
                        && content.sites().get(Era2C7Models.HUB_SITE_ID).z() == HUB_Z
                        && content.sites().get(Era2C7Models.EAST_CAMP_A_SITE_ID).x() == EAST_X
                        && content.sites().get(Era2C7Models.EAST_CAMP_A_SITE_ID).y() == EAST_Y
                        && content.sites().get(Era2C7Models.EAST_CAMP_A_SITE_ID).z() == EAST_Z,
                "explicit fixture coordinates frozen for medic, hub and existing C4 East Camp A");
        for (var e : content.sites().entrySet()) {
            String label = e.getValue().displayName();
            check(!label.toUpperCase(java.util.Locale.ROOT).contains("TBD")
                            && !label.toUpperCase(java.util.Locale.ROOT).contains("CANDIDATE")
                            && !label.toUpperCase(java.util.Locale.ROOT).contains("TEST"),
                    "frozen site label leaks no TBD/candidate/test marker: " + e.getKey());
        }
        check(compiled.canonicalJson().contains("\"synthetic\":true"),
                "frozen sites are explicitly marked synthetic");

        C7Goal brief = goal(content, Era2C7Models.GOAL_NPC_BRIEF);
        check(brief.stageIndex() == 1 && brief.operationKind() == GoalOperation.NPC_INTERACT
                        && brief.target() == 1 && brief.weightPct() == 5
                        && brief.siteRefs().equals(List.of(Era2C7Models.MEDIC_SITE_ID))
                        && Era2C7Models.NPC_ROLE_MEDIC.equals(brief.npcRole()),
                "c7_npc_brief preserves MEDIC role/action/target/weight/site");
        C7Goal visit = goal(content, Era2C7Models.GOAL_VISIT_EAST_CAMP_A);
        check(visit.stageIndex() == 1 && visit.operationKind() == GoalOperation.FIELD_NODE_VISIT
                        && visit.target() == 1 && visit.weightPct() == 5
                        && visit.siteRefs().equals(List.of(Era2C7Models.EAST_CAMP_A_SITE_ID))
                        && visit.restrictions().disallowCoordCouponShortcut(),
                "c7_visit_east_camp_a preserves C4 East Camp A site and coupon guard");
        check(goal(content, Era2C7Models.GOAL_DELIVER_PAPER).itemMaterial().equals("PAPER")
                        && goal(content, Era2C7Models.GOAL_DELIVER_PAPER).target() == 32
                        && goal(content, Era2C7Models.GOAL_DELIVER_PAPER).weightPct() == 5
                        && goal(content, Era2C7Models.GOAL_DELIVER_PAPER).parentDisplayGroup().equals("c7_med_prep")
                        && goal(content, Era2C7Models.GOAL_DELIVER_GLASS_BOTTLE).itemMaterial().equals("GLASS_BOTTLE")
                        && goal(content, Era2C7Models.GOAL_DELIVER_GLASS_BOTTLE).target() == 16
                        && goal(content, Era2C7Models.GOAL_DELIVER_GLASS_BOTTLE).weightPct() == 5
                        && goal(content, Era2C7Models.GOAL_DELIVER_GLISTERING_MELON).itemMaterial().equals("GLISTERING_MELON_SLICE")
                        && goal(content, Era2C7Models.GOAL_DELIVER_GLISTERING_MELON).target() == 4
                        && goal(content, Era2C7Models.GOAL_DELIVER_GLISTERING_MELON).weightPct() == 8
                        && goal(content, Era2C7Models.GOAL_DELIVER_HONEY_BOTTLE).itemMaterial().equals("HONEY_BOTTLE")
                        && goal(content, Era2C7Models.GOAL_DELIVER_HONEY_BOTTLE).target() == 2
                        && goal(content, Era2C7Models.GOAL_DELIVER_HONEY_BOTTLE).weightPct() == 6
                        && goal(content, Era2C7Models.GOAL_DELIVER_IRON_INGOT).itemMaterial().equals("IRON_INGOT")
                        && goal(content, Era2C7Models.GOAL_DELIVER_IRON_INGOT).target() == 16
                        && goal(content, Era2C7Models.GOAL_DELIVER_IRON_INGOT).weightPct() == 6
                        && goal(content, Era2C7Models.GOAL_DELIVER_IRON_INGOT).parentDisplayGroup().equals("c7_tool_prep"),
                "all five medical/tool deliveries preserve exact items/targets/weights/groups");

        C7Goal hybrid = goal(content, Era2C7Models.GOAL_JOINT_RESCUE_GROUP);
        GoalSpec hybridSpec = rules.goals().stream().filter(g -> g.goalId().equals(Era2C7Models.GOAL_JOINT_RESCUE_GROUP))
                .findFirst().orElseThrow();
        check(hybrid.stageIndex() == 3 && hybrid.mandatory() && hybrid.operationKind() == GoalOperation.ADAPTER_ONE_OF_GROUP
                        && hybrid.target() == 48 && hybrid.weightPct() == 40
                        && hybridSpec.isHybridGoal() && hybridSpec.target() == 48
                        && Era2C7Models.HYBRID_LEDGER_BLOCKER_NOTE.equals(hybrid.ledgerBlockerNote())
                        && hybrid.oneOfTracks().size() == 2,
                "c7_joint_rescue_group preserves target 48/weight 40 and maps to existing ledger hybrid_rescue kind");
        C7Track medTrack = hybrid.track(TrackOperation.MEDICAL_EFFECTIVE_USE);
        C7Track killTrack = hybrid.track(TrackOperation.VALID_COMBAT_KILL);
        check(medTrack != null && Era2C7Models.TRACK_A_MEDICAL.equals(medTrack.trackId())
                        && medTrack.creditPerEvent() == 16 && medTrack.maxEvents() == 3
                        && medTrack.maxWeightPoints() == 40 && medTrack.medicines().equals(List.of("bandage", "antibiotics", "z_antidote"))
                        && medTrack.noSelfHarm(),
                "medical track preserves +16 x max 3 / weight 40 / approved medicines / noSelfHarm");
        check(killTrack != null && Era2C7Models.TRACK_B_CLEAR.equals(killTrack.trackId())
                        && killTrack.creditPerEvent() == 3 && killTrack.maxEvents() == 16
                        && killTrack.maxWeightPoints() == 40 && killTrack.requireManagedZombie()
                        && killTrack.excludeTurnedZombie() && killTrack.excludeDefenseEventMobs()
                        && killTrack.requirePlayerDamage() && killTrack.excludeAutomatedDeath(),
                "clear track preserves +3 x max 16 / weight 40 / managed / direct player damage / exclusions");

        C7Goal verify = goal(content, Era2C7Models.GOAL_VERIFY_MEDIC_STATION);
        check(verify.stageIndex() == 4 && verify.target() == 1 && verify.weightPct() == 10
                        && verify.operationKind() == GoalOperation.FACILITY_VERIFY
                        && verify.facilityComponents().equals(Map.of("BARREL", 1, "CRAFTING_TABLE", 1, "FURNACE", 1, "WHITE_BED", 1))
                        && verify.siteRefs().equals(List.of(Era2C7Models.HUB_SITE_ID))
                        && verify.restrictions().allowExistingFacilityVerify()
                        && verify.restrictions().verifyAllAtomicReadOnly(),
                "c7_verify_medic_station preserves four vanilla blocks, hub site, existing/atomic read-only flags");
        C7Goal signoff = goal(content, Era2C7Models.GOAL_JOINT_SIGNOFF);
        check(signoff.stageIndex() == 4 && signoff.operationKind() == GoalOperation.NPC_INTERACT
                        && signoff.target() == 1 && signoff.weightPct() == 10
                        && signoff.siteRefs().equals(List.of(Era2C7Models.MEDIC_SITE_ID))
                        && Era2C7Models.NPC_ROLE_MEDIC.equals(signoff.npcRole())
                        && Era2C7Models.MILESTONE_ARTISAN_MEDIC_COMPLETE.equals(signoff.milestoneEffect()),
                "c7_joint_signoff preserves same MEDIC site/role and milestone effect");
        C7Goal optional = goal(content, Era2C7Models.GOAL_OPT_VARIANT_SAMPLE);
        check(!optional.mandatory() && optional.weightPct() == 0 && optional.target() == 2
                        && optional.stageIndex() == 1 && optional.operationKind() == GoalOperation.VALID_COMBAT_KILL
                        && optional.preferredVariants().equals(List.of("NURSE", "SPITTER", "FROST"))
                        && !optional.restrictions().requireBloodMoonWait()
                        && optional.restrictions().requirePlayerDamage()
                        && optional.restrictions().excludeAutomatedDeath()
                        && optional.restrictions().excludeDefenseEventMobs(),
                "c7_opt_variant_sample preserves optional target 2/variants/no blood-moon wait/combat exclusions");

        check(compiled.canonicalJson().contains("\"sourceRewardDefinition\""),
                "candidate C7 reward definition retained only for review");
        check(!compiled.canonicalJson().contains("\"rewardDefinition\""),
                "frozen C7 payload exposes no active root rewardDefinition");
        check(compiled.canonicalJson().contains("\"COOKED_BEEF\":36"),
                "candidate source reward archive content is preserved read-only");
        check(TypedChapterRewardModels.parseFrozenRewardSpec(compiled.canonicalJson()).isEmpty(),
                "existing typed reward parser sees no C7 choice/memento receipts");
        check(TypedChapterRewardModels.parseAttachedEntitlements(compiled.canonicalJson()).isEmpty(),
                "existing attached coupon parser sees no C7 bonus authorization");

        CompiledC7 again = compiledC7(c7Source, fullSeason);
        check(compiled.contentSignature().equals(again.contentSignature())
                        && compiled.canonicalJson().equals(again.canonicalJson())
                        && compiled.sourceCanonicalSignature().equals(again.sourceCanonicalSignature())
                        && rules.rulesHash().equals(again.frozenRules().rulesHash())
                        && rules.contentBinding().equals(again.frozenRules().contentBinding()),
                "C7 compile is deterministic across repeated reads");
        CompiledC6 c6Before = compiledC6(fullSeason);
        compiledC7(c7Source, fullSeason);
        CompiledC6 c6After = compiledC6(fullSeason);
        check(c6Before.contentSignature().equals(c6After.contentSignature())
                        && c6Before.canonicalJson().equals(c6After.canonicalJson())
                        && c6Before.frozenRules().rulesHash().equals(c6After.frozenRules().rulesHash()),
                "compiling C7 leaves C6 compile output/hash byte-identical");
        check(Era2C7Catalog.decodeFrozenRules(rules).equals(content),
                "strict C7 decode round-trips the compiled frozen content");

        // Source content changes and noncompliant goals must fail closed.
        Path badTargetSource = mutatedSource(dir, "bad-target-source.json", c7Source,
                r -> sourceGoal(r, Era2C7Models.GOAL_DELIVER_PAPER).put("target", num(31)));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(badTargetSource, fullSeason, SEASON_ID, fixture()),
                "C7 canonical source target mutation rejected");
        Path badTargetCandidate = mutatedFullSeason(dir, "bad-target-candidate.json", fullSeason,
                r -> goalRoot(r, 7, Era2C7Models.GOAL_DELIVER_PAPER).put("target", num(31)));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(c7Source, badTargetCandidate, SEASON_ID, fixture()),
                "full-season candidate chapter 7 source mutation rejected");
        Path badGuardSource = mutatedSource(dir, "bad-guard-source.json", c7Source,
                r -> sourceGoal(r, Era2C7Models.GOAL_VISIT_EAST_CAMP_A).put("disallowCoordCouponShortcut", false));
        Path badGuardCandidate = mutatedFullSeason(dir, "bad-guard-candidate.json", fullSeason,
                r -> goalRoot(r, 7, Era2C7Models.GOAL_VISIT_EAST_CAMP_A).put("disallowCoordCouponShortcut", false));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(badGuardSource, badGuardCandidate, SEASON_ID, fixture()),
                "dropped C7 East Camp coupon guard rejected even if both sources change together");
        Path badTrackSource = mutatedSource(dir, "bad-track-source.json", c7Source,
                r -> trackInGoal(sourceGoal(r, Era2C7Models.GOAL_JOINT_RESCUE_GROUP),
                        Era2C7Models.TRACK_A_MEDICAL).put("creditPerEvent", num(15)));
        Path badTrackCandidate = mutatedFullSeason(dir, "bad-track-candidate.json", fullSeason,
                r -> trackInGoal(goalRoot(r, 7, Era2C7Models.GOAL_JOINT_RESCUE_GROUP),
                        Era2C7Models.TRACK_A_MEDICAL).put("creditPerEvent", num(15)));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(badTrackSource, badTrackCandidate, SEASON_ID, fixture()),
                "altered hybrid medical credit rejected even if both sources change together");
        Path badSourceSite = mutatedSource(dir, "bad-source-site.json", c7Source,
                r -> sourceSiteRoot(r, Era2C7Models.HUB_SITE_ID).put("x", num(-52)));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(badSourceSite, fullSeason, SEASON_ID, fixture()),
                "C7 source relevantSites change rejected");
        Path badSourcePolicy = mutatedSource(dir, "bad-source-policy.json", c7Source,
                r -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> p = (Map<String, Object>) r.get("policyRefs");
                    p.put("noSecondLedger", Boolean.FALSE);
                });
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(badSourcePolicy, fullSeason, SEASON_ID, fixture()),
                "C7 source policyRefs change rejected");
        Path inventedMedic = mutatedFullSeason(dir, "invented-medic.json", fullSeason,
                r -> siteRoot(r, Era2C7Models.MEDIC_SITE_ID).put("x", num(12)));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(c7Source, inventedMedic, SEASON_ID, fixture()),
                "candidate TBD medic site carrying invented coordinates rejected");
        Path eastStatusChanged = mutatedFullSeason(dir, "east-status-changed.json", fullSeason,
                r -> siteRoot(r, Era2C7Models.EAST_CAMP_A_SITE_ID).put("status", "FIXED_NPC"));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(c7Source, eastStatusChanged, SEASON_ID, fixture()),
                "candidate East Camp A no longer the existing read-only C4 landmark rejected");
        Path hubStatusChanged = mutatedFullSeason(dir, "hub-status-changed.json", fullSeason,
                r -> siteRoot(r, Era2C7Models.HUB_SITE_ID).put("status", "FIXED_NPC"));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(c7Source, hubStatusChanged, SEASON_ID, fixture()),
                "candidate west hub no longer unresolved/unauthorized rejected");

        // Fixture coordinates / identity must be explicit and valid.
        expectThrows(IllegalArgumentException.class,
                () -> Era2C7SiteFixture.of("world", MEDIC_NPC_ID, MEDIC_UUID,
                        1, 2, 3, 4, 5, 6, 7, 8, 9),
                "explicit C7 fixture in foreign world rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C7SiteFixture.of(WORLD, "", MEDIC_UUID,
                        1, 2, 3, 4, 5, 6, 7, 8, 9),
                "explicit C7 fixture without medic NPC id rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C7SiteFixture.of(WORLD, MEDIC_NPC_ID, null,
                        1, 2, 3, 4, 5, 6, 7, 8, 9),
                "explicit C7 fixture without confirmed medic UUID rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C7SiteFixture.of(WORLD, MEDIC_NPC_ID, MEDIC_UUID,
                        Double.NaN, 2, 3, 4, 5, 6, 7, 8, 9),
                "explicit C7 fixture with NaN medic coordinate rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C7SiteFixture.of(WORLD, MEDIC_NPC_ID, MEDIC_UUID,
                        1, 2, 3, 4, 5, 6, 7, 8, 30_000_001.0),
                "explicit C7 fixture with out-of-range east-camp coordinate rejected");
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.compile(c7Source, fullSeason, SEASON_ID,
                        Era2C7SiteFixture.of(WORLD, MEDIC_NPC_ID, MEDIC_UUID,
                                MEDIC_X, MEDIC_Y, MEDIC_Z, HUB_X, HUB_Y, HUB_Z, 60, 62, 43)),
                "fixture East Camp A not matching existing C4 landmark rejected at compile");

        // Strict frozen decode rejects missing fields, wrong coordinates, source/reward tampering, unknown fields.
        Map<String, Object> missingX = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> missingXSite = (Map<String, Object>)
                ((Map<String, Object>) missingX.get("sites")).get(Era2C7Models.HUB_SITE_ID);
        missingXSite.remove("x");
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(missingX))),
                "frozen site missing x coordinate rejected by strict decode");

        Map<String, Object> wrongEast = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> wrongEastSite = (Map<String, Object>)
                ((Map<String, Object>) wrongEast.get("sites")).get(Era2C7Models.EAST_CAMP_A_SITE_ID);
        wrongEastSite.put("x", new FullSeasonJson.Num("60.0"));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(wrongEast))),
                "frozen East Camp A coordinate differing from source landmark rejected by strict decode");

        Map<String, Object> missingRestriction = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> verifyRaw = goalInChapter(missingRestriction, Era2C7Models.GOAL_VERIFY_MEDIC_STATION);
        @SuppressWarnings("unchecked")
        Map<String, Object> restrictionsRaw = (Map<String, Object>) verifyRaw.get("restrictions");
        restrictionsRaw.remove("verifyAllAtomicReadOnly");
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(missingRestriction))),
                "frozen goal missing restriction field rejected by strict decode");

        Map<String, Object> badFacility = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> facilityGoal = goalInChapter(badFacility, Era2C7Models.GOAL_VERIFY_MEDIC_STATION);
        facilityGoal.put("facilityComponents", Map.of("BARREL", num(1), "CRAFTING_TABLE", num(1),
                "FURNACE", num(1), "WHITE_BED", num(0)));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(badFacility))),
                "altered station vanilla block count rejected by strict decode");

        Map<String, Object> extraRoot = canonicalRoot(compiled);
        extraRoot.put("unexpected", Boolean.TRUE);
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(extraRoot))),
                "frozen content unknown root field rejected");

        Map<String, Object> tamperedArchive = canonicalRoot(compiled);
        String originalSource = (String) tamperedArchive.get("sourceChapterCanonicalJson");
        tamperedArchive.put("sourceChapterCanonicalJson",
                originalSource.replace(Era2C7Models.CHAPTER_TITLE, "被篡改的章节"));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(tamperedArchive))),
                "tampered frozen source chapter archive rejected");

        Map<String, Object> tamperedSig = canonicalRoot(compiled);
        tamperedSig.put("sourceCanonicalSignature", "0".repeat(64));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(tamperedSig))),
                "tampered frozen source canonical signature rejected");

        Map<String, Object> tamperedReward = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> rewardArchive = (Map<String, Object>) tamperedReward.get("sourceRewardDefinition");
        rewardArchive.put("COOKED_BEEF", num(999));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(tamperedReward))),
                "frozen source reward archive inconsistent with source chapter rejected");

        FrozenChapterRules nonEmptyPool = refrozen(compiled, compiled.canonicalJson(), Map.of("IRON_INGOT", 1));
        expectThrows(IllegalStateException.class,
                () -> Era2C7Catalog.decodeFrozenRules(nonEmptyPool),
                "non-empty active C7 reward pool rejected by strict decode");
    }

    // ------------------------------------------------------------------ 2. opening gate & cold restart

    private static void testOpenGateAndColdRestart(Path dir, Path c7Source, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC7 fresh = compiledC7(c7Source, fullSeason);

        Path c5OnlyPath = dir.resolve("c5-completed-only.ledger");
        try (SeasonLedger ledger = completedC5Ledger(c5OnlyPath, fullSeason)) {
            Era2C7OpenGate.Decision d = Era2C7OpenGate.tryOpen(ledger, fresh.frozenRules(), validC7Proof());
            check(!d.allowed() && "C6_NOT_COMPLETED".equals(d.code()),
                    "era=1/C5-complete ledger without completed C6 cannot open C7");
            check(ledger.frozenRules(7).isEmpty() && !ledger.isChapterOpen(7),
                    "denied C7 open leaves ledger untouched");
        }

        Path c6OpenPath = dir.resolve("c6-open-incomplete.ledger");
        try (SeasonLedger ledger = openC6IncompleteLedger(c6OpenPath, fullSeason)) {
            check(ledger.isChapterOpen(6) && ledger.hasFrozenContentBinding(6) && !ledger.isChapterCompleted(6),
                    "setup open-but-incomplete frozen C6 ledger exists");
            Era2C7OpenGate.Decision d = Era2C7OpenGate.tryOpen(ledger, fresh.frozenRules(), validC7Proof());
            check(!d.allowed() && "C6_NOT_COMPLETED".equals(d.code()),
                    "frozen but incomplete C6 denies C7 open");
            check(ledger.frozenRules(7).isEmpty() && !ledger.isChapterOpen(7),
                    "incomplete C6 denial leaves C7 unopened/unfrozen");
        }

        Path mismatchPath = dir.resolve("c4-east-mismatch.ledger");
        try (SeasonLedger ledger = completedC6Ledger(mismatchPath, fullSeason, 60.0, 62.0, 43.0)) {
            Era2C7OpenGate.Decision d = Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(), validC7Proof());
            check(!d.allowed() && "PREREQ_SITE_MISMATCH".equals(d.code()),
                    "C7 east-camp fixture inconsistent with frozen C4 landmark denied by gate");
            check(ledger.frozenRules(7).isEmpty() && !ledger.isChapterOpen(7),
                    "C4 site mismatch denial leaves C7 unopened");
        }

        Path ledgerPath = dir.resolve("c7-gate.ledger");
        String c6RulesHash;
        String c6ContentHash;
        String c6BindingHash;
        String c7RulesHash;
        try (SeasonLedger ledger = completedC6Ledger(ledgerPath, fullSeason)) {
            FrozenChapterRules c6 = ledger.frozenRules(6).orElseThrow();
            c6RulesHash = c6.rulesHash();
            c6ContentHash = c6.contentBinding().contentHash();
            c6BindingHash = c6.contentBinding().combinedBindingHash();
            check(!ledger.isChapterOpen(7) && ledger.frozenRules(7).isEmpty()
                            && ledger.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6)),
                    "completed C6 ledger has exactly tracked 1..6 and no C7 freeze");

            check(Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(), validC7Proof()).allowed(),
                    "pure gate evaluation allows valid era=1/C6-complete/native-difficulty proof");
            check("NOT_MAIN_THREAD".equals(Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C7OpenGate.OpenProof(false, true, true, 1, 1, "")).code()),
                    "off-main-thread C7 open denied");
            check("C7_NOT_AUTHORIZED".equals(Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C7OpenGate.OpenProof(true, false, true, 1, 1, "")).code()),
                    "missing explicit C7 QA authorization denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C7OpenGate.OpenProof(true, true, false, 1, 1, "")).code()),
                    "missing native difficulty proof denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C7OpenGate.OpenProof(true, true, true, 1, 0, "")).code()),
                    "effective difficulty mismatch denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C7OpenGate.OpenProof(true, true, true, 0, 1, "")).code()),
                    "stale proof era mismatch denied");
            check("INVALID_ARGUMENT".equals(Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(), null).code()),
                    "null proof denied");
            Era2C7OpenGate.Decision unauth = Era2C7OpenGate.tryOpen(ledger, fresh.frozenRules(),
                    new Era2C7OpenGate.OpenProof(true, false, true, 1, 1, ""));
            check(!unauth.allowed() && "C7_NOT_AUTHORIZED".equals(unauth.code())
                            && ledger.frozenRules(7).isEmpty() && !ledger.isChapterOpen(7),
                    "unauthorized tryOpen denied without freezing C7");

            ledger.setPaused(true);
            check("LEDGER_BLOCKED".equals(Era2C7OpenGate.evaluate(ledger, fresh.frozenRules(), validC7Proof()).code()),
                    "paused ledger denies C7 open");
            ledger.setPaused(false);

            FrozenChapterRules wrongPoolRules = refrozen(fresh, fresh.canonicalJson(), Map.of("IRON_INGOT", 1));
            check("INVALID_C7_FROZEN_CONTENT".equals(
                            Era2C7OpenGate.evaluate(ledger, wrongPoolRules, validC7Proof()).code()),
                    "tampered/non-empty C7 reward pool rejected by gate");
            FrozenChapterRules wrongSeasonRules = FrozenChapterRules.freezeWithContent(
                    "other_season", 1, 7, 1, List.of(6), fresh.frozenRules().goals(), Map.of(),
                    fresh.frozenRules().contentBinding().manifestVersion(), Era2C7Models.FORMAT_VERSION,
                    fresh.canonicalJson().getBytes(StandardCharsets.UTF_8));
            check("INVALID_C7_FROZEN_CONTENT".equals(
                            Era2C7OpenGate.evaluate(ledger, wrongSeasonRules, validC7Proof()).code()),
                    "wrong-season frozen C7 rules rejected by gate");
            CompiledC7 shiftedHub = Era2C7Catalog.compile(c7Source, fullSeason, SEASON_ID,
                    fixtureWithHub(-52.5, 76.0, 34.5));
            check("PREREQ_SITE_MISMATCH".equals(
                            Era2C7OpenGate.evaluate(ledger, shiftedHub.frozenRules(), validC7Proof()).code()),
                    "C7 hub fixture inconsistent with frozen C6 hub denied by gate");
            check(ledger.frozenRules(7).isEmpty() && !ledger.isChapterOpen(7) && !ledger.isChapterCompleted(7),
                    "all denied evaluations leave C7 unopened/unfrozen");

            Era2C7OpenGate.Decision opened = Era2C7OpenGate.tryOpen(ledger, fresh.frozenRules(), validC7Proof());
            check(opened.allowed() && opened.opened() && "OPENED".equals(opened.code()),
                    "valid C7 open succeeds exactly once via real ledger atomic open");
            check(ledger.isChapterOpen(7) && ledger.currentActiveStage(7) == 1 && !ledger.isChapterCompleted(7),
                    "C7 is OPEN at stage 1 (not auto-completed) after opening");
            for (GoalSpec g : ledger.frozenRules(7).orElseThrow().goals()) {
                check(ledger.goalCount(7, g.goalId()) == 0, "C7 opening fabricates zero contribution: " + g.goalId());
            }
            check(ledger.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6, 7)),
                    "tracked chapters become exactly 1..7");
            check(ledger.isChapterCompleted(6) && ledger.currentEra() == 1 && ledger.currentDifficulty() == 1
                            && ledger.eraTransitionState() == EraTransitionState.NONE,
                    "C7 open preserves completed C6 and confirmed era=1/difficulty=1");
            FrozenChapterRules c6After = ledger.frozenRules(6).orElseThrow();
            check(c6After.rulesHash().equals(c6RulesHash)
                            && c6After.contentBinding().contentHash().equals(c6ContentHash)
                            && c6After.contentBinding().combinedBindingHash().equals(c6BindingHash),
                    "C6 frozen rules/content binding remain byte-identical after C7 open");
            FrozenChapterRules c7Stored = ledger.frozenRules(7).orElseThrow();
            c7RulesHash = c7Stored.rulesHash();
            check(c7Stored.contentBinding().contentHash().equals(fresh.contentSignature())
                            && c7Stored.contentBinding().contentFormat().equals(Era2C7Models.FORMAT_VERSION),
                    "C7 frozen binding stores the exact compiled signature/format");
            check(!ledger.isChapterOpen(8) && !ledger.isChapterCompleted(8) && ledger.frozenRules(8).isEmpty(),
                    "C8 is not automatically or falsely opened by C7 opening");
            check(ledger.frozenRules(7).orElseThrow().sharedPool().isEmpty(),
                    "C7 active reward pool remains empty after open");

            Era2C7OpenGate.Decision replay = Era2C7OpenGate.tryOpen(ledger, fresh.frozenRules(), validC7Proof());
            check(!replay.allowed() && "ALREADY_OPEN".equals(replay.code()),
                    "replayed C7 open denied and does not re-freeze");
            check(ledger.frozenRules(7).orElseThrow().rulesHash().equals(c7RulesHash),
                    "replay leaves C7 frozen rules hash unchanged");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, SEASON_ID)) {
            check(reopened.currentEra() == 1 && reopened.currentDifficulty() == 1,
                    "cold restart preserves confirmed era=1 and difficulty=1");
            check(reopened.isChapterCompleted(6) && reopened.isChapterOpen(7) && !reopened.isChapterCompleted(7),
                    "cold restart preserves C6 completed and C7 open (not auto-completed)");
            check(reopened.eraTransitionState() == EraTransitionState.NONE,
                    "cold restart has no lingering era transition");
            check(reopened.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6, 7)),
                    "cold restart preserves tracked chapters 1..7");
            FrozenChapterRules c6 = reopened.frozenRules(6).orElseThrow();
            check(c6.rulesHash().equals(c6RulesHash)
                            && c6.contentBinding().contentHash().equals(c6ContentHash)
                            && c6.contentBinding().combinedBindingHash().equals(c6BindingHash),
                    "cold restart preserves C6 frozen hashes/binding unchanged");
            FrozenChapterRules c7 = reopened.frozenRules(7).orElseThrow();
            check(c7.rulesHash().equals(c7RulesHash)
                            && c7.contentBinding().contentHash().equals(fresh.contentSignature())
                            && c7.contentBinding().contentFormat().equals(Era2C7Models.FORMAT_VERSION),
                    "cold restart preserves exact frozen C7 rules hash/content signature/format");
            Era2C7Content decoded = Era2C7Catalog.decodeFromLedger(reopened);
            check(decoded.equals(fresh.content()),
                    "cold restart strictly decodes identical C7 frozen content from ledger only");
            check("ALREADY_OPEN".equals(
                            Era2C7OpenGate.evaluate(reopened, fresh.frozenRules(), validC7Proof()).code()),
                    "gate still refuses already-open C7 after restart");
            Era2C7OpenGate.Decision replay = Era2C7OpenGate.tryOpen(reopened, fresh.frozenRules(), validC7Proof());
            check(!replay.allowed() && "ALREADY_OPEN".equals(replay.code())
                            && reopened.frozenRules(7).orElseThrow().rulesHash().equals(c7RulesHash),
                    "cold-restart replay denied without changing C7 frozen hash");
            for (GoalSpec g : fresh.frozenRules().goals()) {
                check(reopened.goalCount(7, g.goalId()) == 0, "cold restart C7 still zero contribution: " + g.goalId());
            }
            check(reopened.currentActiveStage(7) == 1, "cold restart C7 remains at active stage 1");
            check(!reopened.isChapterOpen(8) && !reopened.isChapterCompleted(8) && reopened.frozenRules(8).isEmpty(),
                    "cold restart leaves C8 unopened/unfrozen");
        }
    }
}
