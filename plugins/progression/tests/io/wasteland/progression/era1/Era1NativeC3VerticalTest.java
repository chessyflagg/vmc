package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1C1Engine.*;
import io.wasteland.progression.era1.Era1C3Engine.MedicalUseSnapshot;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SeasonModels.RewardSourceKind;
import io.wasteland.progression.season.SeasonPluginGate;
import io.wasteland.progression.season.SeasonRuntimeFacade;
import io.wasteland.progression.season.UnifiedRewardCatalog;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Targeted pure/native-boundary vertical slice test suite for 31-era1-native-c3-opencode.
 * Covers the frozen C3 contract read from the ledger-bound JSON, stage routing, real medical
 * before/after differential (no empty credit, replay protection), mixed hybrid tracks, exact
 * deliveries, triage facility ownership isolation, C3 -> C4 atomic/idempotent opening, and
 * crash/restart reconciliation. Distinct from live Paper client QA (Root runs real non-OP clients).
 */
public final class Era1NativeC3VerticalTest {
    private static int pass = 0;

    private static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID QA2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID OUTSIDER = UUID.fromString("00000000-0000-4000-8000-00000000beef");
    private static final String MEDIC_NPC_ID = "bbbbbbbb-1000-4000-8000-000000000003";
    private static final String W = "wasteland";

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        pass++;
    }

    private static void expectThrows(Class<? extends Throwable> expected, ThrowingRunnable r, String msg) {
        try {
            r.run();
        } catch (Throwable t) {
            if (expected.isInstance(t)) {
                pass++;
                return;
            }
            throw new AssertionError("FAIL(" + msg + "): expected " + expected.getSimpleName() + " got " + t, t);
        }
        throw new AssertionError("FAIL(" + msg + "): expected " + expected.getSimpleName() + " but nothing thrown");
    }

    /** Per-test isolated boot with C1 & C2 legitimately completed through the engines so bound C3 is OPEN. */
    private record OpenC3(SeasonPluginGate.BootResult boot, SeasonLedger ledger, Era1C3Engine c3, Path serverRoot, Path dataDir) {}

    public static void main(String[] args) throws Exception {
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("era1-c3-native-test");
        Path prodJson = args.length > 1 ? Path.of(args[1]) : Path.of("resources", Era1Catalog.DEFAULT_CONTENT_JSON);
        Files.createDirectories(tmpDir);

        testProductionC3RefusedAndFrozenContract(tmpDir.resolve("prod-c3"), prodJson);
        testMedicalLaneFullChapterAndC4Open(tmpDir.resolve("c3-medical"));
        testKillOnlyMixedTracksAndOptionalVariant(tmpDir.resolve("c3-kills"));
        testCrashRecoveryAndPendingReconcile(tmpDir.resolve("c3-crash"));

        System.out.println("ERA1_NATIVE_C3_VERTICAL_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------ 1. Production refusal & frozen contract

    private static void testProductionC3RefusedAndFrozenContract(Path dir, Path prodJson) throws Exception {
        Files.createDirectories(dir);
        Era1Manifest prod = Era1Catalog.loadProductionCandidateManifest(prodJson);
        CompiledEra1Bundle b = Era1Compiler.compile(prod);
        check(!b.report().activationAllowed() && b.report().blockers().size() == 7,
                "production candidate still blocked by 7 unauthorized sites");
        check(b.chapters().get(3).hasLedgerHybridBlocker() == false, "production C3 hybrid shape compiles");

        Path lp = dir.resolve("prod-c3.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(lp, prod.seasonId(), b.frozenRulesFor(1))) {
            for (int ch = 1; ch <= 2; ch++) {
                completeChapterOnLedger(sl, ch, b.frozenRulesFor(ch));
                sl.openChapter(b.frozenRulesFor(ch + 1));
            }
            check(sl.isChapterOpen(3), "production C3 opened in isolated offline ledger");
            expectThrows(IllegalStateException.class,
                    () -> new Era1C3Engine(sl, TerritoryPolicy.NO_LANDCLAIM),
                    "Era1C3Engine refuses PRODUCTION_CANDIDATE snapshot");
        }

        // Synthetic site coordinate override is strictly TEST_ONLY
        Era1Manifest synthetic = Era1Catalog.buildTestOnlySyntheticManifest();
        Era1Manifest moved = Era1Catalog.withSyntheticSiteCoords(synthetic,
                Map.of(Era1C2Engine.C3_MEDIC_SITE, new double[]{7.5, 70.0, 7.5}));
        check(moved.siteRegistry().get(Era1C2Engine.C3_MEDIC_SITE).x() == 7.5, "TEST_ONLY medic site coordinate overridden");
        expectThrows(IllegalArgumentException.class,
                () -> Era1Catalog.withSyntheticSiteCoords(synthetic, Map.of("npc_survivor_liaison", new double[]{1, 2, 3})),
                "non-synthetic site override refused");
        Era1Manifest prodManifest = Era1Catalog.loadProductionCandidateManifest(prodJson);
        expectThrows(IllegalStateException.class,
                () -> Era1Catalog.withSyntheticSiteCoords(prodManifest, Map.of("candidate_w1_west_hub", new double[]{1, 2, 3})),
                "production site override refused");
        CompiledEra1Bundle movedBundle = Era1Compiler.compile(moved);
        check(movedBundle.report().blockers().isEmpty(), "moved TEST_ONLY manifest still compiles without blockers");
        FrozenChapterContentSnapshot movedC3 = Era1JsonLoader.decodeFrozenChapterFromRules(movedBundle.frozenRulesFor(3));
        check(movedC3.relevantSites().get(Era1C2Engine.C3_MEDIC_SITE).x() == 7.5, "frozen C3 JSON carries overridden medic coordinate");
    }

    // ------------------------------------------------------------------ 2. Medical lane full chapter -> C4 open

    private static void testMedicalLaneFullChapterAndC4Open(Path dir) throws Exception {
        OpenC3 s = openC3(dir, "qa-mig-c3med", "qa-era1-c3med", true);
        SeasonLedger ledger = s.ledger();
        Era1C3Engine c3 = s.c3();
        check(ledger.isChapterOpen(3) && ledger.currentActiveStage(3) == 1 && ledger.currentEra() == 0, "bound C3 open at stage 1, era 0");
        GoalMetadata hybrid = c3.c3GoalsById().get(Era1C3Engine.HYBRID_GOAL_ID);
        check(hybrid.operationKind() == OperationKind.ADAPTER_ONE_OF_GROUP && hybrid.target() == 48 && hybrid.weightPct() == 40,
                "frozen hybrid goal target 48 / weight 40 untouched");
        check(hybrid.oneOfTracks().stream().anyMatch(t -> t.operationKind() == OperationKind.MEDICAL_EFFECTIVE_USE && t.creditPerEvent() == 16)
                && hybrid.oneOfTracks().stream().anyMatch(t -> t.operationKind() == OperationKind.VALID_COMBAT_KILL && t.creditPerEvent() == 3),
                "frozen track credits 16 / 3 untouched");
        Era1C3Engine.HybridTrackContract contract = c3.hybridContract();
        check(contract.remaining() == 48 && contract.killEventsStillCreditable() == 16 && contract.medicalEventsStillCreditable() == 3,
                "hybrid contract: 16 kills OR 3 medical uses OR any mix");
        check(c3.primaryC3World().equals(W), "C3 primary world from frozen medic site");

        // --- Stage 1: bound medic NPC + triage recon ---
        check("NOT_WHITELISTED".equals(c3.onNpcInteract(OUTSIDER, true, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID,
                W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5).code()), "outsider cannot take medic order");
        check("UNREGISTERED_NPC".equals(c3.onNpcInteract(QA1, false, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID,
                W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5).code()), "unregistered medic NPC rejected");
        check("UNLINKED_NPC".equals(c3.onNpcInteract(QA1, true, "TEST_ONLY_MEDIC_NPC", "decoy-0002",
                W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5).code()), "same-name decoy medic rejected");
        check("PLAYER_TOO_FAR".equals(c3.onNpcInteract(QA1, true, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID,
                W, 1000.5, 70.0, 1000.5, 1012.0, 70.0, 1000.5).code()), "distant player rejected");
        check(c3.onNpcInteract(QA1, true, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID,
                W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5).credited(), "medic order accepted");
        check(!c3.onNpcInteract(QA2, true, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID,
                W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5).credited(), "repeat medic order rejected");

        // Stage 2/3 actions are closed during stage 1
        FakeInventory inv = new FakeInventory();
        inv.put(QA1, "PAPER", 64);
        check("STAGE_NOT_OPEN".equals(c3.onDonate(QA1, "dressings_paper", 24, inv).code()), "stage 2 delivery closed in stage 1");
        check("STAGE_NOT_OPEN".equals(c3.beginMedicalUse(QA1, new MedicalUseSnapshot("bandage", 2, true, 120), W, 1_000L).denial().code()),
                "hybrid medical lane closed in stage 1");
        check("STAGE_NOT_OPEN".equals(c3.onHybridKill(QA1, UUID.randomUUID(), W, true, false, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, 1_000L, 1_500L).code()), "hybrid kill lane closed in stage 1");

        // Triage recon: teleport shortcut, wrong world, too far, then success
        c3.recordTeleport(QA1, 10_000L);
        check("TELEPORT_SHORTCUT".equals(c3.onTriageReconVisit(QA1, W, 1030.0, 70.0, 1030.0, 12_000L).code()),
                "recon rejects teleport shortcut (<5s)");
        check("WRONG_WORLD".equals(c3.onTriageReconVisit(QA1, "other_world", 1030.0, 70.0, 1030.0, 16_000L).code()),
                "recon rejects wrong world");
        check("TOO_FAR".equals(c3.onTriageReconVisit(QA1, W, 1030.0, 70.0, 1045.0, 16_000L).code()), "recon rejects >6 blocks");
        check(c3.onTriageReconVisit(QA1, W, 1030.0, 70.0, 1031.0, 16_000L).credited(), "recon accepted on site after walking");
        check(ledger.currentActiveStage(3) == 2, "C3 advanced to stage 2");
        check(!c3.onTriageReconVisit(QA2, W, 1030.0, 70.0, 1030.0, 20_000L).credited(), "repeat recon rejected");

        // --- Stage 2: exact deliveries ---
        check("UNKNOWN_GOAL".equals(c3.onDonate(QA1, "bread", 1, inv).code()), "unknown C3 delivery selector rejected");
        check("INSUFFICIENT_ITEMS".equals(c3.onDonate(QA1, "glass_bottle", 1, inv).code()), "missing items rejected");
        check("INVALID_AMOUNT".equals(c3.onDonate(QA1, "dressings_paper", 0, inv).code()), "non-positive amount rejected");
        FailOnceInventory flaky = new FailOnceInventory();
        flaky.put(QA1, "PAPER", 24);
        flaky.failNextDebit = true;
        check("DEBIT_ABORTED".equals(c3.onDonate(QA1, "dressings_paper", 24, flaky).code()) && ledger.pendingDonationTx().isEmpty(),
                "debit abort cancels reservation without pending tx");
        check(flaky.countPlainMaterial(QA1, "PAPER") == 24, "aborted debit did not consume items");

        // Uncertain debit -> pending tx -> ledger blocked -> audited reconcile
        UncertainInventory uncertain = new UncertainInventory();
        uncertain.put(QA1, "PAPER", 24);
        ActionResult uncertainRes = c3.onDonate(QA1, "dressings_paper", 24, uncertain);
        check("UNCERTAIN_PENDING".equals(uncertainRes.code()) && ledger.pendingDonationTx().isPresent(),
                "uncertain debit leaves durable pending tx (fail closed)");
        check("LEDGER_BLOCKED".equals(c3.onDonate(QA2, "white_wool", 1, inv).code()), "pending tx blocks further deliveries");
        check("LEDGER_BLOCKED".equals(c3.beginMedicalUse(QA2, new MedicalUseSnapshot("bandage", 2, true, 120), W, 30_000L).denial().code()),
                "pending tx blocks medical lane");
        check(!c3.onHybridKill(QA2, UUID.randomUUID(), W, true, false, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, 30_000L, 30_500L).credited(), "pending tx blocks kill credit");
        String pendingDon = ledger.pendingDonationTx().orElseThrow().txId();
        ActionResult rec = c3.reconcilePendingDonation(pendingDon, true);
        check(rec.credited() && ledger.goalCount(3, "c3_deliver_dressings_paper") == 24 && ledger.pendingDonationTx().isEmpty(),
                "audited donation reconcile credits once and unblocks ledger");
        check(!c3.reconcilePendingDonation(pendingDon, true).credited(), "donation reconcile replay rejected");

        inv.put(QA1, "GLASS_BOTTLE", 12);
        inv.put(QA2, "WHITE_WOOL", 4);
        inv.put(QA2, "GLISTERING_MELON_SLICE", 2);
        inv.put(QA1, "HONEY_BOTTLE", 1);
        check(c3.onDonate(QA1, "glass_bottle", 12, inv).credited(), "glass bottles delivered");
        check(c3.onDonate(QA2, "dressings_white_wool", 4, inv).credited(), "white wool delivered");
        check(c3.onDonate(QA2, "glistering_melon_slice", 2, inv).credited(), "reagent melon delivered");
        check(c3.onDonate(QA1, "reagents_honey_bottle", null, inv).credited(), "honey bottle delivered (default amount)");
        check(inv.countPlainMaterial(QA1, "HONEY_BOTTLE") == 0, "exact debit consumed the honey bottle");
        check(ledger.currentActiveStage(3) == 3, "C3 advanced to stage 3 (hybrid rescue)");

        // --- Stage 3: hybrid medical lane (real differential only) ---
        MedicalUseSnapshot healthy = new MedicalUseSnapshot("bandage", 2, false, 0);
        check("NOT_INFECTED_NO_EFFECT".equals(c3.beginMedicalUse(QA1, healthy, W, 50_000L).denial().code())
                        && ledger.pendingHybridMedicalTx().isEmpty(),
                "healthy player (empty use) never reserves or credits");
        check("UNKNOWN_MEDICINE".equals(c3.beginMedicalUse(QA1, new MedicalUseSnapshot("unknown_drug", 2, true, 120), W, 50_000L).denial().code()),
                "unknown medicine id rejected");
        check("NO_MEDICINE_IN_HAND".equals(c3.beginMedicalUse(QA1, new MedicalUseSnapshot("bandage", 0, true, 120), W, 50_000L).denial().code()),
                "no medicine in hand rejected");
        check("WRONG_WORLD".equals(c3.beginMedicalUse(QA1, new MedicalUseSnapshot("bandage", 2, true, 120), "nether", 50_000L).denial().code()),
                "medical use in wrong world rejected");
        // Infection read failure before the use: unobservable, NEVER treated as healthy -> no reservation at all
        check(Era1C3Engine.CODE_UNOBSERVABLE_PENDING.equals(
                        c3.beginMedicalUse(QA1, MedicalUseSnapshot.unobservable("bandage", 2), W, 50_500L).denial().code())
                        && ledger.pendingHybridMedicalTx().isEmpty() && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 0,
                "unobservable before-state never reserves or credits");

        // Plain right-click (nothing consumed, infection unchanged) -> safe release, never a permanent hang
        MedicalUseSnapshot before = new MedicalUseSnapshot("bandage", 2, true, 120);
        Era1C3Engine.MedicalUseReservation res1 = c3.beginMedicalUse(QA1, before, W, 50_000L);
        check(res1.reserved() && ledger.pendingHybridMedicalTx().isPresent(), "infected bandage use reserves +16 durably");
        ActionResult noUse = c3.completeMedicalUse(res1.txId(), new MedicalUseSnapshot("bandage", 2, true, 120));
        check("NO_EFFECTIVE_USE".equals(noUse.code()) && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 0
                        && ledger.pendingHybridMedicalTx().isEmpty(),
                "confirmed unused interaction is released without credit (no hang, no false credit)");
        check("MEDICAL_TX_NOT_FOUND".equals(c3.completeMedicalUse(res1.txId(), new MedicalUseSnapshot("bandage", 1, true, 120)).code()),
                "replayed medical tx rejected durably");

        // Uncertain differentials MUST keep the reservation PENDING (no blind credit, no blind release)
        Era1C3Engine.MedicalUseReservation res2 = c3.beginMedicalUse(QA1, before, W, 60_000L);
        ActionResult wrongMed = c3.completeMedicalUse(res2.txId(), new MedicalUseSnapshot("z_antidote", 1, true, 0));
        check(Era1C3Engine.CODE_DIFF_UNCERTAIN_PENDING.equals(wrongMed.code()) && ledger.pendingHybridMedicalTx().isPresent()
                        && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 0,
                "medicine identity change between before/after stays PENDING without credit");
        check("LEDGER_BLOCKED".equals(c3.beginMedicalUse(QA2, new MedicalUseSnapshot("bandage", 1, true, 50), W, 60_500L).denial().code()),
                "PENDING medical tx blocks any further medical reservation");
        check(c3.reconcilePendingMedical(res2.txId(), false).credited() && ledger.pendingHybridMedicalTx().isEmpty(),
                "console reconcile releases the uncertain tx without credit");

        Era1C3Engine.MedicalUseReservation res3 = c3.beginMedicalUse(QA1, new MedicalUseSnapshot("bandage", 3, true, 120), W, 61_000L);
        ActionResult twoConsumed = c3.completeMedicalUse(res3.txId(), new MedicalUseSnapshot("bandage", 1, true, 120));
        check(Era1C3Engine.CODE_DIFF_UNCERTAIN_PENDING.equals(twoConsumed.code()) && ledger.pendingHybridMedicalTx().isPresent()
                        && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 0,
                "consuming two items is an uncertain differential -> stays PENDING");
        check(c3.reconcilePendingMedical(res3.txId(), false).credited(), "console reconcile releases the 2-item uncertain tx");

        Era1C3Engine.MedicalUseReservation stateOnly = c3.beginMedicalUse(QA1, new MedicalUseSnapshot("z_antidote", 1, true, 50), W, 61_200L);
        ActionResult stateChangedNoConsume = c3.completeMedicalUse(stateOnly.txId(), new MedicalUseSnapshot("z_antidote", 1, true, 0));
        check(Era1C3Engine.CODE_DIFF_UNCERTAIN_PENDING.equals(stateChangedNoConsume.code()) && ledger.pendingHybridMedicalTx().isPresent(),
                "state change without consumption is uncertain -> stays PENDING");
        check(c3.reconcilePendingMedical(stateOnly.txId(), false).credited(), "console reconcile releases the state-only tx");

        // Unobservable AFTER state (null = failed read / swapped hand slot): stays PENDING, never released or credited
        Era1C3Engine.MedicalUseReservation unobservable = c3.beginMedicalUse(QA1, before, W, 61_500L);
        ActionResult rU = c3.completeMedicalUse(unobservable.txId(), null);
        check(Era1C3Engine.CODE_UNOBSERVABLE_PENDING.equals(rU.code()) && ledger.pendingHybridMedicalTx().isPresent()
                        && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 0,
                "unobservable after snapshot (null) keeps the tx PENDING without credit");
        ActionResult rU2 = c3.completeMedicalUse(unobservable.txId(), MedicalUseSnapshot.unobservable("bandage", 1));
        check(Era1C3Engine.CODE_UNOBSERVABLE_PENDING.equals(rU2.code()) && ledger.pendingHybridMedicalTx().isPresent()
                        && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 0,
                "failed infection read after the use keeps the tx PENDING (never treated as cured/healthy)");
        // With the before snapshot still retained, an eventually observable after-state resolves the same tx once
        ActionResult rU3 = c3.completeMedicalUse(unobservable.txId(), new MedicalUseSnapshot("bandage", 1, true, 120));
        check(rU3.credited() && rU3.delta() == 16 && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 16
                        && ledger.pendingHybridMedicalTx().isEmpty(),
                "later observable differential resolves the retained PENDING tx exactly once (+16)");
        check("MEDICAL_TX_NOT_FOUND".equals(c3.completeMedicalUse(unobservable.txId(), new MedicalUseSnapshot("bandage", 0, true, 120)).code()),
                "resolved PENDING tx cannot be replayed");

        // Antibiotics stage 3-4 fever regression (remaining rises) is effective; cure is effective
        Era1C3Engine.MedicalUseReservation abx = c3.beginMedicalUse(QA1, new MedicalUseSnapshot("antibiotics", 1, true, 100), W, 63_000L);
        ActionResult r2 = c3.completeMedicalUse(abx.txId(), new MedicalUseSnapshot("antibiotics", 0, true, 330));
        check(r2.credited() && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 32, "antibiotics fever regression +16");

        // z_antidote on a non-infected "before" can never be reserved (empty credit impossible)
        check("NOT_INFECTED_NO_EFFECT".equals(c3.beginMedicalUse(QA2, new MedicalUseSnapshot("z_antidote", 1, false, 0), W, 64_000L).denial().code()),
                "antidote on healthy player rejected");

        Era1C3Engine.MedicalUseReservation anti = c3.beginMedicalUse(QA2, new MedicalUseSnapshot("z_antidote", 1, true, 200), W, 65_000L);
        ActionResult r3 = c3.completeMedicalUse(anti.txId(), new MedicalUseSnapshot("z_antidote", 0, false, 0));
        check(r3.credited() && ledger.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 48, "z_antidote cure +16 completes hybrid goal");
        check(ledger.currentActiveStage(3) == 4, "C3 advanced to stage 4");
        check("STAGE_NOT_OPEN".equals(c3.beginMedicalUse(QA2, new MedicalUseSnapshot("bandage", 1, true, 50), W, 66_000L).denial().code()),
                "medical lane closed once hybrid goal is full");

        // Pure differential helper (documents the frozen contract independently of the ledger)
        check(!Era1C3Engine.isEffectiveMedicalUse("bandage", new MedicalUseSnapshot("bandage", 1, false, 0), new MedicalUseSnapshot("bandage", 0, false, 0)),
                "bandage on healthy state is not effective");
        check(!Era1C3Engine.isEffectiveMedicalUse("z_antidote", new MedicalUseSnapshot("z_antidote", 1, true, 50), new MedicalUseSnapshot("z_antidote", 1, true, 0)),
                "state change without consumption is not effective");
        check(Era1C3Engine.isEffectiveMedicalUse("antibiotics", new MedicalUseSnapshot("antibiotics", 2, true, 50), new MedicalUseSnapshot("antibiotics", 1, false, 0)),
                "antibiotics cure is effective");
        check(!Era1C3Engine.isEffectiveMedicalUse("antibiotics", new MedicalUseSnapshot("antibiotics", 2, true, 50), MedicalUseSnapshot.unobservable("antibiotics", 1)),
                "unobservable snapshot is never effective");
        check(!Era1C3Engine.isEffectiveMedicalUse("z_antidote", new MedicalUseSnapshot("z_antidote", 2, true, 50), new MedicalUseSnapshot("z_antidote", 1, true, 50)),
                "antidote without cure is not effective");

        // --- Stage 4: triage facility verify + seal kit + medic sign-off -> C4 ---
        check("FOREIGN_PRIVATE_CLAIM".equals(c3.precheckTriageVerify(QA2, W, -198, 70, -198, 70_000L).denial().code()),
                "triage verify in foreign claim rejected");
        check("UNREGISTERED_LOCATION".equals(c3.precheckTriageVerify(QA1, W, 0, 70, 0, 71_000L).denial().code()),
                "triage verify in unregistered wilderness rejected");
        FacilityPrecheck own = c3.precheckTriageVerify(QA1, W, -198, 70, -198, 74_000L);
        check(own.allowed() && own.scope().kind() == ScopeKind.OWN_CLAIM, "own claim triage precheck allowed");
        check("THROTTLED".equals(c3.precheckTriageVerify(QA1, W, -198, 70, -198, 74_500L).denial().code()), "triage verify throttled (<2s)");
        check(c3.columnMatchesTriageScope(own.scope(), W, -196, 70, -198, QA1), "same-claim column accepted");
        check(!c3.columnMatchesTriageScope(own.scope(), W, -195, 70, -198, QA1), "adjacent foreign claim column rejected");
        check(!c3.columnMatchesTriageScope(own.scope(), W, -201, 70, -198, QA1), "adjacent wilderness column rejected");
        FacilityPrecheck pub = c3.precheckTriageVerify(QA2, W, 1040, 70, 1040, 80_000L);
        check(pub.allowed() && pub.scope().kind() == ScopeKind.PUBLIC_ZONE, "registered public triage zone precheck allowed");
        check(c3.columnMatchesTriageScope(pub.scope(), W, 1041, 70, 1040, QA2), "public zone column accepted");
        check(!c3.columnMatchesTriageScope(pub.scope(), W, 1060, 70, 1040, QA2), "column outside public zone rejected");
        check("MISSING_COMPONENTS".equals(c3.completeTriageVerify(QA1, own.scope(), W, -198, 70, -198,
                Map.of("CAMPFIRE", 1, "CRAFTING_TABLE", 1)).code()), "missing WHITE_BED rejected");
        check(c3.completeTriageVerify(QA2, pub.scope(), W, 1040, 70, 1040,
                Map.of("CAMPFIRE", 1, "CRAFTING_TABLE", 1, "WHITE_BED", 1)).credited(), "triage facility verified in public zone");
        check(!c3.completeTriageVerify(QA1, own.scope(), W, -198, 70, -198,
                Map.of("CAMPFIRE", 1, "CRAFTING_TABLE", 1, "WHITE_BED", 1)).credited(), "repeat triage verify rejected");

        inv.put(QA1, "PAPER", 8);
        inv.put(QA1, "GLISTERING_MELON_SLICE", 1);
        check(c3.onDonate(QA1, "seal_kit_glistering_melon_slice", 1, inv).credited(), "seal kit reagent delivered");

        check("NOT_WHITELISTED".equals(c3.onNpcInteract(OUTSIDER, true, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID,
                W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5).code()), "outsider cannot sign off");
        // Audited donation reconcile on C3 refuses non-whitelisted players (seeded directly on the ledger)
        check(ledger.reserveDonationTx("outsider-c3-don", 3, "c3_deliver_seal_kit_paper", OUTSIDER, 1).isPresent(),
                "seeded outsider pending donation on C3");
        check("NON_WHITELISTED_PLAYER".equals(c3.reconcilePendingDonation("outsider-c3-don", true).code()),
                "C3 donation reconcile refuses non-whitelisted player");
        check(ledger.resolveDonationTx("outsider-c3-don", false) && ledger.goalCount(3, "c3_deliver_seal_kit_paper") == 0,
                "cleanup outsider donation without credit");
        check(c3.onDonate(QA1, "seal_kit_paper", 8, inv).credited(), "seal kit paper delivered");
        ActionResult signoff = c3.onNpcInteract(QA1, true, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID,
                W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5);
        check(signoff.credited() && signoff.chapterCompleted() && signoff.c2Opened(), "C3 completed and C4 opened atomically");
        check(ledger.isChapterCompleted(3) && ledger.isChapterOpen(4) && ledger.hasFrozenContentBinding(4), "C3 COMPLETED, bound C4 OPEN");
        check(ledger.currentEra() == 0 && ledger.eraTransitionState() == EraTransitionState.NONE, "no era advance before C4 (era 0, no transition)");
        FrozenChapterContentSnapshot c4Snap = Era1JsonLoader.decodeFrozenChapterFromLedger(ledger, 4).orElseThrow();
        check(c4Snap.chapter().chapterId() == 4 && c4Snap.chapter().chapterCode().equals("era1_c4_first_signal"),
                "frozen C4 JSON decodes (C4 runtime intentionally not implemented here)");
        check(!c3.onNpcInteract(QA1, true, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID,
                W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5).credited(), "repeat sign-off rejected after completion");
        check(!c3.recoverC4IfC3Completed() && ledger.isChapterOpen(4), "C4 open is idempotent");

        Path dataDir = s.dataDir();
        UnifiedRewardCatalog catalog = UnifiedRewardCatalog.openReadOnly(
                s.boot().activeFacade(), dataDir, dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"));
        check(catalog.entriesForPlayer(QA1).stream().anyMatch(e -> e.sourceKind() == RewardSourceKind.SEASON_CHAPTER
                && "s-c3".equals(e.shortToken()) && e.effectiveStatus() == ReceiptStatus.AVAILABLE), "QA1 s-c3 typed reward AVAILABLE");
        check(catalog.entriesForPlayer(QA2).stream().anyMatch(e -> e.sourceKind() == RewardSourceKind.SEASON_CHAPTER
                && "s-c3".equals(e.shortToken()) && e.effectiveStatus() == ReceiptStatus.AVAILABLE), "QA2 s-c3 typed reward AVAILABLE");
        s.boot().close();

        try (var reboot = SeasonPluginGate.evaluateStartup(s.serverRoot(), 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonLedger reopened = reboot.activeFacade().seasonLedger().orElseThrow();
            Era1C3Engine again = new Era1C3Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            check(reopened.isChapterCompleted(3) && reopened.isChapterOpen(4) && reopened.currentEra() == 0,
                    "cold restart preserves C3 DONE & C4 OPEN & era 0");
            check(!again.wasC4RecoveredOnInit(), "C4 recovery idempotent across cold restart");
        }
    }

    // ------------------------------------------------------------------ 3. Kill-only track, mixed tracks, optional variant

    private static void testKillOnlyMixedTracksAndOptionalVariant(Path dir) throws Exception {
        // Kill-only: medical native operator explicitly blocked, 16 real kills complete the hybrid goal
        OpenC3 k = openC3(dir.resolve("kill-only"), "qa-mig-c3k", "qa-era1-c3k", false);
        Era1C3Engine c3 = k.c3();
        reachStage3(c3);
        check(!c3.isMedicalNativeEnabled(), "medical native operator disabled in this scenario");
        Era1C3Engine.MedicalUseReservation blocked = c3.beginMedicalUse(QA1, new MedicalUseSnapshot("bandage", 2, true, 120), W, 1_000L);
        check(!blocked.reserved() && "MEDICAL_NATIVE_OPERATOR_BLOCKED".equals(blocked.denial().code())
                        && k.ledger().pendingHybridMedicalTx().isEmpty(),
                "unverified native medical operator is explicitly blocked without reserving");
        long now = 100_000L;
        check("NON_DIRECT_PLAYER_KILL".equals(c3.onHybridKill(QA1, UUID.randomUUID(), W, true, false, false,
                "FALL", 20.0, 20.0, 20.0, now - 100, now).code()), "fall kill rejected on hybrid track");
        check("INVALID_MOB".equals(c3.onHybridKill(QA1, UUID.randomUUID(), W, true, true, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, now - 100, now).code()), "defense event mob rejected on hybrid track");
        check("INVALID_MOB".equals(c3.onHybridKill(QA1, UUID.randomUUID(), W, false, false, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, now - 100, now).code()), "non-managed zombie rejected on hybrid track");
        check("INSUFFICIENT_PLAYER_DAMAGE".equals(c3.onHybridKill(QA1, UUID.randomUUID(), W, true, false, false,
                "ENTITY_ATTACK", 4.0, 9.0, 20.0, now - 100, now).code()), "kill with <50% player damage rejected");
        check("STALE_COMBAT_RECORD".equals(c3.onHybridKill(QA1, UUID.randomUUID(), W, true, false, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, now - 60_000, now).code()), "stale combat record rejected");
        check("NOT_WHITELISTED".equals(c3.onHybridKill(OUTSIDER, UUID.randomUUID(), W, true, false, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, now - 100, now).code()), "outsider kill rejected");
        ActionResult first = c3.onHybridKill(QA1, UUID.randomUUID(), W, true, false, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, now - 100, now);
        check(first.credited() && first.delta() == 3, "first hybrid kill +3");
        Era1C3Engine.HybridTrackContract after1 = c3.hybridContract();
        check(after1.current() == 3 && after1.remaining() == 45 && after1.killEventsStillCreditable() == 15,
                "contract after 1 kill: remaining 45, 15 kills still creditable");
        for (int i = 2; i <= 16; i++) {
            UUID killer = (i % 2 == 0) ? QA2 : QA1;
            check(c3.onHybridKill(killer, UUID.randomUUID(), W, true, false, false,
                    "ENTITY_ATTACK", 15.0, 15.0, 20.0, now - 100, now).credited(), "hybrid kill " + i);
        }
        check(k.ledger().goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 48 && k.ledger().currentActiveStage(3) == 4,
                "16 kills alone complete the 48 target (any-track contract)");
        check("STAGE_NOT_OPEN".equals(c3.onHybridKill(QA1, UUID.randomUUID(), W, true, false, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, now - 100, now).code()), "kill after target reached rejected");
        k.boot().close();

        // Mixed: 1 medical (16) + 10 kills (30) = 46, the 11th kill is clamped to +2 -> exactly 48
        OpenC3 m = openC3(dir.resolve("mixed"), "qa-mig-c3m", "qa-era1-c3m", true);
        Era1C3Engine mc = m.c3();
        reachStage3(mc);
        Era1C3Engine.MedicalUseReservation med = mc.beginMedicalUse(QA1, new MedicalUseSnapshot("bandage", 2, true, 120), W, 1_000L);
        check(mc.completeMedicalUse(med.txId(), new MedicalUseSnapshot("bandage", 1, true, 120)).credited(), "mixed: medical +16");
        for (int i = 1; i <= 10; i++) {
            check(mc.onHybridKill(QA2, UUID.randomUUID(), W, true, false, false,
                    "PROJECTILE", 20.0, 20.0, 20.0, 99_900L, 100_000L).credited(), "mixed: kill " + i + " +3");
        }
        Era1C3Engine.HybridTrackContract mix = mc.hybridContract();
        check(mix.current() == 46 && mix.remaining() == 2 && mix.killEventsStillCreditable() == 1 && mix.medicalEventsStillCreditable() == 1,
                "mixed contract at 46: one more kill or one more medical use closes the gap");
        ActionResult last = mc.onHybridKill(QA1, UUID.randomUUID(), W, true, false, false,
                "ENTITY_ATTACK", 20.0, 20.0, 20.0, 99_900L, 100_000L);
        check(last.credited() && last.delta() == 2 && m.ledger().goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 48,
                "clamped final kill credits exactly the remaining 2 (no overflow)");
        m.boot().close();

        // Optional variant sample (never blocks the chapter)
        OpenC3 o = openC3(dir.resolve("variant"), "qa-mig-c3v", "qa-era1-c3v", false);
        Era1C3Engine oc = o.c3();
        check("UNRECOGNIZED_VARIANT".equals(oc.onOptionalVariantKill(QA1, UUID.randomUUID(), W, "NORMAL",
                true, false, false, "ENTITY_ATTACK", 20.0, 20.0, 20.0, 900L, 1_000L).code()), "NORMAL zombie is not a sample");
        check("NON_DIRECT_PLAYER_KILL".equals(oc.onOptionalVariantKill(QA1, UUID.randomUUID(), W, "NURSE",
                true, false, false, "FIRE", 20.0, 20.0, 20.0, 900L, 1_000L).code()), "burned sample rejected");
        check(oc.onOptionalVariantKill(QA1, UUID.randomUUID(), W, "NURSE",
                true, false, false, "ENTITY_ATTACK", 20.0, 20.0, 20.0, 900L, 1_000L).credited(), "NURSE sample credited");
        check(!oc.onOptionalVariantKill(QA2, UUID.randomUUID(), W, "SPITTER",
                true, false, false, "ENTITY_ATTACK", 20.0, 20.0, 20.0, 900L, 1_000L).credited(), "optional sample target is 1");
        check(o.ledger().currentActiveStage(3) == 1, "optional sample does not advance the mandatory stage");
        o.boot().close();
    }

    // ------------------------------------------------------------------ 4. Crash recovery & pending reconciliation

    private static void testCrashRecoveryAndPendingReconcile(Path dir) throws Exception {
        // (a) C3 COMPLETED but C4 not yet opened (crash gap) -> cold restart recovers bound C4 idempotently
        OpenC3 s = openC3(dir.resolve("gap"), "qa-mig-c3g", "qa-era1-c3g", true);
        for (var g : s.ledger().frozenRules(3).orElseThrow().goals()) {
            if (!g.mandatory()) continue;
            int rem = g.target() - s.ledger().goalCount(3, g.goalId());
            if (rem <= 0) continue;
            if (g.isHybridGoal()) {
                for (int i = 0; i * SeasonModels.HYBRID_RESCUE_KILL_INCREMENT < rem; i++) {
                    s.ledger().creditHybridKill(3, g.goalId(), QA1, "gap-k" + i, "entity_attack");
                }
            } else if (g.requiresSideEffectTx()) {
                s.ledger().reserveDonationTx("gap-" + g.goalId(), 3, g.goalId(), QA1, rem);
                s.ledger().resolveDonationTx("gap-" + g.goalId(), true);
            } else {
                s.ledger().creditObservation(3, g.goalId(), QA1, "gap-" + g.goalId(), rem);
            }
        }
        check(s.ledger().isChapterCompleted(3) && !s.ledger().isChapterOpen(4), "simulated crash: C3 COMPLETED but C4 NOT OPEN");
        s.boot().close();
        try (var reboot = SeasonPluginGate.evaluateStartup(s.serverRoot(), 25579, true, s.dataDir(),
                s.dataDir().resolve("campaign-v3.properties"), s.dataDir().resolve("p2a-rewards.ledger"))) {
            SeasonLedger reopened = reboot.activeFacade().seasonLedger().orElseThrow();
            Era1C3Engine recovered = new Era1C3Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            check(recovered.wasC4RecoveredOnInit(), "C4 recovered automatically on cold restart");
            check(reopened.isChapterOpen(4) && reopened.hasFrozenContentBinding(4) && reopened.currentEra() == 0,
                    "recovered C4 OPEN with frozen JSON and era==0 (no early era advance)");
            Era1C3Engine second = new Era1C3Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            check(!second.wasC4RecoveredOnInit(), "C4 recovery is idempotent");
        }

        // (b) Pending hybrid medical tx survives a crash, blocks gameplay, and is reconciled by whitelist only
        OpenC3 p = openC3(dir.resolve("pending"), "qa-mig-c3p", "qa-era1-c3p", true);
        reachStage3(p.c3());
        check(p.ledger().reserveHybridMedicalTx("c3-med-crash", 3, Era1C3Engine.HYBRID_GOAL_ID, QA1, "bandage").isPresent(),
                "seeded pending hybrid medical tx (crash between phase 1 and 2)");
        check(p.ledger().reserveHybridMedicalTx("outsider-med-tx", 3, Era1C3Engine.HYBRID_GOAL_ID, OUTSIDER, "bandage").isEmpty(),
                "only one pending tx may exist at a time");
        check(p.ledger().reserveDonationTx("outsider-c3-don", 3, "c3_deliver_dressings_paper", OUTSIDER, 1).isEmpty(),
                "no donation can be reserved while a medical tx is pending");
        p.boot().close();
        try (var reboot = SeasonPluginGate.evaluateStartup(p.serverRoot(), 25579, true, p.dataDir(),
                p.dataDir().resolve("campaign-v3.properties"), p.dataDir().resolve("p2a-rewards.ledger"))) {
            SeasonLedger reopened = reboot.activeFacade().seasonLedger().orElseThrow();
            Era1C3Engine c3 = new Era1C3Engine(reopened, TerritoryPolicy.NO_LANDCLAIM, null, true);
            check(c3.ledger().pendingHybridMedicalTx().map(tx -> tx.txId().equals("c3-med-crash") && tx.amount() == 16).orElse(false),
                    "pending medical tx persisted across cold restart");
            check("LEDGER_BLOCKED".equals(c3.onDonate(QA2, "dressings_paper", 1, new FakeInventory()).code()),
                    "pending medical tx blocks deliveries after restart");
            check(!c3.onHybridKill(QA2, UUID.randomUUID(), W, true, false, false,
                    "ENTITY_ATTACK", 20.0, 20.0, 20.0, 1_000L, 1_100L).credited(), "pending medical tx blocks kill credit after restart");
            check(!c3.recoverC4IfC3Completed() && !reopened.isChapterOpen(4), "C4 never opens while a tx is pending");
            ActionResult noSnap = c3.completeMedicalUse("c3-med-crash", new MedicalUseSnapshot("bandage", 0, true, 120));
            check(Era1C3Engine.CODE_UNOBSERVABLE_PENDING.equals(noSnap.code())
                            && reopened.pendingHybridMedicalTx().isPresent()
                            && reopened.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 0,
                    "phase 2 after restart without the before snapshot stays PENDING (never credited, never blindly released)");
            check(reopened.resolveHybridMedicalTx("c3-med-crash", false), "cleanup QA1 pending tx via audited ledger path");
            // Non-whitelisted pending tx (seeded directly on the ledger) must be refused by the audited path
            check(reopened.reserveHybridMedicalTx("outsider-med-tx", 3, Era1C3Engine.HYBRID_GOAL_ID, OUTSIDER, "bandage").isPresent(),
                    "seeded outsider pending medical tx");
            check("NON_WHITELISTED_PLAYER".equals(c3.reconcilePendingMedical("outsider-med-tx", true).code()),
                    "medical reconcile refuses non-whitelisted player");
            check(reopened.pendingHybridMedicalTx().isPresent(), "refused reconcile leaves the tx pending");
            check(reopened.resolveHybridMedicalTx("outsider-med-tx", false), "cleanup outsider tx");
            check(reopened.reserveHybridMedicalTx("c3-med-rec", 3, Era1C3Engine.HYBRID_GOAL_ID, QA2, "antibiotics").isPresent(),
                    "seeded QA2 pending medical tx");
            ActionResult rec = c3.reconcilePendingMedical("c3-med-rec", true);
            check(rec.credited() && rec.delta() == 16 && reopened.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 16,
                    "audited reconcile effective=true credits exactly +16 once");
            check(!c3.reconcilePendingMedical("c3-med-rec", true).credited(), "medical reconcile replay rejected");
            check(reopened.reserveHybridMedicalTx("c3-med-rec2", 3, Era1C3Engine.HYBRID_GOAL_ID, QA1, "bandage").isPresent(),
                    "seeded second QA pending medical tx");
            ActionResult rec2 = c3.reconcilePendingMedical("c3-med-rec2", false);
            check(rec2.credited() && rec2.delta() == 0 && reopened.goalCount(3, Era1C3Engine.HYBRID_GOAL_ID) == 16,
                    "audited reconcile ineffective releases the tx without credit");
        }
    }

    // ------------------------------------------------------------------ Fixtures & helpers

    private static final TerritoryPolicy TERRITORY = (w, x, y, z, p) -> {
        if (!W.equals(w)) return FacilityScope.unclaimed();
        if (x >= -200 && x <= -196 && z >= -200 && z <= -196) {
            return QA1.equals(p) ? FacilityScope.ownClaim("qa1:camp") : FacilityScope.foreignClaim();
        }
        return FacilityScope.unclaimed();
    };

    private static OpenC3 openC3(Path dir, String migrationId, String seasonId, boolean medicalNative) throws Exception {
        Path serverRoot = dir.resolve("srv");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT, StandardCharsets.UTF_8);
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        QaEra1C1FixtureBuilder.buildIsolatedEra1C1(
                serverRoot, 25579, dataDir, migrationId, seasonId, W,
                11.5, 72.0, 13.5, -53.0, 76.0, 34.0, 59.0, 62.0, 43.0);
        var boot = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"));
        SeasonLedger ledger = boot.activeFacade().seasonLedger().orElseThrow();
        Era1C1Engine c1 = new Era1C1Engine(ledger, TERRITORY, "aaaaaaaa-1000-4000-8000-000000000001",
                new double[]{84.0, 64.0, 39.0}, new double[]{-53.0, 76.0, 34.0});
        completeC1(c1);
        Era1C2Engine c2 = new Era1C2Engine(ledger, TERRITORY, "aaaaaaaa-1000-4000-8000-000000000001", Map.of());
        completeC2(c2);
        check(ledger.isChapterCompleted(2) && ledger.isChapterOpen(3) && ledger.hasFrozenContentBinding(3),
                "C1 -> C2 completed, bound C3 open (" + seasonId + ")");
        return new OpenC3(boot, ledger, new Era1C3Engine(ledger, TERRITORY, MEDIC_NPC_ID, medicalNative), serverRoot, dataDir);
    }

    /** Completes C3 stage 1 + stage 2 legitimately so the hybrid rescue stage is open. */
    private static void reachStage3(Era1C3Engine c3) {
        check(c3.onNpcInteract(QA1, true, "TEST_ONLY_MEDIC_NPC", MEDIC_NPC_ID, W, 1000.5, 70.0, 1000.5, 1001.0, 70.0, 1000.5).credited(),
                "reachStage3: medic order");
        check(c3.onTriageReconVisit(QA1, W, 1030.0, 70.0, 1030.0, 10_000L).credited(), "reachStage3: recon");
        FakeInventory inv = new FakeInventory();
        inv.put(QA1, "PAPER", 24);
        inv.put(QA1, "GLASS_BOTTLE", 12);
        inv.put(QA1, "WHITE_WOOL", 4);
        inv.put(QA1, "GLISTERING_MELON_SLICE", 2);
        inv.put(QA1, "HONEY_BOTTLE", 1);
        check(c3.onDonate(QA1, "dressings_paper", 24, inv).credited(), "reachStage3: paper");
        check(c3.onDonate(QA1, "dressings_glass_bottle", 12, inv).credited(), "reachStage3: glass bottle");
        check(c3.onDonate(QA1, "dressings_white_wool", 4, inv).credited(), "reachStage3: wool");
        check(c3.onDonate(QA1, "reagents_glistering_melon_slice", 2, inv).credited(), "reachStage3: melon");
        check(c3.onDonate(QA1, "reagents_honey_bottle", 1, inv).credited(), "reachStage3: honey");
        check(c3.ledger().currentActiveStage(3) == 3, "reachStage3: hybrid stage open");
    }

    private static void completeC1(Era1C1Engine c1) {
        String id = "aaaaaaaa-1000-4000-8000-000000000001";
        check(c1.onNpcInteract(QA1, true, "npc_survivor_liaison", id, W, 11.5, 72.0, 13.5, 11.5, 72.0, 13.5).credited(), "C1 brief");
        FacilityPrecheck pre = c1.precheckFacilityVerify(QA1, W, 11, 72, 13, 1_000L);
        check(pre.allowed() && c1.completeFacilityVerify(QA1, pre.scope(), W, 11, 72, 13,
                Map.of("CRAFTING_TABLE", 1, "FURNACE", 1, "CHEST", 2, "WHITE_BED", 1)).credited(), "C1 shelter");
        for (int i = 0; i < 12; i++) {
            check(c1.onBlockPlace(QA2, "OAK_FENCE", W, -53 + (i % 6), 76, 34 + (i / 6)).credited(), "C1 fence " + i);
        }
        FakeInventory inv = new FakeInventory();
        inv.put(QA1, "TORCH", 24);
        inv.put(QA2, "OAK_PLANKS", 32);
        inv.put(QA2, "COAL", 16);
        inv.put(QA1, "BREAD", 12);
        check(c1.onDonate(QA1, "torches", 24, inv).credited(), "C1 torches");
        check(c1.onDonate(QA2, "planks", 32, inv).credited(), "C1 planks");
        check(c1.onDonate(QA2, "coal", 16, inv).credited(), "C1 coal");
        check(c1.onDonate(QA1, "bread", 12, inv).credited(), "C1 bread");
        for (int k = 0; k < 12; k++) {
            check(c1.onCombatKill(QA1, UUID.randomUUID(), W, true, false, false,
                    "ENTITY_ATTACK", 20.0, 20.0, 20.0, 5_000L, 5_500L).credited(), "C1 kill " + k);
        }
        check(c1.onNpcInteract(QA2, true, "npc_survivor_liaison", id, W, 11.5, 72.0, 13.5, 11.5, 72.0, 13.5).c2Opened(), "C1 debrief -> C2 open");
    }

    private static void completeC2(Era1C2Engine c2) {
        String id = "aaaaaaaa-1000-4000-8000-000000000001";
        check(c2.onNpcInteract(QA1, true, "npc_survivor_liaison", id, W, 11.5, 72.0, 13.5, 12.0, 72.0, 13.5).credited(), "C2 order");
        c2.recordTeleport(QA1, 20_000L);
        check(c2.onDockLandmarkVisit(QA1, W, 84.0, 64.0, 39.0, true, 27_000L).credited(), "C2 dock");
        for (int i = 0; i < 32; i++) {
            check(c2.onMatureCropBreak(QA1, true, "WHEAT", 7, 7, W, 10, 70, 10, "w" + i, 50_000L + i * 2_000L).credited(), "C2 wheat " + i);
        }
        for (int i = 0; i < 16; i++) {
            check(c2.onMatureCropBreak(QA2, true, "POTATOES", 7, 7, W, 12, 70, 10, "p" + i, 200_000L + i * 2_000L).credited(), "C2 potato " + i);
            check(c2.onMatureCropBreak(QA2, true, "CARROTS", 7, 7, W, 14, 70, 10, "c" + i, 200_000L + i * 2_000L).credited(), "C2 carrot " + i);
        }
        FakeInventory inv = new FakeInventory();
        inv.put(QA1, "BREAD", 24);
        inv.put(QA2, "BAKED_POTATO", 24);
        inv.put(QA1, "COOKED_BEEF", 16);
        check(c2.onDonate(QA1, "bread", 24, inv).credited(), "C2 bread");
        check(c2.onDonate(QA2, "baked_potato", 24, inv).credited(), "C2 baked potato");
        check(c2.onDonate(QA1, "cooked_beef", 16, inv).credited(), "C2 beef");
        FacilityPrecheck pre = c2.precheckGranaryVerify(QA1, W, -198, 70, -198, 400_000L);
        check(pre.allowed() && c2.completeGranaryVerify(QA1, pre.scope(), W, -198, 70, -198,
                Map.of("BARREL", 2, "COMPOSTER", 1, "FURNACE", 1)).credited(), "C2 granary");
        inv.put(QA2, "BARREL", 2);
        inv.put(QA2, "OAK_PLANKS", 24);
        inv.put(QA1, "TORCH", 16);
        check(c2.onDonate(QA2, "barrel", 2, inv).credited(), "C2 barrel");
        check(c2.onDonate(QA2, "planks", 24, inv).credited(), "C2 planks");
        check(c2.onDonate(QA1, "torches", 16, inv).credited(), "C2 torch");
        for (int k = 0; k < 12; k++) {
            UUID killer = (k % 2 == 0) ? QA2 : QA1;
            check(c2.onCombatKill(killer, UUID.randomUUID(), W, true, false, false,
                    "ENTITY_ATTACK", 15.0, 15.0, 20.0, 499_500L, 500_000L).credited(), "C2 kill " + k);
        }
        check(c2.onNpcInteract(QA2, true, "npc_survivor_liaison", id, W, 11.5, 72.0, 13.5, 12.0, 72.0, 13.5).c2Opened(), "C2 accept -> C3 open");
    }

    private static void completeChapterOnLedger(SeasonLedger sl, int ch, io.wasteland.progression.season.SeasonModels.FrozenChapterRules rules) {
        for (var g : rules.goals()) {
            if (!g.mandatory()) continue;
            if (g.requiresSideEffectTx()) {
                sl.reserveDonationTx("p" + ch + "-" + g.goalId(), ch, g.goalId(), QA1, g.target());
                sl.resolveDonationTx("p" + ch + "-" + g.goalId(), true);
            } else {
                sl.creditObservation(ch, g.goalId(), QA1, "p" + ch + "-" + g.goalId(), g.target());
            }
        }
    }

    private static class FakeInventory implements DonationInventoryGateway {
        final Map<String, Integer> stock = new HashMap<>();
        void put(UUID p, String mat, int amt) { stock.merge(p + "|" + mat, amt, Integer::sum); }
        @Override public int countPlainMaterial(UUID p, String mat) { return stock.getOrDefault(p + "|" + mat, 0); }
        @Override public boolean debitAndSave(UUID p, String mat, int amt) throws UncertainDebitException {
            int have = countPlainMaterial(p, mat);
            if (have < amt) return false;
            stock.put(p + "|" + mat, have - amt);
            return true;
        }
    }

    /** Gateway whose next debit reports "inventory changed before debit" (deterministic abort, nothing consumed). */
    private static final class FailOnceInventory extends FakeInventory {
        boolean failNextDebit = true;
        @Override public boolean debitAndSave(UUID p, String mat, int amt) throws UncertainDebitException {
            if (failNextDebit) {
                failNextDebit = false;
                return false;
            }
            return super.debitAndSave(p, mat, amt);
        }
    }

    /** Gateway simulating an uncertain inventory write: throws after reservation, consumes nothing verifiable. */
    private static final class UncertainInventory extends FakeInventory {
        @Override public boolean debitAndSave(UUID p, String mat, int amt) throws UncertainDebitException {
            throw new UncertainDebitException("simulated uncertain save", null);
        }
    }
}
