package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1Models.*;
import static io.wasteland.progression.era1.Era1RuntimeSimulator.*;
import io.wasteland.progression.era1.Era1RuntimeSimulator.*;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Deterministic unit & SeasonLedger contract test suite for P3-B1 Era I (C1-C4) adapter candidate.
 * Zero Bukkit/Paper/network dependency. Synthetic events ONLY (never claims Paper runtime events tested).
 */
public final class Era1AdapterTestSuite {
    private static int passed = 0;
    private static int failed = 0;

    private static final UUID P1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID P2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID P3 = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID P4 = UUID.fromString("00000000-0000-0000-0000-000000000004");

    private static Path contentJsonPath;

    public static void main(String[] args) throws Exception {
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("era1-adapter-test");
        contentJsonPath = args.length > 1 ? Path.of(args[1]) : Path.of(Era1Catalog.DEFAULT_CONTENT_JSON);
        Path summaryOut = args.length > 2 ? Path.of(args[2]) : null;
        Files.createDirectories(tmpDir);

        testProductionCandidateBlocksActivation();
        testTestOnlySyntheticCompilesAll4Chapters();
        testExactGoalCountsAndDraftFixes();
        testContentSignatureSensitivity();
        testRejectSyntheticInProductionMode();
        testRejectUnauthorizedSeSandSite();
        testRejectBadWeightsStagesDuplicatesAndRewards();
        testMatureCropBlockVsItemDistinction();
        testFacilityVerifyAtomicReadOnly();
        testMultiNodeReconUniqueAndNoShortcut();
        testAsyncSlimefunOwnerOnlyNoFabrication();
        testCombatKillFiltersAndAutomatedDeaths();
        testMedicalEffectiveUseBeforeAfter();
        testC3MixedRescueOneOfTracker();
        testRewardTierExclusivityAndEraTop3();
        testRealSeasonLedgerC1AndC2AndC4Contract(tmpDir);
        testStrictJsonDataDrivenLoader(tmpDir);

        if (summaryOut != null) {
            CompiledEra1Bundle prod = Era1Compiler.compile(loadProd());
            Files.writeString(summaryOut, Era1Compiler.exportSummaryJson(prod));
            check(Files.exists(summaryOut) && Files.size(summaryOut) > 100, "exported candidate-era1-manifest.json");
        }

        System.out.println("ERA1_ADAPTER_TEST_SUMMARY PASS=" + passed + " FAIL=" + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static Era1Manifest loadProd() {
        return Era1Catalog.loadProductionCandidateManifest(contentJsonPath);
    }

    private static void check(boolean cond, String label) {
        if (cond) {
            passed++;
        } else {
            failed++;
            System.err.println("FAIL: " + label);
        }
    }

    private static void testProductionCandidateBlocksActivation() {
        Era1Manifest prod = loadProd();
        CompiledEra1Bundle bundle = Era1Compiler.compile(prod);
        ValidationReport rep = bundle.report();

        check(!rep.activationAllowed(), "prod candidate must NOT allow activation");
        check(bundle.chapters().size() == 4, "prod candidate compiles structural rules for all 4 chapters");
        check(rep.blockers().size() == 7, "prod reports exact 7 real site blockers (got " + rep.blockers().size() + ")");
        check(rep.hasBlockerCode("UNAUTHORIZED_SITE_REF"), "prod reports UNAUTHORIZED_SITE_REF for preliminary W1/S1 candidates");
        check(!rep.hasBlockerCode("UNRESOLVED_SITE_REF"), "prod has zero remaining TBD_FIELD_SURVEY sites");
        check(!rep.hasBlockerCode("MISSING_FACILITY_COMPONENTS"), "c4_verify_relay_facility has proposed components (still gated by UNAUTHORIZED_SITE_REF)");
        check(!rep.hasBlockerCode("STRICT_LEDGER_HYBRID_BLOCKER"), "C3 hybrid_rescue blocker solved by 15 SeasonLedger integration");
        check(!rep.hasBlockerCode("SYNTHETIC_SITE_IN_PRODUCTION"), "prod has zero synthetic TEST_ONLY sites");
        check(!rep.hasBlockerCode("WEIGHT_SUM_NOT_100"), "prod all 4 chapters sum to 100");
        check(!rep.hasBlockerCode("DUPLICATE_GOAL_ID"), "prod zero duplicate goal IDs");
        check(!rep.hasBlockerCode("UNKNOWN_MATERIAL"), "prod all materials known");
        check(!rep.hasBlockerCode("UNKNOWN_REWARD_KEY"), "prod all reward keys known");
        check(prod.siteRegistry().values().stream().allMatch(s -> "wasteland".equals(s.worldName())),
                "all real production sites use worldName='wasteland' (not draft 'world')");
        check(prod.siteRegistry().get("candidate_w1_west_hub").status() == SiteStatus.CANDIDATE_NOT_AUTHORIZED,
                "W1 west hub remains CANDIDATE_NOT_AUTHORIZED");
        check(prod.siteRegistry().get("candidate_s1_se_relay").status() == SiteStatus.CANDIDATE_NOT_AUTHORIZED,
                "S1 SE relay remains CANDIDATE_NOT_AUTHORIZED");
        check(prod.chapters().stream().flatMap(c -> c.goals().stream())
                .noneMatch(g -> g.siteRefs().contains("candidate_se_sand")),
                "old draft candidate_se_sand (184,65,168) remains unreferenced");
    }

    private static void testTestOnlySyntheticCompilesAll4Chapters() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        CompiledEra1Bundle bundle = Era1Compiler.compile(syn);

        check(bundle.report().blockers().isEmpty(), "TEST_ONLY synthetic has ZERO blockers (got: " + bundle.report().blockers() + ")");
        check(!bundle.report().activationAllowed(), "TEST_ONLY synthetic never sets production activationAllowed=true");
        check(bundle.report().warnings().isEmpty(), "TEST_ONLY synthetic has zero warnings after C3 hybrid_rescue integration");

        for (int ch = 1; ch <= 4; ch++) {
            FrozenChapterRules fr = bundle.frozenRulesFor(ch);
            check(fr.chapterId() == ch, "chapterId==" + ch);
            check(fr.era() == 0, "chapter " + ch + " era==0");
            List<Integer> expPre = ch == 1 ? List.of() : List.of(ch - 1);
            check(fr.prerequisites().equals(expPre), "chapter " + ch + " prereqs==" + expPre);
            int wSum = fr.goals().stream().filter(GoalSpec::mandatory).mapToInt(GoalSpec::weightPct).sum();
            check(wSum == 100, "chapter " + ch + " mandatory weight sum==100");
            boolean optZero = fr.goals().stream().filter(g -> !g.mandatory()).allMatch(g -> g.weightPct() == 0);
            check(optZero, "chapter " + ch + " all optional goals have weight==0");
        }
    }

    private static void testExactGoalCountsAndDraftFixes() {
        Era1Manifest prod = loadProd();
        int totalTopLevel = prod.chapters().stream().mapToInt(c -> c.goals().size()).sum();
        int totalSubTracks = prod.chapters().stream()
                .flatMap(c -> c.goals().stream())
                .mapToInt(g -> g.oneOfTracks().size()).sum();
        check(totalTopLevel == 53, "exact 53 top-level goal IDs matching draft (got " + totalTopLevel + ")");
        check(totalSubTracks == 2, "exact 2 C3 one-of child tracks (got " + totalSubTracks + ")");

        // Fix 1: C3 optional variant sample target fixed to 1
        GoalMetadata c3Opt = findGoal(prod, 3, "c3_opt_variant_sample");
        check(c3Opt.target() == 1 && !c3Opt.mandatory() && c3Opt.weightPct() == 0,
                "C3 optional variant sample target fixed to 1");

        // Fix 2: C4 optional zero core damage attached to stage 3 defense
        GoalMetadata c4Opt = findGoal(prod, 4, "c4_opt_zero_core_damage");
        check(c4Opt.stageIndex() == 3 && !c4Opt.mandatory() && c4Opt.weightPct() == 0,
                "C4 optional zero_core_damage attached to stage 3");

        // Survey-2 bindings: C3 recon uses known east camp landmark; C4 relay has proposed components on S1 candidate
        GoalMetadata c3Recon = findGoal(prod, 3, "c3_triage_recon");
        check(c3Recon.siteRefs().equals(List.of("landmark_p1_east_camp_b")),
                "C3 recon bound to read-only east camp landmark");
        GoalMetadata c4Fac = findGoal(prod, 4, "c4_verify_relay_facility");
        check(c4Fac.facilityComponents().equals(Map.of(
                "COPPER_BLOCK", 1, "REDSTONE_LAMP", 1, "LIGHTNING_ROD", 1, "LEVER", 1)),
                "C4 facility lists proposed survey-2 relay components (not claimed existing)");
        check(c4Fac.siteRefs().equals(List.of("candidate_s1_se_relay")),
                "C4 facility remains gated on CANDIDATE_NOT_AUTHORIZED S1 site");
        GoalMetadata c4Def = findGoal(prod, 4, "c4_defense_hold");
        check(c4Def.siteRefs().equals(List.of("candidate_s1_se_relay")),
                "C4 defense remains gated on CANDIDATE_NOT_AUTHORIZED S1 site");

        // P1 isolation
        ChapterDefinition c4 = prod.chapters().get(3);
        check(!c4.modifiesP1OldSignalStationState() && !c4.grantsP1DailySuppliesEarly(),
                "C4 isolated from P1 old_signal_station restore and early daily supplies");
    }

    private static void testContentSignatureSensitivity() {
        Era1Manifest base = Era1Catalog.buildTestOnlySyntheticManifest();
        CompiledEra1Bundle bBase = Era1Compiler.compile(base);

        // Mutate a single material (TORCH -> COAL) keeping core GoalSpec numbers identical!
        ChapterDefinition c1 = base.chapters().get(0);
        List<GoalMetadata> modGoals = new ArrayList<>(c1.goals());
        GoalMetadata origTorch = modGoals.stream().filter(g -> g.goalId().equals("c1_deliver_torches")).findFirst().orElseThrow();
        GoalMetadata changedMat = new GoalMetadata(
                origTorch.goalId(), origTorch.stageIndex(), origTorch.mandatory(),
                origTorch.operationKind(), origTorch.target(), origTorch.weightPct(),
                origTorch.parentDisplayGroup(), "COAL", origTorch.blockMaterial(),
                origTorch.facilityComponents(), origTorch.siteRefs(), origTorch.slimefunMachineId(),
                origTorch.leaseServiceRef(), origTorch.mobTagPdc(), origTorch.milestoneEffect(),
                origTorch.modifiesP1OldSignalStationState(), origTorch.bonusCondition(),
                origTorch.filters(), origTorch.oneOfTracks(), origTorch.ledgerBlockerNote());
        modGoals.set(modGoals.indexOf(origTorch), changedMat);
        ChapterDefinition c1Changed = new ChapterDefinition(
                c1.chapterId(), c1.chapterCode(), c1.era(), c1.title(), c1.prerequisites(),
                c1.stageIds(), modGoals, c1.rewardDefinition(),
                c1.modifiesP1OldSignalStationState(), c1.grantsP1DailySuppliesEarly());
        Era1Manifest modifiedMat = new Era1Manifest(base.seasonId(), base.schemaVersion(), base.manifestVersion(),
                base.mode(), base.siteRegistry(), List.of(c1Changed, base.chapters().get(1), base.chapters().get(2), base.chapters().get(3)));
        CompiledEra1Bundle bModMat = Era1Compiler.compile(modifiedMat);

        check(bBase.frozenRulesFor(1).rulesHash().equals(bModMat.frozenRulesFor(1).rulesHash()),
                "core FrozenChapterRules.rulesHash is blind to material change (proving need for contentSignature)");
        check(!bBase.contentSignatureFor(1).equals(bModMat.contentSignatureFor(1)),
                "contentSignature detects material change");
        check(!bBase.combinedBindingHashFor(1).equals(bModMat.combinedBindingHashFor(1)),
                "combinedBindingHash detects material change");

        // Mutate a coordinate without changing goal IDs or weights
        Map<String, SiteRef> modSites = new TreeMap<>(base.siteRegistry());
        SiteRef oldFence = modSites.get("TEST_ONLY_C1_FENCE_ZONE");
        modSites.put(oldFence.refId(), new SiteRef(oldFence.refId(), oldFence.displayName(),
                oldFence.status(), oldFence.worldName(), 9999.0, 70.0, 9999.0));
        Era1Manifest modifiedCoord = new Era1Manifest(base.seasonId(), base.schemaVersion(), base.manifestVersion(),
                base.mode(), modSites, base.chapters());
        CompiledEra1Bundle bModCoord = Era1Compiler.compile(modifiedCoord);
        check(!bBase.contentSignatureFor(1).equals(bModCoord.contentSignatureFor(1)),
                "contentSignature detects coordinate change");
    }

    private static void testRejectSyntheticInProductionMode() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        Era1Manifest smuggled = new Era1Manifest(
                "prod_smuggle_test", syn.schemaVersion(), syn.manifestVersion(),
                CompileMode.PRODUCTION_CANDIDATE, syn.siteRegistry(), syn.chapters());
        CompiledEra1Bundle b = Era1Compiler.compile(smuggled);
        check(!b.report().activationAllowed(), "synthetic sites in PRODUCTION_CANDIDATE must block activation");
        check(b.report().hasBlockerCode("SYNTHETIC_SITE_IN_PRODUCTION"),
                "compiler flags SYNTHETIC_SITE_IN_PRODUCTION");
    }

    private static void testRejectUnauthorizedSeSandSite() {
        Era1Manifest prod = loadProd();
        ChapterDefinition c1 = prod.chapters().get(0);
        List<GoalMetadata> goals = new ArrayList<>(c1.goals());
        GoalMetadata fence = findGoal(prod, 1, "c1_place_fences");
        goals.set(goals.indexOf(fence), new GoalMetadata(
                fence.goalId(), fence.stageIndex(), fence.mandatory(), fence.operationKind(),
                fence.target(), fence.weightPct(), fence.parentDisplayGroup(), fence.itemMaterial(),
                fence.blockMaterial(), fence.facilityComponents(), List.of("candidate_se_sand"),
                fence.slimefunMachineId(), fence.leaseServiceRef(), fence.mobTagPdc(),
                fence.milestoneEffect(), fence.modifiesP1OldSignalStationState(), fence.bonusCondition(),
                fence.filters(), fence.oneOfTracks(), fence.ledgerBlockerNote()));
        ChapterDefinition c1Bad = new ChapterDefinition(c1.chapterId(), c1.chapterCode(), c1.era(), c1.title(),
                c1.prerequisites(), c1.stageIds(), goals, c1.rewardDefinition(), false, false);
        CompiledEra1Bundle b = Era1Compiler.compile(new Era1Manifest(
                prod.seasonId(), prod.schemaVersion(), prod.manifestVersion(),
                CompileMode.PRODUCTION_CANDIDATE, prod.siteRegistry(),
                List.of(c1Bad, prod.chapters().get(1), prod.chapters().get(2), prod.chapters().get(3))));
        check(b.report().hasBlockerCode("UNAUTHORIZED_SITE_REF"),
                "unauthorized candidate_se_sand (184,65,168) rejected");
    }

    private static void testRejectBadWeightsStagesDuplicatesAndRewards() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        ChapterDefinition c1 = syn.chapters().get(0);
        List<GoalMetadata> goals = new ArrayList<>(c1.goals());
        GoalMetadata opt = findGoal(syn, 1, "c1_opt_east_camp_visit");
        // Make optional weight non-zero + duplicate goal ID
        goals.set(goals.indexOf(opt), new GoalMetadata(
                "c1_npc_brief", opt.stageIndex(), false, opt.operationKind(), opt.target(), 5,
                null, null, null, Map.of(), opt.siteRefs(), null, null, null, null, null, null,
                opt.filters(), List.of(), null));
        // Add unknown reward key to sharedPool
        ChapterRewardDefinition badRw = new ChapterRewardDefinition(
                Map.of("IRON_INGOT", 10, "UNKNOWN_MAGIC_CRYSTAL", 1),
                c1.rewardDefinition().tier10Choices(),
                c1.rewardDefinition().tier35Choices(),
                c1.rewardDefinition().guaranteedMementoId(),
                c1.rewardDefinition().guaranteedMementoLabel(),
                null, true, true, true);
        ChapterDefinition c1Bad = new ChapterDefinition(c1.chapterId(), c1.chapterCode(), c1.era(), c1.title(),
                c1.prerequisites(), c1.stageIds(), goals, badRw, false, false);
        CompiledEra1Bundle b = Era1Compiler.compile(new Era1Manifest(
                syn.seasonId(), syn.schemaVersion(), syn.manifestVersion(),
                CompileMode.TEST_ONLY_SYNTHETIC, syn.siteRegistry(),
                List.of(c1Bad, syn.chapters().get(1), syn.chapters().get(2), syn.chapters().get(3))));
        check(b.report().hasBlockerCode("DUPLICATE_GOAL_ID"), "rejects duplicate goal ID");
        check(b.report().hasBlockerCode("INVALID_OPTIONAL_WEIGHT"), "rejects non-zero optional weight");
        check(b.report().hasBlockerCode("UNKNOWN_REWARD_KEY"), "rejects unknown reward key");

        // C4 optional misattached to stage 1 must fail
        ChapterDefinition c4 = syn.chapters().get(3);
        List<GoalMetadata> c4Goals = new ArrayList<>(c4.goals());
        GoalMetadata c4Opt = findGoal(syn, 4, "c4_opt_zero_core_damage");
        c4Goals.set(c4Goals.indexOf(c4Opt), new GoalMetadata(
                c4Opt.goalId(), 1, false, c4Opt.operationKind(), c4Opt.target(), 0,
                null, null, null, Map.of(), List.of(), null, null, null, null, null,
                c4Opt.bonusCondition(), c4Opt.filters(), List.of(), null));
        ChapterDefinition c4Bad = new ChapterDefinition(c4.chapterId(), c4.chapterCode(), c4.era(), c4.title(),
                c4.prerequisites(), c4.stageIds(), c4Goals, c4.rewardDefinition(), false, false);
        CompiledEra1Bundle b2 = Era1Compiler.compile(new Era1Manifest(
                syn.seasonId(), syn.schemaVersion(), syn.manifestVersion(),
                CompileMode.TEST_ONLY_SYNTHETIC, syn.siteRegistry(),
                List.of(syn.chapters().get(0), syn.chapters().get(1), syn.chapters().get(2), c4Bad)));
        check(b2.report().hasBlockerCode("MISATTACHED_DEFENSE_OPTIONAL"),
                "rejects c4_opt_zero_core_damage attached to stage 1");
    }

    private static void testMatureCropBlockVsItemDistinction() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        GoalMetadata potato = findGoal(syn, 2, "c2_harvest_root_crops_potatoes");
        check("POTATOES".equals(potato.blockMaterial()) && "POTATO".equals(potato.itemMaterial()),
                "potato crop distinguishes block POTATOES vs item POTATO");
        check(acceptsMatureCrop(potato, new SyntheticCropHarvestEvent("ev1", P1, "POTATOES", 7, 7, true)),
                "accepts mature POTATOES block broken by player");
        check(!acceptsMatureCrop(potato, new SyntheticCropHarvestEvent("ev2", P1, "POTATOES", 5, 7, true)),
                "rejects immature crop");
        check(!acceptsMatureCrop(potato, new SyntheticCropHarvestEvent("ev3", P1, "POTATO", 7, 7, true)),
                "rejects item material mistaken for block material");
        check(!acceptsMatureCrop(potato, new SyntheticCropHarvestEvent("ev4", P1, "POTATOES", 7, 7, false)),
                "rejects non-player break");
    }

    private static void testFacilityVerifyAtomicReadOnly() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        GoalMetadata shelter = findGoal(syn, 1, "c1_verify_shelter");
        check(!verifyFacilityAtomicReadOnly(shelter, Map.of("CRAFTING_TABLE", 1, "FURNACE", 1, "CHEST", 1, "WHITE_BED", 1)),
                "facility verify rejects missing chest (1 < 2)");
        check(verifyFacilityAtomicReadOnly(shelter, Map.of("CRAFTING_TABLE", 1, "FURNACE", 1, "CHEST", 2, "WHITE_BED", 1)),
                "facility verify passes atomically when all components present");
    }

    private static void testMultiNodeReconUniqueAndNoShortcut() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        GoalMetadata recon = findGoal(syn, 4, "c4_recon_nodes");
        UniqueNodeVisitTracker tracker = new UniqueNodeVisitTracker(recon);
        check(tracker.accept(new SyntheticNodeVisitEvent("r1", P1, "landmark_p1_dock_barrel", true, false)) == 1,
                "first node direct interaction accepted");
        check(tracker.accept(new SyntheticNodeVisitEvent("r2", P1, "landmark_p1_dock_barrel", true, false)) == 0,
                "repeat same node rejected");
        check(tracker.accept(new SyntheticNodeVisitEvent("r3", P1, "landmark_p1_east_camp_a", false, false)) == 0,
                "teleport/non-interaction rejected");
        check(tracker.accept(new SyntheticNodeVisitEvent("r4", P1, "landmark_p1_east_camp_a", true, true)) == 0,
                "coord coupon shortcut rejected");
        check(tracker.accept(new SyntheticNodeVisitEvent("r5", P1, "landmark_p1_east_camp_a", true, false)) == 1,
                "second unique node accepted");
        check(tracker.accept(new SyntheticNodeVisitEvent("r6", P1, "landmark_p1_east_camp_b", true, false)) == 1,
                "third unique node accepted");
        check(tracker.count() == 3, "all 3 unique recon nodes counted");
    }

    private static void testAsyncSlimefunOwnerOnlyNoFabrication() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        GoalMetadata furnace = findGoal(syn, 4, "c4_team_furnace_order");
        AsyncMachineSnapshot snap = new AsyncMachineSnapshot(
                "TEST_ONLY_world", 1050, 70, 1050, "ELECTRIC_FURNACE", "IRON_INGOT", 1, 123456L);
        check(resolveAsyncTeamOrder(snap, furnace, Map.of(), 4, "sf1").isEmpty(),
                "unregistered machine refuses credit (no owner fabrication)");
        Optional<EventCredit> ok = resolveAsyncTeamOrder(
                snap, furnace, Map.of("TEST_ONLY_world:1050:70:1050", P1), 4, "sf2");
        check(ok.isPresent() && ok.get().player().equals(P1) && ok.get().amount() == 1,
                "registered facility credits owner/team order via main-thread handoff");
    }

    private static void testCombatKillFiltersAndAutomatedDeaths() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        GoalFilters f = findGoal(syn, 1, "c1_patrol_clear").filters();
        check(acceptsCombatKill(f, new SyntheticCombatKillEvent("k1", P1, "FROST", true, false, false, "ENTITY_ATTACK", 1.0)),
                "normal melee kill accepted");
        check(!acceptsCombatKill(f, new SyntheticCombatKillEvent("k2", P1, "FROST", true, false, false, "FALL", 1.0)),
                "fall death rejected even with player damage");
        check(!acceptsCombatKill(f, new SyntheticCombatKillEvent("k3", P1, "FROST", true, false, true, "ENTITY_ATTACK", 1.0)),
                "defense event mob rejected");
        check(!acceptsCombatKill(f, new SyntheticCombatKillEvent("k4", P1, "FROST", true, false, false, "ENTITY_ATTACK", 0.2)),
                "low player damage ratio rejected");
    }

    private static void testMedicalEffectiveUseBeforeAfter() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        GoalFilters med = findGoal(syn, 3, "c3_rescue_group").oneOfTracks().get(0).filters();
        // Uninfected antibiotic not consumed -> false
        check(!acceptsEffectiveMedicalUse(med, new SyntheticMedicalUseEvent("m0", P1, P1, "antibiotics", 1, 1, false, false, 0, 0)),
                "uninfected antibiotic rejected");
        // Infected bandage consumed (remains infected) -> true
        check(acceptsEffectiveMedicalUse(med, new SyntheticMedicalUseEvent("m1", P1, P2, "bandage", 2, 1, true, true, 120, 119)),
                "infected bandage consumed accepted");
        // Infected antidote cures -> true
        check(acceptsEffectiveMedicalUse(med, new SyntheticMedicalUseEvent("m2", P1, P2, "z_antidote", 1, 0, true, false, 100, 0)),
                "infected z_antidote cure accepted");
        // Full-health uninfected bandage spam -> false
        check(!acceptsEffectiveMedicalUse(med, new SyntheticMedicalUseEvent("m3", P1, P1, "bandage", 2, 1, false, false, 0, 0)),
                "uninfected bandage self-spam rejected");
    }

    private static void testC3MixedRescueOneOfTracker() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        GoalMetadata group = findGoal(syn, 3, "c3_rescue_group");
        C3MixedRescueTracker tracker = new C3MixedRescueTracker(group);

        // 1 medical (16) + duplicate event rejected + 10 kills (30) + 11th kill capped to +2 = 48
        check(tracker.recordMedical(new SyntheticMedicalUseEvent("c3-med-1", P1, P2, "z_antidote", 1, 0, true, false, 90, 0)) == 16,
                "C3 medical event grants 16 normalized credit");
        check(tracker.recordMedical(new SyntheticMedicalUseEvent("c3-med-1", P1, P2, "z_antidote", 1, 0, true, false, 90, 0)) == 0,
                "C3 duplicate rawEventId rejected");
        for (int i = 1; i <= 10; i++) {
            int got = tracker.recordKill(new SyntheticCombatKillEvent("c3-kill-" + i, P2, "NORMAL", true, false, false, "ENTITY_ATTACK", 1.0));
            check(got == 3, "C3 kill " + i + " grants 3 normalized credit");
        }
        check(tracker.totalNormalized() == 46, "16 + 30 = 46 before cap");
        // Duplicate kill event rejected
        check(tracker.recordKill(new SyntheticCombatKillEvent("c3-kill-1", P2, "NORMAL", true, false, false, "ENTITY_ATTACK", 1.0)) == 0,
                "C3 duplicate kill rawEventId rejected");
        // 11th kill capped at remaining 2 (total 48)
        check(tracker.recordKill(new SyntheticCombatKillEvent("c3-kill-11", P3, "NORMAL", true, false, false, "ENTITY_ATTACK", 1.0)) == 2,
                "C3 11th kill capped at remaining 2 -> 48");
        check(tracker.isComplete(), "C3 group completes at exactly 48");
        // Overflow rejected
        check(tracker.recordKill(new SyntheticCombatKillEvent("c3-kill-12", P4, "NORMAL", true, false, false, "ENTITY_ATTACK", 1.0)) == 0,
                "C3 rejects overflow after 48");
        double totalWeight = tracker.weightPointsFor(P1) + tracker.weightPointsFor(P2) + tracker.weightPointsFor(P3);
        check(Math.abs(totalWeight - 40.0) < 1e-9, "C3 mandatory group weight sums to exactly 40.0");
    }

    private static void testRewardTierExclusivityAndEraTop3() {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        ChapterRewardDefinition c1Rw = syn.chapters().get(0).rewardDefinition();
        check(selectExclusiveTierChoice(c1Rw, 9.9, "c1_t10_tpa").isEmpty(), "score <10 gets no choice");
        check(selectExclusiveTierChoice(c1Rw, 10.0, "c1_t10_tpa").isPresent(), "score 10 picks tier10");
        check(selectExclusiveTierChoice(c1Rw, 35.0, "c1_t10_tpa").isEmpty(),
                "score >=35 cannot stack lower tier10 choice");
        check(selectExclusiveTierChoice(c1Rw, 35.0, "c1_t35_tpa").isPresent(),
                "score >=35 picks tier35 choice (2 TPA coupons)");

        EraRankCoordCouponPolicy rankPolicy = syn.chapters().get(3).rewardDefinition().eraRankCoordCouponPolicy();
        check(rankPolicy.maxTotal() == 5 && !rankPolicy.fillEmptyRanks(), "Era I top-3 policy 3/1/1 no fill");
        Map<UUID, Integer> twoPlayers = computeEraTop3CoordCoupons(rankPolicy, List.of(
                Map.entry(P1, 180.0), Map.entry(P2, 120.0)));
        check(twoPlayers.equals(Map.of(P1, 3, P2, 1)), "2 players receive 3/1 only (no empty rank fill)");
        Map<UUID, Integer> fourPlayers = computeEraTop3CoordCoupons(rankPolicy, List.of(
                Map.entry(P1, 150.0), Map.entry(P2, 120.0), Map.entry(P3, 90.0), Map.entry(P4, 40.0)));
        check(fourPlayers.equals(Map.of(P1, 3, P2, 1, P3, 1)), "4 players: top 3 receive 3/1/1, 4th gets 0");
    }

    private static void testRealSeasonLedgerC1AndC2AndC4Contract(Path tmpDir) throws Exception {
        Era1Manifest syn = Era1Catalog.buildTestOnlySyntheticManifest();
        CompiledEra1Bundle bundle = Era1Compiler.compile(syn);
        Path ledgerPath = tmpDir.resolve("era1-contract.ledger");

        // Create real SeasonLedger with compiled C1 FrozenChapterRules
        try (SeasonLedger ledger = SeasonLedger.createNew(ledgerPath, syn.seasonId(), bundle.frozenRulesFor(1))) {
            check(ledger.isChapterOpen(1), "real SeasonLedger opens compiled C1");
            check(ledger.currentActiveStage(1) == 1, "C1 starts at stage 1");

            // Complete Stage 1
            check(ledger.creditObservation(1, "c1_npc_brief", P1, "ev-c1-brief-1", 1) == 1, "C1 stage1 NPC brief");
            // Duplicate event rejected globally
            check(ledger.creditObservation(1, "c1_npc_brief", P1, "ev-c1-brief-1", 1) == 0, "C1 duplicate event rejected");
            check(ledger.currentActiveStage(1) == 2, "C1 advances to stage 2");

            // Side-effect DELIVER goal MUST reject creditObservation
            boolean rejectedCreditBatch = false;
            try {
                ledger.creditObservation(1, "c1_deliver_torches", P1, "ev-bad-batch", 24);
            } catch (IllegalArgumentException expected) {
                rejectedCreditBatch = true;
            }
            check(rejectedCreditBatch, "strict SeasonLedger rejects DELIVER via creditBatch");

            // Complete Stage 2 via proper two-phase donation tx for DELIVER and observation for facility/place
            check(ledger.creditObservation(1, "c1_verify_shelter", P1, "ev-c1-fac", 1) == 1, "C1 facility verify");
            doDonate(ledger, "tx-c1-torch", 1, "c1_deliver_torches", P1, 24);
            check(ledger.creditObservation(1, "c1_place_fences", P1, "ev-c1-fence", 12) == 12, "C1 place fences");
            doDonate(ledger, "tx-c1-oak", 1, "c1_deliver_supplies_oak_planks", P2, 32);
            doDonate(ledger, "tx-c1-coal", 1, "c1_deliver_supplies_coal", P2, 16);
            doDonate(ledger, "tx-c1-bread", 1, "c1_deliver_supplies_bread", P2, 12);
            check(ledger.currentActiveStage(1) == 3, "C1 advances to stage 3");

            // Complete Stage 3 -> atomic chapter completion + reward settlement
            check(ledger.creditObservation(1, "c1_patrol_clear", P1, "ev-c1-kill", 12) == 12, "C1 patrol kill");
            check(ledger.creditObservation(1, "c1_npc_debrief", P2, "ev-c1-debrief", 1) == 1, "C1 debrief");
            check(ledger.isChapterCompleted(1), "C1 COMPLETED atomically in real SeasonLedger");
            check(ledger.receiptStatus(1, P1) == ReceiptStatus.AVAILABLE, "P1 receipt AVAILABLE");
            check(ledger.receiptStatus(1, P2) == ReceiptStatus.AVAILABLE, "P2 receipt AVAILABLE");

            // Open C2 sequentially
            ledger.openChapter(bundle.frozenRulesFor(2));
            check(ledger.isChapterOpen(2), "C2 opens after C1 completed");
        }

        // Cold restart integrity check
        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, syn.seasonId())) {
            check(reopened.isChapterCompleted(1), "cold restart preserves C1 COMPLETED");
            check(reopened.isChapterOpen(2), "cold restart preserves C2 OPEN");
            check(reopened.currentActiveStage(2) == 1, "cold restart preserves C2 stage 1");
        }
    }

    private static void doDonate(SeasonLedger ledger, String txId, int ch, String goalId, UUID p, int amt) {
        Optional<PendingDonationTx> res = ledger.reserveDonationTx(txId, ch, goalId, p, amt);
        check(res.isPresent() && res.get().amount() == amt, "reserveDonationTx " + txId);
        check(ledger.resolveDonationTx(txId, true), "resolveDonationTx " + txId);
    }

    private static void testStrictJsonDataDrivenLoader(Path tmpDir) throws Exception {
        String rawJson = Files.readString(contentJsonPath, java.nio.charset.StandardCharsets.UTF_8);
        Era1Manifest base = Era1JsonLoader.loadProductionCandidate(contentJsonPath);
        CompiledEra1Bundle bBase = Era1Compiler.compile(base);

        // 1. Round-trip determinism
        String reExported = Era1JsonLoader.toPrettyJson(base);
        Era1Manifest roundTripped = Era1JsonLoader.parseJsonString(reExported, "roundtrip");
        CompiledEra1Bundle bRt = Era1Compiler.compile(roundTripped);
        for (int ch = 1; ch <= 4; ch++) {
            check(bBase.contentSignatureFor(ch).equals(bRt.contentSignatureFor(ch)),
                    "JSON round-trip preserves contentSignature ch" + ch);
            check(bBase.combinedBindingHashFor(ch).equals(bRt.combinedBindingHashFor(ch)),
                    "JSON round-trip preserves combinedBindingHash ch" + ch);
        }

        // 2. Editing JSON data directly changes compiler contentSignature & combinedBindingHash
        String editedJson = rawJson.replace("\"itemMaterial\": \"TORCH\"", "\"itemMaterial\": \"COAL\"");
        check(!rawJson.equals(editedJson), "edited JSON actually mutated material");
        Path editedPath = tmpDir.resolve("era1-edited.json");
        Files.writeString(editedPath, editedJson, java.nio.charset.StandardCharsets.UTF_8);
        CompiledEra1Bundle bEdited = Era1Compiler.compile(Era1JsonLoader.loadProductionCandidate(editedPath));
        check(!bBase.contentSignatureFor(1).equals(bEdited.contentSignatureFor(1)),
                "JSON material edit changes contentSignature");
        check(!bBase.combinedBindingHashFor(1).equals(bEdited.combinedBindingHashFor(1)),
                "JSON material edit changes combinedBindingHash");

        // 3. Unknown field rejected (no silent ignoring)
        String unknownField = rawJson.replaceFirst("\\{", "{\"unexpectedExtra\": 123, ");
        checkJsonRejected(() -> Era1JsonLoader.parseJsonString(unknownField, "unknown-root"),
                "rejects unknown root JSON field");
        String unknownGoalField = rawJson.replace("\"goalId\": \"c1_npc_brief\",",
                "\"goalId\": \"c1_npc_brief\", \"hackField\": true,");
        checkJsonRejected(() -> Era1JsonLoader.parseJsonString(unknownGoalField, "unknown-goal"),
                "rejects unknown goal JSON field");

        // 4. Duplicate JSON key rejected
        String dupKey = rawJson.replace("\"schemaVersion\": 1,", "\"schemaVersion\": 1, \"schemaVersion\": 2,");
        checkJsonRejected(() -> Era1JsonLoader.parseJsonString(dupKey, "dup-key"),
                "rejects duplicate JSON key");

        // 5. Missing required field rejected
        String missingField = rawJson.replace("\"manifestVersion\": \"p3-b1-rev2-survey2\",", "");
        checkJsonRejected(() -> Era1JsonLoader.parseJsonString(missingField, "missing-field"),
                "rejects missing required JSON field");

        // 6. Invalid enum / seasonId rejected
        String badEnum = rawJson.replace("\"operationKind\": \"NPC_INTERACT\"", "\"operationKind\": \"FAKE_OP\"");
        checkJsonRejected(() -> Era1JsonLoader.parseJsonString(badEnum, "bad-enum"),
                "rejects invalid enum value");
        String badSeasonId = rawJson.replace("\"seasonId\": \"era1_p3_b1_candidate\"", "\"seasonId\": \"bad season!\"");
        checkJsonRejected(() -> Era1JsonLoader.parseJsonString(badSeasonId, "bad-season"),
                "rejects invalid seasonId");

        // 7. TEST_ONLY mode & synthetic site rejected in loadProductionCandidate
        Path synPath = tmpDir.resolve("era1-test-only.json");
        Files.writeString(synPath, Era1JsonLoader.toPrettyJson(Era1Catalog.buildTestOnlySyntheticManifest()),
                java.nio.charset.StandardCharsets.UTF_8);
        checkJsonRejected(() -> Era1JsonLoader.loadProductionCandidate(synPath),
                "loadProductionCandidate rejects TEST_ONLY_SYNTHETIC manifest");
        String smuggledSite = rawJson.replace("candidate_w1_west_hub", "TEST_ONLY_C1_FENCE_ZONE");
        Path smuggledPath = tmpDir.resolve("era1-smuggled.json");
        Files.writeString(smuggledPath, smuggledSite, java.nio.charset.StandardCharsets.UTF_8);
        checkJsonRejected(() -> Era1JsonLoader.loadProductionCandidate(smuggledPath),
                "loadProductionCandidate rejects TEST_ONLY site in production JSON");
    }

    private static void checkJsonRejected(Runnable action, String label) {
        boolean rejected = false;
        try {
            action.run();
        } catch (Era1JsonLoader.Era1JsonException expected) {
            rejected = true;
        }
        check(rejected, label);
    }

    private static GoalMetadata findGoal(Era1Manifest m, int chapterId, String goalId) {
        return m.chapters().stream()
                .filter(c -> c.chapterId() == chapterId)
                .findFirst().orElseThrow()
                .goals().stream()
                .filter(g -> g.goalId().equals(goalId))
                .findFirst().orElseThrow();
    }
}
