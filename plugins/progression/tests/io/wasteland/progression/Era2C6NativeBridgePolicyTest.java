package io.wasteland.progression;

import io.wasteland.progression.era2.Era2C6Engine.C6Result;
import io.wasteland.progression.era2.Era2C6Evidence.CoalBurnOperation;
import io.wasteland.progression.era2.Era2C6Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C6Evidence.KillOrigin;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonPluginGate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Pure policy/fixture tests for the C6 native bridge candidate. NO Bukkit server, Slimefun event, Paper runtime,
 * world, block, player, ledger or network is executed or claimed here.
 *
 * <p>Entry: {@code Era2C6NativeBridgePolicyTest [workspace-relative-output-directory]}. The output directory is
 * used only for the isolated QA marker fixture. Real native event/EnergyNet/FancyNpcs/LandClaim behaviour still
 * requires Root's live Paper 4.1.86 QA run and is NOT asserted by this test.
 */
public final class Era2C6NativeBridgePolicyTest {
    private static int checks;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        Path out = args.length > 0 ? Path.of(args[0]).toAbsolutePath().normalize()
                : Path.of("build", "test-tmp", "era2c6bridge").toAbsolutePath().normalize();
        Files.createDirectories(out);
        testFuelOperationQualification();
        testOperationIdentityTokens();
        testCombatEvidence();
        testLanternZoneAndCoords();
        testQaAuthorizationGate(out);
        testPlayerFacingText();
        System.out.println("ERA2_C6_NATIVE_BRIDGE_POLICY_TEST PASS=" + checks);
    }

    // ------------------------------------------------------------------ real measured COAL_GENERATOR FuelOperation shape

    private static void testFuelOperationQualification() {
        // Measured live shape: COAL_GENERATOR, FuelOperation, completed total=16 progress=16, ingredient COAL x1, result nullable.
        CoalBurnOperation valid = SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", -54, 76, 34, "COAL_GENERATOR", "fuel-00000000-0000-0000-0000-000000000001",
                "COAL", 1, 16, 16, 1_000L);
        check(valid != null, "valid completed vanilla-coal FuelOperation accepted");
        check("COAL".equals(valid.fuelItemId())
                        && "COAL_GENERATOR".equals(valid.machineId())
                        && "AsyncMachineOperationFinishEvent".equals(valid.eventSource())
                        && "fuel-00000000-0000-0000-0000-000000000001".equals(valid.operationId()),
                "copied evidence carries only fixed machine/event/fuel identity and token");
        check(valid.facilityCoordKey().equals("wasteland:-54:76:34"), "immutable facility coordinate key");

        check(SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", -54, 76, 34, "COAL_GENERATOR", "token", "CHARCOAL", 1, 16, 16, 1_000L) != null,
                "native-registered charcoal accepted without relabelling");
        check(SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", -54, 76, 34, "COAL_GENERATOR", "token", "COAL", 2, 16, 16, 1_000L) == null,
                "arbitrary fuel amount is not granted");
        check(SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", -54, 76, 34, "COAL_GENERATOR", "token", "COAL", 1, 15, 16, 1_000L) == null,
                "partial operation is not a completion");
        check(SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", -54, 76, 34, "COAL_GENERATOR", "token", "COAL", 1, 16, 0, 1_000L) == null,
                "zero-total operation is not a completion");
        check(SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", -54, 76, 34, "ELECTRIC_FURNACE", "token", "COAL", 1, 16, 16, 1_000L) == null,
                "non COAL_GENERATOR machine rejected (FuelOperation is never treated as CraftingOperation)");
        check(SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", -54, 76, 34, "COAL_GENERATOR", "bad token!", "COAL", 1, 16, 16, 1_000L) == null,
                "operation token must be a stable bounded identifier");
        check(SeasonC6MachineBridge.coalBurnOperation(
                "", -54, 76, 34, "COAL_GENERATOR", "token", "COAL", 1, 16, 16, 1_000L) == null,
                "blank world rejected");
        check(SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", -54, 76, 34, "COAL_GENERATOR", "token", "COAL", 1, 16, 16, 0L) == null,
                "invalid observation time rejected");
        check(SeasonC6MachineBridge.coalBurnOperation(
                "wasteland", 30_000_001, 76, 34, "COAL_GENERATOR", "token", "COAL", 1, 16, 16, 1_000L) == null,
                "out-of-range coordinate rejected");
    }

    // ------------------------------------------------------------------ same completed operation object identity dedup

    private static void testOperationIdentityTokens() {
        SeasonC6MachineBridge.OperationIdentityTokens tokens = new SeasonC6MachineBridge.OperationIdentityTokens();
        Object first = new Object();
        Object second = new Object();
        String t1 = tokens.claimToken(first);
        String t2 = tokens.claimToken(first);
        String t3 = tokens.claimToken(second);
        check(t1 != null && t1.matches("fuel-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"),
                "first claim mints a stable bounded token");
        check(t2 == null, "replayed event for the SAME operation object is dropped (identity dedup)");
        check(t3 != null && !t3.equals(t1), "a different operation object gets a different token");
        String equalA = tokens.claimToken(new String("equal-but-distinct"));
        String equalB = tokens.claimToken(new String("equal-but-distinct"));
        check(equalA != null && equalB != null && !equalA.equals(equalB),
                "identity is used, not equals(), so equal-looking operations are never merged");
        check(tokens.claimToken(null) == null, "null operation rejected");
        // Keep strong references so the weak keys cannot disappear before the assertions above are evaluated.
        check(first != null && second != null, "identity fixture objects retained");
    }

    // ------------------------------------------------------------------ real combat damage attribution evidence

    private static void testCombatEvidence() {
        UUID victim = UUID.fromString("00000000-0000-4000-8000-00000000c6a1");
        CombatKill valid = SeasonC6RuntimeSupport.combatKillEvidence(
                victim, "wasteland", true, false, false, "ENTITY_ATTACK",
                12.0, 15.0, 20.0, 1_000L, 2_000L);
        check(valid != null, "eligible managed-zombie kill builds evidence");
        check(valid.playerDamageBasisPoints() == 8_000, "killer share 12/15 -> 8000 basis points");
        check(valid.origin() == KillOrigin.NATURAL, "natural origin");
        check(valid.rawEventId().equals("mob-" + victim),
                "stable raw event id derives from the real victim entity uuid");
        check("ZOMBIE".equals(valid.victimType()) && "ENTITY_ATTACK".equals(valid.deathCause()),
                "victim type and actual last damage cause are preserved");

        CombatKill defense = SeasonC6RuntimeSupport.combatKillEvidence(
                victim, "wasteland", true, true, false, "ENTITY_ATTACK",
                12.0, 15.0, 20.0, 1_000L, 2_000L);
        check(defense != null && defense.origin() == KillOrigin.DEFENSE_EVENT,
                "defense-event mob is explicitly marked for frozen-engine rejection");

        check(SeasonC6RuntimeSupport.combatKillEvidence(
                victim, "wasteland", false, false, false, "ENTITY_ATTACK",
                12.0, 15.0, 20.0, 1_000L, 2_000L) == null, "unmanaged zombie excluded");
        check(SeasonC6RuntimeSupport.combatKillEvidence(
                victim, "wasteland", true, false, true, "ENTITY_ATTACK",
                12.0, 15.0, 20.0, 1_000L, 2_000L) == null, "turned zombie excluded");
        check(SeasonC6RuntimeSupport.combatKillEvidence(
                victim, "wasteland", true, false, false, "ENTITY_ATTACK",
                0.0, 15.0, 20.0, 1_000L, 2_000L) == null, "killer with zero damage excluded");
        check(SeasonC6RuntimeSupport.combatKillEvidence(
                victim, "wasteland", true, false, false, "ENTITY_ATTACK",
                6.0, 9.0, 20.0, 1_000L, 2_000L) == null,
                "total player damage below half max health excluded (no fall/assist abuse)");
        check(SeasonC6RuntimeSupport.combatKillEvidence(
                victim, "", true, false, false, "ENTITY_ATTACK",
                12.0, 15.0, 20.0, 1_000L, 2_000L) == null, "blank world excluded");
        check(SeasonC6RuntimeSupport.combatKillEvidence(
                null, "wasteland", true, false, false, "ENTITY_ATTACK",
                12.0, 15.0, 20.0, 1_000L, 2_000L) == null, "missing victim identity excluded");

        check(SeasonC6RuntimeSupport.playerDamageBasisPoints(5.0, 10.0) == 5_000, "exact 50% boundary");
        check(SeasonC6RuntimeSupport.playerDamageBasisPoints(1.0, 3.0) == 3_333, "rounded share");
        check(SeasonC6RuntimeSupport.playerDamageBasisPoints(20.0, 10.0) == 10_000, "share capped at 10000");
        check(SeasonC6RuntimeSupport.playerDamageBasisPoints(0.0, 10.0) == 0, "zero killer damage");
        check(SeasonC6RuntimeSupport.playerDamageBasisPoints(5.0, 0.0) == 0, "zero total damage");
    }

    // ------------------------------------------------------------------ explicit QA fixture parsing

    private static void testLanternZoneAndCoords() {
        double[] hub = {-53.5, 76.0, 34.5};
        SeasonC6RuntimeSupport.LanternZone zone = SeasonC6RuntimeSupport.parseLanternZone(
                "-60,73,27,-47,79,41", hub);
        check(zone != null, "explicit lantern zone inside hub 12-block zone accepted");
        check(zone.contains(-53, 76, 34) && zone.contains(-60, 73, 27) && zone.contains(-47, 79, 41),
                "lantern zone is inclusive on all boundaries");
        check(!zone.contains(-61, 76, 34) && !zone.contains(-46, 76, 34) && !zone.contains(-53, 80, 34),
                "lantern zone rejects coordinates outside the explicit box");
        check(SeasonC6RuntimeSupport.parseLanternZone("0,0,0", hub) == null, "wrong arity rejected");
        check(SeasonC6RuntimeSupport.parseLanternZone("5,0,0,4,1,1", hub) == null, "inverted box rejected");
        check(SeasonC6RuntimeSupport.parseLanternZone("a,b,c,d,e,f", hub) == null, "non-numeric box rejected");
        check(SeasonC6RuntimeSupport.parseLanternZone("-200,-200,-200,-100,-100,-100", hub) == null,
                "box outside the registered hub zone rejected");
        check(SeasonC6RuntimeSupport.parseLanternZone(null, hub) == null, "missing lantern zone rejected");
        check(SeasonC6RuntimeSupport.parseLanternZone("-60,73,27,-47,79,41", null) == null,
                "missing hub fixture rejected");

        double[] terminal = SeasonC6RuntimeSupport.parseCoordTriple("36.5,72,36.5");
        check(terminal != null && terminal[0] == 36.5 && terminal[1] == 72.0 && terminal[2] == 36.5,
                "C4 terminal triple parsed");
        check(SeasonC6RuntimeSupport.parseCoordTriple("36.5,72") == null, "partial triple rejected");
        check(SeasonC6RuntimeSupport.parseCoordTriple("NaN,1,2") == null, "non-finite coordinate rejected");
        check(SeasonC6RuntimeSupport.parseCoordTriple("30000001,0,0") == null, "out-of-range coordinate rejected");
        check(SeasonC6RuntimeSupport.parseCoordTriple(null) == null, "missing triple rejected");
    }

    // ------------------------------------------------------------------ explicit isolated QA authorization

    private static void testQaAuthorizationGate(Path out) throws Exception {
        Path markerDir = out.resolve("qa-marker");
        Files.createDirectories(markerDir);
        Files.writeString(markerDir.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT);
        check(!SeasonPluginGate.isQaEra2C6NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, false),
                "C6 native gate is default-off without the explicit C6 flag");
        check(SeasonPluginGate.isQaEra2C6NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, true),
                "marker + fixed port + loopback + both season flags + C6 flag authorizes the isolated QA gate");
        check(!SeasonPluginGate.isQaEra2C6NativeAuthorized(
                markerDir, 25580, "127.0.0.1", true, true, true), "non-fixed port rejected");
        check(!SeasonPluginGate.isQaEra2C6NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "192.168.1.5", true, true, true),
                "non-loopback bind rejected");
        check(!SeasonPluginGate.isQaEra2C6NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", false, true, true),
                "qa-season-active=false rejected");
        check(!SeasonPluginGate.isQaEra2C6NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, false, true),
                "qa-season-mutations=false rejected");
        check(!SeasonPluginGate.isQaEra2C6NativeAuthorized(
                markerDir.resolve("missing"), SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, true),
                "missing .P3-QA-ONLY marker rejected");

        check(SeasonPluginGate.isQaMutationWhitelistedPlayer(QaSeasonFixtureBuilder.QA_P3_WARP1)
                        && SeasonPluginGate.isQaMutationWhitelistedPlayer(QaSeasonFixtureBuilder.QA_P3_WARP2),
                "exactly the two synthetic whitelist identities may act");
        check(!SeasonPluginGate.isQaMutationWhitelistedPlayer(UUID.fromString("00000000-0000-4000-8000-00000000dead"))
                        && !SeasonPluginGate.isQaMutationWhitelistedPlayer(null),
                "any other identity (including null) is never authorized");
    }

    // ------------------------------------------------------------------ concise player-facing text

    private static void testPlayerFacingText() {
        String uuid = "11111111-2222-3333-4444-555555555555";
        C6Result pending = C6Result.denied("UNCERTAIN_PENDING",
                "扣物或保存结果不确定，事务 c6-don-" + uuid + " 已保留挂起等待管理员核对，未自动重试。");
        String pendingText = SeasonC6RuntimeSupport.playerFacingMessage(pending);
        check(!pendingText.contains(uuid) && !pendingText.contains("c6-don-"),
                "player-facing text never exposes internal transaction/UUID details");
        C6Result normal = C6Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可向营地工程师报到。");
        check(SeasonC6RuntimeSupport.playerFacingMessage(normal).equals(normal.message()),
                "ordinary frozen Chinese messages pass through unchanged");
        C6Result fault = C6Result.denied("LEDGER_FAULT", "ledger " + uuid + " fault");
        check(!SeasonC6RuntimeSupport.playerFacingMessage(fault).contains(uuid),
                "ledger fault text is replaced by safe generic player guidance");
        check(SeasonC6RuntimeSupport.playerFacingMessage(null).isEmpty(), "null result handled");
    }
}
