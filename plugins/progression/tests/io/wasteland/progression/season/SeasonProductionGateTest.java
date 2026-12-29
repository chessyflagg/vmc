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
 * P3-103 single representative pure test for the production new-season activation context:
 *  - legacy default unchanged (zero files created)
 *  - production gate default-off / port 25565 / explicit root / approved release + manifest + RESUMED pointer
 *  - QA and production mutually exclusive; QA whitelist never widened
 *  - real non-QA identity accepted by production policy, OP and synthetic fixtures refused
 *  - real UUID shared-contribution cold read succeeds under production policy, QA default still CORRUPT
 *  - missing/invalid release, confirmation, manifest hash, COMMITTED pointer -> FAIL_CLOSED with reset facade
 */
public final class SeasonProductionGateTest {
    private static int assertions = 0;

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    private static final UUID REAL_PLAYER = UUID.fromString("cb3b7f2d-b389-46a9-953b-4f9fd2e7b90e");
    private static final UUID REAL_PLAYER_2 = UUID.fromString("769ecd0d-ab79-4891-8a59-79f2480b3aba");
    private static final UUID ALICE = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    private static final UUID BOB = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("p3-103-production-gate-");
        try {
            testLegacyDefaultUnchanged(root.resolve("legacy"));
            testProductionActivationAndIsolation(root.resolve("prod"));
            testMissingVerificationRefused(root.resolve("missing"));
            testRealUuidSharedColdReadSeparation(root.resolve("shared-read"));
            System.out.println("P3_103_PRODUCTION_GATE_TESTS_OK assertions=" + assertions);
        } finally {
            deleteRecursive(root);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static void writeLegacyFixtures(Path dir) throws Exception {
        Files.createDirectories(dir);
        String tsv = "# C|chapter|era|title|prerequisites\n"
                + "C|1|1|Camp|\nG|1|c1_wood|Wood|donate|OAK_PLANKS|64\n"
                + "C|2|1|Granary|1\nG|2|c2_bread|Bread|donate|BREAD|32\n";
        Files.writeString(dir.resolve("campaign.tsv"), tsv, StandardCharsets.UTF_8);
        var plan = LegacyFormatReader.readCampaignPlan(dir.resolve("campaign.tsv"));
        String camp = "schema=3\nfingerprint=" + plan.fingerprint() + "\nera=0\ntransition=NONE\npaused=false\n"
                + "count.c1_wood=64\ncontrib.c1_wood." + ALICE + "=64\n"
                + "receipt.c1." + ALICE + "=AVAILABLE\n"
                + "count.c2_bread=12\ncontrib.c2_bread." + BOB + "=12\n";
        Files.writeString(dir.resolve("campaign-v3.properties"), camp, StandardCharsets.UTF_8);
    }

    private static void buildMigration(Path dir, String seasonId, String migrationId, boolean resume) throws Exception {
        // Uses ONLY the existing migration service; no new production simulator/ledger is introduced.
        var svc = new SeasonMigrationService(dir, dir.resolve("campaign.tsv"), dir.resolve("campaign-v3.properties"),
                dir.resolve("p2a-rewards.ledger"), dir.resolve("regions-v1.properties"), migrationId, seasonId);
        svc.freeze(CrashPoint.NONE);
        svc.settle(new CompensationPolicy("v1", Map.of("WHITE_BANNER", 1), Map.of("kill", 1)), CrashPoint.NONE);
        var c1 = FrozenChapterRules.freeze(seasonId, 1, 1, 0, List.of(),
                List.of(new GoalSpec("g1", 1, true, "visit", 1, 100)), Map.of("IRON_INGOT", 8));
        svc.commit(c1, CrashPoint.NONE);
        if (resume) svc.resume(true);
    }

    private static void writeRelease(Path dir, String seasonId, String migrationId, String manifestSha,
                                     String status, String confirmation, String approvedBy, String approvedAt) throws Exception {
        Path releasePath = dir.resolve(SeasonPluginGate.PRODUCTION_RELEASE_FILE);
        Files.deleteIfExists(releasePath);
        TreeMap<String, String> kv = new TreeMap<>();
        if (status != null) kv.put("status", status);
        if (confirmation != null) kv.put("confirmation", confirmation);
        if (approvedBy != null) kv.put("approvedBy", approvedBy);
        if (approvedAt != null) kv.put("approvedAt", approvedAt);
        kv.put("seasonId", seasonId);
        kv.put("migrationId", migrationId);
        if (manifestSha != null) kv.put("manifest.sha256", manifestSha);
        try (var st = DurableCanonicalStore.createNew(releasePath,
                CanonicalKV.encode(SeasonPluginGate.PRODUCTION_RELEASE_HEADER, kv))) {
            // closed
        }
    }

    private static void writeValidRelease(Path dir, String seasonId, String migrationId) throws Exception {
        String manifestSha = DurableCanonicalStore.sha256File(dir.resolve("migration-" + migrationId + ".manifest"));
        writeRelease(dir, seasonId, migrationId, manifestSha,
                SeasonPluginGate.PRODUCTION_RELEASE_STATUS_APPROVED,
                SeasonPluginGate.PRODUCTION_RELEASE_CONFIRMATION,
                "ROOT-AUDITED", "2026-12-27T00:00:00Z");
    }

    // ------------------------------------------------------------------ 1. legacy default unchanged

    private static void testLegacyDefaultUnchanged(Path dir) throws Exception {
        writeLegacyFixtures(dir);
        long before = Files.list(dir).count();
        var dec = SeasonPluginGate.evaluateStartup(dir, dir.resolve("campaign-v3.properties"), dir.resolve("p2a-rewards.ledger"));
        check(dec.mode() == SeasonMode.LEGACY_DEFAULT && dec.allowLegacyBoot()
                && dec.origin() == SeasonActivationOrigin.NONE && !dec.isProductionSeasonActive(), "clean legacy default unchanged");
        try (var br = SeasonPluginGate.evaluateStartup(dir, 25565, false, false,
                dir, dir.resolve("campaign-v3.properties"), dir.resolve("p2a-rewards.ledger"))) {
            check(br.decision().mode() == SeasonMode.LEGACY_DEFAULT && br.activeFacade() == null,
                    "production flag off/clean dir still legacy default");
        }
        check(Files.list(dir).count() == before, "legacy/production gate evaluation creates ZERO files");
        try (var br = SeasonPluginGate.evaluateStartup(dir, 25565, false, true,
                dir, dir.resolve("campaign-v3.properties"), dir.resolve("p2a-rewards.ledger"))) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null,
                    "production flag on without explicit production root/release fails closed");
        }
    }

    // ------------------------------------------------------------------ 2. production activation + isolation

    private static void testProductionActivationAndIsolation(Path dir) throws Exception {
        Path serverRoot = dir.resolve("server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        writeLegacyFixtures(dataDir);
        buildMigration(dataDir, "season-prod-1", "mig-prod-1", true);
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");

        // Missing approved release -> FAIL_CLOSED, no facade retained.
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null,
                    "production gate refuses missing approved release");
        }

        writeValidRelease(dataDir, "season-prod-1", "mig-prod-1");

        // QA flag alone never opens on production port / without QA marker, even with valid season files.
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, true, false, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null,
                    "qa-season-active cannot open on production port 25565");
        }
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, true, false, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null,
                    "QA gate still requires .P3-QA-ONLY marker; never widened");
        }
        // Both flags -> conflict refused.
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, true, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null,
                    "QA + production flags simultaneously refused");
        }

        // Full valid production activation.
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.SEASON_ACTIVE, "all production validations activate SEASON_ACTIVE");
            check(br.decision().isProductionSeasonActive() && !br.decision().isQaSeasonActive()
                    && br.decision().origin() == SeasonActivationOrigin.PRODUCTION, "origin is PRODUCTION only");
            check(br.activeFacade() != null && br.activeFacade().seasonLedger().isPresent(), "production facade opened");
            var ctx = SeasonActivationContext.production(br.activeFacade());
            check(ctx.isOpen() && ctx.isProduction() && !ctx.isQa(), "production context open and exclusive");
            check(ctx.allowsPlayerAction(REAL_PLAYER, false), "real non-QA non-OP player allowed in production context");
            check(!ctx.allowsPlayerAction(REAL_PLAYER, true), "OP refused by production context");
            check(!ctx.allowsPlayerAction(QaSeasonFixtureBuilder.QA_P3_WARP1, false), "QA synthetic identity refused in production");
            check(ctx.allowsSharedContributionIdentity(REAL_PLAYER), "real UUID allowed for shared identity policy");
            check(!ctx.allowsSharedContributionIdentity(QaSeasonFixtureBuilder.QA_P3_WARP1), "QA synthetic UUID refused for shared identity in production");
            ctx.close();
            check(!ctx.isOpen() && !ctx.allowsPlayerAction(REAL_PLAYER, false), "closed context fails closed (failure reset)");
        }

        // QA marker present => production refused (mutual exclusion).
        Files.writeString(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE), SeasonPluginGate.QA_MARKER_CONTENT + "\n", StandardCharsets.UTF_8);
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null,
                    "QA marker at production root blocks production activation");
        }
        Files.deleteIfExists(serverRoot.resolve(SeasonPluginGate.QA_MARKER_FILE));

        // Wrong port for production (25579 without marker): refused.
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25579, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null,
                    "production activation requires port 25565");
        }

        // Pure policy separation: QA whitelist unchanged, production real non-QA identity accepted.
        check(SeasonPluginGate.isProductionPlayerIdentity(REAL_PLAYER), "real UUID is production identity");
        check(!SeasonPluginGate.isProductionPlayerIdentity(QaSeasonFixtureBuilder.QA_P3_WARP1), "QA warp identity not production");
        check(!SeasonPluginGate.isProductionPlayerIdentity(ALICE), "synthetic fixture ALICE not production");
        check(!SeasonPluginGate.isProductionPlayerIdentity(null), "null not production identity");
        check(SeasonActorPolicy.productionRealPlayers().allowsPlayerAction(REAL_PLAYER, false), "prod policy allows real non-OP");
        check(!SeasonActorPolicy.productionRealPlayers().allowsPlayerAction(REAL_PLAYER, true), "prod policy refuses OP");
        check(!SeasonActorPolicy.productionRealPlayers().allowsPlayerAction(QaSeasonFixtureBuilder.QA_P3_WARP1, false), "prod policy refuses QA fixture");
        check(!SeasonActorPolicy.qaOnly().allowsPlayerAction(REAL_PLAYER, false), "QA policy refuses real UUID (no widening)");
        check(!SeasonActorPolicy.qaOnly().allowsPlayerAction(ALICE, false), "QA policy still only the two whitelist identities");
        check(SeasonActorPolicy.qaOnly().allowsPlayerAction(QaSeasonFixtureBuilder.QA_P3_WARP1, false)
                && SeasonActorPolicy.qaOnly().allowsPlayerAction(QaSeasonFixtureBuilder.QA_P3_WARP2, false), "QA whitelist unchanged");
        check(SeasonActorPolicy.productionRealPlayers().allowsSharedContributionIdentity(REAL_PLAYER), "prod shared identity allows real UUID");
        check(!SeasonActorPolicy.qaOnly().allowsSharedContributionIdentity(REAL_PLAYER), "QA shared identity refuses real UUID");
    }

    // ------------------------------------------------------------------ 3. missing verification refused

    private static void testMissingVerificationRefused(Path dir) throws Exception {
        Path serverRoot = dir.resolve("server");
        Path dataDir = serverRoot.resolve("plugins/WastelandProgression");
        writeLegacyFixtures(dataDir);
        buildMigration(dataDir, "season-prod-2", "mig-prod-2", true);
        Path camp = dataDir.resolve("campaign-v3.properties");
        Path p2a = dataDir.resolve("p2a-rewards.ledger");
        String manifestSha = DurableCanonicalStore.sha256File(dataDir.resolve("migration-mig-prod-2.manifest"));
        String okStatus = SeasonPluginGate.PRODUCTION_RELEASE_STATUS_APPROVED;
        String okConfirm = SeasonPluginGate.PRODUCTION_RELEASE_CONFIRMATION;

        // Unapproved status / missing confirmation / missing authorizer / wrong manifest hash.
        writeRelease(dataDir, "season-prod-2", "mig-prod-2", manifestSha, "PENDING", okConfirm, "ROOT", "2026-12-27T00:00:00Z");
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null, "non-APPROVED release refused");
        }
        writeRelease(dataDir, "season-prod-2", "mig-prod-2", manifestSha, okStatus, "WRONG", "ROOT", "2026-12-27T00:00:00Z");
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null, "wrong confirmation token refused");
        }
        writeRelease(dataDir, "season-prod-2", "mig-prod-2", manifestSha, okStatus, okConfirm, "", "2026-12-27T00:00:00Z");
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null, "missing approver refused");
        }
        writeRelease(dataDir, "season-prod-2", "mig-prod-2", "0".repeat(64), okStatus, okConfirm, "ROOT", "2026-12-27T00:00:00Z");
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null, "manifest hash mismatch refused");
        }
        writeValidRelease(dataDir, "season-prod-2", "mig-prod-2");
        Files.deleteIfExists(dataDir.resolve("migration-mig-prod-2.manifest"));
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot, 25565, false, true, dataDir, camp, p2a)) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null, "missing approved manifest refused");
        }

        // COMMITTED (not yet RESUMED) pointer -> refused even with valid release/manifest.
        Path dir2 = dir.resolve("committed");
        Path serverRoot2 = dir2.resolve("server");
        Path dataDir2 = serverRoot2.resolve("plugins/WastelandProgression");
        writeLegacyFixtures(dataDir2);
        buildMigration(dataDir2, "season-prod-3", "mig-prod-3", false);
        writeValidRelease(dataDir2, "season-prod-3", "mig-prod-3");
        try (var br = SeasonPluginGate.evaluateStartup(serverRoot2, 25565, false, true, dataDir2,
                dataDir2.resolve("campaign-v3.properties"), dataDir2.resolve("p2a-rewards.ledger"))) {
            check(br.decision().mode() == SeasonMode.FAIL_CLOSED && br.activeFacade() == null, "COMMITTED pointer refused (RESUMED required)");
        }
    }

    // ------------------------------------------------------------------ 4. real-UUID shared cold read vs QA default

    private static FrozenChapterRules simpleRule(String seasonId, int ch) {
        int era = (ch - 1) / 4;
        List<Integer> prereqs = ch == 1 ? List.of() : List.of(ch - 1);
        return FrozenChapterRules.freeze(seasonId, 1, ch, era, prereqs,
                List.of(new GoalSpec("c" + ch + "_g1", 1, true, "visit", 1, 100)), Map.of("IRON_INGOT", 8));
    }

    private static FrozenChapterRules c4DefenseRule(String seasonId) {
        return FrozenChapterRules.freeze(seasonId, 1, 4, 0, List.of(3),
                List.of(new GoalSpec(SeasonLedger.C4_SHARED_DEFENSE_GOAL_ID, 1, true, "visit", 1, 100)),
                Map.of("IRON_INGOT", 8));
    }

    private static void completeSimple(SeasonLedger sl, int ch, String tag) {
        check(sl.creditObservation(ch, "c" + ch + "_g1", REAL_PLAYER, tag + "-c" + ch, 1) == 1, "credit C" + ch);
        check(sl.isChapterCompleted(ch), "completed C" + ch);
    }

    private static void testRealUuidSharedColdReadSeparation(Path dir) throws Exception {
        Files.createDirectories(dir);
        Path file = dir.resolve("season-shared-v1.ledger");
        String seasonId = "season-shared";
        try (SeasonLedger created = SeasonLedger.createNew(file, seasonId, simpleRule(seasonId, 1))) {
            // created; closed below
        }
        try (SeasonLedger sl = SeasonLedger.openExisting(file, seasonId, SeasonActorPolicy.productionRealPlayers())) {
            completeSimple(sl, 1, "shared");
            sl.openChapter(simpleRule(seasonId, 2));
            completeSimple(sl, 2, "shared");
            sl.openChapter(simpleRule(seasonId, 3));
            completeSimple(sl, 3, "shared");
            sl.openChapter(c4DefenseRule(seasonId));

            Map<UUID, UUID> kills = new LinkedHashMap<>();
            for (int i = 0; i < 4; i++) kills.put(UUID.randomUUID(), REAL_PLAYER);
            SeasonDefenseReceipt receipt = new SeasonDefenseReceipt(
                    UUID.randomUUID(), SeasonLedger.C4_SHARED_DEFENSE_GOAL_ID, "public_core_site", "wasteland",
                    "lease-prod-1", 1000L, 2000L, Set.of(REAL_PLAYER), kills, 2, 2, false);
            check(sl.creditSharedDefenseContribution(4, receipt) == 1, "production shared credit accepts real non-QA UUID");
            check(sl.sharedGoalWeights(4, SeasonLedger.C4_SHARED_DEFENSE_GOAL_ID).getOrDefault(REAL_PLAYER, 0) == 4,
                    "real UUID shared weights persisted");
        }
        // Cold read with production policy accepts legitimate real UUIDs (not auto-CORRUPT).
        try (SeasonLedger reopened = SeasonLedger.openExisting(file, seasonId, SeasonActorPolicy.productionRealPlayers())) {
            check(reopened.isChapterCompleted(4), "production cold read restored completed C4");
            check(reopened.sharedGoalWeights(4, SeasonLedger.C4_SHARED_DEFENSE_GOAL_ID).getOrDefault(REAL_PLAYER, 0) == 4,
                    "production cold read restored real UUID shared weights");
        }
        // The exact same ledger under the default QA policy is still strict (synthetic whitelist only).
        boolean corrupt = false;
        try (SeasonLedger ignored = SeasonLedger.openExisting(file, seasonId)) {
            // should not open
        } catch (DurableCanonicalStore.StoreException ex) {
            corrupt = ex.reason() == DurableCanonicalStore.Reason.CORRUPT;
        }
        check(corrupt, "QA default cold read still rejects real UUID shared identity as CORRUPT (no QA widening)");
    }

    private static void deleteRecursive(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (var s = Files.walk(p)) {
            s.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException ignored) {} });
        }
    }
}
