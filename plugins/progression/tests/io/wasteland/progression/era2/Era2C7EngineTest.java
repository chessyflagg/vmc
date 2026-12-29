package io.wasteland.progression.era2;

import static io.wasteland.progression.era2.Era2C7Models.*;
import io.wasteland.progression.era1.Era1Catalog;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era2.Era2C7Evidence.*;
import io.wasteland.progression.era2.Era2C7Engine.C7Result;
import io.wasteland.progression.era2.Era2C7Engine.HybridTrackContract;
import io.wasteland.progression.era2.Era2C7Engine.MedicalUseReservation;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.TypedChapterRewardModels;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pure semantic fixtures, NOT native event proof or runtime QA.
 * Entry: Era2C7EngineTest [workspace-relative-output-directory].
 * Reads C7-CANONICAL-SOURCE.json and reference/full-season-candidate.json from the working directory.
 * No commands, network or server API are invoked by this test.
 */
public final class Era2C7EngineTest {
    private static final UUID A = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID B = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID OUT = UUID.fromString("00000000-0000-4000-8000-00000000dead");
    private static final String SEASON = "TEST_ONLY_c7_engine";
    private static final String WORLD = "wasteland";
    private static final String ENGINEER_NPC_ID = "engineer-c7-test";
    private static final String MEDIC_NPC_ID = "medic-c7-test";
    private static final UUID MEDIC_UUID = UUID.fromString("00000000-0000-4000-8000-00000000c702");
    private static final double MEDIC_X = -50.5, MEDIC_Y = 76.0, MEDIC_Z = 34.5;
    private static final double HUB_X = -53.5, HUB_Y = 76.0, HUB_Z = 34.5;
    private static final double EAST_X = 59.0, EAST_Y = 62.0, EAST_Z = 43.0;
    private static final double TERMINAL_X = 36.5, TERMINAL_Y = 72.0, TERMINAL_Z = 36.5;
    private static int checks;
    private static CompiledC7 compiled;
    private static Era2C5Models.CompiledC5 c5;
    private static Era2C6Models.CompiledC6 c6;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private static void code(String expected, C7Result r) {
        check(!r.credited() && expected.equals(r.code()), expected + " != " + r);
    }

    private static void ok(C7Result r) {
        check(r.credited(), "credit rejected: " + r);
    }

    private static Era2C7OpenGate.OpenProof proof() {
        return new Era2C7OpenGate.OpenProof(true, true, true, 1, 1, "SYNTHETIC TEST INPUT ONLY");
    }

    private static Era2C6OpenGate.OpenProof c6Proof() {
        return new Era2C6OpenGate.OpenProof(true, true, true, 1, 1, "SYNTHETIC TEST INPUT ONLY");
    }

    private static FacilityScope scope() {
        return FacilityScope.publicZone(HUB_SITE_ID);
    }

    private static NpcInteraction npc() {
        return new NpcInteraction(true, "战地医官", MEDIC_NPC_ID, MEDIC_UUID, "MEDIC", WORLD,
                MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 1, MEDIC_Y, MEDIC_Z);
    }

    private static SiteVisit visit(boolean coupon, boolean shortcut, boolean natural, boolean loaded, long time) {
        return new SiteVisit(WORLD, EAST_X, EAST_Y, EAST_Z, coupon, shortcut, natural, loaded, time);
    }

    private static FacilityBlock barrel() { return new FacilityBlock("BARREL", -53, 76, 34); }
    private static FacilityBlock table() { return new FacilityBlock("CRAFTING_TABLE", -52, 76, 34); }
    private static FacilityBlock furnace() { return new FacilityBlock("FURNACE", -54, 76, 34); }
    private static FacilityBlock bed() { return new FacilityBlock("WHITE_BED", -53, 76, 35); }

    private static FacilitySnapshot station(FacilityScope s, FacilityBlock... blocks) {
        return new FacilitySnapshot(WORLD, HUB_SITE_ID, s, List.of(blocks));
    }

    private static FacilitySnapshot station() {
        return station(scope(), barrel(), table(), furnace(), bed());
    }

    private static SignoffSnapshot signoff() {
        return new SignoffSnapshot(WORLD, station());
    }

    private static CombatKill kill(String id) {
        return kill(id, "ENTITY_ATTACK", 5000, KillOrigin.NATURAL, true, false);
    }

    private static CombatKill kill(String id, String cause, int damage, KillOrigin origin,
                                   boolean managed, boolean turned) {
        return new CombatKill(id, WORLD, "ZOMBIE", cause, 100_000L, damage, origin, managed, turned, 101_000L);
    }

    private static CombatKill variant(String id, String variant) {
        return new CombatKill(id, WORLD, "ZOMBIE", variant, "ENTITY_ATTACK", 100_000L, 5000,
                KillOrigin.NATURAL, true, false, 101_000L);
    }

    private static MedicalUse med(String medicineId, int hand, boolean infected, long remaining) {
        return new MedicalUse(medicineId, hand, infected, remaining);
    }

    /** Only prerequisite setup bypasses engines. C7 full-path test uses C7 actions throughout. */
    private static void completeThrough(SeasonLedger l, int chapter, int stage) {
        for (GoalSpec g : l.frozenRules(chapter).orElseThrow().goals()) {
            if (!g.mandatory() || g.stageIndex() > stage) continue;
            int remaining = g.target() - l.goalCount(chapter, g.goalId());
            if (remaining <= 0) continue;
            String id = "setup:" + chapter + ":" + g.goalId();
            if (g.isHybridGoal()) {
                for (int n = 0; l.goalCount(chapter, g.goalId()) < g.target(); n++) {
                    if (l.creditHybridKill(chapter, g.goalId(), A, id + ":" + n, "entity_attack") <= 0)
                        throw new AssertionError("hybrid setup refused");
                }
            } else if (g.requiresSideEffectTx()) {
                l.reserveDonationTx(id, chapter, g.goalId(), A, remaining).orElseThrow();
                check(l.resolveDonationTx(id, true), "setup donation");
            } else {
                check(l.creditObservation(chapter, g.goalId(), A, id, remaining) == remaining, "setup observation");
            }
        }
    }

    private static SeasonLedger beforeC7(Path path) throws Exception {
        var bundle = Era1Compiler.compile(Era1Catalog.buildTestOnlySyntheticManifest(
                SEASON, 1, WORLD, WORLD, 11.5, 72, 13.5, -53, 76, 34,
                59, 62, 43, 84, 64, 39, 1020, 70, 1020));
        SeasonLedger l = SeasonLedger.createNew(path, SEASON, bundle.frozenRulesFor(1));
        for (int chapter = 1; chapter <= 4; chapter++) {
            if (chapter > 1) l.openChapter(bundle.frozenRulesFor(chapter));
            completeThrough(l, chapter, 4);
        }
        // Explicit synthetic transition fixture; not a native difficulty integration test.
        check(l.requestEraAdvance(A) && l.beginApplyEraAdvance() && l.confirmEraAdvance(0, true), "setup era1");
        l.openChapter(c5.frozenRules());
        completeThrough(l, 5, 4);
        check(Era2C6OpenGate.tryOpen(l, c6.frozenRules(), c6Proof()).opened(), "C6 gate");
        completeThrough(l, 6, 4);
        check(l.isChapterCompleted(6), "setup C6 completed");
        return l;
    }

    private static SeasonLedger open(Path path) throws Exception {
        SeasonLedger l = beforeC7(path);
        check(Era2C7OpenGate.tryOpen(l, compiled.frozenRules(), proof()).opened(), "C7 gate");
        return l;
    }

    private static final class Inventory implements DonationInventoryGateway {
        final Map<String, Integer> stock = new HashMap<>();
        boolean abort, uncertain;
        int calls;

        void put(String material, int n) { stock.put(material, n); }

        public int countPlainMaterial(UUID p, String material) { return stock.getOrDefault(material, 0); }

        public boolean debitAndSave(UUID p, String material, int n) throws UncertainDebitException {
            calls++;
            if (abort) { abort = false; return false; }
            int have = countPlainMaterial(p, material);
            if (have < n) return false;
            stock.put(material, have - n);
            if (uncertain) { uncertain = false; throw new UncertainDebitException("synthetic uncertainty", null); }
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of("").toAbsolutePath().normalize();
        Path out = (args.length == 0 ? root.resolve("build/test-tmp/c7-engine") : root.resolve(args[0])).normalize();
        if (!out.startsWith(root) || out.equals(root)) throw new IllegalArgumentException("output must be inside workspace");
        Files.createDirectories(out);
        Path fullSeason = root.resolve("reference/full-season-candidate.json");
        c5 = Era2C5Catalog.compileFromFullSeason(fullSeason, SEASON,
                Era2C5SiteFixture.of(WORLD, ENGINEER_NPC_ID, -50.5, 76, 34.5, HUB_X, HUB_Y, HUB_Z));
        c6 = Era2C6Catalog.compileFromFullSeason(fullSeason, SEASON,
                Era2C6SiteFixture.of(WORLD, ENGINEER_NPC_ID, -50.5, 76, 34.5, HUB_X, HUB_Y, HUB_Z,
                        TERMINAL_X, TERMINAL_Y, TERMINAL_Z));
        compiled = Era2C7Catalog.compile(root.resolve("C7-CANONICAL-SOURCE.json"), fullSeason, SEASON,
                Era2C7SiteFixture.of(WORLD, MEDIC_NPC_ID, MEDIC_UUID,
                        MEDIC_X, MEDIC_Y, MEDIC_Z, HUB_X, HUB_Y, HUB_Z, EAST_X, EAST_Y, EAST_Z));
        testFullPath(out.resolve("full.ledger"));
        testTransactions(out.resolve("transactions.ledger"));
        testKillCapAndOptionalOmission(out.resolve("killcap.ledger"));
        testGuardsFaultTerritoryAndOptional(out.resolve("guards.ledger"));
        System.out.println("ERA2_C7_ENGINE_TEST PASS=" + checks);
    }

    private static void testFullPath(Path path) throws Exception {
        String c6Hash = "";
        try (SeasonLedger l = beforeC7(path)) {
            try {
                new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
                throw new AssertionError("C7 engine constructed before C7 frozen/open");
            } catch (IllegalStateException expected) { checks++; }
            c6Hash = l.frozenRules(6).orElseThrow().effectiveBindingHash();
            check(Era2C7OpenGate.tryOpen(l, compiled.frozenRules(), proof()).opened(), "open C7");
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            check(e.frozenC7().equals(compiled.content()), "ledger-only C7 content");
            check(e.currentlyOpenC7Goals().size() == 3, "stage1 opens brief, east camp visit and optional sample");
            check(e.medicNpcId().equals(MEDIC_NPC_ID) && e.medicNpcUuid().equals(MEDIC_UUID), "frozen medic identity");

            Inventory inv = new Inventory();
            inv.put("PAPER", 40);
            code("STAGE_NOT_OPEN", e.onDonate(A, "paper", 40, inv, proof()));
            check(inv.calls == 0, "early donation does not debit");
            code("UNKNOWN_GOAL", e.onDonate(A, "c6_deliver_iron_ingot", 1, inv, proof()));
            check(e.resolveDeliverGoal("custom:paper") == null, "custom material selector rejected");
            code("STAGE_NOT_OPEN", e.onVerifyMedicStation(A, station(), proof()));
            code("STAGE_NOT_OPEN", e.onJointSignoff(A, npc(), signoff(), proof()));
            code("STAGE_NOT_OPEN", e.onHybridKill(A, kill("early"), proof()));
            code("NOT_WHITELISTED", e.onNpcInteract(OUT, npc(), proof()));
            code("NOT_WHITELISTED", e.onVisitEastCampA(OUT, visit(false, false, true, true, 10000), proof()));
            code("INVALID_ARGUMENT", e.onNpcInteract(A, npc(), null));
            code("NOT_MAIN_THREAD", e.onNpcInteract(A, npc(), new Era2C7OpenGate.OpenProof(false, true, true, 1, 1, "test")));
            code("C7_NOT_AUTHORIZED", e.onNpcInteract(A, npc(), new Era2C7OpenGate.OpenProof(true, false, true, 1, 1, "test")));
            code("NATIVE_DIFFICULTY_UNVERIFIED", e.onNpcInteract(A, npc(), new Era2C7OpenGate.OpenProof(true, true, false, 1, 1, "test")));
            code("NATIVE_DIFFICULTY_UNVERIFIED", e.onNpcInteract(A, npc(), new Era2C7OpenGate.OpenProof(true, true, true, 0, 1, "test")));
            code("NATIVE_DIFFICULTY_UNVERIFIED", e.onNpcInteract(A, npc(), new Era2C7OpenGate.OpenProof(true, true, true, 1, 0, "test")));
            code("UNREGISTERED_NPC", e.onNpcInteract(A, new NpcInteraction(false, "战地医官", MEDIC_NPC_ID, MEDIC_UUID, "MEDIC", WORLD, MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 1, MEDIC_Y, MEDIC_Z), proof()));
            code("UNLINKED_NPC", e.onNpcInteract(A, new NpcInteraction(true, "战地医官", "decoy", MEDIC_UUID, "MEDIC", WORLD, MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 1, MEDIC_Y, MEDIC_Z), proof()));
            code("UNLINKED_NPC_UUID", e.onNpcInteract(A, new NpcInteraction(true, "战地医官", MEDIC_NPC_ID, UUID.randomUUID(), "MEDIC", WORLD, MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 1, MEDIC_Y, MEDIC_Z), proof()));
            code("INVALID_NPC_ROLE", e.onNpcInteract(A, new NpcInteraction(true, "战地医官", MEDIC_NPC_ID, MEDIC_UUID, "ENGINEER", WORLD, MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 1, MEDIC_Y, MEDIC_Z), proof()));
            code("WRONG_WORLD", e.onNpcInteract(A, new NpcInteraction(true, "战地医官", MEDIC_NPC_ID, MEDIC_UUID, "MEDIC", "world", MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 1, MEDIC_Y, MEDIC_Z), proof()));
            code("NPC_OUT_OF_SITE", e.onNpcInteract(A, new NpcInteraction(true, "战地医官", MEDIC_NPC_ID, MEDIC_UUID, "MEDIC", WORLD, MEDIC_X + 10, MEDIC_Y, MEDIC_Z, MEDIC_X + 10, MEDIC_Y, MEDIC_Z), proof()));
            code("PLAYER_TOO_FAR", e.onNpcInteract(A, new NpcInteraction(true, "战地医官", MEDIC_NPC_ID, MEDIC_UUID, "MEDIC", WORLD, MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 30, MEDIC_Y, MEDIC_Z), proof()));
            ok(e.onNpcInteract(A, npc(), proof()));
            code("ALREADY_CREDITED", e.onNpcInteract(B, npc(), proof()));

            code("CHUNK_NOT_LOADED", e.onVisitEastCampA(A, visit(false, false, true, false, 10000), proof()));
            code("COORD_COUPON_SHORTCUT", e.onVisitEastCampA(A, visit(true, false, true, true, 10000), proof()));
            code("SHORTCUT_REJECTED", e.onVisitEastCampA(A, visit(false, true, true, true, 10000), proof()));
            code("NATURAL_WALK_UNVERIFIED", e.onVisitEastCampA(A, visit(false, false, false, true, 10000), proof()));
            code("TOO_FAR", e.onVisitEastCampA(A, new SiteVisit(WORLD, EAST_X + 20, EAST_Y, EAST_Z, false, false, true, true, 10000), proof()));
            code("WRONG_WORLD", e.onVisitEastCampA(A, new SiteVisit("world", EAST_X, EAST_Y, EAST_Z, false, false, true, true, 10000), proof()));
            e.recordTeleportDestination(A, 10000, WORLD, EAST_X, EAST_Y, EAST_Z);
            code("TELEPORT_ARRIVAL_GUARD", e.onVisitEastCampA(A, visit(false, false, true, true, 30000), proof()));
            e.clearTeleportArrivalIfOutside(A, WORLD, 70, 62, 43);
            code("TELEPORT_SHORTCUT", e.onVisitEastCampA(A, visit(false, false, true, true, 12000), proof()));
            e.recordReconnectDestination(A, 20000, WORLD, EAST_X, EAST_Y, EAST_Z);
            code("RECONNECT_ARRIVAL_GUARD", e.onVisitEastCampA(A, visit(false, false, true, true, 40000), proof()));
            e.clearReconnectArrivalIfOutside(A, WORLD, 70, 62, 43);
            code("RECONNECT_SHORTCUT", e.onVisitEastCampA(A, visit(false, false, true, true, 22000), proof()));
            ok(e.onVisitEastCampA(A, visit(false, false, true, true, 26000), proof()));
            check(l.currentActiveStage(7) == 2, "stage2 after brief and natural-walk visit");
            code("ALREADY_CREDITED", e.onVisitEastCampA(B, visit(false, false, true, true, 40000), proof()));

            var paper = e.onDonate(A, "paper", 40, inv, proof());
            ok(paper);
            check(paper.delta() == 32 && inv.stock.get("PAPER") == 8, "exact paper clamp");
            code("STAGE_NOT_OPEN", e.onDonate(A, "paper", 1, inv, proof()));
            inv.put("GLASS_BOTTLE", 16);
            ok(e.onDonate(A, "glass_bottle", null, inv, proof()));
            check(inv.stock.get("GLASS_BOTTLE") == 0, "exact glass bottle debit");
            inv.put("GLISTERING_MELON_SLICE", 3);
            var partMelon = e.onDonate(A, "glistering_melon", null, inv, proof());
            ok(partMelon);
            check(partMelon.delta() == 3 && inv.stock.get("GLISTERING_MELON_SLICE") == 0, "partial melon exact");
            inv.put("GLISTERING_MELON_SLICE", 1);
            var restMelon = e.onDonate(A, "c7_deliver_glistering_melon", null, inv, proof());
            ok(restMelon);
            check(restMelon.delta() == 1 && l.goalCount(7, GOAL_DELIVER_GLISTERING_MELON) == 4, "auto remaining melon");
            inv.put("HONEY_BOTTLE", 2);
            ok(e.onDonate(A, "honey_bottle", null, inv, proof()));
            inv.put("IRON_INGOT", 16);
            ok(e.onDonate(A, "iron", null, inv, proof()));
            check(inv.stock.get("IRON_INGOT") == 0 && l.currentActiveStage(7) == 3, "five donations advance to stage3");

            HybridTrackContract hc0 = e.hybridContract();
            check(hc0.target() == 48 && hc0.medicalCredit() == 16 && hc0.medicalMaxEvents() == 3
                    && hc0.killCredit() == 3 && hc0.killMaxEvents() == 16 && hc0.current() == 0
                    && hc0.remaining() == 48, "frozen hybrid contract 16x3 / 3x16 / target48");

            MedicalUseReservation selfHarm = e.beginMedicalUse(A, "med-self",
                    MedicalUse.selfHarm("bandage", 1, true, 100), WORLD, 1000, proof());
            check(!selfHarm.reserved() && "SELF_HARM_EXCLUDED".equals(selfHarm.denial().code()),
                    "self-harm medical use rejected before reservation");
            check("NOT_INFECTED_NO_EFFECT".equals(e.beginMedicalUse(A, "med-healthy",
                    med("bandage", 1, false, 0), WORLD, 1000, proof()).denial().code()), "healthy before rejected");
            check("MEDICAL_UNOBSERVABLE_PENDING".equals(e.beginMedicalUse(A, "med-unobs",
                    MedicalUse.unobservable("bandage", 1), WORLD, 1000, proof()).denial().code()),
                    "unobservable before rejected without reservation");
            check("UNKNOWN_MEDICINE".equals(e.beginMedicalUse(A, "med-wrong",
                    med("golden_apple", 1, true, 100), WORLD, 1000, proof()).denial().code()), "wrong medicine rejected");
            check("NO_MEDICINE_IN_HAND".equals(e.beginMedicalUse(A, "med-nohand",
                    med("bandage", 0, true, 100), WORLD, 1000, proof()).denial().code()), "no medicine in hand rejected");
            check("WRONG_WORLD".equals(e.beginMedicalUse(A, "med-world",
                    med("bandage", 1, true, 100), "world", 1000, proof()).denial().code()), "medical wrong world rejected");
            check("INVALID_EVENT_ID".equals(e.beginMedicalUse(A, "bad id!",
                    med("bandage", 1, true, 100), WORLD, 1000, proof()).denial().code()), "bad medical event id rejected");
            check("INVALID_ARGUMENT".equals(e.beginMedicalUse(A, "med-null",
                    null, WORLD, 1000, proof()).denial().code()), "null medical snapshot rejected");
            check("NOT_WHITELISTED".equals(e.beginMedicalUse(OUT, "med-out",
                    med("bandage", 1, true, 100), WORLD, 1000, proof()).denial().code()), "outsider medical rejected");
            check(l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 0 && l.pendingHybridMedicalTx().isEmpty(),
                    "rejected medical attempts leave zero count and no pending tx");

            MedicalUseReservation res1 = e.beginMedicalUse(A, "med-1", med("bandage", 1, true, 100), WORLD, 1000, proof());
            check(res1.reserved() && res1.txId() != null, "valid medical use reserved");
            check(l.pendingHybridMedicalTx().isPresent() && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 0,
                    "reservation writes no credit before differential");
            var r1 = e.completeMedicalUse(res1.txId(), med("bandage", 0, true, 100), proof());
            ok(r1);
            check(r1.delta() == 16 && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 16
                    && l.pendingHybridMedicalTx().isEmpty(), "effective medical use +16");
            code("MEDICAL_TX_NOT_FOUND", e.completeMedicalUse(res1.txId(), med("bandage", 0, true, 100), proof()));
            MedicalUseReservation dupMed = e.beginMedicalUse(A, "med-1", med("bandage", 1, true, 100), WORLD, 2000, proof());
            check(!dupMed.reserved() && "ALREADY_CREDITED".equals(dupMed.denial().code()),
                    "duplicate medical raw event id rejected");

            MedicalUseReservation noop = e.beginMedicalUse(A, "med-noop", med("bandage", 1, true, 100), WORLD, 2000, proof());
            check(noop.reserved(), "noop reservation");
            code("NO_EFFECTIVE_USE", e.completeMedicalUse(noop.txId(), med("bandage", 1, true, 100), proof()));
            check(l.pendingHybridMedicalTx().isEmpty() && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 16,
                    "confirmed unused releases without credit");
            MedicalUseReservation ineff = e.beginMedicalUse(A, "med-ineff", med("bandage", 1, true, 100), WORLD, 2000, proof());
            check(ineff.reserved(), "ineffective reservation");
            code("NO_EFFECTIVE_USE", e.completeMedicalUse(ineff.txId(), med("bandage", 0, false, 0), proof()));
            check(l.pendingHybridMedicalTx().isEmpty() && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 16,
                    "consumed but ineffective releases without credit");

            code("AUTOMATED_DEATH", e.onHybridKill(A, kill("bad-fall", "FALL", 10000, KillOrigin.NATURAL, true, false), proof()));
            code("DEFENSE_EVENT_MOB", e.onHybridKill(A, kill("bad-def", "ENTITY_ATTACK", 10000, KillOrigin.DEFENSE_EVENT, true, false), proof()));
            code("SPAWNER_FARM_DROP", e.onHybridKill(A, kill("bad-spawn", "ENTITY_ATTACK", 10000, KillOrigin.SPAWNER_FARM, true, false), proof()));
            code("TURNED_ZOMBIE", e.onHybridKill(A, kill("bad-turned", "ENTITY_ATTACK", 10000, KillOrigin.NATURAL, true, true), proof()));
            code("UNMANAGED_ZOMBIE", e.onHybridKill(A, kill("bad-unmanaged", "ENTITY_ATTACK", 10000, KillOrigin.NATURAL, false, false), proof()));
            code("INSUFFICIENT_PLAYER_DAMAGE", e.onHybridKill(A, kill("bad-low", "PROJECTILE", 4999, KillOrigin.NATURAL, true, false), proof()));
            code("INVALID_KILL_CAUSE", e.onHybridKill(A, kill("bad-cause", "UNKNOWN", 10000, KillOrigin.NATURAL, true, false), proof()));
            code("STALE_COMBAT_RECORD", e.onHybridKill(A, new CombatKill("bad-stale", WORLD, "ZOMBIE", "ENTITY_ATTACK", 1, 10000, KillOrigin.NATURAL, true, false, 100000), proof()));
            code("INVALID_TARGET", e.onHybridKill(A, new CombatKill("bad-pvp", WORLD, "PLAYER", "ENTITY_ATTACK", 100000, 10000, KillOrigin.NATURAL, true, false, 101000), proof()));
            code("WRONG_WORLD", e.onHybridKill(A, new CombatKill("bad-world", "world", "ZOMBIE", "ENTITY_ATTACK", 100000, 10000, KillOrigin.NATURAL, true, false, 101000), proof()));
            code("INVALID_EVIDENCE", e.onHybridKill(A, new CombatKill("bad id!", WORLD, "ZOMBIE", "ENTITY_ATTACK", 100000, 10000, KillOrigin.NATURAL, true, false, 101000), proof()));
            code("INVALID_EVIDENCE", e.onHybridKill(A, new CombatKill("bad-origin", WORLD, "ZOMBIE", "ENTITY_ATTACK", 100000, 10000, null, true, false, 101000), proof()));
            code("INVALID_EVIDENCE", e.onHybridKill(A, new CombatKill("bad-bps", WORLD, "ZOMBIE", "ENTITY_ATTACK", 100000, 10001, KillOrigin.NATURAL, true, false, 101000), proof()));
            code("INVALID_EVIDENCE", e.onHybridKill(A, new CombatKill("bad-time", WORLD, "ZOMBIE", "ENTITY_ATTACK", 102000, 10000, KillOrigin.NATURAL, true, false, 101000), proof()));
            check(l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 16, "excluded combat evidence never credits");

            var k1 = e.onHybridKill(A, kill("kill-1"), proof());
            ok(k1);
            check(k1.delta() == 3 && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 19, "valid managed kill +3");
            code("DUPLICATE_EVENT", e.onHybridKill(B, kill("kill-1"), proof()));
            MedicalUseReservation crossLane = e.beginMedicalUse(A, "kill-1", med("bandage", 1, true, 100), WORLD, 3000, proof());
            check(!crossLane.reserved() && "ALREADY_CREDITED".equals(crossLane.denial().code()),
                    "same raw event id cannot be reused across kill/medical lanes");
            for (int n = 2; n <= 10; n++) {
                var rk = e.onHybridKill(A, kill("kill-" + n), proof());
                ok(rk);
                check(rk.delta() == 3, "kill +3 until remaining < 3: " + n);
            }
            check(l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 46, "one medical + ten kills = 46");
            HybridTrackContract hc46 = e.hybridContract();
            check(hc46.current() == 46 && hc46.remaining() == 2
                    && hc46.medicalEventsStillCreditable() == 1 && hc46.killEventsStillCreditable() == 1,
                    "hybrid remaining contract reflects shared cap 48");
            var k11 = e.onHybridKill(A, kill("kill-11"), proof());
            ok(k11);
            check(k11.delta() == 2 && k11.newCount() == 48 && l.currentActiveStage(7) == 4,
                    "last kill clamps +2 to shared target 48 and advances to stage4");
            code("ALREADY_CREDITED", e.onHybridKill(A, kill("kill-12"), proof()));
            MedicalUseReservation extraMed = e.beginMedicalUse(A, "med-extra", med("bandage", 1, true, 100), WORLD, 4000, proof());
            check(!extraMed.reserved() && "STAGE_NOT_OPEN".equals(extraMed.denial().code()),
                    "medical lane closed once shared 48 target completed");

            code("PREREQUISITES_INCOMPLETE", e.onJointSignoff(A, npc(), signoff(), proof()));
            code("UNRECOGNIZED_VARIANT", e.onOptionalVariantKill(A, variant("opt-bad", "ZOMBIE"), proof()));
            code("TURNED_ZOMBIE", e.onOptionalVariantKill(A, new CombatKill("opt-turned", WORLD, "ZOMBIE", "NURSE", "ENTITY_ATTACK", 100000, 5000, KillOrigin.NATURAL, true, true, 101000), proof()));
            code("DEFENSE_EVENT_MOB", e.onOptionalVariantKill(A, new CombatKill("opt-def", WORLD, "ZOMBIE", "NURSE", "ENTITY_ATTACK", 100000, 5000, KillOrigin.DEFENSE_EVENT, true, false, 101000), proof()));
            code("SPAWNER_FARM_DROP", e.onOptionalVariantKill(A, new CombatKill("opt-spawn", WORLD, "ZOMBIE", "NURSE", "ENTITY_ATTACK", 100000, 5000, KillOrigin.SPAWNER_FARM, true, false, 101000), proof()));
            ok(e.onOptionalVariantKill(A, variant("opt-1", "NURSE"), proof()));
            code("DUPLICATE_EVENT", e.onOptionalVariantKill(A, variant("opt-1", "NURSE"), proof()));
            ok(e.onOptionalVariantKill(A, variant("opt-2", "FROST"), proof()));
            check(l.goalCount(7, GOAL_OPT_VARIANT_SAMPLE) == 2, "optional NURSE/FROST sample reaches target 2");
            code("ALREADY_CREDITED", e.onOptionalVariantKill(A, variant("opt-3", "SPITTER"), proof()));

            code("UNKNOWN_GOAL", e.onVerifyFacility(A, "c6_verify_power_hub", station(), proof()));
            code("WRONG_WORLD", e.onVerifyMedicStation(A, new FacilitySnapshot("world", HUB_SITE_ID, scope(), station().blocks()), proof()));
            code("SITE_MISMATCH", e.onVerifyMedicStation(A, new FacilitySnapshot(WORLD, EAST_CAMP_A_SITE_ID, scope(), station().blocks()), proof()));
            code("INVALID_SCOPE", e.onVerifyMedicStation(A, station(FacilityScope.foreignClaim(), barrel(), table(), furnace(), bed()), proof()));
            code("INVALID_SCOPE", e.onVerifyMedicStation(A, station(FacilityScope.publicZone("wrong-zone"), barrel(), table(), furnace(), bed()), proof()));
            code("MISSING_FACILITY_COMPONENTS", e.onVerifyMedicStation(A, station(scope(), barrel(), table(), furnace()), proof()));
            code("DUPLICATE_COMPONENT_POSITION", e.onVerifyMedicStation(A, station(scope(), barrel(), new FacilityBlock("CRAFTING_TABLE", -53, 76, 34), furnace(), bed()), proof()));
            code("OUTSIDE_HUB", e.onVerifyMedicStation(A, station(scope(), barrel(), table(), furnace(), new FacilityBlock("WHITE_BED", 0, 76, 34)), proof()));
            code("INVALID_COMPONENT", e.onVerifyMedicStation(A, station(scope(), barrel(), table(), furnace(), new FacilityBlock("SF_BARREL", -53, 76, 35)), proof()));
            code("LICENSE_UNVERIFIED", e.onVerifyMedicStation(A, station(FacilityScope.ownClaim("claim-x"), barrel(), table(), furnace(), bed()), proof()));
            ok(e.onVerifyMedicStation(A, station(), proof()));
            code("ALREADY_CREDITED", e.onVerifyMedicStation(A, station(), proof()));

            code("UNLINKED_NPC", e.onJointSignoff(A, new NpcInteraction(true, "战地医官", "decoy", MEDIC_UUID, "MEDIC", WORLD, MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 1, MEDIC_Y, MEDIC_Z), signoff(), proof()));
            code("UNLINKED_NPC_UUID", e.onJointSignoff(A, new NpcInteraction(true, "战地医官", MEDIC_NPC_ID, UUID.randomUUID(), "MEDIC", WORLD, MEDIC_X, MEDIC_Y, MEDIC_Z, MEDIC_X + 1, MEDIC_Y, MEDIC_Z), signoff(), proof()));
            code("WRONG_WORLD", e.onJointSignoff(A, npc(), new SignoffSnapshot("world", station()), proof()));
            code("MISSING_FACILITY_COMPONENTS", e.onJointSignoff(A, npc(), new SignoffSnapshot(WORLD, station(scope(), barrel(), table(), furnace())), proof()));
            var done = e.onJointSignoff(A, npc(), signoff(), proof());
            ok(done);
            check(done.chapterCompleted() && l.isChapterCompleted(7), "atomic final joint signoff completes C7");
            check(l.frozenRules(8).isEmpty() && !l.isChapterOpen(8) && l.trackedChapters().equals(List.of(1, 2, 3, 4, 5, 6, 7)), "no C8");
            check(c6Hash.equals(l.frozenRules(6).orElseThrow().effectiveBindingHash()), "C6 hashes unchanged");
            check(l.frozenRules(7).orElseThrow().sharedPool().isEmpty() && l.receiptItems(7, A).isEmpty(), "empty C7 rewards");
            check(l.choiceReceipt(7, A).isEmpty() && l.mementoReceipt(7, A).isEmpty() && l.bonusReceipt(7, A).isEmpty(), "no typed rewards");
            check(TypedChapterRewardModels.parseFrozenRewardSpec(compiled.canonicalJson()).isEmpty(), "reward draft inactive");
            var scores = l.settledScoresForChapter(7);
            check(scores.get(A) != null && scores.get(A).compareTo(
                    new TypedChapterRewardModels.RationalScore(BigInteger.valueOf(100), BigInteger.ONE)) == 0, "solo actor score 100");
            check(!scores.containsKey(B), "member B never guessed as actor");
            code("CHAPTER_NOT_OPEN", e.onJointSignoff(A, npc(), signoff(), proof()));
        }
        try (SeasonLedger l = SeasonLedger.openExisting(path, SEASON)) {
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            check(l.isChapterCompleted(7) && e.currentlyOpenC7Goals().isEmpty(), "completed cold restart");
            check(c6Hash.equals(l.frozenRules(6).orElseThrow().effectiveBindingHash()) && l.frozenRules(8).isEmpty(), "cold hashes/no C8");
            check(e.frozenC7().equals(compiled.content()), "cold ledger-only frozen content");
            var scores = l.settledScoresForChapter(7);
            check(scores.get(A) != null && scores.get(A).compareTo(
                    new TypedChapterRewardModels.RationalScore(BigInteger.valueOf(100), BigInteger.ONE)) == 0
                    && !scores.containsKey(B), "cold scores/attribution preserved");
            code("CHAPTER_NOT_OPEN", e.onJointSignoff(A, npc(), signoff(), proof()));
        }
    }

    private static void testTransactions(Path path) throws Exception {
        String pending;
        try (SeasonLedger l = open(path)) {
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            completeThrough(l, 7, 1);
            Inventory inv = new Inventory();
            inv.put("PAPER", 64);
            code("INVALID_AMOUNT", e.onDonate(A, "paper", 0, inv, proof()));
            l.setPaused(true);
            code("LEDGER_BLOCKED", e.onDonate(A, "paper", 32, inv, proof()));
            code("LEDGER_BLOCKED", e.onHybridKill(A, kill("paused"), proof()));
            check(inv.calls == 0, "pause/invalid does not debit");
            l.setPaused(false);
            inv.abort = true;
            code("DEBIT_ABORTED", e.onDonate(A, "paper", 32, inv, proof()));
            check(l.pendingDonationTx().isEmpty() && inv.stock.get("PAPER") == 64, "abort releases reserve");
            inv.uncertain = true;
            code("UNCERTAIN_PENDING", e.onDonate(A, "paper", 32, inv, proof()));
            pending = l.pendingDonationTx().orElseThrow().txId();
            code("LEDGER_BLOCKED", e.onDonate(A, "paper", 32, inv, proof()));
            check(inv.stock.get("PAPER") == 32 && l.goalCount(7, GOAL_DELIVER_PAPER) == 0, "uncertainty no retry/credit");
            code("NOT_FOUND", e.reconcilePendingDonation("wrong", true));
        }
        try (SeasonLedger l = SeasonLedger.openExisting(path, SEASON)) {
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            check(l.pendingDonationTx().orElseThrow().txId().equals(pending), "pending survives cold start");
            ok(e.reconcilePendingDonation(pending, true));
            check(l.goalCount(7, GOAL_DELIVER_PAPER) == 32 && l.pendingDonationTx().isEmpty(), "exact audited commit");
            code("NOT_FOUND", e.reconcilePendingDonation(pending, true));
            l.reserveDonationTx("audit-false", 7, GOAL_DELIVER_GLASS_BOTTLE, A, 4).orElseThrow();
            var auditFalse = e.reconcilePendingDonation("audit-false", false);
            check(auditFalse.credited() && "RECONCILED".equals(auditFalse.code()) && auditFalse.delta() == 0
                    && l.goalCount(7, GOAL_DELIVER_GLASS_BOTTLE) == 0, "not debited reconciliation never credits");
            l.reserveDonationTx("outsider", 7, GOAL_DELIVER_GLASS_BOTTLE, OUT, 4).orElseThrow();
            code("NON_WHITELISTED_PLAYER", e.reconcilePendingDonation("outsider", true));
            check(l.resolveDonationTx("outsider", false), "cleanup synthetic outsider reservation");
            Inventory inv = new Inventory();
            inv.put("IRON_INGOT", 20);
            var part = e.onDonate(A, "iron", 5, inv, proof());
            ok(part);
            check(part.delta() == 5 && inv.stock.get("IRON_INGOT") == 15, "partial exact iron");
            var rest = e.onDonate(A, "iron_ingot", null, inv, proof());
            ok(rest);
            check(rest.delta() == 11 && inv.stock.get("IRON_INGOT") == 4 && l.goalCount(7, GOAL_DELIVER_IRON_INGOT) == 16,
                    "auto remaining iron");
            completeThrough(l, 7, 2);
            check(l.currentActiveStage(7) == 3, "stage3 active for hybrid transactions");
            Era2C7Engine disabled = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM);
            MedicalUseReservation blocked = disabled.beginMedicalUse(A, "med-disabled",
                    med("bandage", 1, true, 100), WORLD, 1000, proof());
            check(!blocked.reserved() && "MEDICAL_NATIVE_OPERATOR_BLOCKED".equals(blocked.denial().code())
                    && l.pendingHybridMedicalTx().isEmpty(), "disabled native medical operator blocks medical lane");
            MedicalUseReservation res = e.beginMedicalUse(A, "med-uncertain",
                    med("bandage", 1, true, 100), WORLD, 1000, proof());
            check(res.reserved(), "uncertain medical reserved");
            code("MEDICAL_DIFF_UNCERTAIN_PENDING",
                    e.completeMedicalUse(res.txId(), med("bandage", 1, false, 0), proof()));
            check(l.pendingHybridMedicalTx().isPresent() && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 0,
                    "inconsistent differential stays pending without credit");
        }
        String medPending;
        try (SeasonLedger l = SeasonLedger.openExisting(path, SEASON)) {
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            medPending = l.pendingHybridMedicalTx().orElseThrow().txId();
            var rec = e.reconcilePendingMedical(medPending, true);
            ok(rec);
            check(rec.delta() == 16 && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 16
                    && l.pendingHybridMedicalTx().isEmpty(), "audited medical reconciliation credits exact 16");
            code("NOT_FOUND", e.reconcilePendingMedical(medPending, true));
            MedicalUseReservation res2 = e.beginMedicalUse(A, "med-false",
                    med("bandage", 1, true, 100), WORLD, 2000, proof());
            check(res2.reserved(), "second uncertain medical reserved");
            code("MEDICAL_DIFF_UNCERTAIN_PENDING",
                    e.completeMedicalUse(res2.txId(), med("bandage", 1, false, 0), proof()));
            var recFalse = e.reconcilePendingMedical(res2.txId(), false);
            check(recFalse.credited() && "RECONCILED".equals(recFalse.code()) && recFalse.delta() == 0
                    && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 16
                    && l.pendingHybridMedicalTx().isEmpty(), "false reconciliation never credits");
            l.reserveHybridMedicalTx("c7:hybrid:outsider-med", 7, GOAL_JOINT_RESCUE_GROUP, OUT, "bandage").orElseThrow();
            code("NON_WHITELISTED_PLAYER", e.reconcilePendingMedical("c7:hybrid:outsider-med", true));
            check(l.resolveHybridMedicalTx("c7:hybrid:outsider-med", false), "cleanup synthetic outsider medical reservation");
            MedicalUseReservation medA = e.beginMedicalUse(A, "med-a",
                    med("antibiotics", 1, true, 100), WORLD, 3000, proof());
            check(medA.reserved(), "antibiotics reserved");
            var medAResult = e.completeMedicalUse(medA.txId(), med("antibiotics", 0, false, 0), proof());
            ok(medAResult);
            check(medAResult.delta() == 16 && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 32, "second credited medical +16");
            MedicalUseReservation medB = e.beginMedicalUse(A, "med-b",
                    med("z_antidote", 1, true, 100), WORLD, 4000, proof());
            check(medB.reserved(), "z_antidote reserved");
            var medBResult = e.completeMedicalUse(medB.txId(), med("z_antidote", 0, false, 0), proof());
            ok(medBResult);
            check(medBResult.delta() == 16 && l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 48
                    && l.currentActiveStage(7) == 4, "three credited medical events reach 48 and stage4");
            MedicalUseReservation medC = e.beginMedicalUse(A, "med-c",
                    med("bandage", 1, true, 100), WORLD, 5000, proof());
            check(!medC.reserved() && "STAGE_NOT_OPEN".equals(medC.denial().code()),
                    "fourth medical event rejected by shared 48 cap");
        }
    }

    private static void testKillCapAndOptionalOmission(Path path) throws Exception {
        try (SeasonLedger l = open(path)) {
            completeThrough(l, 7, 2);
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            for (int n = 1; n <= 5; n++) {
                var r = e.onHybridKill(A, kill("cap-kill-" + n), proof());
                ok(r);
                check(r.delta() == 3, "kill lane +3");
            }
            check(l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 15, "five kills = 15");
        }
        try (SeasonLedger l = SeasonLedger.openExisting(path, SEASON)) {
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            code("DUPLICATE_EVENT", e.onHybridKill(B, kill("cap-kill-5"), proof()));
            check(l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 15, "kill dedup survives cold restart");
            for (int n = 6; n <= 16; n++) {
                var r = e.onHybridKill(A, kill("cap-kill-" + n), proof());
                ok(r);
                check(r.delta() == 3, "kill lane +3 up to 16th event");
            }
            check(l.goalCount(7, GOAL_JOINT_RESCUE_GROUP) == 48 && l.currentActiveStage(7) == 4,
                    "16 qualified kills reach shared target 48 exactly");
            code("ALREADY_CREDITED", e.onHybridKill(A, kill("cap-kill-17"), proof()));
            check(l.goalCount(7, GOAL_OPT_VARIANT_SAMPLE) == 0, "optional sample omitted");
            ok(e.onVerifyMedicStation(A, station(), proof()));
            var done = e.onJointSignoff(A, npc(), signoff(), proof());
            ok(done);
            check(done.chapterCompleted() && l.isChapterCompleted(7) && l.goalCount(7, GOAL_OPT_VARIANT_SAMPLE) == 0,
                    "optional variant sample never blocks C7 completion");
            check(!l.isChapterOpen(8) && l.frozenRules(8).isEmpty() && l.receiptItems(7, A).isEmpty(),
                    "C7 completion opens no C8 and grants no reward");
        }
    }

    private static void testGuardsFaultTerritoryAndOptional(Path path) throws Exception {
        Path optionalPath = path.resolveSibling(path.getFileName() + ".optional");
        Path territoryPath = path.resolveSibling(path.getFileName() + ".territory");
        Path faultPath = path.resolveSibling(path.getFileName() + ".fault");
        try (SeasonLedger l = open(optionalPath)) {
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            code("NOT_WHITELISTED", e.onDonate(OUT, "paper", 1, new Inventory(), proof()));
            code("NOT_WHITELISTED", e.onVerifyMedicStation(OUT, station(), proof()));
            code("NOT_WHITELISTED", e.onJointSignoff(OUT, npc(), signoff(), proof()));
            code("NOT_WHITELISTED", e.onHybridKill(OUT, kill("out-kill"), proof()));
            code("NOT_WHITELISTED", e.onOptionalVariantKill(OUT, variant("out-opt", "NURSE"), proof()));
            ok(e.onOptionalVariantKill(A, variant("opt-1", "NURSE"), proof()));
            check(l.goalCount(7, GOAL_OPT_VARIANT_SAMPLE) == 1, "NURSE sample accepted without any blood-moon input");
            ok(e.onOptionalVariantKill(B, variant("opt-2", "FROST"), proof()));
            check(l.goalCount(7, GOAL_OPT_VARIANT_SAMPLE) == 2, "FROST sample accepted without any blood-moon input");
            code("ALREADY_CREDITED", e.onOptionalVariantKill(A, variant("opt-3", "SPITTER"), proof()));
            check(Era2C7Engine.goalDisplayName(GOAL_JOINT_RESCUE_GROUP).contains("48")
                    && Era2C7Engine.goalDisplayName(GOAL_OPT_VARIANT_SAMPLE).contains("不要求血月"), "Chinese player-facing labels");
        }
        try (SeasonLedger l = open(territoryPath)) {
            completeThrough(l, 7, 3);
            TerritoryPolicy territory = (w, x, y, z, p) -> B.equals(p) ? FacilityScope.foreignClaim() : FacilityScope.unclaimed();
            Era2C7Engine e = new Era2C7Engine(l, territory, true);
            code("LICENSE_UNVERIFIED", e.onVerifyMedicStation(B, station(), proof()));
            ok(e.onVerifyMedicStation(A, station(), proof()));
        }
        try (SeasonLedger l = open(faultPath)) {
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            l.setFaultHook((point, file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) throw new IOException("TEST_C7_FAULT");
            });
            code("LEDGER_FAULT", e.onNpcInteract(A, npc(), proof()));
            check(l.goalCount(7, GOAL_NPC_BRIEF) == 0, "fault never reports credit");
        }
        try (SeasonLedger l = SeasonLedger.openExisting(faultPath, SEASON)) {
            Era2C7Engine e = new Era2C7Engine(l, TerritoryPolicy.NO_LANDCLAIM, true);
            ok(e.onNpcInteract(A, npc(), proof()));
        }
    }
}
