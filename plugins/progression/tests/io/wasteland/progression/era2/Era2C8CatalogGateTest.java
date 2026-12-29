package io.wasteland.progression.era2;

import io.wasteland.progression.era2.Era2C8Models.C8Checkpoint;
import io.wasteland.progression.era2.Era2C8Models.C8Goal;
import io.wasteland.progression.era2.Era2C8Models.C8VoyageBounds;
import io.wasteland.progression.era2.Era2C8Models.CompiledC8;
import io.wasteland.progression.era2.Era2C8Models.Era2C8Content;
import io.wasteland.progression.era2.Era2C8Models.GoalOperation;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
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
import java.util.function.Consumer;

/**
 * Pure catalog/gate regression suite for the isolated Era II C8 ("第一条补给航线") slice.
 *
 * <p>Usage: {@code Era2C8CatalogGateTest <tmpDir> <C8-CANONICAL-SOURCE.json> <C7-CANONICAL-SOURCE.json>
 * <C6-CONTENT.json> <reference/full-season-candidate.json>}
 *
 * <p>This suite exercises ONLY frozen-model compile/decode and the pure opening gate against the real
 * {@link SeasonLedger} chain. It does not implement or invoke any C8 runtime/event/command/reward action.
 * The author has NOT run this suite; Root must compile and run it after review.
 */
public final class Era2C8CatalogGateTest {
    private static int pass = 0;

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
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Path.of("build", "test-tmp", "era2c8gate");
        Path c8Source = args.length > 1 ? Path.of(args[1]) : Path.of("C8-CANONICAL-SOURCE.json");
        Path c7Source = args.length > 2 ? Path.of(args[2]) : Path.of("C7-CANONICAL-SOURCE.json");
        Path c6Content = args.length > 3 ? Path.of(args[3]) : Path.of("C6-CONTENT.json");
        Path fullSeason = args.length > 4 ? Path.of(args[4]) : Path.of("reference", "full-season-candidate.json");
        Files.createDirectories(tmpDir);
        check(Files.isRegularFile(c8Source), "C8-CANONICAL-SOURCE.json exists: " + c8Source);
        check(Files.isRegularFile(c7Source), "C7-CANONICAL-SOURCE.json exists: " + c7Source);
        check(Files.isRegularFile(c6Content), "C6-CONTENT.json exists: " + c6Content);
        check(Files.isRegularFile(fullSeason), "full-season candidate exists: " + fullSeason);

        testCatalogFreezeAndStrictDecode(tmpDir.resolve("catalog"), c8Source, c7Source, fullSeason);
        testOpenGateAndColdRestart(tmpDir.resolve("gate"), c8Source, c7Source, c6Content, fullSeason);

        System.out.println("ERA2_C8_CATALOG_GATE_TEST PASS=" + pass);
    }

    private static C8Goal goal(Era2C8Content content, String goalId) {
        for (C8Goal g : content.goals()) if (g.goalId().equals(goalId)) return g;
        throw new AssertionError("C8 goal not found: " + goalId);
    }

    private static Map<String, Object> canonicalRoot(CompiledC8 compiled) {
        return FullSeasonJson.parseObject(compiled.canonicalJson(), "test-c8-frozen");
    }

    private static FrozenChapterRules refrozen(CompiledC8 base, String canonicalJson, Map<String, Integer> pool) {
        return FrozenChapterRules.freezeWithContent(
                base.content().seasonId(), 1, Era2C8Models.CHAPTER_ID, Era2C8Models.ERA,
                List.of(7), base.frozenRules().goals(), pool,
                base.content().manifestVersion(), Era2C8Models.FORMAT_VERSION,
                canonicalJson.getBytes(StandardCharsets.UTF_8));
    }

    private static FrozenChapterRules refrozen(CompiledC8 base, String canonicalJson) {
        return refrozen(base, canonicalJson, Map.of());
    }

    private static FullSeasonJson.Num num(int value) {
        return new FullSeasonJson.Num(Integer.toString(value));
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
    private static Map<String, Object> bindingRoot(Map<String, Object> sourceRoot) {
        Map<String, Object> chapter = (Map<String, Object>) sourceRoot.get("chapter");
        return (Map<String, Object>) chapter.get("p1OldSignalStationBinding");
    }

    private static Path mutatedSource(Path dir, String name, Path c8Source,
                                      Consumer<Map<String, Object>> mutation) throws Exception {
        Map<String, Object> raw = FullSeasonJson.readObjectFile(c8Source);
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

    // ------------------------------------------------------------------ 1. catalog / freeze / strict decode

    private static void testCatalogFreezeAndStrictDecode(
            Path dir, Path c8Source, Path c7Source, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC8 compiled = Era2C8TestSupport.compiledC8(c8Source, fullSeason);
        FrozenChapterRules rules = compiled.frozenRules();
        Era2C8Content content = compiled.content();

        check(rules.chapterId() == 8 && rules.era() == 1 && rules.prerequisites().equals(List.of(7)),
                "C8 frozen rules identify chapter 8 / era 1 / prerequisite 7");
        check(rules.goals().size() == 10
                        && rules.goals().stream().filter(GoalSpec::mandatory).count() == 9
                        && rules.goals().stream().filter(g -> !g.mandatory()).count() == 1,
                "C8 freezes all 10 goals (9 mandatory + 1 optional)");
        check(rules.goals().stream().filter(GoalSpec::mandatory).mapToInt(GoalSpec::weightPct).sum() == 100,
                "C8 mandatory frozen weights sum to 100");
        check(content.goals().stream().mapToInt(C8Goal::stageIndex).distinct().count() == 4,
                "all four canonical C8 stages are represented by frozen goals");
        check(Era2C8Models.STAGE_IDS.equals(content.stageIds()), "frozen stage IDs preserve the four canonical stages");
        check(rules.hasContentBinding() && Era2C8Models.FORMAT_VERSION.equals(rules.contentBinding().contentFormat()),
                "C8 has its own content binding format without touching C1-C7");
        check(!Era2C7Models.FORMAT_VERSION.equals(Era2C8Models.FORMAT_VERSION),
                "C8 format identity differs from C7 format");
        check(rules.sharedPool().isEmpty(), "unreviewed C8 reward pool is inactive (empty core sharedPool)");
        check(compiled.contentSignature().matches("[0-9a-f]{64}"), "C8 content signature is sha256 hex");
        check(Era2C8Models.MODE_TEST_ONLY_SYNTHETIC.equals(content.mode()),
                "C8 frozen content is explicitly TEST_ONLY synthetic");
        check(Era2C8TestSupport.SEASON_ID.equals(content.seasonId()),
                "C8 frozen content binds the ledger season id");
        check(Era2C8Models.SOURCE_SEASON_ID.equals(content.sourceSeasonId()),
                "C8 frozen content records the source full-season season id");
        check(Era2C8Models.MANIFEST_VERSION.equals(content.manifestVersion()),
                "C8 frozen content records the normalized manifest version");
        check(Era2C8TestSupport.TERMINAL_NPC_ID.equals(content.terminalNpcId())
                        && Era2C8TestSupport.TERMINAL_NPC_UUID.equals(content.terminalNpcUuid())
                        && Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL.equals(content.terminalNpcRole()),
                "explicit Root-confirmed terminal NPC identity is frozen");
        check(Era2C8Models.ROUTE_CHECKPOINTS.equals(content.routeCheckpoints()),
                "five P1 route checkpoints are frozen in exact order/radius");
        check(Era2C8Models.ROUTE_VOYAGE_BOUNDS.equals(content.voyageBounds()),
                "bounded voyage box x88..168 z28..132 y55..72 is frozen");

        check(content.sites().size() == 3 && content.sites().keySet().equals(java.util.Set.of(
                        Era2C8Models.TERMINAL_SITE_ID, Era2C8Models.ROUTE_SITE_ID,
                        Era2C8Models.GENERATOR_SITE_ID)),
                "C8 freezes exactly the three referenced explicit fixture sites");
        check(content.sites().get(Era2C8Models.TERMINAL_SITE_ID).x() == Era2C8TestSupport.TERMINAL_X
                        && content.sites().get(Era2C8Models.ROUTE_SITE_ID).x() == 112
                        && content.sites().get(Era2C8Models.GENERATOR_SITE_ID).x() == 39,
                "explicit fixture coordinates frozen for terminal, route site and generator slot");
        for (var e : content.sites().entrySet()) {
            String label = e.getValue().displayName().toUpperCase(java.util.Locale.ROOT);
            check(!label.contains("TBD") && !label.contains("CANDIDATE") && !label.contains("TEST_ONLY")
                            && !label.contains("TEST ONLY"),
                    "frozen C8 site label leaks no TBD/candidate/test marker: " + e.getKey());
        }
        check(compiled.canonicalJson().contains("\"synthetic\":true"),
                "frozen sites are explicitly marked synthetic");
        check(compiled.canonicalJson().contains("\"routeCheckpoints\"")
                        && compiled.canonicalJson().contains("\"voyageBounds\""),
                "frozen C8 payload stores route checkpoints and voyage bounds explicitly");
        check(content.sourceChapterCanonicalJson().contains("\"p1OldSignalStationBinding\""),
                "frozen canonical source chapter archive retains the P1 old_signal_station binding");

        C8Goal start = goal(content, Era2C8Models.GOAL_NPC_START);
        check(start.stageIndex() == 1 && start.operationKind() == GoalOperation.NPC_INTERACT
                        && start.target() == 1 && start.weightPct() == 5
                        && start.siteRefs().equals(List.of(Era2C8Models.TERMINAL_SITE_ID)),
                "c8_npc_start preserves canonical stage/target/weight/site");
        C8Goal inv = goal(content, Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED);
        check(inv.stageIndex() == 1 && inv.operationKind() == GoalOperation.P1_REGION_STATE_CHECK
                        && inv.target() == 1 && inv.weightPct() == 10
                        && inv.requiredStates().equals(List.of("INVESTIGATING", "REPAIRING", "RESTORED"))
                        && inv.noDirectSetState() && inv.noDuplicateItemDebit(),
                "c8_verify_p1_investigated preserves read-only state set and no-direct-set/no-duplicate guards");
        C8Goal boat = goal(content, Era2C8Models.GOAL_DELIVER_OAK_BOAT);
        check(boat.stageIndex() == 1 && boat.operationKind() == GoalOperation.DELIVER
                        && boat.target() == 1 && boat.weightPct() == 5
                        && "OAK_BOAT".equals(boat.itemMaterial())
                        && Era2C8Models.DELIVER_OAK_BOAT_NOTE.equals(boat.note()),
                "c8_deliver_oak_boat preserves single OAK_BOAT prep delivery and non-duplication note");
        C8Goal rep = goal(content, Era2C8Models.GOAL_VERIFY_P1_REPAIRING);
        check(rep.stageIndex() == 2 && rep.operationKind() == GoalOperation.P1_REGION_STATE_CHECK
                        && rep.target() == 1 && rep.weightPct() == 10
                        && rep.requiredStates().equals(List.of("REPAIRING", "RESTORED"))
                        && rep.noDirectSetState() && rep.noDuplicateItemDebit(),
                "c8_verify_p1_repairing preserves REPAIRING/RESTORED-only read-only guard");
        C8Goal route = goal(content, Era2C8Models.GOAL_BOAT_ROUTE_RUN);
        check(route.stageIndex() == 2 && route.operationKind() == GoalOperation.BOAT_ROUTE_RUN
                        && route.target() == 1 && route.weightPct() == 20
                        && route.siteRefs().equals(List.of(Era2C8Models.ROUTE_SITE_ID))
                        && !route.allowBlockShips() && !route.allowBoatSwap() && route.requireRealWater()
                        && route.disallowCoordCouponShortcut() && route.hideBeforeDiscovery(),
                "c8_boat_route_run preserves real-water/no-Blockships/no-swap/no-coupon route guards");
        C8Goal voyage = goal(content, Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS);
        check(voyage.stageIndex() == 2 && voyage.operationKind() == GoalOperation.VOYAGE_WATER_CHUNKS
                        && voyage.target() == 12 && voyage.weightPct() == 10
                        && voyage.hideBeforeDiscovery()
                        && Era2C8Models.VOYAGE_WATER_CHUNKS_NOTE.equals(voyage.note()),
                "c8_voyage_water_chunks preserves target 12 and bounded native voyage note");
        C8Goal defense = goal(content, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE);
        check(defense.stageIndex() == 3 && defense.operationKind() == GoalOperation.CONTROLLED_DEFENSE_EVENT
                        && defense.target() == 1 && defense.weightPct() == 20
                        && Era2C8Models.LEASE_SERVICE_REF.equals(defense.leaseServiceRef())
                        && Era2C8Models.MOB_TAG_PDC.equals(defense.mobTagPdc())
                        && !defense.blockedByDailyStationCd() && !defense.stackDailyRewardPool(),
                "c8_signal_station_defense preserves independent lease, no daily CD, no daily stack");
        C8Goal station = goal(content, Era2C8Models.GOAL_VERIFY_P1_SIGNAL_STATION);
        check(station.stageIndex() == 4 && station.operationKind() == GoalOperation.FACILITY_VERIFY
                        && station.target() == 1 && station.weightPct() == 10
                        && station.siteRefs().equals(List.of(Era2C8Models.GENERATOR_SITE_ID))
                        && station.slimefunComponentsAnyOf().equals(List.of("SOLAR_GENERATOR", "COAL_GENERATOR"))
                        && station.allowExistingFacilityVerify() && station.verifyAllAtomicReadOnly()
                        && station.requireNativeRestoredAfterSafeDawn() && station.ifAlreadyRestoredVerifyOnly(),
                "c8_verify_p1_signal_station preserves any-of generator IDs and read-only existing-facility guards");
        C8Goal confirm = goal(content, Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE);
        check(confirm.stageIndex() == 4 && confirm.operationKind() == GoalOperation.NPC_INTERACT
                        && confirm.target() == 1 && confirm.weightPct() == 10
                        && Era2C8Models.MILESTONE_FIRST_SUPPLY_ROUTE_COMPLETE.equals(confirm.milestoneEffect()),
                "c8_confirm_supply_route preserves terminal site/milestone");
        C8Goal optional = goal(content, Era2C8Models.GOAL_OPT_ZERO_CORE_DAMAGE);
        check(!optional.mandatory() && optional.weightPct() == 0 && optional.target() == 1
                        && optional.stageIndex() == 3
                        && Era2C8Models.BONUS_ZERO_CORE_DAMAGE.equals(optional.bonusCondition()),
                "optional zero-core-damage condition preserves weight 0 and canonical bonus condition");

        check(compiled.canonicalJson().contains("\"sourceRewardDefinition\""),
                "candidate C8 reward definition retained only for review");
        check(!compiled.canonicalJson().contains("\"rewardDefinition\""),
                "frozen C8 payload exposes no active root rewardDefinition");
        check(TypedChapterRewardModels.parseFrozenRewardSpec(compiled.canonicalJson()).isEmpty(),
                "existing typed reward parser sees no C8 active choice/memento receipts");
        check(TypedChapterRewardModels.parseAttachedEntitlements(compiled.canonicalJson()).isEmpty(),
                "existing attached coupon parser sees no C8 bonus authorization");

        CompiledC8 again = Era2C8TestSupport.compiledC8(c8Source, fullSeason);
        check(compiled.contentSignature().equals(again.contentSignature())
                        && compiled.canonicalJson().equals(again.canonicalJson())
                        && rules.rulesHash().equals(again.frozenRules().rulesHash())
                        && rules.contentBinding().equals(again.frozenRules().contentBinding()),
                "C8 compile is deterministic across repeated reads");
        Era2C7Models.CompiledC7 c7Before = Era2C7Catalog.compile(c7Source, fullSeason, Era2C8TestSupport.SEASON_ID,
                Era2C8TestSupport.c7Fixture());
        Era2C8TestSupport.compiledC8(c8Source, fullSeason);
        Era2C7Models.CompiledC7 c7After = Era2C7Catalog.compile(c7Source, fullSeason, Era2C8TestSupport.SEASON_ID,
                Era2C8TestSupport.c7Fixture());
        check(c7Before.contentSignature().equals(c7After.contentSignature())
                        && c7Before.canonicalJson().equals(c7After.canonicalJson())
                        && c7Before.frozenRules().rulesHash().equals(c7After.frozenRules().rulesHash()),
                "compiling C8 leaves C7 compile output/hash byte-identical");
        check(Era2C8Catalog.decodeFrozenRules(rules).equals(content),
                "strict C8 decode round-trips the compiled frozen content");

        // Source changes and noncompliant shapes must fail closed, even if both sources change together.
        Path badTargetSource = mutatedSource(dir, "bad-target-source.json", c8Source,
                r -> goalInChapter((Map<String, Object>) r.get("chapter"), Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS)
                        .put("target", num(13)));
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.compile(badTargetSource, fullSeason, Era2C8TestSupport.SEASON_ID,
                        Era2C8TestSupport.c8Fixture()),
                "C8 canonical source target mutation rejected");
        Path badTargetSourceBoth = mutatedSource(dir, "bad-target-both-source.json", c8Source,
                r -> goalInChapter((Map<String, Object>) r.get("chapter"), Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS)
                        .put("target", num(13)));
        Path badTargetCandidateBoth = mutatedFullSeason(dir, "bad-target-both-candidate.json", fullSeason,
                r -> goalRoot(r, 8, Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS).put("target", num(13)));
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.compile(badTargetSourceBoth, badTargetCandidateBoth,
                        Era2C8TestSupport.SEASON_ID, Era2C8TestSupport.c8Fixture()),
                "matching-but-noncompliant target in both sources rejected by pinned C8 goal shape");
        Path badCheckpointSource = mutatedSource(dir, "bad-checkpoint-source.json", c8Source,
                r -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> spec = (Map<String, Object>) bindingRoot(r).get("nativeBoatRouteSpec");
                    @SuppressWarnings("unchecked")
                    List<Object> cps = (List<Object>) spec.get("checkpoints");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> cp0 = (Map<String, Object>) cps.get(0);
                    cp0.put("x", num(113));
                });
        Path badCheckpointBothCandidate = mutatedFullSeason(dir, "bad-checkpoint-both-candidate.json", fullSeason,
                r -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> chapter = chapterRoot(r, 8);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> binding = (Map<String, Object>) chapter.get("p1OldSignalStationBinding");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> spec = (Map<String, Object>) binding.get("nativeBoatRouteSpec");
                    @SuppressWarnings("unchecked")
                    List<Object> cps = (List<Object>) spec.get("checkpoints");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> cp0 = (Map<String, Object>) cps.get(0);
                    cp0.put("x", num(113));
                });
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.compile(badCheckpointSource, badCheckpointBothCandidate,
                        Era2C8TestSupport.SEASON_ID, Era2C8TestSupport.c8Fixture()),
                "altered P1 boat checkpoint in both sources rejected by pinned binding");
        Path badGuardBothSource = mutatedSource(dir, "bad-guard-both-source.json", c8Source,
                r -> goalInChapter((Map<String, Object>) r.get("chapter"), Era2C8Models.GOAL_BOAT_ROUTE_RUN)
                        .put("allowBoatSwap", Boolean.TRUE));
        Path badGuardBothCandidate = mutatedFullSeason(dir, "bad-guard-both-candidate.json", fullSeason,
                r -> goalRoot(r, 8, Era2C8Models.GOAL_BOAT_ROUTE_RUN).put("allowBoatSwap", Boolean.TRUE));
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.compile(badGuardBothSource, badGuardBothCandidate,
                        Era2C8TestSupport.SEASON_ID, Era2C8TestSupport.c8Fixture()),
                "enabling boat swap in both sources rejected by pinned C8 goal shape");

        // Fixture must be explicit and must exactly confirm canonical values.
        expectThrows(IllegalArgumentException.class,
                () -> new Era2C8SiteFixture(Era2C8TestSupport.WORLD, false,
                        Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                        36.5, 72.0, 36.5, Era2C8Models.ROUTE_CHECKPOINTS,
                        Era2C8Models.ROUTE_VOYAGE_BOUNDS, 39, 72, 36),
                "C8 fixture without explicit Root confirmation rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new Era2C8SiteFixture(Era2C8TestSupport.WORLD, true,
                        Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                        "OTHER_ROLE", 36.5, 72.0, 36.5, Era2C8Models.ROUTE_CHECKPOINTS,
                        Era2C8Models.ROUTE_VOYAGE_BOUNDS, 39, 72, 36),
                "C8 fixture with non-signal-terminal NPC role rejected");
        List<C8Checkpoint> wrongCps = List.of(
                new C8Checkpoint(0, 113, 62, 44, 8),
                Era2C8Models.ROUTE_CHECKPOINTS.get(1), Era2C8Models.ROUTE_CHECKPOINTS.get(2),
                Era2C8Models.ROUTE_CHECKPOINTS.get(3), Era2C8Models.ROUTE_CHECKPOINTS.get(4));
        Era2C8SiteFixture wrongCheckpointFixture = new Era2C8SiteFixture(
                Era2C8TestSupport.WORLD, true,
                Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                36.5, 72.0, 36.5, wrongCps, Era2C8Models.ROUTE_VOYAGE_BOUNDS, 39, 72, 36);
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.compile(c8Source, fullSeason, Era2C8TestSupport.SEASON_ID,
                        wrongCheckpointFixture),
                "altered but well-formed fixture route rejected by catalog canonical comparison");
        Era2C8SiteFixture wrongGeneratorFixture = new Era2C8SiteFixture(
                Era2C8TestSupport.WORLD, true,
                Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                36.5, 72.0, 36.5, Era2C8Models.ROUTE_CHECKPOINTS, Era2C8Models.ROUTE_VOYAGE_BOUNDS,
                40, 72, 36);
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.compile(c8Source, fullSeason, Era2C8TestSupport.SEASON_ID,
                        wrongGeneratorFixture),
                "altered generator slot fixture rejected by catalog");
        Era2C8SiteFixture wrongBoundsFixture = new Era2C8SiteFixture(
                Era2C8TestSupport.WORLD, true,
                Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                36.5, 72.0, 36.5, Era2C8Models.ROUTE_CHECKPOINTS,
                new C8VoyageBounds(88, 168, 28, 132, 55, 73), 39, 72, 36);
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.compile(c8Source, fullSeason, Era2C8TestSupport.SEASON_ID,
                        wrongBoundsFixture),
                "altered voyage bounds fixture rejected by catalog");

        // Strict frozen decode rejects missing fields, wrong coordinates, source/reward tampering, unknown fields.
        Map<String, Object> missingField = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        List<Object> cpsMissing = (List<Object>) missingField.get("routeCheckpoints");
        @SuppressWarnings("unchecked")
        Map<String, Object> cp0Missing = (Map<String, Object>) cpsMissing.get(0);
        cp0Missing.remove("r");
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(missingField))),
                "frozen route checkpoint missing radius rejected by strict decode");
        Map<String, Object> wrongCoordinate = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> generatorSite = (Map<String, Object>)
                ((Map<String, Object>) wrongCoordinate.get("sites")).get(Era2C8Models.GENERATOR_SITE_ID);
        generatorSite.put("x", new FullSeasonJson.Num("40.0"));
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(wrongCoordinate))),
                "frozen generator site coordinate tamper rejected by strict decode");
        Map<String, Object> extraRoot = canonicalRoot(compiled);
        extraRoot.put("unexpected", Boolean.TRUE);
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(extraRoot))),
                "frozen C8 unknown root field rejected");
        Map<String, Object> tamperedArchive = canonicalRoot(compiled);
        String originalSource = (String) tamperedArchive.get("sourceChapterCanonicalJson");
        tamperedArchive.put("sourceChapterCanonicalJson",
                originalSource.replace(Era2C8Models.CHAPTER_TITLE, "被篡改的章节"));
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(tamperedArchive))),
                "tampered frozen C8 source chapter archive rejected");
        Map<String, Object> tamperedReward = canonicalRoot(compiled);
        @SuppressWarnings("unchecked")
        Map<String, Object> rewardArchive = (Map<String, Object>) tamperedReward.get("sourceRewardDefinition");
        rewardArchive.put("COOKED_BEEF", num(999));
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.decodeFrozenRules(refrozen(compiled, FullSeasonJson.canonicalize(tamperedReward))),
                "frozen C8 source reward archive inconsistent with source chapter rejected");
        FrozenChapterRules nonEmptyPool = refrozen(compiled, compiled.canonicalJson(), Map.of("OAK_BOAT", 1));
        expectThrows(IllegalStateException.class,
                () -> Era2C8Catalog.decodeFrozenRules(nonEmptyPool),
                "non-empty active C8 reward pool rejected by strict decode");
    }

    // ------------------------------------------------------------------ 2. opening gate & cold restart

    private static void testOpenGateAndColdRestart(
            Path dir, Path c8Source, Path c7Source, Path c6Content, Path fullSeason) throws Exception {
        Files.createDirectories(dir);
        CompiledC8 fresh = Era2C8TestSupport.compiledC8(c8Source, fullSeason);

        Path c6OnlyPath = dir.resolve("c6-complete-c7-missing.ledger");
        try (SeasonLedger c6Only = Era2C8TestSupport.completedC6Ledger(c6OnlyPath, fullSeason, c6Content)) {
            Era2C8OpenGate.Decision d = Era2C8OpenGate.tryOpen(c6Only, fresh.frozenRules(),
                    Era2C8TestSupport.validC8Proof());
            check(!d.allowed() && "C7_NOT_COMPLETED".equals(d.code()),
                    "C6-complete ledger without completed C7 cannot open C8");
            check(c6Only.frozenRules(8).isEmpty() && !c6Only.isChapterOpen(8),
                    "denied C8 open leaves ledger untouched");
        }

        Path ledgerPath = dir.resolve("c8-gate.ledger");
        String c7RulesHash;
        String c7ContentHash;
        String c7BindingHash;
        String c8RulesHash;
        try (SeasonLedger ledger = Era2C8TestSupport.completedC7Ledger(
                ledgerPath, fullSeason, c6Content, c7Source)) {
            FrozenChapterRules c7 = ledger.frozenRules(7).orElseThrow();
            c7RulesHash = c7.rulesHash();
            c7ContentHash = c7.contentBinding().contentHash();
            c7BindingHash = c7.contentBinding().combinedBindingHash();
            check(ledger.isChapterCompleted(7) && ledger.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6, 7))
                            && !ledger.isChapterOpen(8) && ledger.frozenRules(8).isEmpty(),
                    "completed C7 ledger has exactly tracked 1..7 and no C8 freeze");

            check(Era2C8OpenGate.evaluate(ledger, fresh.frozenRules(), Era2C8TestSupport.validC8Proof()).allowed(),
                    "pure gate allows valid era=1/C7-complete/native-difficulty proof");
            check("NOT_MAIN_THREAD".equals(Era2C8OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C8OpenGate.OpenProof(false, true, true, 1, 1, "")).code()),
                    "off-main-thread C8 open denied");
            check("C8_NOT_AUTHORIZED".equals(Era2C8OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C8OpenGate.OpenProof(true, false, true, 1, 1, "")).code()),
                    "missing explicit C8 QA authorization denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C8OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C8OpenGate.OpenProof(true, true, false, 1, 1, "")).code()),
                    "missing native difficulty proof denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C8OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C8OpenGate.OpenProof(true, true, true, 1, 0, "")).code()),
                    "effective difficulty mismatch denied");
            check("NATIVE_DIFFICULTY_UNVERIFIED".equals(Era2C8OpenGate.evaluate(ledger, fresh.frozenRules(),
                    new Era2C8OpenGate.OpenProof(true, true, true, 0, 1, "")).code()),
                    "stale proof era mismatch denied");
            check("INVALID_ARGUMENT".equals(Era2C8OpenGate.evaluate(ledger, fresh.frozenRules(), null).code()),
                    "null proof denied");

            Era2C8OpenGate.Decision unauth = Era2C8OpenGate.tryOpen(ledger, fresh.frozenRules(),
                    new Era2C8OpenGate.OpenProof(true, false, true, 1, 1, ""));
            check(!unauth.allowed() && "C8_NOT_AUTHORIZED".equals(unauth.code())
                            && ledger.frozenRules(8).isEmpty() && !ledger.isChapterOpen(8),
                    "unauthorized tryOpen denied without freezing C8");

            ledger.setPaused(true);
            check("LEDGER_BLOCKED".equals(Era2C8OpenGate.evaluate(ledger, fresh.frozenRules(),
                    Era2C8TestSupport.validC8Proof()).code()),
                    "paused ledger denies C8 open");
            ledger.setPaused(false);

            FrozenChapterRules wrongPoolRules = refrozen(fresh, fresh.canonicalJson(), Map.of("IRON_INGOT", 1));
            check("INVALID_C8_FROZEN_CONTENT".equals(
                            Era2C8OpenGate.evaluate(ledger, wrongPoolRules, Era2C8TestSupport.validC8Proof()).code()),
                    "tampered/non-empty C8 reward pool rejected by gate");
            FrozenChapterRules wrongSeasonRules = FrozenChapterRules.freezeWithContent(
                    "other_season", 1, 8, 1, List.of(7), fresh.frozenRules().goals(), Map.of(),
                    fresh.frozenRules().contentBinding().manifestVersion(), Era2C8Models.FORMAT_VERSION,
                    fresh.canonicalJson().getBytes(StandardCharsets.UTF_8));
            check("INVALID_C8_FROZEN_CONTENT".equals(
                            Era2C8OpenGate.evaluate(ledger, wrongSeasonRules, Era2C8TestSupport.validC8Proof()).code()),
                    "wrong-season frozen C8 rules rejected by gate");
            Map<String, Object> badCoordinate = canonicalRoot(fresh);
            @SuppressWarnings("unchecked")
            Map<String, Object> badTerminal = (Map<String, Object>)
                    ((Map<String, Object>) badCoordinate.get("sites")).get(Era2C8Models.TERMINAL_SITE_ID);
            badTerminal.put("x", new FullSeasonJson.Num("36.6"));
            FrozenChapterRules badCoordinateRules = refrozen(fresh, FullSeasonJson.canonicalize(badCoordinate));
            check("INVALID_C8_FROZEN_CONTENT".equals(
                            Era2C8OpenGate.evaluate(ledger, badCoordinateRules,
                                    Era2C8TestSupport.validC8Proof()).code()),
                    "tampered/wrong C8 terminal coordinate rejected by gate");
            check(ledger.frozenRules(8).isEmpty() && !ledger.isChapterOpen(8) && !ledger.isChapterCompleted(8),
                    "all denied evaluations leave C8 unopened/unfrozen");

            Era2C8OpenGate.Decision opened = Era2C8OpenGate.tryOpen(ledger, fresh.frozenRules(),
                    Era2C8TestSupport.validC8Proof());
            check(opened.allowed() && opened.opened() && "OPENED".equals(opened.code()),
                    "valid C8 open succeeds exactly once via real ledger atomic open");
            check(ledger.isChapterOpen(8) && ledger.currentActiveStage(8) == 1 && !ledger.isChapterCompleted(8),
                    "C8 is OPEN at stage 1 (not auto-completed) after opening");
            for (GoalSpec g : ledger.frozenRules(8).orElseThrow().goals()) {
                check(ledger.goalCount(8, g.goalId()) == 0, "C8 opening fabricates zero contribution: " + g.goalId());
            }
            check(ledger.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6, 7, 8)),
                    "tracked chapters become exactly 1..8");
            check(ledger.isChapterCompleted(7) && ledger.currentEra() == 1 && ledger.currentDifficulty() == 1
                            && ledger.eraTransitionState() == EraTransitionState.NONE,
                    "C8 open preserves completed C7 and confirmed era=1/difficulty=1");
            FrozenChapterRules c7After = ledger.frozenRules(7).orElseThrow();
            check(c7After.rulesHash().equals(c7RulesHash)
                            && c7After.contentBinding().contentHash().equals(c7ContentHash)
                            && c7After.contentBinding().combinedBindingHash().equals(c7BindingHash),
                    "C7 frozen rules/content binding remain byte-identical after C8 open");
            FrozenChapterRules c8Stored = ledger.frozenRules(8).orElseThrow();
            c8RulesHash = c8Stored.rulesHash();
            check(c8Stored.contentBinding().contentHash().equals(fresh.contentSignature())
                            && c8Stored.contentBinding().contentFormat().equals(Era2C8Models.FORMAT_VERSION),
                    "C8 frozen binding stores the exact compiled signature/format");
            check(!ledger.isChapterOpen(9) && !ledger.isChapterCompleted(9) && ledger.frozenRules(9).isEmpty(),
                    "C9 is not automatically or falsely opened by C8 opening");

            Era2C8OpenGate.Decision replay = Era2C8OpenGate.tryOpen(ledger, fresh.frozenRules(),
                    Era2C8TestSupport.validC8Proof());
            check(!replay.allowed() && "ALREADY_OPEN".equals(replay.code()),
                    "replayed C8 open denied and does not re-freeze");
            check(ledger.frozenRules(8).orElseThrow().rulesHash().equals(c8RulesHash),
                    "replay leaves C8 frozen rules hash unchanged");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, Era2C8TestSupport.SEASON_ID)) {
            check(reopened.currentEra() == 1 && reopened.currentDifficulty() == 1,
                    "cold restart preserves confirmed era=1 and difficulty=1");
            check(reopened.isChapterCompleted(7) && reopened.isChapterOpen(8) && !reopened.isChapterCompleted(8),
                    "cold restart preserves C7 completed and C8 open (not auto-completed)");
            check(reopened.eraTransitionState() == EraTransitionState.NONE,
                    "cold restart has no lingering era transition");
            check(reopened.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6, 7, 8)),
                    "cold restart preserves tracked chapters 1..8");
            FrozenChapterRules c7 = reopened.frozenRules(7).orElseThrow();
            check(c7.rulesHash().equals(c7RulesHash)
                            && c7.contentBinding().contentHash().equals(c7ContentHash)
                            && c7.contentBinding().combinedBindingHash().equals(c7BindingHash),
                    "cold restart preserves C7 frozen hashes/binding unchanged");
            FrozenChapterRules c8 = reopened.frozenRules(8).orElseThrow();
            check(c8.rulesHash().equals(c8RulesHash)
                            && c8.contentBinding().contentHash().equals(fresh.contentSignature())
                            && c8.contentBinding().contentFormat().equals(Era2C8Models.FORMAT_VERSION),
                    "cold restart preserves exact frozen C8 rules hash/content signature/format");
            Era2C8Content decoded = Era2C8Catalog.decodeFromLedger(reopened);
            check(decoded.equals(fresh.content()),
                    "cold restart strictly decodes identical C8 frozen content from ledger only");
            check("ALREADY_OPEN".equals(
                            Era2C8OpenGate.evaluate(reopened, fresh.frozenRules(),
                                    Era2C8TestSupport.validC8Proof()).code()),
                    "gate still refuses already-open C8 after restart");
            Era2C8OpenGate.Decision replay = Era2C8OpenGate.tryOpen(reopened, fresh.frozenRules(),
                    Era2C8TestSupport.validC8Proof());
            check(!replay.allowed() && "ALREADY_OPEN".equals(replay.code())
                            && reopened.frozenRules(8).orElseThrow().rulesHash().equals(c8RulesHash),
                    "cold-restart replay denied without changing C8 frozen hash");
            for (GoalSpec g : c8.goals()) {
                check(reopened.goalCount(8, g.goalId()) == 0, "cold restart C8 still zero contribution: " + g.goalId());
            }
            check(reopened.currentActiveStage(8) == 1, "cold restart C8 remains at active stage 1");
            check(!reopened.isChapterOpen(9) && !reopened.isChapterCompleted(9) && reopened.frozenRules(9).isEmpty(),
                    "cold restart leaves C9 unopened/unfrozen");
        }
    }
}
