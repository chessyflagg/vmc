package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1C1Engine.*;
import io.wasteland.progression.era1.Era1C4Engine.*;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.TypedChapterRewardModels;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure/native-boundary C4 vertical slice & fail-closed regression suite.
 *
 * <p>This test never claims Paper/Bukkit runtime execution. Root performs the real Paper compile,
 * regression run and non-OP client QA. It exercises the real {@link SeasonLedger} and the frozen C4
 * JSON opened from the same TEST_ONLY content family that C3 opens.
 */
public final class Era1NativeC4VerticalTest {
    private static int pass = 0;

    private static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID QA2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID OUTSIDER = UUID.fromString("00000000-0000-4000-8000-00000000dead");

    private static final String WORLD = "wasteland";
    private static final String BOUND_TERMINAL_ID = "terminal-qa-0001";
    private static final String DEFENSE_GOAL = Era1C4Engine.GOAL_DEFENSE_HOLD;
    private static final String OPTIONAL_GOAL = Era1C4Engine.GOAL_OPT_ZERO_CORE_DAMAGE;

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
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Files.createTempDirectory("era1-c4-native-test");
        Path prodJson = args.length > 1 ? Path.of(args[1]) : Path.of("resources", Era1Catalog.DEFAULT_CONTENT_JSON);
        Files.createDirectories(tmpDir);

        testProductionAndUnfrozenRefusal(tmpDir.resolve("refusal"), prodJson);
        testStage1BindingAndReconBoundaries(tmpDir.resolve("stage1"));
        testRelayScopeAndReadOnlyBoundaries(tmpDir.resolve("relay-scope"));
        testFullC4VerticalSharedScoringAndEraRequest(tmpDir.resolve("full"));
        testDonationAbortUncertainAndReconcile(tmpDir.resolve("donation"));
        testTeamOrderAsyncQueueAndOwnership(tmpDir.resolve("team-order"));
        testDefenseReceiptShapeAndEngineBoundaries(tmpDir.resolve("defense"));
        testOptionalCoreProofAndCoreBreach(tmpDir.resolve("optional-core"));
        testDefenseSharedKillWeightsPersistAcrossRestart(tmpDir.resolve("shared-weights"));
        testColdRestartEraRecovery(tmpDir.resolve("restart"));

        System.out.println("ERA1_NATIVE_C4_VERTICAL_TEST PASS=" + pass);
    }

    // ------------------------------------------------------------------ fixtures & helpers

    private static Era1Manifest syntheticManifest() {
        return Era1Catalog.buildTestOnlySyntheticManifest(
                "TEST_ONLY_era1_c4_engine", 1,
                WORLD, WORLD,
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0,
                84.0, 64.0, 39.0,
                1020.0, 70.0, 1020.0);
    }

    private static SeasonLedger openC4Ledger(Path path) throws Exception {
        Files.createDirectories(path.toAbsolutePath().getParent());
        SeasonLedger ledger = SeasonLedger.createNew(path, SYNTHETIC.seasonId(), SYNTHETIC_BUNDLE.frozenRulesFor(1));
        try {
            for (int ch = 1; ch <= 3; ch++) {
                if (ch > 1) ledger.openChapter(SYNTHETIC_BUNDLE.frozenRulesFor(ch));
                completeMandatoryThroughStage(ledger, ch, Integer.MAX_VALUE);
            }
            ledger.openChapter(SYNTHETIC_BUNDLE.frozenRulesFor(4));
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static void completeC1ToC3(SeasonLedger ledger, CompiledEra1Bundle bundle) {
        for (int ch = 1; ch <= 3; ch++) {
            if (ch > 1) ledger.openChapter(bundle.frozenRulesFor(ch));
            completeMandatoryThroughStage(ledger, ch, Integer.MAX_VALUE);
        }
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
        if (lastStage == Integer.MAX_VALUE && !ledger.isChapterCompleted(chapter)) {
            throw new IllegalStateException("setup chapter did not complete: " + chapter);
        }
    }

    private static void completeStage1ViaEngine(Era1C4Engine engine) {
        check(engine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).credited(), "setup C4 stage1 terminal");
        check(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL, WORLD,
                84.0, 64.0, 39.0, false,
                proof(WORLD, "BARREL", 84, 64, 39), 10_000L).credited(), "setup C4 dock");
        check(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_EAST_CAMP_A, WORLD,
                59.5, 62.0, 43.5, false,
                proof(WORLD, "CHEST", 59, 62, 43), 11_000L).credited(), "setup C4 camp A");
        check(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_EAST_CAMP_B, WORLD,
                77.5, 64.0, 39.5, false,
                proof(WORLD, "OAK_PLANKS", 77, 64, 39), 12_000L).credited(), "setup C4 camp B");
    }

    private static LandmarkPhysicalProof proof(String world, String material, int x, int y, int z) {
        return new LandmarkPhysicalProof(world, true, true, material, x, y, z);
    }

    private static FakeInventory stage2Inventory() {
        FakeInventory inv = new FakeInventory();
        inv.put(QA1, "COPPER_INGOT", 24);
        inv.put(QA1, "REDSTONE", 24);
        inv.put(QA1, "TORCH", 24);
        inv.put(QA2, "IRON_INGOT", 20);
        inv.put(QA2, "GLASS", 16);
        return inv;
    }

    @SuppressWarnings("unused")
    private static void completeStage2ViaEngine(Era1C4Engine engine, SeasonLedger ledger, FakeInventory inv) {
        check(engine.onDonate(QA1, "copper", 24, inv).credited(), "setup C4 copper");
        check(engine.onDonate(QA1, "redstone", 24, inv).credited(), "setup C4 redstone");
        check(engine.onDonate(QA2, "iron", 20, inv).credited(), "setup C4 iron");
        check(engine.onDonate(QA2, "glass", 16, inv).credited(), "setup C4 glass");
        check(engine.onDonate(QA1, "torches", 24, inv).credited(), "setup C4 torch");

        FacilityPrecheck pre = engine.precheckRelayVerify(QA1, WORLD, 1050, 70, 1050, 500_000L);
        check(pre.allowed(), "setup relay precheck");
        Map<String, Integer> counts = new HashMap<>(engine.c4GoalsById()
                .get(Era1C4Engine.GOAL_VERIFY_RELAY_FACILITY).facilityComponents());
        check(engine.completeRelayVerify(QA1, pre.scope(), WORLD, 1050, 70, 1050, counts).credited(),
                "setup C4 relay facility");

        AsyncMachineSnapshot snapshot = new AsyncMachineSnapshot(
                WORLD, 1060, 70, 1060, "ELECTRIC_FURNACE", "IRON_INGOT", 1, 600_000L);
        TeamFacilityRegistration registration = new TeamFacilityRegistration(
                WORLD, 1060, 70, 1060, "ELECTRIC_FURNACE", "team-setup", QA1, Set.of(QA1, QA2));
        check(engine.enqueueAsyncMachineSnapshot(snapshot), "setup enqueue team order");
        List<C4Result> processed = engine.processPendingTeamOrders(
                Map.of(snapshot.facilityCoordKey(), registration));
        check(processed.size() == 1 && processed.get(0).credited(), "setup C4 team order");
        check(ledger.currentActiveStage(4) == 3, "setup C4 reached stage 3");
    }

    private static SeasonDefenseReceipt defenseReceipt(
            UUID eventId,
            String goalId,
            String siteId,
            String world,
            String leaseId,
            Set<UUID> participants,
            int waves,
            int perWave,
            boolean coreBreached) {
        List<UUID> sortedParticipants = new ArrayList<>(participants);
        sortedParticipants.removeIf(Objects::isNull);
        sortedParticipants.sort(Comparator.comparing(UUID::toString));
        Map<UUID, UUID> kills = new LinkedHashMap<>();
        int total = waves * perWave;
        for (int i = 0; i < total; i++) {
            UUID entity = new UUID(0xD00D0000L + i, 0xBEEF0000L + i);
            kills.put(entity, sortedParticipants.get(i % sortedParticipants.size()));
        }
        return new SeasonDefenseReceipt(eventId, goalId, siteId, world, leaseId,
                1_000_000L, 1_120_000L, participants, kills, waves, perWave, coreBreached);
    }

    private static boolean scoreEquals(TypedChapterRewardModels.RationalScore actual, long expected) {
        return scoreEquals(actual, expected, 1L);
    }

    private static boolean scoreEquals(TypedChapterRewardModels.RationalScore actual, long expectedNum, long expectedDen) {
        return actual != null && actual.compareTo(
                new TypedChapterRewardModels.RationalScore(
                        BigInteger.valueOf(expectedNum), BigInteger.valueOf(expectedDen))) == 0;
    }

    private static void verifyPoolConserved(SeasonLedger ledger) {
        FrozenChapterRules rules = ledger.frozenRules(4).orElseThrow();
        for (var entry : rules.sharedPool().entrySet()) {
            int sum = ledger.receiptItems(4, QA1).getOrDefault(entry.getKey(), 0)
                    + ledger.receiptItems(4, QA2).getOrDefault(entry.getKey(), 0);
            check(sum == entry.getValue(), "C4 shared pool conserved for " + entry.getKey());
        }
    }

    private static final class FakeInventory implements DonationInventoryGateway {
        private final Map<String, Integer> stock = new HashMap<>();
        private boolean abortNextDebit;
        private boolean throwAfterDebit;

        void put(UUID player, String material, int amount) {
            stock.merge(key(player, material), amount, Integer::sum);
        }

        void setAbortNextDebit(boolean value) {
            abortNextDebit = value;
        }

        void setThrowAfterDebit(boolean value) {
            throwAfterDebit = value;
        }

        @Override
        public int countPlainMaterial(UUID player, String materialName) {
            return stock.getOrDefault(key(player, materialName), 0);
        }

        @Override
        public boolean debitAndSave(UUID player, String materialName, int amount)
                throws UncertainDebitException {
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

    private static final class TestAuthority implements Era1C4Engine.DefenseReceiptAuthority {
        private final String expectedLeaseId;
        private final boolean leaseAccepted;
        private final boolean zeroCoreProof;
        private final boolean throwOnZeroProof;

        TestAuthority(String expectedLeaseId, boolean leaseAccepted, boolean zeroCoreProof) {
            this(expectedLeaseId, leaseAccepted, zeroCoreProof, false);
        }

        TestAuthority(String expectedLeaseId, boolean leaseAccepted, boolean zeroCoreProof, boolean throwOnZeroProof) {
            this.expectedLeaseId = expectedLeaseId;
            this.leaseAccepted = leaseAccepted;
            this.zeroCoreProof = zeroCoreProof;
            this.throwOnZeroProof = throwOnZeroProof;
        }

        @Override
        public boolean verifyDefenseLease(SeasonDefenseReceipt receipt) {
            return leaseAccepted && (expectedLeaseId == null || expectedLeaseId.equals(receipt.leaseId()));
        }

        @Override
        public boolean verifyZeroCoreDamage(SeasonDefenseReceipt receipt) {
            if (throwOnZeroProof) throw new IllegalStateException("simulated zero-core proof failure");
            return zeroCoreProof;
        }
    }

    private static final class RecordingDifficultyTarget implements SeasonEraTransitionAdapter.DifficultyTarget {
        private int difficulty;
        private int applyCalls;
        private int readCalls;
        private int verifyCalls;

        RecordingDifficultyTarget(int initialDifficulty) {
            this.difficulty = initialDifficulty;
        }

        int difficulty() { return difficulty; }
        int applyCalls() { return applyCalls; }
        int readCalls() { return readCalls; }
        int verifyCalls() { return verifyCalls; }

        @Override
        public int readEffectiveDifficulty() {
            readCalls++;
            return difficulty;
        }

        @Override
        public void applyDifficulty(int targetDifficulty) {
            applyCalls++;
            difficulty = targetDifficulty;
        }

        @Override
        public boolean verifyDifficultyMatches(int expectedDifficulty) {
            verifyCalls++;
            return difficulty == expectedDifficulty;
        }
    }

    // ------------------------------------------------------------------ 1. Production/unfrozen refusal

    private static void testProductionAndUnfrozenRefusal(Path dir, Path prodJson) throws Exception {
        Files.createDirectories(dir);
        Era1Manifest prod = Era1Catalog.loadProductionCandidateManifest(prodJson);
        CompiledEra1Bundle prodBundle = Era1Compiler.compile(prod);
        check(prodBundle.chapters().size() == 4, "production content still compiles all 4 chapters");
        check(!prodBundle.report().activationAllowed(), "production activation remains blocked");

        Path prodLedgerPath = dir.resolve("prod-c4.ledger");
        try (SeasonLedger ledger = SeasonLedger.createNew(
                prodLedgerPath, prod.seasonId(), prodBundle.frozenRulesFor(1))) {
            completeC1ToC3(ledger, prodBundle);
            ledger.openChapter(prodBundle.frozenRulesFor(4));
            expectThrows(IllegalStateException.class,
                    () -> new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM),
                    "Era1C4Engine refuses production C4 frozen snapshot");
        }

        Path unfrozenPath = dir.resolve("unfrozen-c4.ledger");
        try (SeasonLedger ledger = SeasonLedger.createNew(
                unfrozenPath, SYNTHETIC.seasonId(), SYNTHETIC_BUNDLE.frozenRulesFor(1))) {
            check(!ledger.hasFrozenContentBinding(4), "unfrozen ledger has no C4 binding");
            expectThrows(IllegalStateException.class,
                    () -> new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM),
                    "Era1C4Engine refuses before C3 opens C4");
        }

        try (SeasonLedger ledger = openC4Ledger(dir.resolve("default-npc.ledger"))) {
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM);
            check(engine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID, "any-id",
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).credited(),
                    "default exact siteRef terminal name binding accepted");
        }
    }

    // ------------------------------------------------------------------ 2. Stage 1 exact binding & physical landmarks

    private static void testStage1BindingAndReconBoundaries(Path dir) throws Exception {
        try (SeasonLedger ledger = openC4Ledger(dir.resolve("stage1.ledger"))) {
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);

            FakeInventory inv = new FakeInventory();
            inv.put(QA1, "COPPER_INGOT", 24);
            check("STAGE_NOT_OPEN".equals(engine.onDonate(QA1, "copper", 24, inv).code()),
                    "stage2 donation denied during stage1");
            check("STAGE_NOT_OPEN".equals(engine.precheckRelayVerify(QA1, WORLD, 1050, 70, 1050, 1000L).denial().code()),
                    "stage2 relay verify denied during stage1");
            AsyncMachineSnapshot earlySnapshot = new AsyncMachineSnapshot(
                    WORLD, 1060, 70, 1060, "ELECTRIC_FURNACE", "IRON_INGOT", 1, 1234L);
            TeamFacilityRegistration earlyRegistration = new TeamFacilityRegistration(
                    WORLD, 1060, 70, 1060, "ELECTRIC_FURNACE", "team-early", QA1, Set.of(QA1));
            check("STAGE_NOT_OPEN".equals(engine.onTeamProductionSnapshot(earlySnapshot, earlyRegistration).code()),
                    "stage2 team order denied during stage1");
            SeasonDefenseReceipt earlyDefense = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000001"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-early",
                    Set.of(QA1), 2, 2, false);
            check("STAGE_NOT_OPEN".equals(engine.onDefenseSuccess(
                    earlyDefense, new TestAuthority("lease-early", true, false)).main().code()),
                    "stage3 defense denied during stage1");

            check("NOT_WHITELISTED".equals(engine.onNpcInteract(OUTSIDER, true,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).code()),
                    "non-whitelisted terminal interaction rejected");
            check("UNREGISTERED_NPC".equals(engine.onNpcInteract(QA1, false,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).code()),
                    "unregistered terminal NPC rejected");
            check("UNLINKED_NPC".equals(engine.onNpcInteract(QA1, true,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, "decoy-terminal-id",
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).code()),
                    "same-name decoy terminal NPC rejected");
            check("WRONG_WORLD".equals(engine.onNpcInteract(QA1, true,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    "other-world", 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).code()),
                    "terminal NPC in wrong world rejected");
            check("NPC_OUT_OF_SITE".equals(engine.onNpcInteract(QA1, true,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 50.0, 72.0, 36.5, 50.0, 72.0, 36.5).code()),
                    "terminal NPC outside frozen site rejected");
            check("PLAYER_TOO_FAR".equals(engine.onNpcInteract(QA1, true,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 36.5, 72.0, 36.5, 36.5, 72.0, 30.0).code()),
                    "player too far from terminal rejected");
            check(engine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).credited(),
                    "valid bound terminal staging accepted");
            check(!engine.onNpcInteract(QA2, true, Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).credited(),
                    "terminal staging repeated by another player rejected (shared target=1)");

            check("UNKNOWN_RECON_SITE".equals(engine.onReconLandmarkVisit(QA1, "landmark_evil", WORLD,
                    84.0, 64.0, 39.0, false, proof(WORLD, "BARREL", 84, 64, 39), 15_000L).code()),
                    "unknown landmark rejected");
            check("WRONG_WORLD".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    "other-world", 84.0, 64.0, 39.0, false,
                    proof(WORLD, "BARREL", 84, 64, 39), 15_000L).code()),
                    "landmark world mismatch rejected");
            check("TOO_FAR".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    WORLD, 90.001, 64.0, 39.0, false,
                    proof(WORLD, "BARREL", 84, 64, 39), 15_000L).code()),
                    "player strictly outside landmark radius rejected");
            engine.recordTeleport(QA1, 10_000L);
            check("TELEPORT_SHORTCUT".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    WORLD, 84.0, 64.0, 39.0, false,
                    proof(WORLD, "BARREL", 84, 64, 39), 12_000L).code()),
                    "5s teleport shortcut rejected");
            check("COORD_COUPON_SHORTCUT".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    WORLD, 84.0, 64.0, 39.0, true,
                    proof(WORLD, "BARREL", 84, 64, 39), 20_000L).code()),
                    "coordinate coupon shortcut rejected");
            check("CHUNK_NOT_LOADED".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    WORLD, 84.0, 64.0, 39.0, false,
                    new LandmarkPhysicalProof(WORLD, false, true, "BARREL", 84, 64, 39), 20_000L).code()),
                    "unloaded chunk landmark rejected without forcing load");
            check("MISSING_PHYSICAL_LANDMARK".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    WORLD, 84.0, 64.0, 39.0, false,
                    new LandmarkPhysicalProof(WORLD, true, false, "BARREL", 84, 64, 39), 20_000L).code()),
                    "missing physical landmark anchor rejected");
            check("WRONG_LANDMARK_ANCHOR".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    WORLD, 84.0, 64.0, 39.0, false,
                    proof(WORLD, "STONE", 84, 64, 39), 20_000L).code()),
                    "dock landmark with non-BARREL anchor rejected");
            check("MISSING_PHYSICAL_LANDMARK".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_EAST_CAMP_A,
                    WORLD, 59.5, 62.0, 43.5, false,
                    proof(WORLD, "AIR", 59, 62, 43), 20_000L).code()),
                    "camp landmark with air anchor rejected");
            check("ANCHOR_OUT_OF_SITE".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    WORLD, 84.0, 64.0, 39.0, false,
                    proof(WORLD, "BARREL", 100, 64, 39), 20_000L).code()),
                    "anchor outside frozen site box rejected");

            check(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL, WORLD,
                    90.0, 64.0, 39.0, false,
                    proof(WORLD, "BARREL", 84, 64, 39), 20_000L).credited(),
                    "exactly 6-block landmark boundary accepted after walking (>5s)");
            check("DUPLICATE_OR_BLOCKED".equals(engine.onReconLandmarkVisit(QA2, Era1C4Engine.LANDMARK_DOCK_BARREL,
                    WORLD, 84.0, 64.0, 39.0, false,
                    proof(WORLD, "BARREL", 84, 64, 39), 21_000L).code()),
                    "same landmark node repeated by another player rejected");
            check(engine.onReconLandmarkVisit(QA2, Era1C4Engine.LANDMARK_EAST_CAMP_A, WORLD,
                    59.5, 62.0, 43.5, false,
                    proof(WORLD, "CHEST", 59, 62, 43), 22_000L).credited(),
                    "second distinct landmark by a different player accepted");
            check(engine.onReconLandmarkVisit(QA2, Era1C4Engine.LANDMARK_EAST_CAMP_B, WORLD,
                    77.5, 64.0, 39.5, false,
                    proof(WORLD, "OAK_PLANKS", 77, 64, 39), 23_000L).credited(),
                    "third distinct landmark accepted and shared goal completed");
            check(ledger.currentActiveStage(4) == 2, "stage1 advances to stage2 after all 3 nodes");
            check("STAGE_NOT_OPEN".equals(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_EAST_CAMP_A,
                    WORLD, 59.5, 62.0, 43.5, false,
                    proof(WORLD, "CHEST", 59, 62, 43), 24_000L).code()),
                    "recon goal closed after all nodes");
            check("STAGE_NOT_OPEN".equals(engine.onNpcInteract(QA1, true,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).code()),
                    "stage4 terminal confirmation denied during stage2");
        }
    }

    // ------------------------------------------------------------------ 2b. Relay area/ownership boundaries

    private static void testRelayScopeAndReadOnlyBoundaries(Path dir) throws Exception {
        try (SeasonLedger ledger = openC4Ledger(dir.resolve("relay-scope.ledger"))) {
            completeMandatoryThroughStage(ledger, 4, 1);
            check(ledger.currentActiveStage(4) == 2, "relay scope setup reached stage2");

            TerritoryPolicy claims = (world, x, y, z, player) -> {
                if (!WORLD.equals(world)) return FacilityScope.unclaimed();
                if (x >= 1045 && x <= 1055 && z >= 1045 && z <= 1055) {
                    return QA1.equals(player) ? FacilityScope.ownClaim("qa1:relay") : FacilityScope.foreignClaim();
                }
                if (x >= 1056 && x <= 1062 && z >= 1045 && z <= 1055) {
                    return QA2.equals(player) ? FacilityScope.ownClaim("qa2:relay") : FacilityScope.foreignClaim();
                }
                return FacilityScope.unclaimed();
            };
            Era1C4Engine ownEngine = new Era1C4Engine(ledger, claims, BOUND_TERMINAL_ID);

            FacilityPrecheck own = ownEngine.precheckRelayVerify(QA1, WORLD, 1050, 70, 1050, 1_000L);
            check(own.allowed() && own.scope().kind() == ScopeKind.OWN_CLAIM,
                    "relay own claim precheck allowed");
            check("THROTTLED".equals(ownEngine.precheckRelayVerify(
                    QA1, WORLD, 1050, 70, 1050, 1_500L).denial().code()),
                    "relay precheck throttled <2s");
            check("FOREIGN_PRIVATE_CLAIM".equals(ownEngine.precheckRelayVerify(
                    QA2, WORLD, 1050, 70, 1050, 4_000L).denial().code()),
                    "relay foreign claim precheck rejected");
            check("UNREGISTERED_LOCATION".equals(ownEngine.precheckRelayVerify(
                    QA1, WORLD, 100, 70, 100, 6_000L).denial().code()),
                    "relay unregistered location precheck rejected");
            check(ownEngine.columnMatchesRelayScope(own.scope(), WORLD, 1045, 70, 1045, QA1),
                    "relay same claim column allowed");
            check(!ownEngine.columnMatchesRelayScope(own.scope(), WORLD, 1056, 70, 1050, QA1),
                    "relay adjacent foreign claim column rejected");
            check(!ownEngine.columnMatchesRelayScope(own.scope(), WORLD, 1044, 70, 1050, QA1),
                    "relay adjacent wilderness column rejected");
            check(!ownEngine.columnMatchesRelayScope(own.scope(), "other-world", 1045, 70, 1045, QA1),
                    "relay cross-world column rejected");

            TerritoryPolicy publicWithForeignPatch = (world, x, y, z, player) -> {
                if (!WORLD.equals(world)) return FacilityScope.unclaimed();
                if (x == 1055 && z == 1050) return FacilityScope.foreignClaim();
                return FacilityScope.unclaimed();
            };
            Era1C4Engine publicEngine = new Era1C4Engine(ledger, publicWithForeignPatch, BOUND_TERMINAL_ID);
            FacilityPrecheck publicZone = publicEngine.precheckRelayVerify(QA1, WORLD, 1050, 70, 1050, 8_000L);
            check(publicZone.allowed() && publicZone.scope().kind() == ScopeKind.PUBLIC_ZONE
                            && publicZone.scope().scopeId().equals(engineSiteId(publicEngine)),
                    "relay frozen public zone precheck allowed");
            check(publicEngine.columnMatchesRelayScope(publicZone.scope(), WORLD, 1060, 70, 1050, QA1),
                    "relay public zone inside-radius column allowed");
            check(!publicEngine.columnMatchesRelayScope(publicZone.scope(), WORLD, 1063, 70, 1050, QA1),
                    "relay public zone outside-radius column rejected");
            check(!publicEngine.columnMatchesRelayScope(publicZone.scope(), WORLD, 1055, 70, 1050, QA1),
                    "relay public zone foreign-claim column rejected");

            Map<String, Integer> fullCounts = new HashMap<>(ownEngine.c4GoalsById()
                    .get(Era1C4Engine.GOAL_VERIFY_RELAY_FACILITY).facilityComponents());
            check("INVALID_SCOPE".equals(ownEngine.completeRelayVerify(QA1, FacilityScope.unclaimed(),
                    WORLD, 1050, 70, 1050, fullCounts).code()),
                    "relay unclaimed scope cannot complete");
            Map<String, Integer> negativeCounts = new HashMap<>(fullCounts);
            String firstKey = negativeCounts.keySet().iterator().next();
            negativeCounts.put(firstKey, -1);
            check("INVALID_BLOCK_COUNTS".equals(ownEngine.completeRelayVerify(QA1, own.scope(),
                    WORLD, 1050, 70, 1050, negativeCounts).code()),
                    "relay negative scan count rejected");
            Map<String, Integer> partialCounts = new HashMap<>(fullCounts);
            partialCounts.clear();
            partialCounts.put("CRAFTING_TABLE", 1);
            check("MISSING_COMPONENTS".equals(ownEngine.completeRelayVerify(QA1, own.scope(),
                    WORLD, 1050, 70, 1050, partialCounts).code()),
                    "relay partial read-only scan rejected");
            check(ownEngine.completeRelayVerify(QA1, own.scope(), WORLD, 1050, 70, 1050, fullCounts).credited(),
                    "relay same-ownership read-only full scan accepted");
            check(!ownEngine.completeRelayVerify(QA1, own.scope(), WORLD, 1050, 70, 1050, fullCounts).credited(),
                    "relay completed goal cannot be credited twice");
        }
    }

    private static String engineSiteId(Era1C4Engine engine) {
        return engine.c4GoalsById().get(Era1C4Engine.GOAL_VERIFY_RELAY_FACILITY).siteRefs().get(0);
    }

    // ------------------------------------------------------------------ 3. Full C4 vertical slice

    private static void testFullC4VerticalSharedScoringAndEraRequest(Path dir) throws Exception {
        Path ledgerPath = dir.resolve("full.ledger");
        RecordingDifficultyTarget difficulty = new RecordingDifficultyTarget(0);
        int[] requestCount = {0};
        SeasonDefenseReceipt validDefense;

        try (SeasonLedger ledger = openC4Ledger(ledgerPath)) {
            SeasonEraTransitionAdapter adapter = new SeasonEraTransitionAdapter(ledger, difficulty);
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID,
                    applicant -> {
                        requestCount[0]++;
                        return adapter.requestAdvance(applicant);
                    });

            check(engine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).credited(), "C4 stage1 NPC start");
            check(engine.onReconLandmarkVisit(QA1, Era1C4Engine.LANDMARK_DOCK_BARREL, WORLD,
                    84.0, 64.0, 39.0, false, proof(WORLD, "BARREL", 84, 64, 39), 10_000L).credited(),
                    "C4 dock by QA1");
            check(engine.onReconLandmarkVisit(QA2, Era1C4Engine.LANDMARK_EAST_CAMP_A, WORLD,
                    59.5, 62.0, 43.5, false, proof(WORLD, "CHEST", 59, 62, 43), 11_000L).credited(),
                    "C4 camp A by QA2");
            check(engine.onReconLandmarkVisit(QA2, Era1C4Engine.LANDMARK_EAST_CAMP_B, WORLD,
                    77.5, 64.0, 39.5, false, proof(WORLD, "OAK_PLANKS", 77, 64, 39), 12_000L).credited(),
                    "C4 camp B by QA2");
            check(ledger.currentActiveStage(4) == 2, "C4 shared recon reached stage2");

            FakeInventory inv = new FakeInventory();
            inv.put(QA1, "COPPER_INGOT", 24);
            inv.put(QA1, "REDSTONE", 24);
            inv.put(QA2, "IRON_INGOT", 20);
            inv.put(QA2, "GLASS", 16);
            inv.put(QA2, "TORCH", 24);

            check(engine.onDonate(QA1, "copper", 10, inv).credited(), "C4 copper partial 10");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_DELIVER_COPPER_INGOT) == 10, "C4 copper count 10");
            check(engine.onDonate(QA1, "copper", 14, inv).credited(), "C4 copper remainder 14");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_DELIVER_COPPER_INGOT) == 24, "C4 copper exact 24");
            check(engine.onDonate(QA1, "redstone", 24, inv).credited(), "C4 redstone");
            check(engine.onDonate(QA2, "iron", 20, inv).credited(), "C4 iron");
            check(engine.onDonate(QA2, "glass", 16, inv).credited(), "C4 glass");
            check(engine.onDonate(QA2, "torches", 24, inv).credited(), "C4 torch");
            check(ledger.currentActiveStage(4) == 2, "C4 stage2 remains until facility/team order");

            check("STAGE_NOT_OPEN".equals(engine.onDonate(QA1, "copper", 1, inv).code()),
                    "completed delivery cannot debit again");
            check(engine.onDonate(QA2, "redstone", 24, inv).code().equals("STAGE_NOT_OPEN"),
                    "stage2 redstone delivery closed");

            FacilityPrecheck pre = engine.precheckRelayVerify(QA1, WORLD, 1050, 70, 1050, 500_000L);
            check(pre.allowed() && pre.scope().kind() == ScopeKind.PUBLIC_ZONE,
                    "C4 relay facility public zone precheck");
            check("THROTTLED".equals(engine.precheckRelayVerify(QA1, WORLD, 1050, 70, 1050, 500_500L).denial().code()),
                    "C4 relay verify throttle");
            Map<String, Integer> relayCounts = new HashMap<>(engine.c4GoalsById()
                    .get(Era1C4Engine.GOAL_VERIFY_RELAY_FACILITY).facilityComponents());
            check("MISSING_COMPONENTS".equals(engine.completeRelayVerify(QA1, pre.scope(), WORLD,
                    1050, 70, 1050, Map.of("CRAFTING_TABLE", 1, "FURNACE", 1)).code()),
                    "C4 relay missing component rejected");
            check(engine.completeRelayVerify(QA1, pre.scope(), WORLD, 1050, 70, 1050, relayCounts).credited(),
                    "C4 relay read-only full component verify");

            AsyncMachineSnapshot teamSnapshot = new AsyncMachineSnapshot(
                    WORLD, 1060, 70, 1060, "ELECTRIC_FURNACE", "VANILLA:IRON_INGOT", 2, 600_000L);
            TeamFacilityRegistration teamRegistration = new TeamFacilityRegistration(
                    WORLD, 1060, 70, 1060, "ELECTRIC_FURNACE", "team-full", QA1, Set.of(QA1, QA2));
            check(engine.enqueueAsyncMachineSnapshot(teamSnapshot), "C4 team snapshot enqueued");
            List<C4Result> teamResults = engine.processPendingTeamOrders(
                    Map.of(teamSnapshot.facilityCoordKey(), teamRegistration));
            check(teamResults.size() == 1 && teamResults.get(0).credited(), "C4 team order credited");
            check(ledger.currentActiveStage(4) == 3, "C4 stage2 fully complete -> stage3");

            validDefense = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000101"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-full",
                    Set.of(QA1, QA2), 2, 3, false);
            TestAuthority authority = new TestAuthority("lease-full", true, false);

            SeasonDefenseReceipt wrongGoal = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000102"),
                    OPTIONAL_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-full",
                    Set.of(QA1), 2, 2, false);
            check("WRONG_GOAL".equals(engine.onDefenseSuccess(wrongGoal, authority).main().code()),
                    "defense wrong goal rejected");
            SeasonDefenseReceipt wrongSite = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000103"),
                    DEFENSE_GOAL, "candidate_s1_se_relay", WORLD, "lease-full",
                    Set.of(QA1), 2, 2, false);
            check("WRONG_SITE".equals(engine.onDefenseSuccess(wrongSite, authority).main().code()),
                    "defense wrong site rejected");
            SeasonDefenseReceipt wrongWorld = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000104"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), "other-world", "lease-full",
                    Set.of(QA1), 2, 2, false);
            check("WRONG_WORLD".equals(engine.onDefenseSuccess(wrongWorld, authority).main().code()),
                    "defense wrong world rejected");
            SeasonDefenseReceipt outsiderReceipt = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000105"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-full",
                    Set.of(QA1, OUTSIDER), 2, 2, false);
            check("NON_WHITELISTED_PARTICIPANT".equals(engine.onDefenseSuccess(outsiderReceipt, authority).main().code()),
                    "defense non-whitelisted participant rejected");
            check("DEFENSE_LEASE_UNVERIFIED".equals(engine.onDefenseSuccess(
                    validDefense, new TestAuthority("lease-full", false, false)).main().code()),
                    "defense with unverified lease rejected");
            check("DEFENSE_AUTHORITY_REQUIRED".equals(engine.onDefenseSuccess(validDefense, null).main().code()),
                    "defense without authority explicitly blocked");
            check(ledger.goalCount(4, DEFENSE_GOAL) == 0, "all fake/invalid defense receipts left progress at 0");

            DefenseOutcome defense = engine.onDefenseSuccess(validDefense, authority);
            check(defense.main().credited() && defense.main().newCount() == 1,
                    "valid root-controlled defense credited once");
            check(defense.optionalCoreBlocked() && "OPTIONAL_CORE_NOT_PROVEN".equals(defense.optionalBlockedReason()),
                    "optional zero-core damage explicitly blocked without proof");
            check(ledger.goalCount(4, OPTIONAL_GOAL) == 0, "optional zero-core goal was not auto-awarded");
            check(ledger.currentActiveStage(4) == 4, "defense advances to stage4");
            Map<UUID, Integer> sharedDefenseWeights = ledger.sharedGoalWeights(4, DEFENSE_GOAL);
            check(sharedDefenseWeights.getOrDefault(QA1, 0) == 3
                            && sharedDefenseWeights.getOrDefault(QA2, 0) == 3,
                    "defense main target=1 persists both players' true kill weights");
            check(!engine.onDefenseSuccess(validDefense, authority).main().credited(),
                    "duplicate successful defense event rejected");

            check("UNLINKED_NPC".equals(engine.onNpcInteract(QA1, true,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, "wrong-confirm-id",
                    WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).code()),
                    "stage4 terminal decoy rejected");
            check("PLAYER_TOO_FAR".equals(engine.onNpcInteract(QA1, true,
                    Era1C4Engine.NPC_TERMINAL_SITE_ID, BOUND_TERMINAL_ID,
                    WORLD, 36.5, 72.0, 36.5, 36.5, 72.0, 30.0).code()),
                    "stage4 terminal player distance rejected");

            C4Result confirm = engine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID,
                    BOUND_TERMINAL_ID, WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5);
            check(confirm.credited() && confirm.chapterCompleted() && confirm.eraAdvanceRequested(),
                    "C4 confirm completes chapter and requests era advance only");
            check(ledger.currentEra() == 0 && ledger.currentDifficulty() == 0,
                    "era/difficulty remain Era I after C4 completion");
            check(ledger.eraTransitionState() == EraTransitionState.REQUESTED,
                    "era transition is only REQUESTED");
            check(requestCount[0] == 1, "requestAdvance called exactly once");
            check(difficulty.applyCalls() == 0 && difficulty.verifyCalls() == 0 && difficulty.readCalls() == 0,
                    "engine never applies/verifies/reads difficulty");
            check(difficulty.difficulty() == 0, "difficulty fixture remains 0");
            check(ledger.nextChapterToOpen() == -1, "no C5 is opened");
            check(ledger.eraAdvancedBy(0).isEmpty(), "era 0 was not advanced");

            Map<UUID, TypedChapterRewardModels.RationalScore> scores = ledger.settledScoresForChapter(4);
            check(scores.size() == 2, "two players have C4 scores");
            check(scoreEquals(scores.get(QA1), 63L), "QA1 C4 score exact = 43 + 20 shared defense");
            check(scoreEquals(scores.get(QA2), 37L), "QA2 C4 score exact = 17 + 20 shared defense");
            verifyPoolConserved(ledger);
            check(ledger.receiptStatus(4, QA1) == ReceiptStatus.AVAILABLE, "QA1 C4 reward available");
            check(ledger.receiptStatus(4, QA2) == ReceiptStatus.AVAILABLE, "QA2 C4 reward available");
            Map<String, Integer> qa1ItemsBefore = new TreeMap<>(ledger.receiptItems(4, QA1));
            Map<String, Integer> qa2ItemsBefore = new TreeMap<>(ledger.receiptItems(4, QA2));

            C4Result replay = engine.onNpcInteract(QA2, true, Era1C4Engine.NPC_TERMINAL_SITE_ID,
                    BOUND_TERMINAL_ID, WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5);
            check(!replay.credited(), "C4 replayed confirmation rejected");
            check(requestCount[0] == 1, "replayed confirmation does not re-request era advance");
            check(qa1ItemsBefore.equals(ledger.receiptItems(4, QA1))
                            && qa2ItemsBefore.equals(ledger.receiptItems(4, QA2)),
                    "replayed confirmation does not change reward receipts");
            check(scores.equals(ledger.settledScoresForChapter(4)),
                    "replayed confirmation does not change settled scores");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, SYNTHETIC.seasonId())) {
            check(reopened.isChapterCompleted(4), "cold restart preserves C4 completed");
            check(reopened.currentEra() == 0 && reopened.currentDifficulty() == 0, "cold restart era/difficulty stay 0");
            check(reopened.eraTransitionState() == EraTransitionState.REQUESTED,
                    "cold restart preserves REQUESTED transition");
            RecordingDifficultyTarget coldDifficulty = new RecordingDifficultyTarget(0);
            SeasonEraTransitionAdapter coldAdapter = new SeasonEraTransitionAdapter(reopened, coldDifficulty);
            int[] coldRequests = {0};
            Era1C4Engine coldEngine = new Era1C4Engine(reopened, TerritoryPolicy.NO_LANDCLAIM,
                    BOUND_TERMINAL_ID, applicant -> {
                        coldRequests[0]++;
                        return coldAdapter.requestAdvance(applicant);
                    });
            check(coldEngine.frozenC4().chapter().chapterId() == 4, "cold restart decodes frozen C4");
            check(!coldEngine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID,
                    BOUND_TERMINAL_ID, WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5).credited(),
                    "cold restart replayed confirm still rejected");
            C4Result coldRecovery = coldEngine.recoverEraAdvanceRequest(QA1);
            check(!coldRecovery.eraAdvanceRequested()
                            && "ERA_ADVANCE_ALREADY_ACTIVE".equals(coldRecovery.code()),
                    "cold restart recovery is idempotent when transition already requested");
            check(coldRequests[0] == 0, "cold restart does not duplicate requestAdvance");
            check(coldDifficulty.applyCalls() == 0 && coldDifficulty.verifyCalls() == 0,
                    "cold restart never applies or verifies difficulty");
            check(scoreEquals(reopened.settledScoresForChapter(4).get(QA1), 63L)
                            && scoreEquals(reopened.settledScoresForChapter(4).get(QA2), 37L),
                    "cold restart preserves exact shared kill-weight scores");
            verifyPoolConserved(reopened);
        }
    }

    // ------------------------------------------------------------------ 4. Donation abort/uncertainty

    private static void testDonationAbortUncertainAndReconcile(Path dir) throws Exception {
        try (SeasonLedger ledger = openC4Ledger(dir.resolve("donation.ledger"))) {
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            completeStage1ViaEngine(engine);

            FakeInventory inv = new FakeInventory();
            inv.put(QA1, "COPPER_INGOT", 24);
            inv.setAbortNextDebit(true);
            check("DEBIT_ABORTED".equals(engine.onDonate(QA1, "copper", 24, inv).code()),
                    "aborted debit safely releases reservation");
            check(ledger.pendingDonationTx().isEmpty(), "aborted debit leaves no pending tx");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_DELIVER_COPPER_INGOT) == 0,
                    "aborted debit credited zero");
            check(inv.countPlainMaterial(QA1, "COPPER_INGOT") == 24, "aborted debit did not remove items");

            inv.setThrowAfterDebit(true);
            check("UNCERTAIN_PENDING".equals(engine.onDonate(QA1, "copper", 24, inv).code()),
                    "uncertain debit leaves explicit pending tx");
            PendingDonationTx pending = ledger.pendingDonationTx().orElseThrow();
            check(pending.chapterId() == 4 && Era1C4Engine.GOAL_DELIVER_COPPER_INGOT.equals(pending.goalId()),
                    "pending tx belongs to C4 copper goal");
            check(inv.countPlainMaterial(QA1, "COPPER_INGOT") == 0, "simulated uncertain debit happened once");
            check("LEDGER_BLOCKED".equals(engine.onDonate(QA1, "copper", 1, inv).code()),
                    "pending tx blocks further donations");
            check("NOT_FOUND".equals(engine.reconcilePendingDonation("wrong-tx", true).code()),
                    "wrong tx id cannot reconcile");
            check(engine.reconcilePendingDonation(pending.txId(), false).credited(),
                    "confirmed not-debited reconciliation releases pending");
            check(ledger.pendingDonationTx().isEmpty() && ledger.goalCount(4,
                    Era1C4Engine.GOAL_DELIVER_COPPER_INGOT) == 0,
                    "not-debited reconciliation credits zero and clears pending");

            check(ledger.reserveDonationTx("outsider-c4-tx", 4,
                    Era1C4Engine.GOAL_DELIVER_COPPER_INGOT, OUTSIDER, 4).isPresent(),
                    "seeded outsider pending tx for audit test");
            check("NON_WHITELISTED_PLAYER".equals(
                    engine.reconcilePendingDonation("outsider-c4-tx", true).code()),
                    "reconcile refuses non-whitelisted tx owner");
            check(ledger.resolveDonationTx("outsider-c4-tx", false), "cleanup outsider pending tx");

            inv.put(QA1, "COPPER_INGOT", 24);
            inv.setThrowAfterDebit(true);
            check("UNCERTAIN_PENDING".equals(engine.onDonate(QA1, "copper", 24, inv).code()),
                    "second uncertain debit pending");
            PendingDonationTx uncertain = ledger.pendingDonationTx().orElseThrow();
            check(engine.reconcilePendingDonation(uncertain.txId(), true).credited(),
                    "audited debited reconciliation credits exact amount");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_DELIVER_COPPER_INGOT) == 24,
                    "reconciled copper exact 24");
            check(ledger.pendingDonationTx().isEmpty(), "reconciled pending tx cleared");
            check("NOT_FOUND".equals(engine.reconcilePendingDonation(uncertain.txId(), true).code()),
                    "replayed reconciliation rejected");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_DELIVER_COPPER_INGOT) == 24,
                    "replayed reconciliation did not double-credit");
            check("STAGE_NOT_OPEN".equals(engine.onDonate(QA1, "copper", 1, inv).code()),
                    "completed copper goal cannot debit again");
            check(inv.countPlainMaterial(QA1, "COPPER_INGOT") == 0, "replayed donation removed no extra items");
        }
    }

    // ------------------------------------------------------------------ 5. Async team order queue & ownership

    private static void testTeamOrderAsyncQueueAndOwnership(Path dir) throws Exception {
        try (SeasonLedger ledger = openC4Ledger(dir.resolve("team-order.ledger"))) {
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            completeStage1ViaEngine(engine);

            check(!engine.enqueueAsyncMachineSnapshot(null), "null async snapshot rejected");
            AsyncMachineSnapshot snapshot = new AsyncMachineSnapshot(
                    WORLD, 1070, 70, 1070, "ELECTRIC_FURNACE", "IRON_INGOT", 1, 700_000L);
            AtomicBoolean enqueued = new AtomicBoolean(false);
            Thread worker = new Thread(() -> enqueued.set(engine.enqueueAsyncMachineSnapshot(snapshot)));
            worker.start();
            worker.join(5000L);
            check(!worker.isAlive() && enqueued.get(), "async thread enqueues immutable snapshot");
            check(engine.pendingMachineSnapshotCount() == 1, "async snapshot only queued");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_TEAM_FURNACE_ORDER) == 0,
                    "async enqueue alone sets no progress");
            List<C4Result> noOwner = engine.processPendingTeamOrders(Map.of());
            check(noOwner.size() == 1 && "TEAM_OWNERSHIP_UNVERIFIED".equals(noOwner.get(0).code()),
                    "unregistered machine blocked without owner fabrication");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_TEAM_FURNACE_ORDER) == 0,
                    "unregistered machine set no progress");

            AsyncMachineSnapshot wrongMachine = new AsyncMachineSnapshot(
                    WORLD, 1070, 70, 1070, "ELECTRIC_ORE_GRINDER", "IRON_INGOT", 1, 700_001L);
            TeamFacilityRegistration registered = new TeamFacilityRegistration(
                    WORLD, 1070, 70, 1070, "ELECTRIC_FURNACE", "team-alpha", QA1, Set.of(QA1, QA2));
            check(engine.onTeamProductionSnapshot(wrongMachine, registered).code().equals("WRONG_MACHINE"),
                    "wrong Slimefun machine rejected");
            AsyncMachineSnapshot wrongWorld = new AsyncMachineSnapshot(
                    "other-world", 1070, 70, 1070, "ELECTRIC_FURNACE", "IRON_INGOT", 1, 700_002L);
            check(engine.onTeamProductionSnapshot(wrongWorld, registered).code().equals("WRONG_WORLD"),
                    "wrong machine world rejected");
            AsyncMachineSnapshot airOutput = new AsyncMachineSnapshot(
                    WORLD, 1070, 70, 1070, "ELECTRIC_FURNACE", "AIR", 1, 700_003L);
            check(engine.onTeamProductionSnapshot(airOutput, registered).code().equals("INVALID_MACHINE_OUTPUT"),
                    "air machine output rejected");
            check(!engine.enqueueAsyncMachineSnapshot(new AsyncMachineSnapshot(
                    WORLD, 1070, 70, 1070, "ELECTRIC_FURNACE", "IRON_INGOT", 0, 700_004L)),
                    "zero-output snapshot rejected at queue boundary");

            TeamFacilityRegistration blankTeam = new TeamFacilityRegistration(
                    WORLD, 1070, 70, 1070, "ELECTRIC_FURNACE", "", QA1, Set.of(QA1));
            check("TEAM_OWNERSHIP_UNVERIFIED".equals(
                    engine.onTeamProductionSnapshot(snapshot, blankTeam).code()),
                    "blank team id blocked");
            TeamFacilityRegistration repNotMember = new TeamFacilityRegistration(
                    WORLD, 1070, 70, 1070, "ELECTRIC_FURNACE", "team-alpha", QA2, Set.of(QA1));
            check("TEAM_OWNERSHIP_UNVERIFIED".equals(
                    engine.onTeamProductionSnapshot(snapshot, repNotMember).code()),
                    "representative not in explicit team members blocked");
            TeamFacilityRegistration outsiderRep = new TeamFacilityRegistration(
                    WORLD, 1070, 70, 1070, "ELECTRIC_FURNACE", "team-alpha", OUTSIDER, Set.of(OUTSIDER));
            check("NON_WHITELISTED_PARTICIPANT".equals(
                    engine.onTeamProductionSnapshot(snapshot, outsiderRep).code()),
                    "non-whitelisted team representative blocked");
            TeamFacilityRegistration wrongMachineReg = new TeamFacilityRegistration(
                    WORLD, 1070, 70, 1070, "ELECTRIC_ORE_GRINDER", "team-alpha", QA1, Set.of(QA1));
            check("FACILITY_MISMATCH".equals(
                    engine.onTeamProductionSnapshot(snapshot, wrongMachineReg).code()),
                    "registered machine type mismatch blocked");
            TeamFacilityRegistration wrongCoordsReg = new TeamFacilityRegistration(
                    WORLD, 1071, 70, 1070, "ELECTRIC_FURNACE", "team-alpha", QA1, Set.of(QA1));
            check("FACILITY_MISMATCH".equals(
                    engine.onTeamProductionSnapshot(snapshot, wrongCoordsReg).code()),
                    "registered facility coordinate mismatch blocked");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_TEAM_FURNACE_ORDER) == 0,
                    "all invalid team ownership attempts set no progress");

            check(engine.enqueueAsyncMachineSnapshot(snapshot), "valid team snapshot enqueued");
            List<C4Result> accepted = engine.processPendingTeamOrders(
                    Map.of(snapshot.facilityCoordKey(), registered));
            check(accepted.size() == 1 && accepted.get(0).credited(),
                    "valid explicitly team-owned facility credited");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_TEAM_FURNACE_ORDER) == 1,
                    "team order credited exactly once");
            check(engine.pendingMachineSnapshotCount() == 0, "valid queue drained");
            check(engine.onTeamProductionSnapshot(snapshot, registered).code().equals("ALREADY_CREDITED"),
                    "replayed team snapshot rejected");
            check(engine.enqueueAsyncMachineSnapshot(snapshot), "replay snapshot can enter queue");
            List<C4Result> replay = engine.processPendingTeamOrders(
                    Map.of(snapshot.facilityCoordKey(), registered));
            check(replay.size() == 1 && !replay.get(0).credited() && "ALREADY_CREDITED".equals(replay.get(0).code()),
                    "queued replay team snapshot sets no second progress");
            check(ledger.goalCount(4, Era1C4Engine.GOAL_TEAM_FURNACE_ORDER) == 1,
                    "team order remains exactly 1 after replay");
        }
    }

    // ------------------------------------------------------------------ 6. Defense receipt shape & engine boundaries

    private static void testDefenseReceiptShapeAndEngineBoundaries(Path dir) throws Exception {
        testReceiptShapeValidation();

        try (SeasonLedger ledger = openC4Ledger(dir.resolve("defense.ledger"))) {
            completeMandatoryThroughStage(ledger, 4, 2);
            check(ledger.currentActiveStage(4) == 3, "defense setup reached stage3");
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);

            SeasonDefenseReceipt valid = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000201"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-defense",
                    Set.of(QA1, QA2), 2, 2, false);
            TestAuthority authority = new TestAuthority("lease-defense", true, false);

            check("DEFENSE_LEASE_UNVERIFIED".equals(engine.onDefenseSuccess(
                    valid, new TestAuthority("lease-defense", false, false)).main().code()),
                    "unverified lease rejected");
            check("DEFENSE_AUTHORITY_REQUIRED".equals(engine.onDefenseSuccess(valid, null).main().code()),
                    "missing authority rejected");
            check(ledger.goalCount(4, DEFENSE_GOAL) == 0, "invalid defense receipts set no progress");

            DefenseOutcome outcome = engine.onDefenseSuccess(valid, authority);
            check(outcome.main().credited(), "valid defense receipt credited");
            check(outcome.optionalCoreBlocked()
                            && "OPTIONAL_CORE_NOT_PROVEN".equals(outcome.optionalBlockedReason()),
                    "unproven zero-core condition blocked");
            check(ledger.goalCount(4, OPTIONAL_GOAL) == 0, "optional zero-core not auto-awarded");
            check(!engine.onDefenseSuccess(valid, authority).main().credited(),
                    "same defense event replay rejected");
            check(ledger.goalCount(4, DEFENSE_GOAL) == 1, "defense main goal remains exactly 1");
        }
    }

    private static void testReceiptShapeValidation() {
        Set<UUID> participants = Set.of(QA1, QA2);
        Map<UUID, UUID> kills = new LinkedHashMap<>();
        for (int i=1;i<=4;i++) kills.put(new UUID(1L, i), QA1);
        SeasonDefenseReceipt valid = new SeasonDefenseReceipt(
                UUID.fromString("00000000-0000-4000-8000-000000000301"),
                DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD, "lease-shape",
                1_000L, 2_000L, participants, kills, 2, 2, false);
        expectThrows(UnsupportedOperationException.class,
                () -> valid.participants().add(OUTSIDER), "receipt participants immutable");
        expectThrows(UnsupportedOperationException.class,
                () -> valid.mobKills().put(new UUID(2L, 2L), QA2), "receipt mobKills immutable");

        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(null, DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, kills, 2, 2, false),
                "null eventId rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), "", "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, kills, 2, 2, false),
                "blank chapterGoalId rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "", WORLD,
                        "lease-shape", 1L, 2L, participants, kills, 2, 2, false),
                "blank siteId rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", "",
                        "lease-shape", 1L, 2L, participants, kills, 2, 2, false),
                "blank world rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "", 1L, 2L, participants, kills, 2, 2, false),
                "blank leaseId rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 0L, 2L, participants, kills, 2, 2, false),
                "non-positive startedAtMs rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 2L, 1L, participants, kills, 2, 2, false),
                "completedAtMs before startedAtMs rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 1L + SeasonDefenseReceipt.MAX_DURATION_MS + 1L,
                        participants, kills, 2, 2, false),
                "overlong defense duration rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, Set.of(), kills, 2, 2, false),
                "empty participants rejected");
        LinkedHashSet<UUID> nullParticipant = new LinkedHashSet<>();
        nullParticipant.add(QA1);
        nullParticipant.add(null);
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, nullParticipant, kills, 2, 2, false),
                "null participant rejected");
        LinkedHashSet<UUID> tooManyParticipants = new LinkedHashSet<>();
        for (int i = 0; i <= SeasonDefenseReceipt.MAX_PARTICIPANTS; i++) {
            tooManyParticipants.add(new UUID(0x5000L + i, 0x6000L + i));
        }
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, tooManyParticipants, kills, 2, 2, false),
                "too many participants rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, kills, 0, 2, false),
                "zero waves rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, kills, SeasonDefenseReceipt.MAX_WAVES + 1, 2, false),
                "too many waves rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, kills, 2, 0, false),
                "zero perWave rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, kills, 1,
                        SeasonDefenseReceipt.MAX_PER_WAVE + 1, false),
                "too many perWave rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, Map.of(), 2, 2, false),
                "empty mobKills rejected");
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, kills, 2, 3, false),
                "mobKills count mismatch waves*perWave rejected");
        LinkedHashMap<UUID, UUID> outsiderKill = new LinkedHashMap<>(kills);
        outsiderKill.put(new UUID(1L, 1L), OUTSIDER);
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, outsiderKill, 2, 2, false),
                "killer not in participants rejected");
        LinkedHashMap<UUID, UUID> nullKiller = new LinkedHashMap<>();
        nullKiller.put(new UUID(4L, 4L), null);
        expectThrows(IllegalArgumentException.class,
                () -> new SeasonDefenseReceipt(UUID.randomUUID(), DEFENSE_GOAL, "TEST_ONLY_C4_RELAY_FACILITY", WORLD,
                        "lease-shape", 1L, 2L, participants, nullKiller, 1, 1, false),
                "null killer rejected");
    }

    // ------------------------------------------------------------------ 7. Optional zero-core proof

    private static void testOptionalCoreProofAndCoreBreach(Path dir) throws Exception {
        try (SeasonLedger ledger = openC4Ledger(dir.resolve("optional.ledger"))) {
            completeMandatoryThroughStage(ledger, 4, 2);
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            SeasonDefenseReceipt receipt = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000401"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-opt",
                    Set.of(QA1), 2, 2, false);
            TestAuthority proven = new TestAuthority("lease-opt", true, true);
            DefenseOutcome outcome = engine.onDefenseSuccess(receipt, proven);
            check(outcome.main().credited(), "optional scenario main defense credited");
            check(!outcome.optionalCoreBlocked() && outcome.optional() != null && outcome.optional().credited(),
                    "explicit zero-core proof credits optional target");
            check(ledger.goalCount(4, OPTIONAL_GOAL) == 1, "optional zero-core target exactly 1");
            check(ledger.currentActiveStage(4) == 4, "optional scenario advances to stage4");
        }

        try (SeasonLedger ledger = openC4Ledger(dir.resolve("optional-failure.ledger"))) {
            completeMandatoryThroughStage(ledger, 4, 2);
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            SeasonDefenseReceipt receipt = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000402"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-opt-fail",
                    Set.of(QA1), 2, 2, false);
            DefenseOutcome outcome = engine.onDefenseSuccess(
                    receipt, new TestAuthority("lease-opt-fail", true, false, true));
            check(outcome.main().credited(), "zero-proof failure does not block main defense");
            check(outcome.optionalCoreBlocked()
                            && "OPTIONAL_CORE_NOT_PROVEN".equals(outcome.optionalBlockedReason()),
                    "zero-proof exception explicitly blocks optional target");
            check(ledger.goalCount(4, OPTIONAL_GOAL) == 0, "failed zero proof sets optional progress 0");
        }

        try (SeasonLedger ledger = openC4Ledger(dir.resolve("optional-breach.ledger"))) {
            completeMandatoryThroughStage(ledger, 4, 2);
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            SeasonDefenseReceipt breach = defenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000403"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-opt-breach",
                    Set.of(QA1), 2, 2, true);
            DefenseOutcome outcome = engine.onDefenseSuccess(
                    breach, new TestAuthority("lease-opt-breach", true, true));
            check(outcome.main().credited() && ledger.goalCount(4, DEFENSE_GOAL) == 1,
                    "core breach still advances main defense: ONE successful defense can progress mainline");
            check(outcome.optionalCoreBlocked()
                            && "OPTIONAL_CORE_BREACHED".equals(outcome.optionalBlockedReason()),
                    "core breach only blocks the optional zero-core reward");
            check(ledger.goalCount(4, OPTIONAL_GOAL) == 0,
                    "core breach never awards optional zero-core progress");
        }
    }

    // ------------------------------------------------------------------ 7b. Shared kill weights: persistence, fairness, zero-kill exclusion

    private static void testDefenseSharedKillWeightsPersistAcrossRestart(Path dir) throws Exception {
        Path ledgerPath = dir.resolve("shared-weights.ledger");
        try (SeasonLedger ledger = openC4Ledger(ledgerPath)) {
            completeMandatoryThroughStage(ledger, 4, 2);
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            Map<UUID, UUID> kills = new LinkedHashMap<>();
            for (int i = 0; i < 4; i++) kills.put(new UUID(0xA100L + i, 0xB100L + i), QA1);
            for (int i = 4; i < 6; i++) kills.put(new UUID(0xA100L + i, 0xB100L + i), QA2);
            SeasonDefenseReceipt receipt = new SeasonDefenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000501"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-shared",
                    1_000_000L, 1_120_000L, Set.of(QA1, QA2), kills, 2, 3, false);
            DefenseOutcome outcome = engine.onDefenseSuccess(
                    receipt, new TestAuthority("lease-shared", true, false));
            check(outcome.main().credited(), "uneven shared defense credited mainline");
            Map<UUID, Integer> weights = ledger.sharedGoalWeights(4, DEFENSE_GOAL);
            check(weights.getOrDefault(QA1, 0) == 4 && weights.getOrDefault(QA2, 0) == 2,
                    "shared defense target=1 stores true 4/2 kill weights, not one representative");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, SYNTHETIC.seasonId())) {
            Map<UUID, Integer> weights = reopened.sharedGoalWeights(4, DEFENSE_GOAL);
            check(weights.getOrDefault(QA1, 0) == 4 && weights.getOrDefault(QA2, 0) == 2,
                    "shared kill weights survive cold restart before chapter settlement");
            Era1C4Engine engine = new Era1C4Engine(reopened, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            C4Result confirm = engine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID,
                    BOUND_TERMINAL_ID, WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5);
            check(confirm.credited() && confirm.chapterCompleted(),
                    "reopened shared-weight C4 completes and settles");
            Map<UUID, TypedChapterRewardModels.RationalScore> scores = reopened.settledScoresForChapter(4);
            check(scoreEquals(scores.get(QA1), 260L, 3L),
                    "QA1 gets exact 4/6 defense share: 60 + 80/3 = 260/3");
            check(scoreEquals(scores.get(QA2), 40L, 3L),
                    "QA2 gets exact 2/6 defense share: 20 + 40/3 = 100/3 -> 40/3 normalized");
            verifyPoolConserved(reopened);
        }

        try (SeasonLedger ledger = openC4Ledger(dir.resolve("shared-zero-kill.ledger"))) {
            completeMandatoryThroughStage(ledger, 4, 2);
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            Map<UUID, UUID> kills = new LinkedHashMap<>();
            for (int i = 0; i < 6; i++) kills.put(new UUID(0xC100L + i, 0xD100L + i), QA1);
            SeasonDefenseReceipt receipt = new SeasonDefenseReceipt(
                    UUID.fromString("00000000-0000-4000-8000-000000000502"),
                    DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD, "lease-zero-kill",
                    1_000_000L, 1_120_000L, Set.of(QA1, QA2), kills, 2, 3, false);
            DefenseOutcome outcome = engine.onDefenseSuccess(
                    receipt, new TestAuthority("lease-zero-kill", true, false));
            check(outcome.main().credited(), "zero-kill participant does not block a valid defense");
            Map<UUID, Integer> weights = ledger.sharedGoalWeights(4, DEFENSE_GOAL);
            check(weights.getOrDefault(QA1, 0) == 6 && !weights.containsKey(QA2),
                    "zero-kill participant receives no shared kill weight");
            C4Result confirm = engine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID,
                    BOUND_TERMINAL_ID, WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5);
            check(confirm.credited() && confirm.chapterCompleted(), "zero-kill scenario completes");
            Map<UUID, TypedChapterRewardModels.RationalScore> scores = ledger.settledScoresForChapter(4);
            check(scoreEquals(scores.get(QA1), 100L), "only the real killer receives the defense weight (100 total)");
            check(!scores.containsKey(QA2), "zero-kill spectator never receives mainline defense score");
        }
    }

    // ------------------------------------------------------------------ 8. Cold restart era-request crash gap

    private static void testColdRestartEraRecovery(Path dir) throws Exception {
        Path ledgerPath = dir.resolve("restart.ledger");
        try (SeasonLedger ledger = openC4Ledger(ledgerPath)) {
            completeMandatoryThroughStage(ledger, 4, 3);
            check(ledger.currentActiveStage(4) == 4, "restart setup reached stage4");
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);
            check("CHAPTER_NOT_COMPLETED".equals(engine.recoverEraAdvanceRequest(QA1).code()),
                    "era request recovery before C4 completion refused");
            C4Result confirm = engine.onNpcInteract(QA1, true, Era1C4Engine.NPC_TERMINAL_SITE_ID,
                    BOUND_TERMINAL_ID, WORLD, 36.5, 72.0, 36.5, 37.0, 72.0, 36.5);
            check(confirm.credited() && confirm.chapterCompleted() && !confirm.eraAdvanceRequested(),
                    "C4 completes while unwired trigger leaves transition pending");
            check(ledger.eraTransitionState() == EraTransitionState.NONE
                            && ledger.isEraReadyToAdvance() && ledger.currentEra() == 0,
                    "crash-gap state: C4 completed, era transition not yet requested");
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, SYNTHETIC.seasonId())) {
            check(reopened.isChapterCompleted(4) && reopened.eraTransitionState() == EraTransitionState.NONE,
                    "cold restart preserves completed C4 with no transition");
            RecordingDifficultyTarget difficulty = new RecordingDifficultyTarget(0);
            SeasonEraTransitionAdapter adapter = new SeasonEraTransitionAdapter(reopened, difficulty);
            int[] requests = {0};
            Era1C4Engine engine = new Era1C4Engine(reopened, TerritoryPolicy.NO_LANDCLAIM,
                    BOUND_TERMINAL_ID, applicant -> {
                        requests[0]++;
                        return adapter.requestAdvance(applicant);
                    });
            check("NOT_WHITELISTED".equals(engine.recoverEraAdvanceRequest(OUTSIDER).code()),
                    "era request recovery refuses non-whitelisted applicant");
            C4Result requested = engine.recoverEraAdvanceRequest(QA1);
            check(requested.chapterCompleted() && requested.eraAdvanceRequested()
                            && "ERA_ADVANCE_REQUESTED".equals(requested.code()),
                    "cold restart requests missing era advance exactly once");
            check(reopened.eraTransitionState() == EraTransitionState.REQUESTED
                            && reopened.currentEra() == 0 && reopened.currentDifficulty() == 0,
                    "era request remains REQUESTED with era/difficulty unchanged");
            check(requests[0] == 1 && difficulty.applyCalls() == 0
                            && difficulty.verifyCalls() == 0 && difficulty.readCalls() == 0,
                    "recovery only requests advance, never applies difficulty");
            C4Result second = engine.recoverEraAdvanceRequest(QA2);
            check(!second.eraAdvanceRequested()
                            && "ERA_ADVANCE_ALREADY_ACTIVE".equals(second.code()),
                    "second era request recovery is idempotent");
            check(requests[0] == 1, "second recovery did not call requestAdvance again");
            check(reopened.nextChapterToOpen() == -1, "recovery never opens C5");
            check(reopened.eraAdvancedBy(0).isEmpty(), "recovery never confirms era advancement");
        }
    }
}

