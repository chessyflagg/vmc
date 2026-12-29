package io.wasteland.progression;

import io.wasteland.progression.era2.Era2C7Engine;
import io.wasteland.progression.era2.Era2C7Engine.C7Result;
import io.wasteland.progression.era2.Era2C7Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C7Evidence.KillOrigin;
import io.wasteland.progression.era2.Era2C7Evidence.MedicalUse;
import io.wasteland.progression.era2.Era2C7Models;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonPluginGate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Pure policy/fixture tests for the isolated C7 native bridge candidate.
 *
 * <p>NO Bukkit/Paper server, FancyNpcs, LandClaim, Slimefun, xApocalypse event, world, block, player,
 * ledger write, network or real reward is executed or claimed here. Real NPC UUID/API, loaded world,
 * medicine consumption differential, LandClaim scopes, Slimefun block-storage rejection and central
 * tracker wiring still require Root's live isolated QA run and are NOT asserted by this test.
 *
 * <p>Entry: {@code Era2C7NativeBridgePolicyTest [workspace-relative-output-directory]}. The output
 * directory is used only for the isolated QA marker fixture.
 */
public final class Era2C7NativeBridgePolicyTest {
    private static int checks;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        Path out = args.length > 0 ? Path.of(args[0]).toAbsolutePath().normalize()
                : Path.of("build", "test-tmp", "era2c7bridge").toAbsolutePath().normalize();
        Files.createDirectories(out);
        testQaAuthorizationGate(out);
        testCoordinateAndStationPolicy();
        testCombatEvidence();
        testMedicalOwnershipAndEvidence();
        testMedicalEventIdentityTokens();
        testPlayerFacingText();
        UUID id=UUID.fromString("bbbbbbbb-1000-4000-8000-000000000003");
        check(id.equals(Era1FancyNpcsBridgeListener.persistentUuid(id.toString(),true)),"live registered persistent UUID accepted");
        check(Era1FancyNpcsBridgeListener.persistentUuid(id.toString(),false)==null,"unregistered/async rejected");
        check(Era1FancyNpcsBridgeListener.persistentUuid("npc_medic",true)==null,"non UUID name rejected");
        check(Era1FancyNpcsBridgeListener.persistentUuid("1-1-1-1-1",true)==null,"noncanonical UUID rejected");
        check(NativeTypedRewardService.slimefunPreflightMessage("NOT_RESEARCHED").contains("尚未解锁"),"localized research refusal");
        check(NativeTypedRewardService.slimefunPreflightMessage("背包空位不足").contains("腾出空间"),"localized capacity refusal");
        System.out.println("ERA2_C7_NATIVE_BRIDGE_POLICY_TEST PASS=" + checks);
    }

    // ------------------------------------------------------------------ explicit isolated QA gate

    private static void testQaAuthorizationGate(Path out) throws Exception {
        Path markerDir = out.resolve("qa-marker");
        Files.createDirectories(markerDir);
        Files.writeString(markerDir.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT);
        check("qa-era2-c7-native".equals(SeasonPluginGate.CONFIG_QA_ERA2_C7_NATIVE),
                "C7 QA gate flag key is explicit");
        check(!SeasonPluginGate.isQaEra2C7NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, false),
                "C7 gate is default-off without the explicit C7 flag");
        check(SeasonPluginGate.isQaEra2C7NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, true),
                "marker + fixed port 25579 + loopback + both season flags + C7 flag authorizes isolated QA");
        check(!SeasonPluginGate.isQaEra2C7NativeAuthorized(
                markerDir, 25580, "127.0.0.1", true, true, true), "non-fixed port rejected");
        check(!SeasonPluginGate.isQaEra2C7NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "192.168.1.5", true, true, true),
                "non-loopback bind rejected");
        check(!SeasonPluginGate.isQaEra2C7NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "0.0.0.0", true, true, true),
                "wildcard bind rejected");
        check(!SeasonPluginGate.isQaEra2C7NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", false, true, true),
                "qa-season-active=false rejected");
        check(!SeasonPluginGate.isQaEra2C7NativeAuthorized(
                markerDir, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, false, true),
                "qa-season-mutations=false rejected");
        check(!SeasonPluginGate.isQaEra2C7NativeAuthorized(
                markerDir.resolve("missing"), SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, true),
                "missing .P3-QA-ONLY marker rejected");
        check(!SeasonPluginGate.isQaEra2C7NativeAuthorized(
                null, SeasonPluginGate.ISOLATED_QA_PORT, "127.0.0.1", true, true, true),
                "missing server root rejected");

        check(SeasonPluginGate.isQaMutationWhitelistedPlayer(QaSeasonFixtureBuilder.QA_P3_WARP1)
                        && SeasonPluginGate.isQaMutationWhitelistedPlayer(QaSeasonFixtureBuilder.QA_P3_WARP2),
                "exactly the two existing synthetic whitelist identities may act");
        check(!SeasonPluginGate.isQaMutationWhitelistedPlayer(UUID.fromString("00000000-0000-4000-8000-00000000dead"))
                        && !SeasonPluginGate.isQaMutationWhitelistedPlayer(null),
                "any other/null identity is never authorized");
    }

    // ------------------------------------------------------------------ strict fixture / vanilla station policy

    private static void testCoordinateAndStationPolicy() {
        double[] east = SeasonC7RuntimeSupport.parseCoordTriple("59,62,43");
        check(east != null && east[0] == 59.0 && east[1] == 62.0 && east[2] == 43.0,
                "frozen C4 East Camp A coordinate triple parsed");
        double[] hub = SeasonC7RuntimeSupport.parseCoordTriple("-53,76,34");
        check(hub != null && hub[0] == -53.0 && hub[1] == 76.0 && hub[2] == 34.0,
                "frozen C6 hub coordinate triple parsed");
        double[] medic = SeasonC7RuntimeSupport.parseCoordTriple("36.5,72,36.5");
        check(medic != null && medic[0] == 36.5 && medic[1] == 72.0 && medic[2] == 36.5,
                "explicit medic fixture triple parsed without guessing");
        check(SeasonC7RuntimeSupport.parseCoordTriple("59,62") == null, "partial triple rejected");
        check(SeasonC7RuntimeSupport.parseCoordTriple("NaN,1,2") == null, "non-finite coordinate rejected");
        check(SeasonC7RuntimeSupport.parseCoordTriple("30000001,0,0") == null, "out-of-range coordinate rejected");
        check(SeasonC7RuntimeSupport.parseCoordTriple(null) == null, "missing triple rejected");

        check(SeasonC7RuntimeSupport.STATION_SCAN_RADIUS > 0
                        && SeasonC7RuntimeSupport.STATION_SCAN_RADIUS <= 6
                        && SeasonC7RuntimeSupport.STATION_SCAN_RADIUS <= Era2C7Engine.HUB_ZONE_RADIUS,
                "station scan is explicitly small and inside the frozen hub radius");
        check(SeasonC7RuntimeSupport.STATION_SCAN_DY_MIN <= 0
                        && SeasonC7RuntimeSupport.STATION_SCAN_DY_MAX >= 0
                        && SeasonC7RuntimeSupport.STATION_SCAN_DY_MAX - SeasonC7RuntimeSupport.STATION_SCAN_DY_MIN <= 6,
                "station vertical scan is bounded");
        check(Era2C7Models.STATION_COMPONENTS.keySet().equals(
                        java.util.Set.of("BARREL", "CRAFTING_TABLE", "FURNACE", "WHITE_BED")),
                "exactly the four frozen vanilla station components are allowed");
        check(SeasonC7RuntimeSupport.isAllowedStationBlockId("BARREL")
                        && SeasonC7RuntimeSupport.isAllowedStationBlockId("CRAFTING_TABLE")
                        && SeasonC7RuntimeSupport.isAllowedStationBlockId("FURNACE")
                        && SeasonC7RuntimeSupport.isAllowedStationBlockId("WHITE_BED"),
                "all four real vanilla station block ids accepted");
        check(!SeasonC7RuntimeSupport.isAllowedStationBlockId("SF_BARREL")
                        && !SeasonC7RuntimeSupport.isAllowedStationBlockId("SLIMEFUN_FURNACE")
                        && !SeasonC7RuntimeSupport.isAllowedStationBlockId("CUSTOM_FURNACE")
                        && !SeasonC7RuntimeSupport.isAllowedStationBlockId("REDSTONE_LAMP")
                        && !SeasonC7RuntimeSupport.isAllowedStationBlockId("AIR")
                        && !SeasonC7RuntimeSupport.isAllowedStationBlockId("")
                        && !SeasonC7RuntimeSupport.isAllowedStationBlockId(null),
                "Slimefun/custom/air/non-station block ids are rejected (no SF impersonation)");
        check(Era2C7Models.MEDICINE_IDS.equals(java.util.List.of("bandage", "antibiotics", "z_antidote")),
                "medical bridge accepts only the three frozen medicine ids");
    }

    // ------------------------------------------------------------------ central tracker combat evidence

    private static void testCombatEvidence() {
        UUID victim = UUID.fromString("00000000-0000-4000-8000-00000000c7a1");
        CombatKill valid = SeasonC7RuntimeSupport.combatKillEvidence(
                victim, "wasteland", "nurse", true, false, false, "ENTITY_ATTACK",
                12.0, 15.0, 20.0, 1_000L, 2_000L);
        check(valid != null, "eligible managed-zombie kill builds evidence");
        check(valid.playerDamageBasisPoints() == 8_000, "killer share 12/15 -> 8000 basis points");
        check(valid.origin() == KillOrigin.NATURAL, "natural origin");
        check(valid.rawEventId().equals("mob-" + victim),
                "stable raw event id derives from the real victim entity uuid");
        check("ZOMBIE".equals(valid.victimType()) && "NURSE".equals(valid.zombieVariant())
                        && "ENTITY_ATTACK".equals(valid.deathCause()),
                "victim type, preferred variant and actual last damage cause preserved");
        check(valid.managedZombie() && !valid.turnedZombie(),
                "managed/non-turned flags frozen into evidence");

        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, true, false, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "defense-event mob excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", false, false, false, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "unmanaged zombie excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, true, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "turned zombie excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "FALL",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "automated/environmental death excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "LAVA",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "lava automated death excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "CUSTOM_CAUSE",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "non-direct/invalid kill cause excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, null,
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "missing kill cause excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "ENTITY_ATTACK",
                        0.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "killer with zero damage excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "ENTITY_ATTACK",
                        6.0, 9.0, 20.0, 1_000L, 2_000L) == null,
                "total eligible player damage below half max health excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "ENTITY_ATTACK",
                        4.0, 10.0, 20.0, 1_000L, 2_000L) == null,
                "killer share below 50% excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "ENTITY_ATTACK",
                        5.0, 10.0, 20.0, 1_000L, 2_000L) != null,
                "exact 50% damage boundary accepted");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "", "NURSE", true, false, false, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "blank world excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        null, "wasteland", "NURSE", true, false, false, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) == null,
                "missing victim identity excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 1_000L, 1_000L + Era2C7Engine.COMBAT_RECENCY_TTL_MS) != null,
                "damage record exactly at TTL boundary accepted");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 1_000L, 1_001L + Era2C7Engine.COMBAT_RECENCY_TTL_MS) == null,
                "stale damage record beyond TTL excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", "NURSE", true, false, false, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 2_000L, 1_000L) == null,
                "future/backwards timestamp excluded");
        check(SeasonC7RuntimeSupport.combatKillEvidence(
                        victim, "wasteland", null, true, false, false, "ENTITY_ATTACK",
                        12.0, 15.0, 20.0, 1_000L, 2_000L) != null,
                "missing optional variant is safe for hybrid lane (does not fabricate a variant)");

        check(SeasonC7RuntimeSupport.playerDamageBasisPoints(5.0, 10.0) == 5_000, "exact 50% boundary");
        check(SeasonC7RuntimeSupport.playerDamageBasisPoints(1.0, 3.0) == 3_333, "rounded share");
        check(SeasonC7RuntimeSupport.playerDamageBasisPoints(20.0, 10.0) == 10_000, "share capped at 10000");
        check(SeasonC7RuntimeSupport.playerDamageBasisPoints(0.0, 10.0) == 0, "zero killer damage");
        check(SeasonC7RuntimeSupport.playerDamageBasisPoints(5.0, 0.0) == 0, "zero total damage");
    }

    // ------------------------------------------------------------------ medical ownership / legitimacy fail-closed

    private static void testMedicalOwnershipAndEvidence() {
        check(SeasonC7RuntimeSupport.c7OwnsMedicalLane(
                        true, false, true, true, true, true),
                "C7 owns medical lane only when C3 completed/closed, C6/C7 open and hybrid goal open");
        check(!SeasonC7RuntimeSupport.c7OwnsMedicalLane(
                        true, true, true, true, true, true),
                "C3 still open: C7 must not subscribe/attribute/duplicate C3 medical events");
        check(!SeasonC7RuntimeSupport.c7OwnsMedicalLane(
                        false, false, true, true, true, true),
                "C3 not completed: no C7 medical ownership");
        check(!SeasonC7RuntimeSupport.c7OwnsMedicalLane(
                        true, false, false, true, true, true),
                "C6 prerequisite not completed: no C7 medical ownership");
        check(!SeasonC7RuntimeSupport.c7OwnsMedicalLane(
                        true, false, true, false, true, true),
                "C7 not open: no C7 medical ownership");
        check(!SeasonC7RuntimeSupport.c7OwnsMedicalLane(
                        true, false, true, true, false, true),
                "hybrid goal not open: no medical bridge subscription");
        check(!SeasonC7RuntimeSupport.c7OwnsMedicalLane(
                        true, false, true, true, true, false),
                "medical native operator unavailable: medical lane explicitly blocked");

        MedicalUse legitimate = SeasonC7RuntimeSupport.medicalUseEvidence(
                "bandage", 1, true, 100L, true, true);
        check(legitimate.infectionObservable() && legitimate.infected()
                        && !legitimate.selfHarmOrForcedInfection(),
                "real infected treatment with auditable legitimacy guard is not marked self-harm");
        MedicalUse forced = SeasonC7RuntimeSupport.medicalUseEvidence(
                "bandage", 1, true, 100L, true, false);
        check(forced.selfHarmOrForcedInfection(),
                "infected use without legitimacy attestation is explicitly excluded (fail-closed)");
        MedicalUse healthy = SeasonC7RuntimeSupport.medicalUseEvidence(
                "bandage", 1, false, 0L, true, false);
        check(!healthy.selfHarmOrForcedInfection() && !healthy.infected(),
                "healthy empty-use attempt is not mislabeled self-harm; engine rejects not infected");
        MedicalUse unobservable = SeasonC7RuntimeSupport.medicalUseEvidence(
                "bandage", 1, true, 100L, false, false);
        check(!unobservable.selfHarmOrForcedInfection() && !unobservable.infectionObservable(),
                "unobservable infection read stays unobservable (engine keeps pending; never self-harm guess)");
        MedicalUse normalized = SeasonC7RuntimeSupport.medicalUseEvidence(
                null, 1, false, 0L, true, true);
        check("".equals(normalized.medicineId()), "null medicine id normalized without inventing a drug");
    }

    // ------------------------------------------------------------------ native event identity dedup

    private static void testMedicalEventIdentityTokens() {
        SeasonC7MedicalBridge.EventIdentityTokens tokens = new SeasonC7MedicalBridge.EventIdentityTokens();
        Object first = new Object();
        Object second = new Object();
        String t1 = tokens.claimToken(first);
        String t2 = tokens.claimToken(first);
        String t3 = tokens.claimToken(second);
        check(t1 != null && t1.matches("med-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"),
                "first claim mints a stable bounded medical event token");
        check(t2 == null, "replayed event for the SAME native event object is dropped");
        check(t3 != null && !t3.equals(t1), "a different event object gets a different token");
        String equalA = tokens.claimToken(new String("equal-but-distinct"));
        String equalB = tokens.claimToken(new String("equal-but-distinct"));
        check(equalA != null && equalB != null && !equalA.equals(equalB),
                "identity is used, not equals(), so equal-looking events are never merged");
        check(tokens.claimToken(null) == null, "null event rejected");
        check(tokens.size() >= 4, "claimed tokens are tracked");
        tokens.clear();
        check(tokens.size() == 0, "clear releases tokens on close");
        // Keep strong references so weak identity keys cannot disappear before the assertions above.
        check(first != null && second != null, "identity fixture objects retained");
    }

    // ------------------------------------------------------------------ concise player-facing redaction

    private static void testPlayerFacingText() {
        String uuid = "11111111-2222-3333-4444-555555555555";
        C7Result pending = C7Result.denied("UNCERTAIN_PENDING",
                "扣物或保存结果不确定，事务 c7-don-" + uuid + " 已保留挂起等待管理员核对，未自动重试。");
        String pendingText = SeasonC7RuntimeSupport.playerFacingMessage(pending);
        check(!pendingText.contains(uuid) && !pendingText.contains("c7-don-"),
                "pending delivery text never exposes internal transaction/UUID details");
        C7Result medicalPending = C7Result.denied(Era2C7Engine.CODE_MEDICAL_UNOBSERVABLE_PENDING,
                "药品事务 c7-med-" + uuid + " 保持待核对（未记分、未解除预留）。");
        String medicalText = SeasonC7RuntimeSupport.playerFacingMessage(medicalPending);
        check(!medicalText.contains(uuid) && !medicalText.contains("c7-med-"),
                "pending medical text never exposes internal transaction/UUID details");
        C7Result fault = C7Result.denied("LEDGER_FAULT", "ledger " + uuid + " fault");
        check(!SeasonC7RuntimeSupport.playerFacingMessage(fault).contains(uuid),
                "ledger fault text replaced by safe generic guidance");
        C7Result hybrid = C7Result.denied("ALREADY_CREDITED",
                "事件 c7:hybrid:med-" + uuid + " 已登记。");
        String hybridText = SeasonC7RuntimeSupport.playerFacingMessage(hybrid);
        check(!hybridText.contains(uuid) && !hybridText.contains("c7:hybrid:"),
                "player text never leaks internal C7 hybrid receipt prefixes");
        String normal = "当前阶段暂不可向战地医官报到。";
        C7Result ordinary = C7Result.denied("STAGE_NOT_OPEN", normal);
        check(SeasonC7RuntimeSupport.playerFacingMessage(ordinary).equals(normal),
                "ordinary frozen Chinese messages pass through unchanged");
        check(SeasonC7RuntimeSupport.playerFacingMessage(null).isEmpty(), "null result handled");
    }
}
