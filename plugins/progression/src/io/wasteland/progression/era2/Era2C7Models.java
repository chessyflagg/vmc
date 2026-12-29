package io.wasteland.progression.era2;

import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.season.SeasonModels;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Immutable, pure-Java models for the isolated Era II Chapter 7 (C7: Artisans and Medics).
 *
 * <p>All ids, targets, weights, tracks, site refs and restrictions are pinned from the real
 * {@code C7-CANONICAL-SOURCE.json} produced by {@code FullSeasonCompiler}. C7 uses its own frozen format
 * identity so C1-C6 formats, hashes and bindings remain untouched. No second ledger is introduced: the
 * hybrid rescue group maps onto the existing {@link SeasonModels#HYBRID_RESCUE_KIND} ledger contract.
 *
 * <p>All physical coordinates are injected explicitly through {@link Era2C7SiteFixture}; candidate
 * {@code TBD_FIELD_SURVEY} / {@code CANDIDATE_NOT_AUTHORIZED} entries are never treated as authorized
 * placement coordinates.
 */
public final class Era2C7Models {
    private Era2C7Models() {}

    public static final int CHAPTER_ID = 7;
    public static final int ERA = 1;
    public static final String FORMAT_VERSION = "era2-c7-chapter-json/v1";
    public static final String MODE_TEST_ONLY_SYNTHETIC = "TEST_ONLY_SYNTHETIC";
    /** P3-109 production canonical mode (real configured sites/facilities frozen from the verified candidate). */
    public static final String MODE_PRODUCTION_CANONICAL = "PRODUCTION_CANONICAL";
    public static final String REQUIRED_WORLD = "wasteland";
    public static final String SOURCE_SEASON_ID = "p3_full_season_candidate";
    public static final String MANIFEST_VERSION = "p3-full-rev1-normalized";
    public static final String CHAPTER_CODE = "era2_c7_artisans_and_medics";
    public static final String CHAPTER_TITLE = "工匠与医疗队";
    public static final int SOURCE_SCHEMA_VERSION = 2;
    public static final int LEDGER_SCHEMA_VERSION = 1;
    public static final String SOURCE_SIGNATURE_FORMAT = "full-season-chapter-canonical-json-sha256/v1";

    /** Unique site refs referenced by C7. All coordinates come only from the explicit QA fixture. */
    public static final String MEDIC_SITE_ID = "TBD_FIELD_SURVEY_MEDIC_NPC";
    public static final String HUB_SITE_ID = "candidate_w1_west_hub";
    public static final String EAST_CAMP_A_SITE_ID = "landmark_p1_east_camp_a";

    /** Player-facing frozen labels deliberately contain no TBD / candidate / TEST markers. */
    public static final String MEDIC_DISPLAY = "战地医官";
    public static final String HUB_DISPLAY = "西部公用营地";
    public static final String EAST_CAMP_A_DISPLAY = "既有P1东营地A";

    public static final String GOAL_NPC_BRIEF = "c7_npc_brief";
    public static final String GOAL_VISIT_EAST_CAMP_A = "c7_visit_east_camp_a";
    public static final String GOAL_DELIVER_PAPER = "c7_deliver_paper";
    public static final String GOAL_DELIVER_GLASS_BOTTLE = "c7_deliver_glass_bottle";
    public static final String GOAL_DELIVER_GLISTERING_MELON = "c7_deliver_glistering_melon";
    public static final String GOAL_DELIVER_HONEY_BOTTLE = "c7_deliver_honey_bottle";
    public static final String GOAL_DELIVER_IRON_INGOT = "c7_deliver_iron_ingot";
    public static final String GOAL_JOINT_RESCUE_GROUP = "c7_joint_rescue_group";
    public static final String GOAL_VERIFY_MEDIC_STATION = "c7_verify_medic_station";
    public static final String GOAL_JOINT_SIGNOFF = "c7_joint_signoff";
    public static final String GOAL_OPT_VARIANT_SAMPLE = "c7_opt_variant_sample";

    public static final String TRACK_A_MEDICAL = "c7_track_a_medical";
    public static final String TRACK_B_CLEAR = "c7_track_b_clear";
    public static final String MILESTONE_ARTISAN_MEDIC_COMPLETE = "ERA2_ARTISAN_MEDIC_COMPLETE";
    public static final String NPC_ROLE_MEDIC = "MEDIC";
    public static final String PARENT_MED_PREP = "c7_med_prep";
    public static final String PARENT_TOOL_PREP = "c7_tool_prep";
    public static final String HYBRID_LEDGER_BLOCKER_NOTE =
            "Same narrow SeasonLedger hybrid-goal extension as C3 c3_rescue_group (no second ledger)";

    public static final List<String> STAGE_IDS = List.of(
            "c7_s1_joint_brief",
            "c7_s2_med_and_tool_prep",
            "c7_s3_rescue_or_clear",
            "c7_s4_joint_handoff"
    );

    public static final int HYBRID_TARGET = 48;
    public static final int MEDICAL_CREDIT_PER_EVENT = 16;
    public static final int MEDICAL_MAX_EVENTS = 3;
    public static final int KILL_CREDIT_PER_EVENT = 3;
    public static final int KILL_MAX_EVENTS = 16;
    public static final int TRACK_MAX_WEIGHT_POINTS = 40;
    public static final List<String> MEDICINE_IDS = List.of("bandage", "antibiotics", "z_antidote");
    public static final List<String> PREFERRED_VARIANTS = List.of("NURSE", "SPITTER", "FROST");
    public static final Map<String, Integer> STATION_COMPONENTS = Collections.unmodifiableMap(
            new TreeMap<>(Map.of("BARREL", 1, "CRAFTING_TABLE", 1, "FURNACE", 1, "WHITE_BED", 1)));
    public static final List<String> DELIVERY_MATERIALS = List.of(
            "PAPER", "GLASS_BOTTLE", "GLISTERING_MELON_SLICE", "HONEY_BOTTLE", "IRON_INGOT");

    /** Operation kinds actually used by C7, mapped to the existing ledger GoalSpec kind vocabulary. */
    public enum GoalOperation {
        NPC_INTERACT("visit"),
        FIELD_NODE_VISIT("visit"),
        DELIVER("donate"),
        FACILITY_VERIFY("sfplace"),
        ADAPTER_ONE_OF_GROUP(SeasonModels.HYBRID_RESCUE_KIND),
        VALID_COMBAT_KILL("kill");

        private final String ledgerKind;

        GoalOperation(String ledgerKind) {
            this.ledgerKind = ledgerKind;
        }

        public String ledgerKind() {
            return ledgerKind;
        }
    }

    public enum TrackOperation {
        MEDICAL_EFFECTIVE_USE,
        VALID_COMBAT_KILL
    }

    /** Frozen synthetic site (explicitly injected; never a TBD placeholder presented as real coordinates). */
    public record C7Site(String refId, String displayName, String worldName, double x, double y, double z) {
        public C7Site {
            refId = refId == null ? "" : refId.trim();
            displayName = displayName == null ? "" : displayName.trim();
            worldName = worldName == null ? "" : worldName.trim();
        }

        public String canonicalKey() {
            return refId + "|" + displayName + "|" + worldName + "|" + Double.toString(x)
                    + "|" + Double.toString(y) + "|" + Double.toString(z);
        }
    }

    /** Frozen goal-level restriction booleans; every field is serialized even when false. */
    public record C7Restrictions(
            boolean disallowCoordCouponShortcut,
            boolean allowExistingFacilityVerify,
            boolean verifyAllAtomicReadOnly,
            boolean requireBloodMoonWait,
            boolean requirePlayerDamage,
            boolean excludeAutomatedDeath,
            boolean excludeDefenseEventMobs,
            boolean excludeTurnedZombie,
            boolean requireManagedZombie) {

        public static final C7Restrictions NONE = new C7Restrictions(
                false, false, false, false, false, false, false, false, false);

        public String canonicalKey() {
            return disallowCoordCouponShortcut + "|" + allowExistingFacilityVerify
                    + "|" + verifyAllAtomicReadOnly + "|" + requireBloodMoonWait
                    + "|" + requirePlayerDamage + "|" + excludeAutomatedDeath
                    + "|" + excludeDefenseEventMobs + "|" + excludeTurnedZombie
                    + "|" + requireManagedZombie;
        }
    }

    /** One frozen track of the C7 ADAPTER_ONE_OF_GROUP hybrid rescue goal. */
    public record C7Track(
            String trackId,
            TrackOperation operationKind,
            int creditPerEvent,
            int maxEvents,
            int maxWeightPoints,
            List<String> medicines,
            boolean noSelfHarm,
            boolean requireManagedZombie,
            boolean excludeTurnedZombie,
            boolean excludeDefenseEventMobs,
            boolean requirePlayerDamage,
            boolean excludeAutomatedDeath) {

        public C7Track {
            trackId = trackId == null ? "" : trackId.trim();
            medicines = medicines == null ? List.of() : List.copyOf(medicines);
        }

        public String canonicalKey() {
            return trackId + "|" + operationKind + "|" + creditPerEvent + "|" + maxEvents
                    + "|" + maxWeightPoints + "|" + String.join("+", medicines)
                    + "|" + noSelfHarm + "|" + requireManagedZombie + "|" + excludeTurnedZombie
                    + "|" + excludeDefenseEventMobs + "|" + requirePlayerDamage + "|" + excludeAutomatedDeath;
        }
    }

    /** One C7 goal frozen from the canonical source: stage, weight, target, tracks, sites, restrictions. */
    public record C7Goal(
            String goalId,
            int stageIndex,
            boolean mandatory,
            GoalOperation operationKind,
            int target,
            int weightPct,
            String parentDisplayGroup,
            String itemMaterial,
            Map<String, Integer> facilityComponents,
            List<String> siteRefs,
            String milestoneEffect,
            String npcRole,
            String ledgerBlockerNote,
            List<C7Track> oneOfTracks,
            List<String> preferredVariants,
            C7Restrictions restrictions) {

        public C7Goal {
            goalId = goalId == null ? "" : goalId.trim();
            facilityComponents = facilityComponents == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new TreeMap<>(facilityComponents));
            siteRefs = siteRefs == null ? List.of() : List.copyOf(siteRefs);
            oneOfTracks = oneOfTracks == null ? List.of() : List.copyOf(oneOfTracks);
            preferredVariants = preferredVariants == null ? List.of() : List.copyOf(preferredVariants);
            restrictions = restrictions == null ? C7Restrictions.NONE : restrictions;
        }

        public GoalSpec toGoalSpec() {
            return new GoalSpec(goalId, stageIndex, mandatory, operationKind.ledgerKind(), target, weightPct);
        }

        public C7Track track(TrackOperation operation) {
            for (C7Track t : oneOfTracks) if (t.operationKind() == operation) return t;
            return null;
        }

        public String canonicalKey() {
            StringBuilder facility = new StringBuilder();
            for (var e : new TreeMap<>(facilityComponents).entrySet()) {
                if (facility.length() > 0) facility.append('+');
                facility.append(e.getKey()).append('*').append(e.getValue());
            }
            StringBuilder tracks = new StringBuilder();
            for (C7Track t : oneOfTracks) {
                if (tracks.length() > 0) tracks.append(';');
                tracks.append(t.canonicalKey());
            }
            return goalId + "|" + stageIndex + "|" + mandatory + "|" + operationKind.name()
                    + "|" + target + "|" + weightPct + "|" + (parentDisplayGroup == null ? "-" : parentDisplayGroup)
                    + "|" + (itemMaterial == null ? "-" : itemMaterial)
                    + "|" + facility
                    + "|" + String.join("+", siteRefs)
                    + "|" + (milestoneEffect == null ? "-" : milestoneEffect)
                    + "|" + (npcRole == null ? "-" : npcRole)
                    + "|" + (ledgerBlockerNote == null ? "-" : ledgerBlockerNote)
                    + "|" + tracks
                    + "|" + String.join("+", preferredVariants)
                    + "|" + restrictions.canonicalKey();
        }
    }

    /**
     * Complete immutable C7 frozen chapter content persisted inside the existing SeasonLedger binding.
     * The candidate reward definition is retained ONLY as {@code sourceRewardDefinition} for review; the
     * active core {@code sharedPool} is always empty and no root {@code rewardDefinition} is serialized.
     */
    public record Era2C7Content(
            String formatVersion,
            String seasonId,
            String sourceSeasonId,
            int schemaVersion,
            int sourceSchemaVersion,
            String manifestVersion,
            String sourceManifestSignature,
            String sourceCanonicalSignature,
            String mode,
            String worldName,
            String medicNpcId,
            UUID medicNpcUuid,
            List<String> stageIds,
            Map<String, C7Site> sites,
            List<C7Goal> goals,
            String sourceChapterCanonicalJson,
            String sourceSignatureInputCanonicalJson,
            Map<String, Object> sourceRewardDefinition) {

        @SuppressWarnings("unchecked")
        public Era2C7Content {
            stageIds = stageIds == null ? List.of() : List.copyOf(stageIds);
            sites = sites == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new TreeMap<>(sites));
            goals = goals == null ? List.of() : List.copyOf(goals);
            Object copy = sourceRewardDefinition == null
                    ? new TreeMap<String, Object>()
                    : FullSeasonJson.deepCopy(sourceRewardDefinition);
            sourceRewardDefinition = copy instanceof Map<?, ?> m
                    ? Collections.unmodifiableMap((Map<String, Object>) m)
                    : Map.of();
        }
    }

    /** Compile result: ledger-ready frozen rules plus reviewable canonical frozen content. */
    public record CompiledC7(
            FrozenChapterRules frozenRules,
            Era2C7Content content,
            String contentSignature,
            String sourceCanonicalSignature,
            String canonicalJson) {
        public CompiledC7 {
            Objects.requireNonNull(frozenRules, "frozenRules");
            Objects.requireNonNull(content, "content");
            Objects.requireNonNull(contentSignature, "contentSignature");
            Objects.requireNonNull(sourceCanonicalSignature, "sourceCanonicalSignature");
            Objects.requireNonNull(canonicalJson, "canonicalJson");
        }
    }

    public static boolean isAirLike(String itemId) {
        if (itemId == null) return true;
        String norm = itemId.trim().toUpperCase(Locale.ROOT);
        return norm.isEmpty() || norm.equals("AIR") || norm.equals("CAVE_AIR") || norm.equals("VOID_AIR");
    }

    /** Strict vanilla block/material token: no custom/Slimefun namespace or metadata impersonation. */
    public static boolean validVanillaToken(String token) {
        if (token == null) return false;
        String raw = token.trim();
        if (raw.isEmpty() || raw.length() > 96 || !raw.matches("[A-Z][A-Z0-9_]+")) return false;
        if (raw.startsWith("SF_") || raw.startsWith("SLIMEFUN_")) return false;
        return !isAirLike(raw);
    }

    public static boolean validItemToken(String token) {
        if (token == null) return false;
        String raw = token.trim();
        if (raw.isEmpty() || raw.length() > 96 || !raw.matches("(?i)(?:SF:)?[A-Z0-9_]+")) return false;
        String upper = raw.toUpperCase(Locale.ROOT);
        String tail = upper.contains(":") ? upper.substring(upper.lastIndexOf(':') + 1) : upper;
        return !tail.isEmpty() && !isAirLike(tail);
    }
}
