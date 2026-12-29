package io.wasteland.progression;

import io.wasteland.progression.season.*;
import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.ClaimOutcomeCode;
import io.wasteland.progression.season.UnifiedRewardCatalog.EntryResolution;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * P3-A Batch 3 targeted verification suite:
 * 1. Strict 16-chapter / 4-era atomic advancement, pause/restart, invalid next chapter,
 *    cross-era block, duplicate advance block, uncertain reconciliation, disk fault rollback.
 * 2. Typed UnifiedRewardCatalog (all 4 sources), DONE never payable, P2 historical banner
 *    UNRESOLVED_NATIVE_MAPPING, unknown format fail-closed, /wq rewards own-UUID isolation,
 *    console redacted aggregate, QA_P3_Warp1/2 offline UUIDs, SimulatedRewardDeliveryCoordinator.
 * 3. Hardened QaSeasonFixtureBuilder negative security tests (ID pre-validation, dataDir==root,
 *    symlink/junction ancestor escape, no files created on rejection).
 */
public final class SeasonBatch3TransactionTest {

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static final UUID P1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    private static final UUID P2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    private static final UUID ALICE = QaSeasonFixtureBuilder.SYNTH_ALICE;

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args[0]);
        Files.createDirectories(tmpRoot);

        testSixteenChapterFourEraReplayAndTransitions(tmpRoot.resolve("b3-16ch-era"));
        testEraTransitionFaultBeforeAndAfterWriteAndReconcile(tmpRoot.resolve("b3-era-fault"));
        testSeasonLedgerOpenExistingSemanticCorruptionRejected(tmpRoot.resolve("b3-semantic-corrupt"));
        testUnifiedRewardCatalogAndWqRewardsAndSimulatedCoordinator(tmpRoot.resolve("b3-rewards"));
        testLegacyRewardMappingAndFailClosed(tmpRoot.resolve("b3-legacy-map"));
        testLockedP2aInconsistentDeliveryFailClosed(tmpRoot.resolve("b3-p2a-locked-mismatch"));
        testHardenedQaFixtureBuilderGuards(tmpRoot.resolve("b3-fixture-guard"));

        System.out.println("P3A_BATCH3_TRANSACTION_TESTS_OK assertions=" + assertions);
    }

    private static FrozenChapterRules chapterRule(String seasonId, int ch) {
        int era = (ch - 1) / 4;
        List<Integer> prereqs = ch == 1 ? List.of() : List.of(ch - 1);
        return FrozenChapterRules.freeze(
                seasonId, 1, ch, era, prereqs,
                List.of(
                        new GoalSpec("c" + ch + "_s1", 1, true, "visit", 1, 40),
                        new GoalSpec("c" + ch + "_s2", 2, true, "kill", 2, 60)
                ),
                Map.of("IRON_INGOT", 8 + ch));
    }

    private static void completeChapter(SeasonLedger sl, int ch, String tag) {
        check(sl.creditObservation(ch, "c" + ch + "_s1", P1, tag + "-c" + ch + "-s1", 1) == 1, "C" + ch + " s1");
        check(sl.creditObservation(ch, "c" + ch + "_s2", P2, tag + "-c" + ch + "-s2", 2) == 2, "C" + ch + " s2");
        check(sl.isChapterCompleted(ch), "C" + ch + " completed");
    }

    // 1. Full 16-chapter synthetic replay across eras 0..3 -> final completed era 4 (no 5th difficulty)
    private static void testSixteenChapterFourEraReplayAndTransitions(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path ledgerFile = dir.resolve("season-3-v1.ledger");

        // Reject invalid chapter rules (chapter 17, mismatched era, forward prereq)
        expectThrows(() -> FrozenChapterRules.freeze("season-3", 1, 17, 3, List.of(16),
                List.of(new GoalSpec("g1", 1, true, "visit", 1, 100)), Map.of("COAL", 1)), "chapter 17 rejected");
        expectThrows(() -> FrozenChapterRules.freeze("season-3", 1, 5, 0, List.of(4),
                List.of(new GoalSpec("g1", 1, true, "visit", 1, 100)), Map.of("COAL", 1)), "C5 in era 0 rejected");
        expectThrows(() -> FrozenChapterRules.freeze("season-3", 1, 2, 0, List.of(3),
                List.of(new GoalSpec("g1", 1, true, "visit", 1, 100)), Map.of("COAL", 1)), "forward prereq rejected");

        try (var sl = SeasonLedger.createNew(ledgerFile, "season-3", chapterRule("season-3", 1))) {
            check(sl.currentEra() == 0 && sl.currentDifficulty() == 0 && sl.chapterPressureStep() == 0, "initial era 0");
            check(sl.eraTransitionState() == EraTransitionState.NONE, "initial transition NONE");

            // Cannot open C2 while C1 is still OPEN (even if C2 has empty prereqs!)
            FrozenChapterRules c2NoPrereq = FrozenChapterRules.freeze("season-3", 1, 2, 0, List.of(),
                    List.of(new GoalSpec("c2_s1", 1, true, "visit", 1, 100)), Map.of("COAL", 4));
            expectThrows(() -> sl.openChapter(c2NoPrereq), "cannot open C2 before C1 completed (no skipping without prereqs)");

            // Complete C1 -> cannot skip directly to C3
            completeChapter(sl, 1, "r16");
            check(sl.chapterPressureStep() == 1 && sl.nextChapterToOpen() == 2, "C1 done -> pressure 1, next C2");
            check(ChapterPressure.desired(sl.currentEra(), sl::isChapterCompleted).step() == 1, "ChapterPressure agrees");

            FrozenChapterRules c3 = chapterRule("season-3", 3);
            expectThrows(() -> sl.openChapter(c3), "cannot skip to C3 before C2");

            // Pause blocks openChapter and gameplay; persists across restart
            sl.setPaused(true);
            check(sl.isPaused(), "paused true");
            expectThrows(() -> sl.openChapter(chapterRule("season-3", 2)), "paused blocks openChapter");
        }

        // Cold restart while paused
        try (var sl = SeasonLedger.openExisting(ledgerFile, "season-3")) {
            check(sl.isPaused(), "paused survives cold restart");
            sl.setPaused(false);
            check(!sl.isPaused(), "unpaused");

            // Complete C2, C3, C4
            for (int ch = 2; ch <= 4; ch++) {
                sl.openChapter(chapterRule("season-3", ch));
                // Altering frozen chapter rules must fail
                FrozenChapterRules altered = FrozenChapterRules.freeze("season-3", 1, ch, 0, List.of(ch - 1),
                        List.of(new GoalSpec("c" + ch + "_s1", 1, true, "visit", 1, 100)), Map.of("COAL", 99));
                expectThrows(() -> sl.openChapter(altered), "cannot alter frozen rules of C" + ch);
                // Early era advance before C4 completed must fail
                if (ch < 4) {
                    check(!sl.isEraReadyToAdvance() && !sl.requestEraAdvance(P1), "cannot request era advance before all 4 chapters");
                }
                completeChapter(sl, ch, "r16");
            }

            // Cannot open C5 (Era 1) before Era 0 advances!
            expectThrows(() -> sl.openChapter(chapterRule("season-3", 5)), "cannot open Era 1 chapter C5 before era advance");
            // Region gate: old_signal_station REPAIRING (requires Era 1, C4) still blocked at Era 0!
            check(!SeasonCompletionSource.canAdvanceRegionStage("INVESTIGATING", "REPAIRING", 1, List.of(4), sl),
                    "region REPAIRING blocked at Era 0 even when C4 done");

            // Era 0 -> Era 1 transition: request -> beginApply -> abort -> beginApply -> confirm
            check(sl.isEraReadyToAdvance(), "Era 0 ready to advance");
            check(sl.requestEraAdvance(P1), "requestEraAdvance(0)");
            check(!sl.requestEraAdvance(P2), "duplicate requestEraAdvance refused");
            check(sl.eraTransitionState() == EraTransitionState.REQUESTED, "state REQUESTED");
            check(sl.beginApplyEraAdvance(), "beginApply(0)");
            check(sl.eraTransitionState() == EraTransitionState.APPLYING, "state APPLYING");
            check(!sl.confirmEraAdvance(0, false), "unverified confirm refused");
            check(!sl.confirmEraAdvance(1, true), "wrong expectedFromEra refused");
            check(sl.abortEraAdvance(true), "abort back to REQUESTED");
            check(sl.eraTransitionState() == EraTransitionState.REQUESTED, "after abort state is REQUESTED");
            check(sl.beginApplyEraAdvance(), "retry beginApply(0)");
            check(sl.confirmEraAdvance(0, true), "confirm Era 0 -> 1");
            check(!sl.confirmEraAdvance(0, true), "duplicate confirm refused");
            check(sl.currentEra() == 1 && sl.currentDifficulty() == 1 && sl.chapterPressureStep() == 0, "now Era 1");
            check(sl.eraAdvancedBy(0).orElseThrow().equals(P1), "era 0 pioneer recorded");

            // Region gate now allows REPAIRING (Era >= 1 && C4 completed)
            check(SeasonCompletionSource.canAdvanceRegionStage("INVESTIGATING", "REPAIRING", 1, List.of(4), sl),
                    "region REPAIRING unlocked at Era 1 with C4 done");
            // Region gate for RESTORED requiring Era 2 still blocked at Era 1
            check(!SeasonCompletionSource.canAdvanceRegionStage("REPAIRING", "RESTORED", 2, List.of(8), sl),
                    "region RESTORED blocked at Era 1");

            // Complete Eras 1, 2, 3 (C5..C16) and advance to final Era 4
            for (int era = 1; era <= 3; era++) {
                for (int offset = 1; offset <= 4; offset++) {
                    int ch = era * 4 + offset;
                    sl.openChapter(chapterRule("season-3", ch));
                    completeChapter(sl, ch, "r16");
                }
                check(sl.isEraReadyToAdvance(), "Era " + era + " ready");
                check(sl.requestEraAdvance(P2), "request Era " + era);
                check(sl.beginApplyEraAdvance(), "beginApply Era " + era);
                check(sl.confirmEraAdvance(era, true), "confirm Era " + era + " -> " + (era + 1));
                check(sl.currentEra() == era + 1, "era is now " + (era + 1));
                check(sl.currentDifficulty() == Math.min(era + 1, 3), "difficulty capped at 3 (no 5th difficulty)");
            }

            // Final completed state: era == 4, difficulty == 3, pressureStep == 3, no 5th era advance
            check(sl.currentEra() == 4 && sl.currentDifficulty() == 3 && sl.chapterPressureStep() == 3,
                    "final completed Era 4 caps difficulty at 3 and pressure at 3");
            check(!sl.isEraReadyToAdvance() && !sl.requestEraAdvance(P1), "no 5th era advancement allowed");
            check(sl.nextChapterToOpen() == -1 && sl.trackedChapters().size() == 16, "all 16 chapters tracked");
        }

        // Cold restart at final Era 4 verifies full 16-chapter persistence
        try (var sl = SeasonLedger.openExisting(ledgerFile, "season-3")) {
            check(sl.currentEra() == 4 && sl.currentDifficulty() == 3 && sl.trackedChapters().size() == 16,
                    "Era 4 + 16 chapters restored cleanly on cold restart");
            check(sl.isChapterCompleted(16) && sl.eraAdvancedBy(3).orElseThrow().equals(P2), "C16 & Era 3 history intact");
        }
    }

    // 2. Era transition fault-before-write, uncertain reconciliation + cold restart
    private static void testEraTransitionFaultBeforeAndAfterWriteAndReconcile(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path ledgerFile = dir.resolve("season-fault-v1.ledger");

        try (var sl = SeasonLedger.createNew(ledgerFile, "season-fault", chapterRule("season-fault", 1))) {
            completeChapter(sl, 1, "flt");
            for (int ch = 2; ch <= 4; ch++) {
                sl.openChapter(chapterRule("season-fault", ch));
                completeChapter(sl, ch, "flt");
            }
            check(sl.requestEraAdvance(P1), "request ok");
            check(sl.beginApplyEraAdvance(), "beginApply ok");

            // Fail-before-write on confirmEraAdvance -> disk untouched, memory rolled back to APPLYING, sticky fault
            byte[] beforeFault = Files.readAllBytes(ledgerFile);
            sl.setFaultHook((pt, p) -> {
                if (pt == DurableCanonicalStore.InjectPoint.BEFORE_ATOMIC_MOVE) throw new IOException("SIM_DISK_FAIL");
            });
            expectThrows(() -> sl.confirmEraAdvance(0, true), "disk failure throws on confirm");
            check(sl.fault().isPresent(), "sticky fault set");
            check(sl.currentEra() == 0 && sl.eraTransitionState() == EraTransitionState.APPLYING,
                    "memory rolled back to Era 0 APPLYING");
            check(Arrays.equals(beforeFault, Files.readAllBytes(ledgerFile)), "disk byte-identical after failed write");
        }

        // Cold restart after failed write -> still Era 0 APPLYING; mark uncertain -> restart -> reconcile
        try (var sl = SeasonLedger.openExisting(ledgerFile, "season-fault")) {
            check(sl.currentEra() == 0 && sl.eraTransitionState() == EraTransitionState.APPLYING,
                    "reopened cleanly in Era 0 APPLYING");
            check(sl.markEraAdvanceUncertain("DIFFICULTY_WRITE_UNCERTAIN"), "marked RECONCILIATION_REQUIRED");
            check(sl.eraTransitionState() == EraTransitionState.RECONCILIATION_REQUIRED, "state RECONCILIATION_REQUIRED");
            check("DIFFICULTY_WRITE_UNCERTAIN".equals(sl.eraTransitionSnapshot().reason()), "reason persisted");
        }

        // Cold restart in RECONCILIATION_REQUIRED -> gameplay blocked, manual verified confirm resolves it
        try (var sl = SeasonLedger.openExisting(ledgerFile, "season-fault")) {
            check(sl.eraTransitionState() == EraTransitionState.RECONCILIATION_REQUIRED,
                    "RECONCILIATION_REQUIRED persists across cold restart");
            expectThrows(() -> sl.openChapter(chapterRule("season-fault", 5)), "cannot open C5 during reconciliation");
            check(!sl.confirmEraAdvance(0, false), "unverified reconcile refused");
            check(sl.confirmEraAdvance(0, true), "verified reconcile confirms Era 0 -> 1");
            check(sl.currentEra() == 1 && sl.eraTransitionState() == EraTransitionState.NONE, "reconciled to Era 1 NONE");
        }
    }

    // 3. UnifiedRewardCatalog + /wq rewards read-only + QA_P3_Warp1/2 + SimulatedRewardDeliveryCoordinator
    private static void testUnifiedRewardCatalogAndWqRewardsAndSimulatedCoordinator(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        var built = QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-b3", "season-2");
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");

        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            check(br.decision().isSeasonActive(), "SEASON_ACTIVE booted");
            var facade = br.activeFacade();
            var sl = facade.seasonLedger().orElseThrow();
            var catalog = UnifiedRewardCatalog.openReadOnly(facade, dataDir, camp, p2a);

            // QA_P3_Warp1 has own entries: comp (payable), lc-c1 (payable), lc-p1 (UNRESOLVED banner), lp-c1 (payable with choice)
            var w1Entries = catalog.entriesForPlayer(P1);
            check(w1Entries.size() == 4, "QA_P3_Warp1 has 4 entries (comp + legacy_c1 + legacy_p1_unresolved + p2a_c1), got " + w1Entries.size());
            check(w1Entries.stream().allMatch(e -> e.player().equals(P1)), "all QA_P3_Warp1 entries belong strictly to P1");
            check(w1Entries.stream().filter(UnifiedRewardCatalog.UnifiedRewardEntry::payable).count() == 3, "QA_P3_Warp1 has 3 payable entries");

            // QA_P3_Warp2 has own distinct entries: comp (payable), lc-c1 (original DONE), lp-c1 (payable locked choice)
            var w2Entries = catalog.entriesForPlayer(P2);
            check(w2Entries.size() == 3, "QA_P3_Warp2 has 3 entries");
            check(w2Entries.stream().allMatch(e -> e.player().equals(P2)), "all QA_P3_Warp2 entries belong strictly to P2");
            check(w2Entries.stream().filter(UnifiedRewardCatalog.UnifiedRewardEntry::payable).count() == 2, "QA_P3_Warp2 has 2 payable entries (lc-c1 is DONE)");

            // SYNTH_ALICE has DONE in LEGACY_CAMPAIGN & LEGACY_P2A -> NEVER payable!
            var aliceEntries = catalog.entriesForPlayer(ALICE);
            var aliceCamp = aliceEntries.stream().filter(e -> e.sourceKind() == RewardSourceKind.LEGACY_CAMPAIGN).findFirst().orElseThrow();
            var aliceP2a = aliceEntries.stream().filter(e -> e.sourceKind() == RewardSourceKind.LEGACY_P2A).findFirst().orElseThrow();
            check(aliceCamp.originalStatus() == ReceiptStatus.DONE && !aliceCamp.payable(), "original DONE legacy campaign never payable");
            check(aliceP2a.originalStatus() == ReceiptStatus.DONE && !aliceP2a.payable(), "original DONE legacy p2a never payable");

            // /wq rewards in SEASON_ACTIVE: player own view, zero cross-account leakage
            var w1Cmd = SeasonPluginGate.handleSeasonActiveWorldQuestCommand(
                    false, P1, serverRoot, 25579, dataDir, br.decision(), sl, catalog, new String[]{"rewards"});
            check(w1Cmd.accepted(), "player /wq rewards accepted in SEASON_ACTIVE");
            String w1Text = String.join("\n", w1Cmd.messages());
            check(w1Text.contains("迁移一次性补偿") && w1Text.contains("BREAD:12"), "Warp1 sees own compensation BREAD:12");
            check(!w1Text.contains(P2.toString()) && !w1Text.contains(ALICE.toString()), "no cross-account UUID in Warp1 view");

            // Cross-account argument attempt MUST be refused
            var crossCmd = SeasonPluginGate.handleSeasonActiveWorldQuestCommand(
                    false, P1, serverRoot, 25579, dataDir, br.decision(), sl, catalog, new String[]{"rewards", "QA_P3_Warp2"});
            check(!crossCmd.accepted(), "cross-account /wq rewards <other> refused");

            // Console wq rewards -> redacted aggregate counts ONLY (zero UUIDs)
            var conCmd = SeasonPluginGate.handleSeasonActiveWorldQuestCommand(
                    true, null, serverRoot, 25579, dataDir, br.decision(), sl, catalog, new String[]{"rewards"});
            check(conCmd.accepted(), "console wq rewards aggregate accepted");
            String conText = String.join("\n", conCmd.messages());
            check(conText.contains("READ-ONLY AGGREGATE") && !conText.contains(P1.toString())
                    && !conText.contains(P2.toString()) && !conText.contains(ALICE.toString()),
                    "console aggregate leaks ZERO UUIDs");

            // /wq claim remains strictly disabled in SEASON_ACTIVE
            var claimCmd = SeasonPluginGate.handleSeasonActiveWorldQuestCommand(
                    false, P1, serverRoot, 25579, dataDir, br.decision(), sl, catalog, new String[]{"claim"});
            check(!claimCmd.accepted(), "/wq claim remains disabled in SEASON_ACTIVE");

            // Legacy files still byte-identical after all read-only reward queries
            check(built.legacyCampaignSha256().equals(DurableCanonicalStore.sha256File(camp)), "legacy campaign untouched");
            check(built.legacyP2aSha256().equals(DurableCanonicalStore.sha256File(p2a)), "legacy p2a untouched");

            // Pure-Java SimulatedRewardDeliveryCoordinator tests (zero Bukkit grants)
            Map<UUID, List<Map<String, Integer>>> deliveredLog = new HashMap<>();
            boolean[] failNextDeliver = {false};
            SimulatedRewardDeliveryCoordinator coord = new SimulatedRewardDeliveryCoordinator(
                    facade, catalog,
                    new SimulatedRewardDeliveryCoordinator.DeliveryGateway() {
                        @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return true; }
                        @Override public boolean deliverItems(UUID player, Map<String, Integer> items) {
                            if (failNextDeliver[0]) return false;
                            deliveredLog.computeIfAbsent(player, k -> new ArrayList<>()).add(items);
                            return true;
                        }
                        @Override public void savePlayerData(UUID player) {}
                    });

            // Original DONE refused by coordinator
            var doneRes = coord.claim(RewardSourceKind.LEGACY_CAMPAIGN, "c1", ALICE, null);
            check(doneRes.code() == ClaimOutcomeCode.NOT_PAYABLE, "coordinator refuses original DONE");

            // LEGACY_P2A requires persisted choiceKey
            var noChoice = coord.claim(RewardSourceKind.LEGACY_P2A, "p2a_c1", P1, null);
            check(noChoice.code() == ClaimOutcomeCode.CHOICE_REQUIRED, "unchosen P2A requires choiceKey");
            var badChoice = coord.claim(RewardSourceKind.LEGACY_P2A, "p2a_c1", P1, "invented_choice");
            check(badChoice.code() == ClaimOutcomeCode.INVALID_CHOICE, "unknown P2A choice rejected");
            var okP2a = coord.claim(RewardSourceKind.LEGACY_P2A, "p2a_c1", P1, "engineering");
            check(okP2a.code() == ClaimOutcomeCode.DELIVERED && okP2a.deliveredItems().get("IRON_INGOT") == 6
                    && okP2a.deliveredItems().get("TORCH") == 8, "P2A delivered exact persisted base+choice items");
            // Duplicate claim refused
            var dupP2a = coord.claim(RewardSourceKind.LEGACY_P2A, "p2a_c1", P1, "engineering");
            check(dupP2a.code() == ClaimOutcomeCode.NOT_PAYABLE, "duplicate P2A claim refused after DONE");

            // Delivery failure leaves IN_FLIGHT for manual reconciliation (zero double payout)
            failNextDeliver[0] = true;
            var failComp = coord.claim(RewardSourceKind.MIGRATION_COMPENSATION,
                    facade.compensationLedger().orElseThrow().entry(P2).orElseThrow().receiptId(), P2, null);
            check(failComp.code() == ClaimOutcomeCode.DELIVERY_UNCERTAIN_IN_FLIGHT, "gateway failure leaves IN_FLIGHT");
            check(facade.compensationLedger().orElseThrow().status(P2) == ReceiptStatus.IN_FLIGHT, "comp ledger IN_FLIGHT");
            // Legacy archives STILL byte-identical even after overlay claim!
            check(built.legacyCampaignSha256().equals(DurableCanonicalStore.sha256File(camp)), "legacy campaign immutable after overlay claim");
            check(built.legacyP2aSha256().equals(DurableCanonicalStore.sha256File(p2a)), "legacy p2a immutable after overlay claim");
        }
    }

    // 4. Exact P2 reward resolution, banner UNRESOLVED_NATIVE_MAPPING, unknown format fail-closed
    private static void testLegacyRewardMappingAndFailClosed(Path dir) throws Exception {
        // Exact P2 vanilla rewards
        var c1 = UnifiedRewardCatalog.resolveLegacyCampaignReward("c1");
        check(c1.resolution() == EntryResolution.RESOLVED_EXACT
                && c1.exactItems().get("EXPERIENCE_BOTTLE") == 2
                && c1.exactItems().get("BAKED_POTATO") == 4, "c1 exact P2 reward");
        var e4 = UnifiedRewardCatalog.resolveLegacyCampaignReward("e4");
        check(e4.resolution() == EntryResolution.RESOLVED_EXACT
                && e4.exactItems().get("DIAMOND") == 6
                && e4.exactItems().get("EXPERIENCE_BOTTLE") == 24
                && e4.exactItems().get("GOLDEN_CARROT") == 16, "e4 exact P2 reward");

        // Custom banner rewards p1..p4 & d1..d4 preserve historical title & disable flat payout
        var p1 = UnifiedRewardCatalog.resolveLegacyCampaignReward("p1");
        check(p1.resolution() == EntryResolution.UNRESOLVED_NATIVE_MAPPING
                && p1.displayTitle().contains("废土先行者")
                && p1.exactItems().isEmpty(), "p1 banner preserves title & disabled for flat payout");
        var d2 = UnifiedRewardCatalog.resolveLegacyCampaignReward("d2");
        check(d2.resolution() == EntryResolution.UNRESOLVED_NATIVE_MAPPING
                && d2.displayTitle().contains("重建·工坊")
                && d2.exactItems().isEmpty(), "d2 banner preserves title & disabled for flat payout");

        // Unknown legacy receipt format fails closed (never guessed)
        for (String badId : List.of("x1", "c17", "e5", "p0", "d9", "custom_item")) {
            var r = UnifiedRewardCatalog.resolveLegacyCampaignReward(badId);
            check(r.resolution() == EntryResolution.UNRESOLVED_UNKNOWN_FORMAT && r.exactItems().isEmpty(),
                    "unknown receipt id " + badId + " fails closed");
        }

        // Corrupt legacy file causes UnifiedRewardCatalog.openReadOnly to fail closed
        Path serverRoot = dir.resolve("bad-cat-server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);
        QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-badcat", "season-2");
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            Path badP2a = dir.resolve("bad-p2a.ledger");
            Files.write(badP2a, DurableCanonicalStore.frameCanonicalBody("P2A-RECEIPT-LEDGER|99\nchapters|0\n"));
            expectThrows(() -> UnifiedRewardCatalog.openReadOnly(br.activeFacade(), dataDir, camp, badP2a),
                    "unknown P2A format fails closed in UnifiedRewardCatalog");
        }
    }

    // 5. Hardened QaSeasonFixtureBuilder negative security tests
    private static void testHardenedQaFixtureBuilderGuards(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        // Invalid migrationId & seasonId MUST fail BEFORE creating target dataDir!
        Path uncreatedDir = serverRoot.resolve("plugins/ShouldNeverBeCreated");
        for (String badId : List.of("", "../escape", "bad/id", "bad id", "a".repeat(65))) {
            expectThrows(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(
                    serverRoot, 25579, uncreatedDir, badId, "season-2"), "invalid migrationId rejected: " + badId);
            check(!Files.exists(uncreatedDir), "dataDir NOT created on invalid migrationId");

            expectThrows(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(
                    serverRoot, 25579, uncreatedDir, "mig-ok", badId), "invalid seasonId rejected: " + badId);
            check(!Files.exists(uncreatedDir), "dataDir NOT created on invalid seasonId");
        }

        // dataDir == serverRootDir MUST be rejected
        expectThrows(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(
                serverRoot, 25579, serverRoot, "mig-root", "season-2"), "dataDir == serverRootDir rejected");

        // Outside path MUST be rejected without creating files
        Path outside = dir.resolve("outside-target");
        expectThrows(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(
                serverRoot, 25579, outside, "mig-out", "season-2"), "outside dataDir rejected");
        check(!Files.exists(outside), "outside dir not created");

        // Symlink or NTFS junction in ancestor escaping serverRoot MUST be rejected!
        Path externalDir = dir.resolve("external-escape-target");
        Files.createDirectories(externalDir);
        Path linkParent = serverRoot.resolve("plugins-link");
        boolean linkCreated = false;
        try {
            Files.createSymbolicLink(linkParent, externalDir);
            linkCreated = true;
        } catch (IOException | UnsupportedOperationException ignored) {
            // On Windows without SeCreateSymbolicLinkPrivilege, test NTFS directory junction (requires no admin)
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                Process p = new ProcessBuilder("cmd", "/c", "mklink", "/J",
                        linkParent.toAbsolutePath().toString(),
                        externalDir.toAbsolutePath().toString()).redirectErrorStream(true).start();
                if (p.waitFor() == 0 && Files.exists(linkParent)) {
                    linkCreated = true;
                }
            }
        }
        if (linkCreated) {
            Path escapedChild = linkParent.resolve("WastelandProgression");
            expectThrows(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(
                    serverRoot, 25579, escapedChild, "mig-link", "season-2"),
                    "symlink/junction ancestor escaping serverRoot rejected");
            check(!Files.exists(externalDir.resolve("WastelandProgression")),
                    "zero files created outside serverRoot via symlink/junction");
            // Clean up link/junction safely without deleting external target contents
            Files.deleteIfExists(linkParent);
        }
    }

    // 2b. SeasonLedger.openExisting rejects semantic corruptions even with valid outer SHA-256
    private static void testSeasonLedgerOpenExistingSemanticCorruptionRejected(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path baseFile = dir.resolve("valid-c2.ledger");
        try (var sl = SeasonLedger.createNew(baseFile, "season-sem", chapterRule("season-sem", 1))) {
            completeChapter(sl, 1, "sem");
            sl.openChapter(chapterRule("season-sem", 2));
        }
        String raw = Files.readString(baseFile, StandardCharsets.US_ASCII);
        String validBody = raw.substring(0, raw.lastIndexOf('\n', raw.length() - 2) + 1);

        // Case 1: Earlier chapter C1 marked OPEN while C2 is already tracked
        Path c1OpenWithC2 = dir.resolve("corrupt-c1-open-with-c2.ledger");
        Files.write(c1OpenWithC2, DurableCanonicalStore.frameCanonicalBody(
                validBody.replace("K|chapter.1.state|COMPLETED", "K|chapter.1.state|OPEN")));
        expectStoreCorrupt(() -> SeasonLedger.openExisting(c1OpenWithC2, "season-sem"),
                "earlier chapter OPEN while later chapter tracked rejected");

        // Case 2: era=1 while passed era 0 does not have all 4 chapters COMPLETED
        Path era1Incomplete = dir.resolve("corrupt-era1-incomplete.ledger");
        Files.write(era1Incomplete, DurableCanonicalStore.frameCanonicalBody(
                validBody.replace("K|era|0", "K|era|1")));
        expectStoreCorrupt(() -> SeasonLedger.openExisting(era1Incomplete, "season-sem"),
                "era=1 with incomplete era 0 chapters rejected");

        // Case 3: era=4 without all 16 chapters COMPLETED
        Path era4Incomplete = dir.resolve("corrupt-era4-incomplete.ledger");
        Files.write(era4Incomplete, DurableCanonicalStore.frameCanonicalBody(
                validBody.replace("K|era|0", "K|era|4")));
        expectStoreCorrupt(() -> SeasonLedger.openExisting(era4Incomplete, "season-sem"),
                "era=4 without 16 completed chapters rejected");

        // Case 4: transition=REQUESTED / APPLYING / RECONCILIATION_REQUIRED while current era 0 not 4/4 COMPLETED
        for (String tr : List.of("REQUESTED", "APPLYING", "RECONCILIATION_REQUIRED")) {
            Path badTr = dir.resolve("corrupt-tr-" + tr + ".ledger");
            String trBody = validBody.replace("K|transition|NONE",
                    "K|transition|" + tr
                            + "\nK|transition.applicant|" + P1
                            + "\nK|transition.fromEra|0"
                            + "\nK|transition.toEra|1");
            Files.write(badTr, DurableCanonicalStore.frameCanonicalBody(trBody));
            expectStoreCorrupt(() -> SeasonLedger.openExisting(badTr, "season-sem"),
                    "transition=" + tr + " with incomplete current era rejected");
        }
    }

    // 4b. Locked P2A receipt with missing or mismatched delivery MUST fail-closed (no fallback)
    private static void testLockedP2aInconsistentDeliveryFailClosed(Path dir) throws Exception {
        Path serverRoot = dir.resolve("p2a-mismatch-server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE),
                SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-p2a-chk", "season-2");
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path origP2a = dataDir.resolve("p2a-rewards.ledger");

        String dummyHash = "a".repeat(64);
        String b64Eng = Base64.getEncoder().encodeToString("Engineering".getBytes(StandardCharsets.UTF_8));
        String b64Eq = Base64.getEncoder().encodeToString("Equipment".getBytes(StandardCharsets.UTF_8));
        String b64Mem = Base64.getEncoder().encodeToString("Memorial".getBytes(StandardCharsets.UTF_8));
        // 3 synthetic cases:
        // - P1: lockedChoice=engineering, delivery='-' (MISSING delivery!) -> MUST NOT fall back to choices/base!
        // - P2: lockedChoice=engineering, delivery=IRON_INGOT:4,TORCH:99 (MISMATCH vs base 4 + choice 8!) -> fail-closed!
        // - ALICE: lockedChoice=unknown_opt, delivery=IRON_INGOT:18,TORCH:16 (UNKNOWN choice!) -> fail-closed!
        String badP2aBody = "P2A-RECEIPT-LEDGER|1\n"
                + "chapters|1\n"
                + "C|1|" + dummyHash + "|" + dummyHash + "|" + dummyHash + "|0|1|3\n"
                + "T|IRON_INGOT|28\n"
                + "P|" + P1 + "|25|1|25.0000000000|STANDARD|0|IRON_INGOT:6|IRON_INGOT:6|AVAILABLE|engineering|-\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n"
                + "P|" + P2 + "|10|1|10.0000000000|STANDARD|0|IRON_INGOT:4|IRON_INGOT:4|AVAILABLE|engineering|IRON_INGOT:4,TORCH:99\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n"
                + "P|" + ALICE + "|50|1|50.0000000000|MAJOR|0|IRON_INGOT:18|IRON_INGOT:18|AVAILABLE|unknown_opt|IRON_INGOT:18,TORCH:16\n"
                + "O|MAJOR|engineering|" + b64Eng + "|TORCH:16\n"
                + "O|MAJOR|equipment|" + b64Eq + "|SHIELD:1\n"
                + "O|MAJOR|memorial|" + b64Mem + "|WHITE_BANNER:1\n";
        Path customP2a = dir.resolve("inconsistent-locked-p2a.ledger");
        Files.write(customP2a, DurableCanonicalStore.frameCanonicalBody(badP2aBody));

        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, origP2a)) {
            var catalog = UnifiedRewardCatalog.openReadOnly(br.activeFacade(), dataDir, camp, customP2a);

            var e1 = catalog.findEntry(RewardSourceKind.LEGACY_P2A, "p2a_c1", P1).orElseThrow();
            check(e1.originalStatus() == ReceiptStatus.AVAILABLE && e1.effectiveStatus() == ReceiptStatus.AVAILABLE,
                    "P1 historical status preserved");
            check(e1.resolution() == EntryResolution.UNRESOLVED_MISSING_GOODS && !e1.payable()
                    && e1.exactItems().isEmpty() && e1.selectableChoices().isEmpty(),
                    "lockedChoice with missing delivery MUST NOT fall back to choices/base");

            var e2 = catalog.findEntry(RewardSourceKind.LEGACY_P2A, "p2a_c1", P2).orElseThrow();
            check(e2.resolution() == EntryResolution.UNRESOLVED_MISSING_GOODS && !e2.payable()
                    && e2.exactItems().isEmpty() && e2.selectableChoices().isEmpty(),
                    "lockedChoice with mismatched delivery fails closed");

            var e3 = catalog.findEntry(RewardSourceKind.LEGACY_P2A, "p2a_c1", ALICE).orElseThrow();
            check(e3.resolution() == EntryResolution.UNRESOLVED_MISSING_GOODS && !e3.payable()
                    && e3.exactItems().isEmpty() && e3.selectableChoices().isEmpty(),
                    "lockedChoice not in choiceOptions fails closed");
        }
    }

    private static void expectStoreCorrupt(ThrowingRunnable r, String msg) {
        boolean corrupt = false;
        try { r.run(); } catch (DurableCanonicalStore.StoreException ex) {
            corrupt = ex.reason() == DurableCanonicalStore.Reason.CORRUPT;
        } catch (Exception ignored) {}
        check(corrupt, "expected CORRUPT StoreException: " + msg);
    }

    @FunctionalInterface interface ThrowingRunnable { void run() throws Exception; }

    private static void expectThrows(ThrowingRunnable r, String msg) {
        boolean threw = false;
        try { r.run(); } catch (Exception ex) { threw = true; }
        check(threw, "expected exception: " + msg);
    }
}
