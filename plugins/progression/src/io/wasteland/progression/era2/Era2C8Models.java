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
import java.util.UUID;

/**
 * Immutable, pure-Java models for the isolated Era II Chapter 8
 * ("第一条补给航线" / first supply route).
 *
 * <p>All goals, targets, weights, route checkpoints, voyage bounds, P1 old-signal-station binding
 * fields and reward archive content are pinned from {@code C8-CANONICAL-SOURCE.json}, which is the
 * real normalized signature input produced by {@code FullSeasonCompiler}. C8 uses its own frozen
 * format identity so C1-C7 formats, hashes and bindings remain untouched.
 *
 * <p>Physical coordinates that are not production-authorized (the P1 five-checkpoint water route,
 * the generator slot and the terminal NPC identity) are supplied only through the explicit
 * {@link Era2C8SiteFixture}; no guessed coordinate is ever derived by this class.
 */
public final class Era2C8Models {
    private Era2C8Models() {}

    public static final int CHAPTER_ID = 8;
    public static final int ERA = 1;
    public static final String FORMAT_VERSION = "era2-c8-chapter-json/v1";
    public static final String MODE_TEST_ONLY_SYNTHETIC = "TEST_ONLY_SYNTHETIC";
    /** P3-109 production canonical mode (real configured sites/facilities frozen from the verified candidate). */
    public static final String MODE_PRODUCTION_CANONICAL = "PRODUCTION_CANONICAL";
    public static final String REQUIRED_WORLD = "wasteland";
    public static final String SOURCE_SEASON_ID = "p3_full_season_candidate";
    public static final String MANIFEST_VERSION = "p3-full-rev1-normalized";
    public static final String CHAPTER_CODE = "era2_c8_first_supply_route";
    public static final String CHAPTER_TITLE = "第一条补给航线";
    public static final int SOURCE_SCHEMA_VERSION = 2;
    public static final int LEDGER_SCHEMA_VERSION = 1;
    public static final String SOURCE_SIGNATURE_FORMAT = "full-season-chapter-canonical-json-sha256/v1";

    /** Three site refs used by C8 canonical goals. */
    public static final String TERMINAL_SITE_ID = "npc_signal_terminal";
    public static final String ROUTE_SITE_ID = "p1_boat_route_5cp";
    public static final String GENERATOR_SITE_ID = "p1_generator_slot_39_72_36";

    public static final String TERMINAL_DISPLAY = "信号站终端（旧P1中心）";
    public static final String ROUTE_DISPLAY = "P1既有五点水域航线（未发现前隐藏，待水面与隔离复验）";
    public static final String GENERATOR_DISPLAY = "旧信号站指定发电机槽位（SOLAR_GENERATOR或COAL_GENERATOR）";

    /** Frozen P1 old_signal_station binding constants. */
    public static final String P1_REGION_ID = "old_signal_station";
    public static final int P1_CENTER_X = 36;
    public static final int P1_CENTER_Y = 72;
    public static final int P1_CENTER_Z = 36;
    public static final int P1_DISCOVER_RADIUS = 24;
    public static final int P1_ACTIVE_RADIUS = 56;
    public static final int P1_SAFE_RADIUS = 24;
    public static final int P1_PROTECTED_CORE_CX = 2;
    public static final int P1_PROTECTED_CORE_CZ = 2;
    public static final int P1_READONLY_SIGN_X = 36;
    public static final int P1_READONLY_SIGN_Y = 72;
    public static final int P1_READONLY_SIGN_Z = 37;

    /** Frozen physical anchors (all within old_signal_station / P1 surveyed positions). */
    public static final double TERMINAL_X = 36.5;
    public static final double TERMINAL_Y = 72.0;
    public static final double TERMINAL_Z = 36.5;
    public static final int ROUTE_X = 112;
    public static final int ROUTE_Y = 62;
    public static final int ROUTE_Z = 44;
    public static final int GENERATOR_X = 39;
    public static final int GENERATOR_Y = 72;
    public static final int GENERATOR_Z = 36;

    public static final List<String> ALLOWED_GENERATOR_IDS = List.of("SOLAR_GENERATOR", "COAL_GENERATOR");
    public static final String NPC_ROLE_SIGNAL_TERMINAL = "SIGNAL_TERMINAL";

    public static final String GOAL_NPC_START = "c8_npc_start";
    public static final String GOAL_VERIFY_P1_INVESTIGATED = "c8_verify_p1_investigated";
    public static final String GOAL_DELIVER_OAK_BOAT = "c8_deliver_oak_boat";
    public static final String GOAL_VERIFY_P1_REPAIRING = "c8_verify_p1_repairing";
    public static final String GOAL_BOAT_ROUTE_RUN = "c8_boat_route_run";
    public static final String GOAL_VOYAGE_WATER_CHUNKS = "c8_voyage_water_chunks";
    public static final String GOAL_SIGNAL_STATION_DEFENSE = "c8_signal_station_defense";
    public static final String GOAL_VERIFY_P1_SIGNAL_STATION = "c8_verify_p1_signal_station";
    public static final String GOAL_CONFIRM_SUPPLY_ROUTE = "c8_confirm_supply_route";
    public static final String GOAL_OPT_ZERO_CORE_DAMAGE = "c8_opt_zero_core_damage";

    public static final String MILESTONE_FIRST_SUPPLY_ROUTE_COMPLETE = "ERA2_FIRST_SUPPLY_ROUTE_COMPLETE";
    public static final String LEASE_SERVICE_REF = "io.wasteland.progression.api.RegionSpawnBudget";
    public static final String MOB_TAG_PDC = "wastelandprogression:defense_event";
    public static final String BONUS_ZERO_CORE_DAMAGE = "zero_core_damage";

    public static final String DELIVER_OAK_BOAT_NOTE =
            "Single new-season vessel prep delivery; does not duplicate P1 32 copper / 32 bread / 6 circuit / 4 battery";
    public static final String VOYAGE_WATER_CHUNKS_NOTE =
            "Bounded to native voyage x88..168, z28..132, y55..72";

    public static final List<String> STAGE_IDS = List.of(
            "c8_s1_discover_and_vessel",
            "c8_s2_native_repair_and_voyage",
            "c8_s3_route_defense",
            "c8_s4_p1_restore_confirm"
    );

    public static final List<String> P1_REQUIRED_INVESTIGATING = List.of(
            "INVESTIGATING", "REPAIRING", "RESTORED");
    public static final List<String> P1_REQUIRED_REPAIRING = List.of(
            "REPAIRING", "RESTORED");

    public static final int ROUTE_TIMEOUT_SECONDS = 600;
    public static final long ROUTE_MIN_INTERVAL_MS = 2_000L;
    public static final double ROUTE_MAX_JUMP_BLOCKS = 48.0;
    public static final double ROUTE_CORRIDOR_DEVIATION_BLOCKS = 48.0;

    /** Operation kinds actually used by C8, mapped to existing ledger GoalSpec kind vocabulary. */
    public enum GoalOperation {
        NPC_INTERACT("visit"),
        P1_REGION_STATE_CHECK("visit"),
        DELIVER("donate"),
        BOAT_ROUTE_RUN("voyage"),
        VOYAGE_WATER_CHUNKS("voyage"),
        CONTROLLED_DEFENSE_EVENT("visit"),
        FACILITY_VERIFY("sfplace"),
        DEFENSE_BONUS_CONDITION("visit");

        private final String ledgerKind;

        GoalOperation(String ledgerKind) {
            this.ledgerKind = ledgerKind;
        }

        public String ledgerKind() {
            return ledgerKind;
        }
    }

    /** Frozen synthetic site (explicitly injected; never a candidate coordinate silently promoted). */
    public record C8Site(String refId, String displayName, String worldName, double x, double y, double z) {
        public C8Site {
            refId = refId == null ? "" : refId.trim();
            displayName = displayName == null ? "" : displayName.trim();
            worldName = worldName == null ? "" : worldName.trim();
        }
    }

    /** One ordered P1 water-route checkpoint (x/y/z/r). */
    public record C8Checkpoint(int index, int x, int y, int z, int r) {}

    /** Explicit bounded native voyage box; only water movement inside this box can score. */
    public record C8VoyageBounds(int minX, int maxX, int minZ, int maxZ, int minY, int maxY) {}

    /** Frozen P1 five-checkpoint route and bounded voyage box from C8 canonical source. */
    public static final List<C8Checkpoint> ROUTE_CHECKPOINTS = List.of(
            new C8Checkpoint(0, 112, 62, 44, 8),
            new C8Checkpoint(1, 148, 62, 46, 10),
            new C8Checkpoint(2, 150, 62, 78, 10),
            new C8Checkpoint(3, 128, 62, 96, 10),
            new C8Checkpoint(4, 102, 62, 86, 10)
    );
    public static final C8VoyageBounds ROUTE_VOYAGE_BOUNDS = new C8VoyageBounds(88, 168, 28, 132, 55, 72);

    /**
     * One C8 goal frozen from canonical source. Every field is serialized explicitly, including
     * false/empty/null values, so frozen decode can reject field-level tampering.
     */
    public record C8Goal(
            String goalId,
            int stageIndex,
            boolean mandatory,
            GoalOperation operationKind,
            int target,
            int weightPct,
            List<String> siteRefs,
            String itemMaterial,
            String note,
            List<String> requiredStates,
            boolean noDirectSetState,
            boolean noDuplicateItemDebit,
            boolean allowBlockShips,
            boolean allowBoatSwap,
            boolean requireRealWater,
            boolean disallowCoordCouponShortcut,
            boolean hideBeforeDiscovery,
            String leaseServiceRef,
            String mobTagPdc,
            boolean blockedByDailyStationCd,
            boolean stackDailyRewardPool,
            List<String> slimefunComponentsAnyOf,
            boolean allowExistingFacilityVerify,
            boolean verifyAllAtomicReadOnly,
            boolean requireNativeRestoredAfterSafeDawn,
            boolean ifAlreadyRestoredVerifyOnly,
            String milestoneEffect,
            String bonusCondition) {

        public C8Goal {
            goalId = goalId == null ? "" : goalId.trim();
            siteRefs = siteRefs == null ? List.of() : List.copyOf(siteRefs);
            requiredStates = requiredStates == null ? List.of() : List.copyOf(requiredStates);
            slimefunComponentsAnyOf = slimefunComponentsAnyOf == null
                    ? List.of() : List.copyOf(slimefunComponentsAnyOf);
        }

        public GoalSpec toGoalSpec() {
            return new GoalSpec(goalId, stageIndex, mandatory, operationKind.ledgerKind(), target, weightPct);
        }

        public boolean acceptsP1State(String state) {
            return state != null && requiredStates.contains(state);
        }

        public boolean acceptsGeneratorId(String id) {
            return id != null && slimefunComponentsAnyOf.contains(id);
        }
    }

    /**
     * Complete immutable C8 frozen chapter content persisted inside the existing SeasonLedger binding.
     * The candidate reward definition is retained only as read-only {@code sourceRewardDefinition};
     * the active core {@code sharedPool} is always empty until a separate reward lock/review.
     */
    public record Era2C8Content(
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
            String terminalNpcId,
            UUID terminalNpcUuid,
            String terminalNpcRole,
            List<String> stageIds,
            Map<String, C8Site> sites,
            List<C8Goal> goals,
            List<C8Checkpoint> routeCheckpoints,
            C8VoyageBounds voyageBounds,
            String sourceChapterCanonicalJson,
            String sourceSignatureInputCanonicalJson,
            Map<String, Object> sourceRewardDefinition) {

        @SuppressWarnings("unchecked")
        public Era2C8Content {
            stageIds = stageIds == null ? List.of() : List.copyOf(stageIds);
            sites = sites == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(sites));
            goals = goals == null ? List.of() : List.copyOf(goals);
            routeCheckpoints = routeCheckpoints == null ? List.of() : List.copyOf(routeCheckpoints);
            Object copy = sourceRewardDefinition == null
                    ? new TreeMap<String, Object>()
                    : FullSeasonJson.deepCopy(sourceRewardDefinition);
            sourceRewardDefinition = copy instanceof Map<?, ?> m
                    ? Collections.unmodifiableMap((Map<String, Object>) m)
                    : Map.of();
        }
    }

    /** Compile result: ledger-ready frozen rules plus reviewable canonical frozen content. */
    public record CompiledC8(
            FrozenChapterRules frozenRules,
            Era2C8Content content,
            String contentSignature,
            String sourceCanonicalSignature,
            String canonicalJson) {
        public CompiledC8 {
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
