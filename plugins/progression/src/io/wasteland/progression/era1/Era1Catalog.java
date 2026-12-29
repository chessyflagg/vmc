package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1Models.*;
import java.nio.file.Path;
import java.util.*;

/**
 * Era I (C1-C4) catalog entrypoints.
 *
 * Single source of truth policy:
 * - Production-candidate C1-C4 content lives ONLY in the editable JSON file `era1-content.json`
 *   loaded strictly via {@link Era1JsonLoader#loadProductionCandidate(Path)}.
 *   There is NO second hardcoded real definition and NO silent fallback.
 * - Hardcoded definitions in this class are strictly limited to explicit TEST_ONLY synthetic
 *   unit-test fixtures ({@link #buildTestOnlySyntheticManifest()}).
 */
public final class Era1Catalog {
    public static final String DEFAULT_CONTENT_JSON = "era1-content.json";
    public static final String DEFAULT_SEASON_ID = "era1_p3_b1_candidate";
    public static final int DEFAULT_SCHEMA_VERSION = 1;
    public static final String MANIFEST_VERSION = "p3-b1-rev1";

    private Era1Catalog() {}

    /** Loads the single-source editable production-candidate C1-C4 JSON strictly (fail-closed). */
    public static Era1Manifest loadProductionCandidateManifest(Path contentJsonPath) {
        return Era1JsonLoader.loadProductionCandidate(contentJsonPath);
    }

    /**
     * Explicit TEST_ONLY synthetic Era I manifest for deterministic offline unit tests.
     * Uses TEST_ONLY_* site IDs, synthetic resolved coordinates, and synthetic C4 facility components.
     * Compiler MUST reject this manifest if mistakenly compiled in PRODUCTION_CANDIDATE mode.
     */
    public static Era1Manifest buildTestOnlySyntheticManifest() {
        return buildTestOnlySyntheticManifest("TEST_ONLY_era1_season", DEFAULT_SCHEMA_VERSION);
    }

    public static Era1Manifest buildTestOnlySyntheticManifest(String seasonId, int schemaVersion) {
        return buildTestOnlySyntheticManifest(
                seasonId, schemaVersion,
                "world", "TEST_ONLY_world",
                11.5, 72.0, 13.5,
                1010.0, 70.0, 1010.0,
                59.0, 62.0, 43.0);
    }

    /**
     * Parameterized TEST_ONLY synthetic Era I manifest for isolated QA staging on a real test world
     * (e.g. `wasteland` on port 25579). Still strictly {@link CompileMode#TEST_ONLY_SYNTHETIC} with
     * `TEST_ONLY_*` site IDs so it can NEVER pass {@link CompileMode#PRODUCTION_CANDIDATE}.
     */
    public static Era1Manifest buildTestOnlySyntheticManifest(
            String seasonId, int schemaVersion,
            String landmarkWorld, String syntheticWorld,
            double npcX, double npcY, double npcZ,
            double fenceX, double fenceY, double fenceZ,
            double optX, double optY, double optZ) {
        return buildTestOnlySyntheticManifest(
                seasonId, schemaVersion,
                landmarkWorld, syntheticWorld,
                npcX, npcY, npcZ,
                fenceX, fenceY, fenceZ,
                optX, optY, optZ,
                84.0, 64.0, 39.0,
                1020.0, 70.0, 1020.0);
    }

    /**
     * Full parameterized TEST_ONLY synthetic Era I manifest supporting custom isolated QA staging
     * coordinates for both C1 (NPC, fence zone, east camp) and C2 (P1 dock barrel, granary zone).
     * Still strictly {@link CompileMode#TEST_ONLY_SYNTHETIC} with `TEST_ONLY_*` site IDs.
     */
    public static Era1Manifest buildTestOnlySyntheticManifest(
            String seasonId, int schemaVersion,
            String landmarkWorld, String syntheticWorld,
            double npcX, double npcY, double npcZ,
            double fenceX, double fenceY, double fenceZ,
            double optX, double optY, double optZ,
            double dockX, double dockY, double dockZ,
            double granaryX, double granaryY, double granaryZ) {
        Objects.requireNonNull(landmarkWorld, "landmarkWorld");
        Objects.requireNonNull(syntheticWorld, "syntheticWorld");
        Map<String, SiteRef> sites = new TreeMap<>();
        putSite(sites, new SiteRef("npc_survivor_liaison", "幸存者联络员", SiteStatus.FIXED_NPC, landmarkWorld, npcX, npcY, npcZ));
        putSite(sites, new SiteRef("npc_signal_terminal", "信号站终端", SiteStatus.FIXED_NPC, landmarkWorld, 36.5, 72.0, 36.5));
        putSite(sites, new SiteRef("landmark_p1_dock_barrel", "既有P1码头木桶", SiteStatus.READ_ONLY_LANDMARK, landmarkWorld, dockX, dockY, dockZ));
        putSite(sites, new SiteRef("landmark_p1_east_camp_a", "既有P1东营地A", SiteStatus.READ_ONLY_LANDMARK, landmarkWorld, optX, optY, optZ));
        putSite(sites, new SiteRef("landmark_p1_east_camp_b", "既有P1东营地B", SiteStatus.READ_ONLY_LANDMARK, landmarkWorld, 77.0, 64.0, 39.0));
        // Synthetic TEST_ONLY locations (NOT real world locations)
        putSite(sites, new SiteRef("TEST_ONLY_MEDIC_NPC", "TEST_ONLY战地医官", SiteStatus.TEST_ONLY_SYNTHETIC, syntheticWorld, 1000.5, 70.0, 1000.5));
        putSite(sites, new SiteRef("TEST_ONLY_C1_FENCE_ZONE", "TEST_ONLY围栏区", SiteStatus.TEST_ONLY_SYNTHETIC, syntheticWorld, fenceX, fenceY, fenceZ));
        putSite(sites, new SiteRef("TEST_ONLY_C2_GRANARY", "TEST_ONLY粮仓区", SiteStatus.TEST_ONLY_SYNTHETIC, syntheticWorld, granaryX, granaryY, granaryZ));
        putSite(sites, new SiteRef("TEST_ONLY_C3_TRIAGE_RECON", "TEST_ONLY分诊勘察", SiteStatus.TEST_ONLY_SYNTHETIC, syntheticWorld, 1030.0, 70.0, 1030.0));
        putSite(sites, new SiteRef("TEST_ONLY_C3_TRIAGE_SITE", "TEST_ONLY急救站", SiteStatus.TEST_ONLY_SYNTHETIC, syntheticWorld, 1040.0, 70.0, 1040.0));
        putSite(sites, new SiteRef("TEST_ONLY_C4_RELAY_FACILITY", "TEST_ONLY中继设施", SiteStatus.TEST_ONLY_SYNTHETIC, syntheticWorld, 1050.0, 70.0, 1050.0));

        return new Era1Manifest(
                seasonId,
                schemaVersion,
                MANIFEST_VERSION + "-test-only",
                CompileMode.TEST_ONLY_SYNTHETIC,
                sites,
                List.of(
                        buildChapter1("TEST_ONLY_C1_FENCE_ZONE"),
                        buildChapter2("TEST_ONLY_C2_GRANARY"),
                        buildChapter3("TEST_ONLY_MEDIC_NPC", "TEST_ONLY_C3_TRIAGE_RECON", "TEST_ONLY_C3_TRIAGE_SITE"),
                        buildChapter4("TEST_ONLY_C4_RELAY_FACILITY", Map.of("CRAFTING_TABLE", 1, "FURNACE", 1, "BARREL", 1))
                )
        );
    }

    private static void putSite(Map<String, SiteRef> map, SiteRef ref) {
        map.put(ref.refId(), ref);
    }

    /**
     * TEST_ONLY-only site coordinate override used by isolated QA staging (never production):
     * rebuilds the site registry with new coordinates for existing {@code TEST_ONLY_*} synthetic sites.
     * Chapter definitions are untouched; the compiler re-derives every content signature deterministically.
     */
    public static Era1Manifest withSyntheticSiteCoords(Era1Manifest base, Map<String, double[]> overrides) {
        Objects.requireNonNull(base, "base");
        if (base.mode() != CompileMode.TEST_ONLY_SYNTHETIC) {
            throw new IllegalStateException("TEST_ONLY_REFUSED: site coordinate overrides are forbidden in " + base.mode());
        }
        if (overrides == null || overrides.isEmpty()) return base;
        Map<String, SiteRef> sites = new TreeMap<>(base.siteRegistry());
        for (var e : overrides.entrySet()) {
            double[] c = e.getValue();
            if (c == null || c.length != 3) throw new IllegalArgumentException("override coords must be [x,y,z]: " + e.getKey());
            SiteRef existing = sites.get(e.getKey());
            if (existing == null || !existing.isSynthetic()) {
                throw new IllegalArgumentException("unknown or non-synthetic site override: " + e.getKey());
            }
            sites.put(e.getKey(), new SiteRef(existing.refId(), existing.displayName(), existing.status(),
                    existing.worldName(), c[0], c[1], c[2]));
        }
        return new Era1Manifest(base.seasonId(), base.schemaVersion(), base.manifestVersion(), base.mode(),
                sites, base.chapters());
    }

    private static GoalFilters combatFilters(boolean managedZombie, boolean excludeTurned) {
        return new GoalFilters(
                true, true, true,
                managedZombie, excludeTurned, false,
                List.of(), false, false, false,
                false, false, false, false, false,
                false, false, List.of()
        );
    }

    private static GoalFilters reconFilters() {
        return new GoalFilters(
                false, false, false, false, false, false,
                List.of(), false, false, true,
                false, false, false, false, false,
                false, false, List.of()
        );
    }

    private static GoalFilters cropFilters() {
        return new GoalFilters(
                false, false, false, false, false, false,
                List.of(), false, true, false,
                false, false, false, false, false,
                false, false, List.of()
        );
    }

    private static GoalFilters facilityFilters(boolean allowExisting, boolean pubOrOwn, boolean decoupledP1) {
        return new GoalFilters(
                false, false, false, false, false, false,
                List.of(), false, false, false,
                true, allowExisting, pubOrOwn, decoupledP1, false,
                false, false, List.of()
        );
    }

    private static GoalMetadata npcGoal(String id, int stage, int weight, String npcRef, String milestone, Boolean modP1) {
        return new GoalMetadata(id, stage, true, OperationKind.NPC_INTERACT, 1, weight,
                null, null, null, Map.of(), List.of(npcRef), null, null, null, milestone, modP1, null,
                GoalFilters.none(), List.of(), null);
    }

    private static GoalMetadata deliverGoal(String id, int stage, boolean mandatory, int weight, String group, String material, int target) {
        return new GoalMetadata(id, stage, mandatory, OperationKind.DELIVER, target, weight,
                group, material, null, Map.of(), List.of(), null, null, null, null, null, null,
                GoalFilters.none(), List.of(), null);
    }

    private static ChapterDefinition buildChapter1(String fenceZoneRef) {
        List<GoalMetadata> goals = List.of(
                // Stage 1
                npcGoal("c1_npc_brief", 1, 15, "npc_survivor_liaison", null, null),
                // Stage 2
                new GoalMetadata("c1_verify_shelter", 2, true, OperationKind.FACILITY_VERIFY, 1, 20,
                        null, null, null,
                        Map.of("CRAFTING_TABLE", 1, "FURNACE", 1, "CHEST", 2, "WHITE_BED", 1),
                        List.of(), null, null, null, null, null, null,
                        facilityFilters(false, true, false), List.of(), null),
                deliverGoal("c1_deliver_torches", 2, true, 10, null, "TORCH", 24),
                new GoalMetadata("c1_place_fences", 2, true, OperationKind.PLACE_IN_REGISTERED_ZONE, 12, 5,
                        null, "OAK_FENCE", null, Map.of(), List.of(fenceZoneRef),
                        null, null, null, null, null, null,
                        GoalFilters.none(), List.of(), null),
                deliverGoal("c1_deliver_supplies_oak_planks", 2, true, 4, "c1_deliver_supplies", "OAK_PLANKS", 32),
                deliverGoal("c1_deliver_supplies_coal", 2, true, 3, "c1_deliver_supplies", "COAL", 16),
                deliverGoal("c1_deliver_supplies_bread", 2, true, 3, "c1_deliver_supplies", "BREAD", 12),
                // Stage 3
                new GoalMetadata("c1_patrol_clear", 3, true, OperationKind.VALID_COMBAT_KILL, 12, 28,
                        null, null, null, Map.of(), List.of(), null, null, null, null, null, null,
                        combatFilters(false, false), List.of(), null),
                npcGoal("c1_npc_debrief", 3, 12, "npc_survivor_liaison", null, null),
                // Optional
                new GoalMetadata("c1_opt_east_camp_visit", 1, false, OperationKind.FIELD_NODE_VISIT, 1, 0,
                        null, null, null, Map.of(), List.of("landmark_p1_east_camp_a"),
                        null, null, null, null, null, null,
                        reconFilters(), List.of(), null)
        );

        ChapterRewardDefinition reward = new ChapterRewardDefinition(
                Map.of("IRON_INGOT", 48, "COPPER_INGOT", 32, "COAL", 12, "TORCH", 16, "COOKED_BEEF", 24, "EXPERIENCE_BOTTLE", 24),
                List.of(
                        new RewardChoiceOption("c1_t10_tpa", 10, Map.of("TPA_COOLDOWN_COUPON", 1)),
                        new RewardChoiceOption("c1_t10_light", 10, Map.of("LANTERN", 8, "IRON_INGOT", 6)),
                        new RewardChoiceOption("c1_t10_food", 10, Map.of("COOKED_BEEF", 12))
                ),
                List.of(
                        new RewardChoiceOption("c1_t35_tpa", 35, Map.of("TPA_COOLDOWN_COUPON", 2)),
                        new RewardChoiceOption("c1_t35_patrol", 35, Map.of("IRON_INGOT", 16, "SHIELD", 1)),
                        new RewardChoiceOption("c1_t35_builder", 35, Map.of("LANTERN", 16, "TORCH", 32, "EXPERIENCE_BOTTLE", 16))
                ),
                "MEMENTO_CAMP_BANNER",
                "营地立足徽章（展示）",
                null,
                true, true, true
        );

        return new ChapterDefinition(
                1, "era1_c1_camp_foothold", 0, "营地立足",
                List.of(),
                List.of("c1_s1_report_in", "c1_s2_camp_setup", "c1_s3_perimeter_patrol"),
                goals, reward, false, false
        );
    }

    private static ChapterDefinition buildChapter2(String granarySiteRef) {
        List<GoalMetadata> goals = List.of(
                // Stage 1
                npcGoal("c2_npc_order", 1, 5, "npc_survivor_liaison", null, null),
                new GoalMetadata("c2_visit_dock_marker", 1, true, OperationKind.FIELD_NODE_VISIT, 1, 5,
                        null, null, null, Map.of(), List.of("landmark_p1_dock_barrel"),
                        null, null, null, null, null, null,
                        reconFilters(), List.of(), null),
                // Stage 2 (strict separation: crop block Material vs dropped item Material)
                new GoalMetadata("c2_harvest_wheat", 2, true, OperationKind.MATURE_CROP_HARVEST, 32, 13,
                        null, "WHEAT", "WHEAT", Map.of(), List.of(), null, null, null, null, null, null,
                        cropFilters(), List.of(), null),
                new GoalMetadata("c2_harvest_root_crops_potatoes", 2, true, OperationKind.MATURE_CROP_HARVEST, 16, 6,
                        "c2_harvest_root_crops", "POTATO", "POTATOES", Map.of(), List.of(), null, null, null, null, null, null,
                        cropFilters(), List.of(), null),
                new GoalMetadata("c2_harvest_root_crops_carrots", 2, true, OperationKind.MATURE_CROP_HARVEST, 16, 6,
                        "c2_harvest_root_crops", "CARROT", "CARROTS", Map.of(), List.of(), null, null, null, null, null, null,
                        cropFilters(), List.of(), null),
                deliverGoal("c2_deliver_rations_bread", 2, true, 6, "c2_deliver_rations", "BREAD", 24),
                deliverGoal("c2_deliver_rations_baked_potato", 2, true, 6, "c2_deliver_rations", "BAKED_POTATO", 24),
                deliverGoal("c2_deliver_rations_cooked_beef", 2, true, 8, "c2_deliver_rations", "COOKED_BEEF", 16),
                // Stage 3
                new GoalMetadata("c2_verify_granary_blocks", 3, true, OperationKind.FACILITY_VERIFY, 1, 10,
                        null, null, null,
                        Map.of("BARREL", 2, "COMPOSTER", 1, "FURNACE", 1),
                        List.of(granarySiteRef), null, null, null, null, null, null,
                        facilityFilters(true, false, false), List.of(), null),
                deliverGoal("c2_deliver_crates_barrel", 3, true, 4, "c2_deliver_crates", "BARREL", 2),
                deliverGoal("c2_deliver_crates_oak_planks", 3, true, 3, "c2_deliver_crates", "OAK_PLANKS", 24),
                deliverGoal("c2_deliver_crates_torch", 3, true, 3, "c2_deliver_crates", "TORCH", 16),
                // Stage 4
                new GoalMetadata("c2_granary_clear", 4, true, OperationKind.VALID_COMBAT_KILL, 12, 15,
                        null, null, null, Map.of(), List.of(), null, null, null, null, null, null,
                        combatFilters(false, false), List.of(), null),
                npcGoal("c2_granary_accept", 4, 10, "npc_survivor_liaison", null, null),
                // Optional
                deliverGoal("c2_opt_seed_vault_wheat_seeds", 1, false, 0, "c2_opt_seed_vault", "WHEAT_SEEDS", 8),
                deliverGoal("c2_opt_seed_vault_beetroot_seeds", 1, false, 0, "c2_opt_seed_vault", "BEETROOT_SEEDS", 8),
                deliverGoal("c2_opt_seed_vault_potato", 1, false, 0, "c2_opt_seed_vault", "POTATO", 8),
                deliverGoal("c2_opt_seed_vault_carrot", 1, false, 0, "c2_opt_seed_vault", "CARROT", 8)
        );

        ChapterRewardDefinition reward = new ChapterRewardDefinition(
                Map.of("IRON_INGOT", 24, "COAL", 32, "COOKED_CHICKEN", 40, "BONE_MEAL", 16, "TORCH", 12, "EXPERIENCE_BOTTLE", 24),
                List.of(
                        new RewardChoiceOption("c2_t10_tpa", 10, Map.of("TPA_COOLDOWN_COUPON", 1)),
                        new RewardChoiceOption("c2_t10_farm", 10, Map.of("BONE_MEAL", 12, "WATER_BUCKET", 1)),
                        new RewardChoiceOption("c2_t10_food", 10, Map.of("COOKED_CHICKEN", 12))
                ),
                List.of(
                        new RewardChoiceOption("c2_t35_tpa", 35, Map.of("TPA_COOLDOWN_COUPON", 2)),
                        new RewardChoiceOption("c2_t35_eng", 35, Map.of("HOPPER", 2, "BARREL", 4)),
                        new RewardChoiceOption("c2_t35_harvest", 35, Map.of("BONE_MEAL", 32, "COOKED_CHICKEN", 24, "EXPERIENCE_BOTTLE", 16))
                ),
                "MEMENTO_GRANARY_BANNER",
                "粮仓配给点资格与粮仓旗帜（展示）",
                null,
                true, true, true
        );

        return new ChapterDefinition(
                2, "era1_c2_survivor_granary", 0, "幸存者粮仓",
                List.of(1),
                List.of("c2_s1_dock_and_order", "c2_s2_farm_and_process", "c2_s3_granary_verify", "c2_s4_supply_dispatch"),
                goals, reward, false, false
        );
    }

    private static ChapterDefinition buildChapter3(String medicNpcRef, String triageReconRef, String triageSiteRef) {
        OneOfTrack medTrack = new OneOfTrack(
                "c3_track_a_medical",
                OperationKind.MEDICAL_EFFECTIVE_USE,
                16, 3, 40,
                new GoalFilters(false, false, false, false, false, false,
                        List.of(), false, false, false, false, false, false, false, false, false, false,
                        List.of("bandage", "antibiotics", "z_antidote"))
        );
        OneOfTrack killTrack = new OneOfTrack(
                "c3_track_b_clear",
                OperationKind.VALID_COMBAT_KILL,
                3, 16, 40,
                combatFilters(true, true)
        );

        List<GoalMetadata> goals = List.of(
                // Stage 1
                npcGoal("c3_npc_brief", 1, 5, medicNpcRef, null, null),
                new GoalMetadata("c3_triage_recon", 1, true, OperationKind.FIELD_NODE_VISIT, 1, 5,
                        null, null, null, Map.of(), List.of(triageReconRef),
                        null, null, null, null, null, null,
                        reconFilters(), List.of(), null),
                // Stage 2
                deliverGoal("c3_deliver_dressings_paper", 2, true, 5, "c3_deliver_dressings", "PAPER", 24),
                deliverGoal("c3_deliver_dressings_glass_bottle", 2, true, 6, "c3_deliver_dressings", "GLASS_BOTTLE", 12),
                deliverGoal("c3_deliver_dressings_white_wool", 2, true, 4, "c3_deliver_dressings", "WHITE_WOOL", 4),
                deliverGoal("c3_deliver_reagents_glistering_melon_slice", 2, true, 7, "c3_deliver_reagents", "GLISTERING_MELON_SLICE", 2),
                deliverGoal("c3_deliver_reagents_honey_bottle", 2, true, 3, "c3_deliver_reagents", "HONEY_BOTTLE", 1),
                // Stage 3: normalized target 48 (medical=16, kill=3), mandatory weight 40
                new GoalMetadata("c3_rescue_group", 3, true, OperationKind.ADAPTER_ONE_OF_GROUP, 48, 40,
                        null, null, null, Map.of(), List.of(), null, null, null, null, null, null,
                        GoalFilters.none(),
                        List.of(medTrack, killTrack),
                        "STRICT_LEDGER_HYBRID_BLOCKER: SeasonLedger cannot mix side-effect 'medicine' and observation 'kill' in one GoalSpec without narrow core extension"),
                // Stage 4
                new GoalMetadata("c3_verify_triage", 4, true, OperationKind.FACILITY_VERIFY, 1, 10,
                        null, null, null,
                        Map.of("CRAFTING_TABLE", 1, "CAMPFIRE", 1, "WHITE_BED", 1),
                        List.of(triageSiteRef), null, null, null, null, null, null,
                        facilityFilters(false, false, false), List.of(), null),
                deliverGoal("c3_deliver_seal_kit_paper", 4, true, 2, "c3_deliver_seal_kit", "PAPER", 8),
                deliverGoal("c3_deliver_seal_kit_glistering_melon_slice", 4, true, 3, "c3_deliver_seal_kit", "GLISTERING_MELON_SLICE", 1),
                npcGoal("c3_medic_signoff", 4, 10, medicNpcRef, null, null),
                // Optional (DRAFT FIX: missing target fixed to target=1)
                new GoalMetadata("c3_opt_variant_sample", 1, false, OperationKind.VALID_COMBAT_KILL, 1, 0,
                        null, null, null, Map.of(), List.of(), null, null, null, null, null, null,
                        new GoalFilters(true, true, true, true, true, false,
                                List.of("NURSE", "SPITTER"), false, false, false,
                                false, false, false, false, false, false, false, List.of()),
                        List.of(), null)
        );

        ChapterRewardDefinition reward = new ChapterRewardDefinition(
                Map.of("IRON_INGOT", 32, "GOLD_INGOT", 12, "GLASS_BOTTLE", 8, "SUGAR", 8, "COOKED_BEEF", 24, "EXPERIENCE_BOTTLE", 32),
                List.of(
                        new RewardChoiceOption("c3_t10_tpa", 10, Map.of("TPA_COOLDOWN_COUPON", 1)),
                        new RewardChoiceOption("c3_t10_med", 10, Map.of("PAPER", 12, "COOKED_BEEF", 10))
                ),
                List.of(
                        new RewardChoiceOption("c3_t35_tpa", 35, Map.of("TPA_COOLDOWN_COUPON", 2)),
                        new RewardChoiceOption("c3_t35_guard", 35, Map.of("IRON_INGOT", 12, "GOLDEN_APPLE", 2)),
                        new RewardChoiceOption("c3_t35_medkit", 35, Map.of("GOLDEN_APPLE", 3, "GLASS_BOTTLE", 16, "SUGAR", 16))
                ),
                "MEMENTO_RESCUE_MEDAL",
                "救援队勋章（展示）",
                null,
                true, true, true
        );

        return new ChapterDefinition(
                3, "era1_c3_field_rescue", 0, "战地救援",
                List.of(2),
                List.of("c3_s1_medic_brief", "c3_s2_med_prep", "c3_s3_active_rescue", "c3_s4_triage_accept"),
                goals, reward, false, false
        );
    }

    private static ChapterDefinition buildChapter4(String relayFacilitySiteRef, Map<String, Integer> relayComponents) {
        List<GoalMetadata> goals = List.of(
                // Stage 1
                npcGoal("c4_npc_start", 1, 5, "npc_signal_terminal", null, null),
                new GoalMetadata("c4_recon_nodes", 1, true, OperationKind.FIELD_NODE_VISIT, 3, 15,
                        null, null, null, Map.of(),
                        List.of("landmark_p1_dock_barrel", "landmark_p1_east_camp_a", "landmark_p1_east_camp_b"),
                        null, null, null, null, null, null,
                        reconFilters(), List.of(), null),
                // Stage 2
                deliverGoal("c4_deliver_parts_copper_ingot", 2, true, 4, "c4_deliver_parts", "COPPER_INGOT", 24),
                deliverGoal("c4_deliver_parts_redstone", 2, true, 4, "c4_deliver_parts", "REDSTONE", 24),
                deliverGoal("c4_deliver_parts_iron_ingot", 2, true, 4, "c4_deliver_parts", "IRON_INGOT", 20),
                deliverGoal("c4_deliver_parts_glass", 2, true, 1, "c4_deliver_parts", "GLASS", 16),
                deliverGoal("c4_deliver_parts_torch", 2, true, 2, "c4_deliver_parts", "TORCH", 24),
                // C4 facility intentionally unresolved in production candidate (no components & TBD site)
                new GoalMetadata("c4_verify_relay_facility", 2, true, OperationKind.FACILITY_VERIFY, 1, 5,
                        null, null, null,
                        relayComponents,
                        List.of(relayFacilitySiteRef),
                        null, null, null, null, false, null,
                        facilityFilters(true, false, true), List.of(), null),
                new GoalMetadata("c4_team_furnace_order", 2, true, OperationKind.TEAM_PRODUCTION_ORDER, 1, 5,
                        null, null, null, Map.of(), List.of(),
                        "ELECTRIC_FURNACE", null, null, null, null, null,
                        new GoalFilters(false, false, false, false, false, false,
                                List.of(), false, false, false, false, false, false, false, true, false, false, List.of()),
                        List.of(), null),
                // Stage 3
                new GoalMetadata("c4_defense_hold", 3, true, OperationKind.CONTROLLED_DEFENSE_EVENT, 1, 40,
                        null, null, null, Map.of(), List.of(),
                        null,
                        "io.wasteland.progression.api.RegionSpawnBudget",
                        "wastelandprogression:defense_event",
                        null, null, null,
                        new GoalFilters(false, false, false, false, false, false,
                                List.of(), false, false, false, false, false, false, false, false, false, false, List.of()),
                        List.of(), null),
                // Stage 4
                npcGoal("c4_confirm_outpost", 4, 15, "npc_signal_terminal",
                        "ERA1_EMERGENCY_SIGNAL_OUTPOST_COMPLETE", false),
                // Optional (DRAFT FIX: attached to Stage 3 defense, NOT Stage 1!)
                new GoalMetadata("c4_opt_zero_core_damage", 3, false, OperationKind.DEFENSE_BONUS_CONDITION, 1, 0,
                        null, null, null, Map.of(), List.of(),
                        null, null, null, null, null, "zero_core_damage",
                        GoalFilters.none(), List.of(), null)
        );

        ChapterRewardDefinition reward = new ChapterRewardDefinition(
                Map.of("IRON_INGOT", 16, "COPPER_INGOT", 16, "REDSTONE", 16, "GOLD_INGOT", 16, "COOKED_BEEF", 32, "EXPERIENCE_BOTTLE", 40, "TORCH", 16),
                List.of(
                        new RewardChoiceOption("c4_t10_tpa", 10, Map.of("TPA_COOLDOWN_COUPON", 1)),
                        new RewardChoiceOption("c4_t10_light", 10, Map.of("LANTERN", 12, "REDSTONE", 8))
                ),
                List.of(
                        new RewardChoiceOption("c4_t35_tpa", 35, Map.of("TPA_COOLDOWN_COUPON", 2)),
                        new RewardChoiceOption("c4_t35_eng", 35, Map.of("IRON_INGOT", 16, "COPPER_INGOT", 16)),
                        new RewardChoiceOption("c4_t35_relay", 35, Map.of("GOLD_INGOT", 12, "REDSTONE", 24, "EXPERIENCE_BOTTLE", 24))
                ),
                "MEMENTO_ERA1_MONUMENT",
                "时代 I 纪念碑铭刻",
                new EraRankCoordCouponPolicy(3, 1, 1, false),
                true, true, true
        );

        return new ChapterDefinition(
                4, "era1_c4_first_signal", 0, "第一束信号（独立应急哨点）",
                List.of(3),
                List.of("c4_s1_emergency_recon", "c4_s2_relay_prep", "c4_s3_outpost_defense", "c4_s4_emergency_beacon_confirm"),
                goals, reward, false, false
        );
    }
}
