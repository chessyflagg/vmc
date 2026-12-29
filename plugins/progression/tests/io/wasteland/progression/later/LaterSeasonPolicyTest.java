package io.wasteland.progression.later;

import io.wasteland.progression.later.LaterNativeProofPolicy.NativeKind;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeRegistration;
import io.wasteland.progression.later.LaterSeasonPolicy.EraAdvanceAction;
import io.wasteland.progression.later.LaterSeasonPolicy.NodeMarkerSpec;
import io.wasteland.progression.later.LaterSeasonPolicy.SiteSpec;
import io.wasteland.progression.later.LaterSeasonPolicy.TeamSpec;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.Set;
import java.util.UUID;

/**
 * One shared representative pure-policy test for the single C9-C16 runtime support
 * ({@link LaterSeasonPolicy}). It does NOT repeat C1-C8 suites and does NOT start any native flow.
 * Supplied for ROOT to compile/run; it was not executed by the task author.
 *
 * Usage: java -cp build/classes io.wasteland.progression.later.LaterSeasonPolicyTest
 */
public final class LaterSeasonPolicyTest {
    private static int checks = 0;
    private static final UUID QA = SeasonPluginGate.QA_MUTATION_WHITELIST.stream()
            .sorted(java.util.Comparator.comparing(UUID::toString)).findFirst().orElseThrow();
    private static final UUID REAL = UUID.fromString("6def71b2-4a5b-4726-99be-1ad159a37c81");

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        testActorPolicySeparation();
        testSiteAndNodeConfigFailClosed();
        testTeamAndRouteConfig();
        testSafeDawnAndNoFifthEra();
        testBoatSampling();
        testWindowRegistrationLines();
        System.out.println("LATER_SEASON_POLICY_TEST_PASS checks=" + checks);
    }

    private static void testActorPolicySeparation() {
        SeasonActorPolicy qa = SeasonActorPolicy.qaOnly();
        SeasonActorPolicy prod = SeasonActorPolicy.productionRealPlayers();
        check(LaterSeasonPolicy.actorEligible(qa, QA, false, true, false, true, "wasteland", "wasteland"),
                "QA whitelist eligible in QA policy");
        check(!LaterSeasonPolicy.actorEligible(qa, REAL, false, true, false, true, "wasteland", "wasteland"),
                "real player is not widened into QA policy");
        check(LaterSeasonPolicy.actorEligible(prod, REAL, false, true, false, true, "wasteland", "wasteland"),
                "real non-OP online survival player eligible in production policy");
        check(!LaterSeasonPolicy.actorEligible(prod, QA, false, true, false, true, "wasteland", "wasteland"),
                "QA synthetic fixture is refused by production policy");
        check(!LaterSeasonPolicy.actorEligible(prod, REAL, true, true, false, true, "wasteland", "wasteland"),
                "OP refused even in production policy");
        check(!LaterSeasonPolicy.actorEligible(prod, REAL, false, false, false, true, "wasteland", "wasteland"),
                "offline refused");
        check(!LaterSeasonPolicy.actorEligible(prod, REAL, false, true, true, true, "wasteland", "wasteland"),
                "dead refused");
        check(!LaterSeasonPolicy.actorEligible(prod, REAL, false, true, false, false, "wasteland", "wasteland"),
                "non-survival refused");
        check(!LaterSeasonPolicy.actorEligible(prod, REAL, false, true, false, true, "wasteland", "nether"),
                "wrong world refused");
        check(LaterSeasonPolicy.windowOwnerEligible(qa, QA, false, true, false, true, "wasteland"),
                "window owner QA eligibility");
        check(!LaterSeasonPolicy.windowOwnerEligible(prod, REAL, true, true, false, true, "wasteland"),
                "OP window owner refused");
    }

    private static void testSiteAndNodeConfigFailClosed() {
        SiteSpec npcSite = LaterSeasonPolicy.parseSiteSpec(
                "TBD_FIELD_SURVEY_ENGINEER_NPC|wasteland,-50.5,76,34.5|hub_region|npc-eng-1|"
                        + "33333333-3333-4333-8333-333333333333");
        check(npcSite != null && npcSite.explicitCoords() && npcSite.hasNpc(), "explicit NPC site parses");
        check(LaterSeasonPolicy.siteConfigAcceptable("TBD_FIELD_SURVEY", npcSite.explicitCoords()),
                "TBD site accepted only with explicit Root coordinates");
        check(!LaterSeasonPolicy.siteConfigAcceptable("TBD_FIELD_SURVEY", false),
                "TBD without explicit coordinates fails closed");
        SiteSpec canonical = LaterSeasonPolicy.parseSiteSpec("hub_site|-|hub_region|-|-");
        check(canonical != null && !canonical.explicitCoords() && !canonical.hasNpc(),
                "canonical site with dashes parses");
        check(LaterSeasonPolicy.parseSiteSpec("bad|wasteland,1,TBD,3|hub_region|-|-") == null,
                "literal TBD coordinate is never accepted");
        check(LaterSeasonPolicy.parseSiteSpec("bad|wasteland,1,2,3|hub_region|npc|not-a-uuid") == null,
                "non-canonical NPC UUID rejected");
        check(LaterSeasonPolicy.parseSiteSpec("bad|wasteland,1,2,3|hub_region|-|"
                + "33333333-3333-4333-8333-333333333333") == null, "half NPC binding rejected");

        NodeMarkerSpec block = LaterSeasonPolicy.parseNodeMarkerSpec(
                "TBD_FIELD_SURVEY_FROZEN_MINE_NODES|n1|BLOCK|LODESTONE|-|wasteland,220.5,64,200.5");
        check(block != null && !block.entity() && "LODESTONE".equals(block.markerType()),
                "whitelisted block node marker parses");
        check(LaterSeasonPolicy.parseNodeMarkerSpec(
                "site|n2|BLOCK|CHEST|-|wasteland,1,2,3") == null, "arbitrary/non-whitelist block marker refused");
        NodeMarkerSpec entity = LaterSeasonPolicy.parseNodeMarkerSpec(
                "site|n3|ENTITY|ARMOR_STAND|22222222-2222-4222-8222-222222222222|wasteland,1,64,3");
        check(entity != null && entity.entity() && entity.entityUuid() != null, "whitelisted entity marker parses");
        check(LaterSeasonPolicy.parseNodeMarkerSpec(
                "site|n4|ENTITY|ARMOR_STAND|-|wasteland,1,64,3") == null, "entity marker without real UUID refused");
        check(LaterSeasonPolicy.parseNodeMarkerSpec(
                "site|n5|ENTITY|ZOMBIE|22222222-2222-4222-8222-222222222222|wasteland,1,64,3") == null,
                "non-whitelist entity marker refused");
        check(LaterSeasonPolicy.nodeInteractionAllowed(true, true, true, false, true, 2.0),
                "direct marker interaction within distance allowed");
        check(!LaterSeasonPolicy.nodeInteractionAllowed(true, true, true, true, true, 2.0),
                "teleport/reconnect shortcut refused");
        check(!LaterSeasonPolicy.nodeInteractionAllowed(true, true, false, false, true, 2.0),
                "missing natural walk refused");
        check(!LaterSeasonPolicy.nodeInteractionAllowed(true, false, true, false, true, 2.0),
                "missing marker identity refused");
        check(!LaterSeasonPolicy.nodeInteractionAllowed(true, true, true, false, false, 2.0),
                "unloaded chunk refused");
        check(!LaterSeasonPolicy.nodeInteractionAllowed(true, true, true, false, true, 7.0),
                "player too far from node marker refused");
    }

    private static void testTeamAndRouteConfig() {
        TeamSpec team = LaterSeasonPolicy.parseTeamSpec(
                "c9_team_washer_order|wasteland,10,70,10|ELECTRIC_DUST_WASHER|team-c9|"
                        + "11111111-1111-4111-8111-111111111111|"
                        + "11111111-1111-4111-8111-111111111111,22222222-2222-4222-8222-222222222222");
        check(team != null && team.members().size() == 2 && team.members().contains(team.representative()),
                "explicit team facility parses with rep in members");
        check(LaterSeasonPolicy.parseTeamSpec(
                "c9_team_washer_order|wasteland,10,70,10|ELECTRIC_DUST_WASHER|team-c9|"
                        + "11111111-1111-4111-8111-111111111111|"
                        + "22222222-2222-4222-8222-222222222222") == null,
                "representative not in members refused");
        check(LaterSeasonPolicy.parseTeamSpec(
                "bad goal|wasteland,10,70,10|ELECTRIC_DUST_WASHER|team-c9|"
                        + "11111111-1111-4111-8111-111111111111|"
                        + "11111111-1111-4111-8111-111111111111") == null, "invalid goal id refused");
        LaterChapterModels.LaterRouteGeometry geom = LaterSeasonPolicy.parseRouteSpec(
                "c12_boat_route_fleet_leg|300,62,300,8;320,62,300,8|280,380,280,330,55,70|330,62,300|24,56,24");
        check(geom != null && geom.checkpoints().size() == 2 && geom.centerX() == 330,
                "explicit C12 route geometry parses");
        check(LaterSeasonPolicy.parseRouteSpec(
                "c12_boat_route_fleet_leg|300,62,300,8|280,380,280,330,55,70|330,62,300|24,56,24") == null,
                "single-checkpoint route geometry refused");
    }

    private static void testSafeDawnAndNoFifthEra() {
        check(LaterSeasonPolicy.eraAdvanceAction(2, true, EraTransitionState.NONE, true, false, false)
                        == EraAdvanceAction.REQUEST,
                "era 2 with all chapters complete requests real era 2->3 confirmation");
        check(LaterSeasonPolicy.eraAdvanceAction(2, false, EraTransitionState.REQUESTED, true, false, false)
                        == EraAdvanceAction.APPLY,
                "requested era advance applies only at safe dawn without active lease");
        check(LaterSeasonPolicy.eraAdvanceAction(2, false, EraTransitionState.REQUESTED, false, false, false)
                        == EraAdvanceAction.WAIT, "non-dawn waits");
        check(LaterSeasonPolicy.eraAdvanceAction(2, false, EraTransitionState.REQUESTED, true, true, false)
                        == EraAdvanceAction.WAIT, "active activity lease waits");
        check(LaterSeasonPolicy.eraAdvanceAction(2, false, EraTransitionState.APPLYING, true, false, false)
                        == EraAdvanceAction.NONE, "applying state never auto-advances");
        check(LaterSeasonPolicy.eraAdvanceAction(2, false, EraTransitionState.RECONCILIATION_REQUIRED, true, false, false)
                        == EraAdvanceAction.NONE, "reconciliation state never auto-advances");
        check(LaterSeasonPolicy.eraAdvanceAction(3, true, EraTransitionState.NONE, true, false, true)
                        == EraAdvanceAction.FINAL_ERA_NO_ADVANCE,
                "C16/era 3 completion never adds a fifth era or difficulty");
        check(LaterSeasonPolicy.eraAdvanceAction(3, true, EraTransitionState.NONE, true, false, false)
                        == EraAdvanceAction.FINAL_ERA_NO_ADVANCE, "era 3 final index never advances");
        check(LaterSeasonPolicy.chapterOpenAllowed(2, 2, 2, true, true), "C9 open requires era 2 + native + C8 done");
        check(!LaterSeasonPolicy.chapterOpenAllowed(3, 2, 2, true, true), "C13 refused before real era 3 confirmation");
        check(!LaterSeasonPolicy.chapterOpenAllowed(2, 2, 2, false, true), "missing native difficulty refused");
        check(!LaterSeasonPolicy.chapterOpenAllowed(2, 2, 2, true, false), "prior chapter incomplete refused");
    }

    private static void testBoatSampling() {
        check(LaterSeasonPolicy.boatSampleEligible(true, true, true, true, true),
                "real boat in water with open goal samples");
        check(!LaterSeasonPolicy.boatSampleEligible(true, false, true, true, true), "wrong world cancels");
        check(!LaterSeasonPolicy.boatSampleEligible(true, true, false, true, true), "dismount cancels");
        check(!LaterSeasonPolicy.boatSampleEligible(true, true, true, false, true), "not in real water cancels");
        check(!LaterSeasonPolicy.boatSampleEligible(false, true, true, true, true), "ineligible actor cancels");
        check(!LaterSeasonPolicy.boatSampleEligible(true, true, true, true, false), "closed goal cancels");
    }

    private static void testWindowRegistrationLines() {
        NativeRegistration c10 = LaterSeasonPolicy.parseWindowRegistration(NativeKind.NETWORK_IO_BATCH,
                "wasteland|site_c10|c10_auto_craft_batch_proof|11111111-1111-4111-8111-111111111111|"
                        + "CONTROLLER:NTW_CONTROLLER:1,2,3;AUTO_CRAFTER:NTW_AUTO_CRAFTER:4,5,6;"
                        + "CELL:NTW_CELL:7,8,9;VIEWER:NTW_EXPANSION_ITEM_FLOW_VIEWER:10,11,12");
        check(c10 != null && c10.components().size() == 4, "C10 4-block window registration parses/validates");
        NativeRegistration c13 = LaterSeasonPolicy.parseWindowRegistration(NativeKind.ENERGY_GRID_LOAD,
                "wasteland|hub_site|c13_grid_sustained_load_proof|11111111-1111-4111-8111-111111111111|"
                        + "COAL_GENERATOR:COAL_GENERATOR:1,2,3;SOLAR_GENERATOR:SOLAR_GENERATOR:4,5,6;"
                        + "ENERGY_REGULATOR:ENERGY_REGULATOR:7,8,9;CONSUMER:ELECTRIC_FURNACE:10,11,12;"
                        + "CAPACITOR:NTW_CAPACITOR_1:13,14,15");
        check(c13 != null && c13.components().size() == 5, "C13 5-component grid registration parses/validates");
        check(LaterSeasonPolicy.parseWindowRegistration(NativeKind.NETWORK_IO_BATCH,
                "wasteland|site_c10|c10_auto_craft_batch_proof|11111111-1111-4111-8111-111111111111|"
                        + "CONTROLLER:NTW_CONTROLLER:1,2,3;AUTO_CRAFTER:NTW_AUTO_CRAFTER:4,5,6") == null,
                "incomplete C10 registration refused");
        check(NativeKind.values().length == 2, "exactly two shared window kinds");
    }
}
