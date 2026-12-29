package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1C1Engine.*;
import io.wasteland.progression.era1.Era1C4WiringPolicy.*;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.CanonicalKV;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Pure-Java policy / ledger hardening regression for task 36 C4 native wiring.
 * Root performs actual javac + Paper/non-OP QA; this class claims no runtime execution by itself.
 */
public final class Era1NativeC4WiringTest {
    private static int pass = 0;

    private static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID QA2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID OUTSIDER = UUID.fromString("00000000-0000-4000-8000-00000000dead");
    private static final String WORLD = "wasteland";
    private static final String BOUND_TERMINAL_ID = "terminal-qa-0001";
    private static final String DEFENSE_GOAL = Era1C4Engine.GOAL_DEFENSE_HOLD;
    private static final String EVENT_ID = "00000000-0000-4000-8000-000000000501";

    private static final Era1Manifest SYNTHETIC = syntheticManifest();
    private static final CompiledEra1Bundle SYNTHETIC_BUNDLE = Era1Compiler.compile(SYNTHETIC);

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        pass++;
    }

    private static void expectCorrupt(Path path, String message) throws Exception {
        try (SeasonLedger ignored = SeasonLedger.openExisting(path, SYNTHETIC.seasonId())) {
            throw new AssertionError("FAIL: expected CORRUPT but reopened: " + message);
        } catch (DurableCanonicalStore.StoreException ex) {
            check(ex.reason() == DurableCanonicalStore.Reason.CORRUPT, message + " reason=" + ex.reason());
        }
    }

    public static void main(String[] args) throws Exception {
        Path tmpDir = args.length > 0 ? Path.of(args[0]) : Path.of("build", "test-tmp", "era1c4wiring");
        Files.createDirectories(tmpDir);
        testNativeSeamVisibility();
        testWiringPolicyParsersAndAnchorProof();
        testTeamOwnershipPolicy();
        testRewardPromptPolicy();
        testSharedDefenseLedgerStrictAndEventDedupKey(tmpDir.resolve("ledger-hardening"));
        System.out.println("ERA1_NATIVE_C4_WIRING_TEST PASS=" + pass);
    }

    private static void testNativeSeamVisibility() throws Exception {
        Class<?> service = Class.forName("io.wasteland.progression.NativeEra1C1Service", false,
                Era1NativeC4WiringTest.class.getClassLoader());
        for (String name : List.of("handleNativeC4DefenseReceipt", "bindC4DefenseAuthority",
                "bindC4MachineSource", "acceptC4AsyncMachineSnapshot", "injectC4EraTransitionAdapter",
                "recoverPendingC4EraAdvanceRequest", "c4Engine")) {
            var method = Arrays.stream(service.getDeclaredMethods()).filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
            int modifiers = method.getModifiers();
            check(!java.lang.reflect.Modifier.isPublic(modifiers)
                    && !java.lang.reflect.Modifier.isProtected(modifiers), "Root seam not publicly exposed: " + name);
        }
        check(Era1C4WiringPolicy.expectedFrozenSites(SYNTHETIC.siteRegistry()), "authorized frozen fixture sites");
        Map<String, SiteRef> moved = new HashMap<>(SYNTHETIC.siteRegistry());
        moved.put(Era1C4Engine.NPC_TERMINAL_SITE_ID, new SiteRef(Era1C4Engine.NPC_TERMINAL_SITE_ID,
                "moved", SiteStatus.FIXED_NPC, WORLD, 37.5, 72.0, 36.5));
        check(!Era1C4WiringPolicy.expectedFrozenSites(moved), "mismatched frozen terminal rejected without rewriting");
    }

    // ------------------------------------------------------------------ fixtures

    private static Era1Manifest syntheticManifest() {
        return Era1Catalog.buildTestOnlySyntheticManifest(
                "TEST_ONLY_era1_c4_wiring", 1,
                WORLD, WORLD,
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0,
                84.0, 64.0, 39.0,
                1020.0, 70.0, 1020.0);
    }

    private static SeasonLedger openC4Ledger(Path path) throws Exception {
        Files.createDirectories(path.toAbsolutePath().getParent());
        SeasonLedger ledger = SeasonLedger.createNew(path, SYNTHETIC.seasonId(), SYNTHETIC_BUNDLE.frozenRulesFor(1));
        try {
            for (int ch = 1; ch <= 3; ch++) {
                if (ch > 1) ledger.openChapter(SYNTHETIC_BUNDLE.frozenRulesFor(ch));
                completeMandatoryThroughStage(ledger, ch, Integer.MAX_VALUE);
            }
            ledger.openChapter(SYNTHETIC_BUNDLE.frozenRulesFor(4));
            return ledger;
        } catch (RuntimeException | Error ex) {
            ledger.close();
            throw ex;
        }
    }

    private static void completeMandatoryThroughStage(SeasonLedger ledger, int chapter, int lastStage) {
        FrozenChapterRules rules = ledger.frozenRules(chapter).orElseThrow();
        for (GoalSpec goal : rules.goals()) {
            if (!goal.mandatory() || goal.stageIndex() > lastStage) continue;
            int remaining = goal.target() - ledger.goalCount(chapter, goal.goalId());
            if (remaining <= 0) continue;
            if (goal.isHybridGoal()) {
                int guard = 0;
                while (ledger.goalCount(chapter, goal.goalId()) < goal.target() && guard++ < 1024) {
                    ledger.creditHybridKill(chapter, goal.goalId(), QA1,
                            "setup:hybrid:" + chapter + ":" + goal.goalId() + ":" + guard, "entity_attack");
                }
            } else if (goal.requiresSideEffectTx()) {
                String txId = "setup:donate:" + chapter + ":" + goal.goalId();
                ledger.reserveDonationTx(txId, chapter, goal.goalId(), QA1, remaining).orElseThrow();
                check(ledger.resolveDonationTx(txId, true), "setup donation resolve " + goal.goalId());
            } else {
                int credited = ledger.creditObservation(chapter, goal.goalId(), QA1,
                        "setup:obs:" + chapter + ":" + goal.goalId(), remaining);
                check(credited == remaining, "setup observation credit " + goal.goalId());
            }
        }
        if (lastStage == Integer.MAX_VALUE) {
            check(ledger.isChapterCompleted(chapter), "setup chapter completed " + chapter);
        }
    }

    private static SeasonDefenseReceipt receipt(
            String eventId,
            String goalId,
            String siteId,
            String world,
            Set<UUID> participants,
            Map<UUID, UUID> kills,
            int waves,
            int perWave) {
        return new SeasonDefenseReceipt(UUID.fromString(eventId), goalId, siteId, world,
                "lease-ok", 1_000_000L, 1_120_000L, participants, kills, waves, perWave, false);
    }

    // ------------------------------------------------------------------ 1. pure wiring policy

    private static void testWiringPolicyParsersAndAnchorProof() {
        AnchorSpec dock = Era1C4WiringPolicy.parseAnchor("BARREL,84,64,39");
        check(dock != null && "BARREL".equals(dock.material()) && dock.x() == 84 && dock.y() == 64 && dock.z() == 39,
                "parse BARREL anchor");
        check(Era1C4WiringPolicy.parseAnchor(null) == null, "null anchor rejected");
        check(Era1C4WiringPolicy.parseAnchor("BARREL,84,64") == null, "short anchor rejected");
        check(Era1C4WiringPolicy.parseAnchor("BARREL,84,64,x") == null, "non-int anchor rejected");
        check(Era1C4WiringPolicy.parseAnchor("AIR,84,64,39") == null, "air-like/wrong material rejected");

        check(Era1C4WiringPolicy.checkAnchor(true, dock,
                new AnchorObservation(true, "BARREL", 84, 64, 39)) == AnchorCheck.OK, "dock BARREL loaded proof OK");
        AnchorSpec stoneDock = Era1C4WiringPolicy.parseAnchor("STONE,84,64,39");
        check(Era1C4WiringPolicy.checkAnchor(true, stoneDock,
                new AnchorObservation(true, "STONE", 84, 64, 39)) == AnchorCheck.DOCK_REQUIRES_BARREL,
                "dock configured non-BARREL rejected");
        AnchorSpec camp = Era1C4WiringPolicy.parseAnchor("CHEST,59,62,43");
        check(Era1C4WiringPolicy.checkAnchor(false, camp,
                new AnchorObservation(true, "CHEST", 59, 62, 43)) == AnchorCheck.OK, "camp configured anchor OK");
        check(Era1C4WiringPolicy.checkAnchor(false, camp,
                new AnchorObservation(true, "OAK_PLANKS", 59, 62, 43)) == AnchorCheck.MATERIAL_MISMATCH,
                "arbitrary different block is not accepted as configured historical marker");
        check(Era1C4WiringPolicy.checkAnchor(false, camp,
                new AnchorObservation(false, "CHEST", 59, 62, 43)) == AnchorCheck.CHUNK_NOT_LOADED,
                "unloaded chunk landmark rejected without loading");
        check(Era1C4WiringPolicy.checkAnchor(false, camp,
                new AnchorObservation(true, "AIR", 59, 62, 43)) == AnchorCheck.MISSING_BLOCK,
                "air anchor rejected");
        check(Era1C4WiringPolicy.checkAnchor(false, camp,
                new AnchorObservation(true, "CHEST", 60, 62, 43)) == AnchorCheck.COORD_MISMATCH,
                "observed coordinate mismatch rejected");

        int[] relay = Era1C4WiringPolicy.parseCoordTriple("1050,70,1050");
        check(relay != null && relay[0] == 1050 && relay[1] == 70 && relay[2] == 1050, "parse relay anchor");
        check(Era1C4WiringPolicy.parseCoordTriple("1050,70") == null, "malformed relay anchor rejected");
        SiteRef frozenRelay = new SiteRef("TEST_ONLY_C4_RELAY_FACILITY", "relay", SiteStatus.TEST_ONLY_SYNTHETIC,
                WORLD, 1050.0, 70.0, 1050.0);
        check(Era1C4WiringPolicy.relayAnchorMatchesFrozenSite(relay, frozenRelay), "relay anchor matches frozen site");
        check(!Era1C4WiringPolicy.relayAnchorMatchesFrozenSite(new int[]{1051, 70, 1050}, frozenRelay),
                "relay anchor mismatch rejected");
        check(Era1C4WiringPolicy.isAllowedRelayAnchorBlock("CRAFTING_TABLE")
                        && Era1C4WiringPolicy.isAllowedRelayAnchorBlock("FURNACE")
                        && Era1C4WiringPolicy.isAllowedRelayAnchorBlock("BARREL"),
                "relay anchor block set");
        check(!Era1C4WiringPolicy.isAllowedRelayAnchorBlock("STONE"), "non-component relay anchor block rejected");

        TeamFacilitySpec facility = Era1C4WiringPolicy.parseTeamFacility(
                "wasteland,1060,70,1060,ELECTRIC_FURNACE,team-qa");
        check(facility != null && facility.x() == 1060 && facility.y() == 70 && facility.z() == 1060
                        && "ELECTRIC_FURNACE".equals(facility.machineId()) && "team-qa".equals(facility.teamId()),
                "parse QA team facility");
        check(Era1C4WiringPolicy.parseTeamFacility("wasteland,1060,70,1060,ELECTRIC_FURNACE") == null,
                "incomplete team facility rejected");
        check(Era1C4WiringPolicy.parseTeamFacility("wasteland,1,2,3,electric_furnace,team") == null,
                "invalid machine id token rejected");

        Set<UUID> members = Era1C4WiringPolicy.parseUuidList(QA1 + "," + QA2);
        check(members != null && members.size() == 2 && members.contains(QA1) && members.contains(QA2),
                "parse team member UUIDs");
        check(Era1C4WiringPolicy.parseUuidList("not-a-uuid") == null, "malformed member UUID rejected");
        check(Era1C4WiringPolicy.parseUuidList("") == null, "empty member list rejected");

        check("landmark_p1_dock_barrel".equals(Era1C4WiringPolicy.resolveReconNode("dock")), "dock alias");
        check("landmark_p1_east_camp_a".equals(Era1C4WiringPolicy.resolveReconNode("camp_a")), "camp_a alias");
        check("landmark_p1_east_camp_b".equals(Era1C4WiringPolicy.resolveReconNode("camp_b")), "camp_b alias");
        check(Era1C4WiringPolicy.resolveReconNode("evil") == null, "unknown recon node rejected");
    }

    private static void testTeamOwnershipPolicy() {
        TeamFacilitySpec facility = Era1C4WiringPolicy.parseTeamFacility(
                "wasteland,1060,70,1060,ELECTRIC_FURNACE,team-qa");
        TerritoryPolicy sameClaim = (world, x, y, z, player) -> {
            if (!WORLD.equals(world) || x < 1055 || x > 1065 || z < 1055 || z > 1065) return FacilityScope.unclaimed();
            return (QA1.equals(player) || QA2.equals(player)) ? FacilityScope.ownClaim("qa1:relay") : FacilityScope.foreignClaim();
        };
        check(Era1C4WiringPolicy.sameOwnedClaimForAll(sameClaim, facility, QA1, Set.of(QA1, QA2)),
                "team representative and member in same real claim accepted");
        TerritoryPolicy foreignMember = (world, x, y, z, player) -> QA1.equals(player)
                ? FacilityScope.ownClaim("qa1:relay") : FacilityScope.foreignClaim();
        check(!Era1C4WiringPolicy.sameOwnedClaimForAll(foreignMember, facility, QA1, Set.of(QA1, QA2)),
                "foreign member rejected");
        TerritoryPolicy unclaimed = (world, x, y, z, player) -> FacilityScope.unclaimed();
        check(!Era1C4WiringPolicy.sameOwnedClaimForAll(unclaimed, facility, QA1, Set.of(QA1)),
                "unclaimed team facility rejected");
        TerritoryPolicy differentClaims = (world, x, y, z, player) -> QA1.equals(player)
                ? FacilityScope.ownClaim("qa1:a") : FacilityScope.ownClaim("qa2:b");
        check(!Era1C4WiringPolicy.sameOwnedClaimForAll(differentClaims, facility, QA1, Set.of(QA1, QA2)),
                "different claim ids rejected");
        check(!Era1C4WiringPolicy.sameOwnedClaimForAll(sameClaim, facility, QA1, Set.of(QA2)),
                "representative not in explicit members rejected");
    }

    private static void testRewardPromptPolicy() {
        check(Era1C4WiringPolicy.completedRewardHint(4,
                        true, false, false, false, false, false, true, true) == CompletedRewardHint.SELECTED_CLAIM_DONE,
                "C4 claimed selectable reward never induces another claim");
        check(Era1C4WiringPolicy.completedRewardHint(3,
                        true, false, false, false, false, false, true, true) == CompletedRewardHint.SELECTED_CLAIM_DONE,
                "C3 minimal compatibility: claimed choice never induces another claim");
        check(Era1C4WiringPolicy.completedRewardHint(4,
                        false, false, false, false, false, false, true, true) == CompletedRewardHint.SELECTED_CLAIM_DONE,
                "C4 all-claimed still reports selected claim done");
        check(Era1C4WiringPolicy.completedRewardHint(4,
                        false, false, false, false, true, false, false, true) == CompletedRewardHint.RECONCILE_PENDING,
                "in-flight reward asks for reconciliation");
        check(Era1C4WiringPolicy.completedRewardHint(4,
                        false, true, false, false, false, false, false, true) == CompletedRewardHint.CLAIM_AVAILABLE,
                "unclaimed available choice still offers /wq rewards");
        check(Era1C4WiringPolicy.completedRewardHint(4,
                        false, false, false, false, false, false, false, false) == CompletedRewardHint.ALREADY_CLAIMED,
                "no remaining reward is already claimed");
        check(Era1C4WiringPolicy.completedRewardHint(2,
                        true, false, false, false, false, false, true, true) == CompletedRewardHint.CLAIM_AVAILABLE,
                "C2 legacy pool availability still shows claim prompt");
    }

    // ------------------------------------------------------------------ 2. shared ledger hardening + eventDedupKey

    private static void testSharedDefenseLedgerStrictAndEventDedupKey(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path path = dir.resolve("hardening.ledger");
        String eventUuid = EVENT_ID;

        try (SeasonLedger ledger = openC4Ledger(path)) {
            completeMandatoryThroughStage(ledger, 4, 2);
            check(ledger.currentActiveStage(4) == 3, "defense stage3 ready");
            Era1C4Engine engine = new Era1C4Engine(ledger, TerritoryPolicy.NO_LANDCLAIM, BOUND_TERMINAL_ID);

            Map<UUID, UUID> oneQa1Kill = new LinkedHashMap<>();
            for(int i=0;i<4;i++) oneQa1Kill.put(new UUID(0x1111L, 0x2222L+i), QA1);
            SeasonDefenseReceipt wrongChapter = receipt(
                    "00000000-0000-4000-8000-000000000601", "c1_patrol_clear",
                    engine.expectedDefenseSiteId(), WORLD, Set.of(QA1), oneQa1Kill, 2, 2);
            check(ledger.creditSharedDefenseContribution(1, wrongChapter) == 0,
                    "shared defense path refuses non-C4 chapter");
            SeasonDefenseReceipt wrongGoal = receipt(
                    "00000000-0000-4000-8000-000000000602", Era1C4Engine.GOAL_OPT_ZERO_CORE_DAMAGE,
                    engine.expectedDefenseSiteId(), WORLD, Set.of(QA1), oneQa1Kill, 2, 2);
            check(ledger.creditSharedDefenseContribution(4, wrongGoal) == 0,
                    "shared defense path refuses non-c4_defense_hold C4 target");
            Map<UUID, UUID> outsiderKill = new LinkedHashMap<>();
            for(int i=0;i<4;i++) outsiderKill.put(new UUID(0x3333L, 0x4444L+i), OUTSIDER);
            SeasonDefenseReceipt outsider = receipt(
                    "00000000-0000-4000-8000-000000000603", DEFENSE_GOAL,
                    engine.expectedDefenseSiteId(), WORLD, Set.of(OUTSIDER), outsiderKill, 2, 2);
            check(ledger.creditSharedDefenseContribution(4, outsider) == 0,
                    "ledger refuses non-QA participant even without engine pre-check");
            SeasonDefenseReceipt mixedQa = receipt(
                    "00000000-0000-4000-8000-000000000604", DEFENSE_GOAL,
                    engine.expectedDefenseSiteId(), WORLD, Set.of(QA1, OUTSIDER), oneQa1Kill, 2, 2);
            check(ledger.creditSharedDefenseContribution(4, mixedQa) == 0,
                    "ledger refuses receipt whose declared participants include outsider");
            check(ledger.goalCount(4, DEFENSE_GOAL) == 0, "invalid ledger attempts set zero progress");

            check(ledger.eventDedupKey("wiring-obs-1").isEmpty(), "unknown event dedup key is empty");
            check(!ledger.hasEventDedupKey("wiring-obs-1"), "unknown event dedup boolean false");

            Map<UUID, UUID> kills = new LinkedHashMap<>();
            for (int i = 0; i < 3; i++) kills.put(new UUID(0xA000L + i, 0xB000L + i), QA1);
            kills.put(new UUID(0xA100L, 0xB100L), QA2);
            Era1C4Engine.DefenseReceiptAuthority authority = r -> "lease-ok".equals(r.leaseId());
            // Synthetic receipt exists only in this pure test, never in native service code.
            SeasonDefenseReceipt validWithLease = new SeasonDefenseReceipt(
                    UUID.fromString(eventUuid), DEFENSE_GOAL, engine.expectedDefenseSiteId(), WORLD,
                    "lease-ok", 1_000_000L, 1_120_000L, Set.of(QA1, QA2), kills, 2, 2, false);
            check(validWithLease.eventDedupKey().equals("c4:defense:" + DEFENSE_GOAL + ":" + eventUuid),
                    "receipt read-only eventDedupKey preserves existing raw key format");
            var outcome = engine.onDefenseSuccess(validWithLease, authority);
            check(outcome.main().credited(), "valid root-controlled defense credited");
            Map<UUID, Integer> weights = ledger.sharedGoalWeights(4, DEFENSE_GOAL);
            check(weights.getOrDefault(QA1, 0) == 3 && weights.getOrDefault(QA2, 0) == 1,
                    "true kill weights 3/1 persisted");
            String rawDefenseEvent = "c4:defense:" + DEFENSE_GOAL + ":" + eventUuid;
            check(ledger.eventDedupKey(rawDefenseEvent).orElse("").equals("e." + rawDefenseEvent),
                    "eventDedupKey read-only returns canonical consumed key");
            check(ledger.eventDedupKey(null).isEmpty()
                            && ledger.eventDedupKey("").isEmpty()
                            && ledger.eventDedupKey("bad key!").isEmpty()
                            && ledger.eventDedupKey("x".repeat(129)).isEmpty(),
                    "eventDedupKey enforces strict raw field bounds");
            check(!ledger.eventDedupKey("wiring-obs-1").isPresent(), "invalid observation left no dedup key");
            check(outcome.main().chapterCompleted() == false && ledger.goalCount(4, DEFENSE_GOAL) == 1,
                    "one valid defense advances main shared target exactly once");
        }

        String body = DurableCanonicalStore.readBodyReadOnly(path);
        TreeMap<String, String> base = CanonicalKV.decode(SeasonLedger.HEADER, body);
        String sharedQa1 = "shared.c4.c4_defense_hold." + QA1;
        String sharedQa2 = "shared.c4.c4_defense_hold." + QA2;
        check(base.containsKey(sharedQa1) && "3".equals(base.get(sharedQa1)), "tamper base has QA1 shared weight");

        // (a) valid reopen remains healthy
        try (SeasonLedger reopened = SeasonLedger.openExisting(path, SYNTHETIC.seasonId())) {
            Map<UUID, Integer> w = reopened.sharedGoalWeights(4, DEFENSE_GOAL);
            check(w.getOrDefault(QA1, 0) == 3 && w.getOrDefault(QA2, 0) == 1, "valid shared weights reopen");
        }

        // (b) non-QA identity in shared key -> CORRUPT
        writeTampered(dir.resolve("tamper-outsider.ledger"), base, m -> {
            String v = m.remove(sharedQa2);
            check(v != null, "base QA2 key present");
            m.put("shared.c4.c4_defense_hold." + OUTSIDER, v);
        });
        expectCorrupt(dir.resolve("tamper-outsider.ledger"), "restore rejects non-QA shared identity");

        // (c) other chapter/goal shared key -> CORRUPT
        writeTampered(dir.resolve("tamper-goal.ledger"), base, m -> {
            String v = m.remove(sharedQa2);
            m.put("shared.c4.c4_opt_zero_core_damage." + QA2, v);
        });
        expectCorrupt(dir.resolve("tamper-goal.ledger"), "restore rejects ineligible C4 shared goal");
        writeTampered(dir.resolve("tamper-chapter.ledger"), base, m -> {
            String v = m.remove(sharedQa2);
            m.put("shared.c1.c4_defense_hold." + QA2, v);
        });
        expectCorrupt(dir.resolve("tamper-chapter.ledger"), "restore rejects non-C4 shared chapter");

        // (d) individual weight out of bounds -> CORRUPT
        writeTampered(dir.resolve("tamper-weight.ledger"), base, m -> m.put(sharedQa1, "100001"));
        expectCorrupt(dir.resolve("tamper-weight.ledger"), "restore rejects individual weight > max");

        // (e) group total weight out of bounds while each key <= max -> CORRUPT
        writeTampered(dir.resolve("tamper-total.ledger"), base, m -> {
            m.put(sharedQa1, "1500");
            m.put(sharedQa2, "1500");
        });
        expectCorrupt(dir.resolve("tamper-total.ledger"), "restore rejects group weight total > max");

        // (f) mixed normal contribution on shared goal -> CORRUPT
        writeTampered(dir.resolve("tamper-mixed.ledger"), base, m ->
                m.put("contrib.c4.c4_defense_hold." + QA1, "1"));
        expectCorrupt(dir.resolve("tamper-mixed.ledger"), "restore rejects mixed normal + shared contribution");

        // (g) missing/invalid event evidence -> CORRUPT
        writeTampered(dir.resolve("tamper-noevent.ledger"), base, m -> {
            List<String> keys = new ArrayList<>();
            for (String k : m.keySet()) if (k.startsWith("e.c4:defense:c4_defense_hold:")) keys.add(k);
            check(keys.size() == 1, "base has exactly one defense event evidence key");
            m.remove(keys.get(0));
        });
        expectCorrupt(dir.resolve("tamper-noevent.ledger"), "restore rejects missing C4 defense event evidence");
        writeTampered(dir.resolve("tamper-badevent.ledger"), base, m -> {
            List<String> keys = new ArrayList<>();
            for (String k : m.keySet()) if (k.startsWith("e.c4:defense:c4_defense_hold:")) keys.add(k);
            String v = m.remove(keys.get(0));
            m.put("e.c4:defense:c4_defense_hold:not-a-uuid", v);
        });
        expectCorrupt(dir.resolve("tamper-badevent.ledger"), "restore rejects malformed event evidence UUID");
    }

    @FunctionalInterface
    private interface BodyMutation {
        void apply(TreeMap<String, String> kv);
    }

    private static void writeTampered(Path path, TreeMap<String, String> base, BodyMutation mutation) throws Exception {
        TreeMap<String, String> copy = new TreeMap<>(base);
        mutation.apply(copy);
        Files.write(path, DurableCanonicalStore.frameCanonicalBody(CanonicalKV.encode(SeasonLedger.HEADER, copy)));
    }
}

