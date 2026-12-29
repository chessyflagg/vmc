package io.wasteland.progression;

import io.wasteland.progression.RegionFacilityEngine.*;
import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.RegionState;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * Automated tests (P1-A rev2) for:
 * 1. RegionFacilityEngine:
 *    - Exact CRITICAL pre-state verification (rejects extra BlockData props & future-state bypass)
 *    - Full block state recording & readback verification (BlockData + Banner patterns + Sign front/back/waxed)
 *    - Unsupported TileState prohibition (containers, Campfire, Beacon, PDC/rich tiles)
 *    - All-precheck + readback-verified rollback (zero partial mutation on pre-check fail; partial rollback never reported SUCCESS)
 *    - Mid-apply rollback readback verification (FAILED_WRITE_ROLLBACK_INCOMPLETE when rollback fails)
 *    - Snapshot schema, region_id, world, and anchor coordinate binding verification
 *    - Pre-RESTORED live sfplace machine verification
 *    - Restart world-vs-ledger consistency checks (world-ahead-of-ledger APPLYING/snapshot & ledger-ahead-of-world save loss)
 * 2. BoatRouteTracker:
 *    - Vanilla Boat priority (BlockShips rejected by default), corridor deviation enforcement, anti-farm matrix
 *    - Bounded supply-route `voyage` tracking (rejects arbitrary-world sailing, BlockShips on arg=boat, dry land, swaps, jumps, multi-region isolation)
 */
public final class RegionFacilityAndBoatTest {
    private static int passed = 0;

    private static final String FACILITY_QA_YAML = """
            schema: 1
            enabled: true
            world: qa_world
            regions:
              qa_harbor:
                title: "QA测试渡口"
                bounds:
                  world: qa_world
                  center: [1200, 64, 1200]
                  discover_radius: 20
                  active_radius: 48
                  safe_radius: 16
                  protected_core_chunks:
                    - [75, 75]
                stages:
                  investigating:
                    prerequisites: { min_era: 0 }
                    min_score: 5.0
                    goals:
                      qa_h_visit: { title: "QA探访", kind: visit, arg: "1200,64,1200,8", target: 1, weight: 10.0 }
                  repairing:
                    prerequisites: { min_era: 1 }
                    min_score: 10.0
                    goals:
                      qa_h_gen:
                        title: "QA指定槽位发电机"
                        kind: sfplace
                        arg: "SOLAR_GENERATOR,COAL_GENERATOR"
                        target: 1
                        weight: 15.0
                        in_region: true
                        install_slots:
                          - [1204, 64, 1201]
                      qa_h_boat:
                        title: "QA原版船受控航线"
                        kind: boat_route
                        target: 2
                        weight: 15.0
                        ordered: true
                        require_water: true
                        allow_boat_swap: false
                        once_per_player: true
                        route_timeout_seconds: 120
                        min_checkpoint_interval_ms: 2000
                        max_jump_distance: 40.0
                        max_corridor_deviation: 24.0
                        checkpoints:
                          - [1200, 62, 1200, 6]
                          - [1220, 62, 1200, 6]
                          - [1240, 62, 1200, 6]
                      qa_h_voyage:
                        title: "QA限定航道巡航"
                        kind: voyage
                        arg: boat
                        target: 4
                        weight: 2.0
                        require_water: true
                        allow_boat_swap: false
                        max_jump_distance: 48.0
                        route_bounds:
                          min_x: 1180
                          max_x: 1320
                          min_z: 1180
                          max_z: 1260
                          min_y: 58
                          max_y: 72
                managed_anchors:
                  crit_lamp_1:
                    kind: LIGHT
                    severity: CRITICAL
                    pos: [1201, 65, 1201]
                    expected_before:
                      - "LANTERN[hanging=false,waterlogged=false]"
                      - "COPPER_BULB[lit=false,powered=false]"
                    states:
                      RESTORED: { material: COPPER_BULB, lit: true, block_data: { powered: "false" } }
                  crit_lamp_2:
                    kind: LIGHT
                    severity: CRITICAL
                    pos: [1202, 65, 1201]
                    expected_before:
                      - "AIR"
                      - "COPPER_BULB[lit=false,powered=false]"
                    states:
                      RESTORED: { material: COPPER_BULB, lit: true, block_data: { powered: "false" } }
                  crit_sign:
                    kind: SIGN
                    severity: CRITICAL
                    pos: [1205, 65, 1201]
                    expected_before:
                      - "OAK_SIGN[rotation=0,waterlogged=false]"
                    states:
                      RESTORED:
                        material: OAK_SIGN
                        block_data: { rotation: "0", waterlogged: "false" }
                        lines: ["渡口已恢复", "状态: 运行中", "", ""]
                  deco_banner:
                    kind: BANNER
                    severity: DECORATIVE
                    pos: [1203, 65, 1201]
                    expected_before: ["AIR", "GRAY_BANNER"]
                    states:
                      RESTORED: { material: WHITE_BANNER, patterns: ["FLOWER:YELLOW"] }
            """;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    private static final class SimWorld implements WorldAccess {
        final Set<String> loadedChunks = new HashSet<>();
        final Map<String, BlockSnapshot> blocks = new HashMap<>();
        String failWriteAtCoord = null;
        String corruptReadbackAtCoord = null;
        String failRestoreAtCoord = null;
        String corruptRestoreReadbackAtCoord = null;

        void loadChunk(int cx, int cz) { loadedChunks.add(cx + ":" + cz); }
        void unloadChunk(int cx, int cz) { loadedChunks.remove(cx + ":" + cz); }
        void set(int x, int y, int z, BlockSnapshot snap) { blocks.put(x + "," + y + "," + z, snap); }
        BlockSnapshot get(int x, int y, int z) { return blocks.get(x + "," + y + "," + z); }

        @Override public boolean isChunkLoaded(String w, int cx, int cz) { return loadedChunks.contains(cx + ":" + cz); }
        @Override public BlockSnapshot readBlock(String w, int x, int y, int z) { return blocks.get(x + "," + y + "," + z); }

        @Override public boolean writeAnchor(String w, int x, int y, int z, AnchorKind kind, AnchorStateSpec target) {
            String k = x + "," + y + "," + z;
            if (k.equals(failWriteAtCoord)) return false;
            if (k.equals(corruptReadbackAtCoord)) {
                blocks.put(k, BlockSnapshot.simple("COBBLESTONE", "minecraft:cobblestone"));
                return true;
            }
            if (RegionPlan.isAirMaterial(target.material())) {
                blocks.put(k, BlockSnapshot.simple("AIR", "minecraft:air"));
            } else if (kind == AnchorKind.BANNER) {
                blocks.put(k, BlockSnapshot.banner(target.material(), target.toBlockDataString(), target.bannerPatterns()));
            } else if (kind == AnchorKind.SIGN) {
                SignStateSnapshot ss = new SignStateSnapshot(target.signLines(), "BLACK", false, List.of("", "", "", ""), "BLACK", false, true);
                blocks.put(k, BlockSnapshot.sign(target.material(), target.toBlockDataString(), ss));
            } else {
                blocks.put(k, BlockSnapshot.simple(target.material(), target.toBlockDataString()));
            }
            return true;
        }

        @Override public boolean restoreBlockSnapshot(String w, int x, int y, int z, BlockSnapshot baseline) {
            String k = x + "," + y + "," + z;
            if (k.equals(failRestoreAtCoord)) return false;
            if (k.equals(corruptRestoreReadbackAtCoord)) {
                blocks.put(k, BlockSnapshot.simple("DIRT", "minecraft:dirt"));
                return true;
            }
            blocks.put(k, baseline);
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Files.createDirectories(root);

        testFacilityExactPreStateTileBanAndVerifiedRollback(root.resolve("facility"));
        testSnapshotBindingValidation(root.resolve("snapbind"));
        testRestartConsistencyAndPreRestoredMachineVerify(root.resolve("consistency"));
        testBoatRouteAndBoundedVoyageAntiBypass(root.resolve("boat"));

        System.out.println("REGION FACILITY & BOAT TESTS TOTAL " + passed + " PASSED");
    }

    private static void resetHarborBaseline(SimWorld world) {
        world.set(1201, 65, 1201, BlockSnapshot.simple("LANTERN", "minecraft:lantern[hanging=false,waterlogged=false]"));
        world.set(1202, 65, 1201, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=false,powered=false]"));
        world.set(1205, 65, 1201, BlockSnapshot.sign("OAK_SIGN", "minecraft:oak_sign[rotation=0,waterlogged=false]",
                new SignStateSnapshot(List.of("旧告示", "待修", "", ""), "WHITE", false,
                        List.of("背面原字", "", "", ""), "YELLOW", true, false)));
        world.set(1203, 65, 1201, BlockSnapshot.banner("GRAY_BANNER", "minecraft:gray_banner[rotation=4]",
                List.of(new BannerPatternSpec("STRIPE_CENTER", "BLACK"))));
    }

    private static void testFacilityExactPreStateTileBanAndVerifiedRollback(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(FACILITY_QA_YAML);
        RegionDef harbor = plan.region("qa_harbor").orElseThrow();

        SimWorld world = new SimWorld();
        ClaimStatus[] claimMode = {ClaimStatus.ALLOWED};
        Map<String, ClaimStatus> locClaims = new HashMap<>();
        Map<String, TechStatus> techBlocks = new HashMap<>();

        ClaimAccess claims = new ClaimAccess() {
            @Override public ClaimStatus checkLocation(String w, int x, int z) { return locClaims.getOrDefault(x + "," + z, claimMode[0]); }
            @Override public ClaimStatus checkChunk(String w, int cx, int cz) { return claimMode[0]; }
        };
        TechBlockAccess tech = (w, x, y, z) -> techBlocks.getOrDefault(x + "," + y + "," + z, TechStatus.CLEAR);

        RegionFacilityEngine engine = new RegionFacilityEngine(dir.resolve("snapshots"), world, claims, tech);
        resetHarborBaseline(world);

        // 1. Unloaded chunk -> DEFERRED_UNLOADED, zero writes, no force-load
        var resUnloaded = engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false);
        check(resUnloaded.outcome() == ApplyOutcome.DEFERRED_UNLOADED && !resUnloaded.criticalVerified(),
                "unloaded chunk defers without writing or faking restore");

        world.loadChunk(75, 75);

        // 2. Missing LandClaim API -> FAIL CLOSED!
        claimMode[0] = ClaimStatus.API_UNAVAILABLE;
        var auditNoClaim = engine.audit(harbor, RegionState.REPAIRING);
        check(!auditNoClaim.allCriticalOk() && !auditNoClaim.coreChunksOk(), "missing LandClaim API fails audit closed");
        var resNoClaim = engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false);
        check(resNoClaim.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT && !resNoClaim.criticalVerified(),
                "missing LandClaim API blocks mutation (fail closed)");
        claimMode[0] = ClaimStatus.ALLOWED;

        // 3. Player claim / Slimefun machine / unsupported TileState (CAMPFIRE/CHEST/PDC Banner) -> BLOCKED!
        locClaims.put("1201,1201", ClaimStatus.PLAYER_CLAIMED);
        check(engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false).failures().getFirst().code() == AuditCode.PLAYER_CLAIM_CONFLICT,
                "player claim blocks CRITICAL anchor");
        locClaims.clear();

        techBlocks.put("1202,65,1201", TechStatus.OCCUPIED_TECH_MACHINE);
        check(engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false).failures().getFirst().code() == AuditCode.TECH_MACHINE_CONFLICT,
                "Slimefun tech machine blocks CRITICAL anchor");
        techBlocks.clear();

        world.set(1202, 65, 1201, BlockSnapshot.unsupportedTile("CAMPFIRE", "minecraft:campfire[lit=false]"));
        check(engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false).failures().getFirst().code() == AuditCode.CONTAINER_OR_TILE_CONFLICT,
                "unsupported TileState (CAMPFIRE) forbidden from auto-modification");

        // 4. Exact pre-state validation for CRITICAL anchors:
        //    a) Extra/wrong BlockData property (powered=true) rejected!
        world.set(1202, 65, 1201, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=false,powered=true]"));
        check(engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false).failures().getFirst().code() == AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                "CRITICAL anchor rejects wrong BlockData property powered=true");

        //    b) Future RESTORED state (lit=true) MUST NOT bypass pre-state validation during normal transition!
        world.set(1202, 65, 1201, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=false]"));
        check(engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false).failures().getFirst().code() == AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                "CRITICAL anchor rejects future RESTORED state during normal transition (no pre-state bypass!)");

        //    c) Wrong lantern hanging=true rejected!
        resetHarborBaseline(world);
        world.set(1201, 65, 1201, BlockSnapshot.simple("LANTERN", "minecraft:lantern[hanging=true,waterlogged=false]"));
        check(engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false).failures().getFirst().code() == AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                "CRITICAL anchor rejects LANTERN[hanging=true] against exact expected_before");
        resetHarborBaseline(world);

        // 5. Mid-write CRITICAL failure with VERIFIED rollback vs INCOMPLETE rollback
        world.failWriteAtCoord = "1202,65,1201";
        var resRolled = engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false);
        check(resRolled.outcome() == ApplyOutcome.FAILED_WRITE_ROLLED_BACK && !resRolled.criticalVerified(),
                "critical #2 write failure cleanly rolls back #1 and reports FAILED_WRITE_ROLLED_BACK");
        check("LANTERN".equals(world.get(1201, 65, 1201).material()), "lamp #1 restored to original LANTERN");

        // Mid-write failure where rollback ITSELF fails readback -> MUST report FAILED_WRITE_ROLLBACK_INCOMPLETE!
        world.corruptRestoreReadbackAtCoord = "1201,65,1201";
        var resIncomp = engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false);
        check(resIncomp.outcome() == ApplyOutcome.FAILED_WRITE_ROLLBACK_INCOMPLETE && !resIncomp.criticalVerified(),
                "mid-apply rollback readback mismatch reports FAILED_WRITE_ROLLBACK_INCOMPLETE (never masks failure)");
        world.failWriteAtCoord = null;
        world.corruptRestoreReadbackAtCoord = null;
        resetHarborBaseline(world);

        // 6. Full apply with decorative unsupported-tile graceful degradation + full Sign & Lamp readback!
        world.set(1203, 65, 1201, BlockSnapshot.unsupportedTile("CHEST", "minecraft:chest"));
        var resDegrade = engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false);
        check(resDegrade.outcome() == ApplyOutcome.SUCCESS && resDegrade.criticalVerified(),
                "decorative chest degrades gracefully while CRITICAL anchors (lamps + sign) succeed");
        check(resDegrade.degradedDecoratives().containsKey("deco_banner"), "degraded decorative recorded");
        check("CHEST".equals(world.get(1203, 65, 1201).material()), "player chest on decorative anchor untouched");
        check(world.get(1205, 65, 1201).signState().frontLines().get(0).equals("渡口已恢复")
                && world.get(1205, 65, 1201).signState().waxed(),
                "CRITICAL sign written and readback-verified (waxed + front lines)");
        check(engine.verifyCriticalState(harbor, RegionState.RESTORED), "verifyCriticalState confirms all CRITICAL anchors");
        // Legacy managed copper bulbs are semantically equivalent across oxidation stages only.
        world.set(1201, 65, 1201, BlockSnapshot.simple("OXIDIZED_COPPER_BULB", "minecraft:oxidized_copper_bulb[lit=true,powered=false]"));
        check(engine.verifyCriticalState(harbor, RegionState.RESTORED), "legacy natural oxidation does not block managed state");
        var waxReapply = engine.applyState(harbor, RegionState.RESTORED, RegionState.RESTORED, true);
        check(waxReapply.outcome() == ApplyOutcome.SUCCESS && waxReapply.criticalVerified()
                && "WAXED_COPPER_BULB".equals(world.get(1201,65,1201).material()),
                "maintenance reapply writes waxed managed light and verifies current state");
        world.set(1201, 65, 1201, BlockSnapshot.simple("OXIDIZED_COPPER_BULB", "minecraft:oxidized_copper_bulb[lit=true,powered=true]"));
        check(!engine.verifyCriticalState(harbor, RegionState.RESTORED), "oxidation alias cannot bypass powered-state check");
        world.set(1201, 65, 1201, BlockSnapshot.simple("OXIDIZED_COPPER_BULB", "minecraft:oxidized_copper_bulb[lit=false,powered=false]"));
        check(!engine.verifyCriticalState(harbor, RegionState.RESTORED), "oxidation alias cannot bypass lit-state check");
        world.set(1201, 65, 1201, BlockSnapshot.simple("STONE", "minecraft:stone"));
        check(!engine.verifyCriticalState(harbor, RegionState.RESTORED), "unrelated material remains a critical conflict");
        world.set(1201, 65, 1201, BlockSnapshot.simple("WAXED_COPPER_BULB", "minecraft:waxed_copper_bulb[lit=true,powered=false]"));

        // 7. ALL-PRECHECK ROLLBACK: block #2 (crit_lamp_2) has a player claim -> ZERO writes to block #1 (crit_lamp_1)!
        locClaims.put("1202,1201", ClaimStatus.PLAYER_CLAIMED);
        var rbPreFail = engine.rollbackFromSnapshot(harbor);
        check(rbPreFail.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT && !rbPreFail.criticalVerified(),
                "rollback pre-check fails when anchor #2 is player-claimed");
        check("WAXED_COPPER_BULB".equals(world.get(1201, 65, 1201).material())
                && world.get(1201, 65, 1201).blockDataString().contains("lit=true"),
                "all-precheck rollback left anchor #1 completely untouched (zero partial mutation!)");
        locClaims.clear();

        // 8. ROLLBACK READBACK VERIFICATION: corrupt readback on #2 -> MUST NOT report SUCCESS!
        world.corruptRestoreReadbackAtCoord = "1202,65,1201";
        var rbCorrupt = engine.rollbackFromSnapshot(harbor);
        check(rbCorrupt.outcome() == ApplyOutcome.FAILED_WRITE_ROLLBACK_INCOMPLETE && !rbCorrupt.criticalVerified()
                && rbCorrupt.failures().stream().anyMatch(f -> f.code() == AuditCode.READBACK_MISMATCH),
                "partial/corrupted rollback reports FAILED_WRITE_ROLLBACK_INCOMPLETE (never reports SUCCESS)");
        world.corruptRestoreReadbackAtCoord = null;

        // 8b. P1-B Boundary 1: corrupted/player-modified DIRT on #2 MUST refuse rollback without overwriting #1!
        world.set(1201, 65, 1201, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=false]"));
        var rbRefuseDirt = engine.rollbackFromSnapshot(harbor);
        check(rbRefuseDirt.outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT
                && rbRefuseDirt.failures().stream().anyMatch(f -> f.code() == AuditCode.PLAYER_MODIFIED_CONFLICT)
                && "DIRT".equals(world.get(1202, 65, 1201).material())
                && "COPPER_BULB".equals(world.get(1201, 65, 1201).material()),
                "rollback refuses to overwrite modified DIRT block (zero writes)");

        // Restore #2 to verified RESTORED state before testing clean lossless rollback
        world.set(1202, 65, 1201, BlockSnapshot.simple("COPPER_BULB", "minecraft:copper_bulb[lit=true,powered=false]"));

        // 9. Clean rollback restores FULL original state (including Sign front+back+color+glowing+unwaxed!)
        var rbOk = engine.rollbackFromSnapshot(harbor);
        check(rbOk.outcome() == ApplyOutcome.SUCCESS && rbOk.criticalVerified(), "full rollback succeeds with readback verification");
        check("LANTERN".equals(world.get(1201, 65, 1201).material())
                && world.get(1201, 65, 1201).blockDataString().contains("hanging=false"), "lamp 1 restored");
        check("COPPER_BULB".equals(world.get(1202, 65, 1201).material())
                && world.get(1202, 65, 1201).blockDataString().contains("lit=false"), "lamp 2 restored");
        var restoredSign = world.get(1205, 65, 1201).signState();
        check(restoredSign != null && "旧告示".equals(restoredSign.frontLines().get(0))
                && "背面原字".equals(restoredSign.backLines().get(0))
                && "YELLOW".equals(restoredSign.backColor()) && restoredSign.backGlowing() && !restoredSign.waxed(),
                "sign FULL original TileState (front+back+color+glowing+waxed) losslessly restored");
        check("CHEST".equals(world.get(1203, 65, 1201).material()), "unmanaged player chest untouched by rollback");

        // 10. Clean BANNER snapshot & lossless pattern rollback + readback mismatch detection on Sign!
        resetHarborBaseline(world);
        var resWithBanner = engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false);
        check(resWithBanner.outcome() == ApplyOutcome.SUCCESS && resWithBanner.degradedDecoratives().isEmpty()
                && world.get(1203, 65, 1201).bannerPatterns().equals(List.of(new BannerPatternSpec("FLOWER", "YELLOW"))),
                "clean BANNER anchor written and readback-verified with exact patterns");
        check(engine.rollbackFromSnapshot(harbor).outcome() == ApplyOutcome.SUCCESS
                && world.get(1203, 65, 1201).bannerPatterns().equals(List.of(new BannerPatternSpec("STRIPE_CENTER", "BLACK"))),
                "clean BANNER original patterns losslessly restored and verified on rollback");

        // Corrupt Sign readback -> CRITICAL apply aborts & rolls back cleanly!
        world.corruptReadbackAtCoord = "1205,65,1201";
        var resSignCorrupt = engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false);
        check(resSignCorrupt.outcome() == ApplyOutcome.FAILED_WRITE_ROLLED_BACK
                && resSignCorrupt.failures().getFirst().code() == AuditCode.READBACK_MISMATCH
                && "LANTERN".equals(world.get(1201, 65, 1201).material()),
                "CRITICAL sign readback mismatch aborts and rolls back prior written anchors");
        world.corruptReadbackAtCoord = null;
    }

    /**
     * Requirement 5 regression: snapshot MUST validate schema, region_id, world, and anchor coordinate bindings!
     */
    private static void testSnapshotBindingValidation(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(FACILITY_QA_YAML);
        RegionDef harbor = plan.region("qa_harbor").orElseThrow();
        SimWorld world = new SimWorld();
        world.loadChunk(75, 75);
        resetHarborBaseline(world);

        ClaimAccess allowClaims = new ClaimAccess() {
            @Override public ClaimStatus checkLocation(String w, int x, int z) { return ClaimStatus.ALLOWED; }
            @Override public ClaimStatus checkChunk(String w, int cx, int cz) { return ClaimStatus.ALLOWED; }
        };
        TechBlockAccess clearTech = (w, x, y, z) -> TechStatus.CLEAR;
        RegionFacilityEngine engine = new RegionFacilityEngine(dir.resolve("snapshots"), world, allowClaims, clearTech);

        // Create a genuine valid snapshot via applyState
        check(engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false).outcome() == ApplyOutcome.SUCCESS,
                "generate valid baseline snapshot");
        Path snapFile = engine.snapshotPath("qa_harbor");
        String validJson = Files.readString(snapFile, StandardCharsets.UTF_8);

        // 1. Bad schema -> rejected fail-closed!
        Files.writeString(snapFile, validJson.replace("\"schema\": 1", "\"schema\": 99"), StandardCharsets.UTF_8);
        check(engine.rollbackFromSnapshot(harbor).outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT,
                "snapshot with wrong schema rejected fail-closed");

        // 2. Wrong region_id -> rejected fail-closed!
        Files.writeString(snapFile, validJson.replace("\"region_id\": \"qa_harbor\"", "\"region_id\": \"evil_region\""), StandardCharsets.UTF_8);
        check(engine.rollbackFromSnapshot(harbor).outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT,
                "snapshot with mismatched region_id rejected fail-closed");

        // 3. Tampered anchor coordinate binding -> rejected fail-closed!
        Files.writeString(snapFile, validJson.replace("\"x\": 1201", "\"x\": 1299"), StandardCharsets.UTF_8);
        check(engine.rollbackFromSnapshot(harbor).outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT,
                "snapshot with drifted anchor coordinate binding rejected fail-closed");

        // 4. Unknown anchor ID -> rejected fail-closed!
        Files.writeString(snapFile, validJson.replace("\"crit_lamp_1\"", "\"ghost_anchor\""), StandardCharsets.UTF_8);
        check(engine.rollbackFromSnapshot(harbor).outcome() == ApplyOutcome.FAILED_CRITICAL_CONFLICT,
                "snapshot with unknown anchor id rejected fail-closed");

        // Restore valid snapshot -> rollback passes cleanly
        Files.writeString(snapFile, validJson, StandardCharsets.UTF_8);
        check(engine.rollbackFromSnapshot(harbor).outcome() == ApplyOutcome.SUCCESS,
                "unmodified bound snapshot rolls back cleanly");
    }

    /**
     * Requirements 2 & 3 regression:
     * - Pre-RESTORED live sfplace machine verification
     * - Restart consistency check Scenario 3A: World write succeeded, ledger commit failed (APPLYING)
     * - Restart consistency check Scenario 3B: Ledger commit succeeded (RESTORED), world save NOT persisted
     */
    private static void testRestartConsistencyAndPreRestoredMachineVerify(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(FACILITY_QA_YAML);
        RegionDef harbor = plan.region("qa_harbor").orElseThrow();
        SimWorld world = new SimWorld();
        world.loadChunk(75, 75);
        resetHarborBaseline(world);

        Map<String, MachineVerifyResult> liveMachines = new HashMap<>();
        ClaimAccess allowClaims = new ClaimAccess() {
            @Override public ClaimStatus checkLocation(String w, int x, int z) { return ClaimStatus.ALLOWED; }
            @Override public ClaimStatus checkChunk(String w, int cx, int cz) { return ClaimStatus.ALLOWED; }
        };
        TechBlockAccess tech = new TechBlockAccess() {
            @Override public TechStatus checkBlock(String w, int x, int y, int z) { return TechStatus.CLEAR; }
            @Override public MachineVerifyResult verifyMachineAt(String w, int x, int y, int z, Collection<String> allowedIds) {
                return liveMachines.getOrDefault(x + "," + y + "," + z,
                        new MachineVerifyResult(MachineVerifyStatus.MISSING_OR_WRONG_ID, "", "no machine"));
            }
        };

        RegionFacilityEngine engine = new RegionFacilityEngine(dir.resolve("snapshots"), world, allowClaims, tech);
        Path ledgerFile = dir.resolve("consist.properties");
        String alpha = "11111111-1111-4111-8111-111111111111";

        try (RegionLedger l = new RegionLedger(ledgerFile, plan)) {
            l.discover("qa_harbor", alpha, "Alpha", 0, c -> true);
            l.credit(new RegionLedger.Credit("qa_harbor", alpha, "Alpha", "qa_h_visit", "v1", 1), 0, c -> true);
            l.requestTransition("qa_harbor", RegionState.REPAIRING, 1, c -> true);
            l.beginApply("qa_harbor", RegionState.REPAIRING);
            l.confirmApply("qa_harbor", RegionState.REPAIRING, true, Map.of());
            l.credit(new RegionLedger.Credit("qa_harbor", alpha, "Alpha", "qa_h_boat", "b1", 1), 1, c -> true);
            l.credit(new RegionLedger.Credit("qa_harbor", alpha, "Alpha", "qa_h_boat", "b2", 1), 1, c -> true);
            for (int i = 0; i < 4; i++) {
                l.credit(new RegionLedger.Credit("qa_harbor", alpha, "Alpha", "qa_h_voyage", "voy" + i, 1), 1, c -> true);
            }
            l.recordMachinePlacementDetailed("qa_harbor", "qa_h_gen", alpha, "Alpha", "1204_64_1201", "SOLAR_GENERATOR", 1, c -> true);

            // Live machine verification checks
            check(engine.verifyRequiredMachines(harbor, l).outcome() == MachineAuditOutcome.MACHINES_MISSING,
                    "pre-RESTORED verifyRequiredMachines catches missing machine even when ledger thought ACTIVE");
            world.unloadChunk(75, 75);
            check(engine.verifyRequiredMachines(harbor, l).outcome() == MachineAuditOutcome.DEFERRED_UNLOADED,
                    "pre-RESTORED verifyRequiredMachines defers cleanly when machine chunk unloaded");
            world.loadChunk(75, 75);
            liveMachines.put("1204,64,1201", new MachineVerifyResult(MachineVerifyStatus.DISABLED_ITEM, "SOLAR_GENERATOR", "disabled"));
            check(engine.verifyRequiredMachines(harbor, l).outcome() == MachineAuditOutcome.MACHINES_MISSING,
                    "pre-RESTORED verifyRequiredMachines rejects disabled Slimefun machine");
            liveMachines.put("1204,64,1201", new MachineVerifyResult(MachineVerifyStatus.VALID, "SOLAR_GENERATOR", "ok"));
            check(engine.verifyRequiredMachines(harbor, l).verified(),
                    "pre-RESTORED verifyRequiredMachines passes when real valid machine present at install_slot");

            // === Scenario 3A: World write SUCCEEDED, ledger commit FAILED (crashed in APPLYING) ===
            check(l.requestTransition("qa_harbor", RegionState.RESTORED, 1, c -> true), "request RESTORED");
            check(l.beginApply("qa_harbor", RegionState.RESTORED), "beginApply RESTORED");
            check(engine.applyState(harbor, RegionState.REPAIRING, RegionState.RESTORED, false).outcome() == ApplyOutcome.SUCCESS,
                    "world blocks written to RESTORED state");
            // Simulate JVM crash BEFORE confirmApply!
        }

        // Restart #1: Ledger opens with APPLYING -> FAULT_PAUSED, consistency check identifies WORLD_AHEAD_OF_LEDGER_APPLYING!
        try (RegionLedger restartedA = new RegionLedger(ledgerFile, plan)) {
            check(restartedA.operationalState("qa_harbor") == io.wasteland.progression.api.RegionOperationalState.FAULT_PAUSED,
                    "Scenario 3A restart isolates APPLYING to FAULT_PAUSED");
            var rep3A = engine.checkConsistency(harbor, restartedA.state("qa_harbor"),
                    restartedA.transition("qa_harbor"), restartedA.transitionTarget("qa_harbor"), restartedA);
            check(rep3A.status() == ConsistencyStatus.WORLD_AHEAD_OF_LEDGER_APPLYING,
                    "Scenario 3A consistency check detects WORLD_AHEAD_OF_LEDGER_APPLYING (world wrote, ledger commit failed)");

            // Admin verifies world & machines and recovers to NEW (RESTORED)
            check(restartedA.recover("qa_harbor", true,
                    engine.verifyCriticalState(harbor, RegionState.RESTORED),
                    engine.verifyRequiredMachines(harbor, restartedA).verified()),
                    "Scenario 3A recover new commits RESTORED after world & machine verification");
            check(engine.checkConsistency(harbor, restartedA.state("qa_harbor"),
                    restartedA.transition("qa_harbor"), restartedA.transitionTarget("qa_harbor"), restartedA).ok(),
                    "post-recover consistency is CONSISTENT");
        }

        // === Scenario 3B: Ledger committed RESTORED, but world save NOT persisted (reverted to old baseline blocks!) ===
        resetHarborBaseline(world); // simulate world chunk .mca never saved on crash!
        world.unloadChunk(75, 75);  // first test unloaded chunk on startup (no force-load!)
        try (RegionLedger restartedB = new RegionLedger(ledgerFile, plan)) {
            check(restartedB.state("qa_harbor") == RegionState.RESTORED, "Scenario 3B ledger already at RESTORED");
            var repUnloaded = engine.checkConsistency(harbor, restartedB.state("qa_harbor"),
                    restartedB.transition("qa_harbor"), restartedB.transitionTarget("qa_harbor"), restartedB);
            check(repUnloaded.status() == ConsistencyStatus.DEFERRED_UNLOADED,
                    "Scenario 3B defers consistency check cleanly when anchor chunk unloaded at startup");

            // Chunk loads -> consistency check immediately detects LEDGER_AHEAD_OF_WORLD!
            world.loadChunk(75, 75);
            var rep3B = engine.checkConsistency(harbor, restartedB.state("qa_harbor"),
                    restartedB.transition("qa_harbor"), restartedB.transitionTarget("qa_harbor"), restartedB);
            check(rep3B.status() == ConsistencyStatus.LEDGER_AHEAD_OF_WORLD,
                    "Scenario 3B consistency check detects LEDGER_AHEAD_OF_WORLD (ledger committed, world save not persisted)");
            restartedB.markFaultPaused("qa_harbor", rep3B.status().name());

            // Admin runs reapply (re-writes RESTORED blocks from ledger state) + clears reconciled fault!
            var reapplyRes = engine.applyState(harbor, RegionState.RESTORED, RegionState.RESTORED, true);
            check(reapplyRes.outcome() == ApplyOutcome.SUCCESS && reapplyRes.criticalVerified(),
                    "Scenario 3B reapply restores world blocks to match committed RESTORED state");
            check(restartedB.clearReconciledFault("qa_harbor", engine.verifyCriticalState(harbor, RegionState.RESTORED)),
                    "Scenario 3B clearReconciledFault clears FAULT_PAUSED back to ACTIVE");
            check(engine.checkConsistency(harbor, restartedB.state("qa_harbor"),
                    restartedB.transition("qa_harbor"), restartedB.transitionTarget("qa_harbor"), restartedB).ok(),
                    "Scenario 3B post-reapply consistency is CONSISTENT");

            // Scenario 3B variant: critical blocks persisted, but required sfplace machine lost on world crash!
            liveMachines.clear();
            var rep3BMachine = engine.checkConsistency(harbor, restartedB.state("qa_harbor"),
                    restartedB.transition("qa_harbor"), restartedB.transitionTarget("qa_harbor"), restartedB);
            check(rep3BMachine.status() == ConsistencyStatus.LEDGER_AHEAD_OF_WORLD,
                    "Scenario 3B consistency check also detects missing RESTORED sfplace machine");
        }
    }

    private static void testBoatRouteAndBoundedVoyageAntiBypass(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(FACILITY_QA_YAML);
        RegionDef harbor = plan.region("qa_harbor").orElseThrow();
        BoatRouteSpec spec = harbor.findGoal("qa_h_boat").orElseThrow().boatRoute();
        VoyageScope voyageScope = harbor.findGoal("qa_h_voyage").orElseThrow().voyageScope();
        BoatRouteTracker tracker = new BoatRouteTracker();

        check(!spec.allowBlockShips(), "boat_route defaults allow_blockships to false (vanilla Boat prioritized)");
        check(!voyageScope.allowBlockShips(), "voyage arg=boat rejects BlockShips (vanilla Boat only)");

        UUID playerA = UUID.fromString("11111111-1111-4111-8111-111111111111");
        UUID playerB = UUID.fromString("22222222-2222-4222-8222-222222222222");
        UUID boat1 = UUID.randomUUID();
        UUID boat2 = UUID.randomUUID();
        long t = 1_000_000L;

        // 1. BlockShip rejected on vanilla-first boat_route!
        var rBs = tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, false, true, boat1, true, t));
        check(rBs.outcome() == BoatRouteTracker.StepOutcome.IGNORED && "blockship_not_allowed".equals(rBs.reason()),
                "boat_route rejects BlockShip by default (vanilla Boat prioritized)");

        // 2. Skip finish & dry-land rejected
        check(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1240, 62, 1200, true, true, boat1, true, t)).outcome() == BoatRouteTracker.StepOutcome.IGNORED,
                "cannot start at finish CP2");
        check(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, true, boat1, false, t)).outcome() == BoatRouteTracker.StepOutcome.IGNORED,
                "dry-land boat rejected at CP0");

        // 3. Valid start + leaving corridor resets route!
        check(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, true, boat1, true, t)).outcome() == BoatRouteTracker.StepOutcome.STARTED,
                "valid vanilla boat start at CP0");
        // Move 35 blocks sideways off route corridor (> max_corridor_deviation 24 + radius 6 = 30, <= max_jump 40)
        var rOffCorridor = tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1210, 62, 1235, true, true, boat1, true, t + 4000));
        check(rOffCorridor.outcome() == BoatRouteTracker.StepOutcome.RESET && "left_route_corridor".equals(rOffCorridor.reason()),
                "sailing off boat_route corridor resets session");

        // 4. Teleport / swap / dismount / timeout / min-interval / oscillation checks
        t += 10_000;
        tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, true, boat1, true, t));
        check("teleport_or_impossible_jump".equals(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1245, 62, 1200, true, true, boat1, true, t + 5000)).reason()),
                "teleport jump resets route");

        t += 20_000;
        tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, true, boat1, true, t));
        check("boat_swapped".equals(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1220, 62, 1200, true, true, boat2, true, t + 5000)).reason()),
                "boat entity swap resets route");

        t += 20_000;
        tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, true, boat1, true, t));
        check("dismounted_vessel".equals(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1210, 62, 1200, true, false, null, true, t + 3000)).reason()),
                "dismounting boat resets route");

        t += 20_000;
        tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, true, boat1, true, t));
        check("route_timeout".equals(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1220, 62, 1200, true, true, boat1, true, t + 130_000)).reason()),
                "route timeout resets stale session");

        // 5. Full valid vanilla Boat run + once_per_player dedup
        t += 200_000;
        tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, true, boat1, true, t));
        check("min_checkpoint_interval_not_elapsed".equals(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1220, 62, 1200, true, true, boat1, true, t + 500)).reason()),
                "too-fast checkpoint crossing rejected");
        check(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1220, 62, 1200, true, true, boat1, true, t + 4000)).outcome() == BoatRouteTracker.StepOutcome.CHECKPOINT_ADVANCED,
                "CP1 passed in strict sequence");
        var rDone = tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1240, 62, 1200, true, true, boat1, true, t + 8000));
        check(rDone.outcome() == BoatRouteTracker.StepOutcome.COMPLETED && !rDone.eventId().isBlank(),
                "CP2 arrival completes route");
        check("must_leave_finish_zone".equals(tracker.sample("qa_harbor", "qa_h_boat", "qa_world", spec,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1240, 62, 1200, true, true, boat1, true, t + 12_000)).reason()),
                "oscillating at finish zone blocked");

        // === Bounded supply-route `voyage` tests (Requirement 6!) ===
        // 6. Sailing FAR OUTSIDE supply route bounds (e.g. x=5000, z=5000) MUST NOT score!
        var vOut1 = tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 5000, 62, 5000, true, true, boat1, true, t + 20_000));
        var vOut2 = tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 5020, 62, 5000, true, true, boat1, true, t + 25_000));
        check(vOut1.outcome() == BoatRouteTracker.StepOutcome.IGNORED && "outside_voyage_route_scope".equals(vOut1.reason())
                && vOut2.outcome() == BoatRouteTracker.StepOutcome.IGNORED,
                "voyage rejects arbitrary-world sailing outside supply route bounds");

        // 7. BlockShip inside route_bounds rejected when arg=boat!
        var vBs = tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, false, true, boat1, true, t + 30_000));
        check(vBs.outcome() == BoatRouteTracker.StepOutcome.IGNORED && "blockship_not_allowed".equals(vBs.reason()),
                "voyage arg=boat rejects BlockShip bypass inside route bounds");

        // 8. Dry land/ice inside route_bounds rejected!
        var vLand = tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1200, 62, 1200, true, true, boat1, false, t + 35_000));
        check(vLand.outcome() == BoatRouteTracker.StepOutcome.IGNORED && "not_in_water".equals(vLand.reason()),
                "voyage rejects dry-land/ice boat bypass");

        // 9. Valid vanilla Boat inside route_bounds crossing chunk boundary scores deterministically!
        var vStart = tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1190, 62, 1200, true, true, boat1, true, t + 40_000));
        check(vStart.outcome() == BoatRouteTracker.StepOutcome.STARTED, "voyage starts inside route bounds");
        var vSame = tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1195, 62, 1200, true, true, boat1, true, t + 45_000));
        check(vSame.outcome() == BoatRouteTracker.StepOutcome.IGNORED && "same_chunk".equals(vSame.reason()), "same chunk ignored");
        var vCross = tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1210, 62, 1200, true, true, boat1, true, t + 50_000));
        check(vCross.outcome() == BoatRouteTracker.StepOutcome.COMPLETED && vCross.eventId().startsWith("rvoyage-qa_h_voyage-"),
                "valid vanilla boat crossing chunk inside supply route scores");

        // 10. Multi-region / multi-goal isolation: sampling another region does NOT collide with qa_harbor's chunk state!
        var vOtherReg = tracker.sampleVoyage("other_region", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1210, 62, 1200, true, true, boat1, true, t + 51_000));
        var vStillSame = tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1212, 62, 1200, true, true, boat1, true, t + 55_000));
        check(vOtherReg.outcome() == BoatRouteTracker.StepOutcome.STARTED
                && vStillSame.outcome() == BoatRouteTracker.StepOutcome.IGNORED,
                "per-(region,goal,player) voyage tracking prevents cross-region collision farming");

        // 11. Boat swap & teleport inside voyage reset session without scoring!
        check("boat_swapped".equals(tracker.sampleVoyage("qa_harbor", "qa_h_voyage", harbor.bounds(), voyageScope,
                new BoatRouteTracker.Sample(playerA, "Alpha", "qa_world", 1230, 62, 1200, true, true, boat2, true, t + 60_000)).reason()),
                "voyage boat swap resets without scoring");

        // 12. Disconnect clears both boat_route and voyage sessions cleanly
        tracker.clearPlayer(playerA);
        check(tracker.currentCheckpointIndex("qa_harbor", "qa_h_boat", playerA) == -1, "disconnect clears active sessions");
    }
}
