package io.wasteland.progression.later;

import io.wasteland.progression.Era2C8RouteBridge;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonModels.ChapterView;
import io.wasteland.progression.fullseason.FullSeasonModels.GoalView;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Small shared models for the later chapters C9-C16 (Era III / Era IV).
 *
 * <p>This layer is intentionally data-driven: one canonical archive per chapter plus a typed view over
 * the existing {@link GoalView}. It reuses the canonical {@code FullSeasonModels} vocabulary instead of
 * hand-writing eight near-duplicate schemas. The candidate reward definition is archived read-only and the
 * active {@link FrozenChapterRules#sharedPool()} is always empty.
 */
public final class LaterChapterModels {
    private LaterChapterModels() {}

    public static final int MIN_CHAPTER_ID = 9;
    public static final int MAX_CHAPTER_ID = 16;
    public static final String FORMAT_VERSION = "later-chapter-json/v1";
    public static final String MODE_TEST_ONLY_SYNTHETIC = "TEST_ONLY_SYNTHETIC";
    public static final String MODE_PRODUCTION_CANONICAL = "PRODUCTION_CANONICAL";
    public static final String REQUIRED_WORLD = "wasteland";
    public static final String SOURCE_SEASON_ID = "p3_full_season_candidate";
    public static final String MANIFEST_VERSION = "p3-full-rev1-normalized";
    public static final int SOURCE_SCHEMA_VERSION = 2;
    public static final int LEDGER_SCHEMA_VERSION = 1;
    public static final String SOURCE_SIGNATURE_FORMAT = "full-season-chapter-canonical-json-sha256/v1";
    public static final String EVENT_SOURCE_ASYNC_MACHINE = "AsyncMachineOperationFinishEvent";
    public static final String HUB_SITE_ID = "candidate_w1_west_hub";

    /** Pinned signatures from packets/CHAPTER-SIGNATURES.csv (never accept a re-signed candidate). */
    public static final Map<Integer, String> EXPECTED_SIGNATURES = Map.of(
            9, "bbd14282e393cb09476e2bd1d08aded4599f17670467822be8b024e1a091d381",
            10, "f90cd785238e18c3df912464ea6b66cf140c872b486938a3e7f347af96b74813",
            11, "3a88e74f04f2171eb0dc35d5c69764e12564b9745b46ddd882fe6e12e077d889",
            12, "4cc6d93cf8bc3d721eddb62bd34f60fcb698650bc61ad67f258d74fe4f44356b",
            13, "e2516793baf9e73c723119de9a090745705f075c3248d9ff3d770dd8c625c666",
            14, "589375757bc4c0eedb70aa331516b2aa03f90cae866b008bb1173073a67f12a0",
            15, "164bfcab899daf5fd3b0b03fa149d2b02b79a6f2e0322db57ec95ee3d5e7702f",
            16, "961f77acbdf4451cab399455f0d697fc55685a2c13b5da1b86eabca9b2fd1b66"
    );

    /** Every canonical operationKind appearing in C9-C16. */
    public static final List<OperationKind> LATER_OPERATION_KINDS = List.of(
            OperationKind.NPC_INTERACT,
            OperationKind.DELIVER,
            OperationKind.FACILITY_VERIFY,
            OperationKind.FIELD_NODE_VISIT,
            OperationKind.MULTI_NODE_SAMPLE_VERIFY,
            OperationKind.VALID_COMBAT_KILL,
            OperationKind.ADAPTER_ONE_OF_GROUP,
            OperationKind.TEAM_PRODUCTION_ORDER,
            OperationKind.BOAT_ROUTE_RUN,
            OperationKind.VOYAGE_WATER_CHUNKS,
            OperationKind.CONTROLLED_DEFENSE_EVENT,
            OperationKind.DEFENSE_BONUS_CONDITION,
            OperationKind.CONTROLLED_ELITE_OR_MINIBOSS_EVENT,
            OperationKind.NETWORK_IO_BATCH_PROOF,
            OperationKind.ENERGY_GRID_LOAD_PROOF
    );

    public static int eraOf(int chapterId) {
        if (chapterId < MIN_CHAPTER_ID || chapterId > MAX_CHAPTER_ID) {
            throw new IllegalArgumentException("later chapterId must be 9..16, got " + chapterId);
        }
        return (chapterId - 1) / 4;
    }

    /** Maps canonical operationKind to the existing ledger GoalSpec kind vocabulary. */
    public static String ledgerKind(OperationKind kind) {
        return switch (kind) {
            case DELIVER -> "donate";
            case FACILITY_VERIFY -> "sfplace";
            case TEAM_PRODUCTION_ORDER -> "team_order";
            case VALID_COMBAT_KILL -> "kill";
            case ADAPTER_ONE_OF_GROUP -> "hybrid_rescue";
            case BOAT_ROUTE_RUN, VOYAGE_WATER_CHUNKS -> "voyage";
            case NPC_INTERACT, FIELD_NODE_VISIT, MULTI_NODE_SAMPLE_VERIFY,
                    CONTROLLED_DEFENSE_EVENT, DEFENSE_BONUS_CONDITION,
                    CONTROLLED_ELITE_OR_MINIBOSS_EVENT,
                    NETWORK_IO_BATCH_PROOF, ENERGY_GRID_LOAD_PROOF -> "visit";
            default -> throw new IllegalArgumentException("operationKind not used by C9-C16: " + kind);
        };
    }

    /** One normalized track inside ADAPTER_ONE_OF_GROUP. */
    public record LaterTrack(
            String trackId,
            OperationKind operationKind,
            int creditPerEvent,
            int maxEvents,
            int maxWeightPoints,
            List<String> medicines,
            boolean noSelfHarm,
            boolean requireManagedZombie,
            boolean excludeTurnedZombie,
            boolean excludeAutomatedDeath,
            boolean excludeDefenseEventMobs,
            boolean requirePlayerDamage) {

        public LaterTrack {
            trackId = trim(trackId);
            medicines = medicines == null ? List.of() : List.copyOf(medicines);
        }

        public static LaterTrack from(GoalView g) {
            return new LaterTrack(
                    g.id(),
                    g.operationKind(),
                    FullSeasonJson.reqInt(g.raw(), "creditPerEvent", "track"),
                    FullSeasonJson.reqInt(g.raw(), "maxEvents", "track"),
                    FullSeasonJson.reqInt(g.raw(), "maxWeightPoints", "track"),
                    g.filterList("medicines"),
                    g.filter("noSelfHarm"),
                    g.filter("requireManagedZombie"),
                    g.filter("excludeTurnedZombie"),
                    g.filter("excludeAutomatedDeath"),
                    g.filter("excludeDefenseEventMobs"),
                    g.filter("requirePlayerDamage"));
        }
    }

    /** Typed read-only goal view derived from the canonical archive. */
    public record LaterGoal(
            String goalId,
            int stageIndex,
            boolean mandatory,
            OperationKind operationKind,
            int target,
            int weightPct,
            String parentDisplayGroup,
            String itemMaterial,
            String slimefunMachineId,
            List<String> slimefunComponents,
            List<String> slimefunComponentsAnyOf,
            Map<String, Integer> facilityComponents,
            List<String> siteRefs,
            String milestoneEffect,
            String bonusCondition,
            String eventSource,
            String nativeImplStatus,
            String receiptNamespace,
            String leaseServiceRef,
            String mobTagPdc,
            List<String> variantPool,
            List<String> preferredVariants,
            List<String> requiresCompletedGoalIds,
            List<String> forbidSimultaneousLeaseWith,
            boolean releasesLeaseBeforeNextGoal,
            boolean disallowCoordCouponShortcut,
            boolean disallowReusingC8RouteReceipt,
            boolean disallowReusingC8OrC12RouteReceipt,
            boolean allowExistingFacilityVerify,
            boolean verifyAllAtomicReadOnly,
            boolean noGuessedPersonalOwner,
            boolean requirePlayerDamage,
            boolean excludeAutomatedDeath,
            boolean excludeDefenseEventMobs,
            boolean requireManagedZombie,
            boolean excludeTurnedZombie,
            boolean allowBlockShips,
            boolean allowBoatSwap,
            boolean requireRealWater,
            List<LaterTrack> oneOfTracks) {

        public LaterGoal {
            goalId = trim(goalId);
            slimefunComponents = slimefunComponents == null ? List.of() : List.copyOf(slimefunComponents);
            slimefunComponentsAnyOf = slimefunComponentsAnyOf == null ? List.of() : List.copyOf(slimefunComponentsAnyOf);
            facilityComponents = facilityComponents == null
                    ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(facilityComponents));
            siteRefs = siteRefs == null ? List.of() : List.copyOf(siteRefs);
            variantPool = variantPool == null ? List.of() : List.copyOf(variantPool);
            preferredVariants = preferredVariants == null ? List.of() : List.copyOf(preferredVariants);
            requiresCompletedGoalIds = requiresCompletedGoalIds == null ? List.of() : List.copyOf(requiresCompletedGoalIds);
            forbidSimultaneousLeaseWith = forbidSimultaneousLeaseWith == null
                    ? List.of() : List.copyOf(forbidSimultaneousLeaseWith);
            oneOfTracks = oneOfTracks == null ? List.of() : List.copyOf(oneOfTracks);
        }

        public GoalSpec toGoalSpec() {
            return new GoalSpec(goalId, stageIndex, mandatory, ledgerKind(operationKind), target, weightPct);
        }

        public LaterTrack track(OperationKind kind) {
            for (LaterTrack t : oneOfTracks) if (t.operationKind() == kind) return t;
            return null;
        }
    }

    /** Resolved physical site/NPC frozen into the existing ledger content binding. */
    public record LaterSite(
            String refId,
            String displayName,
            String worldName,
            double x, double y, double z,
            String sourceStatus,
            String npcId,
            UUID npcUuid) {

        public LaterSite {
            refId = trim(refId);
            displayName = trim(displayName);
            worldName = trim(worldName);
            sourceStatus = trim(sourceStatus);
            npcId = npcId == null ? null : npcId.trim();
        }

        public boolean hasNpcBinding() {
            return npcId != null && npcUuid != null;
        }
    }

    /** Explicit Root-confirmed route geometry for one BOAT_ROUTE_RUN / VOYAGE_WATER_CHUNKS goal. */
    public record LaterRouteGeometry(
            List<Era2C8RouteBridge.CheckpointInput> checkpoints,
            int minX, int maxX, int minZ, int maxZ, int minY, int maxY,
            int centerX, int centerY, int centerZ,
            int discoverRadius, int activeRadius, int safeRadius) {

        private static final int MAX_COORD = 30_000_000;

        public LaterRouteGeometry {
            checkpoints = checkpoints == null ? List.of() : List.copyOf(checkpoints);
            if (checkpoints.size() < 2) {
                throw new IllegalArgumentException("route geometry requires at least two checkpoints");
            }
            for (Era2C8RouteBridge.CheckpointInput cp : checkpoints) {
                if (cp == null || cp.radius() <= 0
                        || Math.abs((long) cp.x()) > MAX_COORD
                        || Math.abs((long) cp.y()) > MAX_COORD
                        || Math.abs((long) cp.z()) > MAX_COORD) {
                    throw new IllegalArgumentException("invalid route checkpoint");
                }
            }
            if (minX > maxX || minZ > maxZ || minY > maxY) {
                throw new IllegalArgumentException("invalid route bounds");
            }
            if (discoverRadius <= 0 || activeRadius <= 0 || safeRadius <= 0) {
                throw new IllegalArgumentException("route radii must be positive");
            }
        }
    }

    /** One reviewable frozen chapter content persisted inside the existing SeasonLedger binding. */
    public record LaterContent(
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
            int chapterId,
            List<String> stageIds,
            Map<String, LaterSite> sites,
            Map<String, LaterRouteGeometry> routeGeometry,
            String sourceChapterCanonicalJson,
            String sourceSignatureInputCanonicalJson,
            Map<String, Object> sourceRewardDefinition) {

        @SuppressWarnings("unchecked")
        public LaterContent {
            stageIds = stageIds == null ? List.of() : List.copyOf(stageIds);
            sites = sites == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(sites));
            routeGeometry = routeGeometry == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(routeGeometry));
            Object copy = sourceRewardDefinition == null
                    ? new TreeMap<String, Object>()
                    : FullSeasonJson.deepCopy(sourceRewardDefinition);
            sourceRewardDefinition = copy instanceof Map<?, ?> m
                    ? Collections.unmodifiableMap((Map<String, Object>) m)
                    : Map.of();
        }

        /** Goals derived from the verified canonical chapter archive. */
        public List<LaterGoal> goals() {
            return parseGoals(sourceChapterCanonicalJson, chapterId);
        }
    }

    public record CompiledLater(
            FrozenChapterRules frozenRules,
            LaterContent content,
            String contentSignature,
            String sourceCanonicalSignature,
            String canonicalJson) {
        public CompiledLater {
            Objects.requireNonNull(frozenRules, "frozenRules");
            Objects.requireNonNull(content, "content");
            Objects.requireNonNull(contentSignature, "contentSignature");
            Objects.requireNonNull(sourceCanonicalSignature, "sourceCanonicalSignature");
            Objects.requireNonNull(canonicalJson, "canonicalJson");
        }
    }

    public static List<LaterGoal> parseGoals(String chapterCanonicalJson, int chapterId) {
        Map<String, Object> chapterRaw = FullSeasonJson.parseObject(chapterCanonicalJson, "later-chapter-source");
        ChapterView view = new ChapterView(chapterRaw, chapterId - 1);
        List<LaterGoal> out = new ArrayList<>();
        for (GoalView g : view.goals()) {
            List<LaterTrack> tracks = new ArrayList<>();
            for (GoalView t : g.oneOfTracks()) tracks.add(LaterTrack.from(t));
            out.add(new LaterGoal(
                    g.goalId(),
                    g.stageIndex(),
                    g.mandatory(),
                    g.operationKind(),
                    g.target(),
                    g.weightPct(),
                    g.parentDisplayGroup(),
                    g.itemMaterial(),
                    g.slimefunMachineId(),
                    g.slimefunComponents(),
                    g.slimefunComponentsAnyOf(),
                    g.facilityComponents(),
                    g.siteRefs(),
                    g.milestoneEffect(),
                    g.bonusCondition(),
                    g.eventSource(),
                    g.nativeImplStatus(),
                    g.receiptNamespace(),
                    g.leaseServiceRef(),
                    g.mobTagPdc(),
                    g.variantPool(),
                    g.filterList("preferredVariants"),
                    g.requiresCompletedGoalIds(),
                    g.forbidSimultaneousLeaseWith(),
                    g.releasesLeaseBeforeNextGoal(),
                    g.filter("disallowCoordCouponShortcut"),
                    flag(g, "disallowReusingC8RouteReceipt"),
                    flag(g, "disallowReusingC8OrC12RouteReceipt"),
                    g.filter("allowExistingFacilityVerify"),
                    g.filter("verifyAllAtomicReadOnly"),
                    g.filter("noGuessedPersonalOwner"),
                    g.filter("requirePlayerDamage"),
                    g.filter("excludeAutomatedDeath"),
                    g.filter("excludeDefenseEventMobs"),
                    g.filter("requireManagedZombie"),
                    g.filter("excludeTurnedZombie"),
                    flag(g, "allowBlockShips"),
                    flag(g, "allowBoatSwap"),
                    flag(g, "requireRealWater"),
                    tracks));
        }
        return List.copyOf(out);
    }

    private static boolean flag(GoalView g, String key) {
        if (g.has(key)) return g.filter(key);
        return false;
    }

    public static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
