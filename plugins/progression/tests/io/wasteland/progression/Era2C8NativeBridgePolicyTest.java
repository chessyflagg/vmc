package io.wasteland.progression;

import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.api.RegionVerificationState;
import io.wasteland.progression.era2.Era2C8Engine;
import io.wasteland.progression.era2.Era2C8Engine.C8Result;
import io.wasteland.progression.era2.Era2C8Engine.DefenseOutcome;
import io.wasteland.progression.era2.Era2C8Evidence.GeneratorSlotReading;
import io.wasteland.progression.era2.Era2C8Models;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonPluginGate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Independent pure policy tests for the isolated C8 native bridge/support candidate.
 *
 * <p>NO Bukkit/Paper server, FancyNpcs live NPC, Slimefun world/block, LandClaim, xApocalypse event,
 * RegionManager/RegionLedger, SeasonLedger write, network, reward or real world is started or claimed
 * here. Real NPC live-object identity, Slimefun StorageCacheUtils loaded-chunk data, region state,
 * route sampling, defense lease/receipt callback and cold-start runtime behavior still require Root's
 * live isolated QA run and are NOT asserted by this offline test.
 *
 * <p>Entry: {@code Era2C8NativeBridgePolicyTest [workspace-relative-output-directory]}. The optional
 * output directory is used only for the isolated QA marker fixture.
 */
public final class Era2C8NativeBridgePolicyTest {
    private static int checks;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        Path out = args.length > 0 ? Path.of(args[0]).toAbsolutePath().normalize()
                : Path.of("build", "test-tmp", "era2c8nativebridge").toAbsolutePath().normalize();
        Files.createDirectories(out);
        testQaAuthorizationGate(out);
        testCanonicalNpcIdentity();
        testOldSignalStationBinding();
        testGeneratorReading();
        testBoatAndActorPolicy();
        testDefenseContractAndKillAttribution();
        testEraThreeTransitionGuard();
        testFrozenConstants();
        testPlayerFacingText();
        System.out.println("ERA2_C8_NATIVE_BRIDGE_POLICY_TEST PASS=" + checks);
    }

    // ------------------------------------------------------------------ explicit isolated QA gate

    private static void testQaAuthorizationGate(Path out) throws Exception {
        Path markerDir = out.resolve("qa-marker");
        Files.createDirectories(markerDir);
        Files.writeString(markerDir.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT);
        check("qa-era2-c8-native".equals(SeasonPluginGate.CONFIG_QA_ERA2_C8_NATIVE),
                "C8 QA gate flag key is explicit");
        check(!SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, false),
                "C8 gate is default-off without the explicit C8 flag");
        check(SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, true),
                "marker + fixed port 25579 + loopback + both season flags + C8 flag authorizes isolated QA");
        check(!SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        markerDir, 25580, "127.0.0.1", true, true, true), "non-fixed port rejected");
        check(!SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "192.168.1.5", true, true, true),
                "non-loopback bind rejected");
        check(!SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "0.0.0.0", true, true, true),
                "wildcard bind rejected");
        check(!SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", false, true, true),
                "qa-season-active=false rejected");
        check(!SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, false, true),
                "qa-season-mutations=false rejected");
        check(!SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        markerDir.resolve("missing"), SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, true),
                "missing .P3-QA-ONLY marker rejected");
        check(!SeasonPluginGate.isQaEra2C8NativeAuthorized(
                        null, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, true),
                "missing server root rejected");
        check(SeasonPluginGate.isQaMutationWhitelistedPlayer(QaSeasonFixtureBuilder.QA_P3_WARP1)
                        && SeasonPluginGate.isQaMutationWhitelistedPlayer(QaSeasonFixtureBuilder.QA_P3_WARP2),
                "exactly the two existing synthetic QA identities are whitelisted");
    }

    // ------------------------------------------------------------------ FancyNpcs persistent canonical UUID

    private static void testCanonicalNpcIdentity() {
        UUID id = UUID.fromString("bbbbbbbb-1000-4000-8000-000000000008");
        String canonical = id.toString();
        check(id.equals(SeasonC8RuntimeSupport.registeredCanonicalNpcUuid(canonical, canonical,
                        canonical, true, true)),
                "same live registered manager/data object canonical persistent UUID accepted");
        check(Era1FancyNpcsBridgeListener.persistentUuid(canonical, true).equals(id),
                "existing listener canonical helper agrees");
        check(SeasonC8RuntimeSupport.registeredCanonicalNpcUuid(canonical, canonical,
                        canonical, false, true) == null,
                "different/unregistered live object rejected");
        check(SeasonC8RuntimeSupport.registeredCanonicalNpcUuid(canonical, canonical,
                        canonical, true, false) == null,
                "async/originalSync=false rejected");
        check(SeasonC8RuntimeSupport.registeredCanonicalNpcUuid(canonical, "other-id",
                        canonical, true, true) == null,
                "manager lookup id mismatch rejected");
        check(SeasonC8RuntimeSupport.registeredCanonicalNpcUuid(canonical, canonical,
                        "another-canonical-uuid", true, true) == null,
                "NpcData.getId() must equal the same requested live id and be a canonical UUID");
        String upper = canonical.toUpperCase();
        check(SeasonC8RuntimeSupport.registeredCanonicalNpcUuid(upper, upper,
                        upper, true, true) == null,
                "non-canonical uppercase UUID string rejected (creator/temp spelling never accepted)");
        check(SeasonC8RuntimeSupport.registeredCanonicalNpcUuid(canonical, canonical,
                        "npc_creator", true, true) == null,
                "creator/non-UUID identity rejected");
        check(SeasonC8RuntimeSupport.registeredCanonicalNpcUuid(null, null, canonical, true, true) == null,
                "missing requested id rejected");
    }

    // ------------------------------------------------------------------ real native old_signal_station binding

    private static void testOldSignalStationBinding() {
        RegionSnapshot good = region("old_signal_station", "wasteland", RegionState.RESTORED,
                RegionOperationalState.ACTIVE, "NONE", true, 36, 72, 36, 24, 56, 24, true, true,
                RegionVerificationState.VERIFIED.name());
        check(SeasonC8RuntimeSupport.oldSignalStationBinding(good, "wasteland", true),
                "observed old_signal_station center/radii/core/verified binding accepted");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(good, "wasteland", false),
                "missing protected core chunk rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(good, "other-world", true),
                "wrong world rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("npc_signal_terminal", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "NONE", true, 36, 72, 36, 24, 56, 24, true, true,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "NPC site ref must never substitute for the real RegionSnapshot id");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "NONE", false, 36, 72, 36, 24, 56, 24, true, true,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "non-public old_signal_station rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "NONE", true, 37, 72, 36, 24, 56, 24, true, true,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "center drift rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "NONE", true, 36, 72, 36, 23, 56, 24, true, true,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "discover radius drift rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "NONE", true, 36, 72, 36, 24, 55, 24, true, true,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "active radius drift rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "NONE", true, 36, 72, 36, 24, 56, 25, true, true,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "safe radius drift rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.PAUSED, "NONE", true, 36, 72, 36, 24, 56, 24, true, true,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "paused region rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "REQUESTED", true, 36, 72, 36, 24, 56, 24, true, true,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "active region transition rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "NONE", true, 36, 72, 36, 24, 56, 24, true, false,
                                RegionVerificationState.VERIFIED.name()), "wasteland", true),
                "unverified ready region rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(
                        region("old_signal_station", "wasteland", RegionState.RESTORED,
                                RegionOperationalState.ACTIVE, "NONE", true, 36, 72, 36, 24, 56, 24, true, true,
                                RegionVerificationState.UNVERIFIED_STARTUP.name()), "wasteland", true),
                "non-VERIFIED runtime verification rejected");
        check(!SeasonC8RuntimeSupport.oldSignalStationBinding(null, "wasteland", true),
                "null snapshot handled fail-closed");
    }

    // ------------------------------------------------------------------ read-only generator slot reading

    private static void testGeneratorReading() {
        GeneratorSlotReading good = SeasonC8RuntimeSupport.generatorReading(
                "wasteland", 39, 72, 36, true, true, false, "SOLAR_GENERATOR", 1_000L);
        check(good.matchesFrozenSlot("wasteland", 39, 72, 36), "frozen slot match");
        check(good.chunkLoaded() && good.slimefunRegistered()
                        && "SOLAR_GENERATOR".equals(good.slimefunMachineId()) && good.observedEpochMs() == 1_000L,
                "loaded chunk + loaded SF data + real allowed sfId accepted");
        GeneratorSlotReading coal = SeasonC8RuntimeSupport.generatorReading(
                "wasteland", 39, 72, 36, true, true, false, "COAL_GENERATOR", 1_000L);
        check(coal.slimefunRegistered() && "COAL_GENERATOR".equals(coal.slimefunMachineId()),
                "COAL_GENERATOR accepted as the other frozen generator id");
        GeneratorSlotReading pending = SeasonC8RuntimeSupport.generatorReading(
                "wasteland", 39, 72, 36, true, true, true, "SOLAR_GENERATOR", 1_000L);
        check(!pending.chunkLoaded() || (!pending.slimefunRegistered()
                        && pending.slimefunMachineId().isEmpty()),
                "pendingRemove=true is never a real registered generator");
        check(!SeasonC8RuntimeSupport.generatorReading("wasteland", 39, 72, 36,
                        false, true, false, "SOLAR_GENERATOR", 1_000L).slimefunRegistered(),
                "unloaded chunk never counts as registered (no force-load)");
        check(!SeasonC8RuntimeSupport.generatorReading("wasteland", 39, 72, 36,
                        true, false, false, "SOLAR_GENERATOR", 1_000L).slimefunRegistered(),
                "unloaded Slimefun storage data never counts as registered");
        check(!SeasonC8RuntimeSupport.generatorReading("wasteland", 39, 72, 36,
                        true, true, false, "", 1_000L).slimefunRegistered(),
                "blank sfId rejected");
        check(Era2C8Models.ALLOWED_GENERATOR_IDS.equals(java.util.List.of("SOLAR_GENERATOR", "COAL_GENERATOR")),
                "only the two frozen generator ids are allowed by the engine");
        check(!SeasonC8RuntimeSupport.generatorReading("wasteland", 39, 72, 36,
                        true, true, true, "COAL_GENERATOR", 1_000L).slimefunRegistered(),
                "pendingRemove true rejected for both allowed ids");
    }

    // ------------------------------------------------------------------ boat / actor sampling policy

    private static void testBoatAndActorPolicy() {
        check(SeasonC8RuntimeSupport.boatWaterState("IN_WATER")
                        && SeasonC8RuntimeSupport.boatWaterState("UNDER_WATER")
                        && SeasonC8RuntimeSupport.boatWaterState("UNDER_FLOWING_WATER"),
                "only native swimming Boat.Status values are real water");
        check(!SeasonC8RuntimeSupport.boatWaterState("ON_LAND")
                        && !SeasonC8RuntimeSupport.boatWaterState("IN_AIR")
                        && !SeasonC8RuntimeSupport.boatWaterState("")
                        && !SeasonC8RuntimeSupport.boatWaterState(null),
                "land/air/blank/null boat states are not water");

        check(SeasonC8RuntimeSupport.c8ActorAllowed(true, true, true, false, true, false),
                "whitelisted online live non-OP survival QA actor accepted");
        check(!SeasonC8RuntimeSupport.c8ActorAllowed(true, true, true, false, true, true),
                "OP actor rejected even when whitelisted");
        check(!SeasonC8RuntimeSupport.c8ActorAllowed(true, false, true, false, true, false),
                "non-whitelisted actor rejected");
        check(!SeasonC8RuntimeSupport.c8ActorAllowed(false, true, true, false, true, false),
                "missing QA authorization rejected");
        check(!SeasonC8RuntimeSupport.c8ActorAllowed(true, true, true, true, true, false),
                "dead actor rejected");
        check(!SeasonC8RuntimeSupport.c8ActorAllowed(true, true, true, false, false, false),
                "non-survival actor rejected");
        check(!SeasonC8RuntimeSupport.c8ActorAllowed(true, true, false, false, true, false),
                "offline actor rejected");

        check(SeasonC8RuntimeSupport.shouldSampleBoatGoals(true, true, false, true)
                        && SeasonC8RuntimeSupport.shouldSampleBoatGoals(true, false, true, true)
                        && SeasonC8RuntimeSupport.shouldSampleBoatGoals(true, true, true, true),
                "boat/voyage sampling only when at least one target is open and event accepting");
        check(!SeasonC8RuntimeSupport.shouldSampleBoatGoals(true, false, false, true),
                "closed route/voyage targets never scan players");
        check(!SeasonC8RuntimeSupport.shouldSampleBoatGoals(false, true, true, true),
                "closed chapter never scans players");
        check(!SeasonC8RuntimeSupport.shouldSampleBoatGoals(true, true, true, false),
                "non-accepting/blocked runtime never scans players");
        check(SeasonC8RuntimeSupport.BOAT_SAMPLE_PERIOD_TICKS >= 10L,
                "C8 targeted boat sampling is low-frequency (not per-tick)");
    }

    // ------------------------------------------------------------------ C8 defense contract / attribution

    private static void testDefenseContractAndKillAttribution() {
        check(SeasonDefenseRuntime.c8StartContract(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                        Era2C8Models.P1_REGION_ID, "wasteland"),
                "exact C8 chapter + goal + old_signal_station + world contract accepted");
        check(!SeasonDefenseRuntime.c8StartContract(4, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                        Era2C8Models.P1_REGION_ID, "wasteland"),
                "C4 chapter with C8 goal rejected by explicit C8 factory");
        check(!SeasonDefenseRuntime.c8StartContract(8, "c4_defense_hold",
                        Era2C8Models.P1_REGION_ID, "wasteland"),
                "C4 goal with C8 chapter rejected by explicit C8 factory");
        check(!SeasonDefenseRuntime.c8StartContract(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                        Era2C8Models.TERMINAL_SITE_ID, "wasteland"),
                "NPC site ref npc_signal_terminal is not a defense region id");
        check(!SeasonDefenseRuntime.c8StartContract(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                        "test_only_c4_relay_facility", "wasteland"),
                "C4 test relay region is not the C8 authorized defense site");
        check(!SeasonDefenseRuntime.c8StartContract(8, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                        Era2C8Models.P1_REGION_ID, "other-world"),
                "wrong world rejected by explicit C8 defense contract");

        UUID event = UUID.fromString("88888888-8888-4888-8888-888888888888");
        UUID a = QaSeasonFixtureBuilder.QA_P3_WARP1;
        UUID b = QaSeasonFixtureBuilder.QA_P3_WARP2;
        Set<UUID> participants = new LinkedHashSet<>(java.util.List.of(a, b));
        Map<UUID, UUID> kills = new LinkedHashMap<>();
        kills.put(UUID.fromString("00000000-0000-4000-8000-000000000001"), a);
        kills.put(UUID.fromString("00000000-0000-4000-8000-000000000002"), a);
        kills.put(UUID.fromString("00000000-0000-4000-8000-000000000003"), b);
        kills.put(UUID.fromString("00000000-0000-4000-8000-000000000004"), a);
        SeasonDefenseReceipt receipt = new SeasonDefenseReceipt(event,
                Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE, Era2C8Models.P1_REGION_ID, "wasteland",
                "lease-c8-1", 1_000L, 2_000L, participants, kills, 2, 2, false);
        check(receipt.eventDedupKey().equals("c8:defense:" + Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE + ":" + event),
                "C8 defense receipt uses its own independent c8:defense key namespace");
        SeasonDefenseReceipt c4Receipt = new SeasonDefenseReceipt(event, "c4_defense_hold",
                "qa_public_core", "wasteland", "lease-c4", 1_000L, 2_000L, participants, kills, 2, 2, false);
        check(c4Receipt.eventDedupKey().equals("c4:defense:c4_defense_hold:" + event),
                "C4 legacy event dedup key format stays unchanged");
        check(SeasonC8DefenseBridge.propagateVerifiedEngineOutcome(null).main().code()
                        .equals("DEFENSE_RESULT_MISSING"),
                "no-fallback C8 bridge rejects a missing engine outcome");
        C8Result okMain = new C8Result(true, false, "OK", "verified", Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                1, 1, 1);
        DefenseOutcome engineOutcome = new DefenseOutcome(okMain,
                C8Result.denied("NOT_EVALUATED", "optional"), false, "");
        check(SeasonC8DefenseBridge.propagateVerifiedEngineOutcome(engineOutcome) == engineOutcome,
                "no-fallback C8 bridge only propagates the verified engine outcome and never writes a top-killer receipt");
        check(!receipt.coreBreached() && receipt.leaseId().equals("lease-c8-1")
                        && receipt.participants().equals(participants)
                        && receipt.mobKills().size() == 4,
                "authentic C8 receipt shape preserves participants/kills/lease/core evidence");
    }

    // ------------------------------------------------------------------ C8 completion -> Era III request only

    private static void testEraThreeTransitionGuard() {
        check(SeasonC8RuntimeSupport.canRequestEraThree(1, true, EraTransitionState.NONE),
                "era=1 + completed C8 + transition NONE is exactly when the adapter may be asked");
        check(!SeasonC8RuntimeSupport.canRequestEraThree(0, true, EraTransitionState.NONE),
                "Era I is never advanced by the C8 completion seam");
        check(!SeasonC8RuntimeSupport.canRequestEraThree(2, true, EraTransitionState.NONE),
                "already Era III is never re-requested");
        check(!SeasonC8RuntimeSupport.canRequestEraThree(1, false, EraTransitionState.NONE),
                "incomplete C8 never requests advancement");
        check(!SeasonC8RuntimeSupport.canRequestEraThree(1, true, EraTransitionState.REQUESTED)
                        && !SeasonC8RuntimeSupport.canRequestEraThree(1, true, EraTransitionState.APPLYING)
                        && !SeasonC8RuntimeSupport.canRequestEraThree(1, true, EraTransitionState.RECONCILIATION_REQUIRED),
                "existing APPLYING/REQUESTED/reconciliation transitions are never overwritten by C8");
    }

    // ------------------------------------------------------------------ frozen constants / player-facing theme

    private static void testFrozenConstants() {
        check("old_signal_station".equals(Era2C8Models.P1_REGION_ID),
                "C8 binds the real native old_signal_station region id");
        check(!"npc_signal_terminal".equals(Era2C8Models.P1_REGION_ID)
                        && Era2C8Models.TERMINAL_SITE_ID.equals("npc_signal_terminal"),
                "NPC site ref is explicitly distinct from the region id");
        check(Era2C8Models.ROUTE_CHECKPOINTS.size() == 5,
                "native five-checkpoint route remains exactly five checkpoints");
        check(Era2C8Models.ROUTE_CHECKPOINTS.get(0).x() == 112
                        && Era2C8Models.ROUTE_CHECKPOINTS.get(0).y() == 62
                        && Era2C8Models.ROUTE_CHECKPOINTS.get(0).z() == 44
                        && Era2C8Models.ROUTE_CHECKPOINTS.get(0).r() == 8
                        && Era2C8Models.ROUTE_CHECKPOINTS.get(4).x() == 102
                        && Era2C8Models.ROUTE_CHECKPOINTS.get(4).y() == 62
                        && Era2C8Models.ROUTE_CHECKPOINTS.get(4).z() == 86,
                "observed P1 checkpoint geometry is pinned");
        check(Era2C8Models.ROUTE_VOYAGE_BOUNDS.minX() == 88
                        && Era2C8Models.ROUTE_VOYAGE_BOUNDS.maxX() == 168
                        && Era2C8Models.ROUTE_VOYAGE_BOUNDS.minZ() == 28
                        && Era2C8Models.ROUTE_VOYAGE_BOUNDS.maxZ() == 132
                        && Era2C8Models.ROUTE_VOYAGE_BOUNDS.minY() == 55
                        && Era2C8Models.ROUTE_VOYAGE_BOUNDS.maxY() == 72,
                "bounded voyage box is pinned");
        check(Era2C8Models.GENERATOR_X == 39 && Era2C8Models.GENERATOR_Y == 72 && Era2C8Models.GENERATOR_Z == 36,
                "single generator install slot is pinned");
        check("SOLAR_GENERATOR".equals(Era2C8Models.ALLOWED_GENERATOR_IDS.get(0))
                        && "COAL_GENERATOR".equals(Era2C8Models.ALLOWED_GENERATOR_IDS.get(1)),
                "frozen generator id allowlist is exact");
        check(Era2C8Models.CHAPTER_ID == 8 && Era2C8Models.ERA == 1
                        && Era2C8Models.P1_CENTER_X == 36 && Era2C8Models.P1_CENTER_Y == 72
                        && Era2C8Models.P1_CENTER_Z == 36,
                "C8 chapter/era/native center constants are pinned");
        check(!SeasonC8RuntimeSupport.CONFIG_SOURCE_JSON.isBlank()
                        && !SeasonC8RuntimeSupport.CONFIG_FULL_SEASON_JSON.isBlank(),
                "explicit source/full-season config keys are present");
        for (String goal : java.util.List.of(
                Era2C8Models.GOAL_NPC_START,
                Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED,
                Era2C8Models.GOAL_DELIVER_OAK_BOAT,
                Era2C8Models.GOAL_VERIFY_P1_REPAIRING,
                Era2C8Models.GOAL_BOAT_ROUTE_RUN,
                Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS,
                Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                Era2C8Models.GOAL_VERIFY_P1_SIGNAL_STATION,
                Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE,
                Era2C8Models.GOAL_OPT_ZERO_CORE_DAMAGE)) {
            String label = Era2C8Engine.goalDisplayName(goal);
            check(label != null && !label.isBlank() && !label.equals(goal),
                    "C8 goal has a concise Chinese label: " + goal);
        }
    }

    private static void testPlayerFacingText() {
        String uuid = "11111111-2222-3333-4444-555555555555";
        C8Result pending = C8Result.denied("UNCERTAIN_PENDING",
                "扣物或保存结果不确定，事务 c8-don-" + uuid + " 已保留挂起等待管理员核对，未自动重试。");
        String pendingText = SeasonC8RuntimeSupport.playerFacingMessage(pending);
        check(!pendingText.contains(uuid) && !pendingText.contains("c8-don-")
                        && pendingText.contains("待管理员核对") && pendingText.contains("请勿重复提交"),
                "pending donation player-facing text never leaks internal transaction/UUID and is Chinese");
        C8Result normal = C8Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可向信号站终端报到。");
        check(SeasonC8RuntimeSupport.playerFacingMessage(normal).equals(normal.message()),
                "ordinary frozen Chinese messages pass through unchanged");
        C8Result fault = C8Result.denied("LEDGER_FAULT", "ledger " + uuid + " fault");
        check(!SeasonC8RuntimeSupport.playerFacingMessage(fault).contains(uuid),
                "internal fault text is replaced with safe player guidance");
        C8Result reset = C8Result.denied("ROUTE_RESET", "船只航线采样已重置：teleport_or_impossible_jump");
        String resetText = SeasonC8RuntimeSupport.playerFacingMessage(reset);
        check(!resetText.contains("teleport_or_impossible_jump") && resetText.contains("瞬移"),
                "common tracker reset reasons are presented in Chinese");
        check(SeasonC8RuntimeSupport.playerFacingMessage(null).isEmpty(), "null result handled");
    }

    // ------------------------------------------------------------------ fixtures

    private static RegionSnapshot region(String id, String world, RegionState state,
                                         RegionOperationalState operational, String transition,
                                         boolean publicVisible, int cx, int cy, int cz,
                                         int discover, int active, int safe, boolean suppress,
                                         boolean verifiedReady, String verification) {
        return new RegionSnapshot(id, "fixture", state, operational, transition, "", publicVisible, true,
                world, cx, cy, cz, discover, active, safe, suppress, verifiedReady, verification);
    }
}
