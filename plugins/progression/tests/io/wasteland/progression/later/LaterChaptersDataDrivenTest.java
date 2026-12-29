package io.wasteland.progression.later;

import io.wasteland.progression.era1.Era1Catalog;
import io.wasteland.progression.era1.Era1Compiler;
import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.era1.Era1Models.CompiledEra1Bundle;
import io.wasteland.progression.era1.Era1Models.Era1Manifest;
import io.wasteland.progression.era2.Era2C5Catalog;
import io.wasteland.progression.era2.Era2C5OpenGate;
import io.wasteland.progression.era2.Era2C5Models.CompiledC5;
import io.wasteland.progression.era2.Era2C5SiteFixture;
import io.wasteland.progression.era2.Era2C6Catalog;
import io.wasteland.progression.era2.Era2C6OpenGate;
import io.wasteland.progression.era2.Era2C6Evidence;
import io.wasteland.progression.era2.Era2C6Evidence.FacilityComponent;
import io.wasteland.progression.era2.Era2C6Evidence.FacilitySnapshot;
import io.wasteland.progression.era2.Era2C6Models.CompiledC6;
import io.wasteland.progression.era2.Era2C6SiteFixture;
import io.wasteland.progression.era2.Era2C7Catalog;
import io.wasteland.progression.era2.Era2C7OpenGate;
import io.wasteland.progression.era2.Era2C7Evidence;
import io.wasteland.progression.era2.Era2C7Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C7Evidence.KillOrigin;
import io.wasteland.progression.era2.Era2C7Evidence.MedicalUse;
import io.wasteland.progression.era2.Era2C7Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C7Evidence.SiteVisit;
import io.wasteland.progression.era2.Era2C7Models.CompiledC7;
import io.wasteland.progression.era2.Era2C7SiteFixture;
import io.wasteland.progression.era2.Era2C8Catalog;
import io.wasteland.progression.era2.Era2C8OpenGate;
import io.wasteland.progression.era2.Era2C8Models;
import io.wasteland.progression.era2.Era2C8Models.CompiledC8;
import io.wasteland.progression.Era2C8RouteBridge;
import io.wasteland.progression.Era2C8RouteBridge.CheckpointInput;
import io.wasteland.progression.Era2C8RouteBridge.RouteSample;
import io.wasteland.progression.era2.Era2C8SiteFixture;
import io.wasteland.progression.era3.Era3C9Evidence.MachineFinishSnapshot;
import io.wasteland.progression.era3.Era3C9Evidence.TeamFacilityRegistration;
import io.wasteland.progression.era3.Era3C9RecipePolicy;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.later.LaterChapterEngine.DefenseOutcome;
import io.wasteland.progression.later.LaterChapterEngine.LaterResult;
import io.wasteland.progression.later.LaterChapterEngine.MedicalReservation;
import io.wasteland.progression.later.LaterChapterModels.CompiledLater;
import io.wasteland.progression.later.LaterChapterModels.LaterGoal;
import io.wasteland.progression.later.LaterChapterModels.LaterRouteGeometry;
import io.wasteland.progression.later.LaterChapterModels.LaterSite;
import io.wasteland.progression.later.LaterEvidence.EliteContributionAuthority;
import io.wasteland.progression.later.LaterEvidence.EliteContributionReceipt;
import io.wasteland.progression.later.LaterEvidence.EliteMobEvidence;
import io.wasteland.progression.later.LaterEvidence.EnergyGridLoadProof;
import io.wasteland.progression.later.LaterEvidence.NetworkIoBatchProof;
import io.wasteland.progression.later.LaterEvidence.NodeSample;
import io.wasteland.progression.later.LaterOpenGate.OpenProof;
import io.wasteland.progression.later.LaterSiteFixture.Binding;
import io.wasteland.progression.season.QaSeasonFixtureBuilder;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * One data-driven JVM test for C9-C16: iterate all eight chapters (compile/signature/frozen binding,
 * gate open/replay/tamper negatives, stage windows), and exercise representative common operations once
 * per mechanism instead of repeating per-chapter native suites. Test is supplied for ROOT to execute;
 * it was not compiled/run by the task author.
 *
 * Usage: LaterChaptersDataDrivenTest <packetsDir> <reference/full-season-candidate.json> <tmpDir>
 */
public final class LaterChaptersDataDrivenTest {
    private static int checks = 0;

    static final UUID QA1 = QaSeasonFixtureBuilder.QA_P3_WARP1;
    static final UUID QA2 = QaSeasonFixtureBuilder.QA_P3_WARP2;
    static final String SEASON_ID = "TEST_ONLY_later_engine";
    static final String WORLD = "wasteland";

    static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void expectThrows(Runnable r, String msg) {
        checks++;
        try {
            r.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError("FAIL: expected rejection: " + msg);
    }

    private static void expectCode(LaterResult r, String code, String msg) {
        check(!r.credited() && code.equals(r.code()), msg + " expected code " + code + " got " + r.code());
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException(
                    "usage: LaterChaptersDataDrivenTest <packetsDir> <reference/full-season-candidate.json> <tmpDir>");
        }
        Path packets = Path.of(args[0]);
        Path fullSeason = Path.of(args[1]);
        Path tmp = Path.of(args[2]);
        Files.createDirectories(tmp);

        check(LaterOperationStatus.byKind().keySet().equals(Set.copyOf(LaterChapterModels.LATER_OPERATION_KINDS)),
                "operation status covers every later operationKind");

        SeasonLedger ledger = openC1ToC8(tmp.resolve("later-ledger.dat"), packets, fullSeason);
        try {
            InMemoryDifficulty difficulty = new InMemoryDifficulty(1);
            SeasonEraTransitionAdapter adapter = new SeasonEraTransitionAdapter(ledger, difficulty);
            advance(adapter, ledger, 1, 2); // C8 completed -> real adapter confirms era 2 / difficulty 2
            check(ledger.currentEra() == 2 && ledger.eraAdvancedBy(1).isPresent(), "era 1->2 confirmed via adapter");

            for (int chapterId = 9; chapterId <= 16; chapterId++) {
                int era = LaterChapterModels.eraOf(chapterId);
                if (chapterId == 13) {
                    CompiledLater c13 = compile(packets, fullSeason, chapterId);
                    LaterOpenGate.Decision early = LaterOpenGate.evaluate(ledger, c13.frozenRules(), proof(3));
                    check(!early.allowed() && "ERA_NOT_CONFIRMED".equals(early.code()),
                            "C13 must refuse before real era 2->3 advance: " + early.code());
                    advance(adapter, ledger, 2, 3); // real adapter confirms era 3 / difficulty 3
                    check(ledger.currentEra() == 3 && ledger.eraAdvancedBy(2).isPresent(), "era 2->3 confirmed via adapter");
                }
                CompiledLater compiled = compile(packets, fullSeason, chapterId);
                verifyCatalog(chapterId, compiled);

                // Gate negatives before opening.
                LaterGoal gateProbe = compiled.content().goals().get(0);
                check(!gateProbe.goalId().isEmpty(), "chapter has goals");
                check("QA_NOT_AUTHORIZED".equals(LaterOpenGate.evaluate(
                        ledger, compiled.frozenRules(), new OpenProof(true, false, true, era, era, "x")).code()),
                        "C" + chapterId + " gate requires QA authorization");
                check("NATIVE_DIFFICULTY_UNVERIFIED".equals(LaterOpenGate.evaluate(
                        ledger, compiled.frozenRules(), new OpenProof(true, true, true, era + 1, era + 1, "x")).code()),
                        "C" + chapterId + " gate requires matching native difficulty proof");

                LaterOpenGate.Decision opened = LaterOpenGate.tryOpen(ledger, compiled.frozenRules(), proof(era));
                check(opened.allowed() && opened.opened() && "OPENED".equals(opened.code()),
                        "C" + chapterId + " opens: " + opened.code() + " " + opened.message());
                check(ledger.isChapterOpen(chapterId) && !ledger.isChapterCompleted(chapterId),
                        "C" + chapterId + " open zero progress");
                check(ledger.frozenRules(chapterId).orElseThrow().sharedPool().isEmpty(),
                        "C" + chapterId + " active reward pool stays empty");
                if (chapterId < 16) {
                    check(!ledger.isChapterOpen(chapterId + 1) && ledger.frozenRules(chapterId + 1).isEmpty(),
                            "C" + chapterId + " does not auto-open C" + (chapterId + 1));
                }
                LaterOpenGate.Decision replay = LaterOpenGate.tryOpen(ledger, compiled.frozenRules(), proof(era));
                check(!replay.allowed() && "ALREADY_OPEN".equals(replay.code()),
                        "C" + chapterId + " replay rejected: " + replay.code());

                LaterSiteFixture fx = fixtureFor(chapterId);
                LaterChapterEngine engine = new LaterChapterEngine(ledger, chapterId, TerritoryPolicy.NO_LANDCLAIM,
                        recipePolicy(), chapterId == 12 || chapterId == 14);

                switch (chapterId) {
                    case 9 -> probeC9(ledger, compiled, fx, engine, proof(era));
                    case 10 -> probeC10(ledger, compiled, fx, engine, proof(era));
                    case 11 -> probeC11(ledger, compiled, fx, engine, proof(era));
                    case 12 -> probeC12(ledger, compiled, fx, engine, proof(era));
                    case 13 -> probeC13(ledger, compiled, fx, engine, proof(era));
                    case 14 -> probeC14(ledger, compiled, fx, engine, proof(era));
                    case 15 -> probeC15(ledger, compiled, fx, engine, proof(era));
                    case 16 -> probeC16(ledger, compiled, fx, engine, proof(era));
                    default -> { }
                }

                completeMandatoryThroughStage(ledger, chapterId, Integer.MAX_VALUE);
                check(ledger.isChapterCompleted(chapterId), "C" + chapterId + " completes in synthetic ledger");
                check(ledger.frozenRules(chapterId).orElseThrow().sharedPool().isEmpty(),
                        "C" + chapterId + " still grants no reward pool");
            }
            check(ledger.trackedChapters().size() == 16 && ledger.isChapterCompleted(16),
                    "all 16 chapters tracked/completed; no reward claims were executed by this layer");
        } finally {
            ledger.close();
        }
        System.out.println("LATER_CHAPTERS_DATA_DRIVEN_TEST_PASS checks=" + checks);
    }

    // ------------------------------------------------------------------ data-driven catalog/gate checks

    static CompiledLater compile(Path packets, Path fullSeason, int chapterId) {
        Path source = packets.resolve("C" + chapterId + "-CANONICAL-SOURCE.json");
        return LaterCatalog.compile(chapterId, source, fullSeason, SEASON_ID, fixtureFor(chapterId));
    }

    private static void verifyCatalog(int chapterId, CompiledLater c) {
        String expected = LaterChapterModels.EXPECTED_SIGNATURES.get(chapterId);
        check(expected.equals(c.sourceCanonicalSignature()), "C" + chapterId + " pinned canonical signature");
        check(c.frozenRules().chapterId() == chapterId && c.frozenRules().era() == LaterChapterModels.eraOf(chapterId),
                "C" + chapterId + " frozen rules chapter/era");
        check(c.frozenRules().prerequisites().equals(List.of(chapterId - 1)), "C" + chapterId + " prerequisite");
        check(c.frozenRules().sharedPool().isEmpty(), "C" + chapterId + " active sharedPool empty");
        check(c.content().sourceRewardDefinition().containsKey("guaranteedMementoId")
                && c.content().sourceRewardDefinition().containsKey("sharedPool"),
                "C" + chapterId + " reward definition archived read-only");
        check(c.frozenRules().contentBindingOpt().isPresent(), "C" + chapterId + " content binding present");
        LaterChapterModels.LaterContent decoded = LaterCatalog.decodeFrozenRules(c.frozenRules());
        check(decoded.chapterId() == chapterId && decoded.sites().size() == c.content().sites().size(),
                "C" + chapterId + " strict decode roundtrip");
        String tampered = c.canonicalJson().replace("\"worldName\":\"wasteland\"", "\"worldName\":\"nether\"");
        check(!tampered.equals(c.canonicalJson()), "tamper target present");
        FrozenChapterRules bad = c.frozenRules().withContentBindingUtf8(
                c.frozenRules().contentBindingOpt().orElseThrow().manifestVersion(),
                LaterChapterModels.FORMAT_VERSION, tampered);
        expectThrows(() -> LaterCatalog.decodeFrozenRules(bad), "C" + chapterId + " tampered frozen content rejected");
        for (LaterGoal g : c.content().goals()) {
            check(g.toGoalSpec().target() == g.target(), "C" + chapterId + " goal spec target preserved");
        }
    }

    // ------------------------------------------------------------------ representative probes

    private static void probeC9(SeasonLedger ledger, CompiledLater c, LaterSiteFixture fx,
                                LaterChapterEngine engine, OpenProof proof) {
        LaterSite hub = c.content().sites().get("candidate_w1_west_hub");
        // Early stage window: stage-2 deliver is not open during stage 1.
        expectCode(engine.onDonate(QA1, "c9_deliver_iron_ingot", 1, new FakeInventory(Map.of("IRON_INGOT", 10), true), proof),
                "STAGE_NOT_OPEN", "C9 early deliver blocked by stage window");

        NpcInteraction goodNpc = npc(c, fx, "TBD_FIELD_SURVEY_ENGINEER_NPC", 0.5);
        NpcInteraction badUuid = new NpcInteraction(goodNpc.registeredInNpcManager(), goodNpc.npcName(),
                goodNpc.npcId(), UUID.randomUUID(), goodNpc.npcRole(), goodNpc.worldName(),
                goodNpc.npcX(), goodNpc.npcY(), goodNpc.npcZ(),
                goodNpc.playerX(), goodNpc.playerY(), goodNpc.playerZ());
        expectCode(engine.onNpcInteract(QA1, "c9_npc_brief", badUuid, proof), "UNLINKED_NPC_UUID", "C9 wrong NPC UUID");
        check(engine.onNpcInteract(QA1, "c9_npc_brief", goodNpc, proof).credited(), "C9 NPC brief credited");
        expectCode(engine.onNpcInteract(QA1, "c9_npc_brief", goodNpc, proof), "ALREADY_CREDITED", "C9 NPC replay");

        int hx = (int) Math.floor(hub.x());
        int hy = (int) Math.floor(hub.y());
        int hz = (int) Math.floor(hub.z());
        List<FacilityComponent> wrongNet = List.of(
                new FacilityComponent("ENERGY_REGULATOR", hx, hy, hz, "net-a"),
                new FacilityComponent("ELECTRIC_DUST_WASHER", hx + 1, hy, hz, "net-b"),
                new FacilityComponent("ELECTRIC_INGOT_FACTORY", hx + 2, hy, hz, "net-a"));
        expectCode(engine.onVerifyFacility(QA1, "c9_verify_industrial_line",
                        new FacilitySnapshot(WORLD, "candidate_w1_west_hub", FacilityScope.publicZone("candidate_w1_west_hub"), wrongNet), proof),
                "NETWORK_MISMATCH", "C9 facility network mismatch");
        List<FacilityComponent> goodLine = List.of(
                new FacilityComponent("ENERGY_REGULATOR", hx, hy, hz, "net-a"),
                new FacilityComponent("ELECTRIC_DUST_WASHER", hx + 1, hy, hz, "net-a"),
                new FacilityComponent("ELECTRIC_INGOT_FACTORY", hx + 2, hy, hz, "net-a"));
        check(engine.onVerifyFacility(QA1, "c9_verify_industrial_line",
                new FacilitySnapshot(WORLD, "candidate_w1_west_hub", FacilityScope.publicZone("candidate_w1_west_hub"), goodLine), proof).credited(),
                "C9 facility verify credited");
        check(ledger.currentActiveStage(9) == 2, "C9 stage 2 becomes active");

        expectCode(engine.onDonate(QA1, "c9_deliver_iron_ingot", 0, new FakeInventory(Map.of("IRON_INGOT", 10), true), proof),
                "INVALID_AMOUNT", "C9 invalid donate amount");
        expectCode(engine.onDonate(QA1, "c9_deliver_iron_ingot", 3, new FakeInventory(Map.of("IRON_INGOT", 10), false), proof),
                "DEBIT_ABORTED", "C9 aborted debit leaves no credit");
        LaterResult donated = engine.onDonate(QA1, "c9_deliver_iron_ingot", 5,
                new FakeInventory(Map.of("IRON_INGOT", 10), true), proof);
        check(donated.credited() && ledger.goalCount(9, "c9_deliver_iron_ingot") == 5, "C9 two-phase donate credited");

        completeMandatoryThroughStage(ledger, 9, 2);
        check(ledger.currentActiveStage(9) == 3, "C9 stage 3 active for team production");

        MachineFinishSnapshot snap = new MachineFinishSnapshot(WORLD, hx, hy, hz, "ELECTRIC_DUST_WASHER",
                LaterChapterModels.EVENT_SOURCE_ASYNC_MACHINE, "tok-c9-1", 1_000L,
                List.of(new io.wasteland.progression.era2.Era2C5Models.RecipeItem("IRON_ORE", 1)),
                List.of(new io.wasteland.progression.era2.Era2C5Models.RecipeItem("IRON_DUST", 1)));
        int before = ledger.goalCount(9, "c9_team_washer_order");
        check(engine.enqueueAsyncMachineSnapshot(snap), "C9 async snapshot enqueued");
        check(ledger.goalCount(9, "c9_team_washer_order") == before, "async queue alone never credits");
        List<LaterResult> queued = engine.processPendingTeamOrders(Map.of(), proof);
        check(queued.size() == 1 && "TEAM_OWNERSHIP_UNVERIFIED".equals(queued.get(0).code()),
                "C9 team order without registration blocked");
        check(ledger.goalCount(9, "c9_team_washer_order") == before, "unregistered queued snapshot still never credits");
        TeamFacilityRegistration reg = new TeamFacilityRegistration(WORLD, hx, hy, hz, "ELECTRIC_DUST_WASHER",
                "team-c9", QA1, Set.of(QA1), FacilityScope.publicZone("candidate_w1_west_hub"));
        check(engine.onTeamProductionSnapshot(snap, reg, proof).credited(), "C9 real team production credited");
        expectCode(engine.onTeamProductionSnapshot(snap, reg, proof), "DUPLICATE_OPERATION",
                "C9 replayed async token blocked");
        MachineFinishSnapshot badRecipe = new MachineFinishSnapshot(WORLD, hx, hy, hz, "ELECTRIC_DUST_WASHER",
                LaterChapterModels.EVENT_SOURCE_ASYNC_MACHINE, "tok-c9-3", 1_002L,
                List.of(new io.wasteland.progression.era2.Era2C5Models.RecipeItem("DIRT", 1)),
                List.of(new io.wasteland.progression.era2.Era2C5Models.RecipeItem("IRON_DUST", 1)));
        expectCode(engine.onTeamProductionSnapshot(badRecipe, reg, proof), "RECIPE_MISMATCH", "C9 wrong recipe");
    }

    private static void probeC10(SeasonLedger ledger, CompiledLater c, LaterSiteFixture fx,
                                 LaterChapterEngine engine, OpenProof proof) {
        LaterSite hub = c.content().sites().get("TBD_FIELD_SURVEY_C10_NETWORK_HUB");
        expectCode(engine.onVisitSite(QA1, "c10_inspect_network_hub",
                        new SiteVisit(WORLD, hub.x() + 1, hub.y(), hub.z(), true, false, true, true, 1_000L), proof),
                "COORD_COUPON_SHORTCUT", "C10 visit coupon shortcut rejected");
        check(engine.onVisitSite(QA1, "c10_inspect_network_hub",
                new SiteVisit(WORLD, hub.x() + 1, hub.y(), hub.z(), false, false, true, true, 1_000L), proof).credited(),
                "C10 field node visit credited");
        completeMandatoryThroughStage(ledger, 10, 2);
        int hx = (int) Math.floor(hub.x());
        int hy = (int) Math.floor(hub.y());
        int hz = (int) Math.floor(hub.z());
        List<FacilityComponent> links = List.of(
                new FacilityComponent("CHEST", hx, hy, hz, "topo-c10"),
                new FacilityComponent("CHEST", hx + 1, hy, hz, "topo-c10"),
                new FacilityComponent("HOPPER", hx + 2, hy, hz, "topo-c10"),
                new FacilityComponent("HOPPER", hx + 3, hy, hz, "topo-c10"),
                new FacilityComponent("ENERGY_REGULATOR", hx + 4, hy, hz, "topo-c10"));
        check(engine.onVerifyFacility(QA1, "c10_verify_auto_network_links",
                new FacilitySnapshot(WORLD, "TBD_FIELD_SURVEY_C10_NETWORK_HUB",
                        FacilityScope.publicZone("TBD_FIELD_SURVEY_C10_NETWORK_HUB"), links), proof).credited(),
                "C10 mixed facility topology group verified");
        int before = ledger.goalCount(10, "c10_auto_craft_batch_proof");
        NetworkIoBatchProof pending = new NetworkIoBatchProof("net-c10-1", "c10_auto_craft_batch_proof", WORLD,
                "TBD_FIELD_SURVEY_C10_NETWORK_HUB", "UNVERIFIED", 1_000L,
                List.of(new io.wasteland.progression.era2.Era2C5Models.RecipeItem("IRON_INGOT", 1)),
                List.of(new io.wasteland.progression.era2.Era2C5Models.RecipeItem("HOPPER", 1)));
        expectCode(engine.onNetworkIoBatchProof(QA1, "c10_auto_craft_batch_proof", pending, proof),
                "NATIVE_ADAPTER_PENDING", "C10 pending network IO adapter blocked");
        check(ledger.goalCount(10, "c10_auto_craft_batch_proof") == before, "C10 pending proof never credits");
    }

    private static void probeC11(SeasonLedger ledger, CompiledLater c, LaterSiteFixture fx,
                                 LaterChapterEngine engine, OpenProof proof) {
        completeMandatoryThroughStage(ledger, 11, 1);
        LaterSite nodes = c.content().sites().get("TBD_FIELD_SURVEY_FROZEN_MINE_NODES");
        expectCode(engine.onNodeSample(QA1, "c11_collect_node_samples",
                        new NodeSample(WORLD, "TBD_FIELD_SURVEY_FROZEN_MINE_NODES", "n1",
                                nodes.x() + 1, nodes.y(), nodes.z(), true, false, true, true, true, 1_000L), proof),
                "COORD_COUPON_SHORTCUT", "C11 node coupon shortcut rejected");
        check(engine.onNodeSample(QA1, "c11_collect_node_samples",
                new NodeSample(WORLD, "TBD_FIELD_SURVEY_FROZEN_MINE_NODES", "n1",
                        nodes.x() + 1, nodes.y(), nodes.z(), false, false, true, true, true, 1_000L), proof).credited(),
                "C11 node sample credited");
        expectCode(engine.onNodeSample(QA1, "c11_collect_node_samples",
                        new NodeSample(WORLD, "TBD_FIELD_SURVEY_FROZEN_MINE_NODES", "n1",
                                nodes.x() + 1, nodes.y(), nodes.z(), false, false, true, true, true, 1_001L), proof),
                "ALREADY_CREDITED", "C11 duplicate node sample blocked");
        check(engine.onNodeSample(QA1, "c11_collect_node_samples",
                new NodeSample(WORLD, "TBD_FIELD_SURVEY_FROZEN_MINE_NODES", "n2",
                        nodes.x() - 1, nodes.y(), nodes.z(), false, false, true, true, true, 1_002L), proof).credited(),
                "C11 second node sample credited");
        completeMandatoryThroughStage(ledger, 11, 2);

        LaterSite mine = c.content().sites().get("TBD_FIELD_SURVEY_FROZEN_MINE_SITE");
        List<EliteMobEvidence> mobs = List.of(
                new EliteMobEvidence(new UUID(0L, 1101L), "FROST", true),
                new EliteMobEvidence(new UUID(0L, 1102L), "MINER", true));
        EliteContributionReceipt elite = new EliteContributionReceipt(UUID.randomUUID(),
                "c11_frost_elite_encounter", "TBD_FIELD_SURVEY_FROZEN_MINE_SITE", WORLD,
                "io.wasteland.progression.api.RegionSpawnBudget", "lease-c11", "wastelandprogression:event_mob",
                mobs, Set.of(QA1, QA2), Map.of(QA1, 30, QA2, 10), 1_000L, 2_000L);
        expectCode(engine.onEliteEvent("c11_frost_elite_encounter", elite, null, proof),
                "ELITE_NATIVE_ADAPTER_PENDING", "C11 elite blocked without authority");
        EliteContributionAuthority authority = (receipt, expectedGoal, expectedRef, expectedWorld) ->
                WORLD.equals(expectedWorld)
                        && "c11_frost_elite_encounter".equals(expectedGoal)
                        && "TBD_FIELD_SURVEY_FROZEN_MINE_SITE".equals(expectedRef)
                        && mine.refId().equals(receipt.siteId());
        EliteContributionReceipt badVariant = new EliteContributionReceipt(UUID.randomUUID(),
                "c11_frost_elite_encounter", "TBD_FIELD_SURVEY_FROZEN_MINE_SITE", WORLD,
                "io.wasteland.progression.api.RegionSpawnBudget", "lease-c11", "wastelandprogression:event_mob",
                List.of(new EliteMobEvidence(new UUID(0L, 1199L), "TANK", true)),
                Set.of(QA1), Map.of(QA1, 10), 1_000L, 2_000L);
        expectCode(engine.onEliteEvent("c11_frost_elite_encounter", badVariant, authority, proof),
                "INVALID_ELITE_RECEIPT", "C11 elite variant outside pool rejected");
        check(engine.onEliteEvent("c11_frost_elite_encounter", elite, authority, proof).credited(),
                "C11 elite shared target=1 credited with typed authority");
        Map<UUID, Integer> eliteWeights = ledger.sharedGoalWeights(11, "c11_frost_elite_encounter");
        check(eliteWeights.size() == 2 && eliteWeights.getOrDefault(QA1, 0) == 30
                        && eliteWeights.getOrDefault(QA2, 0) == 10,
                "C11 elite keeps both real participants effective-damage weights");
        CombatKill kill = new CombatKill("kill-c11-1", WORLD, "ZOMBIE", "FROST", "ENTITY_ATTACK",
                1_000L, 6_000, KillOrigin.NATURAL, true, false, 1_000L);
        check(engine.onValidCombatKill(QA1, "c11_opt_frost_sample_kill", kill, proof).credited(),
                "C11 optional variant kill credited");
    }

    private static void probeC12(SeasonLedger ledger, CompiledLater c, LaterSiteFixture fx,
                                 LaterChapterEngine engine, OpenProof proof) {
        completeMandatoryThroughStage(ledger, 12, 1);
        check(ledger.currentActiveStage(12) == 2, "C12 stage 2 active");
        UUID vessel = UUID.fromString("00000000-0000-4000-8000-000000000201");
        RouteSample start = new RouteSample(QA1, "qa1", WORLD, 300.0, 62.0, 300.0,
                true, true, false, vessel, true, 1_000_000L);
        RouteSample finish = new RouteSample(QA1, "qa1", WORLD, 320.0, 62.0, 300.0,
                true, true, false, vessel, true, 1_003_000L);
        expectCode(engine.onRouteSample(QA1, "c12_boat_route_fleet_leg", start, true, proof),
                "COORD_COUPON_SHORTCUT", "C12 route coupon rejected");
        LaterResult started = engine.onRouteSample(QA1, "c12_boat_route_fleet_leg", start, false, proof);
        check(!started.credited() && "ROUTE_IN_PROGRESS".equals(started.code()), "C12 route starts");
        check(engine.onRouteSample(QA1, "c12_boat_route_fleet_leg", finish, false, proof).credited(),
                "C12 boat route completed and credited");
        RouteSample voyageStart = new RouteSample(QA1, "qa1", WORLD, 330.0, 62.0, 300.0,
                true, true, false, vessel, true, 2_000_000L);
        RouteSample voyageNext = new RouteSample(QA1, "qa1", WORLD, 350.0, 62.0, 300.0,
                true, true, false, vessel, true, 2_001_000L);
        LaterResult vStarted = engine.onRouteSample(QA1, "c12_voyage_patrol", voyageStart, false, proof);
        check(!vStarted.credited() && "VOYAGE_IN_PROGRESS".equals(vStarted.code()), "C12 voyage starts");
        check(engine.onRouteSample(QA1, "c12_voyage_patrol", voyageNext, false, proof).credited(),
                "C12 voyage distinct chunk credited");
        completeMandatoryThroughStage(ledger, 12, 2);
        check(ledger.currentActiveStage(12) == 3, "C12 stage 3 active");

        LaterChapterEngine medDisabled = new LaterChapterEngine(ledger, 12, TerritoryPolicy.NO_LANDCLAIM,
                recipePolicy(), false);
        MedicalUse before = new MedicalUse("bandage", 2, true, 100L, true, false);
        MedicalUse after = new MedicalUse("bandage", 1, true, 100L, true, false);
        MedicalReservation blocked = medDisabled.beginMedicalUse(QA1, "c12_frontline_rescue_group",
                "evt-c12-med-0", before, WORLD, proof);
        check(!blocked.reserved() && LaterChapterEngine.CODE_MEDICAL_NATIVE_BLOCKED.equals(blocked.denial().code()),
                "C12 medical lane blocked when native operator disabled");
        MedicalReservation reserved = engine.beginMedicalUse(QA1, "c12_frontline_rescue_group",
                "evt-c12-med-1", before, WORLD, proof);
        check(reserved.reserved(), "C12 medical use reserved");
        int beforeMed = ledger.goalCount(12, "c12_frontline_rescue_group");
        LaterResult completedMed = engine.completeMedicalUse(reserved.txId(), after, proof);
        check(completedMed.credited() && ledger.goalCount(12, "c12_frontline_rescue_group") == beforeMed + 16,
                "C12 medical effective use +16 credited");
        CombatKill hybridKill = new CombatKill("kill-c12-1", WORLD, "ZOMBIE", "", "ENTITY_ATTACK",
                1_000L, 6_000, KillOrigin.NATURAL, true, false, 1_000L);
        LaterResult hk = engine.onHybridKill(QA1, "c12_frontline_rescue_group", hybridKill, proof);
        check(hk.credited() && hk.delta() == 3, "C12 hybrid kill +3 credited");
    }

    private static void probeC13(SeasonLedger ledger, CompiledLater c, LaterSiteFixture fx,
                                 LaterChapterEngine engine, OpenProof proof) {
        completeMandatoryThroughStage(ledger, 13, 2);
        check(ledger.currentActiveStage(13) == 3, "C13 stage 3 active");
        expectCode(engine.onEnergyGridLoadProof(QA1, "c13_grid_sustained_load_proof",
                        new EnergyGridLoadProof("grid-c13-1", "c13_grid_sustained_load_proof", WORLD,
                                "candidate_w1_west_hub", "grid-qa", 1_000L, 200,
                                List.of("COAL_GENERATOR", "SOLAR_GENERATOR")), proof),
                "NATIVE_ADAPTER_PENDING", "C13 pending grid load proof blocked");
        Map<UUID, UUID> kills = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++) kills.put(new UUID(0L, i + 1L), QA1);
        SeasonDefenseReceipt receipt = new SeasonDefenseReceipt(UUID.randomUUID(), "c13_grid_crisis_drill",
                "candidate_w1_west_hub", WORLD, "lease-c13", 1_000L, 5_000L, Set.of(QA1), kills, 2, 2, false);
        TestDefenseAuthority auth = new TestDefenseAuthority(true, true);
        auth.leaseOk = false;
        expectCode(engine.onDefenseSuccess("c13_grid_crisis_drill", receipt, auth, proof).main(),
                "DEFENSE_LEASE_UNVERIFIED", "C13 defense lease failure rejected");
        auth.leaseOk = true;
        DefenseOutcome outcome = engine.onDefenseSuccess("c13_grid_crisis_drill", receipt, auth, proof);
        check(outcome.main().credited(), "C13 defense main credited");
        check(outcome.optional().credited(), "C13 optional zero-core damage condition credited from authority proof");
    }

    private static void probeC14(SeasonLedger ledger, CompiledLater c, LaterSiteFixture fx,
                                 LaterChapterEngine engine, OpenProof proof) {
        LaterSite hub = c.content().sites().get("candidate_w1_west_hub");
        check(engine.onVisitSite(QA1, "c14_visit_research_post",
                new SiteVisit(WORLD, hub.x() + 1, hub.y(), hub.z(), false, false, true, true, 1_000L), proof).credited(),
                "C14 hub field visit credited");
        completeMandatoryThroughStage(ledger, 14, 3);
        check(ledger.currentActiveStage(14) == 4, "C14 stage 4 active");
        int hx = (int) Math.floor(hub.x());
        int hy = (int) Math.floor(hub.y());
        int hz = (int) Math.floor(hub.z());
        List<FacilityComponent> duplicate = List.of(
                new FacilityComponent("BARREL", hx, hy, hz, ""),
                new FacilityComponent("BARREL", hx, hy, hz, ""));
        expectCode(engine.onVerifyFacility(QA1, "c14_verify_lab_bench",
                        new FacilitySnapshot(WORLD, "candidate_w1_west_hub",
                                FacilityScope.publicZone("candidate_w1_west_hub"), duplicate), proof),
                "DUPLICATE_COMPONENT_POSITION", "C14 duplicate component position rejected");
        List<FacilityComponent> bench = List.of(
                new FacilityComponent("BARREL", hx, hy, hz, ""),
                new FacilityComponent("BARREL", hx + 1, hy, hz, ""),
                new FacilityComponent("CAMPFIRE", hx + 2, hy, hz, ""),
                new FacilityComponent("CRAFTING_TABLE", hx + 3, hy, hz, ""),
                new FacilityComponent("FURNACE", hx + 4, hy, hz, ""));
        check(engine.onVerifyFacility(QA1, "c14_verify_lab_bench",
                new FacilitySnapshot(WORLD, "candidate_w1_west_hub",
                        FacilityScope.publicZone("candidate_w1_west_hub"), bench), proof).credited(),
                "C14 vanilla facility components verified");
    }

    private static void probeC15(SeasonLedger ledger, CompiledLater c, LaterSiteFixture fx,
                                 LaterChapterEngine engine, OpenProof proof) {
        completeMandatoryThroughStage(ledger, 15, 1);
        LaterSite site = c.content().sites().get("TBD_FIELD_SURVEY_C15_SIGNAL_EXT");
        check(engine.onNodeSample(QA1, "c15_expedition_dual_nodes",
                new NodeSample(WORLD, "TBD_FIELD_SURVEY_C15_SIGNAL_EXT", "ext-1",
                        site.x() + 1, site.y(), site.z(), false, false, true, true, true, 1_000L), proof).credited(),
                "C15 namespaced node sample credited");
    }

    private static void probeC16(SeasonLedger ledger, CompiledLater c, LaterSiteFixture fx,
                                 LaterChapterEngine engine, OpenProof proof) {
        expectCode(engine.onEliteEvent("c16_dawn_boss_phase", null, null, proof),
                "STAGE_NOT_OPEN", "C16 boss phase early stage blocked");
        completeMandatoryThroughStage(ledger, 15, 1); // no-op safety
        completeMandatoryThroughStage(ledger, 16, 2);
        check(ledger.currentActiveStage(16) == 3, "C16 stage 3 active");
        expectCode(engine.onEliteEvent("c16_dawn_boss_phase", null, null, proof),
                "PREREQUISITES_INCOMPLETE", "C16 boss phase requires completed defense lease phase");
        expectCode(engine.onEliteEvent("c16_dawn_boss_phase", null, null, proof),
                "PREREQUISITES_INCOMPLETE", "C16 boss phase sequential lease ordering enforced");
    }

    // ------------------------------------------------------------------ fixture builders

    static LaterSiteFixture fixtureFor(int chapterId) {
        Map<String, Binding> b = new TreeMap<>();
        Map<String, LaterRouteGeometry> routes = new TreeMap<>();
        switch (chapterId) {
            case 9 -> {
                addNpc(b, chapterId, "TBD_FIELD_SURVEY_ENGINEER_NPC", -50.5, 76.0, 34.5, 1);
                b.put("candidate_w1_west_hub", new Binding("candidate_w1_west_hub", null, null, null, null, null));
            }
            case 10 -> {
                addNpc(b, chapterId, "TBD_FIELD_SURVEY_ENGINEER_NPC", -50.5, 76.0, 34.5, 1);
                addTbd(b, "TBD_FIELD_SURVEY_C10_NETWORK_HUB", 100.5, 70.0, 100.5);
            }
            case 11 -> {
                addNpc(b, chapterId, "TBD_FIELD_SURVEY_MINE_GUIDE_NPC", 200.5, 64.0, 200.5, 1);
                addTbd(b, "TBD_FIELD_SURVEY_FROZEN_MINE_SITE", 210.5, 64.0, 200.5);
                addTbd(b, "TBD_FIELD_SURVEY_FROZEN_MINE_NODES", 220.5, 64.0, 200.5);
            }
            case 12 -> {
                addFixedNpc(b, chapterId, "npc_signal_terminal", 1);
                addTbd(b, "TBD_FIELD_SURVEY_C12_LEG1_NODE", 300.5, 62.0, 300.5);
                addTbd(b, "TBD_FIELD_SURVEY_C12_LEG2_NODE", 320.5, 62.0, 300.5);
                addTbd(b, "TBD_FIELD_SURVEY_C12_RELAY_ROUTE", 330.5, 62.0, 300.5);
                LaterRouteGeometry geometry = new LaterRouteGeometry(
                        List.of(new CheckpointInput(300, 62, 300, 8), new CheckpointInput(320, 62, 300, 8)),
                        280, 380, 280, 330, 55, 70, 330, 62, 300, 24, 56, 24);
                routes.put("c12_boat_route_fleet_leg", geometry);
                routes.put("c12_voyage_patrol", geometry);
            }
            case 13 -> {
                addNpc(b, chapterId, "TBD_FIELD_SURVEY_ENGINEER_NPC", -50.5, 76.0, 34.5, 1);
                b.put("candidate_w1_west_hub", new Binding("candidate_w1_west_hub", null, null, null, null, null));
            }
            case 14 -> {
                addNpc(b, chapterId, "TBD_FIELD_SURVEY_MEDIC_NPC", 400.5, 64.0, 400.5, 1);
                b.put("candidate_w1_west_hub", new Binding("candidate_w1_west_hub", null, null, null, null, null));
            }
            case 15 -> {
                addFixedNpc(b, chapterId, "npc_signal_terminal", 1);
                addTbd(b, "TBD_FIELD_SURVEY_C15_SIGNAL_EXT", 500.5, 64.0, 500.5);
                addTbd(b, "TBD_FIELD_SURVEY_C15_MINE_EXT", 520.5, 64.0, 500.5);
            }
            case 16 -> {
                addFixedNpc(b, chapterId, "npc_survivor_liaison", 1);
                addTbd(b, "TBD_FIELD_SURVEY_C16_DAWN_MONUMENT", 600.5, 64.0, 600.5);
            }
            default -> throw new IllegalArgumentException("bad chapter " + chapterId);
        }
        return LaterSiteFixture.of(WORLD, b, routes);
    }

    private static void addNpc(Map<String, Binding> b, int chapterId, String ref, double x, double y, double z, int slot) {
        b.put(ref, new Binding(ref, x, y, z, "npc-c" + chapterId + "-" + slot + "-qa", uuid(chapterId, slot)));
    }

    private static void addFixedNpc(Map<String, Binding> b, int chapterId, String ref, int slot) {
        b.put(ref, new Binding(ref, null, null, null, "npc-c" + chapterId + "-" + slot + "-qa", uuid(chapterId, slot)));
    }

    private static void addTbd(Map<String, Binding> b, String ref, double x, double y, double z) {
        b.put(ref, new Binding(ref, x, y, z, null, null));
    }

    private static UUID uuid(int chapterId, int slot) {
        return UUID.fromString(String.format("%08d-0000-4000-8000-%012d", chapterId, slot));
    }

    private static NpcInteraction npc(CompiledLater c, LaterSiteFixture fx, String ref, double playerOffset) {
        LaterSite site = c.content().sites().get(ref);
        Binding b = fx.binding(ref);
        return new NpcInteraction(true, "qa-npc", b.npcId(), b.npcUuid(), "", WORLD,
                site.x(), site.y(), site.z(), site.x() + playerOffset, site.y(), site.z());
    }

    static OpenProof proof(int era) {
        return new OpenProof(true, true, true, era, era, "synthetic native difficulty proof");
    }

    // ------------------------------------------------------------------ C1-C8 real catalog/gate setup

    static SeasonLedger openC1ToC8(Path path, Path packets, Path fullSeason) throws Exception {
        Files.createDirectories(path.toAbsolutePath().getParent());
        Era1Manifest manifest = Era1Catalog.buildTestOnlySyntheticManifest(
                SEASON_ID, 1, WORLD, WORLD,
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0,
                84.0, 64.0, 39.0,
                1020.0, 70.0, 1020.0);
        CompiledEra1Bundle bundle = Era1Compiler.compile(manifest);
        SeasonLedger ledger = SeasonLedger.createNew(path, SEASON_ID, bundle.frozenRulesFor(1));
        String engineer = "engineer-c6-qa-0001";
        String medic = "medic-c7-qa-0001";
        UUID medicUuid = UUID.fromString("33333333-3333-4333-8333-333333333333");
        String terminal = "signal-c8-qa-0001";
        UUID terminalUuid = UUID.fromString("44444444-4444-4444-8444-444444444444");
        double hubX = -53.5, hubY = 76.0, hubZ = 34.5;
        for (int ch = 1; ch <= 3; ch++) {
            if (ch > 1) ledger.openChapter(bundle.frozenRulesFor(ch));
            completeMandatoryThroughStage(ledger, ch, Integer.MAX_VALUE);
        }
        ledger.openChapter(bundle.frozenRulesFor(4));
        completeMandatoryThroughStage(ledger, 4, Integer.MAX_VALUE);
        InMemoryDifficulty difficulty = new InMemoryDifficulty(0);
        SeasonEraTransitionAdapter adapter = new SeasonEraTransitionAdapter(ledger, difficulty);
        check(adapter.requestAdvance(QA1).code() == SeasonEraTransitionAdapter.TransitionOutcomeCode.REQUESTED,
                "setup era 0->1 request");
        check(adapter.executeApplyAndConfirm(0).code() == SeasonEraTransitionAdapter.TransitionOutcomeCode.APPLIED_AND_CONFIRMED,
                "setup era 0->1 applied");
        check(ledger.currentEra() == 1 && ledger.currentDifficulty() == 1, "setup era 1 confirmed");

        CompiledC5 c5 = Era2C5Catalog.compileFromFullSeason(fullSeason, SEASON_ID,
                Era2C5SiteFixture.of(WORLD, engineer, -50.5, 76.0, 34.5, hubX, hubY, hubZ));
        check(Era2C5OpenGate.tryOpen(ledger, c5.frozenRules(),
                new Era2C5OpenGate.OpenProof(true, true, true, 1, 1, "qa")).opened(), "setup C5 open");
        completeMandatoryThroughStage(ledger, 5, Integer.MAX_VALUE);

        CompiledC6 c6 = Era2C6Catalog.compileFromFullSeason(fullSeason, SEASON_ID,
                Era2C6SiteFixture.of(WORLD, engineer, -50.5, 76.0, 34.5, hubX, hubY, hubZ, 36.5, 72.0, 36.5));
        check(Era2C6OpenGate.tryOpen(ledger, c6.frozenRules(),
                new Era2C6OpenGate.OpenProof(true, true, true, 1, 1, "qa")).opened(), "setup C6 open");
        completeMandatoryThroughStage(ledger, 6, Integer.MAX_VALUE);

        CompiledC7 c7 = Era2C7Catalog.compile(packets.resolve("C7-CANONICAL-SOURCE.json"), fullSeason, SEASON_ID,
                Era2C7SiteFixture.of(WORLD, medic, medicUuid, -50.5, 76.0, 34.5, hubX, hubY, hubZ, 59.0, 62.0, 43.0));
        check(Era2C7OpenGate.tryOpen(ledger, c7.frozenRules(),
                new Era2C7OpenGate.OpenProof(true, true, true, 1, 1, "qa")).opened(), "setup C7 open");
        completeMandatoryThroughStage(ledger, 7, Integer.MAX_VALUE);

        CompiledC8 c8 = Era2C8Catalog.compile(packets.resolve("C8-CANONICAL-SOURCE.json"), fullSeason, SEASON_ID,
                new Era2C8SiteFixture(WORLD, true, terminal, terminalUuid, Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                        36.5, 72.0, 36.5, Era2C8Models.ROUTE_CHECKPOINTS, Era2C8Models.ROUTE_VOYAGE_BOUNDS,
                        39, 72, 36));
        check(Era2C8OpenGate.tryOpen(ledger, c8.frozenRules(),
                new Era2C8OpenGate.OpenProof(true, true, true, 1, 1, "qa")).opened(), "setup C8 open");
        completeMandatoryThroughStage(ledger, 8, Integer.MAX_VALUE);
        check(ledger.isChapterCompleted(8) && ledger.currentEra() == 1, "setup C1-C8 complete in era 1");
        return ledger;
    }

    static void advance(SeasonEraTransitionAdapter adapter, SeasonLedger ledger, int from, int to) {
        check(adapter.requestAdvance(QA1).code() == SeasonEraTransitionAdapter.TransitionOutcomeCode.REQUESTED,
                "era " + from + "->" + to + " request");
        check(adapter.executeApplyAndConfirm(from).code() == SeasonEraTransitionAdapter.TransitionOutcomeCode.APPLIED_AND_CONFIRMED,
                "era " + from + "->" + to + " applied");
        check(ledger.currentEra() == to && ledger.currentDifficulty() == Math.min(to, 3),
                "era " + to + " / difficulty confirmed");
    }

    static void completeMandatoryThroughStage(SeasonLedger ledger, int chapter, int lastStage) {
        FrozenChapterRules rules = ledger.frozenRules(chapter)
                .orElseThrow(() -> new IllegalStateException("missing rules for chapter " + chapter));
        for (GoalSpec goal : rules.goals()) {
            if (!goal.mandatory() || goal.stageIndex() > lastStage) continue;
            int remaining = goal.target() - ledger.goalCount(chapter, goal.goalId());
            if (remaining <= 0) continue;
            if (goal.isHybridGoal()) {
                int guard = 0;
                while (ledger.goalCount(chapter, goal.goalId()) < goal.target() && guard++ < 1024) {
                    int credited = ledger.creditHybridKill(chapter, goal.goalId(), QA1,
                            "setup:hybrid:" + chapter + ":" + goal.goalId() + ":" + guard, "entity_attack");
                    if (credited <= 0) throw new IllegalStateException("setup hybrid credit failed: " + goal.goalId());
                }
            } else if (goal.requiresSideEffectTx()) {
                String txId = "setup-don-" + chapter + "-" + goal.goalId();
                ledger.reserveDonationTx(txId, chapter, goal.goalId(), QA1, remaining).orElseThrow();
                if (!ledger.resolveDonationTx(txId, true)) throw new IllegalStateException("setup donation failed");
            } else {
                int credited = ledger.creditObservation(chapter, goal.goalId(), QA1,
                        "setup:obs:" + chapter + ":" + goal.goalId(), remaining);
                if (credited != remaining) {
                    throw new IllegalStateException("setup observation credit failed: " + goal.goalId()
                            + " expected " + remaining + " got " + credited);
                }
            }
        }
    }

    static Era3C9RecipePolicy recipePolicy() {
        return Era3C9RecipePolicy.builder()
                .allow("ELECTRIC_DUST_WASHER", Map.of("IRON_ORE", 1), Map.of("IRON_DUST", 1))
                .allow("ELECTRIC_INGOT_FACTORY", Map.of("IRON_DUST", 1), Map.of("IRON_INGOT", 1))
                .build();
    }

    static final class FakeInventory implements DonationInventoryGateway {
        private final Map<String, Integer> counts;
        private final boolean debitOk;

        FakeInventory(Map<String, Integer> counts, boolean debitOk) {
            this.counts = new LinkedHashMap<>(counts);
            this.debitOk = debitOk;
        }

        @Override
        public int countPlainMaterial(UUID player, String materialName) {
            return counts.getOrDefault(materialName, 0);
        }

        @Override
        public boolean debitAndSave(UUID player, String materialName, int amount) throws UncertainDebitException {
            if (!debitOk) return false;
            int have = counts.getOrDefault(materialName, 0);
            if (have < amount) return false;
            counts.put(materialName, have - amount);
            return true;
        }
    }

    private static final class TestDefenseAuthority implements Era1C4Engine.DefenseReceiptAuthority {
        boolean leaseOk;
        boolean zeroOk;

        TestDefenseAuthority(boolean leaseOk, boolean zeroOk) {
            this.leaseOk = leaseOk;
            this.zeroOk = zeroOk;
        }

        @Override
        public boolean verifyDefenseLease(SeasonDefenseReceipt receipt) {
            return leaseOk && receipt != null && "lease-c13".equals(receipt.leaseId());
        }

        @Override
        public boolean verifyZeroCoreDamage(SeasonDefenseReceipt receipt) {
            return zeroOk && receipt != null && !receipt.coreBreached();
        }
    }

    static final class InMemoryDifficulty implements SeasonEraTransitionAdapter.DifficultyTarget {
        private int difficulty;

        InMemoryDifficulty(int initial) {
            this.difficulty = initial;
        }

        @Override
        public int readEffectiveDifficulty() {
            return difficulty;
        }

        @Override
        public void applyDifficulty(int targetDifficulty) {
            this.difficulty = targetDifficulty;
        }

        @Override
        public boolean verifyDifficultyMatches(int expectedDifficulty) {
            return difficulty == expectedDifficulty;
        }
    }
}
