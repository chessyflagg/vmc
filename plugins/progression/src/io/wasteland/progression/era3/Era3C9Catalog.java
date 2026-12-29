package io.wasteland.progression.era3;

import io.wasteland.progression.era3.Era3C9Models.C9Goal;
import io.wasteland.progression.era3.Era3C9Models.C9Restrictions;
import io.wasteland.progression.era3.Era3C9Models.C9Site;
import io.wasteland.progression.era3.Era3C9Models.CompiledC9;
import io.wasteland.progression.era3.Era3C9Models.Era3C9Content;
import io.wasteland.progression.era3.Era3C9Models.GoalOperation;
import io.wasteland.progression.fullseason.FullSeasonCompiler;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels.ChapterView;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.fullseason.FullSeasonModels.RewardCatalogEntry;
import io.wasteland.progression.fullseason.FullSeasonModels.SiteEntry;
import io.wasteland.progression.fullseason.FullSeasonModels.SiteStatus;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.ChapterContentBinding;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Reviewable compiler/freezer/decoder for the isolated Era III C9 chapter ("工业化生产").
 *
 * <p>Source policy:
 * <ul>
 *   <li>{@code C9-CANONICAL-SOURCE.json} is the normalized signature input produced by
 *       {@link FullSeasonCompiler#chapterSignature}; it must canonical-match chapter 9 of
 *       {@code reference/full-season-candidate.json} and its SHA-256 must equal the compiler signature.</li>
 *   <li>All four stages, eleven goals (ten mandatory + one optional), targets, weights (mandatory sum 100),
 *       parent display groups, native Slimefun machine ids / components, site refs, milestone and restrictions
 *       are pinned to the canonical chapter shape.</li>
 *   <li>Coordinates / persisted engineer NPC identity come ONLY from an explicit Root-confirmed
 *       {@link Era3C9SiteFixture}; the hub coordinates are additionally pinned to canonical -53/76/34 and
 *       (at opening / engine construction) must equal the already frozen C6 hub site.</li>
 *   <li>Frozen content is bound into the existing {@link SeasonLedger} through the existing
 *       {@link ChapterContentBinding}. No second ledger and no C1-C8 format/hash rewrite occurs.</li>
 *   <li>The candidate reward definition is retained only as read-only {@code sourceRewardDefinition}; the
 *       active frozen shared pool is EMPTY and no active root {@code rewardDefinition} is serialized. No
 *       reward is granted by this slice.</li>
 * </ul>
 */
public final class Era3C9Catalog {
    private Era3C9Catalog() {}

    private static final String REFUSED = "ERA3_C9_REFUSED: ";

    private static final Set<String> ROOT_KEYS = Set.of(
            "formatVersion", "seasonId", "sourceSeasonId", "schemaVersion", "sourceSchemaVersion",
            "manifestVersion", "sourceManifestSignature", "sourceCanonicalSignature", "mode", "worldName",
            "engineerNpcId", "engineerNpcUuid", "stageIds", "sites", "goals",
            "sourceChapterCanonicalJson", "sourceSignatureInputCanonicalJson", "sourceRewardDefinition");
    private static final Set<String> SITE_KEYS = Set.of("displayName", "worldName", "x", "y", "z", "synthetic");
    private static final Set<String> GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "slimefunMachineId", "slimefunComponents",
            "siteRefs", "milestoneEffect", "eventSource", "restrictions");
    private static final Set<String> RESTRICTION_KEYS = Set.of(
            "allowExistingFacilityVerify", "verifyAllAtomicReadOnly", "noGuessedPersonalOwner");
    private static final Set<String> SOURCE_SIGNATURE_ROOT_KEYS = Set.of(
            "format", "seasonId", "schemaVersion", "manifestVersion", "worldName", "chapterId", "chapter",
            "relevantSites", "typedRewardCatalog", "policyRefs");
    private static final Set<String> SOURCE_CHAPTER_KEYS = Set.of(
            "chapterId", "chapterCode", "era", "title", "prerequisites", "stageIds", "goals",
            "rewardDefinition");
    private static final Set<String> SOURCE_GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "slimefunMachineId", "slimefunComponents",
            "siteRefs", "milestoneEffect", "eventSource",
            "allowExistingFacilityVerify", "verifyAllAtomicReadOnly", "noGuessedPersonalOwner");
    private static final Set<String> SITE_IDS = Set.of(
            Era3C9Models.ENGINEER_SITE_ID,
            Era3C9Models.HUB_SITE_ID);
    private static final Set<String> SOURCE_SITE_KEYS = Set.of(
            "displayName", "hideBeforeDiscovery", "provenance", "status", "unlockChapterId",
            "worldName", "x", "y", "z");

    /** Exact canonical raw labels of the two source site registry entries (validated, never copied to labels). */
    private static final String ENGINEER_SOURCE_DISPLAY = "营地工程师NPC（建议并入公共枢纽W1，待精确绑定）";
    private static final String ENGINEER_SOURCE_PROVENANCE = "pending site survey & NPC placement";
    private static final String HUB_SOURCE_DISPLAY = "西部公用营地候选W1（7x7平坦x[-56,-50],z[31,37],y76，待授权与槽位验证）";
    private static final String HUB_SOURCE_PROVENANCE = "13/ROOT-TERRAIN-SURVEY-2.md";

    private static final C9Restrictions FACILITY_GUARD = new C9Restrictions(true, true, false);
    private static final C9Restrictions TEAM_ORDER_GUARD = new C9Restrictions(false, false, true);

    /** Every frozen goal is pinned here in canonical source order; changes are rejected, never corrected. */
    private static final List<C9Goal> EXPECTED_GOALS = List.of(
            new C9Goal(Era3C9Models.GOAL_NPC_BRIEF, 1, true, GoalOperation.NPC_INTERACT,
                    1, 5, null, null, null, List.of(),
                    List.of(Era3C9Models.ENGINEER_SITE_ID), null, null, C9Restrictions.NONE),
            new C9Goal(Era3C9Models.GOAL_VERIFY_INDUSTRIAL_LINE, 1, true, GoalOperation.FACILITY_VERIFY,
                    1, 10, null, null, null,
                    List.of(Era3C9Models.MACHINE_ENERGY_REGULATOR,
                            Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER,
                            Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY),
                    List.of(Era3C9Models.HUB_SITE_ID), null, null, FACILITY_GUARD),
            new C9Goal(Era3C9Models.GOAL_DELIVER_IRON_INGOT, 2, true, GoalOperation.DELIVER,
                    40, 8, "c9_supply_metals", "IRON_INGOT", null, List.of(),
                    List.of(), null, null, C9Restrictions.NONE),
            new C9Goal(Era3C9Models.GOAL_DELIVER_COPPER_INGOT, 2, true, GoalOperation.DELIVER,
                    32, 6, "c9_supply_metals", "COPPER_INGOT", null, List.of(),
                    List.of(), null, null, C9Restrictions.NONE),
            new C9Goal(Era3C9Models.GOAL_DELIVER_GOLD_INGOT, 2, true, GoalOperation.DELIVER,
                    16, 6, "c9_supply_metals", "GOLD_INGOT", null, List.of(),
                    List.of(), null, null, C9Restrictions.NONE),
            new C9Goal(Era3C9Models.GOAL_DELIVER_REDSTONE, 2, true, GoalOperation.DELIVER,
                    32, 5, "c9_supply_components", "REDSTONE", null, List.of(),
                    List.of(), null, null, C9Restrictions.NONE),
            new C9Goal(Era3C9Models.GOAL_TEAM_WASHER_ORDER, 3, true, GoalOperation.TEAM_PRODUCTION_ORDER,
                    6, 20, null, null, Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER, List.of(),
                    List.of(), null, Era3C9Models.EVENT_SOURCE, TEAM_ORDER_GUARD),
            new C9Goal(Era3C9Models.GOAL_TEAM_INGOT_FACTORY_ORDER, 3, true, GoalOperation.TEAM_PRODUCTION_ORDER,
                    6, 20, null, null, Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY, List.of(),
                    List.of(), null, Era3C9Models.EVENT_SOURCE, TEAM_ORDER_GUARD),
            new C9Goal(Era3C9Models.GOAL_DELIVER_COAL_BATCH, 4, true, GoalOperation.DELIVER,
                    48, 5, null, "COAL", null, List.of(),
                    List.of(), null, null, C9Restrictions.NONE),
            new C9Goal(Era3C9Models.GOAL_CHAIN_SIGNOFF, 4, true, GoalOperation.NPC_INTERACT,
                    1, 15, null, null, null, List.of(),
                    List.of(Era3C9Models.ENGINEER_SITE_ID),
                    Era3C9Models.MILESTONE_INDUSTRIAL_LINE_COMPLETE, null, C9Restrictions.NONE),
            new C9Goal(Era3C9Models.GOAL_OPT_OIL_PUMP_VERIFY, 3, false, GoalOperation.FACILITY_VERIFY,
                    1, 0, null, null, null, List.of(Era3C9Models.MACHINE_OIL_PUMP),
                    List.of(Era3C9Models.HUB_SITE_ID), null, null, FACILITY_GUARD)
    );

    /** Candidate reward definition is retained for review only; no active C9 pool is frozen in this slice. */
    public static final Map<String, Integer> ACTIVE_FROZEN_SHARED_POOL = Map.of();

    /** Primary compile entry: real C9 canonical source + full-season candidate + ledger season + QA fixture. */
    public static CompiledC9 compile(Path c9SourceJson, Path fullSeasonJson, String ledgerSeasonId,
                                     Era3C9SiteFixture fixture) {
        Objects.requireNonNull(c9SourceJson, "c9SourceJson");
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        Objects.requireNonNull(fixture, "fixture");
        if (ledgerSeasonId == null || !ledgerSeasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException(REFUSED + "invalid ledger seasonId");
        }
        Map<String, Object> sourceRaw = FullSeasonJson.readObjectFile(c9SourceJson);
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        ChapterView candidateChapter = findChapter9(manifest);
        validateSourceSignatureInputAgainstManifest(sourceRaw, manifest, candidateChapter);
        return compileInternal(sourceRaw, manifest, candidateChapter, ledgerSeasonId, fixture);
    }

    /** Convenience: freezes using the candidate's own seasonId. */
    public static CompiledC9 compile(Path c9SourceJson, Path fullSeasonJson, Era3C9SiteFixture fixture) {
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        return compile(c9SourceJson, fullSeasonJson, manifest.seasonId(), fixture);
    }

    private static ChapterView findChapter9(FullSeasonManifest manifest) {
        return manifest.chapters().stream()
                .filter(c -> c.chapterId() == Era3C9Models.CHAPTER_ID)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(REFUSED + "full-season candidate has no chapter 9"));
    }

    private static CompiledC9 compileInternal(Map<String, Object> sourceRaw, FullSeasonManifest manifest,
                                              ChapterView candidateChapter, String ledgerSeasonId,
                                              Era3C9SiteFixture fixture) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(candidateChapter, "candidateChapter");
        Objects.requireNonNull(fixture, "fixture");
        if (!"PRODUCTION_CANDIDATE".equals(manifest.mode()) || manifest.activationAllowedFlag()) {
            throw new IllegalStateException(REFUSED
                    + "full-season candidate must remain PRODUCTION_CANDIDATE with activationAllowed=false");
        }
        if (!Era3C9Models.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw new IllegalStateException(REFUSED + "unexpected candidate world: " + manifest.worldName());
        }
        if (manifest.schemaVersion() != Era3C9Models.SOURCE_SCHEMA_VERSION) {
            throw refused("candidate schemaVersion must be 2, got " + manifest.schemaVersion());
        }
        if (!Era3C9Models.MANIFEST_VERSION.equals(manifest.manifestVersion())) {
            throw refused("candidate manifestVersion mismatch: " + manifest.manifestVersion());
        }
        if (!Era3C9Models.SOURCE_SEASON_ID.equals(manifest.seasonId())) {
            throw refused("candidate source seasonId mismatch: " + manifest.seasonId());
        }

        Map<String, Object> chapterRaw = FullSeasonJson.reqObject(sourceRaw, "chapter", "$.c9Source");
        List<C9Goal> parsedGoals = validateSourceChapterRaw(chapterRaw);
        validateCandidateSiteRegistry(manifest);
        validateSourceRelevantSites(FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.c9Source"));
        validateSourcePolicyRefs(FullSeasonJson.reqObject(sourceRaw, "policyRefs", "$.c9Source"));
        validateFixtureAgainstCanonical(fixture);

        String sourceCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceRaw));
        String sourceSignature = FullSeasonJson.sha256Hex(sourceCanonical);
        String compilerSignature = FullSeasonCompiler.chapterSignature(manifest, candidateChapter);
        if (!sourceSignature.equals(compilerSignature)) {
            throw refused("C9 canonical source signature differs from FullSeasonCompiler chapter 9 signature");
        }

        Map<String, C9Site> sites = new TreeMap<>();
        sites.put(Era3C9Models.ENGINEER_SITE_ID, new C9Site(
                Era3C9Models.ENGINEER_SITE_ID, Era3C9Models.ENGINEER_DISPLAY, fixture.worldName(),
                fixture.engineerX(), fixture.engineerY(), fixture.engineerZ()));
        sites.put(Era3C9Models.HUB_SITE_ID, new C9Site(
                Era3C9Models.HUB_SITE_ID, Era3C9Models.HUB_DISPLAY, fixture.worldName(),
                fixture.hubX(), fixture.hubY(), fixture.hubZ()));

        String sourceChapterCanonicalJson = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapterRaw));
        Map<String, Object> sourceReward = toRewardMap(chapterRaw.get("rewardDefinition"));
        String sourceManifestSig;
        try {
            sourceManifestSig = manifest.manifestSignature();
        } catch (RuntimeException ex) {
            throw new IllegalStateException(REFUSED + "candidate manifest signature unavailable", ex);
        }
        Era3C9Content content = new Era3C9Content(
                Era3C9Models.FORMAT_VERSION,
                ledgerSeasonId,
                manifest.seasonId(),
                Era3C9Models.LEDGER_SCHEMA_VERSION,
                Era3C9Models.SOURCE_SCHEMA_VERSION,
                manifest.manifestVersion(),
                sourceManifestSig,
                sourceSignature,
                Era3C9Models.MODE_TEST_ONLY_SYNTHETIC,
                fixture.worldName(),
                fixture.engineerNpcId(),
                fixture.engineerNpcUuid(),
                Era3C9Models.STAGE_IDS,
                sites,
                parsedGoals,
                sourceChapterCanonicalJson,
                sourceCanonical,
                sourceReward);
        validateContent(content);

        String canonicalJson = FullSeasonJson.canonicalize(toRoot(content));
        byte[] bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > io.wasteland.progression.season.SeasonModels.MAX_CHAPTER_CONTENT_BYTES) {
            throw new IllegalStateException(REFUSED + "C9 frozen content exceeds ledger byte limit: " + bytes.length);
        }
        List<GoalSpec> specs = content.goals().stream().map(C9Goal::toGoalSpec).toList();
        FrozenChapterRules rules = FrozenChapterRules.freezeWithContent(
                ledgerSeasonId,
                Era3C9Models.LEDGER_SCHEMA_VERSION,
                Era3C9Models.CHAPTER_ID,
                Era3C9Models.ERA,
                List.of(8),
                specs,
                ACTIVE_FROZEN_SHARED_POOL,
                manifest.manifestVersion(),
                Era3C9Models.FORMAT_VERSION,
                bytes);
        Era3C9Content decoded = decodeFrozenRules(rules);
        String signature = rules.contentBindingOpt().orElseThrow().contentHash();
        return new CompiledC9(rules, decoded, signature, sourceSignature, canonicalJson);
    }

    private static void validateFixtureAgainstCanonical(Era3C9SiteFixture fixture) {
        if (!Era3C9Models.REQUIRED_WORLD.equals(fixture.worldName()) || !fixture.rootConfirmed()) {
            throw refused("C9 fixture must be an explicit Root-confirmed wasteland fixture");
        }
        if (Double.compare(fixture.hubX(), Era3C9Models.HUB_X) != 0
                || Double.compare(fixture.hubY(), Era3C9Models.HUB_Y) != 0
                || Double.compare(fixture.hubZ(), Era3C9Models.HUB_Z) != 0) {
            throw refused("C9 fixture hub coordinates must equal the frozen candidate_w1_west_hub -53/76/34");
        }
    }

    private static void validateSourceSignatureInputAgainstManifest(
            Map<String, Object> sourceRaw, FullSeasonManifest manifest, ChapterView candidateChapter) {
        rejectUnknownKeys(sourceRaw, SOURCE_SIGNATURE_ROOT_KEYS, "$.c9Source");
        for (String key : SOURCE_SIGNATURE_ROOT_KEYS) {
            if (!sourceRaw.containsKey(key)) throw refused("missing source signature field: " + key);
        }
        if (!Era3C9Models.SOURCE_SIGNATURE_FORMAT.equals(
                FullSeasonJson.reqString(sourceRaw, "format", "$.c9Source"))) {
            throw refused("C9 source format must be " + Era3C9Models.SOURCE_SIGNATURE_FORMAT);
        }
        if (!manifest.seasonId().equals(FullSeasonJson.reqString(sourceRaw, "seasonId", "$.c9Source"))
                || !Era3C9Models.SOURCE_SEASON_ID.equals(manifest.seasonId())) {
            throw refused("C9 source seasonId mismatch");
        }
        if (FullSeasonJson.reqInt(sourceRaw, "schemaVersion", "$.c9Source") != manifest.schemaVersion()
                || manifest.schemaVersion() != Era3C9Models.SOURCE_SCHEMA_VERSION) {
            throw refused("C9 source schemaVersion mismatch");
        }
        if (!manifest.manifestVersion().equals(FullSeasonJson.reqString(sourceRaw, "manifestVersion", "$.c9Source"))
                || !Era3C9Models.MANIFEST_VERSION.equals(manifest.manifestVersion())) {
            throw refused("C9 source manifestVersion mismatch");
        }
        if (!manifest.worldName().equals(FullSeasonJson.reqString(sourceRaw, "worldName", "$.c9Source"))
                || !Era3C9Models.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw refused("C9 source worldName mismatch");
        }
        if (FullSeasonJson.reqInt(sourceRaw, "chapterId", "$.c9Source") != Era3C9Models.CHAPTER_ID) {
            throw refused("C9 source chapterId must be 9");
        }

        Map<String, Object> chapterRaw = FullSeasonJson.reqObject(sourceRaw, "chapter", "$.c9Source");
        validateSourceChapterRaw(chapterRaw);
        validateSourceChapterRaw(candidateChapter.raw());
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapterRaw))
                .equals(FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(candidateChapter.raw())))) {
            throw refused("C9 canonical source chapter differs from full-season candidate chapter 9");
        }

        Map<String, Object> sourceSites = FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.c9Source");
        if (!sourceSites.keySet().equals(SITE_IDS)) {
            throw refused("C9 source relevantSites must be exactly the two referenced sites");
        }
        for (String refId : SITE_IDS) {
            Map<String, Object> sourceSite = FullSeasonJson.asObject(
                    sourceSites.get(refId), "$.c9Source.relevantSites." + refId);
            SiteEntry entry = manifest.siteRegistry().get(refId);
            if (entry == null) throw refused("candidate site registry missing " + refId);
            String sourceCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceSite));
            String manifestCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(entry.raw()));
            if (!sourceCanonical.equals(manifestCanonical)) {
                throw refused("C9 source relevantSites differs from candidate site registry for " + refId);
            }
        }

        Map<String, Object> sourceCatalog = FullSeasonJson.reqObject(sourceRaw, "typedRewardCatalog", "$.c9Source");
        TreeMap<String, Object> manifestCatalog = new TreeMap<>();
        for (var e : manifest.rewardCatalog().entrySet()) {
            RewardCatalogEntry entry = e.getValue();
            manifestCatalog.put(e.getKey(), entry.raw());
        }
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceCatalog))
                .equals(FullSeasonJson.canonicalize(manifestCatalog))) {
            throw refused("C9 source typedRewardCatalog differs from candidate reward catalog");
        }

        Map<String, Object> sourcePolicies = FullSeasonJson.reqObject(sourceRaw, "policyRefs", "$.c9Source");
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourcePolicies))
                .equals(FullSeasonJson.canonicalize(manifest.policyRefs()))) {
            throw refused("C9 source policyRefs differ from candidate policyRefs");
        }
    }

    private static void validateCandidateSiteRegistry(FullSeasonManifest manifest) {
        SiteEntry engineer = manifest.siteRegistry().get(Era3C9Models.ENGINEER_SITE_ID);
        if (engineer == null || engineer.status() != SiteStatus.TBD_FIELD_SURVEY
                || engineer.isInventedCoordinateSet() || !engineer.hideBeforeDiscovery()
                || engineer.unlockChapterId() == null || engineer.unlockChapterId() != 5) {
            throw refused("TBD_FIELD_SURVEY_ENGINEER_NPC must remain an unlocated hidden TBD site unlocked at C5; "
                    + "coordinates come only from Root's explicit C9 fixture");
        }
        SiteEntry hub = manifest.siteRegistry().get(Era3C9Models.HUB_SITE_ID);
        if (hub == null || hub.status() != SiteStatus.CANDIDATE_NOT_AUTHORIZED || !hub.hasCoordinates()
                || !Era3C9Models.REQUIRED_WORLD.equals(hub.worldName())
                || hub.hideBeforeDiscovery()
                || hub.unlockChapterId() == null || hub.unlockChapterId() != 1
                || hub.x() == null || hub.y() == null || hub.z() == null
                || Double.compare(hub.x(), Era3C9Models.HUB_X) != 0
                || Double.compare(hub.y(), Era3C9Models.HUB_Y) != 0
                || Double.compare(hub.z(), Era3C9Models.HUB_Z) != 0) {
            throw refused("candidate_w1_west_hub must remain CANDIDATE_NOT_AUTHORIZED at wasteland -53/76/34");
        }
    }

    private static List<C9Goal> validateSourceChapterRaw(Map<String, Object> raw) {
        rejectUnknownKeys(raw, SOURCE_CHAPTER_KEYS, "$.c9Content");
        for (String key : SOURCE_CHAPTER_KEYS) {
            if (!raw.containsKey(key)) throw refused("missing source chapter field: " + key);
        }
        if (FullSeasonJson.reqInt(raw, "chapterId", "$.c9Content") != Era3C9Models.CHAPTER_ID) {
            throw refused("source chapterId must be 9");
        }
        if (!Era3C9Models.CHAPTER_CODE.equals(FullSeasonJson.reqString(raw, "chapterCode", "$.c9Content"))) {
            throw refused("source chapterCode mismatch");
        }
        if (FullSeasonJson.reqInt(raw, "era", "$.c9Content") != Era3C9Models.ERA) {
            throw refused("source chapter 9 era must be 2 (Era III)");
        }
        if (!Era3C9Models.CHAPTER_TITLE.equals(FullSeasonJson.reqString(raw, "title", "$.c9Content"))) {
            throw refused("source chapter 9 title mismatch");
        }
        if (!List.of(8).equals(FullSeasonJson.reqIntList(raw, "prerequisites", "$.c9Content"))) {
            throw refused("source chapter 9 prerequisites must be [8]");
        }
        if (!Era3C9Models.STAGE_IDS.equals(FullSeasonJson.reqStringList(raw, "stageIds", "$.c9Content"))) {
            throw refused("source chapter 9 stageIds differ from the authorized four stages");
        }
        List<Object> goalsRaw = FullSeasonJson.reqArray(raw, "goals", "$.c9Content");
        if (goalsRaw.size() != EXPECTED_GOALS.size()) {
            throw refused("source chapter 9 goal count must be " + EXPECTED_GOALS.size()
                    + ", got " + goalsRaw.size());
        }
        List<C9Goal> parsed = new ArrayList<>(goalsRaw.size());
        for (int i = 0; i < goalsRaw.size(); i++) {
            String gp = "$.c9Content.goals[" + i + "]";
            Map<String, Object> go = FullSeasonJson.asObject(goalsRaw.get(i), gp);
            rejectUnknownKeys(go, SOURCE_GOAL_KEYS, gp);
            C9Goal goal = parseGoal(go, gp);
            C9Goal expected = EXPECTED_GOALS.get(i);
            if (!expected.goalId().equals(goal.goalId())) {
                throw refused("goal order/id mismatch at index " + i
                        + ": expected " + expected.goalId() + " got " + goal.goalId());
            }
            if (!expected.equals(goal)) {
                throw refused("source goal differs from the authorized C9 shape: " + expected.goalId());
            }
            parsed.add(goal);
        }
        int mandatoryWeight = 0;
        Set<Integer> mandatoryStages = new java.util.TreeSet<>();
        for (C9Goal g : parsed) {
            if (g.mandatory()) {
                mandatoryWeight += g.weightPct();
                mandatoryStages.add(g.stageIndex());
            }
        }
        if (mandatoryWeight != 100) {
            throw refused("chapter 9 mandatory weights must sum to 100, got " + mandatoryWeight);
        }
        for (int s = 1; s <= Era3C9Models.STAGE_IDS.size(); s++) {
            if (!mandatoryStages.contains(s)) throw refused("chapter 9 stage " + s + " has no mandatory goal");
        }
        Map<String, Object> reward = FullSeasonJson.reqObject(raw, "rewardDefinition", "$.c9Content");
        if (reward.isEmpty()) throw refused("source chapter 9 rewardDefinition archive must not be empty");
        return List.copyOf(parsed);
    }

    private static C9Goal parseGoal(Map<String, Object> go, String gp) {
        String goalId = FullSeasonJson.reqString(go, "goalId", gp);
        int stageIndex = FullSeasonJson.reqInt(go, "stageIndex", gp);
        boolean mandatory = FullSeasonJson.reqBoolean(go, "mandatory", gp);
        GoalOperation op;
        try {
            op = GoalOperation.valueOf(FullSeasonJson.reqString(go, "operationKind", gp));
        } catch (IllegalArgumentException ex) {
            throw refused("unknown source C9 operation at " + gp);
        }
        int target = FullSeasonJson.reqInt(go, "target", gp);
        int weightPct = FullSeasonJson.reqInt(go, "weightPct", gp);
        String parent = FullSeasonJson.optString(go, "parentDisplayGroup", gp);
        String item = FullSeasonJson.optString(go, "itemMaterial", gp);
        String machine = FullSeasonJson.optString(go, "slimefunMachineId", gp);
        List<String> components = FullSeasonJson.optStringList(go, "slimefunComponents", gp);
        List<String> siteRefs = FullSeasonJson.optStringList(go, "siteRefs", gp);
        String milestone = FullSeasonJson.optString(go, "milestoneEffect", gp);
        String eventSource = FullSeasonJson.optString(go, "eventSource", gp);
        C9Restrictions restrictions = new C9Restrictions(
                FullSeasonJson.optBoolean(go, "allowExistingFacilityVerify", false, gp),
                FullSeasonJson.optBoolean(go, "verifyAllAtomicReadOnly", false, gp),
                FullSeasonJson.optBoolean(go, "noGuessedPersonalOwner", false, gp));
        return new C9Goal(goalId, stageIndex, mandatory, op, target, weightPct, parent, item, machine,
                components, siteRefs, milestone, eventSource, restrictions);
    }

    private static void validateSourceRelevantSites(Map<String, Object> sitesRaw) {
        if (!sitesRaw.keySet().equals(SITE_IDS)) {
            throw refused("source relevantSites must be exactly the two referenced sites");
        }
        Map<String, Object> engineer = FullSeasonJson.asObject(
                sitesRaw.get(Era3C9Models.ENGINEER_SITE_ID),
                "$.source.relevantSites." + Era3C9Models.ENGINEER_SITE_ID);
        String ep = "$.source.relevantSites." + Era3C9Models.ENGINEER_SITE_ID;
        requireExactKeys(engineer, SOURCE_SITE_KEYS, ep);
        expectString(engineer, "displayName", ENGINEER_SOURCE_DISPLAY, ep);
        expectBool(engineer, "hideBeforeDiscovery", true, ep);
        expectString(engineer, "provenance", ENGINEER_SOURCE_PROVENANCE, ep);
        expectString(engineer, "status", "TBD_FIELD_SURVEY", ep);
        expectInt(engineer, "unlockChapterId", 5, ep);
        if (FullSeasonJson.optNullableString(engineer, "worldName", ep) != null
                || FullSeasonJson.optNullableDouble(engineer, "x", ep) != null
                || FullSeasonJson.optNullableDouble(engineer, "y", ep) != null
                || FullSeasonJson.optNullableDouble(engineer, "z", ep) != null) {
            throw refused("TBD_FIELD_SURVEY_ENGINEER_NPC must remain unlocated TBD in source relevantSites");
        }

        Map<String, Object> hub = FullSeasonJson.asObject(
                sitesRaw.get(Era3C9Models.HUB_SITE_ID),
                "$.source.relevantSites." + Era3C9Models.HUB_SITE_ID);
        String hp = "$.source.relevantSites." + Era3C9Models.HUB_SITE_ID;
        requireExactKeys(hub, SOURCE_SITE_KEYS, hp);
        expectString(hub, "displayName", HUB_SOURCE_DISPLAY, hp);
        expectBool(hub, "hideBeforeDiscovery", false, hp);
        expectString(hub, "provenance", HUB_SOURCE_PROVENANCE, hp);
        expectString(hub, "status", "CANDIDATE_NOT_AUTHORIZED", hp);
        expectInt(hub, "unlockChapterId", 1, hp);
        expectString(hub, "worldName", Era3C9Models.REQUIRED_WORLD, hp);
        Double hx = FullSeasonJson.optNullableDouble(hub, "x", hp);
        Double hy = FullSeasonJson.optNullableDouble(hub, "y", hp);
        Double hz = FullSeasonJson.optNullableDouble(hub, "z", hp);
        if (hx == null || hy == null || hz == null
                || Double.compare(hx, Era3C9Models.HUB_X) != 0
                || Double.compare(hy, Era3C9Models.HUB_Y) != 0
                || Double.compare(hz, Era3C9Models.HUB_Z) != 0) {
            throw refused("source candidate_w1_west_hub coordinates changed at " + hp);
        }
    }

    private static void validateSourcePolicyRefs(Map<String, Object> p) {
        expectPolicy(p, "noSecondLedger", true);
        expectPolicy(p, "preserveLegacyP1StateAndDailyPools", true);
        expectPolicy(p, "preservePlayerResearchAndItems", true);
        expectPolicy(p, "requireBloodMoonWait", false);
        expectPolicy(p, "requireCalendarWait", false);
        expectPolicy(p, "requireMultiPlayer", false);
        expectPolicy(p, "singlePlayerCanReachFull100", true);
        expectPolicy(p, "noFifthDifficulty", true);
        expectPolicy(p, "noFifthEra", true);
        expectPolicy(p, "noMandatoryUnopenedDimension", true);
        expectPolicy(p, "noMythicMobsRequired", true);
        expectPolicy(p, "nativeWarpUnchanged1219", true);
        expectPolicy(p, "noResourceWorldOrMapResetInP3", true);
        if (!"3/1/1 (C4, C8, C12, C16; fillEmptyRanks=false)".equals(
                FullSeasonJson.reqString(p, "eraTop3CoordCouponPolicy", "$.source.policyRefs"))) {
            throw refused("source policyRefs eraTop3CoordCouponPolicy changed");
        }
        if (FullSeasonJson.reqInt(p, "finalDifficultyIndex", "$.source.policyRefs") != 3
                || FullSeasonJson.reqInt(p, "maxConcurrentActivityLeases", "$.source.policyRefs") != 1) {
            throw refused("source policyRefs difficulty/lease policy changed");
        }
        if (p.get("tpaCooldownCouponHoldingCap") != null) {
            throw refused("source policyRefs tpaCooldownCouponHoldingCap must be null");
        }
    }

    private static void expectPolicy(Map<String, Object> p, String key, boolean expected) {
        if (!p.containsKey(key) || FullSeasonJson.reqBoolean(p, key, "$.source.policyRefs") != expected) {
            throw refused("source policyRefs." + key + " must be " + expected);
        }
    }

    private static void expectInt(Map<String, Object> obj, String key, int expected, String path) {
        if (FullSeasonJson.reqInt(obj, key, path) != expected) {
            throw refused(path + "." + key + " must be " + expected);
        }
    }

    private static void expectBool(Map<String, Object> obj, String key, boolean expected, String path) {
        if (FullSeasonJson.reqBoolean(obj, key, path) != expected) {
            throw refused(path + "." + key + " must be " + expected);
        }
    }

    private static void expectString(Map<String, Object> obj, String key, String expected, String path) {
        if (!expected.equals(FullSeasonJson.reqString(obj, key, path))) {
            throw refused(path + "." + key + " changed");
        }
    }

    private static void validateContent(Era3C9Content c) {
        if (!Era3C9Models.FORMAT_VERSION.equals(c.formatVersion())) throw refused("formatVersion mismatch");
        if (!Era3C9Models.MODE_TEST_ONLY_SYNTHETIC.equals(c.mode())) throw refused("mode must be TEST_ONLY_SYNTHETIC");
        if (!Era3C9Models.REQUIRED_WORLD.equals(c.worldName())) {
            throw refused("world must be " + Era3C9Models.REQUIRED_WORLD);
        }
        if (c.seasonId() == null || !c.seasonId().matches("[A-Za-z0-9_-]{1,64}")) throw refused("invalid seasonId");
        if (!Era3C9Models.SOURCE_SEASON_ID.equals(c.sourceSeasonId())) throw refused("sourceSeasonId mismatch");
        if (c.schemaVersion() != Era3C9Models.LEDGER_SCHEMA_VERSION) throw refused("schemaVersion must be 1");
        if (c.sourceSchemaVersion() != Era3C9Models.SOURCE_SCHEMA_VERSION) throw refused("sourceSchemaVersion must be 2");
        if (!Era3C9Models.MANIFEST_VERSION.equals(c.manifestVersion())) throw refused("manifestVersion mismatch");
        if (c.sourceManifestSignature() == null || !c.sourceManifestSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceManifestSignature");
        }
        if (c.sourceCanonicalSignature() == null || !c.sourceCanonicalSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceCanonicalSignature");
        }
        if (c.engineerNpcId() == null || !c.engineerNpcId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw refused("invalid frozen engineerNpcId");
        }
        if (c.engineerNpcUuid() == null) throw refused("missing frozen engineerNpcUuid");
        if (!Era3C9Models.STAGE_IDS.equals(c.stageIds())) {
            throw refused("frozen stageIds differ from the authorized four stages");
        }
        if (!c.sites().keySet().equals(SITE_IDS)) {
            throw refused("frozen sites must be exactly the two explicit fixture sites");
        }
        for (var e : c.sites().entrySet()) {
            C9Site s = e.getValue();
            if (s == null || !e.getKey().equals(s.refId()) || !c.worldName().equals(s.worldName())
                    || !finite(s.x(), s.y(), s.z())) {
                throw refused("frozen synthetic site invalid: " + e.getKey());
            }
            switch (e.getKey()) {
                case Era3C9Models.ENGINEER_SITE_ID -> {
                    if (!Era3C9Models.ENGINEER_DISPLAY.equals(s.displayName())
                            || containsDisallowedLabelMarker(s.displayName())) {
                        throw refused("frozen engineer site label invalid");
                    }
                }
                case Era3C9Models.HUB_SITE_ID -> {
                    if (!Era3C9Models.HUB_DISPLAY.equals(s.displayName())
                            || containsDisallowedLabelMarker(s.displayName())
                            || !Era3C9Models.REQUIRED_WORLD.equals(s.worldName())
                            || Double.compare(s.x(), Era3C9Models.HUB_X) != 0
                            || Double.compare(s.y(), Era3C9Models.HUB_Y) != 0
                            || Double.compare(s.z(), Era3C9Models.HUB_Z) != 0) {
                        throw refused("frozen hub site label/coordinates invalid");
                    }
                }
                default -> throw refused("unexpected frozen site ref: " + e.getKey());
            }
        }
        if (c.goals().size() != EXPECTED_GOALS.size()) throw refused("frozen goal count mismatch");
        int mandatoryWeight = 0;
        for (int i = 0; i < EXPECTED_GOALS.size(); i++) {
            C9Goal expected = EXPECTED_GOALS.get(i);
            C9Goal actual = c.goals().get(i);
            if (!expected.equals(actual)) {
                throw refused("frozen goal differs from the authorized C9 shape at " + expected.goalId());
            }
            if (actual.mandatory()) mandatoryWeight += actual.weightPct();
        }
        if (mandatoryWeight != 100) throw refused("frozen mandatory weight sum must be 100");
        if (c.sourceRewardDefinition() == null || c.sourceRewardDefinition().isEmpty()) {
            throw refused("missing sourceRewardDefinition for review");
        }
        if (c.sourceChapterCanonicalJson() == null || c.sourceChapterCanonicalJson().isBlank()) {
            throw refused("missing sourceChapterCanonicalJson");
        }
        if (c.sourceSignatureInputCanonicalJson() == null || c.sourceSignatureInputCanonicalJson().isBlank()) {
            throw refused("missing sourceSignatureInputCanonicalJson");
        }
        Map<String, Object> sourceRoot;
        List<C9Goal> sourceGoals;
        try {
            sourceRoot = FullSeasonJson.parseObject(c.sourceChapterCanonicalJson(), "frozen-c9-source");
            sourceGoals = validateSourceChapterRaw(sourceRoot);
        } catch (RuntimeException ex) {
            throw refused("frozen source chapter archive is invalid: " + ex.getMessage());
        }
        String sourceCanonical = FullSeasonJson.canonicalize(sourceRoot);
        if (!sourceCanonical.equals(c.sourceChapterCanonicalJson())) {
            throw refused("frozen source chapter archive is not canonical");
        }
        if (!sourceGoals.equals(c.goals())) {
            throw refused("frozen source chapter goals disagree with frozen C9 goals");
        }
        Map<String, Object> archiveReward = FullSeasonJson.reqObject(
                sourceRoot, "rewardDefinition", "frozen-c9-source");
        if (!FullSeasonJson.canonicalize(archiveReward)
                .equals(FullSeasonJson.canonicalize(c.sourceRewardDefinition()))) {
            throw refused("frozen sourceRewardDefinition disagrees with source chapter archive");
        }
        try {
            Map<String, Object> sigRoot = FullSeasonJson.parseObject(
                    c.sourceSignatureInputCanonicalJson(), "frozen-c9-signature-source");
            requireExactKeys(sigRoot, SOURCE_SIGNATURE_ROOT_KEYS, "frozen-c9-signature-source");
            String sigCanonical = FullSeasonJson.canonicalize(sigRoot);
            if (!sigCanonical.equals(c.sourceSignatureInputCanonicalJson())) {
                throw refused("frozen signature source archive is not canonical");
            }
            if (!FullSeasonJson.sha256Hex(sigCanonical).equals(c.sourceCanonicalSignature())) {
                throw refused("frozen sourceCanonicalSignature does not match signature source archive");
            }
            if (!Era3C9Models.SOURCE_SIGNATURE_FORMAT.equals(
                    FullSeasonJson.reqString(sigRoot, "format", "frozen-c9-signature-source"))) {
                throw refused("frozen signature source format mismatch");
            }
            if (!Era3C9Models.SOURCE_SEASON_ID.equals(
                    FullSeasonJson.reqString(sigRoot, "seasonId", "frozen-c9-signature-source"))
                    || FullSeasonJson.reqInt(sigRoot, "schemaVersion", "frozen-c9-signature-source")
                    != Era3C9Models.SOURCE_SCHEMA_VERSION
                    || !Era3C9Models.MANIFEST_VERSION.equals(
                    FullSeasonJson.reqString(sigRoot, "manifestVersion", "frozen-c9-signature-source"))
                    || !Era3C9Models.REQUIRED_WORLD.equals(
                    FullSeasonJson.reqString(sigRoot, "worldName", "frozen-c9-signature-source"))
                    || FullSeasonJson.reqInt(sigRoot, "chapterId", "frozen-c9-signature-source")
                    != Era3C9Models.CHAPTER_ID) {
                throw refused("frozen signature source identity mismatch");
            }
            Map<String, Object> sigChapter = FullSeasonJson.reqObject(
                    sigRoot, "chapter", "frozen-c9-signature-source");
            String sigChapterCanonical = FullSeasonJson.canonicalize(sigChapter);
            if (!sigChapterCanonical.equals(c.sourceChapterCanonicalJson())) {
                throw refused("frozen signature source chapter differs from frozen source chapter archive");
            }
            validateSourceRelevantSites(FullSeasonJson.reqObject(
                    sigRoot, "relevantSites", "frozen-c9-signature-source"));
            validateSourcePolicyRefs(FullSeasonJson.reqObject(
                    sigRoot, "policyRefs", "frozen-c9-signature-source"));
            if (FullSeasonJson.reqObject(sigRoot, "typedRewardCatalog", "frozen-c9-signature-source").isEmpty()) {
                throw refused("frozen signature source typedRewardCatalog must not be empty");
            }
        } catch (RuntimeException ex) {
            throw refused("frozen signature source archive is invalid: " + ex.getMessage());
        }
    }

    private static boolean containsDisallowedLabelMarker(String label) {
        String upper = label == null ? "" : label.toUpperCase(Locale.ROOT);
        return upper.contains("TBD") || upper.contains("CANDIDATE") || upper.contains("TEST_ONLY")
                || upper.contains("TEST ONLY");
    }

    private static boolean finite(double... values) {
        for (double v : values) if (!Double.isFinite(v) || Math.abs(v) > 30_000_000.0) return false;
        return true;
    }

    /** Strictly decodes and cross-verifies C9 frozen content from a ledger's existing content binding. */
    public static Era3C9Content decodeFrozenRules(FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        if (rules.chapterId() != Era3C9Models.CHAPTER_ID || rules.era() != Era3C9Models.ERA
                || !List.of(8).equals(rules.prerequisites())) {
            throw refused("frozen rules are not chapter 9 / era 2 (Era III) / prerequisite [8]");
        }
        ChapterContentBinding binding = rules.contentBindingOpt()
                .orElseThrow(() -> refused("chapter 9 has no frozen content binding"));
        if (!Era3C9Models.FORMAT_VERSION.equals(binding.contentFormat())) {
            throw refused("unsupported chapter 9 content format: " + binding.contentFormat());
        }
        ChapterContentBinding verified = ChapterContentBinding.decodeAndVerify(
                rules.rulesHash(), binding.manifestVersion(), binding.contentFormat(),
                binding.canonicalPayloadBase64(), binding.contentHash(), binding.combinedBindingHash());
        String json = verified.canonicalPayloadUtf8();
        Map<String, Object> root = FullSeasonJson.parseObject(json, "frozen-c9-chapter");
        Era3C9Content content = fromRoot(root);
        validateContent(content);
        if (!content.seasonId().equals(rules.seasonId())
                || !content.manifestVersion().equals(verified.manifestVersion())
                || content.schemaVersion() != rules.schemaVersion()) {
            throw refused("frozen content season/schema/manifestVersion mismatch with core rules");
        }
        List<GoalSpec> specs = content.goals().stream().map(C9Goal::toGoalSpec).toList();
        if (!specs.equals(rules.goals())) throw refused("frozen content goals mismatch with core rules");
        if (!rules.sharedPool().equals(ACTIVE_FROZEN_SHARED_POOL)) {
            throw refused("C9 slice must keep the unreviewed reward pool inactive (empty core sharedPool)");
        }
        FrozenChapterRules canonicalCore = FrozenChapterRules.freeze(
                rules.seasonId(), rules.schemaVersion(), Era3C9Models.CHAPTER_ID, Era3C9Models.ERA,
                List.of(8), specs, ACTIVE_FROZEN_SHARED_POOL);
        if (!canonicalCore.rulesHash().equals(rules.rulesHash())) {
            throw refused("core rulesHash is not the canonical C9 hash");
        }
        String canonicalRoundTrip = FullSeasonJson.canonicalize(toRoot(content));
        if (!canonicalRoundTrip.equals(json)) throw refused("C9 frozen content is not canonical JSON");
        return content;
    }

    /** Convenience decoder from an open ledger; never reads external mutable JSON. */
    public static Era3C9Content decodeFromLedger(SeasonLedger ledger) {
        Objects.requireNonNull(ledger, "ledger");
        FrozenChapterRules rules = ledger.frozenRules(Era3C9Models.CHAPTER_ID)
                .orElseThrow(() -> refused("chapter 9 is not tracked/frozen in this ledger"));
        return decodeFrozenRules(rules);
    }

    private static Map<String, Object> toRoot(Era3C9Content c) {
        LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("formatVersion", c.formatVersion());
        root.put("seasonId", c.seasonId());
        root.put("sourceSeasonId", c.sourceSeasonId());
        root.put("schemaVersion", num(c.schemaVersion()));
        root.put("sourceSchemaVersion", num(c.sourceSchemaVersion()));
        root.put("manifestVersion", c.manifestVersion());
        root.put("sourceManifestSignature", c.sourceManifestSignature());
        root.put("sourceCanonicalSignature", c.sourceCanonicalSignature());
        root.put("mode", c.mode());
        root.put("worldName", c.worldName());
        root.put("engineerNpcId", c.engineerNpcId());
        root.put("engineerNpcUuid", c.engineerNpcUuid().toString());
        root.put("stageIds", new ArrayList<Object>(c.stageIds()));
        root.put("sourceChapterCanonicalJson", c.sourceChapterCanonicalJson());
        root.put("sourceSignatureInputCanonicalJson", c.sourceSignatureInputCanonicalJson());

        LinkedHashMap<String, Object> sites = new LinkedHashMap<>();
        for (C9Site s : new TreeMap<>(c.sites()).values()) {
            LinkedHashMap<String, Object> sm = new LinkedHashMap<>();
            sm.put("displayName", s.displayName());
            sm.put("worldName", s.worldName());
            sm.put("x", dnum(s.x()));
            sm.put("y", dnum(s.y()));
            sm.put("z", dnum(s.z()));
            sm.put("synthetic", true);
            sites.put(s.refId(), sm);
        }
        root.put("sites", sites);

        List<Object> goals = new ArrayList<>();
        for (C9Goal g : c.goals()) {
            LinkedHashMap<String, Object> gm = new LinkedHashMap<>();
            gm.put("goalId", g.goalId());
            gm.put("stageIndex", num(g.stageIndex()));
            gm.put("mandatory", g.mandatory());
            gm.put("operationKind", g.operationKind().name());
            gm.put("target", num(g.target()));
            gm.put("weightPct", num(g.weightPct()));
            gm.put("parentDisplayGroup", g.parentDisplayGroup());
            gm.put("itemMaterial", g.itemMaterial());
            gm.put("slimefunMachineId", g.slimefunMachineId());
            gm.put("slimefunComponents", new ArrayList<Object>(g.slimefunComponents()));
            gm.put("siteRefs", new ArrayList<Object>(g.siteRefs()));
            gm.put("milestoneEffect", g.milestoneEffect());
            gm.put("eventSource", g.eventSource());
            LinkedHashMap<String, Object> rm = new LinkedHashMap<>();
            C9Restrictions r = g.restrictions();
            rm.put("allowExistingFacilityVerify", r.allowExistingFacilityVerify());
            rm.put("verifyAllAtomicReadOnly", r.verifyAllAtomicReadOnly());
            rm.put("noGuessedPersonalOwner", r.noGuessedPersonalOwner());
            gm.put("restrictions", rm);
            goals.add(gm);
        }
        root.put("goals", goals);
        root.put("sourceRewardDefinition", FullSeasonJson.deepCopy(c.sourceRewardDefinition()));
        return root;
    }

    @SuppressWarnings("unchecked")
    private static Era3C9Content fromRoot(Map<String, Object> root) {
        requireExactKeys(root, ROOT_KEYS, "frozen C9 root");
        String formatVersion = FullSeasonJson.reqString(root, "formatVersion", "$");
        String seasonId = FullSeasonJson.reqString(root, "seasonId", "$");
        String sourceSeasonId = FullSeasonJson.reqString(root, "sourceSeasonId", "$");
        int schemaVersion = FullSeasonJson.reqInt(root, "schemaVersion", "$");
        int sourceSchemaVersion = FullSeasonJson.reqInt(root, "sourceSchemaVersion", "$");
        String manifestVersion = FullSeasonJson.reqString(root, "manifestVersion", "$");
        String sourceManifestSignature = FullSeasonJson.reqString(root, "sourceManifestSignature", "$");
        String sourceCanonicalSignature = FullSeasonJson.reqString(root, "sourceCanonicalSignature", "$");
        String mode = FullSeasonJson.reqString(root, "mode", "$");
        String worldName = FullSeasonJson.reqString(root, "worldName", "$");
        String engineerNpcId = FullSeasonJson.reqString(root, "engineerNpcId", "$");
        UUID engineerNpcUuid;
        try {
            engineerNpcUuid = UUID.fromString(FullSeasonJson.reqString(root, "engineerNpcUuid", "$"));
        } catch (IllegalArgumentException ex) {
            throw refused("invalid frozen engineerNpcUuid");
        }
        List<String> stageIds = FullSeasonJson.reqStringList(root, "stageIds", "$");
        String sourceChapterCanonicalJson = FullSeasonJson.reqString(root, "sourceChapterCanonicalJson", "$");
        String sourceSignatureInputCanonicalJson = FullSeasonJson.reqString(
                root, "sourceSignatureInputCanonicalJson", "$");

        Map<String, Object> sitesRaw = FullSeasonJson.reqObject(root, "sites", "$");
        Map<String, C9Site> sites = new TreeMap<>();
        for (var e : sitesRaw.entrySet()) {
            String sp = "$.sites." + e.getKey();
            Map<String, Object> so = FullSeasonJson.asObject(e.getValue(), sp);
            requireExactKeys(so, SITE_KEYS, sp);
            String displayName = FullSeasonJson.reqString(so, "displayName", sp);
            String sw = FullSeasonJson.reqString(so, "worldName", sp);
            Double sx = FullSeasonJson.optNullableDouble(so, "x", sp);
            Double sy = FullSeasonJson.optNullableDouble(so, "y", sp);
            Double sz = FullSeasonJson.optNullableDouble(so, "z", sp);
            boolean synthetic = FullSeasonJson.reqBoolean(so, "synthetic", sp);
            if (!synthetic || sx == null || sy == null || sz == null) {
                throw refused("frozen site missing explicit synthetic coordinates: " + e.getKey());
            }
            sites.put(e.getKey(), new C9Site(e.getKey(), displayName, sw, sx, sy, sz));
        }

        List<Object> goalsRaw = FullSeasonJson.reqArray(root, "goals", "$");
        List<C9Goal> goals = new ArrayList<>(goalsRaw.size());
        for (int i = 0; i < goalsRaw.size(); i++) {
            String gp = "$.goals[" + i + "]";
            Map<String, Object> go = FullSeasonJson.asObject(goalsRaw.get(i), gp);
            requireExactKeys(go, GOAL_KEYS, gp);
            GoalOperation op;
            try {
                op = GoalOperation.valueOf(FullSeasonJson.reqString(go, "operationKind", gp));
            } catch (IllegalArgumentException ex) {
                throw refused("unknown frozen C9 operation at " + gp);
            }
            Map<String, Object> ro = FullSeasonJson.reqObject(go, "restrictions", gp);
            requireExactKeys(ro, RESTRICTION_KEYS, gp + ".restrictions");
            C9Restrictions restrictions = new C9Restrictions(
                    FullSeasonJson.reqBoolean(ro, "allowExistingFacilityVerify", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "verifyAllAtomicReadOnly", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "noGuessedPersonalOwner", gp + ".restrictions"));
            goals.add(new C9Goal(
                    FullSeasonJson.reqString(go, "goalId", gp),
                    FullSeasonJson.reqInt(go, "stageIndex", gp),
                    FullSeasonJson.reqBoolean(go, "mandatory", gp),
                    op,
                    FullSeasonJson.reqInt(go, "target", gp),
                    FullSeasonJson.reqInt(go, "weightPct", gp),
                    FullSeasonJson.optNullableString(go, "parentDisplayGroup", gp),
                    FullSeasonJson.optNullableString(go, "itemMaterial", gp),
                    FullSeasonJson.optNullableString(go, "slimefunMachineId", gp),
                    FullSeasonJson.reqStringList(go, "slimefunComponents", gp),
                    FullSeasonJson.reqStringList(go, "siteRefs", gp),
                    FullSeasonJson.optNullableString(go, "milestoneEffect", gp),
                    FullSeasonJson.optNullableString(go, "eventSource", gp),
                    restrictions));
        }
        Map<String, Object> sourceReward = FullSeasonJson.reqObject(root, "sourceRewardDefinition", "$");
        return new Era3C9Content(formatVersion, seasonId, sourceSeasonId, schemaVersion, sourceSchemaVersion,
                manifestVersion, sourceManifestSignature, sourceCanonicalSignature, mode, worldName,
                engineerNpcId, engineerNpcUuid, stageIds, sites, goals, sourceChapterCanonicalJson,
                sourceSignatureInputCanonicalJson, (Map<String, Object>) FullSeasonJson.deepCopy(sourceReward));
    }

    private static Map<String, Object> toRewardMap(Object raw) {
        Object copy = FullSeasonJson.deepCopy(raw);
        if (copy instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> out = (Map<String, Object>) m;
            return out;
        }
        return Collections.emptyMap();
    }

    private static void requireExactKeys(Map<String, Object> obj, Set<String> allowed, String path) {
        rejectUnknownKeys(obj, allowed, path);
        for (String key : allowed) {
            if (!obj.containsKey(key)) throw refused("missing field at " + path + "." + key);
        }
    }

    private static void rejectUnknownKeys(Map<String, Object> obj, Set<String> allowed, String path) {
        for (String key : obj.keySet()) {
            if (!allowed.contains(key)) throw refused("unknown field at " + path + "." + key);
        }
    }

    private static FullSeasonJson.Num num(int value) {
        return new FullSeasonJson.Num(Integer.toString(value));
    }

    private static FullSeasonJson.Num dnum(double value) {
        return new FullSeasonJson.Num(Double.toString(value));
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED + detail);
    }
}
