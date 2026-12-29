package io.wasteland.progression.fullseason;

import io.wasteland.progression.fullseason.FullSeasonJson.JsonException;
import io.wasteland.progression.season.TypedChapterRewardModels;
import io.wasteland.progression.fullseason.FullSeasonModels.ChapterView;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.fullseason.FullSeasonModels.GoalView;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.fullseason.FullSeasonModels.RewardCatalogEntry;
import io.wasteland.progression.fullseason.FullSeasonModels.RewardKind;
import io.wasteland.progression.fullseason.FullSeasonModels.SiteEntry;
import io.wasteland.progression.fullseason.FullSeasonModels.SiteStatus;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Strict schema-2 loader for the normalized 16-chapter full-season candidate.
 *
 * Fail-closed rules (throwing {@link JsonException}, never guessing):
 * - unknown fields at every structural level (root, policies, catalog, sites, chapters, goals, tracks,
 *   filters, rewards, choices, rank policy, chapter policies);
 * - unknown operationKind / site status / reward kind;
 * - schemaVersion != 2, wrong world name, missing required scalars.
 *
 * Semantics (weights, dependencies, gates, signatures) are validated by {@link FullSeasonCompiler}.
 */
public final class FullSeasonLoader {
    private FullSeasonLoader() {}

    // ---- allow-lists (schema 2, p3-full-rev1-normalized) ----

    public static final Set<String> ROOT_KEYS = Set.of(
            "schemaNote", "seasonId", "schemaVersion", "manifestVersion", "mode", "activationAllowed",
            "worldName", "sourceDrafts", "policyRefs", "typedRewardCatalog", "siteRegistry", "chapters");

    public static final Set<String> SOURCE_DRAFT_KEYS = Set.of("era1", "era2", "era3", "era4");

    public static final Set<String> POLICY_KEYS = Set.of(
            "nativeWarpUnchanged1219", "noResourceWorldOrMapResetInP3", "preservePlayerResearchAndItems",
            "preserveLegacyP1StateAndDailyPools", "noSecondLedger", "singlePlayerCanReachFull100",
            "requireBloodMoonWait", "requireCalendarWait", "requireMultiPlayer", "noMythicMobsRequired",
            "noMandatoryUnopenedDimension", "tpaCooldownCouponHoldingCap", "finalDifficultyIndex",
            "noFifthDifficulty", "noFifthEra", "maxConcurrentActivityLeases", "eraTop3CoordCouponPolicy");

    public static final Set<String> REWARD_CATALOG_KEYS = Set.of(
            "kind", "label", "status", "base", "cap", "permanentLedgerTruth", "pityAdvancedEvery",
            "holdingCap", "consumeOnSuccessOnly", "eraTop3Pool", "fillEmptyRanks");

    public static final Set<String> SITE_KEYS = Set.of(
            "displayName", "status", "worldName", "x", "y", "z",
            "unlockChapterId", "hideBeforeDiscovery", "siteDisclosureGate", "provenance");

    public static final Set<String> CHAPTER_KEYS = Set.of(
            "chapterId", "chapterCode", "era", "title", "prerequisites", "stageIds", "goals",
            "rewardDefinition", "p1OldSignalStationBinding", "p1RouteReusePolicy", "seasonFinalePolicy");

    public static final Set<String> GOAL_KEYS = Set.of(
            // verbose Era I layout
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "blockMaterial", "facilityComponents", "siteRefs",
            "slimefunMachineId", "leaseServiceRef", "mobTagPdc", "milestoneEffect",
            "modifiesP1OldSignalStationState", "bonusCondition", "filters", "oneOfTracks", "ledgerBlockerNote",
            // compact layout + schema 2 extensions
            "note", "npcRole", "eventSource", "nativeImplStatus", "slimefunComponents", "slimefunComponentsAnyOf",
            "variantPool", "requiredStates", "receiptNamespace",
            "siteDisclosureGate", "hideBeforeDiscovery", "disallowCoordCouponShortcut",
            "releasesLeaseBeforeNextGoal", "requiresCompletedGoalIds", "forbidSimultaneousLeaseWith",
            "noDirectSetState", "noDuplicateItemDebit", "requireNativeRestoredAfterSafeDawn",
            "ifAlreadyRestoredVerifyOnly", "allowBlockShips", "allowBoatSwap", "requireRealWater",
            "disallowReusingC8RouteReceipt", "disallowReusingC8OrC12RouteReceipt",
            // flattened filter flags (same names as filters.*)
            "requirePlayerDamage", "excludeAutomatedDeath", "excludeDefenseEventMobs", "requireManagedZombie",
            "excludeTurnedZombie", "requireSpecificVariant", "preferredVariants", "requireBloodMoonWait",
            "requireFullGrowthAge", "verifyAllAtomicReadOnly", "allowExistingFacilityVerify",
            "allowPublicOrOwnLegitCamp", "decoupledFromP1Restored", "noGuessedPersonalOwner",
            "blockedByDailyStationCd", "stackDailyRewardPool", "medicines");

    public static final Set<String> FILTER_KEYS = Set.of(
            "requirePlayerDamage", "excludeAutomatedDeath", "excludeDefenseEventMobs", "requireManagedZombie",
            "excludeTurnedZombie", "requireSpecificVariant", "preferredVariants", "requireBloodMoonWait",
            "requireFullGrowthAge", "disallowCoordCouponShortcut", "verifyAllAtomicReadOnly",
            "allowExistingFacilityVerify", "allowPublicOrOwnLegitCamp", "decoupledFromP1Restored",
            "noGuessedPersonalOwner", "blockedByDailyStationCd", "stackDailyRewardPool", "medicines");

    public static final Set<String> TRACK_KEYS = Set.of(
            "trackId", "operationKind", "creditPerEvent", "maxEvents", "maxWeightPoints", "filters",
            "medicines", "noSelfHarm", "requireManagedZombie", "excludeTurnedZombie",
            "excludeDefenseEventMobs", "requirePlayerDamage", "excludeAutomatedDeath");

    public static final Set<String> REWARD_DEFINITION_KEYS = Set.of(
            "sharedPool", "tier10Choices", "tier35Choices", "guaranteedMementoId",
            "guaranteedMementoLabel", "eraRankCoordCouponPolicy", "oneTierChoiceOnly", "noCouponHoldingCap",
            "tier10AttachedEntitlements", "tier35AttachedEntitlements");

    public static final Set<String> CHOICE_KEYS = Set.of("choiceId", "tierMinScore", "rewards");

    public static final Set<String> RANK_POLICY_KEYS = Set.of("rank1", "rank2", "rank3", "fillEmptyRanks");

    public static final Set<String> P1_BINDING_KEYS = Set.of(
            "regionId", "observedBaselineState", "center", "discoverRadius", "activeRadius", "safeRadius",
            "protectedCoreChunk", "readonlySign", "transitions", "noDirectSetState", "noDuplicateItemDebit",
            "noDuplicateLegacyReward", "preserveLegacyDailySupplyPool", "stackDailySupplyOnCompletion",
            "hideHiddenLandmarksBeforeDiscovery", "targetState", "stateCompatibilityMatrix",
            "nativeRequirementsReference", "nativeBoatRouteSpec", "completionSourceBlocker",
            "newSeasonMilestone", "unlocksPublicRouteNode");

    public static final Set<String> P1_ROUTE_REUSE_KEYS = Set.of(
            "requireIndependentNewNodes", "requireIndependentChapterReceipt",
            "disallowReusingC8RouteReceipt", "receiptNamespace", "noDuplicateC8DebitOrReward");

    public static final Set<String> SEASON_FINALE_KEYS = Set.of(
            "finalEraIndex", "finalDifficultyIndex", "noFifthDifficulty", "noFifthEra",
            "sequentialSingleLeasePhases", "permanentMonumentMilestone");

    // ---- deprecated aliases that must never reappear anywhere ----

    public static final Set<String> DEPRECATED_REWARD_ALIASES = Set.of(
            "LAND_EXTRA_CHUNK", "LAND_EXTRA_WARP_SLOT",
            "BLINDBOX_ERA2_TECH", "BLINDBOX_ERA3_TECH", "BLINDBOX_ERA4_TECH");

    // ---------------------------------------------------------------- entry points

    public static FullSeasonManifest load(Path path) {
        Objects.requireNonNull(path, "path");
        return fromRoot(FullSeasonJson.readObjectFile(path));
    }

    public static FullSeasonManifest parse(String json, String label) {
        return fromRoot(FullSeasonJson.parseObject(json, label));
    }

    /**
     * Validates the structural shape of an already parsed root tree and builds typed views.
     * Also used by tests to re-validate mutated trees without re-serializing JSON.
     */
    public static FullSeasonManifest fromRoot(Map<String, Object> root) {
        Objects.requireNonNull(root, "root");
        rejectUnknownKeys(root, ROOT_KEYS, "$");

        int schemaVersion = FullSeasonJson.reqInt(root, "schemaVersion", "$");
        if (schemaVersion != FullSeasonModels.SUPPORTED_SCHEMA_VERSION) {
            throw new JsonException("$.schemaVersion unsupported: expected "
                    + FullSeasonModels.SUPPORTED_SCHEMA_VERSION + ", got " + schemaVersion);
        }
        String worldName = FullSeasonJson.reqString(root, "worldName", "$");
        if (!FullSeasonModels.REQUIRED_WORLD_NAME.equals(worldName)) {
            throw new JsonException("$.worldName must be '" + FullSeasonModels.REQUIRED_WORLD_NAME + "', got " + worldName);
        }
        FullSeasonJson.reqString(root, "seasonId", "$");
        FullSeasonJson.reqString(root, "manifestVersion", "$");
        FullSeasonJson.reqString(root, "mode", "$");
        FullSeasonJson.reqBoolean(root, "activationAllowed", "$");
        FullSeasonJson.reqString(root, "schemaNote", "$");

        Map<String, Object> drafts = FullSeasonJson.reqObject(root, "sourceDrafts", "$");
        rejectUnknownKeys(drafts, SOURCE_DRAFT_KEYS, "$.sourceDrafts");
        for (String k : SOURCE_DRAFT_KEYS) {
            FullSeasonJson.reqString(drafts, k, "$.sourceDrafts");
        }

        Map<String, Object> policies = FullSeasonJson.reqObject(root, "policyRefs", "$");
        rejectUnknownKeys(policies, POLICY_KEYS, "$.policyRefs");
        for (String k : POLICY_KEYS) {
            if (!policies.containsKey(k)) throw new JsonException("missing required policy: $.policyRefs." + k);
        }

        Map<String, RewardCatalogEntry> catalog = new TreeMap<>();
        Map<String, Object> catalogObj = FullSeasonJson.reqObject(root, "typedRewardCatalog", "$");
        for (var e : catalogObj.entrySet()) {
            String rp = "$.typedRewardCatalog." + e.getKey();
            if (DEPRECATED_REWARD_ALIASES.contains(e.getKey())) {
                throw new JsonException("deprecated reward alias forbidden: " + rp);
            }
            Map<String, Object> ro = FullSeasonJson.asObject(e.getValue(), rp);
            rejectUnknownKeys(ro, REWARD_CATALOG_KEYS, rp);
            String kindRaw = FullSeasonJson.reqString(ro, "kind", rp);
            RewardKind kind;
            try {
                kind = RewardKind.valueOf(kindRaw);
            } catch (IllegalArgumentException ex) {
                throw new JsonException("unknown reward kind '" + kindRaw + "' at " + rp + ".kind");
            }
            catalog.put(e.getKey(), new RewardCatalogEntry(e.getKey(), kind, FullSeasonJson.optString(ro, "status", rp), ro));
        }

        Map<String, SiteEntry> sites = new TreeMap<>();
        Map<String, Object> sitesObj = FullSeasonJson.reqObject(root, "siteRegistry", "$");
        for (var e : sitesObj.entrySet()) {
            String sp = "$.siteRegistry." + e.getKey();
            Map<String, Object> so = FullSeasonJson.asObject(e.getValue(), sp);
            rejectUnknownKeys(so, SITE_KEYS, sp);
            String statusRaw = FullSeasonJson.reqString(so, "status", sp);
            SiteStatus status = SiteStatus.parse(statusRaw)
                    .orElseThrow(() -> new JsonException("unknown site status '" + statusRaw + "' at " + sp + ".status"));
            sites.put(e.getKey(), new SiteEntry(
                    e.getKey(),
                    FullSeasonJson.reqString(so, "displayName", sp),
                    status,
                    FullSeasonJson.optNullableString(so, "worldName", sp),
                    FullSeasonJson.optNullableDouble(so, "x", sp),
                    FullSeasonJson.optNullableDouble(so, "y", sp),
                    FullSeasonJson.optNullableDouble(so, "z", sp),
                    FullSeasonJson.optNullableInt(so, "unlockChapterId", sp),
                    FullSeasonJson.optBoolean(so, "hideBeforeDiscovery", false, sp),
                    FullSeasonJson.optString(so, "siteDisclosureGate", sp),
                    FullSeasonJson.optString(so, "provenance", sp),
                    so));
        }

        List<Object> chapterArr = FullSeasonJson.reqArray(root, "chapters", "$");
        List<ChapterView> chapters = new ArrayList<>(chapterArr.size());
        for (int i = 0; i < chapterArr.size(); i++) {
            String cp = "$.chapters[" + i + "]";
            Map<String, Object> co = FullSeasonJson.asObject(chapterArr.get(i), cp);
            validateChapterShape(co, cp);
            chapters.add(new ChapterView(co, i));
        }

        return new FullSeasonManifest(root, policies, catalog, sites, chapters);
    }

    // ---------------------------------------------------------------- structural validation

    private static void validateChapterShape(Map<String, Object> ch, String cp) {
        rejectUnknownKeys(ch, CHAPTER_KEYS, cp);
        FullSeasonJson.reqInt(ch, "chapterId", cp);
        FullSeasonJson.reqString(ch, "chapterCode", cp);
        FullSeasonJson.reqInt(ch, "era", cp);
        FullSeasonJson.reqString(ch, "title", cp);
        FullSeasonJson.reqIntList(ch, "prerequisites", cp);
        List<String> stageIds = FullSeasonJson.reqStringList(ch, "stageIds", cp);
        for (int s = 0; s < stageIds.size(); s++) {
            if (!stageIds.get(s).matches("[a-z0-9_]{1,48}")) {
                throw new JsonException("invalid stageId at " + cp + ".stageIds[" + s + "]: " + stageIds.get(s));
            }
        }
        List<Object> goals = FullSeasonJson.reqArray(ch, "goals", cp);
        for (int i = 0; i < goals.size(); i++) {
            validateGoalShape(FullSeasonJson.asObject(goals.get(i), cp + ".goals[" + i + "]"), cp + ".goals[" + i + "]");
        }
        String rp = cp + ".rewardDefinition";
        Map<String, Object> rd = FullSeasonJson.reqObject(ch, "rewardDefinition", cp);
        rejectUnknownKeys(rd, REWARD_DEFINITION_KEYS, rp);
        FullSeasonJson.optIntMap(rd, "sharedPool", rp);
        validateChoices(FullSeasonJson.reqArray(rd, "tier10Choices", rp), rp + ".tier10Choices");
        validateChoices(FullSeasonJson.reqArray(rd, "tier35Choices", rp), rp + ".tier35Choices");
        FullSeasonJson.reqString(rd, "guaranteedMementoId", rp);
        FullSeasonJson.reqString(rd, "guaranteedMementoLabel", rp);
        if (!rd.containsKey("eraRankCoordCouponPolicy")) {
            throw new JsonException("missing required key (may be null): " + rp + ".eraRankCoordCouponPolicy");
        }
        Map<String, Object> rank = FullSeasonJson.optObject(rd, "eraRankCoordCouponPolicy", rp);
        if (rank != null) {
            rejectUnknownKeys(rank, RANK_POLICY_KEYS, rp + ".eraRankCoordCouponPolicy");
            for (String k : RANK_POLICY_KEYS) {
                if (!rank.containsKey(k)) throw new JsonException("missing required key: " + rp + ".eraRankCoordCouponPolicy." + k);
            }
        }
        FullSeasonJson.reqBoolean(rd, "oneTierChoiceOnly", rp);
        FullSeasonJson.reqBoolean(rd, "noCouponHoldingCap", rp);
        validateAttachedEntitlements(rd, "tier10AttachedEntitlements", rp,
                TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS);
        validateAttachedEntitlements(rd, "tier35AttachedEntitlements", rp,
                TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS);

        Map<String, Object> p1 = FullSeasonJson.optObject(ch, "p1OldSignalStationBinding", cp);
        if (p1 != null) rejectUnknownKeys(p1, P1_BINDING_KEYS, cp + ".p1OldSignalStationBinding");
        Map<String, Object> route = FullSeasonJson.optObject(ch, "p1RouteReusePolicy", cp);
        if (route != null) {
            rejectUnknownKeys(route, P1_ROUTE_REUSE_KEYS, cp + ".p1RouteReusePolicy");
            for (String k : P1_ROUTE_REUSE_KEYS) {
                if (!route.containsKey(k)) throw new JsonException("missing required key: " + cp + ".p1RouteReusePolicy." + k);
            }
        }
        Map<String, Object> finale = FullSeasonJson.optObject(ch, "seasonFinalePolicy", cp);
        if (finale != null) {
            rejectUnknownKeys(finale, SEASON_FINALE_KEYS, cp + ".seasonFinalePolicy");
            for (String k : SEASON_FINALE_KEYS) {
                if (!finale.containsKey(k)) throw new JsonException("missing required key: " + cp + ".seasonFinalePolicy." + k);
            }
        }
    }

    private static void validateGoalShape(Map<String, Object> g, String gp) {
        rejectUnknownKeys(g, GOAL_KEYS, gp);
        FullSeasonJson.reqString(g, "goalId", gp);
        FullSeasonJson.reqInt(g, "stageIndex", gp);
        FullSeasonJson.reqBoolean(g, "mandatory", gp);
        String opRaw = FullSeasonJson.reqString(g, "operationKind", gp);
        if (OperationKind.parse(opRaw).isEmpty()) {
            // Unknown operator: fail closed at load time (never compiled, never activated).
            throw new JsonException("unknown operationKind '" + opRaw + "' at " + gp + ".operationKind (fail closed)");
        }
        FullSeasonJson.reqInt(g, "target", gp);
        FullSeasonJson.reqInt(g, "weightPct", gp);
        FullSeasonJson.optStringList(g, "siteRefs", gp);
        FullSeasonJson.optIntMap(g, "facilityComponents", gp);
        Map<String, Object> filters = FullSeasonJson.optObject(g, "filters", gp);
        if (filters != null) {
            rejectUnknownKeys(filters, FILTER_KEYS, gp + ".filters");
            for (String k : FILTER_KEYS) {
                if (!filters.containsKey(k)) throw new JsonException("missing required key: " + gp + ".filters." + k);
            }
        }
        if (g.containsKey("oneOfTracks") && g.get("oneOfTracks") != null) {
            List<Object> tracks = FullSeasonJson.reqArray(g, "oneOfTracks", gp);
            for (int ti = 0; ti < tracks.size(); ti++) {
                String tp = gp + ".oneOfTracks[" + ti + "]";
                Map<String, Object> to = FullSeasonJson.asObject(tracks.get(ti), tp);
                rejectUnknownKeys(to, TRACK_KEYS, tp);
                String trackOp = FullSeasonJson.reqString(to, "operationKind", tp);
                if (OperationKind.parse(trackOp).isEmpty()) {
                    throw new JsonException("unknown track operationKind '" + trackOp + "' at " + tp);
                }
                FullSeasonJson.reqString(to, "trackId", tp);
                FullSeasonJson.reqInt(to, "creditPerEvent", tp);
                FullSeasonJson.reqInt(to, "maxEvents", tp);
                FullSeasonJson.reqInt(to, "maxWeightPoints", tp);
                Map<String, Object> tf = FullSeasonJson.optObject(to, "filters", tp);
                if (tf != null) {
                    rejectUnknownKeys(tf, FILTER_KEYS, tp + ".filters");
                    for (String k : FILTER_KEYS) {
                        if (!tf.containsKey(k)) throw new JsonException("missing required key: " + tp + ".filters." + k);
                    }
                }
            }
        }
        // Duplicate flattened/nested filter keys would be ambiguous: reject.
        if (filters != null) {
            for (String k : FILTER_KEYS) {
                if (g.containsKey(k)) throw new JsonException("ambiguous filter key present both flattened and under filters: " + gp + "." + k);
            }
        }
        new GoalView(g); // typed pass (also parses enum & tracks strictly)
    }

    /**
     * Task-37 attached entitlements are optional in schema 2. When present they must be exactly
     * {"TPA_COOLDOWN_COUPON": <fixed>} with a positive quantity (9 for tier10, 18 for tier35);
     * any other key, extra key, or quantity is rejected (fail closed).
     */
    private static void validateAttachedEntitlements(
            Map<String, Object> rd, String key, String rp, int expectedQty) {
        if (!rd.containsKey(key)) return;
        Map<String, Integer> attached = FullSeasonJson.optIntMap(rd, key, rp);
        if (attached.size() != 1
                || !attached.containsKey(TypedChapterRewardModels.ATTACHED_COUPON_KEY)
                || attached.get(TypedChapterRewardModels.ATTACHED_COUPON_KEY) != expectedQty) {
            throw new JsonException("invalid attached entitlements at " + rp + "." + key
                    + ": expected exactly {" + TypedChapterRewardModels.ATTACHED_COUPON_KEY
                    + ": " + expectedQty + "}, got " + attached);
        }
    }

    private static void validateChoices(List<Object> arr, String cp) {
        for (int i = 0; i < arr.size(); i++) {
            String p = cp + "[" + i + "]";
            Map<String, Object> co = FullSeasonJson.asObject(arr.get(i), p);
            rejectUnknownKeys(co, CHOICE_KEYS, p);
            FullSeasonJson.reqString(co, "choiceId", p);
            FullSeasonJson.reqInt(co, "tierMinScore", p);
            FullSeasonJson.optIntMap(co, "rewards", p);
            for (String rewardKey : FullSeasonJson.optIntMap(co, "rewards", p).keySet()) {
                if (DEPRECATED_REWARD_ALIASES.contains(rewardKey)) {
                    throw new JsonException("deprecated reward alias forbidden: " + p + ".rewards." + rewardKey);
                }
            }
        }
    }

    public static void rejectUnknownKeys(Map<String, Object> obj, Set<String> allowed, String path) {
        for (String key : obj.keySet()) {
            if (!allowed.contains(key)) {
                throw new JsonException("unknown JSON field (fail closed): " + path + "." + key);
            }
        }
    }

    /** Convenience for tooling: list of goal ids per chapter (top-level goals only). */
    public static Map<Integer, List<String>> goalIdsByChapter(FullSeasonManifest manifest) {
        LinkedHashMap<Integer, List<String>> out = new LinkedHashMap<>();
        for (ChapterView ch : manifest.chapters()) {
            List<String> ids = new ArrayList<>();
            for (GoalView g : ch.goals()) ids.add(g.goalId());
            out.put(ch.chapterId(), List.copyOf(ids));
        }
        return out;
    }
}
