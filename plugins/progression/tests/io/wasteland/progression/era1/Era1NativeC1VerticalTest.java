package io.wasteland.progression.era1;

import io.wasteland.progression.NativeEra1C1Service;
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
 * Pure/native-boundary vertical slice & pre-QA hardening test suite for 20-era1-native-c1-candidate.
 * Distinct from live Paper client QA (Root runs actual FancyNpcs/LandClaim/xApocalypse client verification).
 */
public final class Era1NativeC1VerticalTest {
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
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("era1-c1-native-test");
        Path prodJson = args.length > 1 ? Path.of(args[1]) : Path.of("resources", Era1Catalog.DEFAULT_CONTENT_JSON);
        Files.createDirectories(tmpDir);

        testQaNativeC1GateAndFixtureSafety(tmpDir.resolve("gate"));
        testProductionRefusalAndTranslationKeys(tmpDir.resolve("prod-refusal"), prodJson);
        testFullC1VerticalSliceAndHardening(tmpDir.resolve("vertical"));
        testDonationAbortUncertainAndWhitelistReconcile(tmpDir.resolve("donate-fault"));
        testC1CompletedC2UnopenedCrashRecoveryAndExactNpcId(tmpDir.resolve("crash-recovery"));

        System.out.println("ERA1_NATIVE_C1_VERTICAL_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------ 1. QA Gate & Fixture CLI Safety

    private static void testQaNativeC1GateAndFixtureSafety(Path dir) throws Exception {
        Path serverRoot = dir.resolve("server-root");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        check(SeasonPluginGate.isQaEra1C1NativeAuthorized(serverRoot, 25579, "127.0.0.1", true, true, true),
                "qa-era1-c1-native authorized when all 6 conditions hold");
        check(!SeasonPluginGate.isQaEra1C1NativeAuthorized(serverRoot, 25579, "127.0.0.1", true, true, false),
                "qa-era1-c1-native denied when flag false");
        check(!SeasonPluginGate.isQaEra1C1NativeAuthorized(serverRoot, 25579, "127.0.0.1", true, false, true),
                "qa-era1-c1-native denied when qa-season-mutations false");
        check(!SeasonPluginGate.isQaEra1C1NativeAuthorized(serverRoot, 25565, "127.0.0.1", true, true, true),
                "qa-era1-c1-native denied on non-25579 port");
        check(!SeasonPluginGate.isQaEra1C1NativeAuthorized(serverRoot, 25579, "0.0.0.0", true, true, true),
                "qa-era1-c1-native denied on non-loopback bind");

        Path nonEmpty = serverRoot.resolve("plugins/NonEmpty");
        Files.createDirectories(nonEmpty);
        Files.writeString(nonEmpty.resolve("keep.txt"), "do-not-overwrite", StandardCharsets.UTF_8);
        expectThrows(IllegalStateException.class,
                () -> QaEra1C1FixtureBuilder.buildIsolatedEra1C1(serverRoot, 25579, nonEmpty, "mig-1", "qa-c1"),
                "QaEra1C1FixtureBuilder refuses non-empty dir");

        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        var built = QaEra1C1FixtureBuilder.buildIsolatedEra1C1(
                serverRoot, 25579, dataDir, "qa-mig-c1", "qa-season-c1");
        check(built.c1CombinedBindingHash().length() == 64, "built fixture has 64-hex combinedBindingHash");
        check(Files.isRegularFile(dataDir.resolve("active-season.pointer")), "RESUMED pointer created");
    }

    // ------------------------------------------------------------------ 2. Production Refusal & Translation Keys

    private static void testProductionRefusalAndTranslationKeys(Path dir, Path prodJson) throws Exception {
        Files.createDirectories(dir);
        Era1Manifest prod = Era1Catalog.loadProductionCandidateManifest(prodJson);
        CompiledEra1Bundle prodBundle = Era1Compiler.compile(prod);
        check(!prodBundle.report().activationAllowed(), "prod activationAllowed=false");
        check(prodBundle.report().blockers().size() == 7, "prod still has 7 unauthorized site blockers");

        Path prodLedgerPath = dir.resolve("prod-refuse.ledger");
        try (SeasonLedger sl = SeasonLedger.createNew(prodLedgerPath, prod.seasonId(), prodBundle.frozenRulesFor(1))) {
            expectThrows(IllegalStateException.class,
                    () -> new Era1C1Engine(sl, TerritoryPolicy.NO_LANDCLAIM),
                    "Era1C1Engine refuses PRODUCTION_CANDIDATE snapshot");
        }

        check("block.minecraft.torch".equals(NativeEra1C1Service.vanillaTranslationKey("TORCH")), "TORCH key");
        check("block.minecraft.oak_fence".equals(NativeEra1C1Service.vanillaTranslationKey("OAK_FENCE")), "OAK_FENCE key");
        check("block.minecraft.oak_planks".equals(NativeEra1C1Service.vanillaTranslationKey("OAK_PLANKS")), "OAK_PLANKS key");
        check("item.minecraft.coal".equals(NativeEra1C1Service.vanillaTranslationKey("COAL")), "COAL key");
        check("item.minecraft.bread".equals(NativeEra1C1Service.vanillaTranslationKey("BREAD")), "BREAD key");
    }

    // ------------------------------------------------------------------ 3. Full C1 Vertical Slice & Hardening

    private static void testFullC1VerticalSliceAndHardening(Path dir) throws Exception {
        Path serverRoot = dir.resolve("srv");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT, StandardCharsets.UTF_8);
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        QaEra1C1FixtureBuilder.buildIsolatedEra1C1(
                serverRoot, 25579, dataDir, "qa-mig-v1", "qa-c1-vert",
                "wasteland",
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0);

        // Mock TerritoryPolicy with distinct claim IDs and boundary adjacency:
        // - (-200..-196, -200..-196): QA1's own claim "qa1:home"
        // - (-195..-190, -200..-196): QA2's separate claim (foreign to QA1 -> adjacent boundary test!)
        // - (-300..-292, -300..-292): foreign private claim
        // - (-50, 76, 39): foreign private claim inside fence zone boundary
        TerritoryPolicy territory = (w, x, y, z, p) -> {
            if (!"wasteland".equals(w)) return FacilityScope.unclaimed();
            if (x >= -200 && x <= -196 && z >= -200 && z <= -196) {
                return QA1.equals(p) ? FacilityScope.ownClaim("qa1:home") : FacilityScope.foreignClaim();
            }
            if (x >= -195 && x <= -190 && z >= -200 && z <= -196) {
                return QA2.equals(p) ? FacilityScope.ownClaim("qa2:home") : FacilityScope.foreignClaim();
            }
            if (Math.abs(x - (-300)) <= 8 && Math.abs(z - (-300)) <= 8) {
                return FacilityScope.foreignClaim();
            }
            if (x == -50 && y == 76 && z == 39) {
                return FacilityScope.foreignClaim();
            }
            return FacilityScope.unclaimed();
        };

        try (var boot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            check(boot.decision().isSeasonActive(), "SEASON_ACTIVE booted");
            SeasonRuntimeFacade facade = boot.activeFacade();
            SeasonLedger ledger = facade.seasonLedger().orElseThrow();
            Era1C1Engine engine = new Era1C1Engine(ledger, territory);

            // Stage 1 restriction: stage 2 facility precheck denied BEFORE any scan
            check("STAGE_NOT_OPEN".equals(engine.precheckFacilityVerify(QA1, "wasteland", -198, 70, -198, 1000L).denial().code()),
                    "stage 2 facility precheck denied in stage 1");
            check(!engine.onBlockPlace(QA1, "OAK_FENCE", "wasteland", -53, 76, 34).credited(),
                    "stage 2 fence denied in stage 1");
            check(!engine.onCombatKill(QA1, UUID.randomUUID(), "wasteland", true, false, false,
                    "ENTITY_ATTACK", 20.0, 20.0, 20.0, 1000L, 1100L).credited(),
                    "stage 3 kill denied in stage 1");

            // (1) NPC interact: unregistered NpcManager rejected, loose alias rejected, exact siteRefId accepted once
            check("UNREGISTERED_NPC".equals(engine.onNpcInteract(QA1, false, "npc_survivor_liaison", "id1",
                    "wasteland", 11.5, 72.0, 13.5, 12.0, 72.0, 13.5).code()),
                    "unregistered NpcManager event rejected");
            check("UNLINKED_NPC".equals(engine.onNpcInteract(QA1, true, "survivor_liaison", "id1",
                    "wasteland", 11.5, 72.0, 13.5, 12.0, 72.0, 13.5).code()),
                    "loose alias rejected when exact siteRefId expected");
            ActionResult brief = engine.onNpcInteract(QA1, true, "npc_survivor_liaison", "id1",
                    "wasteland", 11.5, 72.0, 13.5, 12.5, 72.0, 13.5);
            check(brief.credited() && "c1_npc_brief".equals(brief.goalId()), "Stage 1 NPC brief credited");
            check(ledger.currentActiveStage(1) == 2, "C1 advanced to Stage 2");

            // (2) Facility verify hardening: per-player throttle, per-column same-scope, no-LandClaim check
            FacilityPrecheck pForeign = engine.precheckFacilityVerify(QA1, "wasteland", -300, 70, -300, 10_000L);
            check(!pForeign.allowed() && "FOREIGN_PRIVATE_CLAIM".equals(pForeign.denial().code()),
                    "foreign claim denied at precheck");
            // Immediate retry within 2s -> THROTTLED before scanning
            FacilityPrecheck pThrottle = engine.precheckFacilityVerify(QA1, "wasteland", -198, 70, -198, 10_500L);
            check(!pThrottle.allowed() && "THROTTLED".equals(pThrottle.denial().code()),
                    "rapid repeat verify throttled (<2s)");
            // After 2s cooldown: own claim allowed, and per-column check rejects adjacent foreign/wilderness columns!
            FacilityPrecheck pOwn = engine.precheckFacilityVerify(QA1, "wasteland", -198, 70, -198, 13_000L);
            check(pOwn.allowed() && pOwn.scope().kind() == ScopeKind.OWN_CLAIM, "own claim precheck allowed");
            check(engine.columnMatchesFacilityScope(pOwn.scope(), "wasteland", -196, 70, -198, QA1),
                    "same-claim column accepted");
            check(!engine.columnMatchesFacilityScope(pOwn.scope(), "wasteland", -195, 70, -198, QA1),
                    "adjacent foreign claim column rejected (no cross-boundary borrowing!)");
            check(!engine.columnMatchesFacilityScope(pOwn.scope(), "wasteland", -201, 70, -198, QA1),
                    "adjacent wilderness column rejected (no wilderness borrowing!)");

            // When LandClaim is NOT loaded (NO_LANDCLAIM), private claim is NEVER assumed
            Era1C1Engine noLcEngine = new Era1C1Engine(ledger, TerritoryPolicy.NO_LANDCLAIM);
            FacilityPrecheck pNoLc = noLcEngine.precheckFacilityVerify(QA1, "wasteland", -198, 70, -198, 20_000L);
            check(!pNoLc.allowed() && "UNREGISTERED_LOCATION".equals(pNoLc.denial().code()),
                    "without LandClaimPlugin, arbitrary coordinate is never treated as own private territory");
            // Public zone column rejects adjacent private claim column
            FacilityPrecheck pPub = engine.precheckFacilityVerify(QA2, "wasteland", -53, 76, 34, 20_000L);
            check(pPub.allowed() && pPub.scope().kind() == ScopeKind.PUBLIC_ZONE, "public zone precheck allowed");
            check(!engine.columnMatchesFacilityScope(pPub.scope(), "wasteland", -50, 76, 39, QA2),
                    "public zone scan skips foreign private claim column inside radius");

            // Complete shelter verify inside QA1's own claim
            Map<String, Integer> completeShelter = Map.of("CRAFTING_TABLE", 1, "FURNACE", 1, "CHEST", 2, "WHITE_BED", 1);
            check(engine.completeFacilityVerify(QA1, pOwn.scope(), "wasteland", -198, 70, -198, completeShelter).credited(),
                    "facility verify completed within same-scope own claim");

            // (6) Optional field visit
            engine.recordTeleport(QA1, 10_000L);
            check("TELEPORT_SHORTCUT".equals(engine.onOptionalFieldVisit(QA1, "wasteland", 59.0, 62.0, 43.0, 12_000L).code()),
                    "teleport shortcut blocked");
            check(engine.onOptionalFieldVisit(QA1, "wasteland", 59.0, 62.0, 43.0, 16_000L).credited(),
                    "optional east camp visit credited");

            // (4) Fence placement
            check("FOREIGN_PRIVATE_CLAIM".equals(engine.onBlockPlace(QA2, "OAK_FENCE", "wasteland", -50, 76, 39).code()),
                    "fence in foreign claim denied");
            for (int i = 0; i < 12; i++) {
                check(engine.onBlockPlace(QA2, "OAK_FENCE", "wasteland", -53 + (i % 6), 76, 34 + (i / 6)).credited(),
                        "fence place " + i + " accepted");
            }
            check(!engine.onBlockPlace(QA2, "OAK_FENCE", "wasteland", -53, 76, 34).credited(),
                    "duplicate fence coordinate denied");

            // (3) Material deliveries
            FakeInventory inv = new FakeInventory();
            inv.put(QA1, "TORCH", 30);
            inv.put(QA2, "OAK_PLANKS", 32);
            inv.put(QA2, "COAL", 16);
            inv.put(QA1, "BREAD", 12);
            check(engine.onDonate(QA1, "torches", 30, inv).delta() == 24, "donate torches capped 24");
            check(engine.onDonate(QA2, "planks", null, inv).credited(), "donate planks ok");
            check(engine.onDonate(QA2, "coal", 16, inv).credited(), "donate coal ok");
            check(engine.onDonate(QA1, "bread", 12, inv).credited(), "donate bread ok");
            check(ledger.currentActiveStage(1) == 3, "C1 advanced to Stage 3");

            // (5) Combat kill hardening: environmental finish, stale TTL, 0-damage killer all rejected
            long now = 50_000L;
            check("NON_DIRECT_PLAYER_KILL".equals(engine.onCombatKill(QA1, UUID.randomUUID(), "wasteland",
                    true, false, false, "FIRE_TICK", 18.0, 18.0, 20.0, now - 500, now).code()),
                    "environmental fire finishing blow rejected");
            check("NON_DIRECT_PLAYER_KILL".equals(engine.onCombatKill(QA1, UUID.randomUUID(), "wasteland",
                    true, false, false, "FALL", 18.0, 18.0, 20.0, now - 500, now).code()),
                    "fall finishing blow rejected");
            check("STALE_COMBAT_RECORD".equals(engine.onCombatKill(QA1, UUID.randomUUID(), "wasteland",
                    true, false, false, "ENTITY_ATTACK", 20.0, 20.0, 20.0, now - 35_000L, now).code()),
                    "expired combat damage (>30s) rejected");
            check("INSUFFICIENT_PLAYER_DAMAGE".equals(engine.onCombatKill(QA1, UUID.randomUUID(), "wasteland",
                    true, false, false, "ENTITY_ATTACK", 0.0, 20.0, 20.0, now - 500, now).code()),
                    "direct killer with 0 recorded damage rejected");
            for (int k = 1; k <= 12; k++) {
                UUID killer = (k % 2 == 0) ? QA2 : QA1;
                String cause = (k % 3 == 0) ? "PROJECTILE" : "ENTITY_ATTACK";
                check(engine.onCombatKill(killer, UUID.randomUUID(), "wasteland",
                        true, false, false, cause, 12.0, 15.0, 20.0, now - 500, now).credited(),
                        "direct managed zombie kill " + k + " accepted");
            }

            // Stage 3 final debrief -> C1 completes, C2 opens automatically (era stays 0)
            ActionResult debrief = engine.onNpcInteract(QA2, true, "npc_survivor_liaison", "id1",
                    "wasteland", 11.5, 72.0, 13.5, 12.0, 72.0, 13.5);
            check(debrief.credited() && debrief.chapterCompleted() && debrief.c2Opened(), "C1 completed + C2 opened");
            check(ledger.currentEra() == 0 && ledger.isChapterOpen(2) && ledger.hasFrozenContentBinding(2),
                    "bound C2 open, no era advance");

            UnifiedRewardCatalog catalog = UnifiedRewardCatalog.openReadOnly(
                    facade, dataDir, dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"));
            check(catalog.entriesForPlayer(QA1).stream().anyMatch(
                    e -> e.sourceKind() == RewardSourceKind.SEASON_CHAPTER && "s-c1".equals(e.shortToken())
                            && e.effectiveStatus() == ReceiptStatus.AVAILABLE), "QA1 s-c1 AVAILABLE");
        }
    }

    // ------------------------------------------------------------------ 4. Donation Fault & Whitelist Reconcile

    private static void testDonationAbortUncertainAndWhitelistReconcile(Path dir) throws Exception {
        Path serverRoot = dir.resolve("srv");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT, StandardCharsets.UTF_8);
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        QaEra1C1FixtureBuilder.buildIsolatedEra1C1(serverRoot, 25579, dataDir, "qa-mig-df", "qa-c1-df");

        String outsiderTxId = "outsider-pending-tx";
        try (var boot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonLedger ledger = boot.activeFacade().seasonLedger().orElseThrow();
            Era1C1Engine engine = new Era1C1Engine(ledger, TerritoryPolicy.NO_LANDCLAIM);
            check(engine.onNpcInteract(QA1, true, "npc_survivor_liaison", "id1",
                    "wasteland", 11.5, 72.0, 13.5, 11.5, 72.0, 13.5).credited(), "brief ok");

            // Inject a pending donation for OUTSIDER (non-whitelisted) directly into ledger -> reconcile MUST REFUSE!
            check(ledger.reserveDonationTx(outsiderTxId, 1, "c1_deliver_torches", OUTSIDER, 5).isPresent(),
                    "seeded non-whitelisted pending tx");
            ActionResult refused = engine.reconcilePendingDonation(outsiderTxId, true);
            check(!refused.credited() && "NON_WHITELISTED_PLAYER".equals(refused.code()),
                    "console reconcile refuses non-whitelisted pending donation");
            check(ledger.pendingDonationTx().isPresent(), "non-whitelisted pending tx untouched");
            // Clean it up directly so we can test QA1 uncertain -> cold restart -> whitelisted reconcile
            check(ledger.resolveDonationTx(outsiderTxId, false), "cleanup outsider tx");

            DonationInventoryGateway uncertainGw = new DonationInventoryGateway() {
                @Override public int countPlainMaterial(UUID p, String m) { return 12; }
                @Override public boolean debitAndSave(UUID p, String m, int amt) throws UncertainDebitException {
                    throw new UncertainDebitException("simulated saveData crash", new RuntimeException("disk"));
                }
            };
            check("UNCERTAIN_PENDING".equals(engine.onDonate(QA1, "torches", 12, uncertainGw).code()),
                    "uncertain debit remains pending");
        }

        try (var reboot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonLedger reopened = reboot.activeFacade().seasonLedger().orElseThrow();
            Era1C1Engine engine = new Era1C1Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            String txId = reopened.pendingDonationTx().orElseThrow().txId();
            ActionResult rec = engine.reconcilePendingDonation(txId, true);
            check(rec.credited() && "RECONCILED".equals(rec.code()) && reopened.goalCount(1, "c1_deliver_torches") == 12,
                    "whitelisted QA1 pending donation reconciled after cold restart");
        }
    }

    // ------------------------------------------------------------------ 5. C1-Completed/C2-Unopened Crash Recovery & Exact NPC ID

    private static void testC1CompletedC2UnopenedCrashRecoveryAndExactNpcId(Path dir) throws Exception {
        Path serverRoot = dir.resolve("srv");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT, StandardCharsets.UTF_8);
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        QaEra1C1FixtureBuilder.buildIsolatedEra1C1(serverRoot, 25579, dataDir, "qa-mig-cr", "qa-c1-cr");

        // Test exact NPC UUID/ID binding (prevents same-name spoofing!)
        try (var boot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonLedger ledger = boot.activeFacade().seasonLedger().orElseThrow();
            Era1C1Engine strictNpcEngine = new Era1C1Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, "exact-liaison-uuid-001");
            // Same name "npc_survivor_liaison" with DIFFERENT npcId -> REJECTED!
            check("UNLINKED_NPC".equals(strictNpcEngine.onNpcInteract(QA1, true, "npc_survivor_liaison", "spoofed-uuid-999",
                    "wasteland", 11.5, 72.0, 13.5, 11.5, 72.0, 13.5).code()),
                    "same-name spoofed NPC rejected when exact NPC ID is configured");

            // Now complete C1 directly on SeasonLedger WITHOUT opening C2 (simulating crash between C1 settle and C2 open!)
            ledger.creditObservation(1, "c1_npc_brief", QA1, "cr-1", 1);
            ledger.creditObservation(1, "c1_verify_shelter", QA1, "cr-2", 1);
            ledger.reserveDonationTx("cr-3", 1, "c1_deliver_torches", QA1, 24);
            ledger.resolveDonationTx("cr-3", true);
            ledger.creditObservation(1, "c1_place_fences", QA1, "cr-4", 12);
            ledger.reserveDonationTx("cr-5", 1, "c1_deliver_supplies_oak_planks", QA1, 32);
            ledger.resolveDonationTx("cr-5", true);
            ledger.reserveDonationTx("cr-6", 1, "c1_deliver_supplies_coal", QA1, 16);
            ledger.resolveDonationTx("cr-6", true);
            ledger.reserveDonationTx("cr-7", 1, "c1_deliver_supplies_bread", QA1, 12);
            ledger.resolveDonationTx("cr-7", true);
            ledger.creditObservation(1, "c1_patrol_clear", QA1, "cr-8", 12);
            ledger.creditObservation(1, "c1_npc_debrief", QA1, "cr-9", 1);
            check(ledger.isChapterCompleted(1) && !ledger.isChapterOpen(2),
                    "simulated crash state: C1 COMPLETED but C2 NOT YET OPEN");
        }

        // Cold restart: Era1C1Engine MUST idempotently recover and open bound C2 from frozen C1 metadata!
        try (var reboot = SeasonPluginGate.evaluateStartup(
                serverRoot, 25579, true, dataDir,
                dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"))) {
            SeasonLedger reopened = reboot.activeFacade().seasonLedger().orElseThrow();
            Era1C1Engine recovered = new Era1C1Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            check(recovered.wasC2RecoveredOnInit(), "C2 recovered automatically on cold restart");
            check(reopened.isChapterOpen(2) && reopened.hasFrozenContentBinding(2) && reopened.currentEra() == 0,
                    "recovered C2 is OPEN with verified frozen JSON and era==0");
            // Second init is strictly idempotent
            Era1C1Engine second = new Era1C1Engine(reopened, TerritoryPolicy.NO_LANDCLAIM);
            check(!second.wasC2RecoveredOnInit() && reopened.isChapterOpen(2), "C2 recovery is idempotent");
        }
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
