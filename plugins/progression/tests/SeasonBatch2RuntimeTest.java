package io.wasteland.progression;

import io.wasteland.progression.season.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Batch-2 runtime facade & dual-mode SeasonCompletionSource regression test suite.
 * Uses strictly synthetic fixtures (ZERO real player data).
 */
public final class SeasonBatch2RuntimeTest {

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    public static void main(String[] args) throws Exception {
        Path tmpRoot = Path.of(args[0]);
        Path bundledCampaignTsv = Path.of(args[1]);
        Files.createDirectories(tmpRoot);

        testLegacyCompletionAdapterAndPressure(tmpRoot.resolve("b2-legacy"), bundledCampaignTsv);
        testQaFixtureBuilderGuardsAndFourFoldActivation(tmpRoot.resolve("b2-qa-activation"));
        testSeasonActiveReadOnlyBlockedWritersAndC1C2Restart(tmpRoot.resolve("b2-season-c1c2"));
        System.out.println("P3A_BATCH2_RUNTIME_TESTS_OK assertions=" + assertions);
    }

    // 1. LegacyCampaignCompletionAdapter delegates real CampaignLedger accurately
    private static void testLegacyCompletionAdapterAndPressure(Path dir, Path campaignTsv) throws Exception {
        Files.createDirectories(dir);
        CampaignPlan plan = CampaignPlan.read(Files.newInputStream(campaignTsv));
        try (CampaignLedger legacy = new CampaignLedger(dir.resolve("campaign-v3.properties"), plan)) {
            SeasonCompletionSource src = new LegacyCampaignCompletionAdapter(legacy);
            check("legacy-v3".equals(src.activeSeasonId()), "legacy seasonId");
            check(src.currentEra() == 0 && src.currentDifficulty() == 0, "legacy era 0");
            check(src.isChapterOpen(1) && !src.isChapterCompleted(1), "legacy C1 open not done");
            check(src.currentActiveStage(1) == 1, "legacy C1 flat stage 1");
            check(!src.isChapterOpen(2), "legacy C2 locked initially");
            check(src.trackedChapters().size() == 16, "legacy 16 chapters tracked");
            check(ChapterPressure.desired(src.currentEra(), src::isChapterCompleted).step() == 0, "pressure step 0");

            // Complete C1 via legacy ledger
            String u = QaSeasonFixtureBuilder.SYNTH_ALICE.toString();
            int seq = 0;
            for (var g : plan.chapter(1).goals()) {
                if (g.donation()) {
                    var d = legacy.reserve("tx" + (++seq), u, "QA_Alpha", g.key(), g.target()).orElseThrow();
                    legacy.resolveDonation(d.tx(), true);
                } else {
                    legacy.credit(new CampaignLedger.Credit(u, "QA_Alpha", g.key(), "ev" + (++seq), g.target()));
                }
            }
            check(src.isChapterCompleted(1) && src.currentActiveStage(1) == -1, "legacy C1 completed");
            check(src.isChapterOpen(2), "legacy C2 unlocked");
            check(ChapterPressure.desired(src.currentEra(), src::isChapterCompleted).step() == 1, "pressure step advances to 1");
        }
    }

    // 2. QaSeasonFixtureBuilder safety guards + 4-fold activation gate
    private static void testQaFixtureBuilderGuardsAndFourFoldActivation(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        Files.createDirectories(serverRoot);

        // Missing .P3-QA-ONLY -> builder refuses
        expectRefused(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-qa", "season-2"),
                "builder requires .P3-QA-ONLY");

        // Wrong port 25565 -> builder refuses
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);
        expectRefused(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25565, dataDir, "mig-qa", "season-2"),
                "builder requires port 25579");

        // Path outside serverRoot -> builder refuses
        expectRefused(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dir.resolve("outside"), "mig-qa", "season-2"),
                "builder refuses path outside serverRoot");

        // Non-empty target dir -> builder refuses (never overwrites existing data)
        Path nonEmpty = serverRoot.resolve("plugins/NonEmpty");
        Files.createDirectories(nonEmpty);
        Files.writeString(nonEmpty.resolve("existing.txt"), "do-not-touch\n", StandardCharsets.UTF_8);
        expectRefused(() -> QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, nonEmpty, "mig-qa", "season-2"),
                "builder refuses non-empty target dir");

        // Valid isolated QA build succeeds
        var built = QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-qa", "season-2");
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");

        // Gate 1: qa-season-active=false -> FAIL_CLOSED (never auto-activates, never falls back to LEGACY_DEFAULT)
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, false, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED, "qa-season-active=false fails closed");
        }
        // Gate 2: wrong port 25565 even with qa-season-active=true -> FAIL_CLOSED
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED, "prod port 25565 fails closed even with flag=true");
        }
        // Gate 3: wrong marker content -> FAIL_CLOSED
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE), "QA\n", StandardCharsets.UTF_8);
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED, "wrong marker content fails closed");
        }
        // Restore valid marker -> ALL FOUR gates met -> SEASON_ACTIVE!
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.SEASON_ACTIVE && br.decision().isSeasonActive(), "all 4 gates activate SEASON_ACTIVE");
            check(br.activeFacade() != null && br.activeFacade().completionSource().isPresent(), "activeFacade provides SeasonCompletionSource");
            var src = br.activeFacade().completionSource().orElseThrow();
            check("season-2".equals(src.activeSeasonId()) && src.currentEra() == 0 && src.isChapterOpen(1), "season-2 Era 0 C1 open");
            // Region gate check: old_signal_station INVESTIGATING retained, REPAIRING (Era II) still blocked at Era 0!
            check(SeasonCompletionSource.canRetainExistingRegionState("INVESTIGATING"), "INVESTIGATING retained");
            check(!SeasonCompletionSource.canAdvanceRegionStage("INVESTIGATING", "REPAIRING", 1, src.currentEra(), true),
                    "old_signal_station REPAIRING Era II gate blocked at Era 0");
        }
        // Legacy hashes 100% untouched
        check(built.legacyCampaignSha256().equals(DurableCanonicalStore.sha256File(camp)), "legacy campaign hash unchanged");
        check(built.legacyP2aSha256().equals(DurableCanonicalStore.sha256File(p2a)), "legacy p2a hash unchanged");
    }

    // 3. SEASON_ACTIVE read-only commands, blocked writers, zero UUID leak, synthetic C1/C2 progression + restart
    private static void testSeasonActiveReadOnlyBlockedWritersAndC1C2Restart(Path dir) throws Exception {
        Path serverRoot = dir.resolve("qa-server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        Files.createDirectories(serverRoot);
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);

        var built = QaSeasonFixtureBuilder.buildIsolatedSyntheticResumed(serverRoot, 25579, dataDir, "mig-c1c2", "season-2");
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");

        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            var dec = br.decision();
            var sl = br.activeFacade().seasonLedger().orElseThrow();
            SeasonCompletionSource src = br.activeFacade().completionSource().orElseThrow();

            // Non-OP public status & console status -> accepted, zero UUID leak
            var pubOut = SeasonPluginGate.handleSeasonActiveWorldQuestCommand(false, serverRoot, 25579, dataDir, dec, src, new String[]{"status"});
            check(pubOut.accepted(), "non-OP /wq status accepted in SEASON_ACTIVE");
            String pubText = String.join("\n", pubOut.messages());
            check(pubText.contains("season-2") && pubText.contains("当前阶段 1"), "public status shows season and active stage");
            check(!pubText.contains(QaSeasonFixtureBuilder.SYNTH_ALICE.toString()) && !pubText.contains(QaSeasonFixtureBuilder.SYNTH_BOB.toString()),
                    "public status leaks ZERO player UUIDs");

            // All un-wired / mutating player commands explicitly refused with zero writes
            for (String blockedOp : List.of("donate", "report", "claim", "advance", "rewards", "activities", "defense")) {
                var r = SeasonPluginGate.handleSeasonActiveWorldQuestCommand(false, serverRoot, 25579, dataDir, dec, src, new String[]{blockedOp});
                check(!r.accepted(), "un-wired /wq " + blockedOp + " refused in SEASON_ACTIVE");
            }

            // Synthetic non-player progression of C1 across all 3 stages -> COMPLETED, then open C2
            check(sl.creditObservation(1, "s2_c1_report", QaSeasonFixtureBuilder.SYNTH_ALICE, "b2-s1", 1) == 1, "C1 stage 1 done");
            check(src.currentActiveStage(1) == 2, "C1 stage 2 active");
            var tx = sl.reserveDonationTx("b2-s2-tx", 1, "s2_c1_supply", QaSeasonFixtureBuilder.SYNTH_BOB, 40).orElseThrow();
            check(sl.resolveDonationTx(tx.txId(), true), "C1 stage 2 donation resolved");
            check(src.currentActiveStage(1) == 3, "C1 stage 3 active");
            check(sl.creditObservation(1, "s2_c1_patrol", QaSeasonFixtureBuilder.SYNTH_CAROL, "b2-s3", 10) == 10, "C1 stage 3 done");
            check(src.isChapterCompleted(1) && ChapterPressure.desired(src.currentEra(), src::isChapterCompleted).step() == 1,
                    "C1 COMPLETED reflected in SeasonCompletionSource & ChapterPressure");

            sl.openChapter(QaSeasonFixtureBuilder.defaultSyntheticC2("season-2"));
            check(src.isChapterOpen(2) && src.currentActiveStage(2) == 1, "C2 opened at stage 1");
            check(sl.creditObservation(2, "s2_c2_order", QaSeasonFixtureBuilder.SYNTH_ALICE, "b2-c2-s1", 5) == 5, "C2 stage 1 done");
        }

        // Cold restart -> verify C1 COMPLETED & C2 stage 2 restored from disk without external config!
        try (var br2 = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, dataDir, camp, p2a)) {
            check(br2.decision().isSeasonActive(), "clean cold restart into SEASON_ACTIVE");
            var src = br2.activeFacade().completionSource().orElseThrow();
            var sl = br2.activeFacade().seasonLedger().orElseThrow();
            check(src.isChapterCompleted(1) && src.isChapterOpen(2) && src.currentActiveStage(2) == 2,
                    "C1 completed & C2 stage 2 restored across restart");
            check(sl.creditObservation(2, "s2_c2_granary", QaSeasonFixtureBuilder.SYNTH_BOB, "b2-c2-s2", 4) == 4, "C2 stage 2 done");
            check(src.isChapterCompleted(2) && ChapterPressure.desired(src.currentEra(), src::isChapterCompleted).step() == 2,
                    "C2 COMPLETED reflected in unified source & ChapterPressure");
        }

        // Legacy immutable archives still 100% byte-identical after full C1+C2 synthetic progression & restart
        check(built.legacyCampaignSha256().equals(DurableCanonicalStore.sha256File(camp)), "legacy campaign untouched after C1+C2");
        check(built.legacyP2aSha256().equals(DurableCanonicalStore.sha256File(p2a)), "legacy p2a untouched after C1+C2");
    }

    @FunctionalInterface interface ThrowingRunnable { void run() throws Exception; }

    private static void expectRefused(ThrowingRunnable r, String msg) {
        boolean failed = false;
        try { r.run(); } catch (Exception ex) { failed = true; }
        check(failed, "expected refusal: " + msg);
    }
}
