package io.wasteland.progression.era2;

import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Immutable, pure-Java models for the isolated Era II Chapter 6 (C6: Light the Camp) catalog/gate slice.
 *
 * <p>This slice intentionally contains ONLY frozen models, strict compile/decode and the pure opening gate.
 * It adds no C6 runtime, no player action, no event/command/task execution and no reward delivery. C6 uses
 * its own frozen format identity so C1-C5 formats, hashes and bindings remain untouched.
 *
 * <p>All physical sites referenced by the real chapter are injected explicitly through
 * {@link Era2C6SiteFixture}; candidate {@code TBD_FIELD_SURVEY} / {@code CANDIDATE_NOT_AUTHORIZED} entries are
 * never treated as real coordinates.
 */
public final class Era2C6Models {
    private Era2C6Models() {}

    public static final int CHAPTER_ID = 6;
    public static final int ERA = 1;
    public static final String FORMAT_VERSION = "era2-c6-chapter-json/v1";
    public static final String MODE_TEST_ONLY_SYNTHETIC = "TEST_ONLY_SYNTHETIC";
    /** P3-109 production canonical mode (real configured sites/facilities frozen from the verified candidate). */
    public static final String MODE_PRODUCTION_CANONICAL = "PRODUCTION_CANONICAL";
    public static final String REQUIRED_WORLD = "wasteland";
    public static final String SOURCE_SEASON_ID = "p3_full_season_candidate";
    public static final String MANIFEST_VERSION = "p3-full-rev1-normalized";
    public static final String CHAPTER_CODE = "era2_c6_light_the_camp";
    public static final String CHAPTER_TITLE = "点亮营地";
    public static final int SOURCE_SCHEMA_VERSION = 2;
    public static final int LEDGER_SCHEMA_VERSION = 1;

    /** Unique site refs actually referenced by chapter 6. All coordinates come only from QA fixture. */
    public static final String ENGINEER_SITE_ID = "TBD_FIELD_SURVEY_ENGINEER_NPC";
    public static final String HUB_SITE_ID = "candidate_w1_west_hub";
    public static final String SIGNAL_TERMINAL_SITE_ID = "npc_signal_terminal";

    /** Player-facing frozen labels deliberately contain no TBD / candidate / TEST markers. */
    public static final String ENGINEER_DISPLAY = "营地工程师";
    public static final String HUB_DISPLAY = "营地供电枢纽";
    public static final String SIGNAL_TERMINAL_DISPLAY = "C4信号站终端";

    public static final String GOAL_NPC_BRIEF = "c6_npc_brief";
    public static final String GOAL_VISIT_HUB_TERMINAL = "c6_visit_hub_terminal";
    public static final String GOAL_DELIVER_COPPER_INGOT = "c6_deliver_copper_ingot";
    public static final String GOAL_DELIVER_REDSTONE = "c6_deliver_redstone";
    public static final String GOAL_DELIVER_GOLD_INGOT = "c6_deliver_gold_ingot";
    public static final String GOAL_DELIVER_LANTERN = "c6_deliver_lantern";
    public static final String GOAL_DELIVER_GLASS = "c6_deliver_glass";
    public static final String GOAL_VERIFY_POWER_HUB = "c6_verify_power_hub";
    public static final String GOAL_TEAM_COAL_GEN_ORDER = "c6_team_coal_gen_order";
    public static final String GOAL_PLACE_CAMP_LIGHTS = "c6_place_camp_lights";
    public static final String GOAL_PATROL_LIT_PERIMETER = "c6_patrol_lit_perimeter";
    public static final String GOAL_ENGINEER_SIGNOFF = "c6_engineer_signoff";
    public static final String GOAL_OPT_REDSTONE_LAMP_CHECK = "c6_opt_redstone_lamp_check";

    public static final String MACHINE_COAL_GENERATOR = "COAL_GENERATOR";
    public static final String MACHINE_ENERGY_REGULATOR = "ENERGY_REGULATOR";
    public static final String MACHINE_REDSTONE_LAMP = "REDSTONE_LAMP";
    public static final String EVENT_SOURCE = "AsyncMachineOperationFinishEvent";
    public static final String MILESTONE_POWER_HUB_COMPLETE = "ERA2_POWER_HUB_COMPLETE";
    public static final String DISCLOSURE_GATE_PUBLIC_OR_C4 = "REQUIRE_PUBLIC_OR_C4_UNLOCKED";

    public static final List<String> STAGE_IDS = List.of(
            "c6_s1_power_brief",
            "c6_s2_grid_supplies",
            "c6_s3_network_and_lighting",
            "c6_s4_perimeter_and_accept"
    );

    /** Operation kinds actually used by C6, mapped to the existing ledger GoalSpec kind vocabulary. */
    public enum GoalOperation {
        NPC_INTERACT("visit"),
        FIELD_NODE_VISIT("visit"),
        DELIVER("donate"),
        FACILITY_VERIFY("sfplace"),
        TEAM_PRODUCTION_ORDER("team_order"),
        PLACE_IN_REGISTERED_ZONE("place"),
        VALID_COMBAT_KILL("kill");

        private final String ledgerKind;

        GoalOperation(String ledgerKind) {
            this.ledgerKind = ledgerKind;
        }

        public String ledgerKind() {
            return ledgerKind;
        }
    }

    /** Frozen synthetic site (explicitly injected; never a TBD placeholder presented as real coordinates). */
    public record C6Site(String refId, String displayName, String worldName, double x, double y, double z) {
        public C6Site {
            refId = refId == null ? "" : refId.trim();
            displayName = displayName == null ? "" : displayName.trim();
            worldName = worldName == null ? "" : worldName.trim();
        }

        public String canonicalKey() {
            return refId + "|" + displayName + "|" + worldName + "|" + Double.toString(x)
                    + "|" + Double.toString(y) + "|" + Double.toString(z);
        }
    }

    /**
     * All explicit restrictions from the real chapter 6 goals. Booleans are frozen explicitly even when false,
     * and the disclosure gate is frozen as nullable text, so strict decoding requires every restriction field.
     */
    public record C6Restrictions(
            boolean disallowCoordCouponShortcut,
            String siteDisclosureGate,
            boolean hideBeforeDiscovery,
            boolean allowExistingFacilityVerify,
            boolean verifyAllAtomicReadOnly,
            boolean noGuessedPersonalOwner,
            boolean requirePlayerDamage,
            boolean excludeAutomatedDeath,
            boolean excludeDefenseEventMobs) {

        public static final C6Restrictions NONE = new C6Restrictions(
                false, null, false, false, false, false, false, false, false);

        public C6Restrictions {
            siteDisclosureGate = siteDisclosureGate == null ? null : siteDisclosureGate.trim();
        }

        public String canonicalKey() {
            return disallowCoordCouponShortcut + "|" + (siteDisclosureGate == null ? "-" : siteDisclosureGate)
                    + "|" + hideBeforeDiscovery + "|" + allowExistingFacilityVerify
                    + "|" + verifyAllAtomicReadOnly + "|" + noGuessedPersonalOwner
                    + "|" + requirePlayerDamage + "|" + excludeAutomatedDeath
                    + "|" + excludeDefenseEventMobs;
        }
    }

    /** One C6 goal frozen from the real chapter: stage, weight, target, items, machines, sites, restrictions. */
    public record C6Goal(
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
            Map<String, Integer> facilityComponents,
            List<String> siteRefs,
            String milestoneEffect,
            String eventSource,
            C6Restrictions restrictions) {

        public C6Goal {
            slimefunComponents = slimefunComponents == null ? List.of() : List.copyOf(slimefunComponents);
            facilityComponents = facilityComponents == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new TreeMap<>(facilityComponents));
            siteRefs = siteRefs == null ? List.of() : List.copyOf(siteRefs);
            restrictions = restrictions == null ? C6Restrictions.NONE : restrictions;
        }

        public GoalSpec toGoalSpec() {
            return new GoalSpec(goalId, stageIndex, mandatory, operationKind.ledgerKind(), target, weightPct);
        }

        public String canonicalKey() {
            StringBuilder facility = new StringBuilder();
            for (var e : new TreeMap<>(facilityComponents).entrySet()) {
                if (facility.length() > 0) facility.append('+');
                facility.append(e.getKey()).append('*').append(e.getValue());
            }
            return goalId + "|" + stageIndex + "|" + mandatory + "|" + operationKind.name()
                    + "|" + target + "|" + weightPct + "|" + (parentDisplayGroup == null ? "-" : parentDisplayGroup)
                    + "|" + (itemMaterial == null ? "-" : itemMaterial)
                    + "|" + (slimefunMachineId == null ? "-" : slimefunMachineId)
                    + "|" + String.join("+", slimefunComponents)
                    + "|" + facility
                    + "|" + String.join("+", siteRefs)
                    + "|" + (milestoneEffect == null ? "-" : milestoneEffect)
                    + "|" + (eventSource == null ? "-" : eventSource)
                    + "|" + restrictions.canonicalKey();
        }
    }

    /**
     * Complete immutable C6 frozen chapter content persisted inside the existing SeasonLedger binding.
     * The candidate reward definition is retained ONLY as {@code sourceRewardDefinition} for review; the
     * active core {@code sharedPool} is always empty and no root {@code rewardDefinition} is serialized.
     */
    public record Era2C6Content(
            String formatVersion,
            String seasonId,
            String sourceSeasonId,
            int schemaVersion,
            int sourceSchemaVersion,
            String manifestVersion,
            String sourceManifestSignature,
            String mode,
            String worldName,
            String engineerNpcId,
            List<String> stageIds,
            Map<String, C6Site> sites,
            List<C6Goal> goals,
            String sourceChapterCanonicalJson,
            Map<String, Object> sourceRewardDefinition) {

        @SuppressWarnings("unchecked")
        public Era2C6Content {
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

    /** Compile result: ledger-ready frozen rules plus the reviewable canonical frozen content. */
    public record CompiledC6(
            FrozenChapterRules frozenRules,
            Era2C6Content content,
            String contentSignature,
            String canonicalJson) {
        public CompiledC6 {
            Objects.requireNonNull(frozenRules, "frozenRules");
            Objects.requireNonNull(content, "content");
            Objects.requireNonNull(contentSignature, "contentSignature");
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
