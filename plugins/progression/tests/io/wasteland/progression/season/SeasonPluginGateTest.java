package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonMigrationService.CompensationPolicy;
import io.wasteland.progression.season.SeasonMigrationService.CrashPoint;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Pure-Java unit tests for batch-1 plugin facade gate (SeasonPluginGate).
 * Verifies:
 * - Clean directory -> LEGACY_DEFAULT (zero files created)
 * - Freeze manifest / missing pointer / unauthorized pointer / COMMITTED not RESUMED / corrupt pointer -> FAIL_CLOSED
 * - Strict seasonId/migrationId regex [A-Za-z0-9_-]{1,64} & path traversal rejection
 * - Console-only + `.P3-QA-ONLY` + port 25579 gate for `dry-run`
 * - Non-console rejected, no UUIDs leaked, zero season artifacts created, unknown format rejected, write subcommands blocked
 */
public final class SeasonPluginGateTest {

    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static final UUID ALICE = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID BOB   = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("p3a-gate-qa-");
        try {
            testCleanDefaultLegacy(root.resolve("g1-clean"));
            testFailClosedOnTracesAndPointers(root.resolve("g2-failclosed"));
            testStrictIdAndPathValidation(root.resolve("g3-id-path"));
            testConsoleDryRunGatesRedactionAndZeroSideEffects(root.resolve("g4-dryrun"));
            System.out.println("P3A_PLUGIN_GATE_TESTS_OK assertions=" + assertions);
        } finally {
            deleteRecursive(root);
        }
    }

    private static void writeFixtures(Path dir, boolean withAirdrop, boolean withInFlight) throws Exception {
        Files.createDirectories(dir);
        String tsv = "# C|chapter|era|title|prerequisites\n"
                + "C|1|1|Camp|\nG|1|c1_wood|Wood|donate|OAK_PLANKS|64\n"
                + "C|2|1|Granary|1\nG|2|c2_bread|Bread|donate|BREAD|32\n"
                + (withAirdrop ? "G|2|c2_drop|Drop|airdrop|ANY|2\n" : "");
        Files.writeString(dir.resolve("campaign.tsv"), tsv, StandardCharsets.UTF_8);
        var plan = LegacyFormatReader.readCampaignPlan(dir.resolve("campaign.tsv"));
        String camp = "schema=3\nfingerprint=" + plan.fingerprint() + "\nera=0\ntransition=NONE\npaused=false\n"
                + "count.c1_wood=64\ncontrib.c1_wood." + ALICE + "=64\n"
                + "receipt.c1." + ALICE + "=" + (withInFlight ? "IN_FLIGHT" : "AVAILABLE") + "\n"
                + "count.c2_bread=12\ncontrib.c2_bread." + BOB + "=12\n"
                + (withAirdrop ? "count.c2_drop=1\ncontrib.c2_drop." + BOB + "=1\n" : "");
        Files.writeString(dir.resolve("campaign-v3.properties"), camp, StandardCharsets.UTF_8);
    }

    private static void testCleanDefaultLegacy(Path dir) throws Exception {
        writeFixtures(dir, false, false);
        long filesBefore = Files.list(dir).count();
        var dec = SeasonPluginGate.evaluateStartup(dir, dir.resolve("campaign-v3.properties"), dir.resolve("p2a-rewards.ledger"));
        check(dec.mode() == SeasonMode.LEGACY_DEFAULT && dec.allowLegacyBoot(), "clean dir allows legacy boot");
        check(Files.list(dir).count() == filesBefore, "startup gate creates ZERO files");
    }

    private static void testFailClosedOnTracesAndPointers(Path dir) throws Exception {
        // (a) Freeze trace without pointer -> FAIL_CLOSED
        Path d1 = dir.resolve("frozen");
        writeFixtures(d1, false, false);
        var svc = new SeasonMigrationService(d1, d1.resolve("campaign.tsv"), d1.resolve("campaign-v3.properties"),
                d1.resolve("p2a-rewards.ledger"), d1.resolve("regions-v1.properties"), "mig-1", "season-2");
        svc.freeze(CrashPoint.NONE);
        var decFrozen = SeasonPluginGate.evaluateStartup(d1, d1.resolve("campaign-v3.properties"), d1.resolve("p2a-rewards.ledger"));
        check(decFrozen.mode() == SeasonMode.FAIL_CLOSED && !decFrozen.allowLegacyBoot(), "freeze trace fails closed");

        // (b) COMMITTED not RESUMED -> FAIL_CLOSED
        svc.settle(new CompensationPolicy("v1", Map.of("WHITE_BANNER", 1), Map.of("kill", 1)), CrashPoint.NONE);
        var c1 = FrozenChapterRules.freeze("season-2", 1, 1, 0, List.of(),
                List.of(new GoalSpec("g1", 1, true, "visit", 1, 100)), Map.of("IRON_INGOT", 8));
        svc.commit(c1, CrashPoint.NONE);
        var decCommitted = SeasonPluginGate.evaluateStartup(d1, d1.resolve("campaign-v3.properties"), d1.resolve("p2a-rewards.ledger"));
        check(decCommitted.mode() == SeasonMode.FAIL_CLOSED && !decCommitted.allowLegacyBoot(), "COMMITTED pointer fails closed in batch-1");

        // (c) RESUMED pointer still fails closed in batch-1 (not authorized to enter season runtime yet)
        svc.resume(true);
        var decResumed = SeasonPluginGate.evaluateStartup(d1, d1.resolve("campaign-v3.properties"), d1.resolve("p2a-rewards.ledger"));
        check(decResumed.mode() == SeasonMode.FAIL_CLOSED && !decResumed.allowLegacyBoot(), "unauthorized RESUMED pointer fails closed in batch-1");

        // (d) Corrupt pointer -> FAIL_CLOSED
        Files.writeString(d1.resolve("active-season.pointer"), "CORRUPT_DATA\n", StandardCharsets.UTF_8);
        var decCorrupt = SeasonPluginGate.evaluateStartup(d1, d1.resolve("campaign-v3.properties"), d1.resolve("p2a-rewards.ledger"));
        check(decCorrupt.mode() == SeasonMode.FAIL_CLOSED && !decCorrupt.allowLegacyBoot(), "corrupt pointer fails closed");
    }

    private static void testStrictIdAndPathValidation(Path dir) throws Exception {
        writeFixtures(dir, false, false);
        for (String badId : List.of("", "../escape", "a/b", "a\\b", "bad id", "x".repeat(65))) {
            boolean threw = false;
            try {
                new SeasonMigrationService(dir, dir.resolve("campaign.tsv"), dir.resolve("campaign-v3.properties"),
                        null, null, badId, "season-2");
            } catch (IllegalArgumentException ex) { threw = true; }
            check(threw, "invalid migrationId rejected: " + badId);

            boolean threw2 = false;
            try {
                new SeasonMigrationService(dir, dir.resolve("campaign.tsv"), dir.resolve("campaign-v3.properties"),
                        null, null, "mig-ok", badId);
            } catch (IllegalArgumentException ex) { threw2 = true; }
            check(threw2, "invalid targetSeasonId rejected: " + badId);
        }
    }

    private static void testConsoleDryRunGatesRedactionAndZeroSideEffects(Path dir) throws Exception {
        Path serverRoot = dir.resolve("server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        writeFixtures(dataDir, false, true); // includes IN_FLIGHT blocker with UUID!
        var dec = SeasonPluginGate.evaluateStartup(dataDir, dataDir.resolve("campaign-v3.properties"), dataDir.resolve("p2a-rewards.ledger"));

        // Non-console rejected for both status and dry-run
        check(!SeasonPluginGate.handleConsoleCommand(false, serverRoot, 25579, dataDir, dec, new String[]{"season", "status"}).accepted(), "non-console status rejected");
        check(!SeasonPluginGate.handleConsoleCommand(false, serverRoot, 25579, dataDir, dec, new String[]{"season", "dry-run"}).accepted(), "non-console dry-run rejected");

        // Console without .P3-QA-ONLY marker -> dry-run rejected
        check(!SeasonPluginGate.handleConsoleCommand(true, serverRoot, 25579, dataDir, dec, new String[]{"season", "dry-run"}).accepted(), "missing QA marker blocks dry-run");

        // Wrong marker content ("QA", empty) -> dry-run rejected & zero writes
        long filesPreWrongMarker = Files.list(dataDir).count();
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE), "QA\n", StandardCharsets.UTF_8);
        check(!SeasonPluginGate.handleConsoleCommand(true, serverRoot, 25579, dataDir, dec, new String[]{"season", "dry-run"}).accepted(), "wrong QA marker content 'QA' blocks dry-run");
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE), "   \n", StandardCharsets.UTF_8);
        check(!SeasonPluginGate.handleConsoleCommand(true, serverRoot, 25579, dataDir, dec, new String[]{"season", "dry-run"}).accepted(), "blank QA marker content blocks dry-run");
        check(Files.list(dataDir).count() == filesPreWrongMarker, "rejected wrong-marker dry-run writes ZERO files");

        // Exact marker content "P3-QA-ONLY", wrong port 25565 (prod port!) -> dry-run rejected
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);
        check(!SeasonPluginGate.handleConsoleCommand(true, serverRoot, 25565, dataDir, dec, new String[]{"season", "dry-run"}).accepted(), "prod port 25565 blocks dry-run");

        // Write subcommands rejected even on QA console
        for (String writeCmd : List.of("freeze", "settle", "commit", "resume", "switch")) {
            check(!SeasonPluginGate.handleConsoleCommand(true, serverRoot, 25579, dataDir, dec, new String[]{"season", writeCmd}).accepted(),
                    "write subcommand rejected in batch-1: " + writeCmd);
        }

        // Valid isolated QA console dry-run: succeeds, ZERO files created, NO raw UUID leaked in output!
        long countBefore = Files.list(dataDir).count();
        var out = SeasonPluginGate.handleConsoleCommand(true, serverRoot, 25579, dataDir, dec, new String[]{"season", "dry-run"});
        check(out.accepted(), "isolated QA console dry-run accepted");
        check(Files.list(dataDir).count() == countBefore, "dry-run creates ZERO season artifacts");
        String joined = String.join("\n", out.messages());
        check(!joined.contains(ALICE.toString()) && !joined.contains(BOB.toString()), "dry-run output MUST NOT leak player UUIDs");
        check(joined.contains("<redacted-uuid>"), "blocker UUID redacted");

        // Ambiguous airdrop dry-run reports DECISION_REQUIRED
        Path dropDir = serverRoot.resolve("plugins/WastelandProgressionDrop");
        writeFixtures(dropDir, true, false);
        var outDrop = SeasonPluginGate.handleConsoleCommand(true, serverRoot, 25579, dropDir, dec, new String[]{"season", "dry-run"});
        check(outDrop.accepted() && String.join("\n", outDrop.messages()).contains("DECISION_REQUIRED"), "airdrop decision flagged");

        // Unknown legacy format rejected cleanly
        Files.writeString(dropDir.resolve("campaign-v3.properties"), "schema=99\n", StandardCharsets.UTF_8);
        var outBad = SeasonPluginGate.handleConsoleCommand(true, serverRoot, 25579, dropDir, dec, new String[]{"season", "dry-run"});
        check(!outBad.accepted(), "unknown legacy format rejected in dry-run");
    }

    private static void deleteRecursive(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (var s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) {} });
        }
    }
}
