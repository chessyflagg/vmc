package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1C1Engine.*;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonLedger;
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
 * Targeted pure/native-boundary vertical slice test suite for 26-era1-native-c2-candidate.
 * Distinct from live Paper client QA (Root runs actual non-OP client verification).
 */
public final class Era1NativeC2VerticalTest {
    private static int pass = 0;

    private static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID QA2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID OUTSIDER = UUID.fromString("00000000-0000-4000-8000-00000000dead");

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

    public static void main(String[] args) throws Exception {
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("era1-c2-native-test");
        Path prodJson = args.length > 1 ? Path.of(args[1]) : Path.of("resources", Era1Catalog.DEFAULT_CONTENT_JSON);
        Files.createDirectories(tmpDir);

        testProductionC2Refused(tmpDir.resolve("prod-c2"), prodJson);
        testFullC1ToC2ToC3ProgressionAndAllC2Boundaries(tmpDir.resolve("c1-c2-c3"));
        testC2CrashRecoveryAndDonationReconcile(tmpDir.resolve("c2-crash"));

        System.out.println("ERA1_NATIVE_C2_VERTICAL_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------ 1. Production C2 Refusal

    private static void testProductionC2Refused(Path dir, Path prodJson) throws Exception {
        Files.createDirectories(dir);
        Era1Manifest prod = Era1Catalog.loadProductionCandidateManifest(prodJson);
        CompiledEra1Bundle b = Era1Compiler.compile(prod);
        check(!b.report().activationAllowed() && b.report().blockers().size() == 7,
                "prod still blocked by 7 unauthorized sites");

        Path lp = dir.resolve("prod-c2.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(lp, prod.seasonId(), b.frozenRulesFor(1))) {
            // Complete C1 synthetically just to open prod C2 in test
            for (var g : b.frozenRulesFor(1).goals()) {
                if (!g.mandatory()) continue;
                if (g.requiresSideEffectTx()) {
                    sl.reserveDonationTx("p-" + g.goalId(), 1, g.goalId(), QA1, g.target());
                    sl.resolveDonationTx("p-" + g.goalId(), true);
                } else {
                    sl.creditObservation(1, g.goalId(), QA1, "p-" + g.goalId(), g.target());
                }
            }
            sl.openChapter(b.frozenRulesFor(2));
            expectThrows(IllegalStateException.class,
                    () -> new Era1C2Engine(sl, TerritoryPolicy.NO_LANDCLAIM),
                    "Era1C2Engine refuses PRODUCTION_CANDIDATE snapshot");
        }
    }

    // ------------------------------------------------------------------ 2. Full C1 -> C2 -> C3 Progression

    private static void testFullC1ToC2ToC3ProgressionAndAllC2Boundaries(Path dir) throws Exception {
        Path serverRoot = dir.resolve("srv");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT, StandardCharsets.UTF_8);
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        QaEra1C1FixtureBuilder.buildIsolatedEra1C1(
                serverRoot, 25579, dataDir, "qa-mig-c2", "qa-era1-c2",
                "wasteland",
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0);

        // TerritoryPolicy:
        // - (-200..-196, -200..-196): QA1's own claim "qa1:farm"
        // - (-195..-190, -200..-196): QA2's claim (foreign to QA1)
        // - (-50, 76, 39): foreign claim inside public granary radius
        TerritoryPolicy territory = (w, x, y, z, p) -> {
            if (!"wasteland".equals(w)) return FacilityScope.unclaimed();
            if (x >= -200 && x <= -196 && z >= -200 && z <= -196) {
                return QA1.equals(p) ? FacilityScope.ownClaim("qa1:farm") : FacilityScope.foreignClaim();
            }
            if (x >= -195 && x <= -190 && z >= -200 && z <= -196) {
                return QA2.equals(p) ? FacilityScope.ownClaim("qa2:farm") : FacilityScope.foreignClaim();
            }
            if (x == -50 && y == 76 && z == 39) return FacilityScope.foreignClaim();
            return FacilityScope.unclaimed();
        };

        String boundNpcUuid = "aaaaaaaa-1000-4000-8000-000000000001";
        double[] customDock = {84.0, 64.0, 39.0};
        double[] customGranary = {-53.0, 76.0, 34.0};

        try (var boot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonRuntimeFacade facade = boot.activeFacade();
            SeasonLedger ledger = facade.seasonLedger().orElseThrow();
            Era1C1Engine c1 = new Era1C1Engine(ledger, territory, boundNpcUuid, customDock, customGranary);

            // First complete C1 legitimately through Era1C1Engine so C2 opens with bound frozen JSON!
            completeC1ViaEngine(c1, boundNpcUuid);
            check(ledger.isChapterCompleted(1) && ledger.isChapterOpen(2) && ledger.hasFrozenContentBinding(2),
                    "C1 completed and bound C2 opened automatically");

            Era1C2Engine c2 = new Era1C2Engine(ledger, territory, boundNpcUuid);

            // --- C2 Stage 1: Bound NPC Order + P1 Dock Barrel Landmark + Optional Seed Vault ---
            // Stage 2 crops & stage 3 granary denied during Stage 1
            check(!c2.onMatureCropBreak(QA1, true, "WHEAT", 7, 7, "wasteland", 0, 70, 0, "early-crop", 10_000L).credited(),
                    "Stage 2 crop harvest denied in Stage 1");
            check("STAGE_NOT_OPEN".equals(c2.precheckGranaryVerify(QA1, "wasteland", -198, 70, -198, 10_000L).denial().code()),
                    "Stage 3 granary verify denied in Stage 1");

            // Same-name decoy NPC rejected; exact bound NPC accepted once
            check("UNLINKED_NPC".equals(c2.onNpcInteract(QA1, true, "npc_survivor_liaison", "decoy-0002",
                    "wasteland", 11.5, 72.0, 13.5, 12.0, 72.0, 13.5).code()), "C2 decoy NPC rejected");
            check(c2.onNpcInteract(QA1, true, "npc_survivor_liaison", boundNpcUuid,
                    "wasteland", 11.5, 72.0, 13.5, 12.0, 72.0, 13.5).credited(), "C2 Stage 1 NPC order accepted");

            // Dock landmark: teleport shortcut rejected, absent physical BARREL rejected, valid BARREL accepted once
            c2.recordTeleport(QA1, 20_000L);
            check("TELEPORT_SHORTCUT".equals(c2.onDockLandmarkVisit(QA1, "wasteland", 84.0, 64.0, 39.0, true, 22_000L).code()),
                    "dock visit rejects immediate teleport shortcut (<5s)");
            check("MISSING_PHYSICAL_LANDMARK".equals(c2.onDockLandmarkVisit(QA1, "wasteland", 84.0, 64.0, 39.0, false, 26_000L).code()),
                    "dock visit rejects absent/incorrect physical BARREL");
            check(c2.onDockLandmarkVisit(QA1, "wasteland", 84.0, 64.0, 39.0, true, 27_000L).credited(),
                    "dock visit succeeds with real physical BARREL after walking");
            check(ledger.currentActiveStage(2) == 2, "C2 advanced to Stage 2");
            // Repeat dock visit rejected
            check(!c2.onDockLandmarkVisit(QA2, "wasteland", 84.0, 64.0, 39.0, true, 30_000L).credited(),
                    "repeat dock visit rejected");

            // Optional seed vault separate from mandatory
            FakeInventory inv = new FakeInventory();
            inv.put(QA1, "WHEAT_SEEDS", 8);
            check(c2.onDonate(QA1, "wheat_seeds", 8, inv).credited(), "optional seed vault wheat_seeds accepted");

            // --- C2 Stage 2: Mature Crops (WHEAT 32, POTATOES 16, CARROTS 16) + Rations ---
            // Negative crop checks: immature, non-player (piston/explosion/auto), item name mistaken for block, same-harvest dup
            check("IMMATURE_CROP".equals(c2.onMatureCropBreak(QA1, true, "WHEAT", 5, 7, "wasteland", 10, 70, 10, "imm-1", 40_000L).code()),
                    "immature wheat rejected");
            check("NON_PLAYER_BREAK".equals(c2.onMatureCropBreak(QA1, false, "WHEAT", 7, 7, "wasteland", 10, 70, 10, "piston-1", 40_000L).code()),
                    "piston/explosion/non-player crop break rejected");
            check("STAGE_OR_CROP_NOT_OPEN".equals(c2.onMatureCropBreak(QA1, true, "POTATO", 7, 7, "wasteland", 10, 70, 10, "item-mat", 40_000L).code()),
                    "item name POTATO rejected for block POTATOES");

            // Same physical harvest (<500ms) deduplicated, while genuine replant/regrowth at SAME (10,70,10) >=500ms later SUCCEEDS!
            check(c2.onMatureCropBreak(QA1, true, "WHEAT", 7, 7, "wasteland", 10, 70, 10, "h-w-0", 50_000L).credited(),
                    "wheat harvest 1 at (10,70,10)");
            check("DUPLICATE_PHYSICAL_HARVEST".equals(c2.onMatureCropBreak(QA1, true, "WHEAT", 7, 7, "wasteland", 10, 70, 10, "h-w-dup", 50_100L).code()),
                    "same-tick/duplicate physical harvest at same coord rejected");
            check("DUPLICATE_OR_BLOCKED".equals(c2.onMatureCropBreak(QA1, true, "WHEAT", 7, 7, "wasteland", 10, 70, 10, "h-w-0", 52_000L).code()),
                    "replayed physical harvest receipt rejected durably");
            // Genuine regrown wheat at EXACT SAME coordinate (10,70,10) 3 seconds later succeeds!
            for (int i = 1; i < 32; i++) {
                check(c2.onMatureCropBreak(QA1, true, "WHEAT", 7, 7, "wasteland", 10, 70, 10, "h-w-" + i, 50_000L + i * 2000L).credited(),
                        "regrown wheat harvest " + (i + 1) + " at same coord succeeds (no forever coord lock)");
            }
            for (int i = 0; i < 16; i++) {
                check(c2.onMatureCropBreak(QA2, true, "POTATOES", 7, 7, "wasteland", 12, 70, 10, "h-p-" + i, 200_000L + i * 2000L).credited(),
                        "mature POTATOES harvest " + (i + 1));
                check(c2.onMatureCropBreak(QA2, true, "CARROTS", 7, 7, "wasteland", 14, 70, 10, "h-c-" + i, 200_000L + i * 2000L).credited(),
                        "mature CARROTS harvest " + (i + 1));
            }

            // Rations deliveries
            inv.put(QA1, "BREAD", 24);
            inv.put(QA2, "BAKED_POTATO", 24);
            inv.put(QA1, "COOKED_BEEF", 16);
            check(c2.onDonate(QA1, "bread", 24, inv).credited(), "C2 bread delivered");
            check(c2.onDonate(QA2, "baked_potato", 24, inv).credited(), "C2 baked_potato delivered");
            check(c2.onDonate(QA1, "cooked_beef", 16, inv).credited(), "C2 cooked_beef delivered");
            check(ledger.currentActiveStage(2) == 3, "C2 advanced to Stage 3");

            // --- C2 Stage 3: Granary Facility Verify (per-column scope + throttle) + Crate Deliveries ---
            FacilityPrecheck pOwn = c2.precheckGranaryVerify(QA1, "wasteland", -198, 70, -198, 400_000L);
            check(pOwn.allowed() && pOwn.scope().kind() == ScopeKind.OWN_CLAIM, "granary own claim precheck allowed");
            check("THROTTLED".equals(c2.precheckGranaryVerify(QA1, "wasteland", -198, 70, -198, 400_500L).denial().code()),
                    "granary verify throttled (<2s)");
            check(c2.columnMatchesGranaryScope(pOwn.scope(), "wasteland", -196, 70, -198, QA1), "same claim column ok");
            check(!c2.columnMatchesGranaryScope(pOwn.scope(), "wasteland", -195, 70, -198, QA1),
                    "adjacent foreign claim column rejected (no borrowing!)");
            check(!c2.columnMatchesGranaryScope(pOwn.scope(), "wasteland", -201, 70, -198, QA1),
                    "adjacent wilderness column rejected");

            // Missing 1 barrel rejected; full 2 BARREL + 1 COMPOSTER + 1 FURNACE accepted
            check("MISSING_COMPONENTS".equals(c2.completeGranaryVerify(QA1, pOwn.scope(), "wasteland", -198, 70, -198,
                    Map.of("BARREL", 1, "COMPOSTER", 1, "FURNACE", 1)).code()), "missing 1 barrel rejected");
            check(c2.completeGranaryVerify(QA1, pOwn.scope(), "wasteland", -198, 70, -198,
                    Map.of("BARREL", 2, "COMPOSTER", 1, "FURNACE", 1)).credited(), "granary facility verified");

            // Crate deliveries
            inv.put(QA2, "BARREL", 2);
            inv.put(QA2, "OAK_PLANKS", 24);
            inv.put(QA1, "TORCH", 16);
            check(c2.onDonate(QA2, "barrel", 2, inv).credited(), "C2 barrel delivered");
            check(c2.onDonate(QA2, "planks", 24, inv).credited(), "C2 oak_planks delivered");
            check(c2.onDonate(QA1, "torches", 16, inv).credited(), "C2 torch delivered");
            check(ledger.currentActiveStage(2) == 4, "C2 advanced to Stage 4");

            // --- C2 Stage 4: Managed Zombie Patrol (12) + Final NPC Accept -> C2 Settle & Bound C3 Open ---
            long killNow = 500_000L;
            check("NON_DIRECT_PLAYER_KILL".equals(c2.onCombatKill(QA1, UUID.randomUUID(), "wasteland",
                    true, false, false, "FALL", 20.0, 20.0, 20.0, killNow - 500, killNow).code()),
                    "C2 fall kill rejected");
            for (int k = 1; k <= 12; k++) {
                UUID killer = (k % 2 == 0) ? QA2 : QA1;
                check(c2.onCombatKill(killer, UUID.randomUUID(), "wasteland",
                        true, false, false, "ENTITY_ATTACK", 15.0, 15.0, 20.0, killNow - 500, killNow).credited(),
                        "C2 managed zombie kill " + k);
            }

            ActionResult accept = c2.onNpcInteract(QA2, true, "npc_survivor_liaison", boundNpcUuid,
                    "wasteland", 11.5, 72.0, 13.5, 12.0, 72.0, 13.5);
            check(accept.credited() && accept.chapterCompleted() && accept.c2Opened(),
                    "C2 completed atomically and bound C3 opened");
            check(ledger.currentEra() == 0, "no era advancement until C4 (era remains 0)");
            check(ledger.isChapterCompleted(2) && ledger.isChapterOpen(3) && ledger.hasFrozenContentBinding(3),
                    "C2 COMPLETED, bound C3 OPEN");

            // Verify C2 reward receipt s-c2 immediately AVAILABLE in UnifiedRewardCatalog
            UnifiedRewardCatalog catalog = UnifiedRewardCatalog.openReadOnly(
                    facade, dataDir, dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"));
            check(catalog.entriesForPlayer(QA1).stream().anyMatch(
                    e -> e.sourceKind() == RewardSourceKind.SEASON_CHAPTER && "s-c2".equals(e.shortToken())
                            && e.effectiveStatus() == ReceiptStatus.AVAILABLE), "QA1 s-c2 AVAILABLE");
            check(catalog.entriesForPlayer(QA2).stream().anyMatch(
                    e -> e.sourceKind() == RewardSourceKind.SEASON_CHAPTER && "s-c2".equals(e.shortToken())
                            && e.effectiveStatus() == ReceiptStatus.AVAILABLE), "QA2 s-c2 AVAILABLE");
        }

        // Cold restart verifies C2 COMPLETED + bound C3 OPEN with hybrid_rescue intact
        try (var reboot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonLedger reopened = reboot.activeFacade().seasonLedger().orElseThrow();
            check(reopened.isChapterCompleted(2) && reopened.isChapterOpen(3), "cold restart preserves C2 DONE & C3 OPEN");
            FrozenChapterContentSnapshot c3Snap = Era1JsonLoader.decodeFrozenChapterFromLedger(reopened, 3).orElseThrow();
            check(c3Snap.chapter().chapterId() == 3, "cold restart decodes bound C3 JSON cleanly");
        }
    }

    // ------------------------------------------------------------------ 3. C2 Crash Recovery & Whitelist Reconcile

    private static void testC2CrashRecoveryAndDonationReconcile(Path dir) throws Exception {
        Path serverRoot = dir.resolve("srv");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT, StandardCharsets.UTF_8);
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        QaEra1C1FixtureBuilder.buildIsolatedEra1C1(serverRoot, 25579, dataDir, "qa-mig-c2cr", "qa-c2-cr");

        try (var boot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonLedger ledger = boot.activeFacade().seasonLedger().orElseThrow();
            Era1C1Engine c1 = new Era1C1Engine(ledger, TerritoryPolicy.NO_LANDCLAIM);
            completeC1ViaEngine(c1, null);
            Era1C2Engine c2 = new Era1C2Engine(ledger, TerritoryPolicy.NO_LANDCLAIM);

            // Seed non-whitelisted pending donation on C2 -> reconcile MUST REFUSE
            ledger.creditObservation(2, "c2_npc_order", QA1, "cr2-s1-1", 1);
            ledger.creditObservation(2, "c2_visit_dock_marker", QA1, "cr2-s1-2", 1);
            check(ledger.reserveDonationTx("outsider-c2-tx", 2, "c2_deliver_rations_bread", OUTSIDER, 4).isPresent(),
                    "seeded non-whitelisted C2 pending tx");
            check("NON_WHITELISTED_PLAYER".equals(c2.reconcilePendingDonation("outsider-c2-tx", true).code()),
                    "C2 reconcile refuses non-whitelisted player");
            check(ledger.resolveDonationTx("outsider-c2-tx", false), "cleanup outsider tx");

            // Complete C2 directly on SeasonLedger WITHOUT opening C3 (simulating crash gap!)
            for (var g : ledger.frozenRules(2).orElseThrow().goals()) {
                if (!g.mandatory()) continue;
                int rem = g.target() - ledger.goalCount(2, g.goalId());
                if (rem <= 0) continue;
                if (g.requiresSideEffectTx()) {
                    ledger.reserveDonationTx("cr2-" + g.goalId(), 2, g.goalId(), QA1, rem);
                    ledger.resolveDonationTx("cr2-" + g.goalId(), true);
                } else {
                    ledger.creditObservation(2, g.goalId(), QA1, "cr2-" + g.goalId(), rem);
                }
            }
            check(ledger.isChapterCompleted(2) && !ledger.isChapterOpen(3),
                    "simulated crash state: C2 COMPLETED but C3 NOT YET OPEN");
        }

        // Cold restart: Era1C2Engine MUST idempotently recover and open bound C3!
        try (var reboot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonLedger reopened = reboot.activeFacade().seasonLedger().orElseThrow();
            Era1C2Engine recovered = new Era1C2Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            check(recovered.wasC3RecoveredOnInit(), "C3 recovered automatically on cold restart");
            check(reopened.isChapterOpen(3) && reopened.hasFrozenContentBinding(3) && reopened.currentEra() == 0,
                    "recovered C3 OPEN with frozen JSON and era==0");
            Era1C2Engine second = new Era1C2Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            check(!second.wasC3RecoveredOnInit(), "C3 recovery is idempotent");
        }
    }

    private static void completeC1ViaEngine(Era1C1Engine c1, String npcId) {
        String id = npcId == null ? "id1" : npcId;
        check(c1.onNpcInteract(QA1, true, "npc_survivor_liaison", id,
                "wasteland", 11.5, 72.0, 13.5, 11.5, 72.0, 13.5).credited(), "C1 brief");
        FacilityPrecheck pre = c1.precheckFacilityVerify(QA1, "wasteland", 11, 72, 13, 1000L);
        check(pre.allowed(), "C1 public shelter precheck");
        check(c1.completeFacilityVerify(QA1, pre.scope(), "wasteland", 11, 72, 13,
                Map.of("CRAFTING_TABLE", 1, "FURNACE", 1, "CHEST", 2, "WHITE_BED", 1)).credited(), "C1 shelter");
        for (int i = 0; i < 12; i++) {
            check(c1.onBlockPlace(QA2, "OAK_FENCE", "wasteland", -53 + (i % 6), 76, 34 + (i / 6)).credited(), "C1 fence " + i);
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
            check(c1.onCombatKill(QA1, UUID.randomUUID(), "wasteland", true, false, false,
                    "ENTITY_ATTACK", 20.0, 20.0, 20.0, 5000L, 5500L).credited(), "C1 kill " + k);
        }
        check(c1.onNpcInteract(QA2, true, "npc_survivor_liaison", id,
                "wasteland", 11.5, 72.0, 13.5, 11.5, 72.0, 13.5).c2Opened(), "C1 debrief -> C2 open");
    }

    private static final class FakeInventory implements DonationInventoryGateway {
        private final Map<String, Integer> stock = new HashMap<>();
        void put(UUID p, String mat, int amt) { stock.merge(p + "|" + mat, amt, Integer::sum); }
        @Override public int countPlainMaterial(UUID p, String mat) { return stock.getOrDefault(p + "|" + mat, 0); }
        @Override public boolean debitAndSave(UUID p, String mat, int amt) {
            int have = countPlainMaterial(p, mat);
            if (have < amt) return false;
            stock.put(p + "|" + mat, have - amt);
            return true;
        }
    }
}
