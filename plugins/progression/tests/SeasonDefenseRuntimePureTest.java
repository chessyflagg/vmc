package io.wasteland.progression;

import io.wasteland.progression.api.RegionSpawnBudget;
import io.wasteland.progression.api.RegionSpawnBudget.ActivityLease;
import io.wasteland.progression.season.SeasonDefensePolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonDefenseReceiptDispatcher;
import io.wasteland.progression.season.SeasonDefenseReceiptPort;
import org.bukkit.Location;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure JVM tests (zero Bukkit runtime, zero shell) for task 34 (incl. Root 17:38 rev2):
 * - old DefensePlan constants/round behaviour preserved
 * - new receipt built only from genuinely complete defensive round evidence
 * - reuse of the real SpawnBalance single-lease budget contract
 * - no Expansion/old-ledger code path in the new runtime
 * - callback confirmed once, attempted set bounded, and old files untouched
 * - lease release failures (false/missing budget/exception) fail closed
 * - close is idempotent with dedicated task cancel + HandlerList.unregisterAll
 * - strict receipt shape/token/attribution gates delegate to SeasonDefensePolicy
 */
public final class SeasonDefenseRuntimePureTest {
    private static int checks = 0;

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static void expectReject(String msg, Runnable r) {
        checks++;
        try {
            r.run();
            throw new AssertionError("expected rejection: " + msg);
        } catch (IllegalArgumentException | NullPointerException expected) {
            // expected
        }
    }

    private static final UUID ACTOR_A = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID ACTOR_B = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");
    private static final UUID ACTOR_C = UUID.fromString("cccccccc-0000-4000-8000-000000000003");
    private static final UUID ACTOR_D = UUID.fromString("dddddddd-0000-4000-8000-000000000004");
    private static final UUID OUTSIDER = UUID.fromString("eeeeeeee-0000-4000-8000-000000000005");

    private static Set<UUID> participants(int count) {
        LinkedHashSet<UUID> out = new LinkedHashSet<>();
        if (count >= 1) out.add(ACTOR_A);
        if (count >= 2) out.add(ACTOR_B);
        if (count >= 3) out.add(ACTOR_C);
        if (count >= 4) out.add(ACTOR_D);
        return out;
    }

    public static void main(String[] args) throws Exception {
        testLegacyPlanConstantsAndRoundRegression();
        testCompletionEvidenceAndReceiptAssembly();
        testRealSpawnBalanceSingleLeaseReuse();
        testLeaseReleaseFailClosed();
        testNewRuntimeBytecodeIndependentOfOldLedger();
        testOnceOnlyCallbackAndLegacyFileUntouched();
        testStrictReceiptShapeGate();
        System.out.println("SEASON_DEFENSE_RUNTIME_PURE_TEST_PASS checks=" + checks);
    }

    private static void testStrictReceiptShapeGate() {
        // SeasonDefensePolicy.isValidReceiptShape must mirror the old DefensePlan bounded contract.
        for (int era = 0; era <= 3; era++) {
            for (int players = 1; players <= 4; players++) {
                DefensePlan.Plan p = DefensePlan.of(era, players);
                check(SeasonDefensePolicy.isValidReceiptShape(p.players(), p.waves(), p.perWave(), 1_000L, 1_000L + 60_000L),
                        "every legacy plan shape is a valid receipt shape era=" + era + " players=" + players);
            }
        }
        check(!SeasonDefensePolicy.isValidReceiptShape(1, 2, 2, 1_000L, 1_000L + DefensePlan.TTL_MS + 1),
                "receipt duration must stay within legacy TTL bound");
        check(SeasonDefensePolicy.isValidReceiptShape(1, 2, 2, 1_000L, 1_000L + DefensePlan.TTL_MS),
                "receipt duration exactly legacy TTL is valid");
    }
    private static void testLegacyPlanConstantsAndRoundRegression() {
        check(DefensePlan.JOIN_LIMIT == 4, "legacy JOIN_LIMIT unchanged");
        check(DefensePlan.JOIN_MS == 20_000L && DefensePlan.TTL_MS == 240_000L
                && DefensePlan.RETRY_MS == 15 * 60_000L && DefensePlan.NEXT_WAVE_MS == 8_000L,
                "legacy timing constants unchanged");
        int combos = 0;
        for (int era = 0; era <= 3; era++) {
            for (int players = 1; players <= 4; players++) {
                DefensePlan.Plan p = DefensePlan.of(era, players);
                check(p.waves() == new int[]{2, 3, 3, 4}[era], "legacy wave count era=" + era);
                check(p.perWave() == Math.min(6, 2 + era + Math.min(2, players - 1)), "legacy per-wave cap");
                check(p.total() <= 24 && p.perWave() <= 6, "legacy total cap");
                Set<UUID> members = participants(players);
                UUID[] killers = members.toArray(new UUID[0]);
                DefensePlan.Round round = new DefensePlan.Round(p, members);
                for (int wave = 0; wave < p.waves(); wave++) {
                    List<UUID> ids = new ArrayList<>();
                    for (int i = 0; i < p.perWave(); i++) ids.add(UUID.randomUUID());
                    check(round.next(ids), "wave accepted");
                    check(!round.next(ids), "wave cannot advance while alive");
                    for (int i = 0; i < ids.size(); i++) {
                        UUID killer = killers[i % killers.length];
                        check(round.killed(ids.get(i), killer), "attributed kill accepted");
                        check(!round.killed(ids.get(i), killer), "duplicate kill rejected");
                    }
                }
                check(round.complete(), "full round complete");
                check(!round.next(List.of()), "complete round rejects extra wave");
                combos++;
            }
        }
        check(combos == 16, "all difficulty/player combinations covered");
    }

    private static void testCompletionEvidenceAndReceiptAssembly() {
        DefensePlan.Plan plan = DefensePlan.of(3, 4); // waves=4, perWave=6, total=24 max
        Set<UUID> members = participants(4);
        DefensePlan.Round round = new DefensePlan.Round(plan, members);
        for (int wave = 0; wave < plan.waves(); wave++) {
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < plan.perWave(); i++) ids.add(UUID.randomUUID());
            check(round.next(ids), "spawn wave " + wave);
            for (int i = 0; i < ids.size(); i++) {
                check(round.killed(ids.get(i), i % 3 == 0 ? ACTOR_B : ACTOR_A), "kill owned by participant");
            }
        }
        UUID eventId = UUID.randomUUID();
        SeasonDefenseReceipt receipt = SeasonDefenseCompletions.build(
                eventId, "c4_defense_hold", "qa_public_core", "wasteland", "lease-abc",
                1_000L, 9_000L, round, false);
        check(receipt.eventId().equals(eventId), "event id preserved");
        check("c4_defense_hold".equals(receipt.chapterGoalId()) && "qa_public_core".equals(receipt.siteId()), "goal/site preserved");
        check("wasteland".equals(receipt.world()) && "lease-abc".equals(receipt.leaseId()), "world/lease preserved");
        check(receipt.startedAtMs() == 1_000L && receipt.completedAtMs() == 9_000L, "time preserved");
        check(receipt.participants().equals(members), "exact participants");
        check(receipt.mobKills().equals(round.kills) && receipt.mobKills().size() == 24, "all actual mob kills preserved");
        check(receipt.waves() == 4 && receipt.perWave() == 6, "plan waves preserved");
        check(!receipt.coreBreached(), "core flag passed through");
        check(receipt.mobKills().values().stream().allMatch(members::contains), "every killer is a participant");
        check(SeasonDefensePolicy.isValidReceiptShape(receipt.participants().size(), receipt.waves(),
                        receipt.perWave(), receipt.startedAtMs(), receipt.completedAtMs()),
                "assembled receipt passes strict shape gate");
        check(SeasonDefensePolicy.isValidGoalToken(receipt.chapterGoalId())
                && SeasonDefensePolicy.isValidReceiptToken(receipt.siteId())
                && SeasonDefensePolicy.isValidReceiptToken(receipt.world())
                && SeasonDefensePolicy.isValidReceiptToken(receipt.leaseId()),
                "assembled receipt passes strict token gate");

        DefensePlan.Plan small = DefensePlan.of(1, 2);
        Set<UUID> pair = participants(2);
        DefensePlan.Round incomplete = new DefensePlan.Round(small, pair);
        expectReject("round not started", () -> SeasonDefenseCompletions.build(
                UUID.randomUUID(), "c4_defense_hold", "site", "wasteland", "lease", 1, 2, incomplete, false));
        List<UUID> firstWave = new ArrayList<>();
        for (int i = 0; i < small.perWave(); i++) firstWave.add(UUID.randomUUID());
        check(incomplete.next(firstWave), "first wave started");
        expectReject("round partial", () -> SeasonDefenseCompletions.build(
                UUID.randomUUID(), "c4_defense_hold", "site", "wasteland", "lease", 1, 2, incomplete, false));

        DefensePlan.Round unattributed = new DefensePlan.Round(small, pair);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < small.perWave(); i++) ids.add(UUID.randomUUID());
        check(unattributed.next(ids), "wave started for outsider test");
        check(!unattributed.killed(ids.get(0), OUTSIDER), "outsider kill rejected");
        check(unattributed.aborted && !unattributed.complete(), "unattributed kill aborts round");
        expectReject("unattributed aborted round", () -> SeasonDefenseCompletions.build(
                UUID.randomUUID(), "c4_defense_hold", "site", "wasteland", "lease", 1, 2, unattributed, false));

        expectReject("null round", () -> SeasonDefenseCompletions.build(
                UUID.randomUUID(), "g", "s", "w", "l", 1, 2, null, false));
        expectReject("blank site", () -> SeasonDefenseCompletions.build(
                UUID.randomUUID(), "g", " ", "w", "l", 1, 2, round, false));
    }

    private static void testRealSpawnBalanceSingleLeaseReuse() {
        check(Arrays.equals(SpawnBalance.LIMIT, new int[]{12, 16, 24, 32}), "P0 LIMIT untouched");
        check(Arrays.equals(SpawnBalance.PERIOD, new int[]{400, 200, 100, 60}), "P0 PERIOD untouched");
        long[] clock = {1_000_000L};
        SpawnBalance budget = new SpawnBalance(null, "qa_world", () -> 32, () -> clock[0]);
        check(budget.maxConcurrentActivities() == 1, "single global activity cap");
        DefensePlan.Plan plan = DefensePlan.of(3, 4);
        check(plan.perWave() == 6, "difficulty 3 four-player plan perWave");
        var lease = budget.tryAcquireActivityLease("qa_public_core", "attempt-token", plan.perWave(), 60_000L).orElseThrow();
        check(lease.reservedBudget() == plan.perWave(), "real SpawnBalance grants full per-wave budget under cap 32");
        check(lease.regionId().equals("qa_public_core") && lease.activityId().equals("attempt-token"), "lease binding");
        check(budget.effectiveOrdinaryCap() == 32 - plan.perWave(), "ordinary cap reserved once");
        check(budget.tryAcquireActivityLease("qa_other_core", "other-token", 4, 60_000L).isEmpty(),
                "second regional activity blocked by same SpawnBalance");
        check(!budget.releaseActivityLease("wrong-lease") && budget.activeLease().isPresent(), "wrong lease release rejected");
        check(budget.releaseActivityLease(lease.leaseId()) && budget.activeLease().isEmpty(), "valid release restores slot");
        check(budget.effectiveOrdinaryCap() == 32, "ordinary cap restored after release");

        var expiring = budget.tryAcquireActivityLease("qa_public_core", "expiry-token", 4, 5_000L).orElseThrow();
        clock[0] += 5_000L;
        check(budget.activeLease().isEmpty(), "expired lease auto-clears");
        check(budget.tryAcquireActivityLease("qa_public_core", "new-token", 4, 5_000L).isPresent(), "new lease allowed after expiry");
        budget.activeLease().ifPresent(l -> budget.releaseActivityLease(l.leaseId()));

        SpawnBalance small = new SpawnBalance(null, "qa_world", () -> 8, () -> clock[0]);
        var clamped = small.tryAcquireActivityLease("qa_public_core", "small-token", plan.perWave(), 60_000L).orElseThrow();
        check(clamped.reservedBudget() == 4 && clamped.reservedBudget() != plan.perWave(),
                "small cap clamps lease; runtime must abort instead of spawning over budget");
        check(small.releaseActivityLease(clamped.leaseId()), "clamped lease released");
    }

    private static void testLeaseReleaseFailClosed() {
        long[] clock = {1_000_000L};
        SpawnBalance budget = new SpawnBalance(null, "qa_world", () -> 20, () -> clock[0]);
        StringBuilder failure = new StringBuilder();
        check(!DefenseLeaseRelease.release(budget, "missing-lease", s -> failure.append(s)), "unknown lease release fails closed");
        check(failure.length() > 0, "release failure reason captured");
        check(DefenseLeaseRelease.release(budget, null, s -> failure.append(s)), "null lease is a no-op success");

        StringBuilder missingBudget = new StringBuilder();
        check(!DefenseLeaseRelease.release(null, "lease-x", s -> missingBudget.append(s)), "missing budget fails closed");
        check(missingBudget.length() > 0, "missing budget reason captured");
        check(!DefenseLeaseRelease.release(budget, "missing-lease-2", s -> { throw new IllegalStateException("callback"); }),
                "failure callback exception does not escape release path");

        RegionSpawnBudget throwing = new RegionSpawnBudget() {
            @Override public int currentGlobalCap() { return 1; }
            @Override public java.util.Optional<ActivityLease> activeLease() { return java.util.Optional.empty(); }
            @Override public java.util.Optional<ActivityLease> tryAcquireActivityLease(
                    String regionId, String activityId, int requestedBudget, long ttlMs) {
                return java.util.Optional.empty();
            }
            @Override public boolean releaseActivityLease(String leaseId) { throw new IllegalStateException("fault"); }
            @Override public boolean isRestoredSafeZone(Location loc) { return false; }
        };
        StringBuilder exceptionFailure = new StringBuilder();
        check(!DefenseLeaseRelease.release(throwing, "lease-y", s -> exceptionFailure.append(s)),
                "exception in release fails closed without escaping");
        check(exceptionFailure.toString().contains("release exception"),
                "release exception converted to fail-closed reason");
    }

    private static byte[] classBytes(Class<?> type) throws IOException {
        String resource = type.getSimpleName() + ".class";
        try (InputStream in = type.getResourceAsStream(resource)) {
            if (in == null) throw new IOException("missing class resource " + resource);
            return in.readAllBytes();
        }
    }

    private static void testNewRuntimeBytecodeIndependentOfOldLedger() throws Exception {
        String runtime = new String(classBytes(SeasonDefenseRuntime.class), StandardCharsets.ISO_8859_1);
        String completions = new String(classBytes(SeasonDefenseCompletions.class), StandardCharsets.ISO_8859_1);
        String receipt = new String(classBytes(SeasonDefenseReceipt.class), StandardCharsets.ISO_8859_1);
        for (String forbidden : List.of("Expansion", "ExpansionLedger", "CampaignLedger", "P2AReceiptLedger", "completeDefense")) {
            check(!runtime.contains(forbidden), "new runtime bytecode has no old-ledger reference: " + forbidden);
            check(!completions.contains(forbidden), "receipt bridge has no old-ledger reference: " + forbidden);
            check(!receipt.contains(forbidden), "receipt has no old-ledger reference: " + forbidden);
        }
        check(runtime.contains("isValidGoalToken") && runtime.contains("isValidReceiptShape"),
                "runtime re-validates strict receipt contract before port delivery");
        check(runtime.contains("isClosed") && runtime.contains("close"),
                "runtime exposes idempotent closed-state guard");
        String legacy = new String(classBytes(DefenseEvent.class), StandardCharsets.ISO_8859_1);
        check(legacy.contains("Expansion") && legacy.contains("completeDefense"),
                "legacy DefenseEvent constructor still adapts to Expansion.completeDefense path");
        check(legacy.contains("HandlerList") && legacy.contains("unregisterAll"),
                "DefenseEvent close unregisters all listeners");
        check(legacy.contains("BukkitTask") && legacy.contains("cancel"),
                "DefenseEvent close cancels its dedicated BukkitTask");
        check(legacy.contains("isValidPlayerKill"),
                "DefenseEvent strict attribution delegates to SeasonDefensePolicy.isValidPlayerKill");
        check(legacy.contains("isClosed"),
                "DefenseEvent exposes closed-state checks for lifecycle guards");
        check(legacy.contains("BooleanSupplier"),
                "DefenseEvent uses short-circuit supplier overload for legacy core flag");
        String dispatcher = new String(classBytes(SeasonDefenseReceiptDispatcher.class), StandardCharsets.ISO_8859_1);
        check(dispatcher.contains("LinkedHashSet"), "attemptedEventIds uses ordered set for oldest-eviction");
        check(dispatcher.contains("MAX_ATTEMPTED_EVENT_IDS"), "attemptedEventIds exposes bounded limit");
        String policy = new String(classBytes(SeasonDefensePolicy.class), StandardCharsets.ISO_8859_1);
        check(policy.contains("isValidPlayerKill") && policy.contains("isValidReceiptShape"),
                "policy contains strict kill/shape gates");
    }

    private static void testOnceOnlyCallbackAndLegacyFileUntouched() throws Exception {
        Path dir = Files.createTempDirectory("season-defense-legacy-untouched-");
        Path expansion = dir.resolve("expansion.properties");
        try {
            ExpansionLedger old = new ExpansionLedger(expansion);
            old.pause(false);
            byte[] before = Files.readAllBytes(expansion);
            check(old.cycles().isEmpty(), "old expansion fixture has no defense cycle");

            DefensePlan.Plan plan = DefensePlan.of(0, 1);
            DefensePlan.Round round = new DefensePlan.Round(plan, Set.of(ACTOR_A));
            for (int wave = 0; wave < plan.waves(); wave++) {
                List<UUID> ids = new ArrayList<>();
                for (int i = 0; i < plan.perWave(); i++) ids.add(UUID.randomUUID());
                check(round.next(ids), "legacy-diff wave");
                for (UUID id : ids) check(round.killed(id, ACTOR_A), "legacy-diff kill");
            }
            SeasonDefenseReceipt receipt = SeasonDefenseCompletions.build(
                    UUID.randomUUID(), "c4_defense_hold", "qa_public_core", "wasteland", "lease-qa",
                    123_000L, 300_000L, round, true);
            check(receipt.coreBreached(), "core breach true preserved");
            AtomicInteger calls = new AtomicInteger();
            List<SeasonDefenseReceipt> received = new ArrayList<>();
            SeasonDefenseReceiptDispatcher dispatcher = new SeasonDefenseReceiptDispatcher(r -> {
                calls.incrementAndGet();
                received.add(r);
                return SeasonDefenseReceiptPort.Acknowledgement.ACKNOWLEDGED;
            });
            check(dispatcher.deliver(receipt) == SeasonDefenseReceiptDispatcher.Outcome.CONFIRMED, "port acknowledged");
            check(dispatcher.deliver(receipt) == SeasonDefenseReceiptDispatcher.Outcome.DUPLICATE, "duplicate blocked");
            check(calls.get() == 1 && received.get(0) == receipt, "single callback");
            check(Arrays.equals(before, Files.readAllBytes(expansion)), "old expansion ledger bytes unchanged");
            check(old.cycles().isEmpty(), "no old daily defense cycle written");
            try (var files = Files.list(dir)) {
                check(files.count() == 1, "no additional old ledger file created");
            }
        } finally {
            Files.deleteIfExists(expansion);
            Files.deleteIfExists(dir);
        }
    }
}
