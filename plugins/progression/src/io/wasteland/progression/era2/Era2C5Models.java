package io.wasteland.progression.era2;

import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Immutable, pure-Java models for the isolated Era II Chapter 5 (C5: Smelting Workshop) native slice.
 *
 * <p>These models deliberately live outside {@code Era1Models}/{@code Era1JsonLoader}: existing C1-C4
 * frozen JSON formats, signatures, reward pools and ledger bindings must remain byte-for-byte unchanged.
 * The C5 frozen content uses its own {@value #FORMAT_VERSION} format and freezes the candidate goals/stages
 * from {@code full-season-candidate.json}, while synthetic field/NPC coordinates are supplied explicitly by
 * Root via {@link Era2C5SiteFixture} and never read from TBD placeholders.
 */
public final class Era2C5Models {
    private Era2C5Models() {}

    public static final int CHAPTER_ID = 5;
    public static final int ERA = 1;
    public static final String FORMAT_VERSION = "era2-c5-chapter-json/v1";
    public static final String MODE_TEST_ONLY_SYNTHETIC = "TEST_ONLY_SYNTHETIC";
    /** P3-109 production canonical mode (real configured sites/facilities frozen from the verified candidate). */
    public static final String MODE_PRODUCTION_CANONICAL = "PRODUCTION_CANONICAL";
    public static final String REQUIRED_WORLD = "wasteland";
    public static final String CHAPTER_CODE = "era2_c5_smelting_workshop";
    public static final String CHAPTER_TITLE = "冶炼工坊";
    public static final String MANIFEST_VERSION = "p3-full-rev1-normalized";
    public static final int SOURCE_SCHEMA_VERSION = 2;
    public static final int LEDGER_SCHEMA_VERSION = 1;
    public static final int MAX_TEAM_MEMBERS = 64;
    public static final int MAX_PENDING_MACHINE_SNAPSHOTS = 128;
    public static final int MAX_RECIPE_ITEMS = 16;
    public static final int MAX_ITEM_AMOUNT = 4096;

    public static final String ENGINEER_SITE_ID = "TBD_FIELD_SURVEY_ENGINEER_NPC";
    public static final String WORKSHOP_SITE_ID = "candidate_w1_west_hub";
    public static final String ENGINEER_DISPLAY = "营地工程师";
    public static final String WORKSHOP_DISPLAY = "营地冶炼工坊";

    public static final String GOAL_NPC_BRIEF = "c5_npc_brief";
    public static final String GOAL_INSPECT_WORKSHOP_SITE = "c5_inspect_workshop_site";
    public static final String GOAL_DELIVER_IRON_INGOT = "c5_deliver_iron_ingot";
    public static final String GOAL_DELIVER_COPPER_INGOT = "c5_deliver_copper_ingot";
    public static final String GOAL_DELIVER_COAL = "c5_deliver_coal";
    public static final String GOAL_DELIVER_REDSTONE = "c5_deliver_redstone";
    public static final String GOAL_VERIFY_SMELT_RIG = "c5_verify_smelt_rig";
    public static final String GOAL_TEAM_FURNACE_BATCH = "c5_team_furnace_batch";
    public static final String GOAL_TEAM_GRINDER_BATCH = "c5_team_grinder_batch";
    public static final String GOAL_DELIVER_SMOOTH_STONE = "c5_deliver_smooth_stone";
    public static final String GOAL_WORKSHOP_SIGNOFF = "c5_workshop_signoff";
    public static final String GOAL_OPT_SOLAR_PANEL_VERIFY = "c5_opt_solar_panel_verify";

    public static final String MACHINE_ELECTRIC_FURNACE = "ELECTRIC_FURNACE";
    public static final String MACHINE_ELECTRIC_ORE_GRINDER = "ELECTRIC_ORE_GRINDER";
    public static final String MACHINE_COAL_GENERATOR = "COAL_GENERATOR";
    public static final String MACHINE_ENERGY_REGULATOR = "ENERGY_REGULATOR";
    public static final String MACHINE_SOLAR_GENERATOR = "SOLAR_GENERATOR";
    public static final String EVENT_SOURCE = "AsyncMachineOperationFinishEvent";

    public static final List<String> STAGE_IDS = List.of(
            "c5_s1_brief_and_survey",
            "c5_s2_rig_and_materials",
            "c5_s3_trial_production",
            "c5_s4_workshop_accept"
    );

    /** Operation kinds actually used by C5, mapped to the existing ledger GoalSpec kind vocabulary. */
    public enum GoalOperation {
        NPC_INTERACT("visit"),
        FIELD_NODE_VISIT("visit"),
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
    public record C5Site(String refId, String displayName, String worldName, double x, double y, double z) {
        public C5Site {
            refId = refId == null ? "" : refId.trim();
            displayName = displayName == null ? "" : displayName.trim();
            worldName = worldName == null ? "" : worldName.trim();
        }

        public String canonicalKey() {
            return refId + "|" + displayName + "|" + worldName + "|" + Double.toString(x)
                    + "|" + Double.toString(y) + "|" + Double.toString(z);
        }
    }

    /** One C5 goal frozen from the full-season candidate (stage, weight, target and operator semantics). */
    public record C5Goal(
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
            String eventSource) {

        public C5Goal {
            slimefunComponents = slimefunComponents == null ? List.of() : List.copyOf(slimefunComponents);
            siteRefs = siteRefs == null ? List.of() : List.copyOf(siteRefs);
        }

        public GoalSpec toGoalSpec() {
            return new GoalSpec(goalId, stageIndex, mandatory, operationKind.ledgerKind(), target, weightPct);
        }

        public String canonicalKey() {
            return goalId + "|" + stageIndex + "|" + mandatory + "|" + operationKind.name()
                    + "|" + target + "|" + weightPct + "|" + (parentDisplayGroup == null ? "-" : parentDisplayGroup)
                    + "|" + (itemMaterial == null ? "-" : itemMaterial)
                    + "|" + (slimefunMachineId == null ? "-" : slimefunMachineId)
                    + "|" + String.join("+", slimefunComponents)
                    + "|" + String.join("+", siteRefs)
                    + "|" + (milestoneEffect == null ? "-" : milestoneEffect)
                    + "|" + (eventSource == null ? "-" : eventSource);
        }
    }

    /** One immutable recipe item copied from a real machine operation; no live ItemStack is retained. */
    public record RecipeItem(String itemId, int amount) {
        public RecipeItem {
            itemId = itemId == null ? "" : itemId.trim().toUpperCase(Locale.ROOT);
        }

        public String canonicalKey() {
            return itemId + "*" + amount;
        }
    }

    /**
     * Immutable evidence copied from an async Slimefun machine finish event. It contains no Bukkit objects,
     * no player identity and no guessed operator. {@code eventToken} is only a deduplication nonce; it never
     * authorizes a grant by itself. {@code recipeInputs}/{@code recipeOutputs} must match a Root-verified
     * recipe in {@link C5RecipePolicy} before a goal may be credited.
     */
    public record C5MachineSnapshot(
            String worldName,
            int blockX,
            int blockY,
            int blockZ,
            String machineSlimefunId,
            String eventToken,
            long observedEpochMs,
            List<RecipeItem> recipeInputs,
            List<RecipeItem> recipeOutputs) {

        public C5MachineSnapshot {
            worldName = worldName == null ? "" : worldName.trim();
            machineSlimefunId = machineSlimefunId == null ? "" : machineSlimefunId.trim();
            eventToken = eventToken == null ? "" : eventToken.trim();
            recipeInputs = recipeInputs == null ? List.of() : List.copyOf(recipeInputs);
            recipeOutputs = recipeOutputs == null ? List.of() : List.copyOf(recipeOutputs);
        }

        public String facilityCoordKey() {
            return worldName + ":" + blockX + ":" + blockY + ":" + blockZ;
        }
    }

    /** Explicit team/facility registration used for machine-order attribution (never inferred from players). */
    public record C5MachineRegistration(
            String worldName,
            int x,
            int y,
            int z,
            String machineSlimefunId,
            String teamId,
            UUID teamRepresentative,
            Set<UUID> teamMembers) {

        public C5MachineRegistration {
            worldName = worldName == null ? "" : worldName.trim();
            machineSlimefunId = machineSlimefunId == null ? "" : machineSlimefunId.trim();
            teamId = teamId == null ? "" : teamId.trim();
            teamMembers = teamMembers == null
                    ? Set.of()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(teamMembers));
        }

        public String facilityKey() {
            return worldName + ":" + x + ":" + y + ":" + z;
        }
    }

    /** Complete immutable C5 frozen chapter content persisted inside the existing SeasonLedger binding. */
    public record Era2C5Content(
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
            Map<String, C5Site> sites,
            List<C5Goal> goals,
            String sourceChapterCanonicalJson,
            Map<String, Object> sourceRewardDefinition) {

        @SuppressWarnings("unchecked")
        public Era2C5Content {
            sites = sites == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new TreeMap<>(sites));
            goals = goals == null ? List.of() : List.copyOf(goals);
            Object copy = sourceRewardDefinition == null
                    ? new LinkedHashMap<String, Object>()
                    : FullSeasonJson.deepCopy(sourceRewardDefinition);
            sourceRewardDefinition = copy instanceof Map<?, ?> m
                    ? Collections.unmodifiableMap((Map<String, Object>) m)
                    : Map.of();
        }
    }

    /** Compile result: ledger-ready frozen rules plus the reviewable canonical frozen content. */
    public record CompiledC5(
            FrozenChapterRules frozenRules,
            Era2C5Content content,
            String contentSignature,
            String canonicalJson) {
        public CompiledC5 {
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

    /** Normalizes snapshot recipe items into an immutable sorted map; rejects empty/duplicate-invalid entries. */
    public static TreeMap<String, Integer> normalizeRecipeItems(List<RecipeItem> items) {
        TreeMap<String, Integer> out = new TreeMap<>();
        if (items == null) return out;
        for (RecipeItem item : items) {
            if (item == null || !validItemToken(item.itemId()) || item.amount() <= 0 || item.amount() > MAX_ITEM_AMOUNT) {
                throw new IllegalArgumentException("invalid recipe item");
            }
            String id = item.itemId().trim().toUpperCase(Locale.ROOT);
            long sum = (long) out.getOrDefault(id, 0) + item.amount();
            if (sum > MAX_ITEM_AMOUNT) throw new IllegalArgumentException("recipe item total too large");
            out.put(id, (int) sum);
        }
        return out;
    }

    public static List<RecipeItem> toRecipeItems(TreeMap<String, Integer> normalized) {
        List<RecipeItem> out = new ArrayList<>(normalized.size());
        for (var e : normalized.entrySet()) out.add(new RecipeItem(e.getKey(), e.getValue()));
        return List.copyOf(out);
    }
}
