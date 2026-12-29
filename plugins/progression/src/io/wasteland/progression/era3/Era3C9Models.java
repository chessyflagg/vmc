package io.wasteland.progression.era3;

import io.wasteland.progression.fullseason.FullSeasonJson;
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
 * Immutable, pure-Java models for the isolated Era III Chapter 9 ("工业化生产").
 *
 * <p>All goals, targets, weights, native machine ids, site refs and restrictions are pinned from
 * {@code C9-CANONICAL-SOURCE.json}, the normalized signature input produced by {@code FullSeasonCompiler}.
 * C9 uses its own frozen format ({@value #FORMAT_VERSION}) so C1-C8 formats, hashes and bindings remain
 * byte-for-byte untouched. No second ledger is introduced.
 *
 * <p>Physical coordinates / NPC identity that the canonical candidate leaves unresolved (the engineer NPC)
 * are supplied ONLY through the explicit {@link Era3C9SiteFixture}. The hub site is pinned to the canonical
 * {@code candidate_w1_west_hub} coordinates (-53/76/34) and must equal the already frozen C6 hub site.
 */
public final class Era3C9Models {
    private Era3C9Models() {}

    public static final int CHAPTER_ID = 9;
    /** FrozenChapterRules requires era == (chapterId - 1) / 4 == 2 (Era III). */
    public static final int ERA = 2;
    public static final String FORMAT_VERSION = "era3-c9-chapter-json/v1";
    public static final String MODE_TEST_ONLY_SYNTHETIC = "TEST_ONLY_SYNTHETIC";
    public static final String REQUIRED_WORLD = "wasteland";
    public static final String SOURCE_SEASON_ID = "p3_full_season_candidate";
    public static final String MANIFEST_VERSION = "p3-full-rev1-normalized";
    public static final String CHAPTER_CODE = "era3_c9_industrial_production";
    public static final String CHAPTER_TITLE = "工业化生产";
    public static final int SOURCE_SCHEMA_VERSION = 2;
    public static final int LEDGER_SCHEMA_VERSION = 1;
    public static final String SOURCE_SIGNATURE_FORMAT = "full-season-chapter-canonical-json-sha256/v1";

    /** Unique site refs referenced by C9 canonical goals (exactly two). */
    public static final String ENGINEER_SITE_ID = "TBD_FIELD_SURVEY_ENGINEER_NPC";
    public static final String HUB_SITE_ID = "candidate_w1_west_hub";

    /** Player-facing frozen labels deliberately contain no TBD / candidate / TEST markers. */
    public static final String ENGINEER_DISPLAY = "营地工程师";
    public static final String HUB_DISPLAY = "西部公用营地";

    /** Frozen canonical candidate_w1_west_hub coordinates (must match the frozen C6 hub). */
    public static final double HUB_X = -53.0;
    public static final double HUB_Y = 76.0;
    public static final double HUB_Z = 34.0;

    public static final String GOAL_NPC_BRIEF = "c9_npc_brief";
    public static final String GOAL_VERIFY_INDUSTRIAL_LINE = "c9_verify_industrial_line";
    public static final String GOAL_DELIVER_IRON_INGOT = "c9_deliver_iron_ingot";
    public static final String GOAL_DELIVER_COPPER_INGOT = "c9_deliver_copper_ingot";
    public static final String GOAL_DELIVER_GOLD_INGOT = "c9_deliver_gold_ingot";
    public static final String GOAL_DELIVER_REDSTONE = "c9_deliver_redstone";
    public static final String GOAL_TEAM_WASHER_ORDER = "c9_team_washer_order";
    public static final String GOAL_TEAM_INGOT_FACTORY_ORDER = "c9_team_ingot_factory_order";
    public static final String GOAL_DELIVER_COAL_BATCH = "c9_deliver_coal_batch";
    public static final String GOAL_CHAIN_SIGNOFF = "c9_chain_signoff";
    public static final String GOAL_OPT_OIL_PUMP_VERIFY = "c9_opt_oil_pump_verify";

    public static final String MACHINE_ENERGY_REGULATOR = "ENERGY_REGULATOR";
    public static final String MACHINE_ELECTRIC_DUST_WASHER = "ELECTRIC_DUST_WASHER";
    public static final String MACHINE_ELECTRIC_INGOT_FACTORY = "ELECTRIC_INGOT_FACTORY";
    public static final String MACHINE_OIL_PUMP = "OIL_PUMP";
    public static final String EVENT_SOURCE = "AsyncMachineOperationFinishEvent";
    public static final String MILESTONE_INDUSTRIAL_LINE_COMPLETE = "ERA3_INDUSTRIAL_LINE_COMPLETE";

    public static final int MAX_TEAM_MEMBERS = 64;
    public static final int MAX_PENDING_MACHINE_SNAPSHOTS = 128;
    public static final int MAX_RECIPE_ITEMS = 16;
    public static final int MAX_ITEM_AMOUNT = 4096;

    public static final List<String> STAGE_IDS = List.of(
            "c9_s1_supply_brief",
            "c9_s2_batch_materials",
            "c9_s3_industrial_orders",
            "c9_s4_chain_accept");

    /** Operation kinds actually used by C9, mapped to the existing ledger GoalSpec kind vocabulary. */
    public enum GoalOperation {
        NPC_INTERACT("visit"),
        DELIVER("donate"),
        FACILITY_VERIFY("sfplace"),
        TEAM_PRODUCTION_ORDER("team_order");

        private final String ledgerKind;

        GoalOperation(String ledgerKind) {
            this.ledgerKind = ledgerKind;
        }

        public String ledgerKind() {
            return ledgerKind;
        }
    }

    /** Frozen synthetic site (explicitly injected; never a TBD placeholder presented as real coordinates). */
    public record C9Site(String refId, String displayName, String worldName, double x, double y, double z) {
        public C9Site {
            refId = refId == null ? "" : refId.trim();
            displayName = displayName == null ? "" : displayName.trim();
            worldName = worldName == null ? "" : worldName.trim();
        }

        public String canonicalKey() {
            return refId + "|" + displayName + "|" + worldName + "|" + Double.toString(x)
                    + "|" + Double.toString(y) + "|" + Double.toString(z);
        }
    }

    /** Frozen goal-level restriction fields from C9 canonical; every field is serialized even when false. */
    public record C9Restrictions(
            boolean allowExistingFacilityVerify,
            boolean verifyAllAtomicReadOnly,
            boolean noGuessedPersonalOwner) {

        public static final C9Restrictions NONE = new C9Restrictions(false, false, false);

        public String canonicalKey() {
            return allowExistingFacilityVerify + "|" + verifyAllAtomicReadOnly + "|" + noGuessedPersonalOwner;
        }
    }

    /** One C9 goal frozen from canonical source: stage, weight, target, native machine, sites, restrictions. */
    public record C9Goal(
            String goalId,
            int stageIndex,
            boolean mandatory,
            GoalOperation operationKind,
            int target,
            int weightPct,
            String parentDisplayGroup,
            String itemMaterial,
            String slimefunMachineId,
            List<String> slimefunComponents,
            List<String> siteRefs,
            String milestoneEffect,
            String eventSource,
            C9Restrictions restrictions) {

        public C9Goal {
            goalId = goalId == null ? "" : goalId.trim();
            slimefunComponents = slimefunComponents == null ? List.of() : List.copyOf(slimefunComponents);
            siteRefs = siteRefs == null ? List.of() : List.copyOf(siteRefs);
            restrictions = restrictions == null ? C9Restrictions.NONE : restrictions;
        }

        public GoalSpec toGoalSpec() {
            return new GoalSpec(goalId, stageIndex, mandatory, operationKind.ledgerKind(), target, weightPct);
        }

        public String canonicalKey() {
            return goalId + "|" + stageIndex + "|" + mandatory + "|" + operationKind.name()
                    + "|" + target + "|" + weightPct
                    + "|" + (parentDisplayGroup == null ? "-" : parentDisplayGroup)
                    + "|" + (itemMaterial == null ? "-" : itemMaterial)
                    + "|" + (slimefunMachineId == null ? "-" : slimefunMachineId)
                    + "|" + String.join("+", slimefunComponents)
                    + "|" + String.join("+", siteRefs)
                    + "|" + (milestoneEffect == null ? "-" : milestoneEffect)
                    + "|" + (eventSource == null ? "-" : eventSource)
                    + "|" + restrictions.canonicalKey();
        }
    }

    /**
     * Complete immutable C9 frozen chapter content persisted inside the existing SeasonLedger binding.
     * The candidate reward definition is retained ONLY as read-only {@code sourceRewardDefinition};
     * the active core {@code sharedPool} is always empty and no active root {@code rewardDefinition}
     * is serialized. No reward is granted by this slice.
     */
    public record Era3C9Content(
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
            String engineerNpcId,
            UUID engineerNpcUuid,
            List<String> stageIds,
            Map<String, C9Site> sites,
            List<C9Goal> goals,
            String sourceChapterCanonicalJson,
            String sourceSignatureInputCanonicalJson,
            Map<String, Object> sourceRewardDefinition) {

        @SuppressWarnings("unchecked")
        public Era3C9Content {
            stageIds = stageIds == null ? List.of() : List.copyOf(stageIds);
            sites = sites == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(sites));
            goals = goals == null ? List.of() : List.copyOf(goals);
            Object copy = sourceRewardDefinition == null
                    ? new TreeMap<String, Object>()
                    : FullSeasonJson.deepCopy(sourceRewardDefinition);
            sourceRewardDefinition = copy instanceof Map<?, ?> m
                    ? Collections.unmodifiableMap((Map<String, Object>) m)
                    : Map.of();
        }
    }

    /** Compile result: ledger-ready frozen rules plus the reviewable canonical frozen content. */
    public record CompiledC9(
            FrozenChapterRules frozenRules,
            Era3C9Content content,
            String contentSignature,
            String sourceCanonicalSignature,
            String canonicalJson) {
        public CompiledC9 {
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

    public static boolean validItemToken(String token) {
        if (token == null) return false;
        String raw = token.trim();
        if (raw.isEmpty() || raw.length() > 96 || !raw.matches("(?i)(?:SF:)?[A-Z0-9_]+")) return false;
        String upper = raw.toUpperCase(Locale.ROOT);
        String tail = upper.contains(":") ? upper.substring(upper.lastIndexOf(':') + 1) : upper;
        return !tail.isEmpty() && !isAirLike(tail);
    }
}
