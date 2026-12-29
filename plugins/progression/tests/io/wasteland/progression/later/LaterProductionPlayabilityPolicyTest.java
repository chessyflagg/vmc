package io.wasteland.progression.later;

import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeKind;
import io.wasteland.progression.later.LaterOpenGate.OpenProof;
import io.wasteland.progression.later.LaterSiteFixture.Binding;
import io.wasteland.progression.season.SeasonDefensePolicy;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** P3-115 focused pure regression only. No Bukkit, server, world writes or ledger fixtures. */
public final class LaterProductionPlayabilityPolicyTest {
    private static final UUID A = UUID.fromString("6def71b2-4a5b-4726-99be-1ad159a37c81");
    private static final UUID B = UUID.fromString("2dd36d6c-f0fb-4797-8d66-d5fe764f0ee8");
    private static int checks;

    public static void main(String[] args) {
        OpenProof qa = new OpenProof(true, true, true, 2, 2, "qa");
        OpenProof prod = new OpenProof(true, false, true, 2, 2, "production", true);
        check(qa.acceptsMode(LaterChapterModels.MODE_TEST_ONLY_SYNTHETIC), "old QA proof retained");
        check(!qa.acceptsMode(LaterChapterModels.MODE_PRODUCTION_CANONICAL), "QA cannot authorize production");
        check(prod.acceptsMode(LaterChapterModels.MODE_PRODUCTION_CANONICAL), "separate production proof");
        check(!prod.acceptsMode(LaterChapterModels.MODE_TEST_ONLY_SYNTHETIC), "production cannot authorize fixture");
        check(!new OpenProof(true, true, true, 2, 2, "both", true).acceptsMode(LaterChapterModels.MODE_PRODUCTION_CANONICAL), "mixed origin refused");
        check(LaterSeasonPolicy.configKey("qa-later-site-bindings", true).equals("season-production-later-site-bindings"), "separate config namespace");
        check(LaterSeasonPolicy.configKey("qa-later-site-bindings", false).equals("qa-later-site-bindings"), "QA key unchanged");

        RegionSnapshot waiting = region(RegionState.UNDISCOVERED, RegionOperationalState.ACTIVE, "WAITING_UNLOADED", false, "NONE", true);
        check(ready(waiting, true), "unloaded undiscovered registered site can open chapter");
        check(!SeasonDefensePolicy.isAuthorizedSite(waiting, "site", "wasteland", true), "opening does not authorize defense");
        check(!ready(waiting, false), "protection still mandatory");
        check(!ready(region(RegionState.UNDISCOVERED, RegionOperationalState.PAUSED, "WAITING_UNLOADED", false, "NONE", true), true), "pause refused");
        check(!ready(region(RegionState.RESTORED, RegionOperationalState.FAULT_PAUSED, "VERIFIED", true, "NONE", true), true), "fault pause refused");
        check(!ready(region(RegionState.RESTORED, RegionOperationalState.ACTIVE, "FAULT_MISMATCH", false, "NONE", true), true), "mismatch refused");
        check(!ready(region(RegionState.RESTORED, RegionOperationalState.ACTIVE, "UNVERIFIED_STARTUP", false, "NONE", true), true), "unknown startup not treated as unloaded");
        check(!ready(region(RegionState.RESTORED, RegionOperationalState.ACTIVE, "VERIFIED", true, "APPLYING", true), true), "native transition never bypassed");
        check(!ready(region(RegionState.RESTORED, RegionOperationalState.ACTIVE, "VERIFIED", true, "NONE", false), true), "private registration refused");
        check(ready(region(RegionState.UNDISCOVERED, RegionOperationalState.ACTIVE, "VERIFIED", true, "NONE", true), true), "discovery not chapter prerequisite");

        var team = LaterSeasonPolicy.parseTeamSpec("c9_order|wasteland,10,70,10|ELECTRIC_DUST_WASHER|public-order|SELF|-");
        check(team != null && team.representative() == null && team.members().isEmpty(), "equipment template needs no player UUID");
        check(LaterSeasonPolicy.parseTeamSpec("c9_order|wasteland,10,70,10|ELECTRIC_DUST_WASHER|public-order|SELF|" + A) == null, "SELF cannot preattribute another member");
        check(LaterSeasonPolicy.registeredFinishCurrent(true, 1000, 1001, 2000), "post-registration event accepted");
        check(!LaterSeasonPolicy.registeredFinishCurrent(false, 1000, 1001, 2000), "replaced registration drops queued event");
        check(!LaterSeasonPolicy.registeredFinishCurrent(true, 1000, 999, 2000), "pre-registration event refused");
        check(!LaterSeasonPolicy.registeredFinishCurrent(true, 1000, 1001, 7000), "stale event refused");

        String equipment = "CONTROLLER:NTW_CONTROLLER:10,70,10;AUTO_CRAFTER:NTW_AUTO_CRAFTER:11,70,10;CELL:NTW_CELL:12,70,10;VIEWER:NTW_EXPANSION_ITEM_FLOW_VIEWER:13,70,10";
        var template = LaterSeasonPolicy.parseWindowRegistration(NativeKind.NETWORK_IO_BATCH,
                "wasteland|site|c10_auto_craft_batch_proof|SELF|" + equipment);
        check(template != null && template.ownerRep() == null, "self-service window template");
        check(!LaterNativeProofPolicy.validateRegistration(template).allowed(), "template is not owner-bound evidence");
        check(LaterSeasonPolicy.mayStartWindow(null, A, false, true), "eligible initiator self-binds");
        check(!LaterSeasonPolicy.mayStartWindow(null, B, true, true), "active or pending window owner cannot change");
        check(!LaterSeasonPolicy.mayStartWindow(null, A, true, true), "same owner cannot restart occupied window");
        check(!LaterSeasonPolicy.mayStartWindow(A, B, false, true), "fixed QA owner cannot be started by another player");
        check(!LaterSeasonPolicy.mayStartWindow(null, A, false, false), "ineligible onsite initiator refused");
        check(LaterSeasonPolicy.mayStartWindow(null, B, false, true), "after abort/submit another independent attempt allowed");
        LaterNativeProofRegistry registry = new LaterNativeProofRegistry();
        String token = registry.open(NativeKind.NETWORK_IO_BATCH, "c10_auto_craft_batch_proof", "wasteland", "site", A, 1000);
        check(token != null, "existing registry binds initiator");
        check(registry.open(NativeKind.NETWORK_IO_BATCH, "c10_auto_craft_batch_proof", "wasteland", "site", B, 1100) == null, "same registry prevents second active owner");
        check(!registry.complete(slot(token, B)), "receipt cannot replace bound owner");
        check(registry.complete(slot(token, A)), "receipt keeps actual bound owner");
        check(registry.claim(NativeKind.NETWORK_IO_BATCH, token).creditedPlayer().equals(A), "submission attribution comes from registry");
        check(registry.claim(NativeKind.NETWORK_IO_BATCH, token) == null, "completed owner receipt one-shot");
        check(!LaterSeasonPolicy.productionSiteIdentity("site", "npc-c11-1-qa", A), "QA NPC name refused");
        check(!LaterSeasonPolicy.productionSiteIdentity("site", "npc", UUID.fromString("00000011-0000-4000-8000-000000000001")), "later synthetic UUID refused");
        check(LaterSeasonPolicy.productionSiteIdentity("TBD_FIELD_SURVEY_MINE_GUIDE_NPC", A.toString(), A), "archival TBD reference with confirmed live identity supported");

        Path root = args.length == 0 ? Path.of(".") : Path.of(args[0]);
        Path source = root.resolve("packets/C11-CANONICAL-SOURCE.json");
        Path full = root.resolve("reference/full-season-candidate.json");
        Map<String, Binding> bindings = new TreeMap<>();
        bindings.put("TBD_FIELD_SURVEY_MINE_GUIDE_NPC", new Binding("TBD_FIELD_SURVEY_MINE_GUIDE_NPC", 200.5, 64.0, 200.5, A.toString(), A));
        bindings.put("TBD_FIELD_SURVEY_FROZEN_MINE_SITE", new Binding("TBD_FIELD_SURVEY_FROZEN_MINE_SITE", 210.5, 64.0, 200.5, null, null));
        bindings.put("TBD_FIELD_SURVEY_FROZEN_MINE_NODES", new Binding("TBD_FIELD_SURVEY_FROZEN_MINE_NODES", 220.5, 64.0, 200.5, null, null));
        LaterSiteFixture confirmed = LaterSiteFixture.of("wasteland", bindings);
        var compiled = LaterCatalog.compileProduction(11, source, full, "test115", confirmed);
        check(LaterCatalog.decodeFrozenRules(compiled.frozenRules()).mode().equals(LaterChapterModels.MODE_PRODUCTION_CANONICAL), "production frozen roundtrip");
        check(compiled.content().sites().values().stream().allMatch(s -> s.sourceStatus().equals("ROOT_CONFIRMED_PRODUCTION")), "confirmation survives cold decode");
        check(LaterCatalog.compile(11, source, full, "test115", confirmed).content().mode().equals(LaterChapterModels.MODE_TEST_ONLY_SYNTHETIC), "old compiler never upgrades QA");
        bindings.put("TBD_FIELD_SURVEY_MINE_GUIDE_NPC", new Binding("TBD_FIELD_SURVEY_MINE_GUIDE_NPC", 200.5, 64.0, 200.5, "npc-c11-1-qa", A));
        expectRefused(() -> LaterCatalog.compileProduction(11, source, full, "test115", LaterSiteFixture.of("wasteland", bindings)), "production compiler refuses QA fixture identity");
        bindings.put("TBD_FIELD_SURVEY_MINE_GUIDE_NPC", new Binding("TBD_FIELD_SURVEY_MINE_GUIDE_NPC", 200.5, 64.0, 200.5, A.toString(), A));
        bindings.put("TBD_FIELD_SURVEY_FROZEN_MINE_SITE", new Binding("TBD_FIELD_SURVEY_FROZEN_MINE_SITE", null, null, null, null, null));
        expectRefused(() -> LaterCatalog.compileProduction(11, source, full, "test115", LaterSiteFixture.of("wasteland", bindings)), "unconfirmed coordinates refused");
        System.out.println("LaterProductionPlayabilityPolicyTest: " + checks + " checks passed");
    }

    private static LaterNativeProofRegistry.CompletedSlot slot(String token, UUID owner) {
        return new LaterNativeProofRegistry.CompletedSlot(NativeKind.NETWORK_IO_BATCH, token,
                "c10_auto_craft_batch_proof", "wasteland", "site", owner, 1,
                LaterNativeProofPolicy.networkConsumed(1), LaterNativeProofPolicy.networkProduced(1),
                java.util.List.of(), 0, 2000, 2000, "");
    }

    private static boolean ready(RegionSnapshot r, boolean protectedCore) {
        return LaterSeasonPolicy.registeredSiteReady(r, "site", "wasteland", protectedCore);
    }
    private static RegionSnapshot region(RegionState state, RegionOperationalState op, String verification,
                                         boolean verified, String transition, boolean visible) {
        return new RegionSnapshot("site", "site", state, op, transition, "", visible, true,
                "wasteland", 100, 70, 100, 16, 32, 16, true, verified, verification);
    }
    private static void check(boolean condition, String name) {
        checks++;
        if (!condition) throw new AssertionError(name);
    }
    private static void expectRefused(Runnable action, String name) {
        boolean refused = false;
        try { action.run(); } catch (IllegalStateException | IllegalArgumentException expected) { refused = true; }
        check(refused, name);
    }
}
