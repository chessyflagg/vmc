package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonMigrationService.CompensationPolicy;
import io.wasteland.progression.season.SeasonMigrationService.CrashPoint;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

/**
 * QA-only standalone synthetic fixture builder (never accessible in-game; separate from production release).
 * Generates strictly synthetic legacy P2 files + valid migration artifacts + RESUMED pointer
 * for isolated Paper 25579 testing.
 *
 * Hardened safety guards (validated BEFORE any directory creation or file write):
 * - Pre-validates migrationId and seasonId strictly ([A-Za-z0-9_-]{1,64})
 * - Requires regular non-symlink `.P3-QA-ONLY` with exact UTF-8 trimmed content `P3-QA-ONLY`
 * - Requires explicit port == 25579
 * - Requires serverRootDir to be an existing non-symlink directory
 * - Rejects dataDir == serverRootDir (lexical and realPath)
 * - Rejects symlinks or junctions at ANY existing ancestor between serverRootDir and dataDir (inclusive)
 * - Verifies toRealPath() containment strictly inside realRoot for all existing path segments
 * - Requires target dataDir to be EMPTY (never overwrites existing data)
 * - Uses strictly synthetic UUIDs + literal offline QA names QA_P3_Warp1 / QA_P3_Warp2 (ZERO real player data)
 */
public final class QaSeasonFixtureBuilder {

    public static final UUID SYNTH_ALICE = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001");
    public static final UUID SYNTH_BOB   = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002");
    public static final UUID SYNTH_CAROL = UUID.fromString("cccccccc-0000-4000-8000-000000000003");
    public static final UUID QA_P3_WARP1 = offlineUuid("QA_P3_Warp1");
    public static final UUID QA_P3_WARP2 = offlineUuid("QA_P3_Warp2");

    private static final String SAFE_ID_PATTERN = "[A-Za-z0-9_-]{1,64}";

    private QaSeasonFixtureBuilder() {}

    public static UUID offlineUuid(String literalName) {
        Objects.requireNonNull(literalName, "literalName");
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + literalName).getBytes(StandardCharsets.UTF_8));
    }

    public record BuiltFixture(
            Path dataDir,
            String migrationId,
            String seasonId,
            String legacyCampaignSha256,
            String legacyP2aSha256,
            String compensationSha256) {}

    public static FrozenChapterRules defaultSyntheticC1(String seasonId) {
        return FrozenChapterRules.freeze(
                seasonId, 1, 1, 0, List.of(),
                List.of(
                        new GoalSpec("s2_c1_report", 1, true, "visit", 1, 20),
                        new GoalSpec("s2_c1_supply", 2, true, "donate", 40, 50),
                        new GoalSpec("s2_c1_patrol", 3, true, "kill", 10, 30),
                        new GoalSpec("s2_c1_bonus",  3, false, "visit", 1, 0)
                ),
                Map.of("IRON_INGOT", 48, "COAL", 36));
    }

    public static FrozenChapterRules defaultSyntheticC2(String seasonId) {
        return FrozenChapterRules.freeze(
                seasonId, 1, 2, 0, List.of(1),
                List.of(
                        new GoalSpec("s2_c2_order", 1, true, "team_order", 5, 40),
                        new GoalSpec("s2_c2_granary", 2, true, "place", 4, 60)
                ),
                Map.of("COOKED_CHICKEN", 40, "TORCH", 48));
    }

    /**
     * Validates all IDs, QA marker/port, realPath containment, ancestor non-symlink invariants,
     * and empty target directory BEFORE creating any directory or writing any file.
     */
    public static Path validateAndPrepareTargetDir(
            Path serverRootDir,
            int serverPort,
            Path dataDir,
            String migrationId,
            String seasonId) throws IOException {
        Objects.requireNonNull(serverRootDir, "serverRootDir");
        Objects.requireNonNull(dataDir, "dataDir");
        if (migrationId == null || !migrationId.matches(SAFE_ID_PATTERN)) {
            throw new IllegalArgumentException("QA_FIXTURE_REFUSED: invalid migrationId (must match " + SAFE_ID_PATTERN + ")");
        }
        if (seasonId == null || !seasonId.matches(SAFE_ID_PATTERN)) {
            throw new IllegalArgumentException("QA_FIXTURE_REFUSED: invalid seasonId (must match " + SAFE_ID_PATTERN + ")");
        }
        if (serverPort != SeasonPluginGate.ISOLATED_QA_PORT
                || !SeasonPluginGate.isIsolatedQaEnvironment(serverRootDir, serverPort)) {
            throw new IllegalStateException("QA_FIXTURE_REFUSED: requires regular .P3-QA-ONLY ('P3-QA-ONLY') and port 25579");
        }

        Path absRoot = serverRootDir.toAbsolutePath().normalize();
        if (!Files.exists(absRoot, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(absRoot)
                || !Files.isDirectory(absRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("QA_FIXTURE_REFUSED: serverRootDir must be an existing non-symlink directory");
        }
        Path realRoot = absRoot.toRealPath();

        // Also check no existing ancestor of absData inside absRoot is a symlink or escapes realRoot
        Path absData = dataDir.toAbsolutePath().normalize();
        if (absData.equals(absRoot)) {
            throw new IllegalStateException("QA_FIXTURE_REFUSED: dataDir must not equal serverRootDir");
        }
        if (!absData.startsWith(absRoot)) {
            throw new IllegalStateException("QA_FIXTURE_REFUSED: dataDir must be strictly inside serverRootDir");
        }

        Path rel = absRoot.relativize(absData);
        if (rel.getNameCount() == 0 || rel.toString().isEmpty()) {
            throw new IllegalStateException("QA_FIXTURE_REFUSED: dataDir must not equal serverRootDir");
        }

        Path cursor = absRoot;
        for (Path segment : rel) {
            String segStr = segment.toString();
            if (".".equals(segStr) || "..".equals(segStr) || segStr.isEmpty()) {
                throw new IllegalStateException("QA_FIXTURE_REFUSED: illegal path segment in dataDir: " + segStr);
            }
            cursor = cursor.resolve(segment);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(cursor)) {
                    throw new IllegalStateException("QA_FIXTURE_REFUSED: symlink detected in target path/ancestor: " + cursor);
                }
                if (!Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("QA_FIXTURE_REFUSED: non-directory component in target path: " + cursor);
                }
                Path realCursor = cursor.toRealPath();
                if (!realCursor.startsWith(realRoot) || realCursor.equals(realRoot)) {
                    throw new IllegalStateException("QA_FIXTURE_REFUSED: realPath escapes or equals serverRootDir: " + realCursor);
                }
            }
        }

        if (Files.exists(absData, LinkOption.NOFOLLOW_LINKS)) {
            try (var s = Files.list(absData)) {
                if (s.findAny().isPresent()) {
                    throw new IllegalStateException("QA_FIXTURE_REFUSED: dataDir must be empty (refusing to touch existing data)");
                }
            }
        } else {
            Files.createDirectories(absData);
        }

        Path realData = absData.toRealPath();
        if (Files.isSymbolicLink(absData) || !realData.startsWith(realRoot) || realData.equals(realRoot)) {
            throw new IllegalStateException("QA_FIXTURE_REFUSED: post-create realPath containment failed");
        }
        return realData;
    }

    public static BuiltFixture buildIsolatedSyntheticResumed(
            Path serverRootDir,
            int serverPort,
            Path dataDir,
            String migrationId,
            String seasonId) throws IOException {
        Path normData = validateAndPrepareTargetDir(serverRootDir, serverPort, dataDir, migrationId, seasonId);

        // Write synthetic P2 legacy files
        String tsv = "# C|chapter|era|title|prerequisites\n"
                + "# G|chapter|key|title|kind|arg|target\n"
                + "C|1|1|Camp Foothold|\n"
                + "G|1|c1_wood|Oak Planks|donate|OAK_PLANKS|64\n"
                + "G|1|c1_visit|Signal Check|visit|13,72,12,8|1\n"
                + "C|2|1|Survivor Granary|1\n"
                + "G|2|c2_bread|Bread Supply|donate|BREAD|32\n"
                + "G|2|c2_granary|Granary Barrels|place|BARREL|4\n"
                + "C|3|1|Field Rescue|1\n"
                + "G|3|c3_kill|Clear Infected|kill|managed|40\n";
        Path tsvPath = normData.resolve("campaign.tsv");
        Files.writeString(tsvPath, tsv, StandardCharsets.UTF_8);
        var plan = LegacyFormatReader.readCampaignPlan(tsvPath);

        String campProps = String.join("\n",
                "schema=3",
                "fingerprint=" + plan.fingerprint(),
                "era=0",
                "transition=NONE",
                "paused=false",
                "count.c1_wood=64",
                "contrib.c1_wood." + SYNTH_ALICE + "=32",
                "contrib.c1_wood." + SYNTH_BOB + "=8",
                "contrib.c1_wood." + QA_P3_WARP1 + "=16",
                "contrib.c1_wood." + QA_P3_WARP2 + "=8",
                "count.c1_visit=1",
                "contrib.c1_visit." + SYNTH_ALICE + "=1",
                "receipt.c1." + SYNTH_ALICE + "=DONE",
                "receipt.c1." + SYNTH_BOB + "=AVAILABLE",
                "receipt.c1." + QA_P3_WARP1 + "=AVAILABLE",
                "receipt.p1." + QA_P3_WARP1 + "=AVAILABLE",
                "receipt.c1." + QA_P3_WARP2 + "=DONE",
                "count.c2_bread=24",
                "contrib.c2_bread." + SYNTH_BOB + "=12",
                "contrib.c2_bread." + QA_P3_WARP1 + "=12",
                "count.c2_granary=2",
                "contrib.c2_granary." + SYNTH_CAROL + "=2",
                "count.c3_kill=17",
                "contrib.c3_kill." + SYNTH_ALICE + "=12",
                "contrib.c3_kill." + QA_P3_WARP2 + "=5"
        ) + "\n";
        Path campPath = normData.resolve("campaign-v3.properties");
        Files.writeString(campPath, campProps, StandardCharsets.UTF_8);

        String dummyHash = "a".repeat(64);
        String b64Eng = Base64.getEncoder().encodeToString("Engineering".getBytes(StandardCharsets.UTF_8));
        String b64Eq = Base64.getEncoder().encodeToString("Equipment".getBytes(StandardCharsets.UTF_8));
        String b64Mem = Base64.getEncoder().encodeToString("Memorial".getBytes(StandardCharsets.UTF_8));
        String p2aBody = "P2A-RECEIPT-LEDGER|1\n"
                + "chapters|1\n"
                + "C|1|" + dummyHash + "|" + dummyHash + "|" + dummyHash + "|0|1|4\n"
                + "T|IRON_INGOT|34\n"
                + "P|" + SYNTH_ALICE + "|50|1|50.0000000000|MAJOR|0|IRON_INGOT:18|IRON_INGOT:18|DONE|engineering|IRON_INGOT:18,TORCH:16\n"
                + "O|MAJOR|engineering|" + b64Eng + "|TORCH:16\n"
                + "O|MAJOR|equipment|" + b64Eq + "|SHIELD:1\n"
                + "O|MAJOR|memorial|" + b64Mem + "|WHITE_BANNER:1\n"
                + "P|" + SYNTH_BOB + "|15|1|15.0000000000|STANDARD|0|IRON_INGOT:6|IRON_INGOT:6|AVAILABLE|-|-\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n"
                + "P|" + QA_P3_WARP1 + "|25|1|25.0000000000|STANDARD|0|IRON_INGOT:6|IRON_INGOT:6|AVAILABLE|-|-\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n"
                + "P|" + QA_P3_WARP2 + "|10|1|10.0000000000|STANDARD|0|IRON_INGOT:4|IRON_INGOT:4|AVAILABLE|engineering|IRON_INGOT:4,TORCH:8\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n";
        Path p2aPath = normData.resolve("p2a-rewards.ledger");
        Files.write(p2aPath, DurableCanonicalStore.frameCanonicalBody(p2aBody));

        String regProps = String.join("\n",
                "schema=1",
                "global.paused=false",
                "region.old_signal_station.state=INVESTIGATING",
                "region.old_signal_station.operational=ACTIVE",
                "region.old_signal_station.transition=NONE"
        ) + "\n";
        Path regPath = normData.resolve("regions-v1.properties");
        Files.writeString(regPath, regProps, StandardCharsets.UTF_8);

        SeasonMigrationService svc = new SeasonMigrationService(
                normData, tsvPath, campPath, p2aPath, regPath, migrationId, seasonId);
        CompensationPolicy policy = new CompensationPolicy(
                "qa-fixture-policy-v1",
                Map.of("WHITE_BANNER", 1, "GOLDEN_CARROT", 8),
                Map.of("kill", 1, "place", 2, "visit", 4));
        svc.freeze(CrashPoint.NONE);
        String compSha = svc.settle(policy, CrashPoint.NONE);
        svc.commit(defaultSyntheticC1(seasonId), CrashPoint.NONE);
        svc.resume(true);

        return new BuiltFixture(
                normData, migrationId, seasonId,
                DurableCanonicalStore.sha256File(campPath),
                DurableCanonicalStore.sha256File(p2aPath),
                compSha);
    }

    /** Standalone CLI entry point for isolated QA preparation. */
    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            System.err.println("Usage: QaSeasonFixtureBuilder <serverRootDir> <port:25579> <emptyDataDir> <migrationId> <seasonId>");
            System.exit(2);
        }
        BuiltFixture built = buildIsolatedSyntheticResumed(
                Path.of(args[0]), Integer.parseInt(args[1]), Path.of(args[2]), args[3], args[4]);
        System.out.println("QA_SEASON_FIXTURE_OK season=" + built.seasonId()
                + " migration=" + built.migrationId()
                + " legacyCampaignSha256=" + built.legacyCampaignSha256());
    }
}
