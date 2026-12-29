package io.wasteland.progression.era1;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.MalformedJsonException;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.ChapterContentBinding;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.TypedChapterRewardModels;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Strict, fail-closed JSON loader & deterministic serializer for Era I (C1-C4) content manifests.
 *
 * Uses Gson 2.15.0 {@link JsonReader} with {@link Strictness#STRICT} plus a small recursive tree walk
 * that explicitly rejects duplicate keys, trailing tokens, unknown fields, and missing required fields.
 * Zero custom JSON lexer/parser maintained here.
 */
public final class Era1JsonLoader {
    private Era1JsonLoader() {}

    public static final class Era1JsonException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public Era1JsonException(String message) { super(message); }
        public Era1JsonException(String message, Throwable cause) { super(message, cause); }
    }

    private static final Set<String> ROOT_KEYS = Set.of(
            "seasonId", "schemaVersion", "manifestVersion", "mode", "siteRegistry", "chapters");
    private static final Set<String> FROZEN_CHAPTER_ROOT_KEYS = Set.of(
            "formatVersion", "seasonId", "schemaVersion", "manifestVersion", "mode", "relevantSites", "chapter");
    private static final Set<String> SITE_KEYS = Set.of(
            "displayName", "status", "worldName", "x", "y", "z");
    private static final Set<String> CHAPTER_KEYS = Set.of(
            "chapterId", "chapterCode", "era", "title", "prerequisites", "stageIds", "goals",
            "rewardDefinition", "modifiesP1OldSignalStationState", "grantsP1DailySuppliesEarly");
    private static final Set<String> GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "blockMaterial", "facilityComponents",
            "siteRefs", "slimefunMachineId", "leaseServiceRef", "mobTagPdc", "milestoneEffect",
            "modifiesP1OldSignalStationState", "bonusCondition", "filters", "oneOfTracks", "ledgerBlockerNote");
    private static final Set<String> FILTER_KEYS = Set.of(
            "requirePlayerDamage", "excludeAutomatedDeath", "excludeDefenseEventMobs",
            "requireManagedZombie", "excludeTurnedZombie", "requireSpecificVariant",
            "preferredVariants", "requireBloodMoonWait", "requireFullGrowthAge",
            "disallowCoordCouponShortcut", "verifyAllAtomicReadOnly", "allowExistingFacilityVerify",
            "allowPublicOrOwnLegitCamp", "decoupledFromP1Restored", "noGuessedPersonalOwner",
            "blockedByDailyStationCd", "stackDailyRewardPool", "medicines");
    private static final Set<String> TRACK_KEYS = Set.of(
            "trackId", "operationKind", "creditPerEvent", "maxEvents", "maxWeightPoints", "filters");
    private static final Set<String> REWARD_KEYS = Set.of(
            "sharedPool", "tier10Choices", "tier35Choices", "guaranteedMementoId",
            "guaranteedMementoLabel", "eraRankCoordCouponPolicy", "oneTierChoiceOnly",
            "noCouponHoldingCap", "landRewardsPending12",
            "tier10AttachedEntitlements", "tier35AttachedEntitlements");
    private static final Set<String> CHOICE_KEYS = Set.of("choiceId", "tierMinScore", "rewards");
    private static final Set<String> RANK_POLICY_KEYS = Set.of("rank1", "rank2", "rank3", "fillEmptyRanks");

    /** Loads a production-candidate JSON file strictly; rejects TEST_ONLY mode or synthetic sites. */
    public static Era1Manifest loadProductionCandidate(Path path) {
        Era1Manifest manifest = load(path);
        if (manifest.mode() != CompileMode.PRODUCTION_CANDIDATE) {
            throw new Era1JsonException("production manifest must have mode=PRODUCTION_CANDIDATE, got " + manifest.mode());
        }
        for (SiteRef ref : manifest.siteRegistry().values()) {
            if (ref.isSynthetic() || (ref.worldName() != null && ref.worldName().startsWith("TEST_ONLY_"))) {
                throw new Era1JsonException("TEST_ONLY synthetic site forbidden in production JSON: " + ref.refId());
            }
        }
        if (manifest.seasonId().startsWith("TEST_ONLY_")) {
            throw new Era1JsonException("TEST_ONLY seasonId forbidden in production JSON: " + manifest.seasonId());
        }
        return manifest;
    }

    /** Loads and strictly validates JSON syntax, duplicate keys, allowed fields, and types into Era1Manifest. */
    public static Era1Manifest load(Path path) {
        Objects.requireNonNull(path, "path");
        String json;
        try {
            json = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new Era1JsonException("failed to read JSON file: " + path, ex);
        }
        return parseJsonString(json, path.toString());
    }

    public static Era1Manifest parseJsonString(String json, String sourceLabel) {
        Objects.requireNonNull(json, "json");
        Object parsed = parseWithGsonStrict(json, sourceLabel);
        Map<String, Object> root = asObject(parsed, "$");
        rejectUnknownKeys(root, ROOT_KEYS, "$");

        String seasonId = reqString(root, "seasonId", "$");
        if (!seasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new Era1JsonException("$.seasonId invalid: " + seasonId);
        }
        int schemaVersion = reqInt(root, "schemaVersion", "$");
        String manifestVersion = reqString(root, "manifestVersion", "$");
        CompileMode mode = parseEnum(CompileMode.class, reqString(root, "mode", "$"), "$.mode");

        Map<String, Object> sitesObj = reqObject(root, "siteRegistry", "$");
        Map<String, SiteRef> siteRegistry = new TreeMap<>();
        for (var entry : sitesObj.entrySet()) {
            String refId = entry.getKey();
            String sp = "$.siteRegistry." + refId;
            Map<String, Object> so = asObject(entry.getValue(), sp);
            rejectUnknownKeys(so, SITE_KEYS, sp);
            String displayName = reqString(so, "displayName", sp);
            SiteStatus status = parseEnum(SiteStatus.class, reqString(so, "status", sp), sp + ".status");
            String worldName = optNullableString(so, "worldName", sp);
            Double x = optNullableDouble(so, "x", sp);
            Double y = optNullableDouble(so, "y", sp);
            Double z = optNullableDouble(so, "z", sp);
            siteRegistry.put(refId, new SiteRef(refId, displayName, status, worldName, x, y, z));
        }

        List<Object> chArr = reqArray(root, "chapters", "$");
        List<ChapterDefinition> chapters = new ArrayList<>(chArr.size());
        for (int i = 0; i < chArr.size(); i++) {
            String cp = "$.chapters[" + i + "]";
            chapters.add(parseChapter(asObject(chArr.get(i), cp), cp));
        }
        return new Era1Manifest(seasonId, schemaVersion, manifestVersion, mode, siteRegistry, chapters);
    }

    /**
     * Strictly parses a single frozen per-chapter canonical JSON snapshot (zero external file dependency).
     */
    public static FrozenChapterContentSnapshot parseFrozenChapterJson(String json, String sourceLabel) {
        Objects.requireNonNull(json, "json");
        Object parsed = parseWithGsonStrict(json, sourceLabel);
        Map<String, Object> root = asObject(parsed, "$");
        rejectUnknownKeys(root, FROZEN_CHAPTER_ROOT_KEYS, "$");

        String formatVersion = reqString(root, "formatVersion", "$");
        if (!Era1Models.FROZEN_CHAPTER_JSON_FORMAT.equals(formatVersion)) {
            throw new Era1JsonException("$.formatVersion unsupported: " + formatVersion);
        }
        String seasonId = reqString(root, "seasonId", "$");
        if (!seasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new Era1JsonException("$.seasonId invalid: " + seasonId);
        }
        int schemaVersion = reqInt(root, "schemaVersion", "$");
        if (schemaVersion < 1) {
            throw new Era1JsonException("$.schemaVersion must be >= 1, got " + schemaVersion);
        }
        String manifestVersion = reqString(root, "manifestVersion", "$");
        if (manifestVersion.isBlank()) {
            throw new Era1JsonException("$.manifestVersion must not be blank");
        }
        CompileMode mode = parseEnum(CompileMode.class, reqString(root, "mode", "$"), "$.mode");

        Map<String, Object> sitesObj = reqObject(root, "relevantSites", "$");
        Map<String, SiteRef> relevantSites = new TreeMap<>();
        for (var entry : sitesObj.entrySet()) {
            String refId = entry.getKey();
            String sp = "$.relevantSites." + refId;
            Map<String, Object> so = asObject(entry.getValue(), sp);
            rejectUnknownKeys(so, SITE_KEYS, sp);
            String displayName = reqString(so, "displayName", sp);
            SiteStatus status = parseEnum(SiteStatus.class, reqString(so, "status", sp), sp + ".status");
            String worldName = optNullableString(so, "worldName", sp);
            Double x = optNullableDouble(so, "x", sp);
            Double y = optNullableDouble(so, "y", sp);
            Double z = optNullableDouble(so, "z", sp);
            relevantSites.put(refId, new SiteRef(refId, displayName, status, worldName, x, y, z));
        }

        ChapterDefinition chapter = parseChapter(reqObject(root, "chapter", "$"), "$.chapter");
        for (GoalMetadata g : chapter.goals()) {
            for (String refId : g.siteRefs()) {
                if (!relevantSites.containsKey(refId)) {
                    throw new Era1JsonException("frozen chapter missing referenced siteRef in relevantSites: " + refId);
                }
            }
        }
        return new FrozenChapterContentSnapshot(
                formatVersion, seasonId, schemaVersion, manifestVersion, mode, relevantSites, chapter);
    }

    /**
     * Decodes and cross-verifies a single frozen chapter directly from persisted {@link FrozenChapterRules}
     * without reading any external mutable JSON file.
     */
    public static FrozenChapterContentSnapshot decodeFrozenChapterFromRules(FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        ChapterContentBinding binding = rules.contentBindingOpt().orElseThrow(
                () -> new Era1JsonException("chapter " + rules.chapterId() + " has no frozen content binding"));
        if (!Era1Models.FROZEN_CHAPTER_JSON_FORMAT.equals(binding.contentFormat())) {
            throw new Era1JsonException("unsupported frozen contentFormat: " + binding.contentFormat());
        }
        byte[] raw = binding.canonicalPayloadBytes();
        String recomputedContentHash = DurableCanonicalStore.sha256Hex(raw);
        if (!recomputedContentHash.equals(binding.contentHash())) {
            throw new Era1JsonException("frozen contentHash verification failed for chapter " + rules.chapterId());
        }
        String recomputedCombined = DurableCanonicalStore.sha256Hex(
                (rules.rulesHash() + "|" + recomputedContentHash).getBytes(StandardCharsets.UTF_8));
        if (!recomputedCombined.equals(binding.combinedBindingHash())) {
            throw new Era1JsonException("frozen combinedBindingHash verification failed for chapter " + rules.chapterId());
        }
        FrozenChapterContentSnapshot snap = parseFrozenChapterJson(
                binding.canonicalPayloadUtf8(), "frozen-chapter-" + rules.chapterId());
        if (!snap.seasonId().equals(rules.seasonId()) || snap.schemaVersion() != rules.schemaVersion()) {
            throw new Era1JsonException("frozen chapter season/schema mismatch with core FrozenChapterRules");
        }
        if (!snap.manifestVersion().equals(binding.manifestVersion())) {
            throw new Era1JsonException("frozen chapter manifestVersion mismatch with ChapterContentBinding");
        }
        ChapterDefinition ch = snap.chapter();
        if (ch.chapterId() != rules.chapterId() || ch.era() != rules.era()
                || !ch.prerequisites().equals(rules.prerequisites())) {
            throw new Era1JsonException("frozen chapter id/era/prerequisites mismatch with core FrozenChapterRules");
        }
        List<GoalSpec> decodedSpecs = ch.goals().stream().map(GoalMetadata::toGoalSpec).toList();
        if (!decodedSpecs.equals(rules.goals())) {
            throw new Era1JsonException("frozen chapter goals mismatch with core FrozenChapterRules");
        }
        if (!ch.rewardDefinition().sharedPool().equals(rules.sharedPool())) {
            throw new Era1JsonException("frozen chapter sharedPool mismatch with core FrozenChapterRules");
        }
        return snap;
    }

    /**
     * Convenience read-only adapter helper: decodes a frozen chapter directly from an open {@link SeasonLedger}
     * (including after cold restart with zero external config files present).
     */
    public static Optional<FrozenChapterContentSnapshot> decodeFrozenChapterFromLedger(SeasonLedger ledger, int chapterId) {
        Objects.requireNonNull(ledger, "ledger");
        Optional<FrozenChapterRules> rulesOpt = ledger.frozenRules(chapterId);
        if (rulesOpt.isEmpty() || !rulesOpt.get().hasContentBinding()) {
            return Optional.empty();
        }
        return Optional.of(decodeFrozenChapterFromRules(rulesOpt.get()));
    }

    private static ChapterDefinition parseChapter(Map<String, Object> o, String p) {
        rejectUnknownKeys(o, CHAPTER_KEYS, p);
        int chapterId = reqInt(o, "chapterId", p);
        String chapterCode = reqString(o, "chapterCode", p);
        int era = reqInt(o, "era", p);
        String title = reqString(o, "title", p);
        List<Integer> prereqs = reqIntList(o, "prerequisites", p);
        List<String> stageIds = reqStringList(o, "stageIds", p);
        List<Object> goalsArr = reqArray(o, "goals", p);
        List<GoalMetadata> goals = new ArrayList<>(goalsArr.size());
        for (int i = 0; i < goalsArr.size(); i++) {
            String gp = p + ".goals[" + i + "]";
            goals.add(parseGoal(asObject(goalsArr.get(i), gp), gp));
        }
        ChapterRewardDefinition reward = parseReward(reqObject(o, "rewardDefinition", p), p + ".rewardDefinition");
        boolean modP1 = reqBoolean(o, "modifiesP1OldSignalStationState", p);
        boolean earlyP1 = reqBoolean(o, "grantsP1DailySuppliesEarly", p);
        return new ChapterDefinition(chapterId, chapterCode, era, title, prereqs, stageIds, goals, reward, modP1, earlyP1);
    }

    private static GoalMetadata parseGoal(Map<String, Object> o, String p) {
        rejectUnknownKeys(o, GOAL_KEYS, p);
        String goalId = reqString(o, "goalId", p);
        int stageIndex = reqInt(o, "stageIndex", p);
        boolean mandatory = reqBoolean(o, "mandatory", p);
        OperationKind op = parseEnum(OperationKind.class, reqString(o, "operationKind", p), p + ".operationKind");
        int target = reqInt(o, "target", p);
        int weightPct = reqInt(o, "weightPct", p);
        String parentDisplayGroup = optNullableString(o, "parentDisplayGroup", p);
        String itemMaterial = optNullableString(o, "itemMaterial", p);
        String blockMaterial = optNullableString(o, "blockMaterial", p);
        Map<String, Integer> facilityComponents = reqStringIntMap(o, "facilityComponents", p);
        List<String> siteRefs = reqStringList(o, "siteRefs", p);
        String slimefunMachineId = optNullableString(o, "slimefunMachineId", p);
        String leaseServiceRef = optNullableString(o, "leaseServiceRef", p);
        String mobTagPdc = optNullableString(o, "mobTagPdc", p);
        String milestoneEffect = optNullableString(o, "milestoneEffect", p);
        Boolean modP1 = optNullableBoolean(o, "modifiesP1OldSignalStationState", p);
        String bonusCondition = optNullableString(o, "bonusCondition", p);
        GoalFilters filters = parseFilters(reqObject(o, "filters", p), p + ".filters");
        List<Object> tracksArr = reqArray(o, "oneOfTracks", p);
        List<OneOfTrack> tracks = new ArrayList<>(tracksArr.size());
        for (int i = 0; i < tracksArr.size(); i++) {
            String tp = p + ".oneOfTracks[" + i + "]";
            tracks.add(parseTrack(asObject(tracksArr.get(i), tp), tp));
        }
        String ledgerBlockerNote = optNullableString(o, "ledgerBlockerNote", p);
        return new GoalMetadata(goalId, stageIndex, mandatory, op, target, weightPct,
                parentDisplayGroup, itemMaterial, blockMaterial, facilityComponents, siteRefs,
                slimefunMachineId, leaseServiceRef, mobTagPdc, milestoneEffect, modP1,
                bonusCondition, filters, tracks, ledgerBlockerNote);
    }

    private static GoalFilters parseFilters(Map<String, Object> o, String p) {
        rejectUnknownKeys(o, FILTER_KEYS, p);
        return new GoalFilters(
                reqBoolean(o, "requirePlayerDamage", p),
                reqBoolean(o, "excludeAutomatedDeath", p),
                reqBoolean(o, "excludeDefenseEventMobs", p),
                reqBoolean(o, "requireManagedZombie", p),
                reqBoolean(o, "excludeTurnedZombie", p),
                reqBoolean(o, "requireSpecificVariant", p),
                reqStringList(o, "preferredVariants", p),
                reqBoolean(o, "requireBloodMoonWait", p),
                reqBoolean(o, "requireFullGrowthAge", p),
                reqBoolean(o, "disallowCoordCouponShortcut", p),
                reqBoolean(o, "verifyAllAtomicReadOnly", p),
                reqBoolean(o, "allowExistingFacilityVerify", p),
                reqBoolean(o, "allowPublicOrOwnLegitCamp", p),
                reqBoolean(o, "decoupledFromP1Restored", p),
                reqBoolean(o, "noGuessedPersonalOwner", p),
                reqBoolean(o, "blockedByDailyStationCd", p),
                reqBoolean(o, "stackDailyRewardPool", p),
                reqStringList(o, "medicines", p)
        );
    }

    private static OneOfTrack parseTrack(Map<String, Object> o, String p) {
        rejectUnknownKeys(o, TRACK_KEYS, p);
        String trackId = reqString(o, "trackId", p);
        OperationKind op = parseEnum(OperationKind.class, reqString(o, "operationKind", p), p + ".operationKind");
        int creditPerEvent = reqInt(o, "creditPerEvent", p);
        int maxEvents = reqInt(o, "maxEvents", p);
        int maxWeightPoints = reqInt(o, "maxWeightPoints", p);
        GoalFilters filters = parseFilters(reqObject(o, "filters", p), p + ".filters");
        return new OneOfTrack(trackId, op, creditPerEvent, maxEvents, maxWeightPoints, filters);
    }

    private static ChapterRewardDefinition parseReward(Map<String, Object> o, String p) {
        rejectUnknownKeys(o, REWARD_KEYS, p);
        Map<String, Integer> sharedPool = reqStringIntMap(o, "sharedPool", p);
        List<RewardChoiceOption> tier10 = parseChoices(reqArray(o, "tier10Choices", p), p + ".tier10Choices");
        List<RewardChoiceOption> tier35 = parseChoices(reqArray(o, "tier35Choices", p), p + ".tier35Choices");
        String mementoId = reqString(o, "guaranteedMementoId", p);
        String mementoLabel = reqString(o, "guaranteedMementoLabel", p);
        if (!o.containsKey("eraRankCoordCouponPolicy")) {
            throw new Era1JsonException("missing required field: " + p + ".eraRankCoordCouponPolicy");
        }
        EraRankCoordCouponPolicy rankPolicy = null;
        Object rpe = o.get("eraRankCoordCouponPolicy");
        if (rpe != null) {
            Map<String, Object> rpo = asObject(rpe, p + ".eraRankCoordCouponPolicy");
            rejectUnknownKeys(rpo, RANK_POLICY_KEYS, p + ".eraRankCoordCouponPolicy");
            rankPolicy = new EraRankCoordCouponPolicy(
                    reqInt(rpo, "rank1", p + ".eraRankCoordCouponPolicy"),
                    reqInt(rpo, "rank2", p + ".eraRankCoordCouponPolicy"),
                    reqInt(rpo, "rank3", p + ".eraRankCoordCouponPolicy"),
                    reqBoolean(rpo, "fillEmptyRanks", p + ".eraRankCoordCouponPolicy")
            );
        }
        boolean oneTier = reqBoolean(o, "oneTierChoiceOnly", p);
        boolean noCap = reqBoolean(o, "noCouponHoldingCap", p);
        boolean landPending = reqBoolean(o, "landRewardsPending12", p);
        Map<String, Integer> tier10Attached = parseAttachedEntitlements(
                o, "tier10AttachedEntitlements", p, TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS);
        Map<String, Integer> tier35Attached = parseAttachedEntitlements(
                o, "tier35AttachedEntitlements", p, TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS);
        return new ChapterRewardDefinition(sharedPool, tier10, tier35, mementoId, mementoLabel, rankPolicy,
                oneTier, noCap, landPending, tier10Attached, tier35Attached);
    }

    private static Map<String, Integer> parseAttachedEntitlements(
            Map<String, Object> obj, String key, String path, int expectedQty) {
        if (!obj.containsKey(key) || obj.get(key) == null) return Map.of();
        Map<String, Integer> values = reqStringIntMap(obj, key, path);
        if (values.size() != 1
                || !values.containsKey(TypedChapterRewardModels.ATTACHED_COUPON_KEY)
                || values.get(TypedChapterRewardModels.ATTACHED_COUPON_KEY) != expectedQty) {
            throw new Era1JsonException("invalid attached entitlements at " + path + "." + key
                    + ": expected exactly {" + TypedChapterRewardModels.ATTACHED_COUPON_KEY
                    + ": " + expectedQty + "}, got " + values);
        }
        return values;
    }

    private static List<RewardChoiceOption> parseChoices(List<Object> arr, String p) {
        List<RewardChoiceOption> out = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            String cp = p + "[" + i + "]";
            Map<String, Object> co = asObject(arr.get(i), cp);
            rejectUnknownKeys(co, CHOICE_KEYS, cp);
            out.add(new RewardChoiceOption(
                    reqString(co, "choiceId", cp),
                    reqInt(co, "tierMinScore", cp),
                    reqStringIntMap(co, "rewards", cp)
            ));
        }
        return out;
    }

    // ---- Strict field helpers ----

    private static void rejectUnknownKeys(Map<String, Object> obj, Set<String> allowed, String path) {
        for (String key : obj.keySet()) {
            if (!allowed.contains(key)) {
                throw new Era1JsonException("unknown JSON field: " + path + "." + key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object el, String path) {
        if (!(el instanceof Map<?, ?> m)) {
            throw new Era1JsonException("expected JSON object at " + path);
        }
        return (Map<String, Object>) m;
    }

    private static Map<String, Object> reqObject(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key) || !(obj.get(key) instanceof Map<?, ?>)) {
            throw new Era1JsonException("missing or non-object field: " + path + "." + key);
        }
        return asObject(obj.get(key), path + "." + key);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> reqArray(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key) || !(obj.get(key) instanceof List<?> l)) {
            throw new Era1JsonException("missing or non-array field: " + path + "." + key);
        }
        return (List<Object>) l;
    }

    private static String reqString(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key) || !(obj.get(key) instanceof String s)) {
            throw new Era1JsonException("missing or non-string field: " + path + "." + key);
        }
        return s;
    }

    private static String optNullableString(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new Era1JsonException("missing required key (may be null): " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) return null;
        if (!(v instanceof String s)) throw new Era1JsonException("expected string or null at " + path + "." + key);
        return s;
    }

    private static boolean reqBoolean(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key) || !(obj.get(key) instanceof Boolean b)) {
            throw new Era1JsonException("missing or non-boolean field: " + path + "." + key);
        }
        return b;
    }

    private static Boolean optNullableBoolean(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new Era1JsonException("missing required key (may be null): " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) return null;
        if (!(v instanceof Boolean b)) throw new Era1JsonException("expected boolean or null at " + path + "." + key);
        return b;
    }

    private static int reqInt(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key) || !(obj.get(key) instanceof JsonNumber n)) {
            throw new Era1JsonException("missing or non-integer field: " + path + "." + key);
        }
        try {
            return Integer.parseInt(n.raw());
        } catch (NumberFormatException ex) {
            throw new Era1JsonException("expected exact integer at " + path + "." + key + ", got " + n.raw());
        }
    }

    private static Double optNullableDouble(Map<String, Object> obj, String key, String path) {
        if (!obj.containsKey(key)) throw new Era1JsonException("missing required key (may be null): " + path + "." + key);
        Object v = obj.get(key);
        if (v == null) return null;
        if (!(v instanceof JsonNumber n)) throw new Era1JsonException("expected number or null at " + path + "." + key);
        return Double.parseDouble(n.raw());
    }

    private static List<String> reqStringList(Map<String, Object> obj, String key, String path) {
        List<Object> arr = reqArray(obj, key, path);
        List<String> out = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            if (!(arr.get(i) instanceof String s)) {
                throw new Era1JsonException("expected string at " + path + "." + key + "[" + i + "]");
            }
            out.add(s);
        }
        return out;
    }

    private static List<Integer> reqIntList(Map<String, Object> obj, String key, String path) {
        List<Object> arr = reqArray(obj, key, path);
        List<Integer> out = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            if (!(arr.get(i) instanceof JsonNumber n)) {
                throw new Era1JsonException("expected integer at " + path + "." + key + "[" + i + "]");
            }
            try {
                out.add(Integer.parseInt(n.raw()));
            } catch (NumberFormatException ex) {
                throw new Era1JsonException("expected exact integer at " + path + "." + key + "[" + i + "]");
            }
        }
        return out;
    }

    private static Map<String, Integer> reqStringIntMap(Map<String, Object> obj, String key, String path) {
        Map<String, Object> mo = reqObject(obj, key, path);
        TreeMap<String, Integer> out = new TreeMap<>();
        for (String k : mo.keySet()) {
            out.put(k, reqInt(mo, k, path + "." + key));
        }
        return out;
    }

    private static <E extends Enum<E>> E parseEnum(Class<E> cls, String raw, String path) {
        try {
            return Enum.valueOf(cls, raw);
        } catch (IllegalArgumentException ex) {
            throw new Era1JsonException("invalid enum value '" + raw + "' for " + cls.getSimpleName() + " at " + path);
        }
    }

    private record JsonNumber(String raw) {}

    /**
     * Parses JSON using Gson 2.15.0 JsonReader (Strictness.STRICT) with a small recursive walk
     * that explicitly rejects duplicate object keys and trailing document tokens.
     */
    private static Object parseWithGsonStrict(String json, String sourceLabel) {
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            Object root = readValue(reader, sourceLabel, "$");
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new Era1JsonException(sourceLabel + ": trailing content after JSON root");
            }
            return root;
        } catch (MalformedJsonException ex) {
            throw new Era1JsonException(sourceLabel + ": malformed JSON: " + ex.getMessage(), ex);
        } catch (IOException ex) {
            throw new Era1JsonException(sourceLabel + ": I/O error reading JSON: " + ex.getMessage(), ex);
        }
    }

    private static Object readValue(JsonReader r, String label, String path) throws IOException {
        JsonToken token = r.peek();
        return switch (token) {
            case BEGIN_OBJECT -> {
                r.beginObject();
                LinkedHashMap<String, Object> map = new LinkedHashMap<>();
                while (r.hasNext()) {
                    String name = r.nextName();
                    if (map.containsKey(name)) {
                        throw new Era1JsonException(label + ": duplicate JSON key at " + path + "." + name);
                    }
                    map.put(name, readValue(r, label, path + "." + name));
                }
                r.endObject();
                yield map;
            }
            case BEGIN_ARRAY -> {
                r.beginArray();
                List<Object> list = new ArrayList<>();
                int idx = 0;
                while (r.hasNext()) {
                    list.add(readValue(r, label, path + "[" + (idx++) + "]"));
                }
                r.endArray();
                yield list;
            }
            case STRING -> r.nextString();
            case NUMBER -> new JsonNumber(r.nextString());
            case BOOLEAN -> r.nextBoolean();
            case NULL -> {
                r.nextNull();
                yield null;
            }
            default -> throw new Era1JsonException(label + ": unexpected JSON token " + token + " at " + path);
        };
    }

    // ---- Deterministic pretty JSON serializer ----

    public static String toPrettyJson(Era1Manifest manifest) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        kvStr(sb, 1, "seasonId", manifest.seasonId(), true);
        kvRaw(sb, 1, "schemaVersion", Integer.toString(manifest.schemaVersion()), true);
        kvStr(sb, 1, "manifestVersion", manifest.manifestVersion(), true);
        kvStr(sb, 1, "mode", manifest.mode().name(), true);

        indent(sb, 1).append("\"siteRegistry\": {\n");
        int si = 0;
        for (SiteRef ref : manifest.siteRegistry().values()) {
            indent(sb, 2).append(q(ref.refId())).append(": {\n");
            kvStr(sb, 3, "displayName", ref.displayName(), true);
            kvStr(sb, 3, "status", ref.status().name(), true);
            kvNullableStr(sb, 3, "worldName", ref.worldName(), true);
            kvNullableRaw(sb, 3, "x", ref.x() == null ? null : Double.toString(ref.x()), true);
            kvNullableRaw(sb, 3, "y", ref.y() == null ? null : Double.toString(ref.y()), true);
            kvNullableRaw(sb, 3, "z", ref.z() == null ? null : Double.toString(ref.z()), false);
            indent(sb, 2).append('}').append(++si < manifest.siteRegistry().size() ? ",\n" : "\n");
        }
        indent(sb, 1).append("},\n");

        indent(sb, 1).append("\"chapters\": [\n");
        for (int ci = 0; ci < manifest.chapters().size(); ci++) {
            ChapterDefinition ch = manifest.chapters().get(ci);
            indent(sb, 2).append("{\n");
            kvRaw(sb, 3, "chapterId", Integer.toString(ch.chapterId()), true);
            kvStr(sb, 3, "chapterCode", ch.chapterCode(), true);
            kvRaw(sb, 3, "era", Integer.toString(ch.era()), true);
            kvStr(sb, 3, "title", ch.title(), true);
            kvRaw(sb, 3, "prerequisites", intArray(ch.prerequisites()), true);
            kvRaw(sb, 3, "stageIds", strArray(ch.stageIds()), true);
            indent(sb, 3).append("\"goals\": [\n");
            for (int gi = 0; gi < ch.goals().size(); gi++) {
                writeGoal(sb, 4, ch.goals().get(gi), gi + 1 < ch.goals().size());
            }
            indent(sb, 3).append("],\n");
            indent(sb, 3).append("\"rewardDefinition\": ");
            writeReward(sb, 3, ch.rewardDefinition());
            sb.append(",\n");
            kvRaw(sb, 3, "modifiesP1OldSignalStationState", Boolean.toString(ch.modifiesP1OldSignalStationState()), true);
            kvRaw(sb, 3, "grantsP1DailySuppliesEarly", Boolean.toString(ch.grantsP1DailySuppliesEarly()), false);
            indent(sb, 2).append('}').append(ci + 1 < manifest.chapters().size() ? ",\n" : "\n");
        }
        indent(sb, 1).append("]\n");
        sb.append("}\n");
        return sb.toString();
    }

    /** Deterministic canonical per-chapter JSON serializer for SeasonLedger content binding. */
    public static String serializeFrozenChapterJson(FrozenChapterContentSnapshot snap) {
        Objects.requireNonNull(snap, "snap");
        StringBuilder sb = new StringBuilder(4096);
        sb.append("{\n");
        kvStr(sb, 1, "formatVersion", snap.formatVersion(), true);
        kvStr(sb, 1, "seasonId", snap.seasonId(), true);
        kvRaw(sb, 1, "schemaVersion", Integer.toString(snap.schemaVersion()), true);
        kvStr(sb, 1, "manifestVersion", snap.manifestVersion(), true);
        kvStr(sb, 1, "mode", snap.mode().name(), true);

        indent(sb, 1).append("\"relevantSites\": {");
        if (snap.relevantSites().isEmpty()) {
            sb.append("},\n");
        } else {
            sb.append("\n");
            int si = 0;
            for (SiteRef ref : new TreeMap<>(snap.relevantSites()).values()) {
                indent(sb, 2).append(q(ref.refId())).append(": {\n");
                kvStr(sb, 3, "displayName", ref.displayName(), true);
                kvStr(sb, 3, "status", ref.status().name(), true);
                kvNullableStr(sb, 3, "worldName", ref.worldName(), true);
                kvNullableRaw(sb, 3, "x", ref.x() == null ? null : Double.toString(ref.x()), true);
                kvNullableRaw(sb, 3, "y", ref.y() == null ? null : Double.toString(ref.y()), true);
                kvNullableRaw(sb, 3, "z", ref.z() == null ? null : Double.toString(ref.z()), false);
                indent(sb, 2).append('}').append(++si < snap.relevantSites().size() ? ",\n" : "\n");
            }
            indent(sb, 1).append("},\n");
        }

        ChapterDefinition ch = snap.chapter();
        indent(sb, 1).append("\"chapter\": {\n");
        kvRaw(sb, 2, "chapterId", Integer.toString(ch.chapterId()), true);
        kvStr(sb, 2, "chapterCode", ch.chapterCode(), true);
        kvRaw(sb, 2, "era", Integer.toString(ch.era()), true);
        kvStr(sb, 2, "title", ch.title(), true);
        kvRaw(sb, 2, "prerequisites", intArray(ch.prerequisites()), true);
        kvRaw(sb, 2, "stageIds", strArray(ch.stageIds()), true);
        indent(sb, 2).append("\"goals\": [\n");
        for (int gi = 0; gi < ch.goals().size(); gi++) {
            writeGoal(sb, 3, ch.goals().get(gi), gi + 1 < ch.goals().size());
        }
        indent(sb, 2).append("],\n");
        indent(sb, 2).append("\"rewardDefinition\": ");
        writeReward(sb, 2, ch.rewardDefinition());
        sb.append(",\n");
        kvRaw(sb, 2, "modifiesP1OldSignalStationState", Boolean.toString(ch.modifiesP1OldSignalStationState()), true);
        kvRaw(sb, 2, "grantsP1DailySuppliesEarly", Boolean.toString(ch.grantsP1DailySuppliesEarly()), false);
        indent(sb, 1).append("}\n");
        sb.append("}\n");
        return sb.toString();
    }

    public static byte[] serializeFrozenChapterJsonBytes(FrozenChapterContentSnapshot snap) {
        return serializeFrozenChapterJson(snap).getBytes(StandardCharsets.UTF_8);
    }

    private static void writeGoal(StringBuilder sb, int lvl, GoalMetadata g, boolean comma) {
        indent(sb, lvl).append("{\n");
        kvStr(sb, lvl + 1, "goalId", g.goalId(), true);
        kvRaw(sb, lvl + 1, "stageIndex", Integer.toString(g.stageIndex()), true);
        kvRaw(sb, lvl + 1, "mandatory", Boolean.toString(g.mandatory()), true);
        kvStr(sb, lvl + 1, "operationKind", g.operationKind().name(), true);
        kvRaw(sb, lvl + 1, "target", Integer.toString(g.target()), true);
        kvRaw(sb, lvl + 1, "weightPct", Integer.toString(g.weightPct()), true);
        kvNullableStr(sb, lvl + 1, "parentDisplayGroup", g.parentDisplayGroup(), true);
        kvNullableStr(sb, lvl + 1, "itemMaterial", g.itemMaterial(), true);
        kvNullableStr(sb, lvl + 1, "blockMaterial", g.blockMaterial(), true);
        kvRaw(sb, lvl + 1, "facilityComponents", intMap(g.facilityComponents()), true);
        kvRaw(sb, lvl + 1, "siteRefs", strArray(g.siteRefs()), true);
        kvNullableStr(sb, lvl + 1, "slimefunMachineId", g.slimefunMachineId(), true);
        kvNullableStr(sb, lvl + 1, "leaseServiceRef", g.leaseServiceRef(), true);
        kvNullableStr(sb, lvl + 1, "mobTagPdc", g.mobTagPdc(), true);
        kvNullableStr(sb, lvl + 1, "milestoneEffect", g.milestoneEffect(), true);
        kvNullableRaw(sb, lvl + 1, "modifiesP1OldSignalStationState",
                g.modifiesP1OldSignalStationState() == null ? null : g.modifiesP1OldSignalStationState().toString(), true);
        kvNullableStr(sb, lvl + 1, "bonusCondition", g.bonusCondition(), true);
        indent(sb, lvl + 1).append("\"filters\": ");
        writeFilters(sb, lvl + 1, g.filters());
        sb.append(",\n");
        indent(sb, lvl + 1).append("\"oneOfTracks\": ");
        if (g.oneOfTracks().isEmpty()) {
            sb.append("[],\n");
        } else {
            sb.append("[\n");
            for (int ti = 0; ti < g.oneOfTracks().size(); ti++) {
                OneOfTrack tr = g.oneOfTracks().get(ti);
                indent(sb, lvl + 2).append("{\n");
                kvStr(sb, lvl + 3, "trackId", tr.trackId(), true);
                kvStr(sb, lvl + 3, "operationKind", tr.operationKind().name(), true);
                kvRaw(sb, lvl + 3, "creditPerEvent", Integer.toString(tr.creditPerEvent()), true);
                kvRaw(sb, lvl + 3, "maxEvents", Integer.toString(tr.maxEvents()), true);
                kvRaw(sb, lvl + 3, "maxWeightPoints", Integer.toString(tr.maxWeightPoints()), true);
                indent(sb, lvl + 3).append("\"filters\": ");
                writeFilters(sb, lvl + 3, tr.filters());
                sb.append("\n");
                indent(sb, lvl + 2).append('}').append(ti + 1 < g.oneOfTracks().size() ? ",\n" : "\n");
            }
            indent(sb, lvl + 1).append("],\n");
        }
        kvNullableStr(sb, lvl + 1, "ledgerBlockerNote", g.ledgerBlockerNote(), false);
        indent(sb, lvl).append('}').append(comma ? ",\n" : "\n");
    }

    private static void writeFilters(StringBuilder sb, int lvl, GoalFilters f) {
        sb.append("{\n");
        kvRaw(sb, lvl + 1, "requirePlayerDamage", Boolean.toString(f.requirePlayerDamage()), true);
        kvRaw(sb, lvl + 1, "excludeAutomatedDeath", Boolean.toString(f.excludeAutomatedDeath()), true);
        kvRaw(sb, lvl + 1, "excludeDefenseEventMobs", Boolean.toString(f.excludeDefenseEventMobs()), true);
        kvRaw(sb, lvl + 1, "requireManagedZombie", Boolean.toString(f.requireManagedZombie()), true);
        kvRaw(sb, lvl + 1, "excludeTurnedZombie", Boolean.toString(f.excludeTurnedZombie()), true);
        kvRaw(sb, lvl + 1, "requireSpecificVariant", Boolean.toString(f.requireSpecificVariant()), true);
        kvRaw(sb, lvl + 1, "preferredVariants", strArray(f.preferredVariants()), true);
        kvRaw(sb, lvl + 1, "requireBloodMoonWait", Boolean.toString(f.requireBloodMoonWait()), true);
        kvRaw(sb, lvl + 1, "requireFullGrowthAge", Boolean.toString(f.requireFullGrowthAge()), true);
        kvRaw(sb, lvl + 1, "disallowCoordCouponShortcut", Boolean.toString(f.disallowCoordCouponShortcut()), true);
        kvRaw(sb, lvl + 1, "verifyAllAtomicReadOnly", Boolean.toString(f.verifyAllAtomicReadOnly()), true);
        kvRaw(sb, lvl + 1, "allowExistingFacilityVerify", Boolean.toString(f.allowExistingFacilityVerify()), true);
        kvRaw(sb, lvl + 1, "allowPublicOrOwnLegitCamp", Boolean.toString(f.allowPublicOrOwnLegitCamp()), true);
        kvRaw(sb, lvl + 1, "decoupledFromP1Restored", Boolean.toString(f.decoupledFromP1Restored()), true);
        kvRaw(sb, lvl + 1, "noGuessedPersonalOwner", Boolean.toString(f.noGuessedPersonalOwner()), true);
        kvRaw(sb, lvl + 1, "blockedByDailyStationCd", Boolean.toString(f.blockedByDailyStationCd()), true);
        kvRaw(sb, lvl + 1, "stackDailyRewardPool", Boolean.toString(f.stackDailyRewardPool()), true);
        kvRaw(sb, lvl + 1, "medicines", strArray(f.medicines()), false);
        indent(sb, lvl).append('}');
    }

    private static void writeReward(StringBuilder sb, int lvl, ChapterRewardDefinition r) {
        sb.append("{\n");
        kvRaw(sb, lvl + 1, "sharedPool", intMap(r.sharedPool()), true);
        indent(sb, lvl + 1).append("\"tier10Choices\": ");
        writeChoices(sb, lvl + 1, r.tier10Choices());
        sb.append(",\n");
        indent(sb, lvl + 1).append("\"tier35Choices\": ");
        writeChoices(sb, lvl + 1, r.tier35Choices());
        sb.append(",\n");
        kvStr(sb, lvl + 1, "guaranteedMementoId", r.guaranteedMementoId(), true);
        kvStr(sb, lvl + 1, "guaranteedMementoLabel", r.guaranteedMementoLabel(), true);
        if (r.eraRankCoordCouponPolicy() == null) {
            kvRaw(sb, lvl + 1, "eraRankCoordCouponPolicy", "null", true);
        } else {
            EraRankCoordCouponPolicy rp = r.eraRankCoordCouponPolicy();
            indent(sb, lvl + 1).append("\"eraRankCoordCouponPolicy\": {")
                    .append("\"rank1\": ").append(rp.rank1())
                    .append(", \"rank2\": ").append(rp.rank2())
                    .append(", \"rank3\": ").append(rp.rank3())
                    .append(", \"fillEmptyRanks\": ").append(rp.fillEmptyRanks())
                    .append("},\n");
        }
        kvRaw(sb, lvl + 1, "oneTierChoiceOnly", Boolean.toString(r.oneTierChoiceOnly()), true);
        kvRaw(sb, lvl + 1, "noCouponHoldingCap", Boolean.toString(r.noCouponHoldingCap()), true);
        boolean hasT10Attached = !r.tier10AttachedEntitlements().isEmpty();
        boolean hasT35Attached = !r.tier35AttachedEntitlements().isEmpty();
        kvRaw(sb, lvl + 1, "landRewardsPending12", Boolean.toString(r.landRewardsPending12()), hasT10Attached || hasT35Attached);
        if (hasT10Attached) {
            kvRaw(sb, lvl + 1, "tier10AttachedEntitlements", intMap(r.tier10AttachedEntitlements()), hasT35Attached);
        }
        if (hasT35Attached) {
            kvRaw(sb, lvl + 1, "tier35AttachedEntitlements", intMap(r.tier35AttachedEntitlements()), false);
        }
        indent(sb, lvl).append('}');
    }

    private static void writeChoices(StringBuilder sb, int lvl, List<RewardChoiceOption> list) {
        sb.append("[\n");
        for (int i = 0; i < list.size(); i++) {
            RewardChoiceOption c = list.get(i);
            indent(sb, lvl + 1).append("{\"choiceId\": ").append(q(c.choiceId()))
                    .append(", \"tierMinScore\": ").append(c.tierMinScore())
                    .append(", \"rewards\": ").append(intMap(c.rewards()))
                    .append('}').append(i + 1 < list.size() ? ",\n" : "\n");
        }
        indent(sb, lvl).append(']');
    }

    private static StringBuilder indent(StringBuilder sb, int lvl) {
        return sb.append("  ".repeat(lvl));
    }

    private static void kvStr(StringBuilder sb, int lvl, String k, String v, boolean comma) {
        indent(sb, lvl).append(q(k)).append(": ").append(q(v)).append(comma ? ",\n" : "\n");
    }

    private static void kvNullableStr(StringBuilder sb, int lvl, String k, String v, boolean comma) {
        indent(sb, lvl).append(q(k)).append(": ").append(v == null ? "null" : q(v)).append(comma ? ",\n" : "\n");
    }

    private static void kvRaw(StringBuilder sb, int lvl, String k, String v, boolean comma) {
        indent(sb, lvl).append(q(k)).append(": ").append(v).append(comma ? ",\n" : "\n");
    }

    private static void kvNullableRaw(StringBuilder sb, int lvl, String k, String v, boolean comma) {
        indent(sb, lvl).append(q(k)).append(": ").append(v == null ? "null" : v).append(comma ? ",\n" : "\n");
    }

    private static String intMap(Map<String, Integer> m) {
        if (m.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder("{");
        int i = 0;
        for (var e : new TreeMap<>(m).entrySet()) {
            if (i++ > 0) sb.append(", ");
            sb.append(q(e.getKey())).append(": ").append(e.getValue());
        }
        return sb.append('}').toString();
    }

    private static String strArray(List<String> list) {
        if (list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(q(list.get(i)));
        }
        return sb.append(']').toString();
    }

    private static String intArray(List<Integer> list) {
        if (list.isEmpty()) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        return sb.append(']').toString();
    }

    private static String q(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}
