package io.wasteland.progression;

import com.google.gson.*;
import io.wasteland.progression.RegionFacilityEngine.*;
import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.logging.*;

/**
 * P1-B Stage 2 end-to-end simulation regression suite using the REAL surveyed
 * `P1-B/config/regions.yml` (`old_signal_station`) in a temporary enabled test copy.
 * NEVER mutates the original `P1-B/config/regions.yml` (`enabled: false`).
 */
public final class LostConvoyEndToEndSimTest {
    private static int passed = 0;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static final class SurveyedWorld implements WorldAccess {
        final Set<String> loadedChunks = new HashSet<>();
        final Map<String, BlockSnapshot> blocks = new HashMap<>();
        int writeCalls = 0;
        int restoreCalls = 0;

        void load(int cx, int cz) { loadedChunks.add(cx + ":" + cz); }
        void set(int x, int y, int z, BlockSnapshot s) { blocks.put(x + "," + y + "," + z, s); }
        BlockSnapshot get(int x, int y, int z) { return blocks.get(x + "," + y + "," + z); }
        void resetWrites() { writeCalls = 0; restoreCalls = 0; }

        @Override public boolean isChunkLoaded(String w, int cx, int cz) { return loadedChunks.contains(cx + ":" + cz); }
        @Override public BlockSnapshot readBlock(String w, int x, int y, int z) { return blocks.get(x + "," + y + "," + z); }

        @Override public boolean writeAnchor(String w, int x, int y, int z, AnchorKind kind, AnchorStateSpec target) {
            writeCalls++;
            String k = x + "," + y + "," + z;
            if (RegionPlan.isAirMaterial(target.material())) {
                blocks.put(k, BlockSnapshot.simple("AIR", "minecraft:air"));
            } else if (kind == AnchorKind.BANNER) {
                blocks.put(k, BlockSnapshot.banner(target.material(), target.toBlockDataString(), target.bannerPatterns()));
            } else if (kind == AnchorKind.SIGN) {
                blocks.put(k, BlockSnapshot.sign(target.material(), target.toBlockDataString(),
                        new SignStateSnapshot(target.signLines(), "BLACK", false, List.of("", "", "", ""), "BLACK", false, true)));
            } else {
                blocks.put(k, BlockSnapshot.simple(target.material(), target.toBlockDataString()));
            }
            return true;
        }

        @Override public boolean restoreBlockSnapshot(String w, int x, int y, int z, BlockSnapshot baseline) {
            restoreCalls++;
            blocks.put(x + "," + y + "," + z, baseline);
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Path realRegionsYml = Path.of(args[1]);
        Files.createDirectories(root);

        // 1. Validate untouched default config (enabled: false)
        var rawValidation = RegionConfigValidator.validate(realRegionsYml);
        check(rawValidation.valid() && rawValidation.warnings().isEmpty(),
                "real P1-B/config/regions.yml passes strict validation with 0 errors and 0 warnings");
        check(!rawValidation.plan().enabled && rawValidation.plan().regions.size() == 1,
                "real P1-B/config/regions.yml defaults safely to enabled=false with 1 region");

        // Build temporary enabled test copy without touching original file
        String enabledYaml = Files.readString(realRegionsYml, StandardCharsets.UTF_8)
                .replaceFirst("(?m)^enabled:\\s*false\\s*$", "enabled: true");
        Path testCfg = root.resolve("regions-enabled-test.yml");
        Files.writeString(testCfg, enabledYaml, StandardCharsets.UTF_8);
        var testVal = RegionConfigValidator.validate(testCfg);
        check(testVal.valid() && testVal.warnings().isEmpty() && testVal.plan().enabled,
                "temporary enabled test copy validates cleanly with 0 warnings");

        RegionPlan plan = testVal.plan();
        RegionDef station = plan.region("old_signal_station").orElseThrow();
        check(station.bounds().center().x() == 36 && station.bounds().center().y() == 72 && station.bounds().center().z() == 36,
                "center matches surveyed old_signal_station [36,72,36]");
        check(station.bounds().readonlyPreservedBlocks().contains(new BlockPos(36, 72, 37)),
                "historical AIRDROP 001 sign [36,72,37] is readonly preserved");

        // Populate exact surveyed baseline blocks from MAP-SURVEY-EVIDENCE.md
        SurveyedWorld world = new SurveyedWorld();
        world.load(2, 2);
        world.set(35, 72, 36, BlockSnapshot.simple("LANTERN", "minecraft:lantern[hanging=false,waterlogged=false]"));
        world.set(37, 72, 36, BlockSnapshot.simple("AIR", "minecraft:air"));
        world.set(37, 72, 37, BlockSnapshot.simple("AIR", "minecraft:air"));
        world.set(36, 71, 35, BlockSnapshot.simple("AIR", "minecraft:air"));
        world.set(35, 72, 37, BlockSnapshot.simple("AIR", "minecraft:air"));
        BlockSnapshot airdropSign = BlockSnapshot.sign("OAK_SIGN", "minecraft:oak_sign[rotation=0,waterlogged=false]",
                new SignStateSnapshot(List.of("AIRDROP 001", "Shared supplies", "One-time cache", "No auto refill"),
                        "BLACK", false, List.of("", "", "", ""), "BLACK", false, false));
        world.set(36, 72, 37, airdropSign);

        Map<String, MachineVerifyResult> liveMachines = new HashMap<>();
        ClaimAccess claims = new ClaimAccess() {
            @Override public ClaimStatus checkLocation(String w, int x, int z) { return ClaimStatus.ALLOWED; }
            @Override public ClaimStatus checkChunk(String w, int cx, int cz) { return ClaimStatus.ALLOWED; }
        };
        TechBlockAccess tech = new TechBlockAccess() {
            @Override public TechStatus checkBlock(String w, int x, int y, int z) { return TechStatus.CLEAR; }
            @Override public MachineVerifyResult verifyMachineAt(String w, int x, int y, int z, Collection<String> allowedIds) {
                return liveMachines.getOrDefault(x + "," + y + "," + z,
                        new MachineVerifyResult(MachineVerifyStatus.MISSING_OR_WRONG_ID, "", "missing"));
            }
        };

        RegionFacilityEngine engine = new RegionFacilityEngine(root.resolve("snaps"), world, claims, tech);
        Path ledgerFile = root.resolve("regions-v1.properties");
        String alpha = "11111111-1111-4111-8111-111111111111";
        String beta = "22222222-2222-4222-8222-222222222222";
        String charlie = "33333333-3333-4333-8333-333333333333";

        try (RegionLedger ledger = new RegionLedger(ledgerFile, plan)) {
            // 2. UNDISCOVERED anti-spoiler public export
            String undiscJson = RegionPublicExporter.toJson(plan, ledger, 0, 1800000000L,
                    Map.of("old_signal_station", RegionVerificationState.VERIFIED));
            check(!undiscJson.contains("old_signal_station") && !undiscJson.contains("旧信号站")
                    && !undiscJson.contains("36") && !undiscJson.contains("39") && !undiscJson.contains("AIRDROP"),
                    "UNDISCOVERED public export leaks zero ID, title, coords, install slot, or spoilers");

            // 3. Era I: Discovery + Investigating goals + Era lock
            check(ledger.discover("old_signal_station", alpha, "Alpha", 0, c -> true), "Era I discovery -> INVESTIGATING");
            check(engine.applyState(station, RegionState.UNDISCOVERED, RegionState.INVESTIGATING, false).outcome() == ApplyOutcome.SUCCESS,
                    "apply INVESTIGATING anchors on surveyed baseline");
            ledger.credit(new RegionLedger.Credit("old_signal_station", alpha, "Alpha", "cv_s1_station", "e1", 1), 0, c -> true);
            ledger.credit(new RegionLedger.Credit("old_signal_station", beta, "Beta", "cv_s1_cove", "e2", 1), 0, c -> true);
            for (int i = 0; i < 16; i++) {
                ledger.credit(new RegionLedger.Credit("old_signal_station", alpha, "Alpha", "cv_s1_clear", "k" + i, 1), 0, c -> true);
            }
            var txTorch = ledger.reserveDonation("old_signal_station", "tx-torch", beta, "Beta", "cv_s1_beacons", 32, 0, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txTorch.txId(), true);
            check(ledger.stageComplete("old_signal_station", RegionState.INVESTIGATING), "INVESTIGATING stage complete");
            check("AVAILABLE".equals(ledger.receipt("old_signal_station", RegionLedger.RECEIPT_INVESTIGATING, alpha))
                    && "AVAILABLE".equals(ledger.receipt("old_signal_station", RegionLedger.RECEIPT_INVESTIGATING, beta)),
                    "INVESTIGATING milestone receipts issued to eligible contributors");
            check(!ledger.readyToAdvanceTo("old_signal_station", RegionState.REPAIRING, 0, c -> true),
                    "Era I locks transition to REPAIRING until Era II (era >= 1)");

            // 4. Era II: Transition -> REPAIRING + Slimefun + sfplace break/reinstall + BoatRoute CP0..CP4 + Voyage
            check(ledger.requestTransition("old_signal_station", RegionState.REPAIRING, 1, c -> true), "request REPAIRING at Era II");
            check(ledger.beginApply("old_signal_station", RegionState.REPAIRING), "beginApply REPAIRING");
            var repApply = engine.applyState(station, RegionState.INVESTIGATING, RegionState.REPAIRING, false);
            check(repApply.outcome() == ApplyOutcome.SUCCESS && repApply.criticalVerified(), "apply REPAIRING anchors");
            check(ledger.confirmApply("old_signal_station", RegionState.REPAIRING, true, repApply.degradedDecoratives()),
                    "confirmApply REPAIRING");

            // Donations (Slimefun components + copper + bread)
            var txCirc = ledger.reserveDonation("old_signal_station", "tx-circ", alpha, "Alpha", "cv_s2_circuit", 6, 1, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txCirc.txId(), true);
            var txBat = ledger.reserveDonation("old_signal_station", "tx-bat", alpha, "Alpha", "cv_s2_battery", 4, 1, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txBat.txId(), true);
            var txCu = ledger.reserveDonation("old_signal_station", "tx-cu", beta, "Beta", "cv_s2_copper", 32, 1, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txCu.txId(), true);
            var txBr = ledger.reserveDonation("old_signal_station", "tx-br", beta, "Beta", "cv_s2_rations", 32, 1, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txBr.txId(), true);

            // sfplace slot [39,72,36]: outside slot & wrong machine rejected, break/reinstall readiness check
            var badSlot = ledger.recordMachinePlacementDetailed("old_signal_station", "cv_s2_power", alpha, "Alpha", "40_72_36", "SOLAR_GENERATOR", 1, c -> true);
            check(!badSlot.activated() && "OUTSIDE_INSTALL_SLOTS".equals(badSlot.reason()), "sfplace outside [39,72,36] rejected");
            var badId = ledger.recordMachinePlacementDetailed("old_signal_station", "cv_s2_power", alpha, "Alpha", "39_72_36", "ELECTRIC_MOTOR", 1, c -> true);
            check(!badId.activated() && "WRONG_MACHINE_ID".equals(badId.reason()), "sfplace wrong Slimefun ID rejected");
            var okPlace = ledger.recordMachinePlacementDetailed("old_signal_station", "cv_s2_power", alpha, "Alpha", "39_72_36", "SOLAR_GENERATOR", 1, c -> true);
            check(okPlace.activated() && okPlace.historicalCredited() == 1 && okPlace.readyCount() == 1,
                    "sfplace SOLAR_GENERATOR at [39,72,36] credited and ready 1/1");

            // Break drops readiness to 0/1 while preserving historical count 1/1!
            check(ledger.markMachineBroken("old_signal_station", "cv_s2_power", "39_72_36"), "mark generator broken");
            check(ledger.count("old_signal_station", "cv_s2_power") == 1
                    && ledger.readyCount("old_signal_station", "cv_s2_power") == 0,
                    "breaking generator keeps historical count=1 while dropping readyCount=0");

            // Snapshot REPAIRING public JSON + properties for cross-check with guide-patch/region_public_reader.py
            String repJson = RegionPublicExporter.toJson(plan, ledger, 1, 1800000010L,
                    Map.of("old_signal_station", RegionVerificationState.VERIFIED));
            Files.writeString(root.resolve("java-export-repairing.json"), repJson, StandardCharsets.UTF_8);
            Files.copy(ledgerFile, root.resolve("repairing-ledger.properties"), StandardCopyOption.REPLACE_EXISTING);

            // Re-install COAL_GENERATOR at [39,72,36] restores readiness with zero extra credit
            var reinstall = ledger.recordMachinePlacementDetailed("old_signal_station", "cv_s2_power", alpha, "Alpha", "39_72_36", "COAL_GENERATOR", 1, c -> true);
            check(reinstall.activated() && reinstall.historicalCredited() == 0 && reinstall.readyCount() == 1,
                    "reinstalling COAL_GENERATOR restores readiness 1/1 with 0 extra contribution");
            liveMachines.put("39,72,36", new MachineVerifyResult(MachineVerifyStatus.VALID, "COAL_GENERATOR", "verified"));

            // Real vanilla Boat CP0..CP4 route + BlockShips rejection
            BoatRouteSpec brSpec = station.findGoal("cv_s2_boat_route").orElseThrow().boatRoute();
            BoatRouteTracker tracker = new BoatRouteTracker();
            UUID boat = UUID.randomUUID();
            UUID betaId = UUID.fromString(beta);
            long t = 2_000_000L;
            var rBlockShip = tracker.sample("old_signal_station", "cv_s2_boat_route", "wasteland", brSpec,
                    new BoatRouteTracker.Sample(betaId, "Beta", "wasteland", 112, 62, 44, true, false, true, boat, true, t));
            check(rBlockShip.outcome() == BoatRouteTracker.StepOutcome.IGNORED && "blockship_not_allowed".equals(rBlockShip.reason()),
                    "real old_signal_station boat_route rejects BlockShips");
            int[][] cps = {{112, 62, 44}, {148, 62, 46}, {150, 62, 78}, {128, 62, 96}, {102, 62, 86}};
            BoatRouteTracker.StepOutcome lastOut = null;
            String routeEventId = "";
            for (int i = 0; i < cps.length; i++) {
                var sr = tracker.sample("old_signal_station", "cv_s2_boat_route", "wasteland", brSpec,
                        new BoatRouteTracker.Sample(betaId, "Beta", "wasteland", cps[i][0], cps[i][1], cps[i][2], true, true, boat, true, t + i * 5000L));
                lastOut = sr.outcome();
                routeEventId = sr.eventId();
            }
            check(lastOut == BoatRouteTracker.StepOutcome.COMPLETED && !routeEventId.isBlank(),
                    "vanilla Boat traverses surveyed CP0..CP4 route in strict order");
            check(ledger.credit(new RegionLedger.Credit("old_signal_station", beta, "Beta", "cv_s2_boat_route", routeEventId, 1), 1, c -> true) == 1,
                    "boat_route completion credited once");

            // Bounded voyage scope + BlockShips rejection
            VoyageScope vScope = station.findGoal("cv_s2_voyage").orElseThrow().voyageScope();
            check("outside_voyage_route_scope".equals(tracker.sampleVoyage("old_signal_station", "cv_s2_voyage", station.bounds(), vScope,
                    new BoatRouteTracker.Sample(betaId, "Beta", "wasteland", 500, 62, 500, true, true, boat, true, t + 40_000L)).reason()),
                    "voyage rejects sailing outside surveyed route_bounds");
            check("blockship_not_allowed".equals(tracker.sampleVoyage("old_signal_station", "cv_s2_voyage", station.bounds(), vScope,
                    new BoatRouteTracker.Sample(betaId, "Beta", "wasteland", 112, 62, 44, true, false, true, boat, true, t + 45_000L)).reason()),
                    "voyage rejects BlockShips inside route_bounds");
            // Cross chunks in a continuous serpentine path (16-block steps <= max_jump_distance 48.0) inside [88..168, 28..132]
            int voyCredited = 0;
            int stepIdx = 0;
            for (int row = 0; row < 4; row++) {
                int cx = 6 + row;
                for (int col = 0; col < 4; col++) {
                    int cz = (row % 2 == 0) ? (2 + col) : (5 - col);
                    int px = cx * 16 + 8;
                    int pz = cz * 16 + 8;
                    var vr = tracker.sampleVoyage("old_signal_station", "cv_s2_voyage", station.bounds(), vScope,
                            new BoatRouteTracker.Sample(betaId, "Beta", "wasteland", px, 62, pz, true, true, boat, true, t + 60_000L + (stepIdx++) * 5000L));
                    if (vr.outcome() == BoatRouteTracker.StepOutcome.COMPLETED) {
                        voyCredited += ledger.credit(new RegionLedger.Credit("old_signal_station", beta, "Beta", "cv_s2_voyage",
                                UUID.nameUUIDFromBytes(vr.eventId().getBytes(StandardCharsets.UTF_8)).toString(), 1), 1, c -> true);
                    }
                }
            }
            check(voyCredited == 12 && ledger.count("old_signal_station", "cv_s2_voyage") == 12,
                    "bounded voyage completes 12/12 inside surveyed route_bounds");

            // 5. SAFE_DAWN transition -> RESTORED + machine verify + banner & lamp readback + AIRDROP sign untouched
            check(engine.verifyRequiredMachines(station, ledger).verified(), "pre-RESTORED machine live check passes");
            check(ledger.requestTransition("old_signal_station", RegionState.RESTORED, 1, c -> true), "request RESTORED");
            check(ledger.beginApply("old_signal_station", RegionState.RESTORED), "beginApply RESTORED");
            var restRes = engine.applyState(station, RegionState.REPAIRING, RegionState.RESTORED, false);
            check(restRes.outcome() == ApplyOutcome.SUCCESS && restRes.criticalVerified(), "apply RESTORED anchors verified");
            check(world.get(35, 72, 36).blockDataString().contains("lit=true")
                    && world.get(37, 72, 37).bannerPatterns().equals(List.of(new BannerPatternSpec("FLOWER", "YELLOW"), new BannerPatternSpec("BORDER", "ORANGE")))
                    && world.get(36, 72, 37).matchesExactly(airdropSign),
                    "RESTORED lamp lit, WHITE_BANNER exact patterns written, readonly AIRDROP 001 sign untouched");
            check(ledger.confirmApply("old_signal_station", RegionState.RESTORED, true, true, restRes.degradedDecoratives()),
                    "confirmApply RESTORED");
            check(ledger.isDistinguished("old_signal_station", alpha) && ledger.isDistinguished("old_signal_station", beta),
                    "Alpha & Beta awarded distinguished honors");

            // 6. Daily supply + latecomer story replay anti-duplication
            String today = LocalDate.now(Expansion.ZONE).toString();
            check(ledger.beginDailySupply("old_signal_station", today, alpha)
                    && ledger.resolveDailySupply("old_signal_station", today, alpha, true)
                    && !ledger.beginDailySupply("old_signal_station", today, alpha),
                    "daily supply strictly once per Beijing day");
            check(ledger.recordStoryReplay("old_signal_station", charlie, "Charlie")
                    && !ledger.recordStoryReplay("old_signal_station", charlie, "Charlie")
                    && ledger.availableReceipts("old_signal_station", charlie).isEmpty()
                    && ledger.totalScore("old_signal_station", charlie) == 0.0,
                    "latecomer story replay once with zero duplicated shared rewards");

            // Save RESTORED public export JSON + ledger snapshot for Python comparison
            String restJson = RegionPublicExporter.toJson(plan, ledger, 1, 1800000020L,
                    Map.of("old_signal_station", RegionVerificationState.VERIFIED));
            JsonObject restObj = JsonParser.parseString(restJson).getAsJsonObject()
                    .getAsJsonArray("regions").get(0).getAsJsonObject();
            check(restObj.get("verified").getAsBoolean()
                    && restObj.get("restored_features_active").getAsBoolean()
                    && restObj.getAsJsonArray("restored_features").size() == 2,
                    "RESTORED verified export exposes safe_zone & daily_supply (airdrop_pad disabled)");
            Files.writeString(root.resolve("java-export-restored.json"), restJson, StandardCharsets.UTF_8);
            Files.copy(ledgerFile, root.resolve("restored-ledger.properties"), StandardCopyOption.REPLACE_EXISTING);

            // 7. Boundary 2: UNVERIFIED / WAITING_UNLOADED suspends features + log dedup + protection intact
            JsonObject waitObj = RegionPublicExporter.buildPublicPayload(plan, ledger, 1, 1800000030L,
                    Map.of("old_signal_station", RegionVerificationState.WAITING_UNLOADED))
                    .getAsJsonArray("regions").get(0).getAsJsonObject();
            check(!waitObj.get("verified").getAsBoolean() && waitObj.get("paused").getAsBoolean()
                    && !waitObj.get("restored_features_active").getAsBoolean()
                    && waitObj.getAsJsonArray("restored_features").isEmpty(),
                    "Boundary 2 WAITING_UNLOADED suspends restored_features in public export");
            check(RegionManager.isProtectedAnchor(plan, "wasteland", 35, 72, 36)
                    && RegionManager.isProtectedAnchor(plan, "wasteland", 36, 72, 37)
                    && RegionManager.isProtectedCoreChunk(plan, "wasteland", 2, 2)
                    && RegionManager.isInstallSlotBlock(plan, "wasteland", 39, 72, 36),
                    "Boundary 2 keeps anchor, readonly AIRDROP sign, core chunk(2,2), and slot [39,72,36] protected");

            Logger log = Logger.getLogger("LostConvoyDedup-" + UUID.randomUUID());
            log.setUseParentHandlers(false);
            List<String> logs = new ArrayList<>();
            log.addHandler(new Handler() {
                @Override public void publish(LogRecord r) { logs.add(r.getMessage()); }
                @Override public void flush() {}
                @Override public void close() {}
            });
            RegionVerificationTracker vt = new RegionVerificationTracker(log);
            vt.seedInitial(List.of("old_signal_station"), RegionVerificationState.VERIFIED, "consistent");
            for (int i = 0; i < 10; i++) vt.transition("old_signal_station", RegionVerificationState.WAITING_UNLOADED, "chunk (2,2) unloaded");
            check(logs.size() == 1, "Boundary 2 deduplicates 10 consecutive WAITING_UNLOADED polls to 1 log");

            // 8. Boundary 1: player-modified sig_lamp_core refuses rollback; clean RESTORED -> REPAIRING works with trace
            world.set(35, 72, 36, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=true]"));
            world.resetWrites();
            var rbMod = engine.rollbackToState(station, ledger, RegionState.REPAIRING);
            check(rbMod.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbMod.failures().getFirst().code() == AuditCode.PLAYER_MODIFIED_CONFLICT
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "Boundary 1 refuses rollback over player-modified sig_lamp_core powered=true (0 writes)");
            world.set(35, 72, 36, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=false]"));

            List<String> trace = new ArrayList<>();
            var rbClean = engine.rollbackToState(station, ledger, RegionState.REPAIRING, trace);
            check(rbClean.outcome() == ApplyOutcome.SUCCESS && rbClean.criticalVerified()
                    && trace.equals(List.of("LEDGER_VALIDATED", "SNAPSHOT_VALIDATED", "WORLD_PRECHECKED", "WORLD_WRITE_STARTED", "WORLD_READBACK_VERIFIED"))
                    && world.get(35, 72, 36).blockDataString().contains("lit=false")
                    && world.get(37, 72, 37).bannerPatterns().equals(List.of(new BannerPatternSpec("CROSS", "WHITE")))
                    && world.get(36, 71, 35).material().equals("SOUL_LANTERN")
                    && world.get(35, 72, 37).material().equals("SOUL_LANTERN")
                    && world.get(36, 72, 37).matchesExactly(airdropSign),
                    "Boundary 1 RESTORED -> REPAIRING precisely restores all 5 anchors while keeping AIRDROP 001 untouched");
        }

        System.out.println("LOST CONVOY END-TO-END SIM TESTS TOTAL " + passed + " PASSED");
    }
}
