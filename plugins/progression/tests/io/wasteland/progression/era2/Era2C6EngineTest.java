package io.wasteland.progression.era2;

import static io.wasteland.progression.era2.Era2C6Models.*;
import io.wasteland.progression.era1.Era1Catalog;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era2.Era2C6Evidence.*;
import io.wasteland.progression.era2.Era2C6Engine.C6Result;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.TypedChapterRewardModels;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure semantic fixtures, NOT native event proof or runtime QA.
 * Entry: Era2C6EngineTest [workspace-relative-output-directory].
 * Reads C6-CONTENT.json and reference/full-season-candidate.json from the working directory.
 * No commands, network or server API are invoked by this test.
 */
public final class Era2C6EngineTest {
    private static final UUID A = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID B = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID OUT = UUID.fromString("00000000-0000-4000-8000-00000000dead");
    private static final String SEASON = "TEST_ONLY_c6_engine";
    private static final String WORLD = "wasteland";
    private static final String NPC = "engineer-c6-test";
    private static int checks;
    private static CompiledC6 compiled;
    private static Era2C5Models.CompiledC5 c5;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }
    private static void code(String expected, C6Result r) {
        check(!r.credited() && expected.equals(r.code()), expected + " != " + r);
    }
    private static void ok(C6Result r) { check(r.credited(), "credit rejected: " + r); }
    private static Era2C6OpenGate.OpenProof proof() {
        return new Era2C6OpenGate.OpenProof(true, true, true, 1, 1, "SYNTHETIC TEST INPUT ONLY");
    }
    private static FacilityScope scope() { return FacilityScope.publicZone(HUB_SITE_ID); }
    private static NpcInteraction npc() {
        return new NpcInteraction(true, "营地工程师", NPC, WORLD, -50.5, 76, 34.5, -49.5, 76, 34.5);
    }
    private static SiteVisit visit(boolean coupon, boolean loaded, boolean visible, long time) {
        return new SiteVisit(WORLD, 36.5, 72, 36.5, coupon, loaded, visible, time);
    }
    private static FacilityComponent gen(String network) {
        return new FacilityComponent(MACHINE_COAL_GENERATOR, -54, 76, 34, network);
    }
    private static FacilityComponent regulator(String network) {
        return new FacilityComponent(MACHINE_ENERGY_REGULATOR, -55, 76, 34, network);
    }
    private static FacilitySnapshot facility(FacilityScope s, FacilityComponent... blocks) {
        return new FacilitySnapshot(WORLD, HUB_SITE_ID, s, List.of(blocks));
    }
    private static FacilitySnapshot hub() { return facility(scope(), gen("net-a"), regulator("net-a")); }
    private static CoalFacilityRegistration registration(UUID rep, Set<UUID> members) {
        return new CoalFacilityRegistration(WORLD, -54, 76, 34, MACHINE_COAL_GENERATOR,
                "fixed-team", rep, members, scope());
    }
    private static CoalBurnOperation operation(String id) {
        return new CoalBurnOperation(WORLD, -54, 76, 34, MACHINE_COAL_GENERATOR,
                EVENT_SOURCE, id, "COAL", 100_000L);
    }
    private static LanternPlacement light(int i) {
        return new LanternPlacement(WORLD, -57 + i, 76, 39, "LANTERN");
    }
    private static List<LanternPresence> lights() {
        List<LanternPresence> out = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            var p = light(i);
            out.add(new LanternPresence("LANTERN", p.x(), p.y(), p.z()));
        }
        return out;
    }
    private static SignoffSnapshot signoff() { return new SignoffSnapshot(WORLD, hub(), lights()); }
    private static CombatKill kill(String id, String cause, int damage, KillOrigin origin) {
        return new CombatKill(id, WORLD, "ZOMBIE", cause, 100_000L, damage, origin, 101_000L);
    }
    private static CombatKill kill(String id) { return kill(id, "ENTITY_ATTACK", 5000, KillOrigin.NATURAL); }

    /** Only prerequisite setup bypasses engines. C6 full-path test uses C6 actions throughout. */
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
            } else check(l.creditObservation(chapter, g.goalId(), A, id, remaining) == remaining, "setup observation");
        }
    }
    private static SeasonLedger beforeC6(Path path) throws Exception {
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
        return l;
    }
    private static SeasonLedger open(Path path) throws Exception {
        SeasonLedger l = beforeC6(path);
        check(Era2C6OpenGate.tryOpen(l, compiled.frozenRules(), proof()).opened(), "C6 gate");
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
        Path out = (args.length == 0 ? root.resolve("build/test-tmp/c6-engine") : root.resolve(args[0])).normalize();
        if (!out.startsWith(root) || out.equals(root)) throw new IllegalArgumentException("output must be inside workspace");
        Files.createDirectories(out);
        c5 = Era2C5Catalog.compileFromFullSeason(root.resolve("reference/full-season-candidate.json"), SEASON,
                Era2C5SiteFixture.of(WORLD, NPC, -50.5, 76, 34.5, -53.5, 76, 34.5));
        compiled = Era2C6Catalog.compile(root.resolve("C6-CONTENT.json"), root.resolve("reference/full-season-candidate.json"),
                SEASON, Era2C6SiteFixture.of(WORLD, NPC, -50.5, 76, 34.5, -53.5, 76, 34.5, 36.5, 72, 36.5));
        testFullPath(out.resolve("full.ledger"));
        testTransactions(out.resolve("transactions.ledger"));
        testEvidenceAndRestart(out.resolve("evidence.ledger"));
        testFault(out.resolve("fault.ledger"));
        System.out.println("ERA2_C6_ENGINE_TEST PASS=" + checks);
    }

    private static void testFullPath(Path path) throws Exception {
        String c5Hash = "";
        try (SeasonLedger l = beforeC6(path)) {
            try {
                new Era2C6Engine(l, TerritoryPolicy.NO_LANDCLAIM);
                throw new AssertionError("old chapter accepted as C6");
            } catch (IllegalStateException expected) { checks++; }
            c5Hash = l.frozenRules(5).orElseThrow().effectiveBindingHash();
            check(Era2C6OpenGate.tryOpen(l, compiled.frozenRules(), proof()).opened(), "open C6");
            Era2C6Engine e = new Era2C6Engine(l, TerritoryPolicy.NO_LANDCLAIM);
            check(e.frozenC6().equals(compiled.content()) && e.currentlyOpenC6Goals().size() == 2, "ledger-only content");
            Inventory inv = new Inventory();
            inv.put("COPPER_INGOT", 40);
            code("STAGE_NOT_OPEN", e.onDonate(A, "copper", 40, inv, proof()));
            check(inv.calls == 0, "early donation does not debit");
            code("UNKNOWN_GOAL", e.onDonate(A, "c5_deliver_iron_ingot", 1, inv, proof()));
            code("STAGE_NOT_OPEN", e.onVerifyFacility(A, GOAL_VERIFY_POWER_HUB, hub(), proof()));
            code("STAGE_NOT_OPEN", e.onCoalGeneratorOperation(operation("early"), registration(A, Set.of(A, B)), proof()));
            code("STAGE_NOT_OPEN", e.onLanternPlacement(A, light(0), proof()));
            code("STAGE_NOT_OPEN", e.onValidCombatKill(A, kill("early"), proof()));
            code("STAGE_NOT_OPEN", e.onEngineerSignoff(A, npc(), signoff(), proof()));
            code("NOT_WHITELISTED", e.onNpcInteract(OUT, npc(), proof()));
            code("INVALID_ARGUMENT", e.onNpcInteract(A, npc(), null));
            code("NOT_MAIN_THREAD", e.onNpcInteract(A, npc(), new Era2C6OpenGate.OpenProof(false,true,true,1,1,"test")));
            code("C6_NOT_AUTHORIZED", e.onNpcInteract(A, npc(), new Era2C6OpenGate.OpenProof(true,false,true,1,1,"test")));
            code("NATIVE_DIFFICULTY_UNVERIFIED", e.onNpcInteract(A, npc(), new Era2C6OpenGate.OpenProof(true,true,false,1,1,"test")));
            code("NATIVE_DIFFICULTY_UNVERIFIED", e.onNpcInteract(A, npc(), new Era2C6OpenGate.OpenProof(true,true,true,0,1,"test")));
            code("NATIVE_DIFFICULTY_UNVERIFIED", e.onNpcInteract(A, npc(), new Era2C6OpenGate.OpenProof(true,true,true,1,0,"test")));
            code("UNREGISTERED_NPC", e.onNpcInteract(A, new NpcInteraction(false,"营地工程师",NPC,WORLD,-50.5,76,34.5,-49.5,76,34.5), proof()));
            code("UNLINKED_NPC", e.onNpcInteract(A, new NpcInteraction(true,"营地工程师","decoy",WORLD,-50.5,76,34.5,-49.5,76,34.5), proof()));
            code("PLAYER_TOO_FAR", e.onNpcInteract(A, new NpcInteraction(true,"营地工程师",NPC,WORLD,-50.5,76,34.5,-30,76,34.5), proof()));
            ok(e.onNpcInteract(A, npc(), proof()));
            code("ALREADY_CREDITED", e.onNpcInteract(B, npc(), proof()));
            code("CHUNK_NOT_LOADED", e.onVisitSignalTerminal(A, visit(false,false,true,10000), proof()));
            code("SITE_HIDDEN", e.onVisitSignalTerminal(A, visit(false,true,false,10000), proof()));
            code("COORD_COUPON_SHORTCUT", e.onVisitSignalTerminal(A, visit(true,true,true,10000), proof()));
            e.recordTeleportDestination(A, 10000, WORLD, 36.5,72,36.5);
            code("TELEPORT_ARRIVAL_GUARD", e.onVisitSignalTerminal(A, visit(false,true,true,30000), proof()));
            e.clearTeleportArrivalIfOutside(A, WORLD, 60,72,36.5);
            code("TELEPORT_SHORTCUT", e.onVisitSignalTerminal(A, visit(false,true,true,12000), proof()));
            ok(e.onVisitSignalTerminal(A, visit(false,true,true,16000), proof()));
            check(l.currentActiveStage(6) == 2, "stage2");
            var copper = e.onDonate(A, "copper", 40, inv, proof());
            ok(copper);
            check(copper.delta() == 32 && inv.stock.get("COPPER_INGOT") == 8, "exact copper clamp");
            code("STAGE_NOT_OPEN", e.onDonate(A, "copper", 1, inv, proof()));
            Map<String,Integer> supplies = Map.of("REDSTONE",32,"GOLD_INGOT",12,"LANTERN",16,"GLASS",24);
            for (var supply : supplies.entrySet()) {
                inv.put(supply.getKey(), supply.getValue());
                ok(e.onDonate(A, supply.getKey(), null, inv, proof()));
                check(inv.stock.get(supply.getKey()) == 0, "exact material debit");
            }
            check(l.currentActiveStage(6) == 3, "five donations advance to stage3");
            ok(e.onVerifyFacility(A, GOAL_VERIFY_POWER_HUB, hub(), proof()));
            var reg = registration(A, Set.of(A,B));
            ok(e.onCoalGeneratorOperation(operation("coal-1"), reg, proof()));
            code("DUPLICATE_OPERATION", e.onCoalGeneratorOperation(operation("coal-1"), reg, proof()));
            for (int n = 2; n <= 6; n++) check(e.enqueueAsyncCoalOperation(operation("coal-" + n)), "enqueue");
            check(l.goalCount(6, GOAL_TEAM_COAL_GEN_ORDER) == 1, "async queue never writes ledger");
            var results = e.processPendingCoalOperations(Map.of(reg.facilityKey(), reg), proof());
            check(results.size() == 5 && results.stream().allMatch(C6Result::credited), "main-thread drain");
            check(e.pendingCoalOperationCount() == 0 && l.goalCount(6, GOAL_TEAM_COAL_GEN_ORDER) == 6, "six operations");
            for (int n = 0; n < 8; n++) ok(e.onLanternPlacement(A, light(n), proof()));
            check(l.currentActiveStage(6) == 4 && l.goalCount(6, GOAL_OPT_REDSTONE_LAMP_CHECK) == 0, "optional omission never blocks");
            code("AUTOMATED_DEATH", e.onValidCombatKill(A, kill("fall","FALL",10000,KillOrigin.NATURAL), proof()));
            code("DEFENSE_EVENT_MOB", e.onValidCombatKill(A, kill("defense","ENTITY_ATTACK",10000,KillOrigin.DEFENSE_EVENT), proof()));
            code("INSUFFICIENT_PLAYER_DAMAGE", e.onValidCombatKill(A, kill("low","PROJECTILE",4999,KillOrigin.NATURAL), proof()));
            code("INVALID_KILL_CAUSE", e.onValidCombatKill(A, kill("unknown","UNKNOWN",10000,KillOrigin.NATURAL), proof()));
            code("STALE_COMBAT_RECORD", e.onValidCombatKill(A, new CombatKill("stale",WORLD,"ZOMBIE","ENTITY_ATTACK",1,10000,KillOrigin.NATURAL,100000), proof()));
            ok(e.onValidCombatKill(A, kill("kill-1"), proof()));
            code("DUPLICATE_KILL", e.onValidCombatKill(B, kill("kill-1"), proof()));
            for (int n = 2; n <= 11; n++) ok(e.onValidCombatKill(A, kill("kill-" + n), proof()));
            code("PREREQUISITES_INCOMPLETE", e.onEngineerSignoff(A, npc(), signoff(), proof()));
            ok(e.onValidCombatKill(A, kill("kill-12"), proof()));
            code("MISSING_FACILITY_COMPONENTS", e.onEngineerSignoff(A, npc(), new SignoffSnapshot(WORLD,facility(scope(),gen("net-a")),lights()), proof()));
            code("NETWORK_MISMATCH", e.onEngineerSignoff(A, npc(), new SignoffSnapshot(WORLD,facility(scope(),gen("a"),regulator("b")),lights()), proof()));
            var removed = light(0);
            code("REMOVAL_NO_REFRESH", e.onLanternRemoval(A, new LanternRemoval(WORLD,removed.x(),removed.y(),removed.z(),"LANTERN"), proof()));
            List<LanternPresence> missing = new ArrayList<>(lights());
            missing.set(0, new LanternPresence("LANTERN", -57,76,40));
            code("LANTERNS_NOT_PRESENT", e.onEngineerSignoff(A, npc(), new SignoffSnapshot(WORLD,hub(),missing), proof()));
            var done = e.onEngineerSignoff(A, npc(), signoff(), proof());
            ok(done);
            check(done.chapterCompleted() && l.isChapterCompleted(6), "atomic final signoff");
            check(l.frozenRules(7).isEmpty() && l.trackedChapters().equals(List.of(1,2,3,4,5,6)), "no C7");
            check(c5Hash.equals(l.frozenRules(5).orElseThrow().effectiveBindingHash()), "C5 hashes unchanged");
            check(l.frozenRules(6).orElseThrow().sharedPool().isEmpty() && l.receiptItems(6,A).isEmpty(), "empty C6 rewards");
            check(l.choiceReceipt(6,A).isEmpty() && l.mementoReceipt(6,A).isEmpty() && l.bonusReceipt(6,A).isEmpty(), "no typed rewards");
            var scores = l.settledScoresForChapter(6);
            check(scores.get(A) != null && scores.get(A).compareTo(
                    new TypedChapterRewardModels.RationalScore(BigInteger.valueOf(100), BigInteger.ONE)) == 0, "solo actor score 100");
            check(!scores.containsKey(B), "member B never guessed as operator");
            code("CHAPTER_NOT_OPEN", e.onEngineerSignoff(A, npc(), signoff(), proof()));
        }
        try (SeasonLedger l = SeasonLedger.openExisting(path, SEASON)) {
            Era2C6Engine e = new Era2C6Engine(l, TerritoryPolicy.NO_LANDCLAIM);
            check(l.isChapterCompleted(6) && e.currentlyOpenC6Goals().isEmpty(), "completed cold restart");
            check(c5Hash.equals(l.frozenRules(5).orElseThrow().effectiveBindingHash()) && l.frozenRules(7).isEmpty(), "cold hashes/no C7");
            check(e.frozenC6().equals(compiled.content()), "cold ledger-only frozen content");
            var scores = l.settledScoresForChapter(6);
            check(scores.get(A) != null && scores.get(A).compareTo(
                    new TypedChapterRewardModels.RationalScore(BigInteger.valueOf(100), BigInteger.ONE)) == 0
                    && !scores.containsKey(B), "cold scores/attribution preserved");
            code("CHAPTER_NOT_OPEN", e.onEngineerSignoff(A, npc(), signoff(), proof()));
        }
    }

    private static void testTransactions(Path path) throws Exception {
        String pending;
        try (SeasonLedger l = open(path)) {
            Era2C6Engine e = new Era2C6Engine(l, TerritoryPolicy.NO_LANDCLAIM);
            completeThrough(l,6,1);
            Inventory inv = new Inventory();
            inv.put("COPPER_INGOT",64);
            code("INVALID_AMOUNT", e.onDonate(A,"copper",0,inv,proof()));
            l.setPaused(true);
            code("LEDGER_BLOCKED", e.onDonate(A,"copper",32,inv,proof()));
            check(inv.calls == 0, "pause/invalid does not debit");
            l.setPaused(false);
            inv.abort = true;
            code("DEBIT_ABORTED", e.onDonate(A,"copper",32,inv,proof()));
            check(l.pendingDonationTx().isEmpty() && inv.stock.get("COPPER_INGOT") == 64, "abort releases reserve");
            inv.uncertain = true;
            code("UNCERTAIN_PENDING", e.onDonate(A,"copper",32,inv,proof()));
            pending = l.pendingDonationTx().orElseThrow().txId();
            code("LEDGER_BLOCKED", e.onDonate(A,"copper",32,inv,proof()));
            check(inv.stock.get("COPPER_INGOT") == 32 && l.goalCount(6,GOAL_DELIVER_COPPER_INGOT) == 0, "uncertainty no retry/credit");
            code("NOT_FOUND", e.reconcilePendingDonation("wrong",true));
        }
        try (SeasonLedger l = SeasonLedger.openExisting(path,SEASON)) {
            Era2C6Engine e = new Era2C6Engine(l,TerritoryPolicy.NO_LANDCLAIM);
            check(l.pendingDonationTx().orElseThrow().txId().equals(pending), "pending survives cold start");
            ok(e.reconcilePendingDonation(pending,true));
            check(l.goalCount(6,GOAL_DELIVER_COPPER_INGOT) == 32 && l.pendingDonationTx().isEmpty(), "exact audited commit");
            code("NOT_FOUND", e.reconcilePendingDonation(pending,true));
            l.reserveDonationTx("audit-false",6,GOAL_DELIVER_REDSTONE,A,4).orElseThrow();
            ok(e.reconcilePendingDonation("audit-false",false));
            check(l.goalCount(6,GOAL_DELIVER_REDSTONE) == 0, "not debited reconciliation never credits");
            Inventory inv = new Inventory();
            inv.put("GOLD_INGOT",20);
            var part = e.onDonate(A,"gold",5,inv,proof());
            ok(part);
            check(part.delta() == 5 && inv.stock.get("GOLD_INGOT") == 15, "partial exact");
            var rest = e.onDonate(A,"gold",null,inv,proof());
            ok(rest);
            check(rest.delta() == 7 && inv.stock.get("GOLD_INGOT") == 8 && l.goalCount(6,GOAL_DELIVER_GOLD_INGOT) == 12, "auto remaining");
            l.reserveDonationTx("outsider",6,GOAL_DELIVER_REDSTONE,OUT,4).orElseThrow();
            code("NON_WHITELISTED_PLAYER", e.reconcilePendingDonation("outsider",true));
            check(l.resolveDonationTx("outsider",false), "cleanup synthetic outsider reservation");
        }
    }

    private static void testEvidenceAndRestart(Path path) throws Exception {
        TerritoryPolicy territory = (w,x,y,z,p) -> B.equals(p) ? FacilityScope.foreignClaim() : FacilityScope.unclaimed();
        try (SeasonLedger l = open(path)) {
            completeThrough(l,6,2);
            Era2C6Engine e = new Era2C6Engine(l,territory);
            code("LICENSE_UNVERIFIED", e.onVerifyFacility(B,GOAL_VERIFY_POWER_HUB,hub(),proof()));
            code("INVALID_SCOPE", e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,facility(FacilityScope.foreignClaim(),gen("a"),regulator("a")),proof()));
            code("LICENSE_UNVERIFIED", e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,facility(FacilityScope.ownClaim("claim"),gen("a"),regulator("a")),proof()));
            code("NETWORK_UNVERIFIED", e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,facility(scope(),gen(""),regulator("")),proof()));
            code("NETWORK_MISMATCH", e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,facility(scope(),gen("a"),regulator("b")),proof()));
            code("DUPLICATE_COMPONENT_POSITION", e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,facility(scope(),gen("a"),new FacilityComponent(MACHINE_ENERGY_REGULATOR,-54,76,34,"a")),proof()));
            code("OUTSIDE_HUB", e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,facility(scope(),gen("a"),new FacilityComponent(MACHINE_ENERGY_REGULATOR,0,76,34,"a")),proof()));
            code("SITE_MISMATCH", e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,new FacilitySnapshot(WORLD,SIGNAL_TERMINAL_SITE_ID,scope(),hub().components()),proof()));
            ok(e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,hub(),proof()));
            code("ALREADY_CREDITED", e.onVerifyFacility(A,GOAL_VERIFY_POWER_HUB,hub(),proof()));
            var lamp = new FacilityComponent("REDSTONE_LAMP",-51,76,35,"");
            code("MISSING_FACILITY_COMPONENTS", e.onVerifyFacility(A,GOAL_OPT_REDSTONE_LAMP_CHECK,facility(scope(),lamp),proof()));
            ok(e.onVerifyFacility(A,GOAL_OPT_REDSTONE_LAMP_CHECK,facility(scope(),lamp,new FacilityComponent("REDSTONE_LAMP",-52,76,35,"")),proof()));
            var reg = registration(A,Set.of(A,B));
            code("TEAM_OWNERSHIP_UNVERIFIED", e.onCoalGeneratorOperation(operation("bad"),null,proof()));
            code("TEAM_OWNERSHIP_UNVERIFIED", e.onCoalGeneratorOperation(operation("bad"),registration(A,Set.of(B)),proof()));
            code("NON_WHITELISTED_PARTICIPANT", e.onCoalGeneratorOperation(operation("bad"),registration(OUT,Set.of(OUT)),proof()));
            code("UNAUTHORIZED_TEAM_MEMBER", e.onCoalGeneratorOperation(operation("bad"),registration(A,Set.of(A,OUT)),proof()));
            code("LICENSE_UNVERIFIED", e.onCoalGeneratorOperation(operation("bad"),registration(B,Set.of(B)),proof()));
            code("FACILITY_MISMATCH", e.onCoalGeneratorOperation(operation("bad"),new CoalFacilityRegistration(WORLD,-53,76,34,MACHINE_COAL_GENERATOR,"team",A,Set.of(A),scope()),proof()));
            var wrongFuel = new CoalBurnOperation(WORLD,-54,76,34,MACHINE_COAL_GENERATOR,EVENT_SOURCE,"bad-fuel","DIRT",100000);
            check(!e.enqueueAsyncCoalOperation(wrongFuel) && !e.enqueueAsyncCoalOperation(null), "queue rejects wrong/empty evidence");
            code("INVALID_MACHINE_EVIDENCE", e.onCoalGeneratorOperation(wrongFuel,reg,proof()));
            var p = light(0);
            code("WRONG_ITEM", e.onLanternPlacement(A,new LanternPlacement(WORLD,p.x(),p.y(),p.z(),"TORCH"),proof()));
            code("FOREIGN_PRIVATE_CLAIM", e.onLanternPlacement(B,p,proof()));
            code("OUTSIDE_HUB", e.onLanternPlacement(A,new LanternPlacement(WORLD,0,76,34,"LANTERN"),proof()));
            ok(e.onLanternPlacement(A,p,proof()));
            code("DUPLICATE_POSITION", e.onLanternPlacement(A,p,proof()));
            code("REMOVAL_NO_REFRESH", e.onLanternRemoval(A,new LanternRemoval(WORLD,p.x(),p.y(),p.z(),"LANTERN"),proof()));
            check(l.goalCount(6,GOAL_PLACE_CAMP_LIGHTS) == 1, "dismantle never refunds");
            code("DUPLICATE_POSITION", e.onLanternPlacement(A,p,proof()));
            ok(e.onLanternPlacement(A,light(1),proof()));
            check(l.currentActiveStage(6) == 3 && l.goalCount(6,GOAL_PLACE_CAMP_LIGHTS) == 2, "two unique positions");
            ok(e.onCoalGeneratorOperation(operation("persist-op-1"),reg,proof()));
            check(l.goalCount(6,GOAL_TEAM_COAL_GEN_ORDER) == 1, "power persisted once");
        }
        try (SeasonLedger l = SeasonLedger.openExisting(path,SEASON)) {
            Era2C6Engine e = new Era2C6Engine(l,territory);
            check(l.currentActiveStage(6) == 3 && l.goalCount(6,GOAL_VERIFY_POWER_HUB) == 1
                    && l.goalCount(6,GOAL_OPT_REDSTONE_LAMP_CHECK) == 1
                    && l.goalCount(6,GOAL_TEAM_COAL_GEN_ORDER) == 1
                    && l.goalCount(6,GOAL_PLACE_CAMP_LIGHTS) == 2, "mid-chapter cold counts");
            check(e.frozenC6().equals(compiled.content()), "cold engine decodes ledger only");
            var p = light(0);
            code("DUPLICATE_POSITION", e.onLanternPlacement(A,p,proof()));
            check(l.goalCount(6,GOAL_PLACE_CAMP_LIGHTS) == 2, "position dedup survives cold restart");
            var reg = registration(A,Set.of(A,B));
            code("DUPLICATE_OPERATION", e.onCoalGeneratorOperation(operation("persist-op-1"),reg,proof()));
            check(l.goalCount(6,GOAL_TEAM_COAL_GEN_ORDER) == 1, "operation dedup survives cold restart");
            ok(e.onCoalGeneratorOperation(operation("persist-op-2"),reg,proof()));
            ok(e.onLanternPlacement(A,light(2),proof()));
            check(l.goalCount(6,GOAL_TEAM_COAL_GEN_ORDER) == 2 && l.goalCount(6,GOAL_PLACE_CAMP_LIGHTS) == 3, "new evidence proceeds after cold restart");
        }
    }

    private static void testFault(Path path) throws Exception {
        try (SeasonLedger l = open(path)) {
            Era2C6Engine e = new Era2C6Engine(l,TerritoryPolicy.NO_LANDCLAIM);
            l.setFaultHook((point,file) -> {
                if (point == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) throw new IOException("TEST_C6_FAULT");
            });
            code("LEDGER_FAULT", e.onNpcInteract(A,npc(),proof()));
            check(l.goalCount(6,GOAL_NPC_BRIEF) == 0, "fault never reports credit");
        }
        try (SeasonLedger l = SeasonLedger.openExisting(path,SEASON)) {
            Era2C6Engine e = new Era2C6Engine(l,TerritoryPolicy.NO_LANDCLAIM);
            ok(e.onNpcInteract(A,npc(),proof()));
        }
    }
}
