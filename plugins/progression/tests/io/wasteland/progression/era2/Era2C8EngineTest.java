package io.wasteland.progression.era2;

import io.wasteland.progression.Era2C8RouteBridge.RouteSample;
import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.api.RegionVerificationState;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.era2.Era2C8Engine.C8Result;
import io.wasteland.progression.era2.Era2C8Engine.DefenseOutcome;
import io.wasteland.progression.era2.Era2C8Evidence.GeneratorSlotReader;
import io.wasteland.progression.era2.Era2C8Evidence.GeneratorSlotReading;
import io.wasteland.progression.era2.Era2C8Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C8Models.C8Checkpoint;
import io.wasteland.progression.season.CanonicalKV;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonLedger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.bukkit.Location;

/**
 * Pure C8 ("第一条补给航线") engine regression suite.
 *
 * <p>Usage: {@code Era2C8EngineTest <tmpDir> <C8-CANONICAL-SOURCE.json> <C7-CANONICAL-SOURCE.json>
 * <C6-CONTENT.json> <reference/full-season-candidate.json>}
 *
 * <p>Every ledger, chapter open and receipt dedup path uses the REAL SeasonLedger. P1 state/bounds are
 * exposed through a synthetic {@link RegionQueryService}; route/voyage samples still go through the REAL
 * BoatRouteTracker adapter. Stage 3 defense uses the REAL SeasonDefenseReceipt + authority contract and
 * verifies the native shared target=1 credit with real two-participant kill weights (3/1), independent
 * C8 event namespace, duplicate rejection with no extra writes, and cold-read shared receipt validation.
 * The author has NOT run this suite; Root must compile and run it after review.
 */
public final class Era2C8EngineTest {
    private static int pass = 0;
    private static final UUID VALID_C8_DEFENSE_EVENT =
            UUID.fromString("00000000-0000-4000-8000-000000000801");

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        pass++;
    }

    private static final class FakeRegions implements RegionQueryService {
        RegionSnapshot snapshot;
        boolean enabled = true;
        boolean business = true;
        boolean core = true;
        int queryCalls = 0;

        FakeRegions(RegionSnapshot snapshot) { this.snapshot = snapshot; }

        void setState(RegionState state) {
            boolean restored = state == RegionState.RESTORED;
            this.snapshot = snapshot(state, RegionOperationalState.ACTIVE, "NONE",
                    true, RegionVerificationState.VERIFIED, restored, 36, 72, 36);
        }

        @Override public boolean isEnabled() { return enabled; }
        @Override public boolean isBusinessAvailable() { return business; }
        @Override public Optional<RegionSnapshot> getRegion(String regionId) {
            queryCalls++;
            return "old_signal_station".equals(regionId) ? Optional.of(snapshot) : Optional.empty();
        }
        @Override public Collection<RegionSnapshot> getAllRegions() { return List.of(snapshot); }
        @Override public Optional<RegionSnapshot> getRegionAt(Location loc) { return Optional.empty(); }
        @Override public boolean isInRestoredSafeZone(Location loc) { return false; }
        @Override public boolean isProtectedCoreChunk(String world, int chunkX, int chunkZ) {
            return core && "wasteland".equals(world) && chunkX == 2 && chunkZ == 2;
        }
        @Override public boolean isProtectedAnchor(Location blockLoc) { return false; }
        @Override public int getWorldEra() { return 1; }
        @Override public boolean isChapterDone(int chapterId) { return chapterId <= 7; }
    }

    private static RegionSnapshot snapshot(RegionState state, RegionOperationalState op, String transition,
                                           boolean verifiedReady, RegionVerificationState verification,
                                           boolean safeZoneSuppress, int centerX, int centerY, int centerZ) {
        return new RegionSnapshot("old_signal_station", "旧信号站", state, op, transition, "",
                true, true, "wasteland", centerX, centerY, centerZ, 24, 56, 24,
                safeZoneSuppress, verifiedReady, verification.name());
    }

    private static final class FakeGenerator implements GeneratorSlotReader {
        GeneratorSlotReading reading;
        int calls = 0;
        FakeGenerator(GeneratorSlotReading reading) { this.reading = reading; }
        @Override public GeneratorSlotReading readSlot(String worldName, int x, int y, int z) {
            calls++;
            return reading;
        }
    }

    private static final class FakeTerritory implements TerritoryPolicy {
        FacilityScope scope = FacilityScope.unclaimed();
        @Override public FacilityScope claimScopeAt(String world, int x, int y, int z, UUID player) {
            return scope;
        }
    }

    private static final class FakeInventory implements DonationInventoryGateway {
        int oakBoats = 0;
        boolean abort = false;
        boolean uncertain = false;
        int debitCalls = 0;
        @Override public int countPlainMaterial(UUID player, String materialName) {
            return "OAK_BOAT".equals(materialName) ? oakBoats : 0;
        }
        @Override public boolean debitAndSave(UUID player, String materialName, int amount)
                throws UncertainDebitException {
            debitCalls++;
            if (uncertain) throw new UncertainDebitException("injected uncertain debit",new java.io.IOException("QA"));
            if (abort || !"OAK_BOAT".equals(materialName) || oakBoats < amount) return false;
            oakBoats -= amount;
            return true;
        }
    }

    private static final class FakeAuthority implements Era1C4Engine.DefenseReceiptAuthority {
        final SeasonDefenseReceipt expected;
        boolean leaseOk = true;
        boolean zeroOk = true;
        boolean siteOk = true;
        FakeAuthority(SeasonDefenseReceipt expected) { this.expected = expected; }
        @Override public boolean verifyDefenseLease(SeasonDefenseReceipt receipt) {
            return leaseOk && receipt != null && (expected == null || receipt == expected);
        }
        @Override public boolean verifySiteBinding(SeasonDefenseReceipt receipt,
                                                   String expectedFrozenSiteId, String expectedWorld) {
            return siteOk && receipt != null && expected != null && receipt == expected;
        }
        @Override public boolean verifyZeroCoreDamage(SeasonDefenseReceipt receipt) {
            return zeroOk && verifyDefenseLease(receipt);
        }
    }

    private static NpcInteraction validNpc() {
        return npc(true, Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL, Era2C8TestSupport.WORLD, 36.5, 36.5);
    }

    private static NpcInteraction npc(boolean registered, String id, UUID uuid, String role,
                                      String world, double npcX, double playerX) {
        return new NpcInteraction(registered, "信号站终端", id, uuid, role, world,
                npcX, 72.0, 36.5, playerX, 72.0, 36.5);
    }

    private static RouteSample sample(UUID player, double x, double z, UUID vessel,
                                      boolean vanillaBoat, boolean blockShip, boolean inWater, long time) {
        return new RouteSample(player, "QA", Era2C8TestSupport.WORLD, x, 62.0, z,
                true, vanillaBoat, blockShip, vessel, inWater, time);
    }

    private static SeasonDefenseReceipt defenseReceipt(
            UUID eventId, String goalId, String siteId, String world, long started,
            List<UUID> participants, int waves, int perWave, boolean coreBreached) {
        Map<UUID, UUID> kills = new LinkedHashMap<>();
        for (int i = 0; i < waves * perWave; i++) {
            UUID killer = participants.get(i % participants.size());
            kills.put(UUID.randomUUID(), killer);
        }
        return new SeasonDefenseReceipt(eventId, goalId, siteId, world, "lease-c8-test-0001",
                started, started + 10_000L, Set.copyOf(participants), kills, waves, perWave, coreBreached);
    }

    private static GeneratorSlotReading generator(int x, int y, int z, boolean loaded,
                                                  boolean registered, String id) {
        return new GeneratorSlotReading(Era2C8TestSupport.WORLD, x, y, z,
                loaded, registered, id, 1_800_000_000_000L);
    }

    public static void main(String[] args) throws Exception {
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Path.of("build", "test-tmp", "era2c8engine");
        Path c8Source = args.length > 1 ? Path.of(args[1]) : Path.of("C8-CANONICAL-SOURCE.json");
        Path c7Source = args.length > 2 ? Path.of(args[2]) : Path.of("C7-CANONICAL-SOURCE.json");
        Path c6Content = args.length > 3 ? Path.of(args[3]) : Path.of("C6-CONTENT.json");
        Path fullSeason = args.length > 4 ? Path.of(args[4]) : Path.of("reference", "full-season-candidate.json");
        Files.createDirectories(tmpDir);
        check(Files.isRegularFile(c8Source), "C8-CANONICAL-SOURCE.json exists");
        check(Files.isRegularFile(c7Source), "C7-CANONICAL-SOURCE.json exists");
        check(Files.isRegularFile(c6Content), "C6-CONTENT.json exists");
        check(Files.isRegularFile(fullSeason), "full-season candidate exists");

        Path ledgerPath = tmpDir.resolve("c8-engine.ledger");
        try (SeasonLedger ledger = Era2C8TestSupport.openC8Ledger(
                ledgerPath, fullSeason, c6Content, c7Source, c8Source)) {
            runEngineScenario(ledger);
        }

        try (SeasonLedger reopened = SeasonLedger.openExisting(ledgerPath, Era2C8TestSupport.SEASON_ID)) {
            check(reopened.isChapterCompleted(8), "cold restart preserves completed C8");
            check(!reopened.isChapterOpen(9) && !reopened.isChapterCompleted(9)
                            && reopened.frozenRules(9).isEmpty(),
                    "cold restart leaves C9 unopened/unfrozen and rewards inactive");
            check(reopened.currentEra() == 1 && reopened.currentDifficulty() == 1,
                    "cold restart preserves era=1/difficulty=1");
            check(reopened.goalCount(8, Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE) == 1,
                    "cold restart preserves C8 confirmation count");
            check(reopened.goalCount(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE) == 1,
                    "cold restart preserves C8 shared defense count=1");
            Map<UUID, Integer> c8Weights = reopened.sharedGoalWeights(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE);
            check(c8Weights.size() == 2
                            && c8Weights.getOrDefault(Era2C8TestSupport.QA1, 0) == 3
                            && c8Weights.getOrDefault(QaSeasonFixtureBuilder.QA_P3_WARP2, 0) == 1,
                    "cold restart preserves real two-player C8 shared weights 3/1");
            check(reopened.sharedGoalWeights(4, "c4_defense_hold").isEmpty(),
                    "C8 shared defense never writes into the C4 shared goal");
            Era2C8Models.Era2C8Content decoded = Era2C8Catalog.decodeFromLedger(reopened);
            check(decoded.equals(Era2C8TestSupport.compiledC8(c8Source, fullSeason).content()),
                    "cold restart strictly decodes identical C8 frozen content");
        }

        // Focused C8 cold-read shared receipt consistency tamper checks (never touch the valid ledger).
        String body = DurableCanonicalStore.readBodyReadOnly(ledgerPath);
        TreeMap<String, String> base = CanonicalKV.decode(SeasonLedger.HEADER, body);
        UUID qa2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
        String sharedQa1 = "shared.c8." + Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE + "." + Era2C8TestSupport.QA1;
        String sharedQa2 = "shared.c8." + Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE + "." + qa2;
        String eventKey = "e.c8:defense:" + Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE + ":" + VALID_C8_DEFENSE_EVENT;
        check(base.containsKey(sharedQa1) && "3".equals(base.get(sharedQa1))
                        && base.containsKey(sharedQa2) && "1".equals(base.get(sharedQa2)),
                "persisted C8 shared keys carry independent c8 namespace and true 3/1 weights");
        check(base.containsKey(eventKey), "persisted C8 shared receipt uses independent c8:defense event key");
        writeTampered(tmpDir.resolve("tamper-c8-goal.ledger"), base, m -> {
            String v = m.remove(sharedQa2);
            check(v != null, "base C8 QA2 shared weight present");
            m.put("shared.c8.c4_defense_hold." + qa2, v);
        });
        expectCorrupt(tmpDir.resolve("tamper-c8-goal.ledger"),
                "cold read rejects C8 shared key with non-C8 goal");
        writeTampered(tmpDir.resolve("tamper-c8-chapter.ledger"), base, m -> {
            String v = m.remove(sharedQa2);
            m.put("shared.c4.c8_signal_station_defense." + qa2, v);
        });
        expectCorrupt(tmpDir.resolve("tamper-c8-chapter.ledger"),
                "cold read rejects C8 shared key under wrong chapter");
        writeTampered(tmpDir.resolve("tamper-c8-mixed.ledger"), base, m ->
                m.put("contrib.c8." + Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE + "." + Era2C8TestSupport.QA1, "1"));
        expectCorrupt(tmpDir.resolve("tamper-c8-mixed.ledger"),
                "cold read rejects mixed normal + shared contribution on C8 defense goal");
        writeTampered(tmpDir.resolve("tamper-c8-noevent.ledger"), base, m -> {
            String v = m.remove(eventKey);
            check(v != null, "base C8 event key present");
            m.put("e.c8:defense:c4_defense_hold:" + VALID_C8_DEFENSE_EVENT, v);
        });
        expectCorrupt(tmpDir.resolve("tamper-c8-noevent.ledger"),
                "cold read rejects C8 shared group without its matching C8 receipt key");
        writeTampered(tmpDir.resolve("tamper-c8-cross.ledger"), base, m ->
                m.put("e.c4:defense:c4_defense_hold:" + VALID_C8_DEFENSE_EVENT, "1"));
        expectCorrupt(tmpDir.resolve("tamper-c8-cross.ledger"),
                "cold read rejects the same defense event UUID reused across C8/C4 targets");

        System.out.println("ERA2_C8_ENGINE_TEST PASS=" + pass);
    }

    private static void expectCorrupt(Path path, String message) throws Exception {
        try (SeasonLedger ignored = SeasonLedger.openExisting(path, Era2C8TestSupport.SEASON_ID)) {
            throw new AssertionError("FAIL: expected CORRUPT but reopened: " + message);
        } catch (DurableCanonicalStore.StoreException ex) {
            check(ex.reason() == DurableCanonicalStore.Reason.CORRUPT, message + " reason=" + ex.reason());
        }
    }

    private static void writeTampered(Path path, TreeMap<String, String> base,
                                      java.util.function.Consumer<TreeMap<String, String>> mutation) throws Exception {
        TreeMap<String, String> copy = new TreeMap<>(base);
        mutation.accept(copy);
        Files.write(path, DurableCanonicalStore.frameCanonicalBody(CanonicalKV.encode(SeasonLedger.HEADER, copy)));
    }

    private static void runEngineScenario(SeasonLedger ledger) {
        UUID other = UUID.fromString("99999999-9999-4999-8999-999999999999");
        FakeRegions regions = new FakeRegions(snapshot(RegionState.UNDISCOVERED,
                RegionOperationalState.ACTIVE, "NONE", true, RegionVerificationState.VERIFIED,
                false, 36, 72, 36));
        FakeTerritory territory = new FakeTerritory();
        FakeGenerator generator = new FakeGenerator(generator(39, 72, 36, true, true, "SOLAR_GENERATOR"));
        FakeInventory inventory = new FakeInventory();
        Era2C8Engine engine = new Era2C8Engine(ledger, territory);
        Era2C8OpenGate.OpenProof proof = Era2C8TestSupport.validC8Proof();

        // ---------------- access / identity guards ----------------
        check("NOT_WHITELISTED".equals(engine.onNpcStart(other, validNpc(), proof).code()),
                "non-QA player denied before any C8 action");
        check("NOT_MAIN_THREAD".equals(engine.onNpcStart(Era2C8TestSupport.QA1, validNpc(),
                new Era2C8OpenGate.OpenProof(false, true, true, 1, 1, "")).code()),
                "off-main-thread C8 action denied");
        check("C8_NOT_AUTHORIZED".equals(engine.onNpcStart(Era2C8TestSupport.QA1, validNpc(),
                new Era2C8OpenGate.OpenProof(true, false, true, 1, 1, "")).code()),
                "missing C8 QA authorization denied");
        check("NATIVE_DIFFICULTY_UNVERIFIED".equals(engine.onNpcStart(Era2C8TestSupport.QA1, validNpc(),
                new Era2C8OpenGate.OpenProof(true, true, true, 1, 0, "")).code()),
                "unverified C8 native difficulty denied");
        check(ledger.currentActiveStage(8) == 1, "access denials leave C8 at stage 1");

        // ---------------- stage 1: NPC start ----------------
        check("UNREGISTERED_NPC".equals(engine.onNpcStart(Era2C8TestSupport.QA1,
                npc(false, Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL, Era2C8TestSupport.WORLD, 36.5, 36.5), proof).code()),
                "unregistered terminal NPC rejected");
        check("UNLINKED_NPC".equals(engine.onNpcStart(Era2C8TestSupport.QA1,
                npc(true, "wrong-id", Era2C8TestSupport.TERMINAL_NPC_UUID,
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL, Era2C8TestSupport.WORLD, 36.5, 36.5), proof).code()),
                "wrong terminal NPC id rejected");
        check("UNLINKED_NPC_UUID".equals(engine.onNpcStart(Era2C8TestSupport.QA1,
                npc(true, Era2C8TestSupport.TERMINAL_NPC_ID, UUID.randomUUID(),
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL, Era2C8TestSupport.WORLD, 36.5, 36.5), proof).code()),
                "wrong terminal NPC UUID rejected");
        check("INVALID_NPC_ROLE".equals(engine.onNpcStart(Era2C8TestSupport.QA1,
                npc(true, Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                        "MEDIC", Era2C8TestSupport.WORLD, 36.5, 36.5), proof).code()),
                "wrong terminal NPC role rejected");
        check("WRONG_WORLD".equals(engine.onNpcStart(Era2C8TestSupport.QA1,
                npc(true, Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL, "other_world", 36.5, 36.5), proof).code()),
                "wrong terminal NPC world rejected");
        check("NPC_OUT_OF_SITE".equals(engine.onNpcStart(Era2C8TestSupport.QA1,
                npc(true, Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL, Era2C8TestSupport.WORLD, 50.0, 50.0), proof).code()),
                "terminal NPC displaced from frozen site rejected");
        check("PLAYER_TOO_FAR".equals(engine.onNpcStart(Era2C8TestSupport.QA1,
                npc(true, Era2C8TestSupport.TERMINAL_NPC_ID, Era2C8TestSupport.TERMINAL_NPC_UUID,
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL, Era2C8TestSupport.WORLD, 36.5, 50.0), proof).code()),
                "player too far from terminal NPC rejected");
        C8Result npcStart = engine.onNpcStart(Era2C8TestSupport.QA1, validNpc(), proof);
        check(npcStart.credited() && npcStart.newCount() == 1,
                "valid terminal NPC start credited once");
        check("ALREADY_CREDITED".equals(engine.onNpcStart(Era2C8TestSupport.QA1, validNpc(), proof).code()),
                "duplicate terminal NPC start rejected");
        check(ledger.goalCount(8, Era2C8Models.GOAL_NPC_START) == 1,
                "duplicate NPC start does not increment count");

        // ---------------- stage 1: read-only P1 state check ----------------
        check("P1_STATE_NOT_READY".equals(engine.onVerifyP1State(Era2C8TestSupport.QA1,
                Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED, regions, proof).code()),
                "UNDISCOVERED P1 state rejected at stage 1");
        FakeRegions wrongBinding = new FakeRegions(snapshot(RegionState.INVESTIGATING,
                RegionOperationalState.ACTIVE, "NONE", true, RegionVerificationState.VERIFIED,
                false, 37, 72, 36));
        check("P1_BINDING_MISMATCH".equals(engine.onVerifyP1State(Era2C8TestSupport.QA1,
                Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED, wrongBinding, proof).code()),
                "P1 region center mismatch rejected");
        int callsBefore = regions.queryCalls;
        regions.setState(RegionState.INVESTIGATING);
        C8Result p1Inv = engine.onVerifyP1State(Era2C8TestSupport.QA1,
                Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED, regions, proof);
        check(p1Inv.credited() && p1Inv.newCount() == 1,
                "native INVESTIGATING state read-only verified and credited");
        check(regions.queryCalls > callsBefore && regions.snapshot.state() == RegionState.INVESTIGATING,
                "P1 state check is a read-only RegionQueryService query (no setState)");
        check("ALREADY_CREDITED".equals(engine.onVerifyP1State(Era2C8TestSupport.QA1,
                Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED, regions, proof).code()),
                "duplicate P1 state check rejected");

        // ---------------- stage 1: single OAK_BOAT delivery ----------------
        check("INSUFFICIENT_ITEMS".equals(engine.onDonate(Era2C8TestSupport.QA1, "oak_boat", null,
                inventory, proof).code()),
                "missing OAK_BOAT rejected without debit");
        inventory.oakBoats = 2;
        C8Result boatPaid = engine.onDonate(Era2C8TestSupport.QA1, "oak_boat", null, inventory, proof);
        check(boatPaid.credited() && boatPaid.delta() == 1 && inventory.oakBoats == 1
                        && ledger.goalCount(8, Era2C8Models.GOAL_DELIVER_OAK_BOAT) == 1,
                "single OAK_BOAT actually debited and credited once");
        check(!engine.onDonate(Era2C8TestSupport.QA1, "oak_boat", null, inventory, proof).credited()
                        && ledger.goalCount(8, Era2C8Models.GOAL_DELIVER_OAK_BOAT) == 1,
                "repeat OAK_BOAT delivery cannot double-debit or double-credit");
        check(ledger.currentActiveStage(8) == 2, "stage 1 mandatory goals advance ledger to stage 2");

        // ---------------- stage 2: read-only P1 REPAIRING/RESTORED check ----------------
        check("P1_STATE_NOT_READY".equals(engine.onVerifyP1State(Era2C8TestSupport.QA1,
                Era2C8Models.GOAL_VERIFY_P1_REPAIRING, regions, proof).code()),
                "INVESTIGATING state rejected at stage-2 check (needs REPAIRING/RESTORED)");
        regions.setState(RegionState.REPAIRING);
        C8Result p1Rep = engine.onVerifyP1State(Era2C8TestSupport.QA1,
                Era2C8Models.GOAL_VERIFY_P1_REPAIRING, regions, proof);
        check(p1Rep.credited() && p1Rep.newCount() == 1,
                "native REPAIRING state read-only verified and credited");

        // ---------------- stage 2: P1 five-checkpoint vanilla boat route ----------------
        UUID vessel0 = UUID.randomUUID();
        long t = 2_000_000L;
        check("ROUTE_IGNORED".equals(engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 112, 44, vessel0, false, true, true, t), false, proof).code()),
                "BlockShips route sample ignored (not credited)");
        check("ROUTE_IGNORED".equals(engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 112, 44, vessel0, true, false, false, t + 10), false, proof).code()),
                "vanilla boat on dry land ignored");
        check("INVALID_ARGUMENT".equals(engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(other, 112, 44, vessel0, true, false, true, t + 20), false, proof).code()),
                "route sample for another player identity rejected");
        check("COORD_COUPON_SHORTCUT".equals(engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 112, 44, vessel0, true, false, true, t + 30), true, proof).code()),
                "coordinate coupon route shortcut explicitly rejected");

        UUID boatA = UUID.randomUUID();
        UUID boatB = UUID.randomUUID();
        C8Result started = engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 112, 44, boatA, true, false, true, t + 100), false, proof);
        check(!started.credited() && "ROUTE_IN_PROGRESS".equals(started.code()),
                "route starts at CP0 without credit");
        check("ROUTE_RESET".equals(engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 148, 46, boatB, true, false, true, t + 5_100), false, proof).code()),
                "mid-route boat swap resets route session");
        check(ledger.goalCount(8, Era2C8Models.GOAL_BOAT_ROUTE_RUN) == 0,
                "swapped route session leaves zero route credit");

        UUID boatC = UUID.randomUUID();
        engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 112, 44, boatC, true, false, true, t + 10_100), false, proof);
        engine.onPlayerReconnect(Era2C8TestSupport.QA1);
        check("ROUTE_IGNORED".equals(engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 148, 46, boatC, true, false, true, t + 15_100), false, proof).code()),
                "reconnect clears partial route; next CP cannot carry over");

        UUID boatD = UUID.randomUUID();
        long rt = t + 20_000L;
        List<C8Checkpoint> cps = Era2C8Models.ROUTE_CHECKPOINTS;
        C8Result routeLast = null;
        for (int i = 0; i < cps.size(); i++) {
            C8Checkpoint cp = cps.get(i);
            routeLast = engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                    sample(Era2C8TestSupport.QA1, cp.x(), cp.z(), boatD, true, false, true, rt + i * 5_000L),
                    false, proof);
        }
        check(routeLast != null && routeLast.credited() && routeLast.newCount() == 1,
                "real BoatRouteTracker traverses CP0..CP4 in order and credits route once");
        check("ALREADY_CREDITED".equals(engine.onBoatRouteSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 102, 86, boatD, true, false, true, rt + 40_000L),
                false, proof).code()),
                "completed boat route cannot be replayed for a second credit");
        check(ledger.goalCount(8, Era2C8Models.GOAL_BOAT_ROUTE_RUN) == 1,
                "boat route ledger count remains exactly 1");

        // ---------------- stage 2: bounded 12 distinct water chunks ----------------
        UUID voyager = UUID.randomUUID();
        long vt = 3_000_000L;
        check("VOYAGE_IN_PROGRESS".equals(engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 104, 40, voyager, true, false, true, vt), proof).code()),
                "voyage enters bounded route at chunk (6,2) without immediate credit");
        check("VOYAGE_IGNORED".equals(engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 105, 41, voyager, true, false, true, vt + 1_000), proof).code()),
                "same water chunk does not score twice");
        check("VOYAGE_RESET".equals(engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 500, 500, voyager, true, false, true, vt + 2_000), proof).code()),
                "sailing outside bounded voyage box resets session");
        check("VOYAGE_IGNORED".equals(engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 104, 40, voyager, false, true, true, vt + 3_000), proof).code()),
                "BlockShips voyage sample ignored");
        engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 104, 40, voyager, true, false, true, vt + 4_000), proof);
        UUID voyager2 = UUID.randomUUID();
        check("VOYAGE_RESET".equals(engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 120, 40, voyager2, true, false, true, vt + 5_000), proof).code()),
                "voyage boat swap resets session");
        check(ledger.goalCount(8, Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS) == 0,
                "all rejected/reset voyage samples leave zero progress");

        long vc = vt + 10_000L;
        engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 104, 40, voyager, true, false, true, vc), proof); // (6,2) STARTED
        C8Result ch1 = engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 120, 40, voyager, true, false, true, vc + 1_000), proof); // (7,2)
        check(ch1.credited() && ch1.newCount() == 1, "first distinct bounded water chunk credited");
        C8Result ch2 = engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 104, 40, voyager, true, false, true, vc + 2_000), proof); // (6,2)
        check(ch2.credited() && ch2.newCount() == 2, "second distinct bounded water chunk credited");
        check("ALREADY_CREDITED".equals(engine.onVoyageSample(Era2C8TestSupport.QA1,
                sample(Era2C8TestSupport.QA1, 120, 40, voyager, true, false, true, vc + 3_000), proof).code()),
                "revisiting an already-credited chunk is deduplicated by ledger receipt");
        check(ledger.goalCount(8, Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS) == 2,
                "deduplicated chunk revisit leaves count at 2");

        int[][] remainingChunks = {
                {8, 2}, {9, 2}, {9, 3}, {8, 3}, {7, 3}, {6, 3}, {6, 4}, {7, 4}, {8, 4}, {9, 4}
        };
        int expected = 2;
        for (int[] cxz : remainingChunks) {
            double px = cxz[0] * 16 + 8;
            double pz = cxz[1] * 16 + 8;
            C8Result vr = engine.onVoyageSample(Era2C8TestSupport.QA1,
                    sample(Era2C8TestSupport.QA1, px, pz, voyager, true, false, true, vc + 4_000L + expected * 1_000L),
                    proof);
            expected++;
            check(vr.credited() && vr.newCount() == expected,
                    "bounded distinct water chunk credited: " + cxz[0] + "," + cxz[1]);
        }
        check(ledger.goalCount(8, Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS) == 12,
                "voyage reaches exactly 12 distinct bounded water chunks");
        check(ledger.currentActiveStage(8) == 3, "stage 2 mandatory goals advance ledger to stage 3");
        check(!ledger.isChapterCompleted(8), "stage 2 completion does not fake-complete C8");

        // ---------------- stage 3: independent defense receipt + real authority + shared target ----------------
        regions.setState(RegionState.REPAIRING);
        check(ledger.currentActiveStage(8) == 3, "stage 3 is active for defense");
        UUID qa2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
        Map<UUID, UUID> sharedKills = new LinkedHashMap<>();
        sharedKills.put(UUID.randomUUID(), Era2C8TestSupport.QA1);
        sharedKills.put(UUID.randomUUID(), Era2C8TestSupport.QA1);
        sharedKills.put(UUID.randomUUID(), Era2C8TestSupport.QA1);
        sharedKills.put(UUID.randomUUID(), qa2);
        SeasonDefenseReceipt validReceipt = new SeasonDefenseReceipt(VALID_C8_DEFENSE_EVENT,
                Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE, Era2C8Models.P1_REGION_ID,
                Era2C8TestSupport.WORLD, "lease-c8-test-0001", 1_000_000L, 1_010_000L,
                Set.of(Era2C8TestSupport.QA1, qa2), sharedKills, 2, 2, false);
        FakeAuthority authority = new FakeAuthority(validReceipt);

        SeasonDefenseReceipt wrongGoal = defenseReceipt(UUID.randomUUID(), "c4_defense_hold",
                Era2C8Models.P1_REGION_ID, Era2C8TestSupport.WORLD, 1_000_000L,
                List.of(Era2C8TestSupport.QA1), 2, 2, false);
        check("WRONG_GOAL".equals(engine.onDefenseSuccess(regions, wrongGoal,
                new FakeAuthority(wrongGoal), proof).main().code()),
                "cross-chapter C4 defense receipt rejected by C8");
        SeasonDefenseReceipt wrongSite = defenseReceipt(UUID.randomUUID(), Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                "other_region", Era2C8TestSupport.WORLD, 1_000_000L,
                List.of(Era2C8TestSupport.QA1), 2, 2, false);
        check("WRONG_SITE".equals(engine.onDefenseSuccess(regions, wrongSite,
                new FakeAuthority(wrongSite), proof).main().code()),
                "wrong defense site receipt rejected");
        SeasonDefenseReceipt wrongWorld = defenseReceipt(UUID.randomUUID(), Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                Era2C8Models.P1_REGION_ID, "other_world", 1_000_000L,
                List.of(Era2C8TestSupport.QA1), 2, 2, false);
        check("WRONG_WORLD".equals(engine.onDefenseSuccess(regions, wrongWorld,
                new FakeAuthority(wrongWorld), proof).main().code()),
                "wrong-world defense receipt rejected");
        check("DEFENSE_AUTHORITY_REQUIRED".equals(engine.onDefenseSuccess(regions, validReceipt, null, proof)
                .main().code()), "missing Root defense authority rejected");
        FakeAuthority leaseDenied = new FakeAuthority(validReceipt);
        leaseDenied.leaseOk = false;
        check("DEFENSE_LEASE_UNVERIFIED".equals(engine.onDefenseSuccess(regions, validReceipt,
                leaseDenied, proof).main().code()),
                "invalid/foreign RegionSpawnBudget lease rejected");
        SeasonDefenseReceipt forgedParticipant = defenseReceipt(UUID.randomUUID(),
                Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE, Era2C8Models.P1_REGION_ID,
                Era2C8TestSupport.WORLD, 1_000_000L, List.of(other), 2, 2, false);
        check("NON_WHITELISTED_PARTICIPANT".equals(engine.onDefenseSuccess(regions, forgedParticipant,
                new FakeAuthority(forgedParticipant), proof).main().code()),
                "external non-QA participant receipt rejected");

        // Ledger-side explicit target/site/world allowlist (independent of engine pre-check).
        check(ledger.creditSharedDefenseContribution(8, wrongGoal) == 0
                        && ledger.creditSharedDefenseContribution(4, validReceipt) == 0
                        && ledger.creditSharedDefenseContribution(8, wrongSite) == 0
                        && ledger.creditSharedDefenseContribution(8, wrongWorld) == 0,
                "shared ledger explicitly refuses wrong goal/chapter/site/world pairs");
        check(ledger.goalCount(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE) == 0
                        && ledger.sharedGoalWeights(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE).isEmpty()
                        && !ledger.isChapterCompleted(8),
                "all rejected defense attempts write zero progress and no shared weights");

        DefenseOutcome credited = engine.onDefenseSuccess(regions, validReceipt, authority, proof);
        check(credited.main().credited() && "OK".equals(credited.main().code())
                        && ledger.goalCount(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE) == 1,
                "valid real C8 defense receipt credited atomically through shared target=1");
        Map<UUID, Integer> actualWeights = ledger.sharedGoalWeights(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE);
        check(actualWeights.size() == 2
                        && actualWeights.getOrDefault(Era2C8TestSupport.QA1, 0) == 3
                        && actualWeights.getOrDefault(qa2, 0) == 1,
                "C8 shared defense keeps both real participants with true 3/1 kill weights (no top-killer-only fallback)");
        check(credited.optional().credited()
                        && ledger.goalCount(8, Era2C8Models.GOAL_OPT_ZERO_CORE_DAMAGE) == 1,
                "optional zero-core-damage bonus keeps existing evidence-gated weight-0 credit");
        check(ledger.eventDedupKey("c8:defense:" + Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE + ":" + VALID_C8_DEFENSE_EVENT)
                        .orElse("").equals("e.c8:defense:" + Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE + ":" + VALID_C8_DEFENSE_EVENT),
                "C8 shared defense event uses its own c8:defense key namespace");
        check(!ledger.hasEventDedupKey("c4:defense:c4_defense_hold:" + VALID_C8_DEFENSE_EVENT),
                "C8 shared defense event never writes a C4 key");
        check(ledger.frozenRules(8).orElseThrow().sharedPool().isEmpty(),
                "C8 active reward pool stays empty; defense never stacks a daily reward pool");
        check(ledger.currentActiveStage(8) == 4,
                "real C8 shared defense credit advances ledger to stage 4");
        DefenseOutcome duplicate = engine.onDefenseSuccess(regions, validReceipt, authority, proof);
        check(!duplicate.main().credited() && "ALREADY_CREDITED".equals(duplicate.main().code())
                        && ledger.goalCount(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE) == 1
                        && ledger.sharedGoalWeights(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE).equals(actualWeights)
                        && ledger.goalCount(8, Era2C8Models.GOAL_OPT_ZERO_CORE_DAMAGE) == 1
                        && ledger.creditSharedDefenseContribution(8, validReceipt) == 0,
                "duplicate C8 defense receipt adds no extra shared/normal write");
        regions.setState(RegionState.RESTORED);

        // ---------------- stage 4: existing generator read-only verify ----------------
        check("P1_RESTORED_REQUIRED".equals(engine.onVerifySignalStation(Era2C8TestSupport.QA1,
                new FakeRegions(snapshot(RegionState.REPAIRING, RegionOperationalState.ACTIVE, "NONE",
                        true, RegionVerificationState.VERIFIED, false, 36, 72, 36)),
                generator, proof).code()),
                "generator verify refused until P1 is natively RESTORED");
        generator.reading = generator(39, 72, 36, true, true, "ELECTRIC_MOTOR");
        check("GENERATOR_ID_NOT_ALLOWED".equals(engine.onVerifySignalStation(Era2C8TestSupport.QA1,
                regions, generator, proof).code()),
                "wrong Slimefun generator ID rejected");
        generator.reading = generator(40, 72, 36, true, true, "SOLAR_GENERATOR");
        check("GENERATOR_SLOT_MISMATCH".equals(engine.onVerifySignalStation(Era2C8TestSupport.QA1,
                regions, generator, proof).code()),
                "generator reading outside 39/72/36 slot rejected");
        generator.reading = generator(39, 72, 36, false, true, "SOLAR_GENERATOR");
        check("GENERATOR_CHUNK_UNLOADED".equals(engine.onVerifySignalStation(Era2C8TestSupport.QA1,
                regions, generator, proof).code()),
                "unloaded generator slot rejected without force-load");
        generator.reading = generator(39, 72, 36, true, false, "SOLAR_GENERATOR");
        check("GENERATOR_NOT_REGISTERED".equals(engine.onVerifySignalStation(Era2C8TestSupport.QA1,
                regions, generator, proof).code()),
                "unregistered machine at slot rejected");
        territory.scope = FacilityScope.foreignClaim();
        generator.reading = generator(39, 72, 36, true, true, "SOLAR_GENERATOR");
        check("GENERATOR_SCOPE_MISMATCH".equals(engine.onVerifySignalStation(Era2C8TestSupport.QA1,
                regions, generator, proof).code()),
                "generator in foreign private claim rejected");
        territory.scope = FacilityScope.ownClaim("claim-c8-test");
        check("GENERATOR_SCOPE_MISMATCH".equals(engine.onVerifySignalStation(Era2C8TestSupport.QA1,
                regions, generator, proof).code()),
                "generator outside same public permission scope rejected");
        territory.scope = FacilityScope.unclaimed();
        int genCallsBefore = generator.calls;
        C8Result verified = engine.onVerifySignalStation(Era2C8TestSupport.QA1, regions, generator, proof);
        check(verified.credited() && verified.newCount() == 1 && generator.calls > genCallsBefore,
                "existing SOLAR_GENERATOR at 39/72/36 read-only verified and credited");
        generator.reading = generator(39, 72, 36, true, true, "COAL_GENERATOR");
        C8Result verifiedAgain = engine.onVerifySignalStation(Era2C8TestSupport.QA1, regions, generator, proof);
        check(!verifiedAgain.credited() && "ALREADY_CREDITED".equals(verifiedAgain.code()),
                "duplicate generator verification rejected (COAL_GENERATOR allowed but no re-credit)");

        // ---------------- stage 4: final same-NPC confirm revalidates all conditions ----------------
        generator.reading = null;
        check("GENERATOR_NOT_PRESENT".equals(engine.onConfirmSupplyRoute(Era2C8TestSupport.QA1,
                validNpc(), regions, generator, proof).code()),
                "confirm refused when generator is no longer present");
        check(ledger.goalCount(8, Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE) == 0,
                "failed confirm leaves zero confirm count");
        generator.reading = generator(39, 72, 36, true, true, "COAL_GENERATOR");
        regions.setState(RegionState.REPAIRING);
        check("P1_RESTORED_REQUIRED".equals(engine.onConfirmSupplyRoute(Era2C8TestSupport.QA1,
                validNpc(), regions, generator, proof).code()),
                "confirm refused when P1 is no longer RESTORED");
        regions.setState(RegionState.RESTORED);
        check("UNLINKED_NPC".equals(engine.onConfirmSupplyRoute(Era2C8TestSupport.QA1,
                npc(true, "wrong-id", Era2C8TestSupport.TERMINAL_NPC_UUID,
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL, Era2C8TestSupport.WORLD, 36.5, 36.5),
                regions, generator, proof).code()),
                "confirm requires the same frozen terminal NPC identity");
        int confirmationCountBefore = ledger.goalCount(8, Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE);
        C8Result confirmed = engine.onConfirmSupplyRoute(Era2C8TestSupport.QA1,
                validNpc(), regions, generator, proof);
        check(confirmed.credited() && confirmed.chapterCompleted()
                        && ledger.goalCount(8, Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE) == confirmationCountBefore + 1,
                "final confirm revalidates P1/generator/NPC/prerequisites and completes C8");
        check(!ledger.isChapterOpen(9) && !ledger.isChapterCompleted(9) && ledger.frozenRules(9).isEmpty(),
                "C8 completion never auto-opens C9");
        check(ledger.frozenRules(8).orElseThrow().sharedPool().isEmpty(),
                "C8 completion never activates/stack daily reward pools");
        C8Result replay=engine.onConfirmSupplyRoute(Era2C8TestSupport.QA1,validNpc(),regions,generator,proof);
        check(!replay.credited() && "CHAPTER_NOT_OPEN".equals(replay.code())
                        && ledger.goalCount(8,Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE)==confirmationCountBefore+1,
                "completed chapter rejects duplicate final confirm with unchanged contribution");
    }
}
