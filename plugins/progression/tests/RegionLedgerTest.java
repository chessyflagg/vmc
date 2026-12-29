package io.wasteland.progression;

import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionState;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Automated test suite for RegionLedger (P1-A rev2):
 * - State sequencing, monotonic order, and illegal transition blocking
 * - Undiscovered / locked era / prerequisite chapter & region anti-bypass
 * - Event re-entry idempotency & concurrent duplicate contention
 * - Donation reserve/debit/commit faults, reward claim IN_FLIGHT faults, daily supply anti-stacking
 * - Latecomer personal story replay without shared reward duplication
 * - sfplace designated install_slots, break-after-place readiness drop, historical contribution vs readiness,
 *   automatic cancellation of REQUESTED->RESTORED when machine breaks, and pre-RESTORED verification gating
 * - Historical settled daily supply record pruning (strictly preserving IN_FLIGHT, tx.*, receipts, contributions)
 * - Extended structural fingerprint drift protection vs ordinary prose non-invalidation
 * - Exclusive FileLock, restart crash isolation (APPLYING -> FAULT_PAUSED), schema migration & fail-closed
 */
public final class RegionLedgerTest {
    private static int passed = 0;
    private static final String ALPHA = "11111111-1111-4111-8111-111111111111";
    private static final String BETA  = "22222222-2222-4222-8222-222222222222";
    private static final String LATE  = "33333333-3333-4333-8333-333333333333";

    private static final String QA_YAML = """
            schema: 1
            enabled: true
            world: qa_world
            discovery_scan_ticks: 100
            daily_supply_retention_days: 14
            regions:
              qa_outpost_a:
                title: "QA测试前哨A"
                public: true
                hide_until_discovered: true
                summary:
                  INVESTIGATING: "初始调查说明"
                  RESTORED: "初始恢复说明"
                prerequisites:
                  min_era: 0
                  required_chapters: []
                  required_regions: []
                bounds:
                  world: qa_world
                  center: [1000, 64, 1000]
                  discover_radius: 24
                  active_radius: 48
                  safe_radius: 20
                  protected_core_chunks:
                    - [62, 62]
                transition_policy:
                  to_investigating: IMMEDIATE
                  to_repairing: IMMEDIATE
                  to_restored: SAFE_DAWN
                stages:
                  investigating:
                    prerequisites: { min_era: 0 }
                    min_score: 10.0
                    goals:
                      qa_a_visit: { title: "QA侦察点", kind: visit, arg: "1000,64,1000,8", target: 1, weight: 10.0 }
                      qa_a_kill:  { title: "QA清障", kind: kill, arg: managed, target: 4, weight: 2.0, in_region: true }
                      qa_a_torch: { title: "QA火把", kind: donate, arg: TORCH, target: 16, weight: 0.5 }
                    milestone_reward:
                      deterministic_items:
                        - { type: VANILLA, id: BREAD, amount: 4 }
                  repairing:
                    prerequisites: { min_era: 1, required_chapters: [1] }
                    min_score: 20.0
                    goals:
                      qa_a_copper:  { title: "QA铜材", kind: donate, arg: COPPER_INGOT, target: 20, weight: 1.0 }
                      qa_a_board:   { title: "QA电路板", kind: sf, arg: BASIC_CIRCUIT_BOARD, target: 2, weight: 10.0 }
                      qa_a_machine:
                        title: "QA发电机"
                        kind: sfplace
                        arg: "SOLAR_GENERATOR,COAL_GENERATOR"
                        target: 2
                        weight: 15.0
                        in_region: true
                        install_slots:
                          - [1001, 64, 1001]
                          - [1002, 64, 1001]
                          - [1003, 64, 1001]
                    milestone_reward:
                      deterministic_items:
                        - { type: VANILLA, id: GOLDEN_CARROT, amount: 6 }
                      display_items:
                        - { type: BANNER, material: WHITE_BANNER, name: "QA纪念旗", lore: ["测试用途"], patterns: ["FLOWER:YELLOW"] }
                honors:
                  distinguished_min_score: 30.0
                  distinguished_min_goals: 2
                  distinguished_max_count: 2
                  distinguished_title_tag: "初始称号"
                  distinguished_reward:
                    deterministic_items:
                      - { type: VANILLA, id: EXPERIENCE_BOTTLE, amount: 4 }
                    social_announcement: "QA前哨A正式点亮。"
                story_replay:
                  enabled: true
                  title: "QA前哨档案"
                  summary_lines: ["第一段QA档案记录。"]
                restored_features:
                  safe_zone_suppress_normal_spawns: true
                  daily_supply:
                    enabled: true
                    items:
                      - { type: VANILLA, id: BREAD, amount: 2 }
                      - { type: VANILLA, id: TORCH, amount: 6 }
              qa_outpost_b:
                title: "QA测试前哨B"
                public: true
                hide_until_discovered: false
                prerequisites:
                  min_era: 0
                  required_regions: [qa_outpost_a]
                bounds:
                  world: qa_world
                  center: [2000, 64, 2000]
                  discover_radius: 24
                  active_radius: 48
                  safe_radius: 16
                  protected_core_chunks:
                    - [125, 125]
                stages:
                  investigating:
                    prerequisites: { min_era: 0 }
                    min_score: 5.0
                    goals:
                      qa_b_visit: { title: "QA站点B侦察", kind: visit, arg: "2000,64,2000,8", target: 1, weight: 10.0 }
                  repairing:
                    prerequisites: { min_era: 1 }
                    min_score: 5.0
                    goals:
                      qa_b_wood: { title: "QA木板", kind: donate, arg: OAK_PLANKS, target: 8, weight: 1.0 }
            """;

    private static void check(boolean cond, String label) {
        if (!cond) throw new AssertionError("FAIL: " + label);
        passed++;
        System.out.println("PASS " + label);
    }

    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Files.createDirectories(root);

        testLifecycleEraGateAndLatecomer(root.resolve("lifecycle"));
        testConcurrencyAndIdempotency(root.resolve("concurrency"));
        testDonationClaimAndSupplyFaultRecovery(root.resolve("txfault"));
        testSfPlaceSlotsReadinessAndAntiFarm(root.resolve("sfplace"));
        testDailySupplyPruningPreservesProtectedData(root.resolve("prune"));
        testApplyCrashIsolationLockMigrationAndExtendedFingerprint(root.resolve("crash"));

        System.out.println("REGION LEDGER TESTS TOTAL " + passed + " PASSED");
    }

    private static void testLifecycleEraGateAndLatecomer(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(QA_YAML);
        Path file = dir.resolve("regions-v1.properties");

        try (RegionLedger l = new RegionLedger(file, plan)) {
            check(l.state("qa_outpost_a") == RegionState.UNDISCOVERED, "fresh region starts UNDISCOVERED");
            check(l.operationalState("qa_outpost_a") == RegionOperationalState.ACTIVE, "fresh region ACTIVE");

            // Illegal transitions & undiscovered anti-bypass
            check(!l.requestTransition("qa_outpost_a", RegionState.REPAIRING, 3, c -> true), "cannot skip UNDISCOVERED -> REPAIRING");
            check(!l.requestTransition("qa_outpost_a", RegionState.RESTORED, 3, c -> true), "cannot skip UNDISCOVERED -> RESTORED");
            check(l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_visit", "ev-early", 1), 0, c -> true) == 0,
                    "undiscovered region blocks gameplay credits");
            check(l.reserveDonation("qa_outpost_a", "tx-early", ALPHA, "Alpha", "qa_a_torch", 4, 0, c -> true).isEmpty(),
                    "undiscovered region blocks donations");
            check(!l.recordStoryReplay("qa_outpost_a", LATE, "Latecomer"), "undiscovered region blocks story replay");
            check(!l.discover("qa_outpost_b", ALPHA, "Alpha", 1, c -> true), "region B blocked until prereq region A is RESTORED");

            // Era 1 discovery (UNDISCOVERED -> INVESTIGATING)
            check(l.discover("qa_outpost_a", ALPHA, "Alpha", 0, c -> false), "Era 1 discovers region A");
            check(l.state("qa_outpost_a") == RegionState.INVESTIGATING, "region A now INVESTIGATING");
            check(!l.discover("qa_outpost_a", BETA, "Beta", 0, c -> false), "duplicate discovery rejected");
            check(!l.requestTransition("qa_outpost_a", RegionState.RESTORED, 3, c -> true), "cannot skip INVESTIGATING -> RESTORED");

            // Locked Era 2 goal cannot be touched during INVESTIGATING
            check(l.reserveDonation("qa_outpost_a", "tx-rep-early", ALPHA, "Alpha", "qa_a_copper", 5, 1, c -> true).isEmpty(),
                    "REPAIRING goal blocked during INVESTIGATING");

            // Solo incremental + multiplayer teamwork during Era 1
            check(l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_visit", "visit-1", 1), 0, c -> false) == 1,
                    "Alpha completes visit (+10 pts)");
            check(l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_visit", "visit-1", 1), 0, c -> false) == 0,
                    "duplicate eventId rejected");
            check(l.credit(new RegionLedger.Credit("qa_outpost_a", BETA, "Beta", "qa_a_kill", "mob-1", 1), 0, c -> false) == 1, "Beta kill 1");
            check(l.credit(new RegionLedger.Credit("qa_outpost_a", BETA, "Beta", "qa_a_kill", "mob-2", 1), 0, c -> false) == 1, "Beta kill 2");
            check(l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_kill", "mob-3", 1), 0, c -> false) == 1, "Alpha kill 3");
            check(l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_kill", "mob-4", 1), 0, c -> false) == 1, "Alpha kill 4");
            check(l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_kill", "mob-5", 1), 0, c -> false) == 0, "overcap kill ignored");

            var d1 = l.reserveDonation("qa_outpost_a", "tx-t1", BETA, "Beta", "qa_a_torch", 8, 0, c -> false).orElseThrow();
            check(l.resolveDonation("qa_outpost_a", d1.txId(), true), "Beta donates 8 torches");
            var d2 = l.reserveDonation("qa_outpost_a", "tx-t2", ALPHA, "Alpha", "qa_a_torch", 50, 0, c -> false).orElseThrow();
            check(d2.amount() == 8, "Alpha overcap donation clamped from 50 to 8");
            check(l.resolveDonation("qa_outpost_a", d2.txId(), true), "Alpha finishes torches");

            check(l.stageComplete("qa_outpost_a", RegionState.INVESTIGATING), "INVESTIGATING goals complete");
            check("AVAILABLE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA)),
                    "Alpha (18 pts >= 10) receives investigating receipt");
            check("NONE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, BETA)),
                    "Beta (8 pts < 10) does not receive investigating receipt");

            // Era II + Chapter 1 gate MUST NOT be bypassed!
            check(!l.readyToAdvanceTo("qa_outpost_a", RegionState.REPAIRING, 0, c -> true), "Era 0 blocks REPAIRING transition");
            check(!l.requestTransition("qa_outpost_a", RegionState.REPAIRING, 0, c -> true), "cannot request REPAIRING in Era 0");
            check(!l.readyToAdvanceTo("qa_outpost_a", RegionState.REPAIRING, 1, c -> false), "missing required chapter 1 blocks REPAIRING");

            // Era II + Chapter 1 satisfied -> INVESTIGATING -> REPAIRING
            check(l.requestTransition("qa_outpost_a", RegionState.REPAIRING, 1, c -> c == 1), "Era 1 + ch1 requests REPAIRING");
            check(l.beginApply("qa_outpost_a", RegionState.REPAIRING), "beginApply REPAIRING");
            check(!l.confirmApply("qa_outpost_a", RegionState.REPAIRING, false, Map.of()), "unverified confirmApply rejected");
            check(l.confirmApply("qa_outpost_a", RegionState.REPAIRING, true, Map.of()), "verified confirmApply REPAIRING");
            check(l.state("qa_outpost_a") == RegionState.REPAIRING, "region A now REPAIRING");

            // Complete REPAIRING goals
            var dc = l.reserveDonation("qa_outpost_a", "tx-cu", BETA, "Beta", "qa_a_copper", 20, 1, c -> true).orElseThrow();
            check(l.resolveDonation("qa_outpost_a", dc.txId(), true), "Beta donates 20 copper");
            var dsf = l.reserveDonation("qa_outpost_a", "tx-sf", ALPHA, "Alpha", "qa_a_board", 2, 1, c -> true).orElseThrow();
            check(l.resolveDonation("qa_outpost_a", dsf.txId(), true), "Alpha donates 2 SF boards");
            check(l.recordMachinePlacement("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha", "1001_64_1001", 1, c -> true) == 1, "Alpha machine 1");
            check(l.recordMachinePlacement("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha", "1002_64_1001", 1, c -> true) == 1, "Alpha machine 2");
            check(l.stageComplete("qa_outpost_a", RegionState.REPAIRING), "REPAIRING goals complete");

            check("AVAILABLE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_REPAIRING, ALPHA)), "Alpha gets repairing receipt");
            check("AVAILABLE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_REPAIRING, BETA)), "Beta gets repairing receipt");

            // Transition REPAIRING -> RESTORED (requires both criticalVerified AND machinesVerified!)
            check(l.requestTransition("qa_outpost_a", RegionState.RESTORED, 1, c -> true), "request RESTORED");
            check(l.beginApply("qa_outpost_a", RegionState.RESTORED), "beginApply RESTORED");
            check(!l.confirmApply("qa_outpost_a", RegionState.RESTORED, true, false, Map.of()),
                    "confirmApply RESTORED rejected when machinesVerified=false");
            check(l.confirmApply("qa_outpost_a", RegionState.RESTORED, true, true, Map.of("deco_1", "SKIPPED")),
                    "confirm RESTORED with verified machines & degraded decorative");
            check(l.state("qa_outpost_a") == RegionState.RESTORED, "region A RESTORED");
            check(l.degradedAnchors("qa_outpost_a").containsKey("deco_1"), "degraded decorative recorded");

            check(l.isDistinguished("qa_outpost_a", ALPHA), "Alpha awarded distinguished contributor");
            check(!l.isDistinguished("qa_outpost_a", BETA), "Beta below distinguished threshold");
            check("AVAILABLE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_DISTINGUISHED, ALPHA)), "Alpha gets distinguished receipt");
            check(l.rankings("qa_outpost_a").size() == 2 && l.rankings("qa_outpost_a").getFirst().playerUuid().equals(ALPHA), "rankings sorted correctly");

            // Latecomer personal story replay: allowed after restore, ZERO shared contribution rewards!
            check(l.recordStoryReplay("qa_outpost_a", LATE, "Latecomer"), "latecomer replays story");
            check(l.hasReplayedStory("qa_outpost_a", LATE), "latecomer replay recorded");
            check(!l.recordStoryReplay("qa_outpost_a", LATE, "Latecomer"), "duplicate story replay no-op");
            check("NONE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, LATE)), "latecomer gets NO investigating shared reward");
            check("NONE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_REPAIRING, LATE)), "latecomer gets NO repairing shared reward");
            check("NONE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_DISTINGUISHED, LATE)), "latecomer gets NO distinguished reward");

            check(l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA), "Alpha begins investigating claim");
            check(l.resolveClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA, true), "Alpha settles investigating claim");
            check(l.recordStoryReplay("qa_outpost_a", ALPHA, "Alpha"), "Alpha replays story");
            check("DONE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA)), "Alpha DONE receipt never reopened by replay");

            check(l.discover("qa_outpost_b", LATE, "Latecomer", 1, c -> true), "region B unlocks after region A RESTORED");
        }
    }

    private static void testConcurrencyAndIdempotency(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(QA_YAML);
        Path file = dir.resolve("regions-v1.properties");
        try (RegionLedger l = new RegionLedger(file, plan)) {
            check(l.discover("qa_outpost_a", ALPHA, "Alpha", 0, c -> true), "conc discover");

            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                CountDownLatch start = new CountDownLatch(1);
                AtomicInteger sumCredited = new AtomicInteger(0);
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    futures.add(pool.submit(() -> {
                        try {
                            start.await();
                            int c = l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_kill", "same-mob-uuid", 1), 0, x -> true);
                            sumCredited.addAndGet(c);
                        } catch (Exception ex) {
                            throw new RuntimeException(ex);
                        }
                    }));
                }
                start.countDown();
                for (Future<?> f : futures) f.get();
                check(sumCredited.get() == 1 && l.count("qa_outpost_a", "qa_a_kill") == 1,
                        "concurrent duplicate eventId credited strictly once");

                CountDownLatch start2 = new CountDownLatch(1);
                AtomicInteger reservedCount = new AtomicInteger(0);
                List<Future<?>> f2 = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    final int idx = i;
                    f2.add(pool.submit(() -> {
                        try {
                            start2.await();
                            var res = l.reserveDonation("qa_outpost_a", "race-tx-" + idx, ALPHA, "Alpha", "qa_a_torch", 10, 0, x -> true);
                            if (res.isPresent()) reservedCount.incrementAndGet();
                        } catch (Exception ex) {
                            throw new RuntimeException(ex);
                        }
                    }));
                }
                start2.countDown();
                for (Future<?> f : f2) f.get();
                check(reservedCount.get() == 1 && l.pendingDonation("qa_outpost_a").isPresent(),
                        "concurrent donation reservations allow strictly 1 pending tx");
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static void testDonationClaimAndSupplyFaultRecovery(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(QA_YAML);
        Path file = dir.resolve("regions-v1.properties");
        String tx1 = "tx-crash-before-debit";
        String tx2 = "tx-crash-after-debit";

        try (RegionLedger l = new RegionLedger(file, plan)) {
            l.discover("qa_outpost_a", ALPHA, "Alpha", 0, c -> true);
            var d = l.reserveDonation("qa_outpost_a", tx1, ALPHA, "Alpha", "qa_a_torch", 6, 0, c -> true).orElseThrow();
            check(d.amount() == 6 && l.count("qa_outpost_a", "qa_a_torch") == 0, "reserve does not pre-credit");
            check(l.reserveDonation("qa_outpost_a", "tx-other", BETA, "Beta", "qa_a_torch", 2, 0, c -> true).isEmpty(),
                    "pending tx blocks concurrent donation on same region");
        }
        try (RegionLedger l = new RegionLedger(file, plan)) {
            check(l.pendingDonation("qa_outpost_a").orElseThrow().txId().equals(tx1), "pending tx survives restart");
            check(l.resolveDonation("qa_outpost_a", tx1, false), "console resolve not-debited aborts cleanly");
            check(l.count("qa_outpost_a", "qa_a_torch") == 0 && l.pendingDonation("qa_outpost_a").isEmpty(), "aborted tx leaves count 0");

            var d2 = l.reserveDonation("qa_outpost_a", tx2, ALPHA, "Alpha", "qa_a_torch", 16, 0, c -> true).orElseThrow();
            check(d2.amount() == 16, "reserved full 16");
        }
        try (RegionLedger l = new RegionLedger(file, plan)) {
            check(l.pendingDonation("qa_outpost_a").orElseThrow().txId().equals(tx2), "post-debit tx survives restart");
            check(l.resolveDonation("qa_outpost_a", tx2, true), "console resolve debited commits once");
            check(!l.resolveDonation("qa_outpost_a", tx2, true), "duplicate resolve rejected");
            check(l.count("qa_outpost_a", "qa_a_torch") == 16, "committed count=16");

            l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_visit", "v1", 1), 0, c -> true);
            l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_kill", "k1", 4), 0, c -> true);
            check("AVAILABLE".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA)), "receipt AVAILABLE");
            check(l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA), "beginClaim marks IN_FLIGHT");
            check(!l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA), "IN_FLIGHT blocks retry");
        }
        try (RegionLedger l = new RegionLedger(file, plan)) {
            check("IN_FLIGHT".equals(l.receipt("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA)), "IN_FLIGHT survives restart");
            check(!l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA), "post-restart retry blocked while IN_FLIGHT");
            check(l.resolveClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA, false), "resolve not-delivered restores AVAILABLE");
            check(l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA), "re-claim after not-delivered");
            check(l.resolveClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA, true), "resolve delivered marks DONE");
            check(!l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA), "DONE never re-claimed");

            l.requestTransition("qa_outpost_a", RegionState.REPAIRING, 1, c -> true);
            l.beginApply("qa_outpost_a", RegionState.REPAIRING);
            l.confirmApply("qa_outpost_a", RegionState.REPAIRING, true, Map.of());
            var dCu = l.reserveDonation("qa_outpost_a", "tx-c", ALPHA, "Alpha", "qa_a_copper", 20, 1, c -> true).orElseThrow();
            l.resolveDonation("qa_outpost_a", dCu.txId(), true);
            var dSf = l.reserveDonation("qa_outpost_a", "tx-s", ALPHA, "Alpha", "qa_a_board", 2, 1, c -> true).orElseThrow();
            l.resolveDonation("qa_outpost_a", dSf.txId(), true);
            l.recordMachinePlacement("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha", "1001_64_1001", 1, c -> true);
            l.recordMachinePlacement("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha", "1002_64_1001", 1, c -> true);
            l.requestTransition("qa_outpost_a", RegionState.RESTORED, 1, c -> true);
            l.beginApply("qa_outpost_a", RegionState.RESTORED);
            l.confirmApply("qa_outpost_a", RegionState.RESTORED, true, true, Map.of());

            check(l.beginDailySupply("qa_outpost_a", "2026-12-25", LATE), "daily supply IN_FLIGHT on day 1");
            check(!l.beginDailySupply("qa_outpost_a", "2026-12-25", LATE), "concurrent daily supply blocked while IN_FLIGHT");
        }
        try (RegionLedger l = new RegionLedger(file, plan)) {
            check("IN_FLIGHT".equals(l.dailySupplyStatus("qa_outpost_a", "2026-12-25", LATE)), "daily supply IN_FLIGHT survives restart");
            check(!l.beginDailySupply("qa_outpost_a", "2026-12-25", LATE), "restart does not allow stacking daily supply");
            check(l.resolveDailySupply("qa_outpost_a", "2026-12-25", LATE, true), "daily supply settled DONE");
            check(!l.beginDailySupply("qa_outpost_a", "2026-12-25", LATE), "second claim same day rejected");
            check(l.beginDailySupply("qa_outpost_a", "2026-12-26", LATE), "next Beijing day allows exactly 1 claim");
            check(l.resolveDailySupply("qa_outpost_a", "2026-12-26", LATE, true), "day 2 settled DONE");
        }
    }

    /**
     * Requirement 2 regression:
     * - Designated install_slots enforced (non-slot coordinate rejected)
     * - Breaking machine drops readyCount while preserving historical contribution (count & contrib)
     * - Broken machine marks goal/stage INCOMPLETE, cancels pending REQUESTED->RESTORED, and reopens goal
     * - Re-installing at broken slot restores readiness WITHOUT granting extra farmed contribution
     */
    private static void testSfPlaceSlotsReadinessAndAntiFarm(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(QA_YAML);
        Path file = dir.resolve("regions-v1.properties");
        try (RegionLedger l = new RegionLedger(file, plan)) {
            l.discover("qa_outpost_a", ALPHA, "Alpha", 0, c -> true);
            l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_visit", "v1", 1), 0, c -> true);
            l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_kill", "k1", 4), 0, c -> true);
            var dt = l.reserveDonation("qa_outpost_a", "t1", ALPHA, "Alpha", "qa_a_torch", 16, 0, c -> true).orElseThrow();
            l.resolveDonation("qa_outpost_a", dt.txId(), true);
            l.requestTransition("qa_outpost_a", RegionState.REPAIRING, 1, c -> true);
            l.beginApply("qa_outpost_a", RegionState.REPAIRING);
            l.confirmApply("qa_outpost_a", RegionState.REPAIRING, true, Map.of());
            var dCu = l.reserveDonation("qa_outpost_a", "cu", ALPHA, "Alpha", "qa_a_copper", 20, 1, c -> true).orElseThrow();
            l.resolveDonation("qa_outpost_a", dCu.txId(), true);
            var dSf = l.reserveDonation("qa_outpost_a", "sf", ALPHA, "Alpha", "qa_a_board", 2, 1, c -> true).orElseThrow();
            l.resolveDonation("qa_outpost_a", dSf.txId(), true);

            // 1. Placement outside designated install_slots is REJECTED!
            var badSlot = l.recordMachinePlacementDetailed("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha",
                    "1010_64_1010", "SOLAR_GENERATOR", 1, c -> true);
            check(!badSlot.activated() && badSlot.historicalCredited() == 0 && "OUTSIDE_INSTALL_SLOTS".equals(badSlot.reason()),
                    "sfplace outside designated install_slots rejected");

            // 2. Wrong machine ID rejected
            var badId = l.recordMachinePlacementDetailed("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha",
                    "1001_64_1001", "ELECTRIC_FURNACE", 1, c -> true);
            check(!badId.activated() && "WRONG_MACHINE_ID".equals(badId.reason()), "sfplace wrong machine ID rejected");

            // 3. Place #1 at designated slot (1001,64,1001) -> +1 historical, ready=1/2
            var p1 = l.recordMachinePlacementDetailed("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha",
                    "1001_64_1001", "SOLAR_GENERATOR", 1, c -> true);
            check(p1.activated() && p1.historicalCredited() == 1 && l.count("qa_outpost_a", "qa_a_machine") == 1
                    && l.readyCount("qa_outpost_a", "qa_a_machine") == 1, "slot #1 placement credits 1 and ready=1");

            // 4. Break #1 -> ready drops to 0, historical contribution preserved at 1!
            check(l.markMachineBroken("qa_outpost_a", "1001_64_1001"), "mark slot #1 broken");
            check(l.readyCount("qa_outpost_a", "qa_a_machine") == 0, "broken machine drops readyCount to 0");
            check(l.count("qa_outpost_a", "qa_a_machine") == 1 && l.contribution("qa_outpost_a", "qa_a_machine", ALPHA) == 1,
                    "historical contribution preserved separately from readiness");

            // 5. Re-place at SAME broken slot (1001,64,1001) -> restores readiness to 1, ZERO extra farmed contribution!
            var reSame = l.recordMachinePlacementDetailed("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha",
                    "1001_64_1001", "SOLAR_GENERATOR", 1, c -> true);
            check(reSame.activated() && reSame.historicalCredited() == 0
                    && l.readyCount("qa_outpost_a", "qa_a_machine") == 1
                    && l.count("qa_outpost_a", "qa_a_machine") == 1,
                    "re-placing at broken slot restores readiness=1 without farming credit");

            // 6. Break #1 again and move to slot #2 (1002,64,1001) -> restores readiness to 1, ZERO extra credit!
            l.markMachineBroken("qa_outpost_a", "1001_64_1001");
            var moveRep = l.recordMachinePlacementDetailed("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha",
                    "1002_64_1001", "COAL_GENERATOR", 1, c -> true);
            check(moveRep.activated() && moveRep.historicalCredited() == 0
                    && l.readyCount("qa_outpost_a", "qa_a_machine") == 1
                    && l.count("qa_outpost_a", "qa_a_machine") == 1,
                    "moving single broken machine to another slot restores readiness without farming credit");

            // 7. Install genuine second simultaneous machine at slot #3 (1003,64,1001) -> ready=2/2, historical=2/2!
            var p2 = l.recordMachinePlacementDetailed("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha",
                    "1003_64_1001", "SOLAR_GENERATOR", 1, c -> true);
            check(p2.activated() && p2.historicalCredited() == 1
                    && l.readyCount("qa_outpost_a", "qa_a_machine") == 2
                    && l.isGoalComplete("qa_outpost_a", "qa_a_machine")
                    && l.stageComplete("qa_outpost_a", RegionState.REPAIRING),
                    "2 genuine simultaneous machines complete sfplace goal and REPAIRING stage");

            // 8. Request RESTORED, then break slot #3 BEFORE dawn -> MUST NOT remain complete or REQUESTED!
            check(l.requestTransition("qa_outpost_a", RegionState.RESTORED, 1, c -> true), "request RESTORED while 2/2 ready");
            check("REQUESTED".equals(l.transition("qa_outpost_a")), "transition is REQUESTED");

            check(l.markMachineBroken("qa_outpost_a", "1003_64_1001"), "break slot #3 before dawn");
            check(l.readyCount("qa_outpost_a", "qa_a_machine") == 1 && l.count("qa_outpost_a", "qa_a_machine") == 2,
                    "break before dawn drops readyCount to 1/2 while keeping historical 2/2");
            check(!l.isGoalComplete("qa_outpost_a", "qa_a_machine") && !l.stageComplete("qa_outpost_a", RegionState.REPAIRING),
                    "broken machine makes goal & stage INCOMPLETE (fixes false completion bug!)");
            check("NONE".equals(l.transition("qa_outpost_a")),
                    "breaking machine automatically cancels pending REQUESTED->RESTORED transition");
            check(!l.readyToAdvanceTo("qa_outpost_a", RegionState.RESTORED, 1, c -> true),
                    "cannot advance to RESTORED while readyCount < target");
            check(l.goalOpen("qa_outpost_a", "qa_a_machine", 1, c -> true),
                    "sfplace goal re-opens for genuine re-installation");
            check(!l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_REPAIRING, ALPHA),
                    "repairing receipt cannot be claimed while required sfplace machine is broken before RESTORED");

            // 9. Beta re-installs replacement machine at slot #3 -> readiness restored 2/2, RESTORED now allowed!
            var fix3 = l.recordMachinePlacementDetailed("qa_outpost_a", "qa_a_machine", BETA, "Beta",
                    "1003_64_1001", "COAL_GENERATOR", 1, c -> true);
            check(fix3.activated() && fix3.historicalCredited() == 0
                    && l.readyCount("qa_outpost_a", "qa_a_machine") == 2
                    && l.stageComplete("qa_outpost_a", RegionState.REPAIRING),
                    "re-installing slot #3 restores 2/2 readiness cleanly");
            check(l.requestTransition("qa_outpost_a", RegionState.RESTORED, 1, c -> true),
                    "RESTORED re-requested after real machine restored");
        }
    }

    /**
     * Requirement 7 regression:
     * - Historical SETTLED (DONE) daily supply records older than retentionDays are pruned cleanly
     * - Unsettled IN_FLIGHT daily supply records, recent/today records, pending tx.*, valid receipts,
     *   and permanent player contributions MUST NEVER be pruned!
     */
    private static void testDailySupplyPruningPreservesProtectedData(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(QA_YAML);
        Path file = dir.resolve("prune-regions.properties");

        try (RegionLedger l = new RegionLedger(file, plan)) {
            // Advance qa_outpost_a to RESTORED with receipts, distinguished honors, replay, and permanent contributions
            l.discover("qa_outpost_a", ALPHA, "Alpha", 0, c -> true);
            l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_visit", "v1", 1), 0, c -> true);
            l.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_kill", "k1", 4), 0, c -> true);
            var dt = l.reserveDonation("qa_outpost_a", "t1", ALPHA, "Alpha", "qa_a_torch", 16, 0, c -> true).orElseThrow();
            l.resolveDonation("qa_outpost_a", dt.txId(), true);
            l.requestTransition("qa_outpost_a", RegionState.REPAIRING, 1, c -> true);
            l.beginApply("qa_outpost_a", RegionState.REPAIRING);
            l.confirmApply("qa_outpost_a", RegionState.REPAIRING, true, Map.of());
            var dCu = l.reserveDonation("qa_outpost_a", "cu", BETA, "Beta", "qa_a_copper", 20, 1, c -> true).orElseThrow();
            l.resolveDonation("qa_outpost_a", dCu.txId(), true);
            var dSf = l.reserveDonation("qa_outpost_a", "sf", ALPHA, "Alpha", "qa_a_board", 2, 1, c -> true).orElseThrow();
            l.resolveDonation("qa_outpost_a", dSf.txId(), true);
            l.recordMachinePlacement("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha", "1001_64_1001", 1, c -> true);
            l.recordMachinePlacement("qa_outpost_a", "qa_a_machine", ALPHA, "Alpha", "1002_64_1001", 1, c -> true);
            l.requestTransition("qa_outpost_a", RegionState.RESTORED, 1, c -> true);
            l.beginApply("qa_outpost_a", RegionState.RESTORED);
            l.confirmApply("qa_outpost_a", RegionState.RESTORED, true, true, Map.of());
            l.recordStoryReplay("qa_outpost_a", LATE, "Latecomer");
            // Leave one receipt AVAILABLE, one IN_FLIGHT, one DONE
            l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA);
            l.resolveClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA, true); // DONE
            l.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_REPAIRING, ALPHA); // IN_FLIGHT

            // Open qa_outpost_b and leave a pending donation tx.* on it
            l.discover("qa_outpost_b", BETA, "Beta", 1, c -> true);
            l.credit(new RegionLedger.Credit("qa_outpost_b", BETA, "Beta", "qa_b_visit", "bv1", 1), 1, c -> true);
            l.requestTransition("qa_outpost_b", RegionState.REPAIRING, 1, c -> true);
            l.beginApply("qa_outpost_b", RegionState.REPAIRING);
            l.confirmApply("qa_outpost_b", RegionState.REPAIRING, true, Map.of());
            l.reserveDonation("qa_outpost_b", "pending-tx-b", BETA, "Beta", "qa_b_wood", 4, 1, c -> true).orElseThrow();

            // Seed daily supply records across multiple dates (today = 2026-12-25, retention = 14 -> cutoff = 2026-12-11)
            // 1. Old settled DONE (2026-12-01, 2026-12-10) -> ELIGIBLE FOR PRUNING
            l.beginDailySupply("qa_outpost_a", "2026-12-01", ALPHA);
            l.resolveDailySupply("qa_outpost_a", "2026-12-01", ALPHA, true);
            l.beginDailySupply("qa_outpost_a", "2026-12-10", BETA);
            l.resolveDailySupply("qa_outpost_a", "2026-12-10", BETA, true);
            // 2. Old UNSETTLED IN_FLIGHT (2026-11-20) -> MUST NOT BE PRUNED!
            l.beginDailySupply("qa_outpost_a", "2026-11-20", LATE);
            // 3. Boundary settled DONE (2026-12-11 == cutoff) & recent DONE (2026-12-25 == today) -> MUST NOT BE PRUNED!
            l.beginDailySupply("qa_outpost_a", "2026-12-11", ALPHA);
            l.resolveDailySupply("qa_outpost_a", "2026-12-11", ALPHA, true);
            l.beginDailySupply("qa_outpost_a", "2026-12-25", ALPHA);
            l.resolveDailySupply("qa_outpost_a", "2026-12-25", ALPHA, true);

            int pruned = l.pruneSettledDailySupply(LocalDate.of(2026, 12, 25), 14);
            check(pruned == 2, "pruned exactly 2 settled daily supply records older than 14 days");
            check(l.pruneSettledDailySupply(LocalDate.of(2026, 12, 25), 14) == 0, "second prune is clean no-op");
        }

        // Reload from disk and verify ALL protected records survived intact!
        try (RegionLedger reloaded = new RegionLedger(file, plan)) {
            check("NONE".equals(reloaded.dailySupplyStatus("qa_outpost_a", "2026-12-01", ALPHA)), "old DONE 2026-12-01 removed");
            check("NONE".equals(reloaded.dailySupplyStatus("qa_outpost_a", "2026-12-10", BETA)), "old DONE 2026-12-10 removed");
            check("IN_FLIGHT".equals(reloaded.dailySupplyStatus("qa_outpost_a", "2026-11-20", LATE)),
                    "old unresolved IN_FLIGHT daily supply NEVER pruned");
            check("DONE".equals(reloaded.dailySupplyStatus("qa_outpost_a", "2026-12-11", ALPHA)),
                    "cutoff-day DONE daily supply preserved");
            check("DONE".equals(reloaded.dailySupplyStatus("qa_outpost_a", "2026-12-25", ALPHA)),
                    "today DONE daily supply preserved");
            check(reloaded.pendingDonation("qa_outpost_b").map(d -> "pending-tx-b".equals(d.txId())).orElse(false),
                    "pending donation tx NEVER pruned");
            check("DONE".equals(reloaded.receipt("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA))
                    && "IN_FLIGHT".equals(reloaded.receipt("qa_outpost_a", RegionLedger.RECEIPT_REPAIRING, ALPHA))
                    && "AVAILABLE".equals(reloaded.receipt("qa_outpost_a", RegionLedger.RECEIPT_DISTINGUISHED, ALPHA))
                    && "AVAILABLE".equals(reloaded.receipt("qa_outpost_a", RegionLedger.RECEIPT_REPAIRING, BETA)),
                    "ALL reward receipts (AVAILABLE/IN_FLIGHT/DONE) preserved");
            check(reloaded.totalScore("qa_outpost_a", ALPHA) > 50.0
                    && reloaded.totalScore("qa_outpost_a", BETA) == 20.0
                    && reloaded.isDistinguished("qa_outpost_a", ALPHA)
                    && reloaded.hasReplayedStory("qa_outpost_a", LATE)
                    && "Alpha".equals(reloaded.cachedPlayerName(ALPHA)),
                    "ALL permanent player contributions, honors, names, and replay stamps preserved");
        }
    }

    private static void testApplyCrashIsolationLockMigrationAndExtendedFingerprint(Path dir) throws Exception {
        Files.createDirectories(dir);
        RegionPlan plan = RegionPlan.parse(QA_YAML);
        Path file = dir.resolve("regions-v1.properties");

        try (RegionLedger l1 = new RegionLedger(file, plan)) {
            boolean lockBlocked = false;
            try (RegionLedger l2 = new RegionLedger(file, plan)) {
                // should not reach
            } catch (IOException expected) {
                lockBlocked = true;
            }
            check(lockBlocked, "exclusive FileLock blocks second writer");

            l1.discover("qa_outpost_a", ALPHA, "Alpha", 0, c -> true);
            l1.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_visit", "v1", 1), 0, c -> true);
            l1.credit(new RegionLedger.Credit("qa_outpost_a", ALPHA, "Alpha", "qa_a_kill", "k1", 4), 0, c -> true);
            var dt = l1.reserveDonation("qa_outpost_a", "t1", ALPHA, "Alpha", "qa_a_torch", 16, 0, c -> true).orElseThrow();
            l1.resolveDonation("qa_outpost_a", dt.txId(), true);
            l1.requestTransition("qa_outpost_a", RegionState.REPAIRING, 1, c -> true);
            l1.beginApply("qa_outpost_a", RegionState.REPAIRING);
        }

        try (RegionLedger reloaded = new RegionLedger(file, plan)) {
            check(reloaded.operationalState("qa_outpost_a") == RegionOperationalState.FAULT_PAUSED,
                    "interrupted APPLYING enters FAULT_PAUSED on restart");
            check(reloaded.operationalState("qa_outpost_b") == RegionOperationalState.ACTIVE,
                    "unrelated region B stays ACTIVE (single-region fault isolation)");
            check(!reloaded.resumeRegion("qa_outpost_a"), "cannot resumeRegion directly from FAULT_PAUSED");
            check(!reloaded.recover("qa_outpost_a", true, false), "recover new rejected when world unverified");
            check(reloaded.recover("qa_outpost_a", false, true), "recover old clears FAULT_PAUSED back to INVESTIGATING");
            check(reloaded.state("qa_outpost_a") == RegionState.INVESTIGATING
                    && reloaded.operationalState("qa_outpost_a") == RegionOperationalState.ACTIVE,
                    "recovered region back to ACTIVE INVESTIGATING");

            check(reloaded.pauseRegion("qa_outpost_a"), "pauseRegion transitions to PAUSED");
            check(!reloaded.beginClaim("qa_outpost_a", RegionLedger.RECEIPT_INVESTIGATING, ALPHA), "PAUSED blocks claim");
            check(reloaded.resumeRegion("qa_outpost_a"), "resumeRegion transitions back to ACTIVE");

            reloaded.requestTransition("qa_outpost_a", RegionState.REPAIRING, 1, c -> true);
            reloaded.beginApply("qa_outpost_a", RegionState.REPAIRING);
            reloaded.confirmApply("qa_outpost_a", RegionState.REPAIRING, true, Map.of());
            check(reloaded.rollbackState("qa_outpost_a", RegionState.INVESTIGATING, true), "console rollback REPAIRING -> INVESTIGATING");
            check(reloaded.state("qa_outpost_a") == RegionState.INVESTIGATING
                    && reloaded.operationalState("qa_outpost_a") == RegionOperationalState.PAUSED,
                    "rollback lands in PAUSED target state");

            // Test clearReconciledFault for settled state (transition == NONE)
            reloaded.markFaultPaused("qa_outpost_a", "LEDGER_AHEAD_OF_WORLD");
            check(!reloaded.clearReconciledFault("qa_outpost_a", false), "clearReconciledFault requires worldVerified=true");
            check(reloaded.clearReconciledFault("qa_outpost_a", true)
                    && reloaded.operationalState("qa_outpost_a") == RegionOperationalState.ACTIVE,
                    "clearReconciledFault restores ACTIVE after verified reapply");

            boolean ioFailed = false;
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
                 FileLock hold = ch.lock()) {
                try { reloaded.pauseGlobal(true); } catch (IOException expected) { ioFailed = true; }
            }
            check(ioFailed && reloaded.storageFault(), "real disk IOException marks storageFault");
        }
        try (RegionLedger okAfterIo = new RegionLedger(file, plan)) {
            check(!okAfterIo.globalPaused() && okAfterIo.state("qa_outpost_a") == RegionState.INVESTIGATING,
                    "prior valid state survives disk IOException intact");
        }

        // Ordinary prose edits MUST NOT change fingerprint or invalidate existing ledger!
        String proseEditedYaml = QA_YAML
                .replace("QA测试前哨A", "改写后的前哨标题")
                .replace("初始调查说明", "改写后的调查文案摘要")
                .replace("QA火把", "应急火把（新文案）")
                .replace("QA纪念旗", "新旗帜名称")
                .replace("测试用途", "新展示文案说明")
                .replace("初始称号", "新荣誉称号")
                .replace("QA前哨A正式点亮。", "全新广播文案！")
                .replace("第一段QA档案记录。", "修订后的故事档案文案。");
        RegionPlan prosePlan = RegionPlan.parse(proseEditedYaml);
        check(prosePlan.region("qa_outpost_a").orElseThrow().fingerprint()
                .equals(plan.region("qa_outpost_a").orElseThrow().fingerprint()),
                "ordinary prose edits preserve exact region structural fingerprint");
        try (RegionLedger loadedWithNewProse = new RegionLedger(file, prosePlan)) {
            check(loadedWithNewProse.state("qa_outpost_a") == RegionState.INVESTIGATING,
                    "ledger loads seamlessly after ordinary prose edits");
        }

        // Structural edits (center coords, install_slots, required_chapters, rewards) MUST trigger fingerprint drift!
        for (var entry : Map.of(
                "center coord change", QA_YAML.replace("center: [1000, 64, 1000]", "center: [1005, 64, 1000]"),
                "install_slot change", QA_YAML.replace("[1003, 64, 1001]", "[1004, 64, 1001]"),
                "prereq chapter change", QA_YAML.replace("required_chapters: [1]", "required_chapters: [2]"),
                "reward amount change", QA_YAML.replace("id: BREAD, amount: 4", "id: BREAD, amount: 8"),
                "protected chunk change", QA_YAML.replace("- [62, 62]", "- [63, 62]")
        ).entrySet()) {
            RegionPlan drifted = RegionPlan.parse(entry.getValue());
            boolean rejected = false;
            try (RegionLedger ignored = new RegionLedger(file, drifted)) {} catch (IOException expected) { rejected = true; }
            check(rejected, "extended structural fingerprint catches " + entry.getKey() + " (fail-closed)");
        }

        // Schema 0 -> 1 compatibility migration with backup
        Path migFile = dir.resolve("migrate.properties");
        Files.writeString(migFile, """
                schema=0
                region.qa_outpost_a.state=UNDISCOVERED
                region.qa_outpost_a.paused=true
                region.qa_outpost_a.fault=false
                """);
        try (RegionLedger migrated = new RegionLedger(migFile, plan)) {
            check(migrated.operationalState("qa_outpost_a") == RegionOperationalState.PAUSED,
                    "schema=0 migrated paused=true -> PAUSED");
            check(migrated.state("qa_outpost_b") == RegionState.UNDISCOVERED,
                    "new region B initialized seamlessly during load");
            check(Files.exists(dir.resolve("migrate.properties.schema0.bak")),
                    "schema=0 migration created pre-migration backup");
        }

        // Unknown schema (schema=99) -> fail-closed without resetting!
        Path badSchema = dir.resolve("bad-schema.properties");
        Files.writeString(badSchema, "schema=99\nglobal.paused=false\n");
        boolean rejectedSchema = false;
        try (RegionLedger ignored = new RegionLedger(badSchema, plan)) {} catch (IOException expected) { rejectedSchema = true; }
        check(rejectedSchema && Files.readString(badSchema).contains("schema=99"), "unknown schema fails closed without wiping");
    }
}
