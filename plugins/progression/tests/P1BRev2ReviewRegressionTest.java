package io.wasteland.progression;

import com.google.gson.*;
import io.wasteland.progression.RegionFacilityEngine.*;
import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * P1-B-rev2 regression suite directly covering every blocker and acceptance gap
 * recorded in P1-review-20261225/REVIEW.md:
 * - Blocker A: UNDISCOVERED initial world mismatch vs expected_before (zero pre-write, no force-load,
 *   no false LEDGER_AHEAD_OF_WORLD, validator rejects contradictory states.UNDISCOVERED, clean full lifecycle
 *   and rollback to real surveyed LANTERN baseline).
 * - Blocker B: Safe NO-OP recover-old on truly unstarted UNDISCOVERED + FAULT_PAUSED without snapshot
 *   (vs player-modified / unloaded refusal, and strict SNAPSHOT_INVALID fail-closed refusal whenever
 *   already started, lifecycle progress exists, transition != NONE, or snapshot is partial/corrupt),
 *   plus mid-transition write/readback failure returning FAILED_WRITE_ROLLBACK_INCOMPLETE.
 * - Blocker C: Fail-closed public export (null verification map defaults to UNVERIFIED_STARTUP,
 *   non-NONE transition APPLYING/REQUESTED pauses & clears restored_features, RegionSnapshot enforces
 *   transitionState==NONE, atomic JSON writer outputs real fixture for Python cross-check, zero leaks).
 */
public final class P1BRev2ReviewRegressionTest {
    private static int passed = 0;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static final class MockWorld implements WorldAccess {
        final Set<String> loadedChunks = new HashSet<>();
        final Map<String, BlockSnapshot> blocks = new HashMap<>();
        int writeCalls = 0;
        int restoreCalls = 0;
        String failWriteAt = null;
        String corruptReadbackAt = null;

        void load(int cx, int cz) { loadedChunks.add(cx + ":" + cz); }
        void unload(int cx, int cz) { loadedChunks.remove(cx + ":" + cz); }
        void set(int x, int y, int z, BlockSnapshot s) { blocks.put(x + "," + y + "," + z, s); }
        BlockSnapshot get(int x, int y, int z) { return blocks.get(x + "," + y + "," + z); }
        void resetCounts() { writeCalls = 0; restoreCalls = 0; }

        @Override public boolean isChunkLoaded(String w, int cx, int cz) { return loadedChunks.contains(cx + ":" + cz); }
        @Override public BlockSnapshot readBlock(String w, int x, int y, int z) { return blocks.get(x + "," + y + "," + z); }

        @Override public boolean writeAnchor(String w, int x, int y, int z, AnchorKind kind, AnchorStateSpec target) {
            writeCalls++;
            String k = x + "," + y + "," + z;
            if (k.equals(failWriteAt)) return false;
            if (k.equals(corruptReadbackAt)) {
                blocks.put(k, BlockSnapshot.simple("COBBLESTONE", "minecraft:cobblestone"));
                return true;
            }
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
            String k = x + "," + y + "," + z;
            if (k.equals(failWriteAt)) return false;
            if (k.equals(corruptReadbackAt)) {
                blocks.put(k, BlockSnapshot.simple("GRAVEL", "minecraft:gravel"));
                return true;
            }
            blocks.put(k, baseline);
            return true;
        }
    }

    private static final ClaimAccess ALLOW_CLAIMS = new ClaimAccess() {
        @Override public ClaimStatus checkLocation(String w, int x, int z) { return ClaimStatus.ALLOWED; }
        @Override public ClaimStatus checkChunk(String w, int cx, int cz) { return ClaimStatus.ALLOWED; }
    };

    private static TechBlockAccess techWith(Map<String, MachineVerifyResult> machines) {
        return new TechBlockAccess() {
            @Override public TechStatus checkBlock(String w, int x, int y, int z) { return TechStatus.CLEAR; }
            @Override public MachineVerifyResult verifyMachineAt(String w, int x, int y, int z, Collection<String> allowedIds) {
                return machines.getOrDefault(x + "," + y + "," + z,
                        new MachineVerifyResult(MachineVerifyStatus.MISSING_OR_WRONG_ID, "", "missing"));
            }
        };
    }

    private static void populateSurveyedBaseline(MockWorld world) {
        world.set(35, 72, 36, BlockSnapshot.simple("LANTERN", "minecraft:lantern[hanging=false,waterlogged=false]"));
        world.set(37, 72, 36, BlockSnapshot.simple("AIR", "minecraft:air"));
        world.set(37, 72, 37, BlockSnapshot.simple("AIR", "minecraft:air"));
        world.set(36, 71, 35, BlockSnapshot.simple("AIR", "minecraft:air"));
        world.set(35, 72, 37, BlockSnapshot.simple("AIR", "minecraft:air"));
        world.set(36, 72, 37, BlockSnapshot.sign("OAK_SIGN", "minecraft:oak_sign[rotation=0,waterlogged=false]",
                new SignStateSnapshot(List.of("AIRDROP 001", "Shared supplies", "One-time cache", "No auto refill"),
                        "BLACK", false, List.of("", "", "", ""), "BLACK", false, false)));
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Path realRegionsYml = Path.of(args[1]);
        Files.createDirectories(root);

        // Validate untouched default config (enabled: false)
        var rawVal = RegionConfigValidator.validate(realRegionsYml);
        check(rawVal.valid() && rawVal.warnings().isEmpty() && !rawVal.plan().enabled,
                "rev2 config/regions.yml defaults to enabled=false and passes strict validation with 0 warnings");

        String enabledYaml = Files.readString(realRegionsYml, StandardCharsets.UTF_8)
                .replaceFirst("(?m)^enabled:\\s*false\\s*$", "enabled: true");
        Path enabledCfg = root.resolve("regions-enabled-test.yml");
        Files.writeString(enabledCfg, enabledYaml, StandardCharsets.UTF_8);
        RegionPlan plan = RegionConfigValidator.validate(enabledCfg).plan();
        RegionDef station = plan.region("old_signal_station").orElseThrow();
        check(!station.findAnchor("sig_lamp_core").orElseThrow().states().containsKey(RegionState.UNDISCOVERED)
                        && !station.findAnchor("sig_banner").orElseThrow().states().containsKey(RegionState.UNDISCOVERED),
                "Blocker A: sig_lamp_core and sig_banner omit fake states.UNDISCOVERED overrides");

        testBlockerAConfigValidator(root, enabledYaml);
        testBlockerAFirstBootToDiscoveryAndRollback(root, plan, station);
        testBlockerBUnstartedNoopAndRefusals(root, plan, station);
        testBlockerBFailureMidTransition(root, plan, station);
        testBlockerCPublicExportContract(root, plan, station);

        System.out.println("P1-B-REV2 REVIEW REGRESSION TESTS TOTAL " + passed + " PASSED");
    }

    private static void testBlockerAConfigValidator(Path root, String baseEnabledYaml) throws Exception {
        // Inject contradictory CRITICAL states.UNDISCOVERED: COPPER_BULB while expected_before contains LANTERN
        String badCrit = baseEnabledYaml.replace(
                "INVESTIGATING: { material: COPPER_BULB, lit: false, block_data: { powered: \"false\" } }",
                "UNDISCOVERED:  { material: COPPER_BULB, lit: false, block_data: { powered: \"false\" } }\n"
                        + "          INVESTIGATING: { material: COPPER_BULB, lit: false, block_data: { powered: \"false\" } }");
        Path badCritFile = root.resolve("bad-crit-undisc.yml");
        Files.writeString(badCritFile, badCrit, StandardCharsets.UTF_8);
        var critVal = RegionConfigValidator.validate(badCritFile);
        check(!critVal.valid() && critVal.errors().stream().anyMatch(e -> e.contains("states.UNDISCOVERED") && e.contains("sig_lamp_core")),
                "Blocker A: validator rejects CRITICAL states.UNDISCOVERED contradicting expected_before");

        // Inject contradictory DECORATIVE states.UNDISCOVERED: GRAY_BANNER while expected_before contains AIR
        String badDeco = baseEnabledYaml.replace(
                "INVESTIGATING: { material: YELLOW_BANNER, patterns: [\"STRIPE_CENTER:BLACK\"] }",
                "UNDISCOVERED:  { material: GRAY_BANNER, patterns: [] }\n"
                        + "          INVESTIGATING: { material: YELLOW_BANNER, patterns: [\"STRIPE_CENTER:BLACK\"] }");
        Path badDecoFile = root.resolve("bad-deco-undisc.yml");
        Files.writeString(badDecoFile, badDeco, StandardCharsets.UTF_8);
        var decoVal = RegionConfigValidator.validate(badDecoFile);
        check(decoVal.valid() && decoVal.warnings().stream().anyMatch(w -> w.contains("states.UNDISCOVERED") && w.contains("sig_banner")),
                "Blocker A: validator warns on DECORATIVE states.UNDISCOVERED contradicting expected_before");
    }

    private static void testBlockerAFirstBootToDiscoveryAndRollback(Path root, RegionPlan plan, RegionDef station) throws Exception {
        Path dir = root.resolve("blocker-a");
        Files.createDirectories(dir);
        MockWorld world = new MockWorld();
        populateSurveyedBaseline(world);
        BlockSnapshot initialLamp = world.get(35, 72, 36);
        BlockSnapshot initialBanner = world.get(37, 72, 37);
        BlockSnapshot airdropSign = world.get(36, 72, 37);
        RegionFacilityEngine engine = new RegionFacilityEngine(dir.resolve("snaps"), world, ALLOW_CLAIMS, techWith(Map.of()));

        try (RegionLedger ledger = new RegionLedger(dir.resolve("regions-v1.properties"), plan)) {
            // (a) Unloaded chunk at first boot -> DEFERRED_UNLOADED, zero writes, no force-load
            var cUnloaded = engine.checkConsistency(station, RegionState.UNDISCOVERED, "NONE", Optional.empty(), ledger);
            check(cUnloaded.status() == ConsistencyStatus.DEFERRED_UNLOADED && world.writeCalls == 0,
                    "Blocker A: unloaded chunk defers initial consistency check with 0 writes");

            // (b) Chunk loads -> CONSISTENT (NOT LEDGER_AHEAD_OF_WORLD!) and audit fullyClean()
            world.load(2, 2);
            var cLoaded = engine.checkConsistency(station, RegionState.UNDISCOVERED, "NONE", Optional.empty(), ledger);
            var audit = engine.audit(station, RegionState.UNDISCOVERED);
            check(cLoaded.status() == ConsistencyStatus.CONSISTENT && audit.fullyClean() && world.writeCalls == 0,
                    "Blocker A: real surveyed LANTERN/AIR baseline passes initial consistency & audit cleanly (0 writes)");

            // (c) Drift on sig_lamp_core while UNDISCOVERED -> WORLD_DRIFT_CONFLICT (NOT LEDGER_AHEAD_OF_WORLD!)
            world.set(35, 72, 36, BlockSnapshot.simple("COBBLESTONE", "minecraft:cobblestone"));
            var cDrift = engine.checkConsistency(station, RegionState.UNDISCOVERED, "NONE", Optional.empty(), ledger);
            var aDrift = engine.audit(station, RegionState.UNDISCOVERED);
            check(cDrift.status() == ConsistencyStatus.WORLD_DRIFT_CONFLICT
                    && !aDrift.fullyClean() && world.writeCalls == 0,
                    "Blocker A: drifted initial anchor reports WORLD_DRIFT_CONFLICT & audit clean=false");
            world.set(35, 72, 36, initialLamp);

            // (d) Discovery -> INVESTIGATING snapshots REAL LANTERN & AIRs, writes COPPER_BULB + YELLOW_BANNER
            String alpha = "11111111-1111-4111-8111-111111111111";
            check(ledger.discover("old_signal_station", alpha, "Alpha", 0, c -> true), "Blocker A: discover succeeds");
            var applyInv = engine.applyState(station, RegionState.UNDISCOVERED, RegionState.INVESTIGATING, false);
            check(applyInv.outcome() == ApplyOutcome.SUCCESS && applyInv.criticalVerified()
                    && world.get(35, 72, 36).material().equals("COPPER_BULB")
                    && world.get(37, 72, 37).material().equals("YELLOW_BANNER")
                    && world.get(36, 72, 37).matchesExactly(airdropSign),
                    "Blocker A: INVESTIGATING snapshots real baseline and writes managed anchors safely");

            // Check snapshot actually recorded LANTERN (not fake COPPER_BULB!)
            var snaps = engine.loadSnapshot(station);
            check(snaps.get("sig_lamp_core").snapshot().matchesExactly(initialLamp)
                    && snaps.get("sig_banner").snapshot().matchesExactly(initialBanner),
                    "Blocker A: saved baseline snapshot records true LANTERN and AIR");

            // Rollback INVESTIGATING -> UNDISCOVERED restores exact real LANTERN and AIR baseline
            List<String> trace = new ArrayList<>();
            var rb = engine.rollbackToState(station, ledger, RegionState.UNDISCOVERED, trace);
            check(rb.outcome() == ApplyOutcome.SUCCESS && rb.criticalVerified()
                    && trace.equals(List.of("LEDGER_VALIDATED", "SNAPSHOT_VALIDATED", "WORLD_PRECHECKED", "WORLD_WRITE_STARTED", "WORLD_READBACK_VERIFIED"))
                    && world.get(35, 72, 36).matchesExactly(initialLamp)
                    && world.get(37, 72, 37).matchesExactly(initialBanner)
                    && world.get(36, 72, 37).matchesExactly(airdropSign),
                    "Blocker A: rollback to UNDISCOVERED restores exact real LANTERN/AIR baseline");
            check(ledger.rollbackState("old_signal_station", RegionState.UNDISCOVERED, true),
                    "Blocker A: ledger rollbackState to UNDISCOVERED succeeds");
        }
    }

    private static void testBlockerBUnstartedNoopAndRefusals(Path root, RegionPlan plan, RegionDef station) throws Exception {
        // B1: Truly unstarted UNDISCOVERED + FAULT_PAUSED + no snapshot + matching world -> safe NO-OP recovery
        Path d1 = root.resolve("blocker-b-noop");
        Files.createDirectories(d1);
        MockWorld w1 = new MockWorld();
        populateSurveyedBaseline(w1);
        w1.load(2, 2);
        BlockSnapshot initialLamp = w1.get(35, 72, 36);
        RegionFacilityEngine e1 = new RegionFacilityEngine(d1.resolve("snaps"), w1, ALLOW_CLAIMS, techWith(Map.of()));
        try (RegionLedger l1 = new RegionLedger(d1.resolve("regions-v1.properties"), plan)) {
            l1.markFaultPaused("old_signal_station", "SIMULATED_STARTUP_FAULT");
            List<String> trace = new ArrayList<>();
            var rbOk = e1.rollbackForRecoverOld(station, l1, trace);
            check(rbOk.outcome() == ApplyOutcome.SUCCESS && rbOk.criticalVerified()
                    && w1.writeCalls == 0 && w1.restoreCalls == 0
                    && w1.get(35, 72, 36).matchesExactly(initialLamp)
                    && trace.contains("SNAPSHOT_ABSENT_UNSTARTED_OK")
                    && trace.contains("WORLD_PRECHECKED_NOOP_UNSTARTED"),
                    "Blocker B: truly unstarted UNDISCOVERED + FAULT_PAUSED with no snapshot performs safe NO-OP recover-old (0 writes)");
            check(l1.recover("old_signal_station", false, true, true)
                    && l1.operationalState("old_signal_station") == RegionOperationalState.ACTIVE,
                    "Blocker B: ledger.recover clears FAULT_PAUSED -> ACTIVE after NO-OP verification");

            // B2: Unstarted region with player-modified anchor -> REFUSED (0 writes)
            l1.markFaultPaused("old_signal_station", "TEST_DRIFT");
            w1.set(35, 72, 36, BlockSnapshot.simple("COBBLESTONE", "minecraft:cobblestone"));
            w1.resetCounts();
            var rbMod = e1.rollbackForRecoverOld(station, l1);
            check(rbMod.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbMod.failures().getFirst().code() == AuditCode.PLAYER_MODIFIED_CONFLICT
                    && w1.writeCalls == 0 && w1.restoreCalls == 0,
                    "Blocker B: unstarted recover-old refuses player-modified anchor (0 writes)");

            // B3: Unstarted region with unloaded chunk -> DEFERRED_UNLOADED (0 writes)
            w1.set(35, 72, 36, initialLamp);
            w1.unload(2, 2);
            var rbUnl = e1.rollbackForRecoverOld(station, l1);
            check(rbUnl.outcome() == ApplyOutcome.DEFERRED_UNLOADED
                    && rbUnl.failures().getFirst().code() == AuditCode.CHUNK_UNLOADED
                    && w1.writeCalls == 0 && w1.restoreCalls == 0,
                    "Blocker B: unstarted recover-old defers on unloaded chunk (0 writes)");
            w1.load(2, 2);

            // B4: Started region (INVESTIGATING) with MISSING snapshot -> STRICT SNAPSHOT_INVALID refusal
            l1.recover("old_signal_station", false, true, true);
            l1.discover("old_signal_station", "11111111-1111-4111-8111-111111111111", "Alpha", 0, c -> true);
            l1.markFaultPaused("old_signal_station", "SIM_LOST_SNAP");
            w1.resetCounts();
            var rbMissInv = e1.rollbackForRecoverOld(station, l1);
            check(rbMissInv.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbMissInv.failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && w1.writeCalls == 0 && w1.restoreCalls == 0,
                    "Blocker B: started INVESTIGATING region with missing snapshot refuses recover-old (SNAPSHOT_INVALID, 0 writes)");
            var rbToUnd = e1.rollbackToState(station, l1, RegionState.UNDISCOVERED);
            check(rbToUnd.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbToUnd.failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && w1.writeCalls == 0 && w1.restoreCalls == 0,
                    "Blocker B: started INVESTIGATING region with missing snapshot refuses rollbackToState(UNDISCOVERED) (0 writes)");
        }

        // B5: UNDISCOVERED with dirty lifecycle metadata (discovered_at) + missing snapshot -> NOT treated as unstarted NO-OP!
        Path d2 = root.resolve("blocker-b-dirty");
        Files.createDirectories(d2);
        MockWorld w2 = new MockWorld();
        populateSurveyedBaseline(w2);
        w2.load(2, 2);
        RegionFacilityEngine e2 = new RegionFacilityEngine(d2.resolve("snaps"), w2, ALLOW_CLAIMS, techWith(Map.of()));
        Path f2 = d2.resolve("regions-v1.properties");
        try (RegionLedger l2 = new RegionLedger(f2, plan)) {
            l2.markFaultPaused("old_signal_station", "DIRTY_TEST");
        }
        String dirtyText = Files.readString(f2, StandardCharsets.ISO_8859_1)
                + "region.old_signal_station.discovered_at=2026-12-25T00\\:00\\:00Z\n";
        Files.writeString(f2, dirtyText, StandardCharsets.ISO_8859_1);
        try (RegionLedger l2 = new RegionLedger(f2, plan)) {
            var cDirty = e2.checkConsistency(station, RegionState.UNDISCOVERED, "NONE", Optional.empty(), l2);
            var rbDirty = e2.rollbackForRecoverOld(station, l2);
            check(cDirty.status() == ConsistencyStatus.WORLD_DRIFT_CONFLICT
                    && rbDirty.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbDirty.failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && w2.writeCalls == 0 && w2.restoreCalls == 0,
                    "Blocker B: UNDISCOVERED ledger with dirty discovered_at + missing snapshot fails closed (0 writes)");
        }

        // B6: Truly unstarted ledger with corrupt/partial snapshot file -> STRICT SNAPSHOT_INVALID refusal
        Path d3 = root.resolve("blocker-b-corrupt-snap");
        Files.createDirectories(d3.resolve("snaps"));
        MockWorld w3 = new MockWorld();
        populateSurveyedBaseline(w3);
        w3.load(2, 2);
        Files.writeString(d3.resolve("snaps").resolve("old_signal_station.json"), "{broken-json", StandardCharsets.UTF_8);
        RegionFacilityEngine e3 = new RegionFacilityEngine(d3.resolve("snaps"), w3, ALLOW_CLAIMS, techWith(Map.of()));
        try (RegionLedger l3 = new RegionLedger(d3.resolve("regions-v1.properties"), plan)) {
            l3.markFaultPaused("old_signal_station", "CORRUPT_SNAP");
            var rbCorrupt = e3.rollbackForRecoverOld(station, l3);
            check(rbCorrupt.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbCorrupt.failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && w3.writeCalls == 0 && w3.restoreCalls == 0,
                    "Blocker B: corrupt snapshot file on UNDISCOVERED region fails closed (SNAPSHOT_INVALID, 0 writes)");
        }

        // B7: Ledger stuck in APPLYING (UNDISCOVERED -> INVESTIGATING) with missing snapshot -> STRICT SNAPSHOT_INVALID
        Path d4 = root.resolve("blocker-b-applying-nosnap");
        Files.createDirectories(d4);
        MockWorld w4 = new MockWorld();
        populateSurveyedBaseline(w4);
        w4.load(2, 2);
        RegionFacilityEngine e4 = new RegionFacilityEngine(d4.resolve("snaps"), w4, ALLOW_CLAIMS, techWith(Map.of()));
        try (RegionLedger l4 = new RegionLedger(d4.resolve("regions-v1.properties"), plan)) {
            l4.requestTransition("old_signal_station", RegionState.INVESTIGATING, 0, c -> true);
            l4.beginApply("old_signal_station", RegionState.INVESTIGATING);
            var rbApp = e4.rollbackForRecoverOld(station, l4);
            check(rbApp.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbApp.failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && w4.writeCalls == 0 && w4.restoreCalls == 0,
                    "Blocker B: APPLYING transition with missing snapshot fails closed (SNAPSHOT_INVALID, 0 writes)");
        }
    }

    private static void testBlockerBFailureMidTransition(Path root, RegionPlan plan, RegionDef station) throws Exception {
        Path dir = root.resolve("blocker-b-midwrite");
        Files.createDirectories(dir);
        MockWorld world = new MockWorld();
        populateSurveyedBaseline(world);
        world.load(2, 2);
        RegionFacilityEngine engine = new RegionFacilityEngine(dir.resolve("snaps"), world, ALLOW_CLAIMS, techWith(Map.of()));

        try (RegionLedger ledger = new RegionLedger(dir.resolve("regions-v1.properties"), plan)) {
            ledger.requestTransition("old_signal_station", RegionState.INVESTIGATING, 0, c -> true);
            ledger.beginApply("old_signal_station", RegionState.INVESTIGATING);
            world.corruptReadbackAt = "35,72,36";
            var res = engine.applyState(station, RegionState.UNDISCOVERED, RegionState.INVESTIGATING, false);
            check(res.outcome() == ApplyOutcome.FAILED_WRITE_ROLLBACK_INCOMPLETE
                    && !res.criticalVerified()
                    && ledger.state("old_signal_station") == RegionState.UNDISCOVERED
                    && "APPLYING".equals(ledger.transition("old_signal_station")),
                    "Blocker B: mid-transition write/readback failure returns FAILED_WRITE_ROLLBACK_INCOMPLETE and does not commit ledger");
        }
    }

    private static void testBlockerCPublicExportContract(Path root, RegionPlan plan, RegionDef station) throws Exception {
        Path dir = root.resolve("blocker-c");
        Files.createDirectories(dir);
        Path ledgerFile = dir.resolve("regions-v1.properties");
        String alpha = "11111111-1111-4111-8111-111111111111";
        long now = 1_800_000_500L;

        try (RegionLedger ledger = new RegionLedger(ledgerFile, plan)) {
            // 1. UNDISCOVERED with null verificationStates -> fail closed + anonymous placeholder
            JsonObject pUndisc = RegionPublicExporter.buildPublicPayload(plan, ledger, 0, now, null);
            check(pUndisc.get("schema").getAsInt() == 1 && pUndisc.get("max_age_seconds").getAsInt() == 150,
                    "Blocker C: export includes schema=1 and max_age_seconds=150");
            JsonObject rUndisc = pUndisc.getAsJsonArray("regions").get(0).getAsJsonObject();
            String undiscText = RegionPublicExporter.toJsonString(pUndisc);
            check(!rUndisc.get("verified").getAsBoolean()
                    && rUndisc.get("paused").getAsBoolean()
                    && "unverified_startup".equals(rUndisc.get("verification_state").getAsString())
                    && "none".equals(rUndisc.get("transition").getAsString())
                    && !undiscText.contains("old_signal_station") && !undiscText.contains("旧信号站")
                    && !undiscText.contains("36"),
                    "Blocker C: null verificationStates fails closed to UNVERIFIED_STARTUP and leaks zero undiscovered info");

            // Advance region to RESTORED
            ledger.discover("old_signal_station", alpha, "Alpha", 0, c -> true);
            for (int i = 0; i < 16; i++) ledger.credit(new RegionLedger.Credit("old_signal_station", alpha, "Alpha", "cv_s1_clear", "k" + i, 1), 0, c -> true);
            ledger.credit(new RegionLedger.Credit("old_signal_station", alpha, "Alpha", "cv_s1_station", "v1", 1), 0, c -> true);
            ledger.credit(new RegionLedger.Credit("old_signal_station", alpha, "Alpha", "cv_s1_cove", "v2", 1), 0, c -> true);
            var txT = ledger.reserveDonation("old_signal_station", "tx-t", alpha, "Alpha", "cv_s1_beacons", 32, 0, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txT.txId(), true);
            ledger.requestTransition("old_signal_station", RegionState.REPAIRING, 1, c -> true);
            ledger.beginApply("old_signal_station", RegionState.REPAIRING);
            ledger.confirmApply("old_signal_station", RegionState.REPAIRING, true, Map.of());

            var txC = ledger.reserveDonation("old_signal_station", "tx-c", alpha, "Alpha", "cv_s2_circuit", 6, 1, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txC.txId(), true);
            var txB = ledger.reserveDonation("old_signal_station", "tx-b", alpha, "Alpha", "cv_s2_battery", 4, 1, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txB.txId(), true);
            var txCu = ledger.reserveDonation("old_signal_station", "tx-cu", alpha, "Alpha", "cv_s2_copper", 32, 1, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txCu.txId(), true);
            var txBr = ledger.reserveDonation("old_signal_station", "tx-br", alpha, "Alpha", "cv_s2_rations", 32, 1, c -> true).orElseThrow();
            ledger.resolveDonation("old_signal_station", txBr.txId(), true);
            ledger.recordMachinePlacementDetailed("old_signal_station", "cv_s2_power", alpha, "Alpha", "39_72_36", "SOLAR_GENERATOR", 1, c -> true);
            ledger.credit(new RegionLedger.Credit("old_signal_station", alpha, "Alpha", "cv_s2_boat_route", "br1", 1), 1, c -> true);
            for (int i = 0; i < 12; i++) {
                ledger.credit(new RegionLedger.Credit("old_signal_station", alpha, "Alpha", "cv_s2_voyage", "vy" + i, 1), 1, c -> true);
            }
            ledger.requestTransition("old_signal_station", RegionState.RESTORED, 1, c -> true);
            ledger.beginApply("old_signal_station", RegionState.RESTORED);

            // 2. While transition=APPLYING, even VERIFIED must fail closed (and RegionSnapshot too!)
            JsonObject pApplying = RegionPublicExporter.buildPublicPayload(plan, ledger, 1, now,
                    Map.of("old_signal_station", RegionVerificationState.VERIFIED));
            JsonObject rApp = pApplying.getAsJsonArray("regions").get(0).getAsJsonObject();
            check(rApp.get("paused").getAsBoolean()
                    && "applying".equals(rApp.get("transition").getAsString()),
                    "Blocker C: export during APPLYING marks paused=true and transition=applying");

            RegionSnapshot snapApplying = new RegionSnapshot(
                    "old_signal_station", "旧信号站", RegionState.RESTORED, RegionOperationalState.ACTIVE,
                    "APPLYING", "RESTORED", true, true, "wasteland", 36, 72, 36, 24, 56, 24, true,
                    true, RegionVerificationState.VERIFIED.name());
            RegionSnapshot snapRequested = new RegionSnapshot(
                    "old_signal_station", "旧信号站", RegionState.RESTORED, RegionOperationalState.ACTIVE,
                    "REQUESTED", "RESTORED", true, true, "wasteland", 36, 72, 36, 24, 56, 24, true,
                    true, RegionVerificationState.VERIFIED.name());
            RegionSnapshot snapVerifiedNone = new RegionSnapshot(
                    "old_signal_station", "旧信号站", RegionState.RESTORED, RegionOperationalState.ACTIVE,
                    "NONE", "", true, true, "wasteland", 36, 72, 36, 24, 56, 24, true,
                    true, RegionVerificationState.VERIFIED.name());
            check(!snapApplying.isRestoredFeaturesActive() && !snapApplying.isRestoredSafeZoneActive()
                    && !snapRequested.isRestoredFeaturesActive() && !snapRequested.isRestoredSafeZoneActive()
                    && snapVerifiedNone.isRestoredFeaturesActive() && snapVerifiedNone.isRestoredSafeZoneActive(),
                    "Blocker C: RegionSnapshot disables restored features and safe zone during APPLYING/REQUESTED");

            // Write RESTORED + APPLYING fixture? Wait: confirm RESTORED, then simulate ledger transition=APPLYING for Python cross-check
            ledger.confirmApply("old_signal_station", RegionState.RESTORED, true, true, Map.of());

            // 3. RESTORED + VERIFIED + null map -> fails closed (NEVER defaults to VERIFIED!)
            JsonObject pRestNull = RegionPublicExporter.buildPublicPayload(plan, ledger, 1, now, null);
            JsonObject rRestNull = pRestNull.getAsJsonArray("regions").get(0).getAsJsonObject();
            check(!rRestNull.get("verified").getAsBoolean()
                    && rRestNull.get("paused").getAsBoolean()
                    && !rRestNull.get("restored_features_active").getAsBoolean()
                    && rRestNull.getAsJsonArray("restored_features").isEmpty(),
                    "Blocker C: RESTORED export with null verificationStates fails closed");

            // 4. RESTORED + VERIFIED + NONE -> active, write atomic JSON + ledger fixture for Python cross-check
            JsonObject pRestOk = RegionPublicExporter.buildPublicPayload(plan, ledger, 1, now,
                    Map.of("old_signal_station", RegionVerificationState.VERIFIED));
            JsonObject rRestOk = pRestOk.getAsJsonArray("regions").get(0).getAsJsonObject();
            check(rRestOk.get("verified").getAsBoolean()
                    && !rRestOk.get("paused").getAsBoolean()
                    && rRestOk.get("restored_features_active").getAsBoolean()
                    && rRestOk.getAsJsonArray("restored_features").size() == 2,
                    "Blocker C: RESTORED + VERIFIED + NONE exposes safe_zone and daily_supply");

            Path statusJson = dir.resolve("regions-public-status.json");
            RegionPublicExporter.writeAtomic(statusJson, pRestOk);
            check(Files.isRegularFile(statusJson)
                    && JsonParser.parseString(Files.readString(statusJson, StandardCharsets.UTF_8))
                            .getAsJsonObject().get("regions_state").getAsString().equals("ok"),
                    "Blocker C: writeAtomic emits valid regions-public-status.json");

            // 5. Shutdown unavailable payload
            JsonObject pDown = RegionPublicExporter.buildUnavailablePayload(now);
            check("unavailable".equals(pDown.get("regions_state").getAsString())
                    && pDown.getAsJsonArray("regions").isEmpty(),
                    "Blocker C: buildUnavailablePayload emits clean unavailable state for shutdown");
        }

        // Write simulated RESTORED + APPLYING fixture directly for Python cross-check
        String restProps = Files.readString(ledgerFile, StandardCharsets.ISO_8859_1);
        String applyingProps = restProps.replace("region.old_signal_station.transition=NONE",
                "region.old_signal_station.transition=APPLYING");
        Files.writeString(dir.resolve("regions-v1-restored-applying.properties"), applyingProps, StandardCharsets.ISO_8859_1);
        // Save fresh valid status JSON + stale JSON + applying JSON under root/py-fixtures for external parity check
        Path pyDir = root.resolve("py-fixtures");
        Files.createDirectories(pyDir);
        Files.copy(ledgerFile, pyDir.resolve("regions-v1.properties"), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(dir.resolve("regions-public-status.json"), pyDir.resolve("regions-public-status-fresh.json"), StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(pyDir.resolve("regions-v1-restored-applying.properties"), applyingProps, StandardCharsets.ISO_8859_1);
    }
}
