package io.wasteland.progression.season;

import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure zero-Bukkit tests for task 34:
 * - exact SeasonDefenseReceipt contract & malformed-evidence rejection
 * - at-most-once callback gate / ACK semantics / non-ack fail-closed
 * - SeasonPluginGate opt-in & non-OP whitelist matrix
 * - SeasonDefensePolicy difficulty cap, public-core authorization, virtual core breach
 */
public final class SeasonDefenseReceiptTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void expectInvalid(String msg, Runnable r) {
        checks++;
        try {
            r.run();
            throw new AssertionError("expected rejection: " + msg);
        } catch (IllegalArgumentException | NullPointerException expected) {
            // expected
        }
    }

    private static final UUID EVENT = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID MOB_1 = UUID.fromString("22222222-2222-4222-8222-222222222221");
    private static final UUID MOB_2 = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID MOB_3 = UUID.fromString("22222222-2222-4222-8222-222222222223");
    private static final UUID MOB_4 = UUID.fromString("22222222-2222-4222-8222-222222222224");
    private static final UUID ALICE = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID BOB = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");

    private static Map<UUID, UUID> fourKills() {
        Map<UUID, UUID> kills = new LinkedHashMap<>();
        kills.put(MOB_1, ALICE);
        kills.put(MOB_2, BOB);
        kills.put(MOB_3, ALICE);
        kills.put(MOB_4, BOB);
        return kills;
    }

    private static SeasonDefenseReceipt validReceipt() {
        return new SeasonDefenseReceipt(
                EVENT, "c4_defense_hold", "qa_public_core", "wasteland", "lease-1",
                1_000L, 2_000L, Set.of(ALICE, BOB), fourKills(), 2, 2, false);
    }

    public static void main(String[] args) throws Exception {
        testReceiptContractAndDefensiveCopies();
        testReceiptRejectsMalformedEvidence();
        testReceiptDedupKey();
        testDispatcherAtMostOnceAndAckOnly();
        testDispatcherBoundedMemory();
        testGateOptInAndNonOpWhitelist();
        testPolicyDifficultyAndAdmission();
        testPolicySiteAuthorization();
        testPolicyKillAttribution();
        testReceiptShape();
        testPolicyVirtualCoreBreach();
        testPolicyLegacyCoreShortCircuit();
        System.out.println("SEASON_DEFENSE_RECEIPT_TEST_PASS checks=" + checks);
    }

    private static void testReceiptContractAndDefensiveCopies() {
        SeasonDefenseReceipt r = validReceipt();
        check(r.eventId().equals(EVENT), "eventId");
        check("c4_defense_hold".equals(r.chapterGoalId()), "chapterGoalId");
        check("qa_public_core".equals(r.siteId()), "siteId");
        check("wasteland".equals(r.world()), "world");
        check("lease-1".equals(r.leaseId()), "leaseId");
        check(r.startedAtMs() == 1_000L && r.completedAtMs() == 2_000L, "timestamps");
        check(r.participants().equals(Set.of(ALICE, BOB)), "participants");
        check(r.mobKills().equals(fourKills()), "mobKills");
        check(r.mobKills().size() == 4 && r.waves() == 2 && r.perWave() == 2, "evidence counts");
        check(!r.coreBreached(), "coreBreached");
    }

    private static void testReceiptRejectsMalformedEvidence() {
        Set<UUID> participants = new LinkedHashSet<>(List.of(ALICE, BOB));
        Map<UUID, UUID> kills = fourKills();
        SeasonDefenseReceipt r = new SeasonDefenseReceipt(EVENT, "c4_defense_hold", "site", "world", "lease",
                10L, 20L, participants, kills, 2, 2, false);
        participants.add(UUID.randomUUID());
        kills.put(UUID.randomUUID(), ALICE);
        check(r.participants().size() == 2, "participants defensively copied");
        check(r.mobKills().size() == 4, "mobKills defensively copied");
        boolean unmodifiableParticipants = false;
        try {
            r.participants().add(UUID.randomUUID());
        } catch (UnsupportedOperationException expected) {
            unmodifiableParticipants = true;
        }
        check(unmodifiableParticipants, "participants unmodifiable");
        boolean unmodifiableKills = false;
        try {
            r.mobKills().put(UUID.randomUUID(), ALICE);
        } catch (UnsupportedOperationException expected) {
            unmodifiableKills = true;
        }
        check(unmodifiableKills, "mobKills unmodifiable");

        expectInvalid("null event", () -> new SeasonDefenseReceipt(null, "g", "s", "w", "l", 1, 2, Set.of(ALICE), fourKills(), 2, 2, false));
        expectInvalid("blank goal", () -> new SeasonDefenseReceipt(EVENT, " ", "s", "w", "l", 1, 2, Set.of(ALICE), fourKills(), 2, 2, false));
        expectInvalid("blank site", () -> new SeasonDefenseReceipt(EVENT, "g", "", "w", "l", 1, 2, Set.of(ALICE), fourKills(), 2, 2, false));
        expectInvalid("blank world", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "", "l", 1, 2, Set.of(ALICE), fourKills(), 2, 2, false));
        expectInvalid("blank lease", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", " ", 1, 2, Set.of(ALICE), fourKills(), 2, 2, false));
        expectInvalid("zero start", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 0, 2, Set.of(ALICE), fourKills(), 2, 2, false));
        expectInvalid("end before start", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 5, 4, Set.of(ALICE), fourKills(), 2, 2, false));
        expectInvalid("waves zero", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE, BOB), fourKills(), 0, 2, false));
        expectInvalid("perWave zero", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE, BOB), fourKills(), 2, 0, false));
        expectInvalid("waves below old plan min", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE), Map.of(MOB_1, ALICE), 1, 1, false));
        expectInvalid("waves above old plan max", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE, BOB), fourKills(), 5, 2, false));
        expectInvalid("perWave above old plan max", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE, BOB), fourKills(), 2, 7, false));
        expectInvalid("duration over TTL", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 241_001, Set.of(ALICE, BOB), fourKills(), 2, 2, false));
        expectInvalid("too many participants", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2,
                Set.of(ALICE, BOB, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()), fourKills(), 2, 2, false));
        expectInvalid("illegal goal token", () -> new SeasonDefenseReceipt(EVENT, "C4 DEFENSE", "s", "w", "l", 1, 2, Set.of(ALICE, BOB), fourKills(), 2, 2, false));
        expectInvalid("illegal site token", () -> new SeasonDefenseReceipt(EVENT, "g", "s s", "w", "l", 1, 2, Set.of(ALICE, BOB), fourKills(), 2, 2, false));
        expectInvalid("illegal world token", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w w", "l", 1, 2, Set.of(ALICE, BOB), fourKills(), 2, 2, false));
        expectInvalid("illegal lease token", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l l", 1, 2, Set.of(ALICE, BOB), fourKills(), 2, 2, false));
        expectInvalid("empty participants", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(), Map.of(), 1, 1, false));
        expectInvalid("null participants", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, null, fourKills(), 2, 2, false));
        expectInvalid("null kills", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE), null, 2, 2, false));
        expectInvalid("partial kills", () -> {
            Map<UUID, UUID> partial = new LinkedHashMap<>();
            partial.put(MOB_1, ALICE);
            new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE), partial, 2, 2, false);
        });
        expectInvalid("wave/kill mismatch", () -> new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE), fourKills(), 1, 4, false));
        expectInvalid("killer not participant", () -> {
            Map<UUID, UUID> bad = fourKills();
            bad.put(MOB_1, UUID.fromString("cccccccc-0000-4000-8000-000000000003"));
            new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE, BOB), bad, 2, 2, false);
        });
        expectInvalid("null killer", () -> {
            Map<UUID, UUID> bad = fourKills();
            bad.put(MOB_1, null);
            new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE, BOB), bad, 2, 2, false);
        });
        expectInvalid("null mob", () -> {
            Map<UUID, UUID> bad = fourKills();
            bad.put(null, ALICE);
            new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, Set.of(ALICE, BOB), bad, 2, 2, false);
        });
        expectInvalid("null participant element", () -> {
            Set<UUID> bad = new LinkedHashSet<>();
            bad.add(ALICE);
            bad.add(null);
            new SeasonDefenseReceipt(EVENT, "g", "s", "w", "l", 1, 2, bad, fourKills(), 2, 2, false);
        });
    }

    private static void testReceiptDedupKey() {
        SeasonDefenseReceipt r = validReceipt();
        check(r.eventDedupKey().equals("c4:defense:" + r.chapterGoalId() + ":" + EVENT), "stable event dedup key");
        check(r.eventDedupKey().matches("[A-Za-z0-9_.:-]{1,128}"), "dedup key matches existing EventCredit regex");
        SeasonDefenseReceipt c8 = new SeasonDefenseReceipt(EVENT, "c8_signal_station_defense",
                "old_signal_station", "wasteland", "lease-c8", 1_000L, 2_000L,
                Set.of(ALICE, BOB), fourKills(), 2, 2, false);
        check(c8.eventDedupKey().equals("c8:defense:c8_signal_station_defense:" + EVENT),
                "C8 event dedup key uses its independent c8 namespace");
        check(c8.eventDedupKey().matches("[A-Za-z0-9_.:-]{1,128}"),
                "C8 dedup key matches existing EventCredit regex");
        check(SeasonDefenseReceipt.validate(r) == r, "validate returns receipt");
    }

    private static void testDispatcherAtMostOnceAndAckOnly() {
        SeasonDefenseReceipt r = validReceipt();

        AtomicInteger calls = new AtomicInteger();
        List<SeasonDefenseReceipt> seen = new ArrayList<>();
        SeasonDefenseReceiptDispatcher confirmed = new SeasonDefenseReceiptDispatcher(receipt -> {
            calls.incrementAndGet();
            seen.add(receipt);
            return SeasonDefenseReceiptPort.Acknowledgement.ACKNOWLEDGED;
        });
        check(confirmed.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.CONFIRMED, "ACK acknowledged -> confirmed");
        check(confirmed.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.DUPLICATE, "same eventId duplicate");
        check(calls.get() == 1 && seen.size() == 1 && seen.get(0) == r, "callback exactly once");
        check(confirmed.attemptedCount() == 1 && confirmed.wasAttempted(EVENT), "attempt recorded");

        AtomicInteger rejectedCalls = new AtomicInteger();
        SeasonDefenseReceiptDispatcher rejected = new SeasonDefenseReceiptDispatcher(receipt -> {
            rejectedCalls.incrementAndGet();
            return SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
        });
        check(rejected.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.REJECTED, "REJECTED not confirmed");
        check(rejected.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.DUPLICATE, "rejected id not retried");
        check(rejectedCalls.get() == 1, "rejected callback once");
        check(!rejected.wasAttempted(UUID.randomUUID()), "unknown id not attempted");

        AtomicInteger nullAckCalls = new AtomicInteger();
        SeasonDefenseReceiptDispatcher nullAck = new SeasonDefenseReceiptDispatcher(receipt -> {
            nullAckCalls.incrementAndGet();
            return null;
        });
        check(nullAck.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.REJECTED, "null ack fails closed");
        check(nullAck.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.DUPLICATE && nullAckCalls.get() == 1, "null ack not retried");

        AtomicInteger throwingCalls = new AtomicInteger();
        SeasonDefenseReceiptDispatcher throwing = new SeasonDefenseReceiptDispatcher(receipt -> {
            throwingCalls.incrementAndGet();
            throw new IllegalStateException("port failure");
        });
        check(throwing.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.PORT_FAILED, "port exception fails closed");
        check(throwing.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.DUPLICATE && throwingCalls.get() == 1, "failed callback not retried");

        SeasonDefenseReceiptDispatcher missing = new SeasonDefenseReceiptDispatcher(null);
        check(missing.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.PORT_UNAVAILABLE, "missing port unavailable");
        check(confirmed.deliver(null) == SeasonDefenseReceiptDispatcher.Outcome.INVALID_RECEIPT, "null receipt invalid");
    }

    private static void testDispatcherBoundedMemory() {
        AtomicInteger calls = new AtomicInteger();
        SeasonDefenseReceiptDispatcher dispatcher = new SeasonDefenseReceiptDispatcher(receipt -> {
            calls.incrementAndGet();
            return SeasonDefenseReceiptPort.Acknowledgement.ACKNOWLEDGED;
        });
        UUID first = null;
        UUID last = null;
        int total = SeasonDefenseReceiptDispatcher.MAX_ATTEMPTED_EVENT_IDS + 5;
        for (int i = 0; i < total; i++) {
            UUID eventId = UUID.randomUUID();
            if (first == null) first = eventId;
            last = eventId;
            SeasonDefenseReceipt r = new SeasonDefenseReceipt(
                    eventId, "c4_defense_hold", "qa_public_core", "wasteland", "lease-" + i,
                    1_000L, 2_000L, Set.of(ALICE, BOB), fourKills(), 2, 2, false);
            check(dispatcher.deliver(r) == SeasonDefenseReceiptDispatcher.Outcome.CONFIRMED, "bounded delivery confirmed");
        }
        check(calls.get() == total, "all bounded callback attempts invoked exactly once");
        check(dispatcher.attemptedCount() == SeasonDefenseReceiptDispatcher.MAX_ATTEMPTED_EVENT_IDS,
                "attemptedEventIds bounded, not unbounded");
        check(dispatcher.wasAttempted(last), "latest/current lifecycle event retained");
        check(!dispatcher.wasAttempted(first), "only oldest evicted, never a full clear");
        // Current-lifecycle event is never re-delivered after eviction window test: latest still DUPLICATE.
        SeasonDefenseReceipt latestAgain = new SeasonDefenseReceipt(
                last, "c4_defense_hold", "qa_public_core", "wasteland", "lease-latest",
                1_000L, 2_000L, Set.of(ALICE, BOB), fourKills(), 2, 2, false);
        check(dispatcher.deliver(latestAgain) == SeasonDefenseReceiptDispatcher.Outcome.DUPLICATE,
                "current event cannot resend within same process");
    }

    private static void testGateOptInAndNonOpWhitelist() throws Exception {
        Path root = Files.createTempDirectory("p3-season-defense-gate-");
        try {
            check(!SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25579, "127.0.0.1", true, true, true), "missing marker blocks");
            Files.writeString(root.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);
            check(SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25579, "127.0.0.1", true, true, true), "all opt-ins open");
            check(!SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25579, "127.0.0.1", true, true, false), "defense opt-in required");
            check(!SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25579, "127.0.0.1", true, false, true), "mutations gate required");
            check(!SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25579, "127.0.0.1", false, true, true), "season active gate required");
            check(!SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25580, "127.0.0.1", true, true, true), "port 25579 required");
            check(!SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25579, "0.0.0.0", true, true, true), "wildcard bind rejected");
            check(!SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25579, "192.168.1.10", true, true, true), "external bind rejected");
            check(!SeasonPluginGate.isQaSeasonDefenseAuthorized(root, 25579, null, true, true, true), "null bind rejected");

            check(SeasonPluginGate.isQaSeasonDefensePlayerAllowed(QaSeasonFixtureBuilder.QA_P3_WARP1, false), "whitelist non-op allowed");
            check(SeasonPluginGate.isQaSeasonDefensePlayerAllowed(QaSeasonFixtureBuilder.QA_P3_WARP2, false), "second whitelist non-op allowed");
            check(!SeasonPluginGate.isQaSeasonDefensePlayerAllowed(QaSeasonFixtureBuilder.QA_P3_WARP1, true), "OP rejected even if whitelisted");
            check(!SeasonPluginGate.isQaSeasonDefensePlayerAllowed(QaSeasonFixtureBuilder.SYNTH_ALICE, false), "non-whitelist rejected");
            check(!SeasonPluginGate.isQaSeasonDefensePlayerAllowed(null, false), "null player rejected");
        } finally {
            Files.deleteIfExists(root.resolve(SeasonPluginGate.QA_MARKER_FILE));
            Files.deleteIfExists(root);
        }
    }

    private static void testPolicyDifficultyAndAdmission() {
        check(SeasonDefensePolicy.cappedDifficulty(-10) == 0, "negative difficulty capped 0");
        for (int d = 0; d <= 3; d++) check(SeasonDefensePolicy.cappedDifficulty(d) == d, "difficulty unchanged " + d);
        for (int d = 4; d <= 10; d++) check(SeasonDefensePolicy.cappedDifficulty(d) == 3, "difficulty capped 3 for " + d);

        check(SeasonDefensePolicy.isDefenseGoalId("c4_defense_hold"), "frozen defense goal accepted");
        check(!SeasonDefensePolicy.isDefenseGoalId("c4_confirm_outpost"), "arbitrary goal id rejected");
        check(!SeasonDefensePolicy.isDefenseGoalId("c4_verify_relay_facility"), "non-defense goal id rejected");
        check(!SeasonDefensePolicy.isDefenseGoalId(null) && !SeasonDefensePolicy.isDefenseGoalId(""), "missing goal id rejected");

        for (int bits = 0; bits < 128; bits++) {
            boolean[] b = new boolean[7];
            for (int i = 0; i < 7; i++) b[i] = (bits & (1 << i)) != 0;
            boolean expected = bits == 127;
            check(SeasonDefensePolicy.admitted(b[0], b[1], b[2], b[3], b[4], b[5], b[6]) == expected,
                    "admission fails closed for missing gate bits=" + bits);
        }
    }

    private static RegionSnapshot site(String id, RegionState state, RegionOperationalState op,
                                       String transition, boolean publicVisible, boolean verifiedReady, String world) {
        return new RegionSnapshot(id, "前哨站", state, op, transition, "", publicVisible, false, world,
                100, 64, 100, 16, 32, 12, false, verifiedReady, "VERIFIED");
    }

    private static void testPolicySiteAuthorization() {
        RegionSnapshot good = site("site_ok", RegionState.INVESTIGATING, RegionOperationalState.ACTIVE, "NONE", true, true, "wasteland");
        check(SeasonDefensePolicy.isAuthorizedSite(good, "site_ok", "wasteland", true), "registered ready public core authorized");
        check(!SeasonDefensePolicy.isAuthorizedSite(good, "site_other", "wasteland", true), "wrong site id rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(good, "site_ok", "other_world", true), "wrong expected world rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(good, "site_ok", "wasteland", false), "non-protected-core center rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(good, "", "wasteland", true), "blank authorized id rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(null, "site_ok", "wasteland", true), "missing registered region rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(site("site_ok", RegionState.UNDISCOVERED, RegionOperationalState.ACTIVE, "NONE", true, true, "wasteland"), "site_ok", "wasteland", true), "undiscovered rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(site("site_ok", RegionState.RESTORED, RegionOperationalState.ACTIVE, "NONE", false, true, "wasteland"), "site_ok", "wasteland", true), "hidden rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(site("site_ok", RegionState.RESTORED, RegionOperationalState.PAUSED, "NONE", true, true, "wasteland"), "site_ok", "wasteland", true), "paused rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(site("site_ok", RegionState.RESTORED, RegionOperationalState.ACTIVE, "APPLYING", true, true, "wasteland"), "site_ok", "wasteland", true), "transition rejected");
        check(!SeasonDefensePolicy.isAuthorizedSite(site("site_ok", RegionState.RESTORED, RegionOperationalState.ACTIVE, "NONE", true, false, "wasteland"), "site_ok", "wasteland", true), "unverified rejected");
    }

    private static void testPolicyKillAttribution() {
        Set<UUID> participants = Set.of(ALICE, BOB);
        check(SeasonDefensePolicy.isValidPlayerKill(ALICE, ALICE, participants), "same participant last-hit/killer valid");
        check(!SeasonDefensePolicy.isValidPlayerKill(ALICE, BOB, participants), "stale/different killer UUID rejected");
        check(!SeasonDefensePolicy.isValidPlayerKill(QaSeasonFixtureBuilder.SYNTH_CAROL, QaSeasonFixtureBuilder.SYNTH_CAROL, participants),
                "non-participant killer rejected");
        check(!SeasonDefensePolicy.isValidPlayerKill(null, null, participants), "environment/no killer rejected");
        check(!SeasonDefensePolicy.isValidPlayerKill(ALICE, ALICE, Set.of()), "empty participant set rejected");
        check(!SeasonDefensePolicy.isValidPlayerKill(ALICE, ALICE, null), "null participant set rejected");
        check(!SeasonDefensePolicy.isValidPlayerKill(null, ALICE, participants), "null last-hit rejected");
        check(!SeasonDefensePolicy.isValidPlayerKill(ALICE, null, participants), "null killer rejected");
    }

    private static void testReceiptShape() {
        check(SeasonDefensePolicy.isValidReceiptShape(1, 2, 2, 1_000L, 3_000L), "minimal valid receipt shape");
        check(SeasonDefensePolicy.isValidReceiptShape(4, 4, 6, 1_000L, 241_000L), "max valid receipt shape inside TTL");
        check(!SeasonDefensePolicy.isValidReceiptShape(0, 2, 2, 1, 2), "zero participants rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(5, 2, 2, 1, 2), "five participants rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(1, 1, 2, 1, 2), "one wave rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(1, 5, 2, 1, 2), "five waves rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(1, 2, 1, 1, 2), "one per wave rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(1, 2, 7, 1, 2), "seven per wave rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(4, 4, 7, 1, 2), "over max mobs rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(1, 2, 2, 0, 2), "zero start rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(1, 2, 2, 5, 4), "end before start rejected");
        check(!SeasonDefensePolicy.isValidReceiptShape(1, 2, 2, 1, 240_002), "duration over TTL rejected");
        check(SeasonDefensePolicy.isValidReceiptShape(1, 2, 2, 1, 240_001), "duration exactly TTL accepted");
    }

    private static void testPolicyLegacyCoreShortCircuit() {
        AtomicInteger calls = new AtomicInteger();
        boolean legacy = SeasonDefensePolicy.receiptCoreBreached(false, false, false, () -> {
            calls.incrementAndGet();
            return false;
        });
        check(!legacy && calls.get() == 0, "legacy trackCore=false must not invoke coreObservable");
        check(SeasonDefensePolicy.receiptCoreBreached(true, false, false, () -> {
            calls.incrementAndGet();
            return false;
        }), "unobservable new-season core is conservatively breached");
        check(calls.get() == 1, "new-season mode may invoke observer once");
        check(!SeasonDefensePolicy.receiptCoreBreached(true, false, false, () -> {
            calls.incrementAndGet();
            return true;
        }), "observable zero breach can be false");
        check(SeasonDefensePolicy.receiptCoreBreached(true, false, true, () -> true),
                "lost observation stays conservatively breached");
    }

    private static void testPolicyVirtualCoreBreach() {
        check(SeasonDefensePolicy.insideCore("w", 100, 64, 100, "w", 103.5, 64, 100.5), "core boundary radius inclusive");
        check(!SeasonDefensePolicy.insideCore("w", 100, 64, 100, "w", 103.51, 64, 100.5), "outside radius rejected");
        check(SeasonDefensePolicy.insideCore("w", 100, 64, 100, "w", 100.5, 67.0, 100.5), "vertical boundary inclusive");
        check(!SeasonDefensePolicy.insideCore("w", 100, 64, 100, "w", 100.5, 67.01, 100.5), "vertical outside rejected");
        check(!SeasonDefensePolicy.insideCore("w", 100, 64, 100, "other", 100.5, 64, 100.5), "wrong world never breach");
        check(!SeasonDefensePolicy.insideCore(null, 100, 64, 100, "w", 100.5, 64, 100.5), "null site world fail closed");

        for (int bits = 0; bits < 16; bits++) {
            boolean tracking = (bits & 1) != 0;
            boolean breached = (bits & 2) != 0;
            boolean lost = (bits & 4) != 0;
            boolean observable = (bits & 8) != 0;
            boolean expected = tracking && (breached || lost || !observable);
            check(SeasonDefensePolicy.receiptCoreBreached(tracking, breached, lost, observable) == expected,
                    "fail-closed bonus bitmask=" + bits);
        }
        check(!SeasonDefensePolicy.receiptCoreBreached(true, false, false, true), "observable zero breach only false");
        check(SeasonDefensePolicy.receiptCoreBreached(true, false, false, false), "unobservable cannot grant bonus");
        check(SeasonDefensePolicy.receiptCoreBreached(true, false, true, true), "lost observation cannot grant bonus");
        check(SeasonDefensePolicy.receiptCoreBreached(true, true, false, true), "breach blocks bonus");
    }
}

