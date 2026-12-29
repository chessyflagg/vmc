package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1Catalog;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1Models.CompiledEra1Bundle;
import io.wasteland.progression.era1.Era1Models.Era1Manifest;
import io.wasteland.progression.era2.Era2C5Models.CompiledC5;
import io.wasteland.progression.era2.Era2C6Models.C6Goal;
import io.wasteland.progression.era2.Era2C6Models.CompiledC6;
import io.wasteland.progression.era2.Era2C6Models.Era2C6Content;
import io.wasteland.progression.era2.Era2C6Models.GoalOperation;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.TypedChapterRewardModels;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Pure catalog/gate regression suite for the isolated Era II C6 ("点亮营地") slice.
 *
 * <p>Usage: {@code Era2C6CatalogGateTest <tmpDir> <C6-CONTENT.json> <reference/full-season-candidate.json>}
 *
 * <p>This suite exercises ONLY frozen-model compile/decode and the pure opening gate against the real
 * {@link SeasonLedger}. It does not implement or invoke any C6 runtime/event/command/reward action. Root
 * performs the actual compile, Paper runtime and non-OP client QA; this task intentionally does not claim
 * compile or test execution.
 */
public final class Era2C6CatalogGateTest {
    private static int pass = 0;

    private static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final String SEASON_ID = "TEST_ONLY_c6_catalog_gate";
    private static final String WORLD = "wasteland";
    private static final String ENGINEER_NPC_ID = "engineer-c6-qa-0001";
    private static final double ENGINEER_X = -50.5, ENGINEER_Y = 76.0, ENGINEER_Z = 34.5;
    private static final double HUB_X = -53.5, HUB_Y = 76.0, HUB_Z = 34.5;
    private static final double TERMINAL_X = 36.5, TERMINAL_Y = 72.0, TERMINAL_Z = 36.5;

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
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Path.of("build", "test-tmp", "era2c6gate");
        Path c6Content = args.length > 1 ? Path.of(args[1]) : Path.of("C6-CONTENT.json");
        Path fullSeason = args.length > 2 ? Path.of(args[2]) : Path.of("reference", "full-season-candidate.json");
        Files.createDirectories(tmpDir);
        check(Files.isRegularFile(c6Content), "C6-CONTENT.json exists: " + c6Content);
        check(Files.isRegularFile(fullSeason), "full-season candidate exists: " + fullSeason);

        testCatalogFreezeAndStrictDecode(tmpDir.resolve("catalog"), c6Content, fullSeason);
        testOpenGateAndColdRestart(tmpDir.resolve("gate"), c6Content, fullSeason);
        testBlockedLedgerStates(tmpDir.resolve("blocked"), c6Content, fullSeason);

        System.out.println("ERA2_C6_CATALOG_GATE_TEST PASS=" + pass);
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

    private static Era2C6SiteFixture fixture() {
        return Era2C6SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                ENGINEER_X, ENGINEER_Y, ENGINEER_Z,
                HUB_X, HUB_Y, HUB_Z,
                TERMINAL_X, TERMINAL_Y, TERMINAL_Z);
    }

    private static Era2C5SiteFixture c5Fixture() {
        return Era2C5SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                ENGINEER_X, ENGINEER_Y, ENGINEER_Z,
                HUB_X, HUB_Y, HUB_Z);
    }

    private static CompiledC6 compiledC6(Path c6Content, Path fullSeason) {
        return Era2C6Catalog.compile(c6Content, fullSeason, SEASON_ID, fixture());
    }

    private static CompiledC5 compiledC5(Path fullSeason) {
        return Era2C5Catalog.compileFromFullSeason(fullSeason, SEASON_ID, c5Fixture());
    }

    private static Era2C6OpenGate.OpenProof validC6Proof() {
        return new Era2C6OpenGate.OpenProof(true, true, true, 1, 1, "native difficulty verified");
    }

    private static Era2C5OpenGate.OpenProof validC5Proof() {
        return new Era2C5OpenGate.OpenProof(true, true, true, 1, 1, "native difficulty verified");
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

    private static SeasonLedger openC5Ledger(Path path, CompiledC5 compiled) throws Exception {
        SeasonLedger ledger = openEraOneLedger(path);
        Era2C5OpenGate.Decision decision = Era2C5OpenGate.tryOpen(ledger, compiled.frozenRules(), validC5Proof());
        if (!decision.opened()) {
            ledger.close();
            throw new IllegalStateException("setup C5 open failed: " + decision.code() + " " + decision.message());
        }
        return ledger;
    }

    private static SeasonLedger completedC5Ledger(Path path, CompiledC5 compiled) throws Exception {
        SeasonLedger ledger = openC5Ledger(path, compiled);
        try {
            completeMandatoryThroughStage(ledger, 5, Integer.MAX_VALUE);
            if (!ledger.isChapterCompleted(5)) throw new IllegalStateException("setup C5 not completed");
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static final class InMemoryDifficulty implements SeasonEraTransitionAdapter.DifficultyTarget {
        private int difficulty;
        InMemoryDifficulty(int initial) { this.difficulty = initial; }
        int difficulty() { return difficulty; }
        @Override public int readEffectiveDifficulty() { return difficulty; }
        @Override public void applyDifficulty(int targetDifficulty) { this.difficulty = targetDifficulty; }
        @Override public boolean verifyDifficultyMatches(int expectedDifficulty) { return difficulty == expectedDifficulty; }
    }

    private static Path mutatedContent(Path dir, String name, Path c6Content,
                                       Consumer<Map<String, Object>> mutation) throws Exception {
        Map<String, Object> raw = FullSeasonJson.readObjectFile(c6Content);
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
    private static Map<String, Object> goalInChapter(Map<String, Object> chapter, String goalId) {
        for (Object o : (List<Object>) chapter.get("goals")) {
            Map<String, Object> g = (Map<String, Object>) o;
            if (goalId.equals(g.get("goalId"))) return g;
        }
        throw new AssertionError("goal not found: " + goalId);
    }

    private static Map<String, Object> goalRoot(Map<String, Object> fullRoot, int chapterId, String goalId) {
        return goalInChapter(chapterRoot(fullRoot, chapterId), goalId);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> siteRoot(Map<String, Object> fullRoot, String refId) {
        return (Map<String, Object>) ((Map<String, Object>) fullRoot.get("siteRegistry")).get(refId);
    }

    private static C6Goal goal(Era2C6Content content, String goalId) {
        for (C6Goal g : content.goals()) if (g.goalId().equals(goalId)) return g;
        throw new AssertionError("C6 goal not found: " + goalId);
    }

    private static Map<String, Object> canonicalRoot(CompiledC6 compiled) {
        return FullSeasonJson.parseObject(compiled.canonicalJson(), "test-c6-frozen");
    }

    private static FrozenChapterRules refrozen(CompiledC6 base, String canonicalJson, Map<String, Integer> pool) {
        return FrozenChapterRules.freezeWithContent(
                base.content().seasonId(), 1, Era2C6Models.CHAPTER_ID, Era2C6Models.ERA,
                List.of(5), base.frozenRules().goals(), pool,
                base.content().manifestVersion(), Era2C6Models.FORMAT_VERSION,
                canonicalJson.getBytes(StandardCharsets.UTF_8));
    }

    private static FrozenChapterRules refrozen(CompiledC6 base, String canonicalJson) {
        return refrozen(base, canonicalJson, Map.of());
    }

    private static FullSeasonJson.Num num(int value) {
        return new FullSeasonJson.Num(Integer.toString(value));
    }

    // ------------------------------------------------------------------ 1. catalog / freeze / strict decode

    private static void testCatalogFreezeAndStrictDecode(Path dir, Path c6Content, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC6 compiled = compiledC6(c6Content, fullSeason);
        FrozenChapterRules rules = compiled.frozenRules();
        Era2C6Content content = compiled.content();

        check(rules.chapterId() == 6 && rules.era() == 1 && rules.prerequisites().equals(List.of(5)),
                "C6 frozen rules identify chapter 6 / era 1 / prerequisite 5");
        check(rules.goals().size() == 13
                        && rules.goals().stream().filter(GoalSpec::mandatory).count() == 12
                        && rules.goals().stream().filter(g -> !g.mandatory()).count() == 1,
                "C6 freezes all 13 goals (12 mandatory + 1 optional)");
        check(rules.goals().stream().filter(GoalSpec::mandatory).mapToInt(GoalSpec::weightPct).sum() == 100,
                "C6 mandatory frozen weights sum to 100");
        check(content.goals().stream().mapToInt(C6Goal::stageIndex).distinct().count() == 4,
                "all four C6 stages are represented by frozen goals");
        check(Era2C6Models.STAGE_IDS.equals(content.stageIds()), "frozen stage IDs preserve the real four stages");
        check(rules.hasContentBinding() && Era2C6Models.FORMAT_VERSION.equals(rules.contentBinding().contentFormat()),
                "C6 has its own content binding format without touching C1-C5");
        check(!Era1Catalog.MANIFEST_VERSION.equals(Era2C6Models.FORMAT_VERSION)
                        && !Era2C5Models.FORMAT_VERSION.equals(Era2C6Models.FORMAT_VERSION),
                "C6 format identity differs from Era I and C5 formats");
        check(rules.sharedPool().isEmpty(), "unreviewed C6 reward pool is inactive (empty core sharedPool)");
        check(compiled.contentSignature().matches("[0-9a-f]{64}"), "C6 content signature is sha256 hex");
        check(Era2C6Models.MODE_TEST_ONLY_SYNTHETIC.equals(content.mode()),
                "C6 frozen content is explicitly TEST_ONLY synthetic");
        check(SEASON_ID.equals(content.seasonId()), "C6 frozen content binds the ledger season id");
        check(Era2C6Models.SOURCE_SEASON_ID.equals(content.sourceSeasonId()),
                "C6 frozen content records the source full-season season id");
        check(Era2C6Models.MANIFEST_VERSION.equals(content.manifestVersion()),
                "C6 frozen content records the normalized manifest version");
        check(ENGINEER_NPC_ID.equals(content.engineerNpcId()), "explicit fixture engineer NPC id frozen");

        check(content.sites().size() == 3 && content.sites().keySet().equals(java.util.Set.of(
                        Era2C6Models.ENGINEER_SITE_ID, Era2C6Models.HUB_SITE_ID,
                        Era2C6Models.SIGNAL_TERMINAL_SITE_ID)),
                "C6 freezes exactly the three referenced explicit fixture sites");
        check(content.sites().get(Era2C6Models.ENGINEER_SITE_ID).x() == ENGINEER_X
                        && content.sites().get(Era2C6Models.HUB_SITE_ID).z() == HUB_Z
                        && content.sites().get(Era2C6Models.SIGNAL_TERMINAL_SITE_ID).x() == TERMINAL_X,
                "explicit fixture coordinates frozen for engineer, hub and C4 terminal");
        for (var e : content.sites().entrySet()) {
            String label = e.getValue().displayName();
            check(!label.toUpperCase(java.util.Locale.ROOT).contains("TBD")
                            && !label.toUpperCase(java.util.Locale.ROOT).contains("CANDIDATE")
                            && !label.toUpperCase(java.util.Locale.ROOT).contains("TEST"),
                    "frozen site label leaks no TBD/candidate/test marker: " + e.getKey());
        }
        check(compiled.canonicalJson().contains("\"synthetic\":true"),
                "frozen sites are explicitly marked synthetic");

        C6Goal brief = goal(content, Era2C6Models.GOAL_NPC_BRIEF);
        check(brief.stageIndex() == 1 && brief.operationKind() == GoalOperation.NPC_INTERACT
                        && brief.target() == 1 && brief.weightPct() == 5
                        && brief.siteRefs().equals(List.of(Era2C6Models.ENGINEER_SITE_ID)),
                "c6_npc_brief preserves original action/target/weight/site");
        C6Goal visit = goal(content, Era2C6Models.GOAL_VISIT_HUB_TERMINAL);
        check(visit.stageIndex() == 1 && visit.operationKind() == GoalOperation.FIELD_NODE_VISIT
                        && visit.target() == 1 && visit.weightPct() == 5
                        && visit.siteRefs().equals(List.of(Era2C6Models.SIGNAL_TERMINAL_SITE_ID))
                        && visit.restrictions().disallowCoordCouponShortcut()
                        && Era2C6Models.DISCLOSURE_GATE_PUBLIC_OR_C4.equals(visit.restrictions().siteDisclosureGate())
                        && visit.restrictions().hideBeforeDiscovery(),
                "c6_visit_hub_terminal preserves C4 terminal site and disclosure/coupon guards");
        check(goal(content, Era2C6Models.GOAL_DELIVER_COPPER_INGOT).itemMaterial().equals("COPPER_INGOT")
                        && goal(content, Era2C6Models.GOAL_DELIVER_COPPER_INGOT).target() == 32
                        && goal(content, Era2C6Models.GOAL_DELIVER_REDSTONE).itemMaterial().equals("REDSTONE")
                        && goal(content, Era2C6Models.GOAL_DELIVER_REDSTONE).target() == 32
                        && goal(content, Era2C6Models.GOAL_DELIVER_GOLD_INGOT).itemMaterial().equals("GOLD_INGOT")
                        && goal(content, Era2C6Models.GOAL_DELIVER_GOLD_INGOT).target() == 12
                        && goal(content, Era2C6Models.GOAL_DELIVER_LANTERN).itemMaterial().equals("LANTERN")
                        && goal(content, Era2C6Models.GOAL_DELIVER_LANTERN).target() == 16
                        && goal(content, Era2C6Models.GOAL_DELIVER_GLASS).itemMaterial().equals("GLASS")
                        && goal(content, Era2C6Models.GOAL_DELIVER_GLASS).target() == 24,
                "all five grid/lighting deliveries preserve exact items/targets");
        C6Goal verify = goal(content, Era2C6Models.GOAL_VERIFY_POWER_HUB);
        check(verify.stageIndex() == 3 && verify.target() == 1 && verify.weightPct() == 15
                        && verify.slimefunComponents().equals(List.of(
                                Era2C6Models.MACHINE_COAL_GENERATOR, Era2C6Models.MACHINE_ENERGY_REGULATOR))
                        && verify.siteRefs().equals(List.of(Era2C6Models.HUB_SITE_ID))
                        && verify.restrictions().allowExistingFacilityVerify()
                        && verify.restrictions().verifyAllAtomicReadOnly(),
                "c6_verify_power_hub preserves atomic read-only generator+regulator verification");
        C6Goal order = goal(content, Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER);
        check(order.stageIndex() == 3 && order.target() == 6 && order.weightPct() == 15
                        && Era2C6Models.MACHINE_COAL_GENERATOR.equals(order.slimefunMachineId())
                        && Era2C6Models.EVENT_SOURCE.equals(order.eventSource())
                        && order.restrictions().noGuessedPersonalOwner(),
                "c6_team_coal_gen_order preserves native COAL_GENERATOR x6 and no-guessed-owner guard");
        C6Goal place = goal(content, Era2C6Models.GOAL_PLACE_CAMP_LIGHTS);
        check(place.stageIndex() == 3 && place.operationKind() == GoalOperation.PLACE_IN_REGISTERED_ZONE
                        && place.target() == 8 && "LANTERN".equals(place.itemMaterial())
                        && place.siteRefs().equals(List.of(Era2C6Models.HUB_SITE_ID)),
                "c6_place_camp_lights preserves lantern x8 in registered hub zone");
        C6Goal patrol = goal(content, Era2C6Models.GOAL_PATROL_LIT_PERIMETER);
        check(patrol.stageIndex() == 4 && patrol.operationKind() == GoalOperation.VALID_COMBAT_KILL
                        && patrol.target() == 12 && patrol.weightPct() == 10
                        && patrol.restrictions().requirePlayerDamage()
                        && patrol.restrictions().excludeAutomatedDeath()
                        && patrol.restrictions().excludeDefenseEventMobs(),
                "c6_patrol_lit_perimeter preserves valid combat kill x12 with all exclusions");
        C6Goal signoff = goal(content, Era2C6Models.GOAL_ENGINEER_SIGNOFF);
        check(signoff.stageIndex() == 4 && signoff.operationKind() == GoalOperation.NPC_INTERACT
                        && signoff.target() == 1 && signoff.weightPct() == 10
                        && signoff.siteRefs().equals(List.of(Era2C6Models.ENGINEER_SITE_ID))
                        && Era2C6Models.MILESTONE_POWER_HUB_COMPLETE.equals(signoff.milestoneEffect()),
                "c6_engineer_signoff preserves engineer site and milestone effect");
        C6Goal optionalLamp = goal(content, Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK);
        check(!optionalLamp.mandatory() && optionalLamp.weightPct() == 0 && optionalLamp.target() == 1
                        && optionalLamp.facilityComponents().equals(Map.of(Era2C6Models.MACHINE_REDSTONE_LAMP, 2))
                        && optionalLamp.siteRefs().equals(List.of(Era2C6Models.HUB_SITE_ID))
                        && optionalLamp.restrictions().verifyAllAtomicReadOnly()
                        && !optionalLamp.restrictions().allowExistingFacilityVerify(),
                "optional redstone lamp check preserves facilityComponents 2 and read-only restriction");

        check(compiled.canonicalJson().contains("\"sourceRewardDefinition\""),
                "candidate C6 reward definition retained only for review");
        check(!compiled.canonicalJson().contains("\"rewardDefinition\""),
                "frozen C6 payload exposes no active root rewardDefinition");
        check(compiled.canonicalJson().contains("\"COOKED_CHICKEN\":40"),
                "candidate source reward archive content is preserved read-only");
        check(TypedChapterRewardModels.parseFrozenRewardSpec(compiled.canonicalJson()).isEmpty(),
                "existing typed reward parser sees no C6 choice/memento receipts");
        check(TypedChapterRewardModels.parseAttachedEntitlements(compiled.canonicalJson()).isEmpty(),
                "existing attached coupon parser sees no C6 bonus authorization");

        CompiledC6 again = compiledC6(c6Content, fullSeason);
        check(compiled.contentSignature().equals(again.contentSignature())
                        && compiled.canonicalJson().equals(again.canonicalJson())
                        && rules.rulesHash().equals(again.frozenRules().rulesHash())
                        && rules.contentBinding().equals(again.frozenRules().contentBinding()),
                "C6 compile is deterministic across repeated reads");
        CompiledC5 c5Before = compiledC5(fullSeason);
        compiledC6(c6Content, fullSeason);
        CompiledC5 c5After = compiledC5(fullSeason);
        check(c5Before.contentSignature().equals(c5After.contentSignature())
                        && c5Before.canonicalJson().equals(c5After.canonicalJson())
                        && c5Before.frozenRules().rulesHash().equals(c5After.frozenRules().rulesHash()),
                "compiling C6 leaves C5 compile output/hash byte-identical");
        check(Era2C6Catalog.decodeFrozenRules(rules).equals(content),
                "strict C6 decode round-trips the compiled frozen content");

        // Source content changes and noncompliant goals must fail closed.
        Path badTargetC6 = mutatedContent(dir, "bad-target-c6.json", c6Content,
                r -> goalInChapter(r, Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER).put("target", num(1)));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.compile(badTargetC6, fullSeason, SEASON_ID, fixture()),
                "C6-CONTENT source target mutation rejected");
        Path badTargetCandidate = mutatedFullSeason(dir, "bad-target-candidate.json", fullSeason,
                r -> goalRoot(r, 6, Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER).put("target", num(1)));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.compile(c6Content, badTargetCandidate, SEASON_ID, fixture()),
                "full-season candidate chapter 6 source mutation rejected");
        Path badTargetBothC6 = mutatedContent(dir, "bad-target-both-c6.json", c6Content,
                r -> goalInChapter(r, Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER).put("target", num(7)));
        Path badTargetBothCandidate = mutatedFullSeason(dir, "bad-target-both-candidate.json", fullSeason,
                r -> goalRoot(r, 6, Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER).put("target", num(7)));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.compile(badTargetBothC6, badTargetBothCandidate, SEASON_ID, fixture()),
                "matching-but-noncompliant target in both sources rejected by pinned goal shape");
        Path badGuardC6 = mutatedContent(dir, "bad-guard-c6.json", c6Content,
                r -> goalInChapter(r, Era2C6Models.GOAL_VISIT_HUB_TERMINAL).put("disallowCoordCouponShortcut", false));
        Path badGuardCandidate = mutatedFullSeason(dir, "bad-guard-candidate.json", fullSeason,
                r -> goalRoot(r, 6, Era2C6Models.GOAL_VISIT_HUB_TERMINAL)
                        .put("disallowCoordCouponShortcut", false));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.compile(badGuardC6, badGuardCandidate, SEASON_ID, fixture()),
                "dropped C6 coupon/disclosure guard rejected even if both sources change together");
        Path badFacilityC6 = mutatedContent(dir, "bad-facility-c6.json", c6Content,
                r -> goalInChapter(r, Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK)
                        .put("facilityComponents", Map.of(Era2C6Models.MACHINE_REDSTONE_LAMP, num(1))));
        Path badFacilityCandidate = mutatedFullSeason(dir, "bad-facility-candidate.json", fullSeason,
                r -> goalRoot(r, 6, Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK)
                        .put("facilityComponents", Map.of(Era2C6Models.MACHINE_REDSTONE_LAMP, num(1))));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.compile(badFacilityC6, badFacilityCandidate, SEASON_ID, fixture()),
                "altered optional facility component count rejected");

        Path inventedTbd = mutatedFullSeason(dir, "invented-tbd.json", fullSeason,
                r -> siteRoot(r, Era2C6Models.ENGINEER_SITE_ID).put("x", num(12)));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.compile(c6Content, inventedTbd, SEASON_ID, fixture()),
                "candidate TBD site carrying invented coordinates rejected");
        Path terminalNotFixed = mutatedFullSeason(dir, "terminal-not-fixed.json", fullSeason,
                r -> siteRoot(r, Era2C6Models.SIGNAL_TERMINAL_SITE_ID).put("status", "TBD_FIELD_SURVEY"));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.compile(c6Content, terminalNotFixed, SEASON_ID, fixture()),
                "candidate C4 signal terminal no longer fixed/open rejected");
        Path hubStatusChanged = mutatedFullSeason(dir, "hub-status-changed.json", fullSeason,
                r -> siteRoot(r, Era2C6Models.HUB_SITE_ID).put("status", "FIXED_NPC"));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.compile(c6Content, hubStatusChanged, SEASON_ID, fixture()),
                "candidate west hub no longer unresolved/unauthorized rejected");

        // Fixture coordinates / identity must be explicit and valid.
        expectThrows(IllegalArgumentException.class,
                () -> Era2C6SiteFixture.of("world", ENGINEER_NPC_ID,
                        1, 2, 3, 4, 5, 6, 7, 8, 9),
                "explicit C6 fixture in foreign world rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C6SiteFixture.of(WORLD, "",
                        1, 2, 3, 4, 5, 6, 7, 8, 9),
                "explicit C6 fixture without engineer NPC id rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C6SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                        Double.NaN, 2, 3, 4, 5, 6, 7, 8, 9),
                "explicit C6 fixture with NaN engineer coordinate rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C6SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                        1, 2, 3, 4, 5, 6, Double.POSITIVE_INFINITY, 8, 9),
                "explicit C6 fixture with infinite terminal coordinate rejected");
        expectThrows(IllegalArgumentException.class,
                () -> Era2C6SiteFixture.of(WORLD, ENGINEER_NPC_ID,
                        1, 2, 3, 4, 5, 6, 7, 8, 30_000_001.0),
                "explicit C6 fixture with out-of-range terminal coordinate rejected");

        // Strict frozen decode rejects missing fields, wrong coordinates, source/reward tampering, unknown fields.
        Map<String, Object> missingX = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> missingXSite = (Map<String, Object>)
                ((Map<String, Object>) missingX.get("sites")).get(Era2C6Models.HUB_SITE_ID);
        missingXSite.remove("x");
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(missingX))),
                "frozen site missing x coordinate rejected by strict decode");

        Map<String, Object> wrongX = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> wrongXSite = (Map<String, Object>)
                ((Map<String, Object>) wrongX.get("sites")).get(Era2C6Models.SIGNAL_TERMINAL_SITE_ID);
        wrongXSite.put("x", new FullSeasonJson.Num("30000001.0"));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(wrongX))),
                "frozen site with out-of-range coordinate rejected by strict decode");

        Map<String, Object> missingRestriction = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> visitRaw = goalInChapter(missingRestriction, Era2C6Models.GOAL_VISIT_HUB_TERMINAL);
        @SuppressWarnings("unchecked")
        Map<String, Object> restrictionsRaw = (Map<String, Object>) visitRaw.get("restrictions");
        restrictionsRaw.remove("siteDisclosureGate");
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(missingRestriction))),
                "frozen goal missing restriction field rejected by strict decode");

        Map<String, Object> extraRoot = canonicalRoot(compiled);
        extraRoot.put("unexpected", Boolean.TRUE);
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(extraRoot))),
                "frozen content unknown root field rejected");

        Map<String, Object> tamperedArchive = canonicalRoot(compiled);
        String originalSource = (String) tamperedArchive.get("sourceChapterCanonicalJson");
        tamperedArchive.put("sourceChapterCanonicalJson",
                originalSource.replace(Era2C6Models.CHAPTER_TITLE, "被篡改的章节"));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(tamperedArchive))),
                "tampered frozen source chapter archive rejected");

        Map<String, Object> tamperedReward = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> rewardArchive = (Map<String, Object>) tamperedReward.get("sourceRewardDefinition");
        rewardArchive.put("COOKED_CHICKEN", num(999));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(tamperedReward))),
                "frozen source reward archive inconsistent with source chapter rejected");

        FrozenChapterRules nonEmptyPool = refrozen(compiled, compiled.canonicalJson(), Map.of("LANTERN", 1));
        expectThrows(IllegalStateException.class,
                () -> Era2C6Catalog.decodeFrozenRules(nonEmptyPool),
                "non-empty active C6 reward pool rejected by strict decode");
    }

    // ------------------------------------------------------------------ 2. opening gate & cold restart

    private static void testOpenGateAndColdRestart(Path dir, Path c6Content, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC5 compiledC5 = compiledC5(fullSeason);
        CompiledC6 fresh = compiledC6(c6Content, fullSeason);

        Path earlyPath = dir.resolve("early-era1-no-c5.ledger");
        try (SeasonLedger early = openEraOneLedger(earlyPath)) {
            Era2C6OpenGate.Decision d = Era2C6OpenGate.tryOpen(early, fresh.frozenRules(), validC6Proof());
            check(!d.allowed() && "C5_NOT_COMPLETED".equals(d.code()),
                    "era=1/C4-complete ledger without completed C5 cannot open C6");
            check(early.frozenRules(6).isEmpty() && !early.isChapterOpen(6),
                    "denied C6 open leaves ledger untouched");
        }

        Path incompletePath = dir.resolve("c5-open-incomplete.ledger");
        try (SeasonLedger incomplete = openC5Ledger(incompletePath, compiledC5)) {
            check(incomplete.isChapterOpen(5) && incomplete.hasFrozenContentBinding(5)
                            && !incomplete.isChapterCompleted(5),
                    "setup open-but-incomplete frozen C5 ledger exists");
            Era2C6OpenGate.Decision d = Era2C6OpenGate.tryOpen(incomplete, fresh.frozenRules(), validC6Proof());
            check(!d.allowed() && "C5_NOT_COMPLETED".equals(d.code()),
                    "frozen but incomplete C5 denies C6 open");
            check(incomplete.frozenRules(6).isEmpty() && !incomplete.isChapterOpen(6),
                    "incomplete C5 denial leaves C6 unopened/unfrozen");
        }

        Path ledgerPath = dir.resolve("c6-gate.ledger");
        String c5RulesHash;
        String c5ContentHash;
        String c5BindingHash;
        String c6RulesHash;
        try (SeasonLedger ledger = completedC5Ledger(ledgerPath, compiledC5)) {
            FrozenChapterRules c5 = ledger.frozenRules(5).orElseThrow();
            c5RulesHash = c5.rulesHash();
            c5ContentHash = c5.contentBinding().contentHash();
            c5BindingHash = c5.contentBinding().combinedBindingHash();
            check(c5ContentHash.equals(compiledC5.contentSignature()),
                    "setup C5 frozen content hash matches compiled C5 snapshot");
            check(!ledger.isChapterOpen(6) && ledger.frozenRules(6).isEmpty()
                            && ledger.trackedChapters().equals(List.of(1, 2, 3, 4, 5)),
                    "completed C5 ledger has exactly tracked 1..5 and no C6 freeze");

            check(Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(), validC6Proof()).allowed(),
                    "pure gate evaluation allows valid era=1/C5-complete/native-difficulty proof");
            check("NOT_MAIN_THREAD".equals(Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C6OpenGate.OpenProof(false, true, true, 1, 1, "")).code()),
                    "off-main-thread C6 open denied");
            check("C6_NOT_AUTHORIZED".equals(Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C6OpenGate.OpenProof(true, false, true, 1, 1, "")).code()),
                    "missing explicit C6 QA authorization denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C6OpenGate.OpenProof(true, true, false, 1, 1, "")).code()),
                    "missing native difficulty proof denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C6OpenGate.OpenProof(true, true, true, 1, 0, "")).code()),
                    "effective difficulty mismatch denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C6OpenGate.OpenProof(true, true, true, 0, 1, "")).code()),
                    "stale proof era mismatch denied");
            check("INVALID_ARGUMENT".equals(Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(), null).code()),
                    "null proof denied");
            Era2C6OpenGate.Decision unauth = Era2C6OpenGate.tryOpen(ledger, fresh.frozenRules(),
                    new Era2C6OpenGate.OpenProof(true, false, true, 1, 1, ""));
            check(!unauth.allowed() && "C6_NOT_AUTHORIZED".equals(unauth.code())
                            && ledger.frozenRules(6).isEmpty() && !ledger.isChapterOpen(6),
                    "unauthorized tryOpen denied without freezing C6");

            ledger.setPaused(true);
            check("LEDGER_BLOCKED".equals(Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(), validC6Proof()).code()),
                    "paused ledger denies C6 open");
            ledger.setPaused(false);

            FrozenChapterRules wrongPoolRules = refrozen(fresh, fresh.canonicalJson(), Map.of("IRON_INGOT", 1));
            check("INVALID_C6_FROZEN_CONTENT".equals(
                            Era2C6OpenGate.evaluate(ledger, wrongPoolRules, validC6Proof()).code()),
                    "tampered/non-empty C6 reward pool rejected by gate");
            FrozenChapterRules wrongSeasonRules = FrozenChapterRules.freezeWithContent(
                    "other_season", 1, 6, 1, List.of(5), fresh.frozenRules().goals(), Map.of(),
                    fresh.frozenRules().contentBinding().manifestVersion(), Era2C6Models.FORMAT_VERSION,
                    fresh.canonicalJson().getBytes(StandardCharsets.UTF_8));
            check("INVALID_C6_FROZEN_CONTENT".equals(
                            Era2C6OpenGate.evaluate(ledger, wrongSeasonRules, validC6Proof()).code()),
                    "wrong-season frozen C6 rules rejected by gate");
            Map<String, Object> badCoordinate = canonicalRoot(fresh);
            @SuppressWarnings("unchecked")
            Map<String, Object> badHub = (Map<String, Object>)
                    ((Map<String, Object>) badCoordinate.get("sites")).get(Era2C6Models.HUB_SITE_ID);
            badHub.put("z", new FullSeasonJson.Num("-30000001.0"));
            FrozenChapterRules badCoordinateRules = refrozen(fresh, FullSeasonJson.canonicalize(badCoordinate));
            check("INVALID_C6_FROZEN_CONTENT".equals(
                            Era2C6OpenGate.evaluate(ledger, badCoordinateRules, validC6Proof()).code()),
                    "tampered/wrong C6 site coordinate rejected by gate");
            check(ledger.frozenRules(6).isEmpty() && !ledger.isChapterOpen(6) && !ledger.isChapterCompleted(6),
                    "all denied evaluations leave C6 unopened/unfrozen");

            Era2C6OpenGate.Decision opened = Era2C6OpenGate.tryOpen(ledger, fresh.frozenRules(), validC6Proof());
            check(opened.allowed() && opened.opened() && "OPENED".equals(opened.code()),
                    "valid C6 open succeeds exactly once via real ledger atomic open");
            check(ledger.isChapterOpen(6) && ledger.currentActiveStage(6) == 1 && !ledger.isChapterCompleted(6),
                    "C6 is OPEN at stage 1 (not auto-completed) after opening");
            for (GoalSpec g : ledger.frozenRules(6).orElseThrow().goals()) {
                check(ledger.goalCount(6, g.goalId()) == 0, "C6 opening fabricates zero contribution: " + g.goalId());
            }
            check(ledger.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6)),
                    "tracked chapters become exactly 1..6");
            check(ledger.isChapterCompleted(5) && ledger.currentEra() == 1 && ledger.currentDifficulty() == 1
                            && ledger.eraTransitionState() == EraTransitionState.NONE,
                    "C6 open preserves completed C5 and confirmed era=1/difficulty=1");
            FrozenChapterRules c5After = ledger.frozenRules(5).orElseThrow();
            check(c5After.rulesHash().equals(c5RulesHash)
                            && c5After.contentBinding().contentHash().equals(c5ContentHash)
                            && c5After.contentBinding().combinedBindingHash().equals(c5BindingHash),
                    "C5 frozen rules/content binding remain byte-identical after C6 open");
            FrozenChapterRules c6Stored = ledger.frozenRules(6).orElseThrow();
            c6RulesHash = c6Stored.rulesHash();
            check(c6Stored.contentBinding().contentHash().equals(fresh.contentSignature())
                            && c6Stored.contentBinding().contentFormat().equals(Era2C6Models.FORMAT_VERSION),
                    "C6 frozen binding stores the exact compiled signature/format");
            check(!ledger.isChapterOpen(7) && !ledger.isChapterCompleted(7) && ledger.frozenRules(7).isEmpty(),
                    "C7 is not automatically or falsely opened by C6 opening");

            Era2C6OpenGate.Decision replay = Era2C6OpenGate.tryOpen(ledger, fresh.frozenRules(), validC6Proof());
            check(!replay.allowed() && "ALREADY_OPEN".equals(replay.code()),
                    "replayed C6 open denied and does not re-freeze");
            check(ledger.frozenRules(6).orElseThrow().rulesHash().equals(c6RulesHash),
                    "replay leaves C6 frozen rules hash unchanged");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, SEASON_ID)) {
            check(reopened.currentEra() == 1 && reopened.currentDifficulty() == 1,
                    "cold restart preserves confirmed era=1 and difficulty=1");
            check(reopened.isChapterCompleted(5) && reopened.isChapterOpen(6) && !reopened.isChapterCompleted(6),
                    "cold restart preserves C5 completed and C6 open (not auto-completed)");
            check(reopened.eraTransitionState() == EraTransitionState.NONE,
                    "cold restart has no lingering era transition");
            check(reopened.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6)),
                    "cold restart preserves tracked chapters 1..6");
            FrozenChapterRules c5 = reopened.frozenRules(5).orElseThrow();
            check(c5.rulesHash().equals(c5RulesHash)
                            && c5.contentBinding().contentHash().equals(c5ContentHash)
                            && c5.contentBinding().combinedBindingHash().equals(c5BindingHash),
                    "cold restart preserves C5 frozen hashes/binding unchanged");
            FrozenChapterRules c6 = reopened.frozenRules(6).orElseThrow();
            check(c6.rulesHash().equals(c6RulesHash)
                            && c6.contentBinding().contentHash().equals(fresh.contentSignature())
                            && c6.contentBinding().contentFormat().equals(Era2C6Models.FORMAT_VERSION),
                    "cold restart preserves exact frozen C6 rules hash/content signature/format");
            Era2C6Content decoded = Era2C6Catalog.decodeFromLedger(reopened);
            check(decoded.equals(fresh.content()),
                    "cold restart strictly decodes identical C6 frozen content from ledger only");
            check("ALREADY_OPEN".equals(
                            Era2C6OpenGate.evaluate(reopened, fresh.frozenRules(), validC6Proof()).code()),
                    "gate still refuses already-open C6 after restart");
            Era2C6OpenGate.Decision replay = Era2C6OpenGate.tryOpen(reopened, fresh.frozenRules(), validC6Proof());
            check(!replay.allowed() && "ALREADY_OPEN".equals(replay.code())
                            && reopened.frozenRules(6).orElseThrow().rulesHash().equals(c6RulesHash),
                    "cold-restart replay denied without changing C6 frozen hash");
            for (GoalSpec g : c6.goals()) {
                check(reopened.goalCount(6, g.goalId()) == 0, "cold restart C6 still zero contribution: " + g.goalId());
            }
            check(reopened.currentActiveStage(6) == 1, "cold restart C6 remains at active stage 1");
            check(!reopened.isChapterOpen(7) && !reopened.isChapterCompleted(7) && reopened.frozenRules(7).isEmpty(),
                    "cold restart leaves C7 unopened/unfrozen");
        }
    }

    // ------------------------------------------------------------------ 3. blocked ledger states

    private static void testBlockedLedgerStates(Path dir, Path c6Content, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC6 fresh = compiledC6(c6Content, fullSeason);

        Path pendingPath = dir.resolve("pending-donation.ledger");
        CompiledC5 compiledC5 = compiledC5(fullSeason);
        try (SeasonLedger ledger = openC5Ledger(pendingPath, compiledC5)) {
            completeMandatoryThroughStage(ledger, 5, 1);
            var pending = ledger.reserveDonationTx("c6-gate-pending", 5, Era2C5Models.GOAL_DELIVER_IRON_INGOT, QA1, 1);
            check(pending.isPresent(), "setup pending C5 donation reservation exists");
            check("LEDGER_BLOCKED".equals(
                            Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(), validC6Proof()).code()),
                    "pending donation/check transaction denies C6 open");
        }

        Path hybridPath = dir.resolve("pending-hybrid.ledger");
        Files.createDirectories(hybridPath.toAbsolutePath().getParent());
        try (SeasonLedger ledger = SeasonLedger.createNew(hybridPath, SEASON_ID, SYNTHETIC_BUNDLE.frozenRulesFor(1))) {
            completeMandatoryThroughStage(ledger, 1, Integer.MAX_VALUE);
            ledger.openChapter(SYNTHETIC_BUNDLE.frozenRulesFor(2));
            completeMandatoryThroughStage(ledger, 2, Integer.MAX_VALUE);
            ledger.openChapter(SYNTHETIC_BUNDLE.frozenRulesFor(3));
            completeMandatoryThroughStage(ledger, 3, 2);
            var pending = ledger.reserveHybridMedicalTx(
                    "c6-gate-pending-hybrid", 3, "c3_rescue_group", QA1, "bandage");
            check(pending.isPresent(), "setup pending hybrid medical reservation exists");
            check("LEDGER_BLOCKED".equals(
                            Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(), validC6Proof()).code()),
                    "pending hybrid medical/check transaction denies C6 open");
        }

        Path transitionPath = dir.resolve("era-transition.ledger");
        try (SeasonLedger ledger = createEraZeroC4CompletedLedger(transitionPath)) {
            check(ledger.requestEraAdvance(QA1), "setup era advance request exists");
            check(ledger.eraTransitionState() != EraTransitionState.NONE,
                    "setup ledger has active era transition state");
            check("ERA_TRANSITION_ACTIVE".equals(
                            Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(), validC6Proof()).code()),
                    "active era transition denies C6 open");
        }

        Path faultPath = dir.resolve("fault.ledger");
        try (SeasonLedger ledger = openEraOneLedger(faultPath)) {
            ledger.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_TMP_WRITE) {
                    throw new IOException("injected C6 gate fault");
                }
            });
            boolean faultTriggered = false;
            try {
                ledger.setPaused(true);
            } catch (RuntimeException ex) {
                faultTriggered = true;
            }
            check(faultTriggered && ledger.fault().isPresent(), "setup sticky ledger fault exists");
            check("LEDGER_FAULT".equals(
                            Era2C6OpenGate.evaluate(ledger, fresh.frozenRules(), validC6Proof()).code()),
                    "sticky fault ledger denies C6 open");
        }
    }
}
