package io.wasteland.progression.season;

import io.wasteland.progression.season.LegacyFormatReader.LegacyFormatException;
import io.wasteland.progression.season.SeasonMigrationService.*;
import io.wasteland.progression.season.SeasonModels.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Comprehensive synthetic integration test suite for P3-A independent framework candidate.
 * Uses strictly synthetic real-P2-format fixtures (ZERO real player data, ZERO Bukkit runtime).
 */
public final class SeasonIntegrationTestSuite {

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static final UUID ALICE = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID BOB   = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");
    private static final UUID CAROL = UUID.fromString("cccccccc-0000-4000-8000-000000000003");

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("p3a-integration-qa-");
        try {
            testNonAsciiRejected();
            testDefaultLegacyModeZeroSideEffects(root.resolve("t1-default-legacy"));
            testRealP2FormatParsingAndUnknownFormatRejection(root.resolve("t2-real-p2-formats"));
            testReadOnlyDryRunAndAmbiguousAirdropDecision(root.resolve("t3-dryrun-airdrop"));
            testStageGatingC2RestartAndTamper(root.resolve("t4-stage-c2-tamper"));
            testSideEffectTwoPhaseTxVsObservationBatch(root.resolve("t5-sideeffect-tx"));
            testConcurrencyDedupeWriteFaultAndCorruption(root.resolve("t6-conc-fault"));
            testFullMigrationT06ActiveRegionWritableAndInFlight(root.resolve("t7-migration-t06-region"));
            testSecurityBoundariesOverlayDeletionMissingPointerWrongIdAndRegionGates(root.resolve("t8-security-boundaries"));
            System.out.println("P3A_INTEGRATION_CANDIDATE_TESTS_OK assertions=" + assertions);
        } finally {
            deleteRecursive(root);
        }
    }

    // ---- Synthetic real-P2-format fixture builders ----

    private static String syntheticCampaignTsv(boolean includeAirdropInC3) {
        StringBuilder sb = new StringBuilder();
        sb.append("# C|chapter|era|title|prerequisites\n");
        sb.append("# G|chapter|key|title|kind|arg|target\n");
        sb.append("C|1|1|Camp Foothold|\n");
        sb.append("G|1|c1_wood|Oak Planks|donate|OAK_PLANKS|64\n");
        sb.append("G|1|c1_visit|Signal Check|visit|13,72,12,8|1\n");
        sb.append("C|2|1|Survivor Granary|1\n");
        sb.append("G|2|c2_bread|Bread Supply|donate|BREAD|32\n");
        sb.append("G|2|c2_granary|Granary Barrels|place|BARREL|4\n");
        sb.append("C|3|1|Field Rescue|1\n");
        sb.append("G|3|c3_kill|Clear Infected|kill|managed|40\n");
        if (includeAirdropInC3) {
            sb.append("G|3|c3_drop|Emergency Airdrop|airdrop|ANY|2\n");
        }
        return sb.toString();
    }

    private static void writeRealP2Fixtures(Path dir, boolean withAirdropCount, boolean withP2aInFlight) throws Exception {
        Files.createDirectories(dir);
        Path tsv = dir.resolve("campaign.tsv");
        Files.writeString(tsv, syntheticCampaignTsv(withAirdropCount), StandardCharsets.UTF_8);
        var plan = LegacyFormatReader.readCampaignPlan(tsv);

        List<String> lines = new ArrayList<>(List.of(
                "schema=3",
                "fingerprint=" + plan.fingerprint(),
                "era=0",
                "transition=NONE",
                "paused=false",
                "count.c1_wood=64",
                "contrib.c1_wood." + ALICE + "=40",
                "contrib.c1_wood." + BOB + "=24",
                "count.c1_visit=1",
                "contrib.c1_visit." + ALICE + "=1",
                "receipt.c1." + ALICE + "=DONE",
                "receipt.c1." + BOB + "=AVAILABLE",
                "count.c2_bread=20",
                "contrib.c2_bread." + BOB + "=20",
                "count.c2_granary=2",
                "contrib.c2_granary." + CAROL + "=2",
                "count.c3_kill=17",
                "contrib.c3_kill." + ALICE + "=17"
        ));
        if (withAirdropCount) {
            lines.add("count.c3_drop=1");
            lines.add("contrib.c3_drop." + BOB + "=1");
        }
        Files.writeString(dir.resolve("campaign-v3.properties"), String.join("\n", lines) + "\n", StandardCharsets.UTF_8);

        // Real P2A-RECEIPT-LEDGER|1 format with valid SHA-256 tail
        String dummyHash = "a".repeat(64);
        String b64Eng = Base64.getEncoder().encodeToString("Engineering".getBytes(StandardCharsets.UTF_8));
        String b64Eq = Base64.getEncoder().encodeToString("Equipment".getBytes(StandardCharsets.UTF_8));
        String b64Mem = Base64.getEncoder().encodeToString("Memorial".getBytes(StandardCharsets.UTF_8));
        String bobStatus = withP2aInFlight ? "IN_FLIGHT" : "AVAILABLE";
        String p2aBody = "P2A-RECEIPT-LEDGER|1\n"
                + "chapters|1\n"
                + "C|1|" + dummyHash + "|" + dummyHash + "|" + dummyHash + "|0|1|2\n"
                + "T|IRON_INGOT|24\n"
                + "P|" + ALICE + "|75|1|75.0000000000|MAJOR|0|IRON_INGOT:18|IRON_INGOT:18|DONE|engineering|IRON_INGOT:18,TORCH:16\n"
                + "O|MAJOR|engineering|" + b64Eng + "|TORCH:16\n"
                + "O|MAJOR|equipment|" + b64Eq + "|SHIELD:1\n"
                + "O|MAJOR|memorial|" + b64Mem + "|WHITE_BANNER:1\n"
                + "P|" + BOB + "|25|1|25.0000000000|STANDARD|0|IRON_INGOT:6|IRON_INGOT:6|" + bobStatus + "|-|-\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n";
        Files.write(dir.resolve("p2a-rewards.ledger"), DurableCanonicalStore.frameCanonicalBody(p2aBody));

        // Real RegionLedger schema=1 format
        String regContent = String.join("\n",
                "schema=1",
                "global.paused=false",
                "region.old_signal_station.state=RESTORED",
                "region.old_signal_station.operational=ACTIVE",
                "region.old_signal_station.transition=NONE",
                "region.old_signal_station.ration.2026-12-26." + ALICE + "=DONE"
        ) + "\n";
        Files.writeString(dir.resolve("regions-v1.properties"), regContent, StandardCharsets.UTF_8);
    }

    private static FrozenChapterRules sampleC1() {
        return FrozenChapterRules.freeze(
                "season-2", 1, 1, 0, List.of(),
                List.of(
                        new GoalSpec("s2_c1_report", 1, true, "visit", 1, 20),
                        new GoalSpec("s2_c1_supply", 2, true, "donate", 40, 50),
                        new GoalSpec("s2_c1_patrol", 3, true, "kill", 10, 30),
                        new GoalSpec("s2_c1_bonus",  3, false, "visit", 1, 0)
                ),
                Map.of("IRON_INGOT", 48, "COAL", 36)
        );
    }

    private static FrozenChapterRules sampleC2() {
        return FrozenChapterRules.freeze(
                "season-2", 1, 2, 0, List.of(1),
                List.of(
                        new GoalSpec("s2_c2_order", 1, true, "team_order", 5, 40),
                        new GoalSpec("s2_c2_granary", 2, true, "place", 4, 60)
                ),
                Map.of("COOKED_CHICKEN", 40, "TORCH", 48)
        );
    }

    private static CompensationPolicy samplePolicy() {
        return new CompensationPolicy(
                "p3-comp-policy-v1",
                Map.of("WHITE_BANNER", 1, "GOLDEN_CARROT", 8),
                Map.of("kill", 1, "place", 2, "visit", 4)
        );
    }

    // 1. Non-ASCII rejection
    private static void testNonAsciiRejected() {
        for (String bad : List.of("P3|1\nK|a|中文\n", "P3|1\nK|a|\uD83D\uDE00\n", "P3|1\nK|a|x\r\n")) {
            boolean threw = false;
            try { DurableCanonicalStore.frameCanonicalBody(bad); } catch (IllegalArgumentException ex) { threw = true; }
            check(threw, "non-ASCII/CR rejected without silent '?' substitution");
        }
    }

    // 2. Default legacy mode creates ZERO files & never auto-switches
    private static void testDefaultLegacyModeZeroSideEffects(Path dir) throws Exception {
        writeRealP2Fixtures(dir, false, false);
        long fileCountBefore = Files.list(dir).count();
        String campSha = DurableCanonicalStore.sha256File(dir.resolve("campaign-v3.properties"));
        String p2aSha = DurableCanonicalStore.sha256File(dir.resolve("p2a-rewards.ledger"));

        try (var facade = SeasonRuntimeFacade.bootstrap(dir, dir.resolve("campaign-v3.properties"), dir.resolve("p2a-rewards.ledger"), false)) {
            check(facade.mode() == SeasonMode.LEGACY_DEFAULT, "default mode is LEGACY_DEFAULT when no pointer");
            check(facade.seasonLedger().isEmpty(), "no season ledger opened in legacy mode");
        }
        try (var facade2 = SeasonRuntimeFacade.bootstrap(dir, dir.resolve("campaign-v3.properties"), dir.resolve("p2a-rewards.ledger"), true)) {
            check(facade2.mode() == SeasonMode.LEGACY_DEFAULT, "still LEGACY_DEFAULT without explicit pointer (no auto-create)");
        }
        check(Files.list(dir).count() == fileCountBefore, "zero new files created in legacy default mode");
        check(campSha.equals(DurableCanonicalStore.sha256File(dir.resolve("campaign-v3.properties"))), "legacy campaign untouched");
        check(p2aSha.equals(DurableCanonicalStore.sha256File(dir.resolve("p2a-rewards.ledger"))), "legacy p2a untouched");
    }

    // 3. Real P2 format parsing & unknown/corrupt format rejection
    private static void testRealP2FormatParsingAndUnknownFormatRejection(Path dir) throws Exception {
        writeRealP2Fixtures(dir, false, false);
        var plan = LegacyFormatReader.readCampaignPlan(dir.resolve("campaign.tsv"));
        var camp = LegacyFormatReader.readCampaignLedger(dir.resolve("campaign-v3.properties"), plan);
        var p2a = LegacyFormatReader.readP2aReceiptLedger(dir.resolve("p2a-rewards.ledger"));
        var reg = LegacyFormatReader.readRegionLedger(dir.resolve("regions-v1.properties"));

        check(camp.completedChapters().equals(Set.of(1)), "C1 parsed as completed");
        check(camp.incompleteChapters().equals(Set.of(2, 3)), "C2, C3 parsed as incomplete");
        check(p2a.present() && p2a.settledChapters().equals(Set.of(1)) && p2a.receipts().size() == 2, "P2A ledger parsed cleanly");
        check(reg.present() && "RESTORED".equals(reg.regionStates().get("old_signal_station")), "Region ledger parsed cleanly");

        // Unknown campaign schema=99 rejected
        Path badCamp = dir.resolve("bad-camp.properties");
        Files.writeString(badCamp, Files.readString(dir.resolve("campaign-v3.properties")).replace("schema=3", "schema=99"));
        expectLegacyFormatError(() -> LegacyFormatReader.readCampaignLedger(badCamp, plan), "unknown campaign schema");

        // Unknown P2A header P2A-RECEIPT-LEDGER|2 rejected
        Path badP2a = dir.resolve("bad-p2a.ledger");
        String badP2aBody = "P2A-RECEIPT-LEDGER|2\nchapters|0\n";
        Files.write(badP2a, DurableCanonicalStore.frameCanonicalBody(badP2aBody));
        expectLegacyFormatError(() -> LegacyFormatReader.readP2aReceiptLedger(badP2a), "unknown p2a header");

        // Corrupt P2A checksum rejected
        Path corruptP2a = dir.resolve("corrupt-p2a.ledger");
        byte[] p2aBytes = Files.readAllBytes(dir.resolve("p2a-rewards.ledger"));
        p2aBytes[5] ^= 1;
        Files.write(corruptP2a, p2aBytes);
        expectLegacyFormatError(() -> LegacyFormatReader.readP2aReceiptLedger(corruptP2a), "corrupt p2a sha256");

        // Unknown Region schema=2 rejected
        Path badReg = dir.resolve("bad-reg.properties");
        Files.writeString(badReg, "schema=2\nregion.a.state=RESTORED\n");
        expectLegacyFormatError(() -> LegacyFormatReader.readRegionLedger(badReg), "unknown region schema");
    }

    // 4. Read-only dryRunPreview & ambiguous airdrop refusal
    private static void testReadOnlyDryRunAndAmbiguousAirdropDecision(Path dir) throws Exception {
        // Case A: clean fixtures -> read-only dry-run succeeds with zero files written
        Path cleanDir = dir.resolve("clean");
        writeRealP2Fixtures(cleanDir, false, false);
        long countBefore = Files.list(cleanDir).count();
        var svcClean = new SeasonMigrationService(cleanDir, cleanDir.resolve("campaign.tsv"),
                cleanDir.resolve("campaign-v3.properties"), cleanDir.resolve("p2a-rewards.ledger"),
                cleanDir.resolve("regions-v1.properties"), "mig-dry", "season-2");
        var report = svcClean.dryRunPreview(samplePolicy());
        check(report.readyToFreeze() && !report.airdropDecisionRequired(), "clean dry-run ready");
        check(report.plannedCompensations().size() == 3, "3 synthetic players planned");
        check(report.totalPlannedItems().get("BREAD") == 20, "C2 bread refund exact");
        check(Files.list(cleanDir).count() == countBefore, "dry-run writes ZERO files");

        // Case B: incomplete chapter airdrop > 0 -> explicitly requires decision & refuses settle guessing
        Path dropDir = dir.resolve("airdrop");
        writeRealP2Fixtures(dropDir, true, false);
        var svcDrop = new SeasonMigrationService(dropDir, dropDir.resolve("campaign.tsv"),
                dropDir.resolve("campaign-v3.properties"), dropDir.resolve("p2a-rewards.ledger"),
                dropDir.resolve("regions-v1.properties"), "mig-drop", "season-2");
        var dropReport = svcDrop.dryRunPreview(samplePolicy());
        check(!dropReport.readyToFreeze() && dropReport.airdropDecisionRequired(), "airdrop > 0 flags decisionRequired");
        check(dropReport.ambiguousAirdropGoals().get("c3_drop") == 1, "identifies exact airdrop goal & count");
        check(dropReport.plannedCompensations().isEmpty(), "refuses to guess compensation on ambiguous airdrop");

        svcDrop.freeze(CrashPoint.NONE);
        boolean refused = false;
        try { svcDrop.settle(samplePolicy(), CrashPoint.NONE); }
        catch (IllegalStateException ex) { refused = ex.getMessage().contains("DECISION_REQUIRED:AIRDROP_SOURCE_AMBIGUOUS"); }
        check(refused, "settle refuses to guess when incomplete airdrop count > 0");
    }

    // 5. Stage gating, C2+ restart with zero external config, optional expiration, tamper rejection
    private static void testStageGatingC2RestartAndTamper(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path f = dir.resolve("season-2-v1.ledger");
        var c1 = sampleC1();
        var c2 = sampleC2();
        try (var sl = SeasonLedger.createNew(f, "season-2", c1)) {
            check(sl.currentActiveStage(1) == 1, "C1 starts at stage 1");
            check(sl.creditObservation(1, "s2_c1_patrol", CAROL, "early-s3", 5) == 0, "stage 3 blocked at stage 1");
            check(sl.creditObservation(1, "s2_c1_report", ALICE, "s1-ok", 1) == 1, "stage 1 done");
            check(sl.currentActiveStage(1) == 2, "stage 2 active");

            var tx = sl.reserveDonationTx("tx-sup-1", 1, "s2_c1_supply", BOB, 40).orElseThrow();
            check(sl.resolveDonationTx(tx.txId(), true), "stage 2 donation resolved");
            check(sl.currentActiveStage(1) == 3, "stage 3 active");

            check(sl.creditObservation(1, "s2_c1_patrol", CAROL, "s3-ok", 10) == 10, "stage 3 done -> C1 COMPLETED");
            check(sl.isChapterCompleted(1) && !sl.isGoalOpen(1, "s2_c1_bonus"), "optional expired on COMPLETED");
            check(sl.creditObservation(1, "s2_c1_bonus", ALICE, "late-opt", 1) == 0, "no write-back after COMPLETED");

            sl.openChapter(c2);
            check(sl.isChapterOpen(2) && sl.currentActiveStage(2) == 1, "C2 opened at stage 1");
        }
        // Reopen with ZERO external config -> C2 works without NPE, altered C2 refused
        try (var reopened = SeasonLedger.openExisting(f, "season-2")) {
            check(reopened.isChapterCompleted(1) && reopened.isChapterOpen(2), "C1 & C2 restored without external config");
            check(reopened.frozenRules(2).orElseThrow().equals(c2), "C2 frozen rules restored identically");
            // Async Slimefun machine snapshot -> main-thread TeamOrderResolver adapter check
            TeamOrderResolver resolver = (snap, ch) -> Optional.of(
                    new EventCredit(ch, "s2_c2_order", ALICE, "sf-order-" + snap.facilityCoordKey() + "-" + snap.observedEpochMs(), snap.outputAmount()));
            var snap = new AsyncMachineSnapshot("wasteland", 10, 64, 20, "ELECTRIC_FURNACE", "IRON_INGOT", 5, 1000L);
            int credited = reopened.creditBatch(List.of(resolver.resolveOnMainThread(snap, 2).orElseThrow()));
            check(credited == 5 && reopened.currentActiveStage(2) == 2, "team_order advanced C2 to stage 2");
            check(reopened.creditObservation(2, "s2_c2_granary", BOB, "c2-place", 4) == 4, "C2 completed");
            check(reopened.isChapterCompleted(2), "C2 atomically COMPLETED after restart");
        }
        // Internal rulesHash tamper test (even with recomputed outer SHA-256)
        String raw = Files.readString(f, StandardCharsets.US_ASCII);
        String body = raw.substring(0, raw.lastIndexOf('\n', raw.length() - 2) + 1);
        String tampered = body.replace("K|chapter.2.goal.0|s2_c2_order,1,1,team_order,5,40",
                "K|chapter.2.goal.0|s2_c2_order,1,1,team_order,5,50")
                .replace("K|chapter.2.goal.1|s2_c2_granary,2,1,place,4,60",
                        "K|chapter.2.goal.1|s2_c2_granary,2,1,place,4,50");
        Files.write(f, DurableCanonicalStore.frameCanonicalBody(tampered));
        boolean caught = false;
        try (var bad = SeasonLedger.openExisting(f, "season-2")) {}
        catch (DurableCanonicalStore.StoreException ex) { caught = ex.reason() == DurableCanonicalStore.Reason.CORRUPT; }
        check(caught, "internal rulesHash detects rule tampering");
    }

    // 6. Side-effect two-phase donation tx vs observation-only creditBatch
    private static void testSideEffectTwoPhaseTxVsObservationBatch(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path f = dir.resolve("season-2-v1.ledger");
        try (var sl = SeasonLedger.createNew(f, "season-2", sampleC1())) {
            sl.creditObservation(1, "s2_c1_report", ALICE, "s1", 1);
            // creditBatch MUST reject donate side-effect goal
            boolean batchRejected = false;
            try { sl.creditBatch(List.of(new EventCredit(1, "s2_c1_supply", BOB, "bad-batch", 10))); }
            catch (IllegalArgumentException ex) { batchRejected = ex.getMessage().contains("reserveDonationTx"); }
            check(batchRejected, "creditBatch strictly rejects side-effect donate goal");

            // Two-phase reservation persists across restart and blocks concurrent mutations
            var tx = sl.reserveDonationTx("tx-1", 1, "s2_c1_supply", BOB, 50).orElseThrow();
            check(tx.amount() == 40, "overcap trimmed to remaining target 40");
            check(sl.reserveDonationTx("tx-2", 1, "s2_c1_supply", ALICE, 5).isEmpty(), "second reservation blocked while pending");
        }
        try (var sl = SeasonLedger.openExisting(f, "season-2")) {
            check(sl.pendingDonationTx().orElseThrow().txId().equals("tx-1"), "pending donation survives restart");
            check(sl.resolveDonationTx("tx-1", false), "cancel before debit");
            check(sl.goalCount(1, "s2_c1_supply") == 0, "cancelled donation adds 0");
        }
    }

    // 7. Concurrency, cross-goal dedupe, write fault memory rollback + sticky fault
    private static void testConcurrencyDedupeWriteFaultAndCorruption(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path f = dir.resolve("season-2-v1.ledger");
        try (var sl = SeasonLedger.createNew(f, "season-2", sampleC1())) {
            check(sl.creditObservation(1, "s2_c1_report", ALICE, "dup-ev-1", 1) == 1, "s1 ok");
            var tx = sl.reserveDonationTx("dup-ev-1", 1, "s2_c1_supply", BOB, 40);
            check(tx.isEmpty(), "season-global dedupe blocks cross-goal reuse of rawEventId in donation tx too");
            var tx2 = sl.reserveDonationTx("tx-s2", 1, "s2_c1_supply", BOB, 40).orElseThrow();
            check(sl.resolveDonationTx(tx2.txId(), true), "s2 done");

            // Concurrent 8-thread observation credits on stage 3 patrol (9 kills)
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                List<Callable<Integer>> tasks = new ArrayList<>();
                for (int i = 0; i < 9; i++) {
                    final int k = i;
                    tasks.add(() -> sl.creditObservation(1, "s2_c1_patrol", CAROL, "kill-" + k, 1));
                }
                int sum = 0;
                for (var fut : pool.invokeAll(tasks)) sum += fut.get();
                check(sum == 9 && sl.goalCount(1, "s2_c1_patrol") == 9, "concurrent kills exact");
            } finally { pool.shutdownNow(); }

            // Inject disk failure on final kill -> memory rollback + sticky fault
            byte[] beforeFault = Files.readAllBytes(f);
            sl.setFaultHook((pt, p) -> { if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) throw new IOException("DISK_ERR"); });
            boolean threw = false;
            try { sl.creditObservation(1, "s2_c1_patrol", CAROL, "kill-final", 1); }
            catch (DurableCanonicalStore.StoreFaultException ex) { threw = true; }
            check(threw && sl.fault().isPresent(), "sticky fault entered");
            check(sl.isChapterOpen(1) && !sl.isChapterCompleted(1) && sl.goalCount(1, "s2_c1_patrol") == 9, "memory rolled back cleanly");
            check(Arrays.equals(beforeFault, Files.readAllBytes(f)), "disk untouched on failed atomic move");
        }
    }

    // 8. Full migration T06 + active RegionLedger remains writable + IN_FLIGHT manual reconcile + legacy hash lock
    private static void testFullMigrationT06ActiveRegionWritableAndInFlight(Path dir) throws Exception {
        writeRealP2Fixtures(dir, false, true); // P2A has IN_FLIGHT initially
        Path tsv = dir.resolve("campaign.tsv");
        Path camp = dir.resolve("campaign-v3.properties");
        Path p2a = dir.resolve("p2a-rewards.ledger");
        Path reg = dir.resolve("regions-v1.properties");

        // FREEZE blocked while P2A IN_FLIGHT exists
        var svc = new SeasonMigrationService(dir, tsv, camp, p2a, reg, "mig-06", "season-2");
        boolean blocked = false;
        try { svc.freeze(CrashPoint.NONE); } catch (IllegalStateException ex) { blocked = ex.getMessage().contains("p2a.receipt.IN_FLIGHT"); }
        check(blocked, "FREEZE blocks on real P2A IN_FLIGHT receipt");

        // Clear P2A IN_FLIGHT and run full crash replay including T06
        writeRealP2Fixtures(dir, false, false);
        String campSha = DurableCanonicalStore.sha256File(camp);
        String p2aSha = DurableCanonicalStore.sha256File(p2a);

        expectCrash(() -> svc.freeze(CrashPoint.AFTER_FREEZE), "AFTER_FREEZE");
        svc.freeze(CrashPoint.NONE);
        expectCrash(() -> svc.settle(samplePolicy(), CrashPoint.AFTER_SETTLE), "AFTER_SETTLE");
        expectCrash(() -> svc.commit(sampleC1(), CrashPoint.BEFORE_POINTER_SWAP), "BEFORE_POINTER_SWAP");
        expectCrash(() -> svc.commit(sampleC1(), CrashPoint.AFTER_POINTER_SWAP_BEFORE_RESUME), "AFTER_POINTER_SWAP_BEFORE_RESUME");
        check(svc.currentPhase() == MigrationPhase.COMMITTED, "T06 phase is COMMITTED");

        // Before RESUME, SeasonRuntimeFacade must FAIL_CLOSED even if authorized
        try (var fNotResumed = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, true)) {
            check(fNotResumed.mode() == SeasonMode.FAIL_CLOSED, "COMMITTED but not RESUMED fails closed");
        }

        svc.resume(true);
        check(svc.currentPhase() == MigrationPhase.RESUMED, "T06 RESUMED");

        // Unauthorized bootstrap with pointer present -> FAIL_CLOSED (never auto-switch)
        try (var fUnauth = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, false)) {
            check(fUnauth.mode() == SeasonMode.FAIL_CLOSED, "unauthorized season mode fails closed");
        }

        // Authorized bootstrap -> SEASON_ACTIVE; test IN_FLIGHT manual reconcile on overlay & compensation
        try (var fActive = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, true)) {
            check(fActive.mode() == SeasonMode.SEASON_ACTIVE, "authorized resumed season enters SEASON_ACTIVE");
            var ov = fActive.legacyClaimOverlay().orElseThrow();
            check(ov.beginClaim(RewardSourceKind.LEGACY_P2A, "c1", BOB, ReceiptStatus.AVAILABLE, Map.of("IRON_INGOT", 6)), "Bob P2A claim IN_FLIGHT");
            check(!ov.beginClaim(RewardSourceKind.LEGACY_P2A, "c1", BOB, ReceiptStatus.AVAILABLE, Map.of("IRON_INGOT", 6)), "no blind retry while IN_FLIGHT");
            check(ov.reconcileInFlight(RewardSourceKind.LEGACY_P2A, "c1", BOB, true), "manual reconcile -> DONE");
        }

        // CRITICAL: Active RegionLedger continues legitimate writes AFTER RESUME without breaking SeasonRuntimeFacade!
        String updatedRegion = Files.readString(reg, StandardCharsets.UTF_8)
                + "region.old_signal_station.ration.2026-12-27." + BOB + "=DONE\n";
        Files.writeString(reg, updatedRegion, StandardCharsets.UTF_8);
        try (var fAfterRegionWrite = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, true)) {
            check(fAfterRegionWrite.mode() == SeasonMode.SEASON_ACTIVE, "active RegionLedger writes allowed after RESUME");
            check(SeasonCompletionSource.canRetainExistingRegionState("RESTORED"), "restored region state retained");
        }

        // Immutable legacy archives remain 100% byte-identical
        check(campSha.equals(DurableCanonicalStore.sha256File(camp)), "campaign-v3.properties SHA-256 unchanged");
        check(p2aSha.equals(DurableCanonicalStore.sha256File(p2a)), "p2a-rewards.ledger SHA-256 unchanged");

        // If immutable campaign-v3.properties is tampered externally -> SeasonRuntimeFacade MUST fail-closed!
        Files.writeString(camp, Files.readString(camp, StandardCharsets.UTF_8) + "# tamper\n", StandardCharsets.UTF_8);
        try (var fTampered = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, true)) {
            check(fTampered.mode() == SeasonMode.FAIL_CLOSED, "tampered legacy archive forces FAIL_CLOSED");
        }
    }

    // 9. Negative security boundary tests:
    //    (a) Freeze/migration trace without pointer -> FAIL_CLOSED (never writable LEGACY_DEFAULT)
    //    (b) Wrong migrationId / wrong seasonId on repeat commit/resume -> rejected
    //    (c) Deleted legacy overlay after commit/resume -> FAIL_CLOSED & NEVER recreated empty
    //    (d) Deleted active-season.pointer with season traces -> FAIL_CLOSED
    //    (e) Region state retention vs future stage era/chapter gate (INVESTIGATING -> REPAIRING Era II blocked at Era 0)
    private static void testSecurityBoundariesOverlayDeletionMissingPointerWrongIdAndRegionGates(Path dir) throws Exception {
        writeRealP2Fixtures(dir, false, false);
        Path tsv = dir.resolve("campaign.tsv");
        Path camp = dir.resolve("campaign-v3.properties");
        Path p2a = dir.resolve("p2a-rewards.ledger");
        Path reg = dir.resolve("regions-v1.properties");

        var svc = new SeasonMigrationService(dir, tsv, camp, p2a, reg, "mig-sec", "season-2");
        svc.freeze(CrashPoint.NONE);

        // (a) Manifest exists without active-season.pointer -> MUST FAIL_CLOSED (refuse writable LEGACY_DEFAULT!)
        try (var fFrozen = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, false)) {
            check(fFrozen.mode() == SeasonMode.FAIL_CLOSED, "freeze manifest without pointer refuses LEGACY_DEFAULT");
            check(fFrozen.faultReason().orElse("").contains("migration/season traces"), "clear trace fault reason");
        }

        svc.settle(samplePolicy(), CrashPoint.NONE);
        svc.commit(sampleC1(), CrashPoint.NONE);
        svc.resume(true);

        // (b) Repeat commit & resume with WRONG migrationId or WRONG seasonId -> rejected
        var wrongMig = new SeasonMigrationService(dir, tsv, camp, p2a, reg, "mig-WRONG", "season-2");
        var wrongSeason = new SeasonMigrationService(dir, tsv, camp, p2a, reg, "mig-sec", "season-99");
        expectAnyFailure(() -> wrongMig.commit(sampleC1(), CrashPoint.NONE), "repeat commit with wrong migrationId");
        expectAnyFailure(() -> wrongSeason.commit(sampleC1(), CrashPoint.NONE), "repeat commit with wrong seasonId");
        expectAnyFailure(() -> wrongMig.resume(true), "repeat resume with wrong migrationId");
        expectAnyFailure(() -> wrongSeason.resume(true), "repeat resume with wrong seasonId");

        // Correct ID repeat commit & resume are idempotent and pass
        svc.commit(sampleC1(), CrashPoint.NONE);
        svc.resume(true);

        // (c) Delete legacy-claim-overlay-v1.ledger -> bootstrap, resume, and repeat commit MUST ALL FAIL_CLOSED
        //     and NEVER recreate an empty overlay (preventing double legacy claims!)
        Path overlayPath = svc.overlayPath();
        byte[] overlayBackup = Files.readAllBytes(overlayPath);
        Files.delete(overlayPath);
        check(!Files.exists(overlayPath), "overlay deleted for negative test");

        try (var fNoOverlay = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, true)) {
            check(fNoOverlay.mode() == SeasonMode.FAIL_CLOSED, "missing overlay forces FAIL_CLOSED");
        }
        check(!Files.exists(overlayPath), "bootstrap MUST NOT recreate deleted overlay");
        expectAnyFailure(() -> svc.resume(true), "resume rejects missing overlay");
        expectAnyFailure(() -> svc.commit(sampleC1(), CrashPoint.NONE), "repeat commit after pointer refuses to recreate deleted overlay");
        check(!Files.exists(overlayPath), "commit/resume MUST NOT recreate deleted overlay");

        // Restore overlay, verify healthy again
        Files.write(overlayPath, overlayBackup);
        try (var fRestored = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, true)) {
            check(fRestored.mode() == SeasonMode.SEASON_ACTIVE, "restored overlay resumes SEASON_ACTIVE");
        }

        // (d) Delete active-season.pointer while season/overlay/compensation traces exist -> FAIL_CLOSED (never LEGACY_DEFAULT!)
        Files.delete(svc.activePointerPath());
        try (var fNoPtr = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, false)) {
            check(fNoPtr.mode() == SeasonMode.FAIL_CLOSED, "deleted pointer with traces refuses LEGACY_DEFAULT");
        }
        try (var fNoPtrAuth = SeasonRuntimeFacade.bootstrap(dir, camp, p2a, true)) {
            check(fNoPtrAuth.mode() == SeasonMode.FAIL_CLOSED, "deleted pointer with traces fails closed even if authorized");
        }

        // (e) Region state preservation vs future stage gate
        check(!SeasonCompletionSource.canRetainExistingRegionState("UNDISCOVERED"), "UNDISCOVERED has no retained state");
        check(SeasonCompletionSource.canRetainExistingRegionState("INVESTIGATING"), "INVESTIGATING retained");
        check(SeasonCompletionSource.canRetainExistingRegionState("RESTORED"), "RESTORED retained");
        // Retaining already-reached state (RESTORED -> RESTORED or INVESTIGATING -> INVESTIGATING) allowed at Era 0
        check(SeasonCompletionSource.canAdvanceRegionStage("RESTORED", "RESTORED", 2, 0, false), "retaining RESTORED allowed at Era 0");
        check(SeasonCompletionSource.canAdvanceRegionStage("INVESTIGATING", "INVESTIGATING", 1, 0, false), "retaining INVESTIGATING allowed at Era 0");
        // Advancing INVESTIGATING -> REPAIRING (requires Era II / minEra=1) MUST be BLOCKED at Era 0!
        check(!SeasonCompletionSource.canAdvanceRegionStage("INVESTIGATING", "REPAIRING", 1, 0, true),
                "INVESTIGATING -> REPAIRING Era II gate MUST NOT be bypassed at Era 0");
        check(!SeasonCompletionSource.canAdvanceRegionStage("INVESTIGATING", "REPAIRING", 1, 1, false),
                "INVESTIGATING -> REPAIRING chapter prerequisite MUST NOT be bypassed");
        check(SeasonCompletionSource.canAdvanceRegionStage("INVESTIGATING", "REPAIRING", 1, 1, true),
                "INVESTIGATING -> REPAIRING allowed once Era II and chapter prereqs are met");
    }

    private static void expectAnyFailure(ThrowingRunnable r, String msg) {
        boolean failed = false;
        try { r.run(); } catch (Exception ex) { failed = true; }
        check(failed, "expected failure for " + msg);
    }

    @FunctionalInterface interface ThrowingRunnable { void run() throws Exception; }

    private static void expectLegacyFormatError(ThrowingRunnable r, String msg) {
        boolean caught = false;
        try { r.run(); } catch (LegacyFormatException ex) { caught = true; }
        catch (Exception ex) { throw new AssertionError("wrong exception for " + msg + ": " + ex); }
        check(caught, "expected LegacyFormatException for " + msg);
    }

    private static void expectCrash(ThrowingRunnable r, String tag) {
        boolean caught = false;
        try { r.run(); } catch (Exception ex) { caught = ex.getMessage() != null && ex.getMessage().contains("SIMULATED_CRASH:" + tag); }
        check(caught, "expected simulated crash " + tag);
    }

    private static void deleteRecursive(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (var s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) {} });
        }
    }
}
