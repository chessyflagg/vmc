package io.wasteland.progression.season;

import io.wasteland.progression.era2.Era2C5Catalog;
import io.wasteland.progression.era2.Era2C5Models;
import io.wasteland.progression.era2.Era2C5OpenGate;
import io.wasteland.progression.era2.Era2C5SiteFixture;
import io.wasteland.progression.era2.Era2C8Catalog;
import io.wasteland.progression.era2.Era2C8Models;
import io.wasteland.progression.era2.Era2C8OpenGate;
import io.wasteland.progression.era2.Era2C8SiteFixture;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * P3-109 single representative pure policy/wiring test (zero Bukkit runtime).
 *
 * <p>Verifies:
 *  - explicit production canonical compile mode for C5/C8 (QA compile remains TEST_ONLY_SYNTHETIC);
 *  - production C8 compile rejects synthetic QA fixture UUID while accepting a real UUID;
 *  - C5/C8 existing open gates accept the separate productionAuthorized proof flag while the
 *    historical 6-arg QA proof constructor still refuses without qa authorization (no QA widening);
 *  - SeasonActorPolicy production/QA identity separation remains intact.
 */
public final class SeasonProductionTaskRuntimePolicyTest {
    private static int assertions = 0;
    private static final String SEASON_ID = "season-policy-test";
    private static final UUID REAL_PLAYER = UUID.fromString("cb3b7f2d-b389-46a9-953b-4f9fd2e7b90e");

    private static void check(boolean cond, String msg) {
        assertions++;
        if (!cond) throw new AssertionError("ASSERTION FAILED: " + msg);
    }

    public static void main(String[] args) throws Exception {
        Path fullSeason = args.length > 0 ? Path.of(args[0]) : Path.of("reference", "full-season-candidate.json");
        Path c8Source = args.length > 1 ? Path.of(args[1]) : Path.of("C8-CANONICAL-SOURCE.json");
        check(Files.isRegularFile(fullSeason), "full-season candidate exists: " + fullSeason);
        check(Files.isRegularFile(c8Source), "C8 canonical source exists: " + c8Source);
        Path root = Files.createTempDirectory("p3-109-task-runtime-policy-");
        try {
            testPolicySeparation();
            var c5 = Era2C5Catalog.compileFromFullSeason(fullSeason, SEASON_ID,
                    new Era2C5SiteFixture("wasteland", "prod_c5_engineer", -53.0, 76.0, 34.0,
                            -53.0, 76.0, 34.0));
            var c5Production = Era2C5Catalog.compileProductionFromFullSeason(fullSeason, SEASON_ID,
                    new Era2C5SiteFixture("wasteland", "prod_c5_engineer", -53.0, 76.0, 34.0,
                            -53.0, 76.0, 34.0));
            check(Era2C5Models.MODE_TEST_ONLY_SYNTHETIC.equals(c5.content().mode()),
                    "QA C5 compile remains TEST_ONLY_SYNTHETIC");
            check(Era2C5Models.MODE_PRODUCTION_CANONICAL.equals(c5Production.content().mode()),
                    "production C5 compile emits PRODUCTION_CANONICAL");
            check(Era2C5Catalog.decodeFrozenRules(c5Production.frozenRules()).mode()
                            .equals(Era2C5Models.MODE_PRODUCTION_CANONICAL),
                    "production C5 frozen rules decode strictly");

            Era2C8SiteFixture realFixture = new Era2C8SiteFixture(
                    "wasteland", true, "prod_terminal_npc", REAL_PLAYER,
                    Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                    Era2C8Models.TERMINAL_X, Era2C8Models.TERMINAL_Y, Era2C8Models.TERMINAL_Z,
                    Era2C8Models.ROUTE_CHECKPOINTS, Era2C8Models.ROUTE_VOYAGE_BOUNDS,
                    Era2C8Models.GENERATOR_X, Era2C8Models.GENERATOR_Y, Era2C8Models.GENERATOR_Z);
            var c8 = Era2C8Catalog.compile(c8Source, fullSeason, SEASON_ID, realFixture);
            var c8Production = Era2C8Catalog.compileProduction(c8Source, fullSeason, SEASON_ID, realFixture);
            check(Era2C8Models.MODE_TEST_ONLY_SYNTHETIC.equals(c8.content().mode()),
                    "QA C8 compile remains TEST_ONLY_SYNTHETIC");
            check(Era2C8Models.MODE_PRODUCTION_CANONICAL.equals(c8Production.content().mode()),
                    "production C8 compile emits PRODUCTION_CANONICAL");
            boolean rejectedSynthetic = false;
            try {
                Era2C8SiteFixture syntheticFixture = new Era2C8SiteFixture(
                        "wasteland", true, "prod_terminal_npc", QaSeasonFixtureBuilder.QA_P3_WARP1,
                        Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                        Era2C8Models.TERMINAL_X, Era2C8Models.TERMINAL_Y, Era2C8Models.TERMINAL_Z,
                        Era2C8Models.ROUTE_CHECKPOINTS, Era2C8Models.ROUTE_VOYAGE_BOUNDS,
                        Era2C8Models.GENERATOR_X, Era2C8Models.GENERATOR_Y, Era2C8Models.GENERATOR_Z);
                Era2C8Catalog.compileProduction(c8Source, fullSeason, SEASON_ID, syntheticFixture);
            } catch (RuntimeException expected) {
                rejectedSynthetic = true;
            }
            check(rejectedSynthetic, "production C8 compile rejects synthetic QA terminal UUID");

            testOpenGateProductionFlag(root, c5Production.frozenRules(), c8Production.frozenRules());
            System.out.println("P3_109_PRODUCTION_TASK_RUNTIME_POLICY_TESTS_OK assertions=" + assertions);
        } finally {
            deleteRecursive(root);
        }
    }

    private static void testPolicySeparation() {
        SeasonActorPolicy prod = SeasonActorPolicy.productionRealPlayers();
        SeasonActorPolicy qa = SeasonActorPolicy.qaOnly();
        check(prod.allowsPlayerAction(REAL_PLAYER, false), "production policy allows real non-OP UUID");
        check(!prod.allowsPlayerAction(REAL_PLAYER, true), "production policy rejects OP");
        check(!prod.allowsPlayerAction(QaSeasonFixtureBuilder.QA_P3_WARP1, false),
                "production policy rejects QA fixture identity");
        check(!qa.allowsPlayerAction(REAL_PLAYER, false), "QA policy still refuses real UUID (no widening)");
        check(qa.allowsPlayerAction(QaSeasonFixtureBuilder.QA_P3_WARP1, false)
                        && qa.allowsPlayerAction(QaSeasonFixtureBuilder.QA_P3_WARP2, false),
                "QA policy still exact historical whitelist");
    }

    private static FrozenChapterRules simpleRule(String seasonId) {
        return FrozenChapterRules.freeze(seasonId, 1, 1, 0, List.of(),
                List.of(new GoalSpec("c1_g1", 1, true, "visit", 1, 100)), Map.of("IRON_INGOT", 8));
    }

    private static void testOpenGateProductionFlag(Path root, FrozenChapterRules c5Rules, FrozenChapterRules c8Rules)
            throws Exception {
        Path file = root.resolve("policy-ledger");
        try (SeasonLedger created = SeasonLedger.createNew(file, SEASON_ID, simpleRule(SEASON_ID))) {
            // created
        }
        try (SeasonLedger ledger = SeasonLedger.openExisting(file, SEASON_ID, SeasonActorPolicy.productionRealPlayers())) {
            var noAuthQaProof = new Era2C5OpenGate.OpenProof(true, false, true, 1, 1, "test", false);
            check("C5_NOT_AUTHORIZED".equals(Era2C5OpenGate.evaluate(ledger, c5Rules, noAuthQaProof).code()),
                    "C5 gate still requires QA or production authorization");
            var prodProof = new Era2C5OpenGate.OpenProof(true, false, true, 1, 1, "test", true);
            var prodDecision = Era2C5OpenGate.evaluate(ledger, c5Rules, prodProof);
            check(!"C5_NOT_AUTHORIZED".equals(prodDecision.code()) && "ERA_NOT_CONFIRMED".equals(prodDecision.code()),
                    "C5 gate accepts explicit production authorization and then enforces real ledger preconditions");
            var legacyQaProof = new Era2C5OpenGate.OpenProof(true, true, true, 1, 1, "test");
            check("ERA_NOT_CONFIRMED".equals(Era2C5OpenGate.evaluate(ledger, c5Rules, legacyQaProof).code()),
                    "historical 6-arg QA proof constructor still behaves unchanged");

            var c8NoAuth = new Era2C8OpenGate.OpenProof(true, false, true, 1, 1, "test", false);
            check("C8_NOT_AUTHORIZED".equals(Era2C8OpenGate.evaluate(ledger, c8Rules, c8NoAuth).code()),
                    "C8 gate still refuses without QA/production authorization");
            var c8Prod = new Era2C8OpenGate.OpenProof(true, false, true, 1, 1, "test", true);
            check("ERA_NOT_CONFIRMED".equals(Era2C8OpenGate.evaluate(ledger, c8Rules, c8Prod).code()),
                    "C8 gate accepts separate production authorization (then enforces ledger era)");
        }
    }

    private static void deleteRecursive(Path p) throws IOException {
        if (!Files.exists(p)) return;
        try (var stream = Files.walk(p)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) {}
            });
        }
    }
}
