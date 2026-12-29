package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C4Engine.C4Result;
import io.wasteland.progression.era1.Era1C4Engine.TeamFacilityRegistration;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.*;
import static io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy.*;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Pure + ledger-boundary regression for era1_p3_balance_v2 (P3-45).
 * It never claims Paper/Bukkit runtime execution; Root runs the real Paper compile/non-OP QA.
 */
public final class Era1BalanceCandidateV2Test {
    private static int pass = 0;

    private static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID QA2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID OUTSIDER = UUID.fromString("00000000-0000-4000-8000-00000000dead");
    private static final String WORLD = "wasteland";
    private static final String BOUND_TERMINAL_ID = "terminal-qa-0001";
    private static final String SITE = "era1_c4_public_furnace_relay";
    private static final String FURNACE_KEY = WORLD + ":1060:70:1060";

    private static final Era1Manifest SYNTHETIC = syntheticManifest();
    private static final CompiledEra1Bundle BUNDLE = Era1Compiler.compile(SYNTHETIC);

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        pass++;
    }

    private static Era1Manifest syntheticManifest() {
        return Era1Catalog.buildTestOnlySyntheticManifest(
                "TEST_ONLY_era1_balance_v2", 1,
                WORLD, WORLD,
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0,
                84.0, 64.0, 39.0,
                1020.0, 70.0, 1020.0);
    }

    public static void main(String[] args) throws Exception {
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Path.of("build", "test-tmp", "era1balancev2");
        Files.createDirectories(tmpDir);
        testChapterBudgetCandidate();
        testVanillaFurnacePolicyBoundaries();
        testLedgerMutualExclusionAndDeduplication(tmpDir.resolve("ledger"));
        System.out.println("ERA1_BALANCE_V2_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------ 1. chapter budget pure candidate

    private static void testChapterBudgetCandidate() {
        int[] expectedManaged = {12, 15, 18, 20};
        int[] expectedControlled = {2, 2, 3, 4};
        Era1BalanceCandidate.ChapterBudget before = Era1BalanceCandidate.initial();
        check(before.chapter() == 1 && before.managedMobCap() == 12, "initial candidate chapter 1 = 12");
        for (int ch = 1; ch <= 4; ch++) {
            var b = Era1BalanceCandidate.forChapter(ch);
            check(b.managedMobCap() == expectedManaged[ch - 1], "managed mob cap chapter " + ch);
            check(b.controlledActivityCap() == expectedControlled[ch - 1], "controlled activity cap chapter " + ch);
            check(b.managedMobCap() <= Era1BalanceCandidate.CURRENT_MANAGED_CAP, "never exceeds current era cap 20");
            check(Era1BalanceCandidate.preservesNaturalBaseline(b), "natural cap/period/damage/speed/bloodmoon baseline unchanged");
            check(b.naturalMobCap() == 12 && b.naturalCheckPeriodTicks() == 5, "natural 12/5tick unchanged");
            check(Double.compare(b.damage(), 2.0) == 0 && Double.compare(b.speed(), 0.23) == 0, "damage 2 speed .23 unchanged");
            check(!b.bloodMoonEnabled(), "native bloodmoon remains disabled");
            check(b.isSameBudgetPool(0) && b.isSameBudgetPool(b.controlledActivityCap())
                    && !b.isSameBudgetPool(b.controlledActivityCap() + 1), "controlled entities drawn from same budget");
        }
        check(Era1BalanceCandidate.forUnlockedChapter(4, id -> id <= 1).chapter() == 1, "unlock predicate prevents skipping");
        check(Era1BalanceCandidate.forUnlockedChapter(4, id -> id <= 4).chapter() == 4, "all unlocked reaches chapter 4");
        check(Era1BalanceCandidate.forUnlockedChapter(3, id -> false).chapter() == 1, "nothing unlocked stays chapter 1");

        var closed = Era1BalanceCandidate.applyOnUnlock(Era1BalanceCandidate.VERSION, 2, false, true, before);
        check(!closed.accepted() && "CANDIDATE_GATE_CLOSED".equals(closed.code()) && closed.before().equals(before) && closed.after().equals(before),
                "gate closed denies apply and preserves before");
        var noReceipt = Era1BalanceCandidate.applyOnUnlock(Era1BalanceCandidate.VERSION, 2, true, false, before);
        check(!noReceipt.accepted() && "REAL_UNLOCK_REQUIRED".equals(noReceipt.code()), "real unlock trigger required");
        var wrongVersion = Era1BalanceCandidate.applyOnUnlock("era1_p3_b1_candidate", 2, true, true, before);
        check(!wrongVersion.accepted() && "NEW_VERSION_BINDING_REQUIRED".equals(wrongVersion.code()), "old frozen season id cannot apply candidate");
        var jump = Era1BalanceCandidate.applyOnUnlock(Era1BalanceCandidate.VERSION, 3, true, true, before);
        check(!jump.accepted() && "NON_SEQUENTIAL_UNLOCK".equals(jump.code()), "cannot skip chapter 2");
        var ok2 = Era1BalanceCandidate.applyOnUnlock(Era1BalanceCandidate.VERSION, 2, true, true, before);
        check(ok2.accepted() && ok2.before().managedMobCap() == 12 && ok2.after().managedMobCap() == 15, "sequential real unlock applies bounded update");
        var outOfOrder = Era1BalanceCandidate.applyOnUnlock(Era1BalanceCandidate.VERSION, 1, true, true, before);
        check(!outOfOrder.accepted() && "NON_SEQUENTIAL_UNLOCK".equals(outOfOrder.code()), "re-applying same chapter denied");
        check(!Era1BalanceCandidate.applyOnUnlock(Era1BalanceCandidate.VERSION, 2, true, true, null).accepted(), "missing before budget denied");
        check(Era1BalanceCandidate.admitsControlledActivity(Era1BalanceCandidate.forChapter(4), 4, true), "C4 controlled 4 with native lease admitted");
        check(!Era1BalanceCandidate.admitsControlledActivity(Era1BalanceCandidate.forChapter(4), 4, false), "without native lease denied");
        check(!Era1BalanceCandidate.admitsControlledActivity(Era1BalanceCandidate.forChapter(1), 3, true), "C1 controlled cap 2 enforced");
        check(!Era1BalanceCandidate.admitsControlledActivity(null, 1, true), "null budget denied");
        check(Era1BalanceCandidate.boundedControlledRequest(Era1BalanceCandidate.forChapter(4), 6, 5) == 4, "bounded request limited by chapter activity cap");
        check(Era1BalanceCandidate.boundedControlledRequest(Era1BalanceCandidate.forChapter(4), 4, 1) == 1, "bounded request limited by remaining managed room");
        check(Era1BalanceCandidate.boundedControlledRequest(Era1BalanceCandidate.forChapter(1), 3, 10) == 2, "C1 bounded request limited to 2");
        check(Era1BalanceCandidate.boundedControlledRequest(null, 3, 10) == 0, "null budget bounded request 0");
        boolean threw = false;
        try { Era1BalanceCandidate.forChapter(0); } catch (IllegalArgumentException ex) { threw = true; }
        check(threw, "chapter 0 rejected");
        threw = false;
        try { Era1BalanceCandidate.forChapter(5); } catch (IllegalArgumentException ex) { threw = true; }
        check(threw, "chapter 5 rejected");
        threw = false;
        try { new Era1BalanceCandidate.ChapterBudget(1, 12, 2, 16, 5, 2.0, .23, false); }
        catch (IllegalArgumentException ex) { threw = true; }
        check(threw, "natural baseline change refused by value object");
        threw = false;
        try { new Era1BalanceCandidate.ChapterBudget(1, 12, 2, 12, 5, 4.0, .23, false); }
        catch (IllegalArgumentException ex) { threw = true; }
        check(threw, "damage raise refused by value object");
        threw = false;
        try { new Era1BalanceCandidate.ChapterBudget(1, 12, 2, 12, 5, 2.0, .27, false); }
        catch (IllegalArgumentException ex) { threw = true; }
        check(threw, "speed raise refused by value object");
    }

    // ------------------------------------------------------------------ 2. vanilla furnace policy pure boundaries

    private static RegisteredOrder order(Recipe recipe) {
        return new RegisteredOrder(Era1BalanceCandidate.VERSION, SITE, WORLD, 1060, 70, 1060, "team-v2",
                QA1, Set.of(QA1, QA2), recipe, true);
    }

    private static ArmRequest arm(RegisteredOrder order, UUID actor, String input, int inputAmount,
                                  String output, int outputAmount, String fuel, int fuelAmount, long now) {
        return new ArmRequest(order, actor, WORLD, 1060, 70, 1060, "FURNACE", true,
                input, inputAmount, output, outputAmount, fuel, fuelAmount, now);
    }

    private static Decision smelt(Tracker tracker, long now, String eventId, String input, int inAmt,
                                         String output, int outAmt) {
        return tracker.observeSmelt(new SmeltObservation(eventId, WORLD, 1060, 70, 1060,
                input, inAmt, output, outAmt, now));
    }

    private static Decision extract(Tracker tracker, long now, String eventId, UUID player,
                                              String item, int amount) {
        return tracker.observeExtract(new ExtractObservation(eventId, player, WORLD, 1060, 70, 1060,
                item, amount, now));
    }

    private static void testVanillaFurnacePolicyBoundaries() {
        check(ALLOWED_RECIPES.size() == 5, "five bounded recipes");
        check(REQUIRED_BATCHES == 8 && MAX_OUTPUT_AMOUNT == 8, "8-batch / 8-output cap");
        Recipe iron = Era1C4VanillaFurnacePolicy.recipe("IRON_ORE", "IRON_INGOT");
        Recipe copper = Era1C4VanillaFurnacePolicy.recipe("copper_ore", "copper_ingot");
        Recipe stone = Era1C4VanillaFurnacePolicy.recipe("COBBLESTONE", "STONE");
        Recipe deepIron = Era1C4VanillaFurnacePolicy.recipe("DEEPSLATE_IRON_ORE", "IRON_INGOT");
        Recipe deepCopper = Era1C4VanillaFurnacePolicy.recipe("DEEPSLATE_COPPER_ORE", "COPPER_INGOT");
        check(iron != null && copper != null && stone != null && deepIron != null && deepCopper != null, "all five recipe pairs resolve");
        check(Era1C4VanillaFurnacePolicy.recipe("IRON_ORE", "COPPER_INGOT") == null, "mismatched recipe rejected");
        check(iron.requiredInput() == 8 && iron.expectedOutput() == 8 && iron.furnaceTicks() == 200, "8 inputs / 8 outputs / 200 ticks");
        check(!new RegisteredOrder("era1_p3_b1_candidate", SITE, WORLD, 1060, 70, 1060, "t", QA1, Set.of(QA1), iron, true).isValid(),
                "old frozen season candidate version cannot register vanilla route");
        check(!new RegisteredOrder(Era1BalanceCandidate.VERSION, "public_furnace_fake", WORLD, 1060, 70, 1060, "t", QA1, Set.of(QA1), iron, true).isValid(),
                "site id must use registered prefix");
        check(!new RegisteredOrder(Era1BalanceCandidate.VERSION, SITE, WORLD, 1060, 70, 1060, "t", QA1, Set.of(QA1), iron, false).isValid(),
                "unverified public site rejected");
        check(!new RegisteredOrder(Era1BalanceCandidate.VERSION, SITE, WORLD, 1060, 70, 1060, "t", QA1, Set.of(QA2), iron, true).isValid(),
                "representative must be a member");

        Tracker t = new Tracker();
        RegisteredOrder ironOrder = order(iron);
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 1_000L)).code() == Code.ARMED, "valid arm accepted");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 1_100L)).code() == Code.INVALID_ORDER, "duplicate active arm rejected");
        t.invalidateChunk(WORLD, 1060 >> 4, 1060 >> 4);
        check(t.activeSessions() == 0, "chunk unload invalidates temporary evidence");
        check(t.arm(arm(ironOrder, OUTSIDER, "IRON_ORE", 8, "", 0, "COAL", 8, 2_000L)).code() == Code.UNAUTHORIZED_ACTOR, "outsider arm rejected");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 7, "", 0, "COAL", 8, 2_100L)).code() == Code.INPUT_NOT_ENOUGH, "insufficient input rejected");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "IRON_INGOT", 1, "COAL", 8, 2_200L)).code() == Code.OUTPUT_NOT_EMPTY, "non-empty output/stored food rejected");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "DIRT", 8, 2_300L)).code() == Code.FUEL_NOT_PROVEN, "non-fuel rejected");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 0, 2_400L)).code() == Code.FUEL_NOT_PROVEN, "missing fuel rejected");
        check(t.arm(new ArmRequest(ironOrder, QA1, "other-world", 1060, 70, 1060, "FURNACE", true, "IRON_ORE", 8, "", 0, "COAL", 8, 2_500L)).code() == Code.WRONG_FURNACE,
                "wrong world arm rejected");
        check(t.arm(new ArmRequest(ironOrder, QA1, WORLD, 1060, 70, 1060, "BLAST_FURNACE", true, "IRON_ORE", 8, "", 0, "COAL", 8, 2_500L)).code() == Code.WRONG_FURNACE,
                "non-FURNACE block rejected");
        check(t.arm(new ArmRequest(ironOrder, QA1, WORLD, 1060, 70, 1060, "FURNACE", false, "IRON_ORE", 8, "", 0, "COAL", 8, 2_500L)).code() == Code.CHUNK_NOT_LOADED,
                "chunk not loaded arm rejected");
        check(t.arm(arm(ironOrder, QA1, "COPPER_ORE", 8, "", 0, "COAL", 8, 2_600L)).code() == Code.INPUT_NOT_ENOUGH, "wrong input material rejected");

        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 10_000L)).code() == Code.ARMED, "re-arm after invalidation accepted");
        for (int i = 1; i <= 7; i++) {
            Decision d = smelt(t, 10_000L + i * 10_000L, "smelt-" + i, "IRON_ORE", 1, "IRON_INGOT", 1);
            check(d.accepted() && d.code() == Code.PROGRESS && d.observedBatches() == i && d.verified().isEmpty(), "smelt batch " + i + " progress only");
        }
        Decision earlyExtract = extract(t, 90_000L, "extract-early", QA2, "IRON_INGOT", 7);
        check(earlyExtract.accepted() && earlyExtract.code() == Code.PROGRESS && earlyExtract.verified().isEmpty(), "7 batches + extract is not enough");
        check(smelt(t, 100_000L, "smelt-8", "IRON_ORE", 1, "IRON_INGOT", 1).observedBatches() == 8, "8th smelt observed");
        check(smelt(t, 110_000L, "smelt-9", "IRON_ORE", 1, "IRON_INGOT", 1).code() == Code.TOO_MANY_BATCHES, "9th smelt exceeds cap and invalidates");
        check(t.activeSessions() == 0, "invalidated session removed");

        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 200_000L)).code() == Code.ARMED, "arm for full chain");
        check(smelt(t, 201_000L, "dup-smelt", "IRON_ORE", 1, "IRON_INGOT", 1).accepted(), "first event id accepted");
        check(smelt(t, 202_000L, "dup-smelt", "IRON_ORE", 1, "IRON_INGOT", 1).code() == Code.DUPLICATE_EVENT, "duplicate smelt event id rejected");
        t.invalidateFurnace(WORLD, 1060, 70, 1060);
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 300_000L)).code() == Code.ARMED, "arm for mismatch chain");
        check(smelt(t, 301_000L, "mix-1", "COPPER_ORE", 1, "IRON_INGOT", 1).code() == Code.INVALID_SMELT_EVENT, "input/result mismatch invalidates");
        check(t.activeSessions() == 0, "mismatch chain removed");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 400_000L)).code() == Code.ARMED, "arm for extractor chain");
        for (int i = 0; i < 8; i++) smelt(t, 401_000L + i, "x-" + i, "IRON_ORE", 1, "IRON_INGOT", 1);
        check(extract(t, 410_000L, "wrong-player-extract", OUTSIDER, "IRON_INGOT", 8).code() == Code.WRONG_EXTRACTOR, "non-member extractor rejected");
        check(t.activeSessions() == 0, "wrong extractor chain invalidated");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 500_000L)).code() == Code.ARMED, "arm for wrong output chain");
        for (int i = 0; i < 8; i++) smelt(t, 501_000L + i, "y-" + i, "IRON_ORE", 1, "IRON_INGOT", 1);
        check(extract(t, 510_000L, "wrong-item", QA2, "COPPER_INGOT", 8).code() == Code.WRONG_OUTPUT, "wrong extracted item rejected");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 600_000L)).code() == Code.ARMED, "arm for over-cap extract chain");
        for (int i = 0; i < 8; i++) smelt(t, 601_000L + i, "z-" + i, "IRON_ORE", 1, "IRON_INGOT", 1);
        check(extract(t, 610_000L, "over-cap", QA2, "IRON_INGOT", 9).code() == Code.OUTPUT_OVER_CAP, "extraction over 8 output cap rejected");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 700_000L)).code() == Code.ARMED, "arm for expiry chain");
        check(smelt(t, 700_000L + Era1C4VanillaFurnacePolicy.EVIDENCE_TTL_MS + 1L, "expired-1", "IRON_ORE", 1, "IRON_INGOT", 1).code() == Code.EXPIRED,
                "expired evidence rejected");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 800_000L)).code() == Code.ARMED, "arm for player quit chain");
        t.invalidatePlayer(QA1);
        check(t.activeSessions() == 0, "disconnect invalidates temporary evidence");
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "COAL", 8, 900_000L)).code() == Code.ARMED, "arm for break chain");
        t.invalidateFurnace(WORLD, 1060, 70, 1060);
        check(t.activeSessions() == 0, "furnace break invalidates temporary evidence");

        // Full valid chain: exactly 8 witnessed batches and 8 extracted output.
        check(t.arm(arm(ironOrder, QA1, "IRON_ORE", 8, "", 0, "CHARCOAL", 8, 1_000_000L)).code() == Code.ARMED, "arm valid charcoal chain");
        for (int i = 0; i < 8; i++) {
            check(smelt(t, 1_001_000L + i * 10_000L, "full-" + i, "IRON_ORE", i == 0 ? 8 : 1, "IRON_INGOT", 1).accepted(),
                    "full smelt " + i + " (first exposes whole input stack)");
        }
        Decision part = extract(t, 1_100_000L, "full-extract-1", QA2, "IRON_INGOT", 4);
        check(part.accepted() && part.code() == Code.PROGRESS && part.verified().isEmpty() && part.observedOutput() == 8, "partial extraction does not credit early");
        Decision done = extract(t, 1_101_000L, "full-extract-2", QA2, "IRON_INGOT", 4);
        check(done.accepted() && done.code() == Code.VERIFIED && done.verified().isPresent(), "8 batches + full 8 extraction verified");
        VerifiedOrder v = done.verified().orElseThrow();
        check(v.candidateVersion().equals(Era1BalanceCandidate.VERSION) && v.routeId().equals("vanilla_public_furnace")
                && v.siteId().equals(SITE) && v.furnaceKey().equals(FURNACE_KEY) && v.teamId().equals("team-v2")
                && v.representative().equals(QA1) && v.extractor().equals(QA2)
                && v.inputMaterial().equals("IRON_ORE") && v.outputMaterial().equals("IRON_INGOT")
                && v.batches() == 8 && v.outputAmount() == 8 && v.eventId().equals("full-extract-2")
                && v.ledgerEventId().equals("c4:teamorder:vanilla_public_furnace:full-extract-2"),
                "verified order carries complete immutable evidence");
        check(t.activeSessions() == 0, "verified session consumed");
        check(extract(t, 1_102_000L, "full-extract-replay", QA2, "IRON_INGOT", 8).code() == Code.INVALIDATION, "replayed extraction after consumption rejected");

        // Copper + cobblestone routes also complete (no hard-coded iron assumption).
        Tracker tc = new Tracker();
        RegisteredOrder copperOrder = order(copper);
        check(tc.arm(arm(copperOrder, QA2, "COPPER_ORE", 8, "", 0, "COAL", 1, 2_000_000L)).code() == Code.ARMED, "copper arm");
        for (int i = 0; i < 8; i++) check(smelt(tc, 2_001_000L + i, "cu-" + i, "COPPER_ORE", 1, "COPPER_INGOT", 1).accepted(), "copper smelt " + i);
        Decision cd = extract(tc, 2_100_000L, "cu-extract", QA1, "COPPER_INGOT", 8);
        check(cd.code() == Code.VERIFIED && cd.verified().orElseThrow().outputMaterial().equals("COPPER_INGOT"), "copper chain verified");
        RegisteredOrder stoneOrder = order(stone);
        check(tc.arm(arm(stoneOrder, QA1, "COBBLESTONE", 8, "", 0, "COAL", 1, 3_000_000L)).code() == Code.ARMED, "stone arm");
        for (int i = 0; i < 8; i++) check(smelt(tc, 3_001_000L + i, "st-" + i, "COBBLESTONE", 1, "STONE", 1).accepted(), "stone smelt " + i);
        check(extract(tc, 3_100_000L, "st-extract", QA2, "STONE", 8).code() == Code.VERIFIED, "stone chain verified");
    }

    // ------------------------------------------------------------------ 3. ledger mutual exclusion + dedup

    private static SeasonLedger openC4Ledger(Path path) throws Exception {
        Files.createDirectories(path.toAbsolutePath().getParent());
        SeasonLedger ledger = SeasonLedger.createNew(path, SYNTHETIC.seasonId(), BUNDLE.frozenRulesFor(1));
        try {
            for (int ch = 1; ch <= 3; ch++) {
                if (ch > 1) ledger.openChapter(BUNDLE.frozenRulesFor(ch));
                completeMandatoryAll(ledger, ch);
            }
            ledger.openChapter(BUNDLE.frozenRulesFor(4));
            completeStage1(ledger);
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static void completeMandatoryAll(SeasonLedger ledger, int chapter) {
        completeMandatoryThroughStage(ledger, chapter, Integer.MAX_VALUE);
    }

    private static void completeStage1(SeasonLedger ledger) {
        FrozenChapterRules rules = ledger.frozenRules(4).orElseThrow();
        for (GoalSpec g : rules.goals()) {
            if (!g.mandatory() || g.stageIndex() > 1) continue;
            int remaining = g.target() - ledger.goalCount(4, g.goalId());
            if (remaining <= 0) continue;
            ledger.creditObservation(4, g.goalId(), QA1, "setup:c4:stage1:" + g.goalId(), remaining);
        }
    }

    private static void completeMandatoryThroughStage(SeasonLedger ledger, int chapter, int lastStage) {
        FrozenChapterRules rules = ledger.frozenRules(chapter).orElseThrow();
        for (GoalSpec goal : rules.goals()) {
            if (!goal.mandatory() || goal.stageIndex() > lastStage) continue;
            int remaining = goal.target() - ledger.goalCount(chapter, goal.goalId());
            if (remaining <= 0) continue;
            if (goal.isHybridGoal()) {
                int guard = 0;
                while (ledger.goalCount(chapter, goal.goalId()) < goal.target() && guard++ < 1024) {
                    ledger.creditHybridKill(chapter, goal.goalId(), QA1,
                            "setup:hybrid:" + chapter + ":" + goal.goalId() + ":" + guard, "entity_attack");
                }
            } else if (goal.requiresSideEffectTx()) {
                String txId = "setup:donate:" + chapter + ":" + goal.goalId();
                ledger.reserveDonationTx(txId, chapter, goal.goalId(), QA1, remaining).orElseThrow();
                if (!ledger.resolveDonationTx(txId, true)) throw new IllegalStateException("setup donation resolve failed");
            } else {
                int credited = ledger.creditObservation(chapter, goal.goalId(), QA1,
                        "setup:obs:" + chapter + ":" + goal.goalId(), remaining);
                if (credited != remaining) throw new IllegalStateException("setup observation credit failed");
            }
        }
    }

    private static VerifiedOrder verified(String eventId) {
        return new VerifiedOrder(Era1BalanceCandidate.VERSION, Era1C4VanillaFurnacePolicy.ROUTE_ID, SITE, FURNACE_KEY,
                WORLD, 1060, 70, 1060, "team-v2", QA1, QA2, "IRON_ORE", "IRON_INGOT",
                8, 8, eventId, 1_000_000L, 1_100_000L);
    }

    private static AsyncMachineSnapshot electricSnapshot() {
        return new AsyncMachineSnapshot(WORLD, 1060, 70, 1060, "ELECTRIC_FURNACE", "IRON_INGOT", 1, 600_000L);
    }

    private static TeamFacilityRegistration electricRegistration() {
        return new TeamFacilityRegistration(WORLD, 1060, 70, 1060, "ELECTRIC_FURNACE", "team-electric", QA1, Set.of(QA1, QA2));
    }

    private static void testLedgerMutualExclusionAndDeduplication(Path dir) throws Exception {
        String goal = Era1C4Engine.GOAL_TEAM_FURNACE_ORDER;
        // (a) vanilla first, then electric is locked out.
        Path p1 = dir.resolve("vanilla-first.ledger");
        try (SeasonLedger ledger = openC4Ledger(p1)) {
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            check(ledger.isChapterOpen(4) && ledger.goalCount(4, goal) == 0 && ledger.isGoalOpen(4, goal), "stage2 furnace goal open");
            check("CANDIDATE_GATE_CLOSED".equals(engine.onVanillaFurnaceOrderVerified(verified("e-closed"), false).code()), "gate closed denies verified vanilla order");
            check(ledger.goalCount(4, goal) == 0, "closed-gate attempt writes nothing");
            check("INVALID_FURNACE_EVIDENCE".equals(engine.onVanillaFurnaceOrderVerified(
                    new VerifiedOrder("old", Era1C4VanillaFurnacePolicy.ROUTE_ID, SITE, FURNACE_KEY, WORLD, 1060, 70, 1060,
                            "team-v2", QA1, QA2, "IRON_ORE", "IRON_INGOT", 8, 8, "e-old", 1L, 2L), true).code()),
                    "old version evidence rejected");
            check("INVALID_FURNACE_EVIDENCE".equals(engine.onVanillaFurnaceOrderVerified(
                    new VerifiedOrder(Era1BalanceCandidate.VERSION, Era1C4VanillaFurnacePolicy.ROUTE_ID, "unregistered_site", FURNACE_KEY, WORLD, 1060, 70, 1060,
                            "team-v2", QA1, QA2, "IRON_ORE", "IRON_INGOT", 8, 8, "e-site", 1L, 2L), true).code()),
                    "unregistered site prefix rejected");
            check("INVALID_FURNACE_EVIDENCE".equals(engine.onVanillaFurnaceOrderVerified(
                    new VerifiedOrder(Era1BalanceCandidate.VERSION, Era1C4VanillaFurnacePolicy.ROUTE_ID, SITE, FURNACE_KEY, WORLD, 1060, 70, 1060,
                            "team-v2", QA1, QA2, "IRON_ORE", "IRON_INGOT", 7, 7, "e-7", 1L, 2L), true).code()),
                    "7-batch evidence rejected");
            check("INVALID_FURNACE_EVIDENCE".equals(engine.onVanillaFurnaceOrderVerified(
                    new VerifiedOrder(Era1BalanceCandidate.VERSION, Era1C4VanillaFurnacePolicy.ROUTE_ID, SITE, FURNACE_KEY, WORLD, 1060, 70, 1060,
                            "team-v2", QA1, QA2, "IRON_ORE", "IRON_INGOT", 8, 9, "e-9", 1L, 2L), true).code()),
                    "output over cap rejected");
            check("WRONG_WORLD".equals(engine.onVanillaFurnaceOrderVerified(
                    new VerifiedOrder(Era1BalanceCandidate.VERSION, Era1C4VanillaFurnacePolicy.ROUTE_ID, SITE, "other-world:1060:70:1060", "other-world", 1060, 70, 1060,
                            "team-v2", QA1, QA2, "IRON_ORE", "IRON_INGOT", 8, 8, "e-world", 1L, 2L), true).code()),
                    "wrong world evidence rejected");
            check("NON_WHITELISTED_PARTICIPANT".equals(engine.onVanillaFurnaceOrderVerified(
                    new VerifiedOrder(Era1BalanceCandidate.VERSION, Era1C4VanillaFurnacePolicy.ROUTE_ID, SITE, FURNACE_KEY, WORLD, 1060, 70, 1060,
                            "team-v2", QA1, OUTSIDER, "IRON_ORE", "IRON_INGOT", 8, 8, "e-outsider", 1L, 2L), true).code()),
                    "non-whitelisted extractor rejected");
            check(ledger.goalCount(4, goal) == 0, "all invalid vanilla evidence left goal at 0");

            C4Result first = engine.onVanillaFurnaceOrderVerified(verified("e-success-1"), true);
            check(first.credited() && first.delta() == 1 && first.newCount() == 1 && goal.equals(first.goalId()), "valid vanilla order credits same 5-pt goal once");
            check(ledger.goalCount(4, goal) == 1, "goal count exactly 1");
            check("ALREADY_CREDITED".equals(engine.onVanillaFurnaceOrderVerified(verified("e-success-1"), true).code()), "duplicate same event rejected");
            check("ALREADY_CREDITED".equals(engine.onVanillaFurnaceOrderVerified(verified("e-success-2"), true).code()), "different event cannot double-credit same target");
            C4Result electricAfter = engine.onTeamProductionSnapshot(electricSnapshot(), electricRegistration());
            check("ALREADY_CREDITED".equals(electricAfter.code()), "electric route cannot double-credit after vanilla success");
            check(ledger.goalCount(4, goal) == 1, "goal still exactly 1");
            check("ALREADY_CREDITED".equals(engine.onVanillaFurnaceOrderVerified(verified("e-later"), true).code()), "later vanilla attempt after goal closed denied");
        }
        try (SeasonLedger reopened = SeasonLedger.openExisting(p1, SYNTHETIC.seasonId())) {
            check(reopened.goalCount(4, goal) == 1 && reopened.hasEventDedupKey("c4:teamorder:vanilla_public_furnace:e-success-1"),
                    "vanilla order dedup evidence persists across cold restart");
            check(!reopened.hasEventDedupKey("c4:teamorder:vanilla_public_furnace:e-success-2"), "unused event id not persisted");
        }

        // (b) electric first, then vanilla is locked out; existing electric route logic unchanged.
        Path p2 = dir.resolve("electric-first.ledger");
        try (SeasonLedger ledger = openC4Ledger(p2)) {
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            AsyncMachineSnapshot snap = electricSnapshot();
            TeamFacilityRegistration reg = electricRegistration();
            check(engine.enqueueAsyncMachineSnapshot(snap), "electric snapshot enqueued");
            List<C4Result> out = engine.processPendingTeamOrders(Map.of(snap.facilityCoordKey(), reg));
            check(out.size() == 1 && out.get(0).credited() && ledger.goalCount(4, goal) == 1, "electric route still credits once");
            C4Result vanillaAfter = engine.onVanillaFurnaceOrderVerified(verified("e-after-electric"), true);
            check("ALREADY_CREDITED".equals(vanillaAfter.code()), "vanilla route cannot double-credit after electric success");
            check(ledger.goalCount(4, goal) == 1, "goal remains exactly 1 after both attempts");
            check(!ledger.hasEventDedupKey("c4:teamorder:vanilla_public_furnace:e-after-electric"), "blocked vanilla attempt writes no dedup evidence");
        }
    }
}
