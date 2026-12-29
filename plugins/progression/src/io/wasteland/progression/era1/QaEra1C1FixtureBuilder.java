package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.LegacyFormatReader;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonMigrationService;
import io.wasteland.progression.season.SeasonMigrationService.CompensationPolicy;
import io.wasteland.progression.season.SeasonMigrationService.CrashPoint;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Isolated QA-only fixture CLI that seeds a synthetic season with compiled & JSON-bound Era I C1
 * through the real SeasonMigrationService pipeline, and immediately performs cold readback verification.
 *
 * Security & safety invariants:
 * - Delegates directory/port/marker/symlink/non-empty validation to {@link QaSeasonFixtureBuilder#validateAndPrepareTargetDir}.
 * - Strictly CompileMode.TEST_ONLY_SYNTHETIC (NEVER activates PRODUCTION_CANDIDATE).
 * - Uses only synthetic UUIDs + QA_P3_Warp1 / QA_P3_Warp2 (ZERO real player data).
 * - Verifies cold readback of persisted SeasonLedger + decoded frozen C1 JSON before succeeding.
 */
public final class QaEra1C1FixtureBuilder {
    private QaEra1C1FixtureBuilder() {}

    public record BuiltEra1C1Fixture(
            Path dataDir,
            String migrationId,
            String seasonId,
            String c1RulesHash,
            String c1ContentHash,
            String c1CombinedBindingHash,
            String legacyCampaignSha256,
            String legacyP2aSha256,
            String compensationSha256) {}

    public static BuiltEra1C1Fixture buildIsolatedEra1C1(
            Path serverRootDir,
            int serverPort,
            Path dataDir,
            String migrationId,
            String seasonId) throws IOException {
        return buildIsolatedEra1C1(
                serverRootDir, serverPort, dataDir, migrationId, seasonId,
                "wasteland",
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0);
    }

    public static BuiltEra1C1Fixture buildIsolatedEra1C1(
            Path serverRootDir,
            int serverPort,
            Path dataDir,
            String migrationId,
            String seasonId,
            String qaWorldName,
            double npcX, double npcY, double npcZ,
            double fenceX, double fenceY, double fenceZ,
            double optX, double optY, double optZ) throws IOException {
        if (qaWorldName == null || !qaWorldName.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("QA_FIXTURE_REFUSED: invalid qaWorldName");
        }
        Path normData = QaSeasonFixtureBuilder.validateAndPrepareTargetDir(
                serverRootDir, serverPort, dataDir, migrationId, seasonId);

        Era1Manifest manifest = Era1Catalog.buildTestOnlySyntheticManifest(
                seasonId, Era1Catalog.DEFAULT_SCHEMA_VERSION,
                qaWorldName, qaWorldName,
                npcX, npcY, npcZ,
                fenceX, fenceY, fenceZ,
                optX, optY, optZ);
        CompiledEra1Bundle bundle = Era1Compiler.compile(manifest);
        if (!bundle.report().blockers().isEmpty()) {
            throw new IllegalStateException("TEST_ONLY Era1 manifest unexpectedly had blockers: " + bundle.report().blockers());
        }
        FrozenChapterRules c1 = bundle.frozenRulesFor(1);
        if (!c1.hasContentBinding()) {
            throw new IllegalStateException("compiled Era1 C1 missing frozen content binding");
        }

        // Write synthetic P2 legacy files (same synthetic schema as QaSeasonFixtureBuilder, zero real players)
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
                "contrib.c1_wood." + QaSeasonFixtureBuilder.SYNTH_ALICE + "=32",
                "contrib.c1_wood." + QaSeasonFixtureBuilder.SYNTH_BOB + "=8",
                "contrib.c1_wood." + QaSeasonFixtureBuilder.QA_P3_WARP1 + "=16",
                "contrib.c1_wood." + QaSeasonFixtureBuilder.QA_P3_WARP2 + "=8",
                "count.c1_visit=1",
                "contrib.c1_visit." + QaSeasonFixtureBuilder.SYNTH_ALICE + "=1",
                "receipt.c1." + QaSeasonFixtureBuilder.SYNTH_ALICE + "=DONE",
                "receipt.c1." + QaSeasonFixtureBuilder.SYNTH_BOB + "=AVAILABLE",
                "receipt.c1." + QaSeasonFixtureBuilder.QA_P3_WARP1 + "=AVAILABLE",
                "receipt.c1." + QaSeasonFixtureBuilder.QA_P3_WARP2 + "=DONE",
                "count.c2_bread=24",
                "contrib.c2_bread." + QaSeasonFixtureBuilder.SYNTH_BOB + "=12",
                "contrib.c2_bread." + QaSeasonFixtureBuilder.QA_P3_WARP1 + "=12",
                "count.c2_granary=2",
                "contrib.c2_granary." + QaSeasonFixtureBuilder.SYNTH_CAROL + "=2",
                "count.c3_kill=17",
                "contrib.c3_kill." + QaSeasonFixtureBuilder.SYNTH_ALICE + "=12",
                "contrib.c3_kill." + QaSeasonFixtureBuilder.QA_P3_WARP2 + "=5"
        ) + "\n";
        Path campPath = normData.resolve("campaign-v3.properties");
        Files.writeString(campPath, campProps, StandardCharsets.UTF_8);

        String dummyHash = "a".repeat(64);
        String b64Eng = Base64.getEncoder().encodeToString("Engineering".getBytes(StandardCharsets.UTF_8));
        String b64Eq = Base64.getEncoder().encodeToString("Equipment".getBytes(StandardCharsets.UTF_8));
        String b64Mem = Base64.getEncoder().encodeToString("Memorial".getBytes(StandardCharsets.UTF_8));
        String p2aBody = "P2A-RECEIPT-LEDGER|1\n"
                + "chapters|1\n"
                + "C|1|" + dummyHash + "|" + dummyHash + "|" + dummyHash + "|0|1|2\n"
                + "T|IRON_INGOT|10\n"
                + "P|" + QaSeasonFixtureBuilder.QA_P3_WARP1 + "|25|1|25.0000000000|STANDARD|0|IRON_INGOT:6|IRON_INGOT:6|AVAILABLE|-|-\n"
                + "O|STANDARD|engineering|" + b64Eng + "|TORCH:8\n"
                + "O|STANDARD|equipment|" + b64Eq + "|IRON_PICKAXE:1\n"
                + "O|STANDARD|memorial|" + b64Mem + "|WHITE_BANNER:1\n"
                + "P|" + QaSeasonFixtureBuilder.QA_P3_WARP2 + "|10|1|10.0000000000|STANDARD|0|IRON_INGOT:4|IRON_INGOT:4|AVAILABLE|engineering|IRON_INGOT:4,TORCH:8\n"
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
                "qa-era1-c1-policy-v1",
                Map.of("WHITE_BANNER", 1, "GOLDEN_CARROT", 8),
                Map.of("kill", 1, "place", 2, "visit", 4));
        svc.freeze(CrashPoint.NONE);
        String compSha = svc.settle(policy, CrashPoint.NONE);
        svc.commit(c1, CrashPoint.NONE);
        svc.resume(true);

        // Mandatory cold readback verification of frozen C1 JSON directly from persisted SeasonLedger
        try (SeasonLedger reopened = SeasonLedger.openExisting(svc.newSeasonPath(), seasonId)) {
            FrozenChapterContentSnapshot decoded = Era1JsonLoader.decodeFrozenChapterFromLedger(reopened, 1)
                    .orElseThrow(() -> new IllegalStateException("cold readback missing frozen C1 binding"));
            if (decoded.mode() != CompileMode.TEST_ONLY_SYNTHETIC) {
                throw new IllegalStateException("cold readback mode mismatch: " + decoded.mode());
            }
            if (!reopened.frozenContentBinding(1).orElseThrow().combinedBindingHash()
                    .equals(c1.contentBinding().combinedBindingHash())) {
                throw new IllegalStateException("cold readback combinedBindingHash mismatch");
            }
        }

        return new BuiltEra1C1Fixture(
                normData, migrationId, seasonId,
                c1.rulesHash(),
                c1.contentBinding().contentHash(),
                c1.contentBinding().combinedBindingHash(),
                DurableCanonicalStore.sha256File(campPath),
                DurableCanonicalStore.sha256File(p2aPath),
                compSha);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 && args.length != 15) {
            System.err.println("Usage: QaEra1C1FixtureBuilder <serverRootDir> <port:25579> <emptyDataDir> <migrationId> <seasonId> [qaWorld npcX npcY npcZ fenceX fenceY fenceZ optX optY optZ]");
            System.exit(2);
        }
        BuiltEra1C1Fixture built = args.length == 5
                ? buildIsolatedEra1C1(Path.of(args[0]), Integer.parseInt(args[1]), Path.of(args[2]), args[3], args[4])
                : buildIsolatedEra1C1(
                        Path.of(args[0]), Integer.parseInt(args[1]), Path.of(args[2]), args[3], args[4],
                        args[5],
                        Double.parseDouble(args[6]), Double.parseDouble(args[7]), Double.parseDouble(args[8]),
                        Double.parseDouble(args[9]), Double.parseDouble(args[10]), Double.parseDouble(args[11]),
                        Double.parseDouble(args[12]), Double.parseDouble(args[13]), Double.parseDouble(args[14]));
        System.out.println("QA_ERA1_C1_FIXTURE_OK season=" + built.seasonId()
                + " migration=" + built.migrationId()
                + " c1RulesHash=" + built.c1RulesHash()
                + " c1CombinedBindingHash=" + built.c1CombinedBindingHash());
    }
}
