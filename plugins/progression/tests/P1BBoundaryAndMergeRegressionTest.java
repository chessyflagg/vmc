package io.wasteland.progression;

import com.google.gson.*;
import io.wasteland.progression.MenuPolicy.*;
import io.wasteland.progression.RegionFacilityEngine.*;
import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.*;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;

/**
 * P1-B architecture merge & boundary convergence regression suite:
 * - Boundary 1: strict ledger-first preflight, target-state-precise rollback, refusal on unloaded chunks,
 *   missing/corrupt/mismatched snapshots, ledger faults/schema drift/disk-memory conflict/illegal transitions,
 *   player modifications (material, BlockData, Banner patterns, Sign back/glow/waxed),
 *   interrupted APPLYING recover-old semantics, and readback-verified failure reporting.
 * - Boundary 2: live verification gating (safe zone, public export, menu reward/supply suspension),
 *   100% facility protection retention while unverified, and change-only deduplicated waiting logs.
 * - 0.7.1 merge coexistence: camp buttons, Page.WEB, QUEST_DETAIL, /sfzh, slot 40 non-collision, 85 campaign goals.
 */
public final class P1BBoundaryAndMergeRegressionTest {
    private static int passed = 0;

    private static final String THREE_STAGE_YAML = """
            schema: 1
            enabled: true
            world: qa_world
            regions:
              qa_beacon:
                title: "QA三阶段信标站"
                public: true
                hide_until_discovered: false
                bounds:
                  world: qa_world
                  center: [1600, 64, 1600]
                  discover_radius: 20
                  active_radius: 48
                  safe_radius: 20
                  protected_core_chunks:
                    - [100, 100]
                stages:
                  investigating:
                    prerequisites: { min_era: 0 }
                    min_score: 5.0
                    goals:
                      g_inv: { title: "现场勘查", kind: visit, arg: "1600,64,1600,8", target: 1, weight: 10.0 }
                  repairing:
                    prerequisites: { min_era: 1 }
                    min_score: 5.0
                    goals:
                      g_rep: { title: "修复供能", kind: donate, arg: COPPER_INGOT, target: 4, weight: 2.0 }
                      g_gen:
                        title: "安装槽位电源"
                        kind: sfplace
                        arg: SOLAR_GENERATOR
                        target: 1
                        weight: 10.0
                        in_region: true
                        install_slots:
                          - [1604, 64, 1601]
                restored_features:
                  safe_zone_suppress_normal_spawns: true
                  daily_supply:
                    enabled: true
                    items:
                      - { type: VANILLA, id: BREAD, amount: 2 }
                  airdrop_landing_pad:
                    enabled: true
                    pos: [1600, 64, 1600]
                managed_anchors:
                  lamp_stage:
                    kind: LIGHT
                    severity: CRITICAL
                    pos: [1601, 65, 1601]
                    expected_before:
                      - "LANTERN[hanging=false,waterlogged=false]"
                    states:
                      INVESTIGATING: { material: COPPER_BULB, lit: false, block_data: { powered: "false" } }
                      RESTORED:      { material: COPPER_BULB, lit: true,  block_data: { powered: "false" } }
                  sign_restored:
                    kind: SIGN
                    severity: CRITICAL
                    pos: [1602, 65, 1601]
                    expected_before:
                      - "OAK_SIGN[rotation=0,waterlogged=false]"
                    states:
                      RESTORED:
                        material: OAK_SIGN
                        block_data: { rotation: "0", waterlogged: "false" }
                        lines: ["信标运行中", "三阶段测试", "", ""]
                  banner_deco:
                    kind: BANNER
                    severity: DECORATIVE
                    pos: [1603, 65, 1601]
                    expected_before:
                      - "GRAY_BANNER[rotation=0]"
                    states:
                      RESTORED: { material: WHITE_BANNER, patterns: ["CROSS:BLUE"] }
            """;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static final class TrackedWorld implements WorldAccess {
        final Set<String> loadedChunks = new HashSet<>();
        final Map<String, BlockSnapshot> blocks = new HashMap<>();
        int readCalls = 0;
        int writeCalls = 0;
        int restoreCalls = 0;
        String corruptRestoreAt = null;
        final List<String> writtenCoords = new ArrayList<>();

        void load(int cx, int cz) { loadedChunks.add(cx + ":" + cz); }
        void unload(int cx, int cz) { loadedChunks.remove(cx + ":" + cz); }
        void set(int x, int y, int z, BlockSnapshot snap) { blocks.put(x + "," + y + "," + z, snap); }
        BlockSnapshot get(int x, int y, int z) { return blocks.get(x + "," + y + "," + z); }
        void resetCounters() { readCalls = 0; writeCalls = 0; restoreCalls = 0; writtenCoords.clear(); }

        @Override public boolean isChunkLoaded(String w, int cx, int cz) { return loadedChunks.contains(cx + ":" + cz); }
        @Override public BlockSnapshot readBlock(String w, int x, int y, int z) {
            readCalls++;
            return blocks.get(x + "," + y + "," + z);
        }

        @Override public boolean writeAnchor(String w, int x, int y, int z, AnchorKind kind, AnchorStateSpec target) {
            writeCalls++;
            String k = x + "," + y + "," + z;
            writtenCoords.add(k);
            if (k.equals(corruptRestoreAt)) {
                blocks.put(k, BlockSnapshot.simple("GRAVEL", "minecraft:gravel"));
                return true;
            }
            if (kind == AnchorKind.BANNER) {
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
            writtenCoords.add(k);
            if (k.equals(corruptRestoreAt)) {
                blocks.put(k, BlockSnapshot.simple("GRAVEL", "minecraft:gravel"));
                return true;
            }
            blocks.put(k, baseline);
            return true;
        }
    }

    private static void resetBeaconBaseline(TrackedWorld w) {
        w.set(1601, 65, 1601, BlockSnapshot.simple("LANTERN", "minecraft:lantern[hanging=false,waterlogged=false]"));
        w.set(1602, 65, 1601, BlockSnapshot.sign("OAK_SIGN", "minecraft:oak_sign[rotation=0,waterlogged=false]",
                new SignStateSnapshot(List.of("原始告示", "待启", "", ""), "WHITE", false,
                        List.of("背面备注", "", "", ""), "YELLOW", true, false)));
        w.set(1603, 65, 1601, BlockSnapshot.banner("GRAY_BANNER", "minecraft:gray_banner[rotation=0]",
                List.of(new BannerPatternSpec("STRIPE_CENTER", "BLACK"))));
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Path planTsv = Path.of(args[1]);
        Files.createDirectories(root);

        testBoundary1StrictRollbackAndLedgerFirst(root.resolve("b1-strict"));
        testBoundary1RecoverOldInterruptedApplying(root.resolve("b1-recover"));
        testBoundary2VerificationGatingProtectionAndLogDedup(root.resolve("b2-verify"));
        testBoundary2MenuSuspensionAnd071MergeCoexistence(root.resolve("b2-menu"), planTsv);

        System.out.println("P1-B BOUNDARY & MERGE REGRESSION TESTS TOTAL " + passed + " PASSED");
    }

    private static void advanceToRestored(RegionDef beacon, RegionLedger ledger, RegionFacilityEngine engine, String playerUuid) throws Exception {
        check(ledger.discover(beacon.id(), playerUuid, "Alice", 0, c -> true), "discover beacon");
        // Apply INVESTIGATING anchor state (LANTERN -> COPPER_BULB[lit=false,powered=false])
        var rInv = engine.applyState(beacon, RegionState.UNDISCOVERED, RegionState.INVESTIGATING, false);
        check(rInv.outcome() == ApplyOutcome.SUCCESS && rInv.criticalVerified(), "apply INVESTIGATING anchors");

        ledger.credit(new RegionLedger.Credit(beacon.id(), playerUuid, "Alice", "g_inv", "ev-inv", 1), 0, c -> true);
        ledger.requestTransition(beacon.id(), RegionState.REPAIRING, 1, c -> true);
        ledger.beginApply(beacon.id(), RegionState.REPAIRING);
        ledger.confirmApply(beacon.id(), RegionState.REPAIRING, true, Map.of());

        var tx = ledger.reserveDonation(beacon.id(), "tx-rep-1", playerUuid, "Alice", "g_rep", 4, 1, c -> true).orElseThrow();
        ledger.resolveDonation(beacon.id(), tx.txId(), true);
        ledger.recordMachinePlacementDetailed(beacon.id(), "g_gen", playerUuid, "Alice", "1604_64_1601", "SOLAR_GENERATOR", 1, c -> true);

        ledger.requestTransition(beacon.id(), RegionState.RESTORED, 1, c -> true);
        ledger.beginApply(beacon.id(), RegionState.RESTORED);
        var rRest = engine.applyState(beacon, RegionState.REPAIRING, RegionState.RESTORED, false);
        check(rRest.outcome() == ApplyOutcome.SUCCESS && rRest.criticalVerified(), "apply RESTORED anchors");
        ledger.confirmApply(beacon.id(), RegionState.RESTORED, true, true, rRest.degradedDecoratives());
    }

    private static void testBoundary1StrictRollbackAndLedgerFirst(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(THREE_STAGE_YAML);
        RegionDef beacon = plan.region("qa_beacon").orElseThrow();
        TrackedWorld world = new TrackedWorld();
        world.load(100, 100);
        resetBeaconBaseline(world);

        ClaimAccess allowClaims = new ClaimAccess() {
            @Override public ClaimStatus checkLocation(String w, int x, int z) { return ClaimStatus.ALLOWED; }
            @Override public ClaimStatus checkChunk(String w, int cx, int cz) { return ClaimStatus.ALLOWED; }
        };
        TechBlockAccess clearTech = (w, x, y, z) -> TechStatus.CLEAR;
        RegionFacilityEngine engine = new RegionFacilityEngine(dir.resolve("snaps"), world, allowClaims, clearTech);
        Path ledgerFile = dir.resolve("regions-v1.properties");
        String alice = "11111111-1111-4111-8111-111111111111";

        try (RegionLedger ledger = new RegionLedger(ledgerFile, plan)) {
            advanceToRestored(beacon, ledger, engine, alice);

            // 1. Ledger preflight rejects rollback if disk ledger has tampered schema=99 -> ZERO world reads/writes!
            String validLedgerText = Files.readString(ledgerFile, StandardCharsets.UTF_8);
            Files.writeString(ledgerFile, validLedgerText.replace("schema=1", "schema=99"), StandardCharsets.UTF_8);
            world.resetCounters();
            List<String> traceTamper = new ArrayList<>();
            var rbTamper = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING, traceTamper);
            check(rbTamper.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbTamper.failures().getFirst().code() == AuditCode.LEDGER_INVALID
                    && world.readCalls == 0 && world.writeCalls == 0 && world.restoreCalls == 0
                    && traceTamper.equals(List.of(traceTamper.getFirst()))
                    && traceTamper.getFirst().startsWith("LEDGER_FAILED:"),
                    "tampered disk schema=99 rejected in ledger preflight with zero world reads/writes");

            // 2. Deleted ledger file rejected in ledger preflight -> ZERO world reads/writes!
            Files.delete(ledgerFile);
            world.resetCounters();
            var rbMissingLedger = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING);
            check(rbMissingLedger.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbMissingLedger.failures().getFirst().code() == AuditCode.LEDGER_INVALID
                    && world.readCalls == 0 && world.writeCalls == 0 && world.restoreCalls == 0,
                    "missing on-disk ledger rejected with zero world reads/writes");

            // 3. Disk/memory conflict rejected -> ZERO world reads/writes!
            Files.writeString(ledgerFile, validLedgerText.replace("region.qa_beacon.state=RESTORED", "region.qa_beacon.state=REPAIRING"), StandardCharsets.UTF_8);
            world.resetCounters();
            var rbConflict = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING);
            check(rbConflict.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbConflict.failures().getFirst().code() == AuditCode.LEDGER_INVALID
                    && rbConflict.message().contains("LEDGER_DISK_MEMORY_CONFLICT")
                    && world.readCalls == 0 && world.writeCalls == 0 && world.restoreCalls == 0,
                    "disk-memory state conflict rejected with zero world reads/writes");

            // Restore valid ledger file
            Files.writeString(ledgerFile, validLedgerText, StandardCharsets.UTF_8);

            // 4. Null ledger rejected fail-closed!
            world.resetCounters();
            var rbNull = engine.rollbackToState(beacon, null, RegionState.REPAIRING);
            check(rbNull.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbNull.failures().getFirst().code() == AuditCode.LEDGER_INVALID
                    && world.readCalls == 0 && world.writeCalls == 0 && world.restoreCalls == 0,
                    "null ledger refused fail-closed with zero world reads/writes");

            // 5. Unloaded chunk refuses rollback -> DEFERRED_UNLOADED, zero writes!
            world.unload(100, 100);
            world.resetCounters();
            var rbUnloaded = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING);
            check(rbUnloaded.outcome() == ApplyOutcome.DEFERRED_UNLOADED
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "unloaded chunk refuses rollback with DEFERRED_UNLOADED and zero writes");
            world.load(100, 100);

            // 6. Missing snapshot file refuses rollback -> SNAPSHOT_INVALID, zero writes!
            Path snapFile = engine.snapshotPath("qa_beacon");
            String validSnap = Files.readString(snapFile, StandardCharsets.UTF_8);
            Files.delete(snapFile);
            world.resetCounters();
            var rbNoSnap = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING);
            check(rbNoSnap.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbNoSnap.failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "missing snapshot file refused fail-closed with zero writes");

            // Corrupt/mismatched snapshot JSON
            Files.writeString(snapFile, "{not-json", StandardCharsets.UTF_8);
            world.resetCounters();
            check(engine.rollbackToState(beacon, ledger, RegionState.REPAIRING).failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "corrupt snapshot JSON refused with zero writes");
            Files.writeString(snapFile, validSnap.replace("\"x\": 1601", "\"x\": 1699"), StandardCharsets.UTF_8);
            world.resetCounters();
            check(engine.rollbackToState(beacon, ledger, RegionState.REPAIRING).failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "mismatched snapshot anchor coordinate refused with zero writes");
            Files.writeString(snapFile, validSnap, StandardCharsets.UTF_8);

            // 7. Player modifications (material, BlockData, Sign back/glow/waxed, Banner pattern) -> ZERO writes!
            // 7a. Same material, altered BlockData (powered=true)
            world.set(1601, 65, 1601, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=true]"));
            world.resetCounters();
            var rbBdMod = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING);
            check(rbBdMod.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbBdMod.failures().getFirst().code() == AuditCode.PLAYER_MODIFIED_CONFLICT
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "rollback refuses to overwrite BlockData modification (powered=true) with zero writes");
            world.set(1601, 65, 1601, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=false]"));

            // 7b. Sign back-side edited!
            world.set(1602, 65, 1601, BlockSnapshot.sign("OAK_SIGN", "minecraft:oak_sign[rotation=0,waterlogged=false]",
                    new SignStateSnapshot(List.of("信标运行中", "三阶段测试", "", ""), "BLACK", false,
                            List.of("玩家留言", "", "", ""), "BLACK", false, true)));
            world.resetCounters();
            check(engine.rollbackToState(beacon, ledger, RegionState.REPAIRING).failures().getFirst().code() == AuditCode.PLAYER_MODIFIED_CONFLICT
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "rollback refuses to overwrite Sign back-side player modification with zero writes");

            // 7c. Sign glowing text altered!
            world.set(1602, 65, 1601, BlockSnapshot.sign("OAK_SIGN", "minecraft:oak_sign[rotation=0,waterlogged=false]",
                    new SignStateSnapshot(List.of("信标运行中", "三阶段测试", "", ""), "BLACK", true,
                            List.of("", "", "", ""), "BLACK", false, true)));
            world.resetCounters();
            check(engine.rollbackToState(beacon, ledger, RegionState.REPAIRING).failures().getFirst().code() == AuditCode.PLAYER_MODIFIED_CONFLICT
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "rollback refuses to overwrite Sign glowing modification with zero writes");

            // Restore clean RESTORED sign
            world.set(1602, 65, 1601, BlockSnapshot.sign("OAK_SIGN", "minecraft:oak_sign[rotation=0,waterlogged=false]",
                    new SignStateSnapshot(List.of("信标运行中", "三阶段测试", "", ""), "BLACK", false,
                            List.of("", "", "", ""), "BLACK", false, true)));

            // 7d. Banner pattern altered!
            world.set(1603, 65, 1601, BlockSnapshot.banner("WHITE_BANNER", "minecraft:white_banner[rotation=0]",
                    List.of(new BannerPatternSpec("SKULL", "RED"))));
            world.resetCounters();
            check(engine.rollbackToState(beacon, ledger, RegionState.REPAIRING).failures().getFirst().code() == AuditCode.PLAYER_MODIFIED_CONFLICT
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "rollback refuses to overwrite Banner pattern modification with zero writes");
            world.set(1603, 65, 1601, BlockSnapshot.banner("WHITE_BANNER", "minecraft:white_banner[rotation=0]",
                    List.of(new BannerPatternSpec("CROSS", "BLUE"))));

            // 8. Partial readback failure -> FAILED_WRITE_ROLLBACK_INCOMPLETE (never reports SUCCESS!)
            world.corruptRestoreAt = "1602,65,1601";
            var rbPartial = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING);
            check(rbPartial.outcome() == ApplyOutcome.FAILED_WRITE_ROLLBACK_INCOMPLETE && !rbPartial.criticalVerified()
                    && rbPartial.failures().stream().anyMatch(f -> f.code() == AuditCode.READBACK_MISMATCH),
                    "partial rollback readback mismatch reports FAILED_WRITE_ROLLBACK_INCOMPLETE");
            world.corruptRestoreAt = null;
            // Re-align world to RESTORED for clean target-state-precise rollback test
            world.set(1601, 65, 1601, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=false]"));
            world.set(1602, 65, 1601, BlockSnapshot.sign("OAK_SIGN", "minecraft:oak_sign[rotation=0,waterlogged=false]",
                    new SignStateSnapshot(List.of("信标运行中", "三阶段测试", "", ""), "BLACK", false,
                            List.of("", "", "", ""), "BLACK", false, true)));
            world.set(1603, 65, 1601, BlockSnapshot.banner("WHITE_BANNER", "minecraft:white_banner[rotation=0]",
                    List.of(new BannerPatternSpec("CROSS", "BLUE"))));

            // 9. Target-state-precise rollback: RESTORED -> REPAIRING + exact execution-order trace!
            List<String> trace = new ArrayList<>();
            world.resetCounters();
            var rbToRepairing = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING, trace);
            check(rbToRepairing.outcome() == ApplyOutcome.SUCCESS && rbToRepairing.criticalVerified(),
                    "target-state rollback RESTORED -> REPAIRING succeeds with full readback verification");
            check(trace.equals(List.of("LEDGER_VALIDATED", "SNAPSHOT_VALIDATED", "WORLD_PRECHECKED", "WORLD_WRITE_STARTED", "WORLD_READBACK_VERIFIED")),
                    "strict rollback order trace: LEDGER_VALIDATED -> SNAPSHOT_VALIDATED -> WORLD_PRECHECKED -> WORLD_WRITE_STARTED -> WORLD_READBACK_VERIFIED");
            // lamp_stage MUST be at INVESTIGATING spec (COPPER_BULB lit=false), NOT LANTERN baseline!
            check("COPPER_BULB".equals(world.get(1601, 65, 1601).material())
                    && world.get(1601, 65, 1601).blockDataString().contains("lit=false")
                    && world.get(1601, 65, 1601).blockDataString().contains("powered=false"),
                    "RESTORED -> REPAIRING restores lamp_stage precisely to INVESTIGATING COPPER_BULB[lit=false], NOT baseline LANTERN");
            // sign_restored & banner_deco had no spec <= REPAIRING -> restored to original full baselines!
            check(world.get(1602, 65, 1601).signState().frontLines().getFirst().equals("原始告示")
                    && world.get(1602, 65, 1601).signState().backLines().getFirst().equals("背面备注")
                    && !world.get(1602, 65, 1601).signState().waxed(),
                    "RESTORED -> REPAIRING restores RESTORED-only sign to full original baseline");
            check(world.get(1603, 65, 1601).bannerPatterns().equals(List.of(new BannerPatternSpec("STRIPE_CENTER", "BLACK"))),
                    "RESTORED -> REPAIRING restores RESTORED-only banner to full original pattern baseline");
            check(ledger.rollbackState(beacon.id(), RegionState.REPAIRING, true), "commit ledger rollback to REPAIRING");

            // 10. Illegal forward rollback rejected (REPAIRING -> RESTORED) with zero world reads/writes!
            world.resetCounters();
            check(engine.rollbackToState(beacon, ledger, RegionState.RESTORED).failures().getFirst().code() == AuditCode.LEDGER_INVALID
                    && world.readCalls == 0 && world.writeCalls == 0,
                    "forward rollback REPAIRING -> RESTORED rejected by ledger preflight with zero world access");

            // 11. Target-state rollback REPAIRING -> INVESTIGATING skips already-matching anchors (0 unnecessary writes!)
            world.resetCounters();
            var rbToInv = engine.rollbackToState(beacon, ledger, RegionState.INVESTIGATING);
            check(rbToInv.outcome() == ApplyOutcome.SUCCESS && world.writeCalls == 0 && world.restoreCalls == 0,
                    "REPAIRING -> INVESTIGATING skips all anchors already at target state (0 unnecessary writes)");

            // 12. Target-state rollback REPAIRING -> UNDISCOVERED restores lamp_stage back to original LANTERN baseline!
            var rbToUndisc = engine.rollbackToState(beacon, ledger, RegionState.UNDISCOVERED);
            check(rbToUndisc.outcome() == ApplyOutcome.SUCCESS
                    && "LANTERN".equals(world.get(1601, 65, 1601).material())
                    && world.get(1601, 65, 1601).blockDataString().contains("hanging=false"),
                    "REPAIRING -> UNDISCOVERED restores lamp_stage to original LANTERN baseline");
        }
    }

    private static void testBoundary1RecoverOldInterruptedApplying(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(THREE_STAGE_YAML);
        RegionDef beacon = plan.region("qa_beacon").orElseThrow();
        TrackedWorld world = new TrackedWorld();
        world.load(100, 100);
        resetBeaconBaseline(world);
        ClaimAccess allowClaims = new ClaimAccess() {
            @Override public ClaimStatus checkLocation(String w, int x, int z) { return ClaimStatus.ALLOWED; }
            @Override public ClaimStatus checkChunk(String w, int cx, int cz) { return ClaimStatus.ALLOWED; }
        };
        TechBlockAccess clearTech = (w, x, y, z) -> TechStatus.CLEAR;
        RegionFacilityEngine engine = new RegionFacilityEngine(dir.resolve("snaps"), world, allowClaims, clearTech);
        Path ledgerFile = dir.resolve("rec.properties");
        String alice = "11111111-1111-4111-8111-111111111111";

        try (RegionLedger ledger = new RegionLedger(ledgerFile, plan)) {
            ledger.discover(beacon.id(), alice, "Alice", 0, c -> true);
            check(engine.applyState(beacon, RegionState.UNDISCOVERED, RegionState.INVESTIGATING, false).outcome() == ApplyOutcome.SUCCESS,
                    "recover-old setup: apply INVESTIGATING");
            ledger.credit(new RegionLedger.Credit(beacon.id(), alice, "Alice", "g_inv", "ev1", 1), 0, c -> true);
            ledger.requestTransition(beacon.id(), RegionState.REPAIRING, 1, c -> true);
            ledger.beginApply(beacon.id(), RegionState.REPAIRING);
            ledger.confirmApply(beacon.id(), RegionState.REPAIRING, true, Map.of());
            var txBlock = ledger.reserveDonation(beacon.id(), "tx-block-rb", alice, "Alice", "g_rep", 2, 1, c -> true).orElseThrow();
            world.resetCounters();
            var rbPending = engine.rollbackToState(beacon, ledger, RegionState.INVESTIGATING);
            check(rbPending.failures().getFirst().code() == AuditCode.LEDGER_INVALID
                    && rbPending.message().contains("PENDING_DONATION_ACTIVE")
                    && world.readCalls == 0 && world.writeCalls == 0,
                    "pending donation blocks rollback in ledger preflight with zero world access");
            ledger.resolveDonation(beacon.id(), txBlock.txId(), false);
            var tx = ledger.reserveDonation(beacon.id(), "tx1", alice, "Alice", "g_rep", 4, 1, c -> true).orElseThrow();
            ledger.resolveDonation(beacon.id(), tx.txId(), true);
            ledger.recordMachinePlacementDetailed(beacon.id(), "g_gen", alice, "Alice", "1604_64_1601", "SOLAR_GENERATOR", 1, c -> true);
            ledger.requestTransition(beacon.id(), RegionState.RESTORED, 1, c -> true);
            ledger.beginApply(beacon.id(), RegionState.RESTORED);

            // Normal `rollback` MUST refuse during APPLYING (must use recover old)!
            world.resetCounters();
            var rbApplying = engine.rollbackToState(beacon, ledger, RegionState.REPAIRING);
            check(rbApplying.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && rbApplying.message().contains("TRANSITION_APPLYING_USE_RECOVER_OLD")
                    && world.readCalls == 0 && world.writeCalls == 0,
                    "normal rollback refuses while transition=APPLYING with zero world access");

            // If snapshot is missing critical anchor sign_restored during interrupted APPLYING, fail-closed!
            world.resetCounters();
            var recMissingSnap = engine.rollbackForRecoverOld(beacon, ledger);
            check(recMissingSnap.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && recMissingSnap.failures().getFirst().code() == AuditCode.SNAPSHOT_INVALID
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "recover-old refuses when critical anchor snapshot entry is missing (zero writes)");

            // Perform real applyState so full pre-mutation snapshot (incl. sign_restored & banner_deco) is persisted atomically,
            // then simulate partial crash state (lamp_stage wrote RESTORED lit=true, sign_restored & banner_deco stayed baseline)
            BlockSnapshot origSign = world.get(1602, 65, 1601);
            BlockSnapshot origBanner = world.get(1603, 65, 1601);
            check(engine.applyState(beacon, RegionState.REPAIRING, RegionState.RESTORED, false).outcome() == ApplyOutcome.SUCCESS,
                    "recover-old setup: persist full RESTORED snapshot");
            world.set(1601, 65, 1601, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=false]"));
            world.set(1602, 65, 1601, origSign);
            world.set(1603, 65, 1601, origBanner);

            // If player modified sign_restored to COBBLESTONE during interrupted APPLYING, recover-old refuses!
            world.set(1602, 65, 1601, BlockSnapshot.simple("COBBLESTONE", "minecraft:cobblestone"));
            world.resetCounters();
            var recBad = engine.rollbackForRecoverOld(beacon, ledger);
            check(recBad.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                    && recBad.failures().getFirst().code() == AuditCode.PLAYER_MODIFIED_CONFLICT
                    && world.writeCalls == 0 && world.restoreCalls == 0,
                    "recover-old refuses to overwrite player-modified anchor during interrupted APPLYING");
            world.set(1602, 65, 1601, origSign);

            // Valid partial APPLYING -> recover-old restores lamp_stage precisely back to REPAIRING (INVESTIGATING spec lit=false)
            List<String> trace = new ArrayList<>();
            var recOk = engine.rollbackForRecoverOld(beacon, ledger, trace);
            check(recOk.outcome() == ApplyOutcome.SUCCESS && recOk.criticalVerified()
                    && trace.getFirst().equals("LEDGER_VALIDATED")
                    && "COPPER_BULB".equals(world.get(1601, 65, 1601).material())
                    && world.get(1601, 65, 1601).blockDataString().contains("lit=false")
                    && world.get(1602, 65, 1601).signState().frontLines().getFirst().equals("原始告示"),
                    "recover-old restores partial APPLYING accurately back to currentState (INVESTIGATING bulb + original sign)");
            check(ledger.recover(beacon.id(), false, true, true)
                    && ledger.state(beacon.id()) == RegionState.REPAIRING
                    && "NONE".equals(ledger.transition(beacon.id())),
                    "ledger recover old commits NONE transition cleanly after verified rollback");
        }
    }

    private static void testBoundary2VerificationGatingProtectionAndLogDedup(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(THREE_STAGE_YAML);
        RegionDef beacon = plan.region("qa_beacon").orElseThrow();

        // 1. Capture real java.util.logging records from RegionVerificationTracker
        Logger log = Logger.getLogger("P1BVerifyDedupTest-" + UUID.randomUUID());
        log.setUseParentHandlers(false);
        List<String> logs = new ArrayList<>();
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord r) { logs.add(r.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        });

        RegionVerificationTracker tracker = new RegionVerificationTracker(log);
        tracker.seedInitial(List.of("qa_beacon"), RegionVerificationState.UNVERIFIED_STARTUP, "startup");
        check(!tracker.isReady("qa_beacon") && logs.isEmpty(), "initial UNVERIFIED_STARTUP is not ready and quiet");

        // Transition UNVERIFIED_STARTUP -> WAITING_UNLOADED: logs ONCE
        check(tracker.transition("qa_beacon", RegionVerificationState.WAITING_UNLOADED, "chunk (100,100) unloaded"),
                "first transition to WAITING_UNLOADED returns true");
        check(logs.size() == 1 && logs.getFirst().contains("UNVERIFIED_STARTUP -> WAITING_UNLOADED"),
                "UNVERIFIED_STARTUP -> WAITING_UNLOADED logged once");

        // 10 consecutive duplicate polls MUST emit ZERO additional log lines!
        for (int i = 0; i < 10; i++) {
            check(!tracker.transition("qa_beacon", RegionVerificationState.WAITING_UNLOADED, "chunk (100,100) unloaded"),
                    "duplicate poll #" + (i + 1) + " suppressed");
        }
        check(logs.size() == 1, "10 consecutive WAITING_UNLOADED polls emit exactly 1 log total (zero spam)");

        // Reason change emits 1 new log line
        check(tracker.transition("qa_beacon", RegionVerificationState.WAITING_UNLOADED, "machine chunk (101,100) unloaded"),
                "reason change triggers single log");
        check(logs.size() == 2 && logs.getLast().contains("machine chunk (101,100) unloaded"),
                "reason change log recorded once (total 2)");

        // Recovery WAITING_UNLOADED -> VERIFIED emits 1 new log line
        check(tracker.transition("qa_beacon", RegionVerificationState.VERIFIED, "consistent")
                && tracker.isReady("qa_beacon") && logs.size() == 3,
                "WAITING_UNLOADED -> VERIFIED unlocks ready state and logs once (total 3)");
        for (int i = 0; i < 10; i++) {
            tracker.transition("qa_beacon", RegionVerificationState.VERIFIED, "consistent");
        }
        check(logs.size() == 3, "10 consecutive VERIFIED polls emit 0 extra logs (total still 3)");

        // Re-entry VERIFIED -> WAITING_UNLOADED logs once
        tracker.transition("qa_beacon", RegionVerificationState.WAITING_UNLOADED, "chunk (100,100) unloaded");
        check(!tracker.isReady("qa_beacon") && logs.size() == 4, "VERIFIED -> WAITING_UNLOADED logs once (total 4)");

        // Transition-deferral log dedup
        int beforeDef = logs.size();
        for (int i = 0; i < 10; i++) {
            tracker.logTransitionDeferred("qa_beacon", "unloaded-RESTORED", "anchor chunk unloaded");
        }
        check(logs.size() == beforeDef + 1, "10 repeated deferred transition polls emit exactly 1 log");
        tracker.logTransitionDeferred("qa_beacon", "machine-unloaded-RESTORED", "sfplace chunk unloaded");
        check(logs.size() == beforeDef + 2, "deferred reason change emits 1 more log");
        tracker.clearTransitionDeferred("qa_beacon");
        tracker.logTransitionDeferred("qa_beacon", "machine-unloaded-RESTORED", "sfplace chunk unloaded");
        check(logs.size() == beforeDef + 3, "cleared deferral logs once again on fresh cycle");

        // 2. RegionSnapshot gating for restored features & safe zone
        RegionSnapshot unverifiedSnap = new RegionSnapshot(
                "qa_beacon", "QA三阶段信标站", RegionState.RESTORED, RegionOperationalState.ACTIVE,
                "NONE", "", true, false, "qa_world", 1600, 64, 1600, 20, 48, 20, true,
                false, RegionVerificationState.WAITING_UNLOADED.name());
        check(!unverifiedSnap.isRestoredSafeZoneActive() && !unverifiedSnap.isRestoredFeaturesActive(),
                "unverified RESTORED snapshot suspends safe zone & restored features");

        RegionSnapshot verifiedSnap = new RegionSnapshot(
                "qa_beacon", "QA三阶段信标站", RegionState.RESTORED, RegionOperationalState.ACTIVE,
                "NONE", "", true, false, "qa_world", 1600, 64, 1600, 20, 48, 20, true,
                true, RegionVerificationState.VERIFIED.name());
        check(verifiedSnap.isRestoredSafeZoneActive() && verifiedSnap.isRestoredFeaturesActive(),
                "verified ACTIVE RESTORED snapshot enables safe zone & restored features");

        // 3. Public export suspends restored_features while unverified, restores when verified
        String alice = "11111111-1111-4111-8111-111111111111";
        try (RegionLedger ledger = new RegionLedger(dir.resolve("exp.properties"), plan)) {
            ledger.discover(beacon.id(), alice, "Alice", 0, c -> true);
            ledger.credit(new RegionLedger.Credit(beacon.id(), alice, "Alice", "g_inv", "ev1", 1), 0, c -> true);
            ledger.requestTransition(beacon.id(), RegionState.REPAIRING, 1, c -> true);
            ledger.beginApply(beacon.id(), RegionState.REPAIRING);
            ledger.confirmApply(beacon.id(), RegionState.REPAIRING, true, Map.of());
            var tx = ledger.reserveDonation(beacon.id(), "tx1", alice, "Alice", "g_rep", 4, 1, c -> true).orElseThrow();
            ledger.resolveDonation(beacon.id(), tx.txId(), true);
            ledger.recordMachinePlacementDetailed(beacon.id(), "g_gen", alice, "Alice", "1604_64_1601", "SOLAR_GENERATOR", 1, c -> true);
            ledger.requestTransition(beacon.id(), RegionState.RESTORED, 1, c -> true);
            ledger.beginApply(beacon.id(), RegionState.RESTORED);
            ledger.confirmApply(beacon.id(), RegionState.RESTORED, true, true, Map.of());

            JsonObject expWait = RegionPublicExporter.buildPublicPayload(plan, ledger, 1, 1800000000L,
                    Map.of("qa_beacon", RegionVerificationState.WAITING_UNLOADED));
            JsonObject itemWait = expWait.getAsJsonArray("regions").get(0).getAsJsonObject();
            check(!itemWait.get("verified").getAsBoolean()
                    && itemWait.get("paused").getAsBoolean()
                    && "waiting_unloaded".equals(itemWait.get("verification_state").getAsString())
                    && !itemWait.get("restored_features_active").getAsBoolean()
                    && itemWait.getAsJsonArray("restored_features").isEmpty(),
                    "public export marks WAITING_UNLOADED unverified/paused and suppresses restored_features");

            JsonObject expOk = RegionPublicExporter.buildPublicPayload(plan, ledger, 1, 1800000001L,
                    Map.of("qa_beacon", RegionVerificationState.VERIFIED));
            JsonObject itemOk = expOk.getAsJsonArray("regions").get(0).getAsJsonObject();
            check(itemOk.get("verified").getAsBoolean()
                    && !itemOk.get("paused").getAsBoolean()
                    && "verified".equals(itemOk.get("verification_state").getAsString())
                    && itemOk.get("restored_features_active").getAsBoolean()
                    && itemOk.getAsJsonArray("restored_features").size() == 3,
                    "public export restores active restored_features once VERIFIED");
        }

        // 4. Facility protection remains 100% ACTIVE independent of verification state or ledger availability!
        check(RegionManager.isProtectedAnchor(plan, "qa_world", 1601, 65, 1601)
                && RegionManager.isProtectedAnchor(plan, "qa_world", 1602, 65, 1601)
                && RegionManager.isProtectedCoreChunk(plan, "qa_world", 100, 100)
                && RegionManager.isInstallSlotBlock(plan, "qa_world", 1604, 64, 1601),
                "anchor, core chunk, and install-slot protection remain 100% ACTIVE while unverified");
    }

    private static void testBoundary2MenuSuspensionAnd071MergeCoexistence(Path dir, Path planTsv) throws Exception {
        Files.createDirectories(dir);
        CampaignPlan plan = CampaignPlan.read(Files.newInputStream(planTsv));
        check(plan.goals.size() == 85, "0.7.1 campaign.tsv retains all 85 original world goals");

        // 1. MenuPolicy merges 0.7.1 (WEB, QUEST_DETAIL, CAMP_*) + P1-B (REGIONS, REGION_DETAIL, slot 40)
        check(MenuPolicy.parentOf(Page.WEB) == Page.HOME, "0.7.1 Page.WEB preserved");
        check(MenuPolicy.parentOf(Page.REGION_DETAIL) == Page.REGIONS && MenuPolicy.parentOf(Page.REGIONS) == Page.HOME,
                "P1-B REGIONS/REGION_DETAIL navigation preserved");
        check(AllowedCommand.resolve("CAMP_HOME").isPresent()
                && AllowedCommand.resolve("CAMP_SET").isPresent()
                && AllowedCommand.resolve("CAMP_STATUS").isPresent(),
                "0.7.1 camp whitelisted commands preserved");
        check(MenuPolicy.parseSubcommand("regions").orElseThrow() == Page.REGIONS
                && MenuPolicy.parseSubcommand("tools").orElseThrow() == Page.TOOLS,
                "merged /menu subcommands work together");

        // 2. Menu UI suspends reward & daily supply buttons when unverifiedPending=true, restores when false
        try (CampaignLedger ledger = new CampaignLedger(dir.resolve("camp.properties"), plan)) {
            boolean[] unverified = {true};
            AtomicInteger claimCalls = new AtomicInteger();
            AtomicInteger supplyCalls = new AtomicInteger();
            Queue<Runnable> q = new ArrayDeque<>();
            Map<Inventory, Map<Integer, Material>> mats = new IdentityHashMap<>();
            Map<Inventory, Map<Integer, String>> names = new IdentityHashMap<>();

            CampaignMenu.UiBackend ui = new CampaignMenu.UiBackend() {
                @Override public Inventory createInventory(InventoryHolder holder, int size, String title) {
                    Inventory inv = (Inventory) Proxy.newProxyInstance(Inventory.class.getClassLoader(),
                            new Class<?>[]{Inventory.class}, (p, m, a) -> switch (m.getName()) {
                                case "getHolder" -> holder;
                                case "getSize" -> size;
                                case "getType" -> InventoryType.CHEST;
                                case "equals" -> p == a[0];
                                case "hashCode" -> System.identityHashCode(p);
                                default -> m.getReturnType() == boolean.class ? false : m.getReturnType() == int.class ? 0 : null;
                            });
                    mats.put(inv, new HashMap<>());
                    names.put(inv, new HashMap<>());
                    return inv;
                }
                @Override public void setSlot(Inventory inv, int slot, Material mat, String name, List<String> lore) {
                    mats.get(inv).put(slot, mat);
                    names.get(inv).put(slot, name);
                }
            };

            HandbookController.Gateway gw = new HandbookController.Gateway() {
                @Override public HandbookSnapshot collect(Player p, boolean forceRefresh) {
                    var camp = new HandbookSnapshot.CampaignSummary(0, 0, true, false, false, "NONE", 0, 16, false, true, "", List.of());
                    var card = new HandbookSnapshot.RegionCard(
                            "qa_beacon", "QA三阶段信标站", "RESTORED", "已恢复", unverified[0], false,
                            "1600, 64, 1600", "摘要", 25.0, true, false, true, !unverified[0], true,
                            unverified[0] ? List.of() : List.of(RegionLedger.RECEIPT_REPAIRING),
                            List.of(), List.of(), unverified[0],
                            unverified[0] ? RegionVerificationState.WAITING_UNLOADED.displayName() : RegionVerificationState.VERIFIED.displayName());
                    var reg = new HandbookSnapshot.RegionMenuSummary(true, unverified[0] ? 0 : 1, List.of(card));
                    var tools = new HandbookSnapshot.ToolsSummary(true, true, true, true, true);
                    var tech = new HandbookSnapshot.TechSummary(true, true, true, false, true, true, true, true, true);
                    return new HandbookSnapshot(camp, HandbookSnapshot.QuestsSummary.unavailable(),
                            tech, HandbookSnapshot.IntelSummary.empty(), null, false, List.of(), List.of(), tools, reg);
                }
                @Override public boolean campaignDonate(Player p, String g, int a) { return true; }
                @Override public boolean campaignReport(Player p, String g) { return true; }
                @Override public boolean campaignClaim(Player p, String r) { return true; }
                @Override public boolean campaignAdvance(Player p) { return true; }
                @Override public void campaignHistoryText(Player p, int e) {}
                @Override public void activityDonate(Player p, String c, String g, int a) {}
                @Override public void activityReport(Player p, String c, String g) {}
                @Override public void activityClaim(Player p, String c) {}
                @Override public boolean regionClaim(Player p, String r, String rk) { claimCalls.incrementAndGet(); return true; }
                @Override public boolean regionDailySupply(Player p, String r) { supplyCalls.incrementAndGet(); return true; }
                @Override public boolean openOwnedTechBook(Player p) { return false; }
                @Override public boolean isQuestsEnabled() { return false; }
                @Override public Optional<String> lookupLoadedQuestName(String id) { return Optional.empty(); }
                @Override public void scheduleNextTick(Runnable task) { q.add(task); }
            };

            HandbookController ctrl = new HandbookController(ledger, Logger.getLogger("P1BMergeSim"), gw, ui);
            Inventory[] topRef = {null};
            PlayerInventory bottom = (PlayerInventory) Proxy.newProxyInstance(PlayerInventory.class.getClassLoader(),
                    new Class<?>[]{PlayerInventory.class}, (p, m, a) -> m.getName().equals("getSize") ? 36 : m.getName().equals("getType") ? InventoryType.PLAYER : null);
            Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                    new Class<?>[]{Player.class}, (p, m, a) -> switch (m.getName()) {
                        case "getUniqueId" -> UUID.fromString("11111111-1111-4111-8111-111111111111");
                        case "getName" -> "MergeTester";
                        case "hasPermission" -> true;
                        case "isOnline" -> true;
                        case "openInventory" -> { topRef[0] = (Inventory) a[0]; yield null; }
                        case "closeInventory" -> { topRef[0] = null; yield null; }
                        default -> m.getReturnType() == boolean.class ? false : null;
                    });

            // Unverified: reward (slot 39) and daily supply (slot 41) suspended; CLAIM page excludes unverified receipts
            ctrl.openRegionDetail(player, "qa_beacon");
            CampaignMenu menuWait = (CampaignMenu) topRef[0].getHolder();
            check(mats.get(menuWait.inventory).get(4) == Material.YELLOW_DYE
                    && mats.get(menuWait.inventory).get(39) == Material.GRAY_DYE && !menuWait.actions.containsKey(39)
                    && mats.get(menuWait.inventory).get(41) == Material.GRAY_DYE && !menuWait.actions.containsKey(41)
                    && names.get(menuWait.inventory).get(39).contains("暂挂起")
                    && names.get(menuWait.inventory).get(41).contains("暂挂起"),
                    "REGION_DETAIL suspends reward claim & daily supply buttons while unverified");
            ctrl.handleMenuCommand(player, new String[]{"claim"});
            check(!((CampaignMenu) topRef[0].getHolder()).actions.containsKey(10),
                    "aggregated CLAIM page excludes unverified region receipts");

            // Verified: reward & daily supply buttons restored!
            unverified[0] = false;
            ctrl.openRegionDetail(player, "qa_beacon");
            CampaignMenu menuOk = (CampaignMenu) topRef[0].getHolder();
            check(mats.get(menuOk.inventory).get(39) == Material.CHEST && menuOk.actions.get(39).kind() == ActionKind.REGION_CLAIM
                    && mats.get(menuOk.inventory).get(41) == Material.BREAD && menuOk.actions.get(41).kind() == ActionKind.REGION_SUPPLY,
                    "REGION_DETAIL restores reward claim & daily supply buttons once verified");

            // 0.7.1 HOME slots 47 (MAP), 49 (WEB), 50 (FEEDBACK) coexist cleanly with P1-B slot 40 (REGIONS)
            ctrl.handleMenuCommand(player, new String[0]);
            CampaignMenu home = (CampaignMenu) topRef[0].getHolder();
            check(home.actions.get(40).kind() == ActionKind.OPEN_PAGE && "REGIONS".equals(home.actions.get(40).arg())
                    && home.actions.get(47).kind() == ActionKind.WHITELIST_URL
                    && home.actions.get(49).kind() == ActionKind.OPEN_PAGE && "WEB".equals(home.actions.get(49).arg())
                    && home.actions.get(50).kind() == ActionKind.CHAT_FEEDBACK,
                    "0.7.1 HOME slots 47/49/50 coexist cleanly with P1-B slot 40 REGIONS");

            // 0.7.1 TOOLS camp buttons (28/29/30) and WEB/MAP (32/33) intact
            ctrl.handleMenuCommand(player, new String[]{"tools"});
            CampaignMenu tools = (CampaignMenu) topRef[0].getHolder();
            check(tools.actions.get(28).arg().equals("CAMP_STATUS")
                    && tools.actions.get(29).arg().equals("CAMP_HOME")
                    && tools.actions.get(30).arg().equals("CAMP_SET")
                    && tools.actions.get(32).arg().equals("WEB")
                    && tools.actions.get(33).arg().equals("MAP"),
                    "0.7.1 TOOLS camp buttons (28/29/30) and WEB/MAP (32/33) preserved intact");
            check(bottom != null && claimCalls.get() == 0 && supplyCalls.get() == 0,
                    "no accidental reward/supply dispatch during read-only menu assertions");
        }
    }
}
