package io.wasteland.progression.era2;

import io.wasteland.progression.era2.Era2C7Models.C7Goal;
import io.wasteland.progression.era2.Era2C7Models.C7Restrictions;
import io.wasteland.progression.era2.Era2C7Models.C7Site;
import io.wasteland.progression.era2.Era2C7Models.C7Track;
import io.wasteland.progression.era2.Era2C7Models.CompiledC7;
import io.wasteland.progression.era2.Era2C7Models.Era2C7Content;
import io.wasteland.progression.era2.Era2C7Models.GoalOperation;
import io.wasteland.progression.era2.Era2C7Models.TrackOperation;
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
 * Reviewable compiler/freezer/decoder for the isolated Era II C7 chapter ("工匠与医疗队").
 *
 * <p>Source policy:
 * <ul>
 *   <li>{@code C7-CANONICAL-SOURCE.json} is the real canonical signature input produced by
 *       {@link FullSeasonCompiler#chapterSignature}; it must canonical-match the corresponding parts of
 *       {@code reference/full-season-candidate.json} and its SHA-256 must equal the compiler signature.</li>
 *   <li>All four stages, eleven goals, targets, weights (mandatory sum 100), tracks, items, vanilla station
 *       blocks, site refs and every restriction are pinned to the canonical chapter shape.</li>
 *   <li>Coordinates come ONLY from an explicit {@link Era2C7SiteFixture}. Candidate TBD/candidate entries are
 *       validated as unresolved and never copied as real points; the east-camp fixture is pinned to the
 *       existing C4 landmark coordinates.</li>
 *   <li>Frozen content is bound into the existing {@link SeasonLedger} with the existing
 *       {@link ChapterContentBinding}. No second ledger and no C1-C6 format/hash rewrite occurs.</li>
 *   <li>The hybrid goal maps onto the existing ledger {@code hybrid_rescue} contract (target 48, medical 16,
 *       kill 3); no ledger modification is required.</li>
 *   <li>The candidate reward definition is retained only as read-only {@code sourceRewardDefinition}; the
 *       active frozen shared pool is EMPTY and no active root {@code rewardDefinition} is serialized.</li>
 * </ul>
 */
public final class Era2C7Catalog {
    private Era2C7Catalog() {}

    private static final String REFUSED = "ERA2_C7_REFUSED: ";

    private static final Set<String> ROOT_KEYS = Set.of(
            "formatVersion", "seasonId", "sourceSeasonId", "schemaVersion", "sourceSchemaVersion",
            "manifestVersion", "sourceManifestSignature", "sourceCanonicalSignature", "mode", "worldName",
            "medicNpcId", "medicNpcUuid", "stageIds", "sites", "goals", "sourceChapterCanonicalJson",
            "sourceSignatureInputCanonicalJson", "sourceRewardDefinition");
    private static final Set<String> SITE_KEYS = Set.of("displayName", "worldName", "x", "y", "z", "synthetic");
    private static final Set<String> GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "facilityComponents", "siteRefs", "milestoneEffect",
            "npcRole", "ledgerBlockerNote", "oneOfTracks", "preferredVariants", "restrictions");
    private static final Set<String> RESTRICTION_KEYS = Set.of(
            "disallowCoordCouponShortcut", "allowExistingFacilityVerify", "verifyAllAtomicReadOnly",
            "requireBloodMoonWait", "requirePlayerDamage", "excludeAutomatedDeath",
            "excludeDefenseEventMobs", "excludeTurnedZombie", "requireManagedZombie");
    private static final Set<String> TRACK_KEYS = Set.of(
            "trackId", "operationKind", "creditPerEvent", "maxEvents", "maxWeightPoints", "medicines",
            "noSelfHarm", "requireManagedZombie", "excludeTurnedZombie", "excludeDefenseEventMobs",
            "requirePlayerDamage", "excludeAutomatedDeath");
    private static final Set<String> SOURCE_SIGNATURE_ROOT_KEYS = Set.of(
            "format", "seasonId", "schemaVersion", "manifestVersion", "worldName", "chapterId", "chapter",
            "relevantSites", "typedRewardCatalog", "policyRefs");
    private static final Set<String> SOURCE_CHAPTER_KEYS = Set.of(
            "chapterId", "chapterCode", "era", "title", "prerequisites", "stageIds", "goals", "rewardDefinition");
    private static final Set<String> SOURCE_GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "facilityComponents", "siteRefs", "milestoneEffect",
            "npcRole", "ledgerBlockerNote", "oneOfTracks", "preferredVariants",
            "disallowCoordCouponShortcut", "allowExistingFacilityVerify", "verifyAllAtomicReadOnly",
            "requireBloodMoonWait", "requirePlayerDamage", "excludeAutomatedDeath",
            "excludeDefenseEventMobs", "excludeTurnedZombie", "requireManagedZombie");
    private static final Set<String> SOURCE_TRACK_KEYS = Set.of(
            "trackId", "operationKind", "creditPerEvent", "maxEvents", "maxWeightPoints", "medicines",
            "noSelfHarm", "requireManagedZombie", "excludeTurnedZombie", "excludeDefenseEventMobs",
            "requirePlayerDamage", "excludeAutomatedDeath");
    private static final Set<String> SOURCE_SITE_KEYS = Set.of(
            "displayName", "hideBeforeDiscovery", "provenance", "status", "unlockChapterId", "worldName",
            "x", "y", "z");
    private static final Set<String> SITE_IDS = Set.of(
            Era2C7Models.MEDIC_SITE_ID,
            Era2C7Models.HUB_SITE_ID,
            Era2C7Models.EAST_CAMP_A_SITE_ID);

    private static final C7Restrictions EAST_CAMP_GUARD = new C7Restrictions(
            true, false, false, false, false, false, false, false, false);
    private static final C7Restrictions STATION_VERIFY_GUARD = new C7Restrictions(
            false, true, true, false, false, false, false, false, false);
    private static final C7Restrictions OPTIONAL_VARIANT_GUARD = new C7Restrictions(
            false, false, false, false, true, true, true, false, false);

    private static final C7Track MEDICAL_TRACK = new C7Track(
            Era2C7Models.TRACK_A_MEDICAL, TrackOperation.MEDICAL_EFFECTIVE_USE,
            Era2C7Models.MEDICAL_CREDIT_PER_EVENT, Era2C7Models.MEDICAL_MAX_EVENTS,
            Era2C7Models.TRACK_MAX_WEIGHT_POINTS, Era2C7Models.MEDICINE_IDS,
            true, false, false, false, false, false);
    private static final C7Track CLEAR_TRACK = new C7Track(
            Era2C7Models.TRACK_B_CLEAR, TrackOperation.VALID_COMBAT_KILL,
            Era2C7Models.KILL_CREDIT_PER_EVENT, Era2C7Models.KILL_MAX_EVENTS,
            Era2C7Models.TRACK_MAX_WEIGHT_POINTS, List.of(),
            false, true, true, true, true, true);

    /** Every frozen goal is pinned here in canonical source order; field changes are rejected, never corrected. */
    private static final List<C7Goal> EXPECTED_GOALS = List.of(
            new C7Goal(Era2C7Models.GOAL_NPC_BRIEF, 1, true, GoalOperation.NPC_INTERACT,
                    1, 5, null, null, Map.of(), List.of(Era2C7Models.MEDIC_SITE_ID), null,
                    Era2C7Models.NPC_ROLE_MEDIC, null, List.of(), List.of(), C7Restrictions.NONE),
            new C7Goal(Era2C7Models.GOAL_VISIT_EAST_CAMP_A, 1, true, GoalOperation.FIELD_NODE_VISIT,
                    1, 5, null, null, Map.of(), List.of(Era2C7Models.EAST_CAMP_A_SITE_ID), null,
                    null, null, List.of(), List.of(), EAST_CAMP_GUARD),
            new C7Goal(Era2C7Models.GOAL_DELIVER_PAPER, 2, true, GoalOperation.DELIVER,
                    32, 5, Era2C7Models.PARENT_MED_PREP, "PAPER", Map.of(), List.of(), null,
                    null, null, List.of(), List.of(), C7Restrictions.NONE),
            new C7Goal(Era2C7Models.GOAL_DELIVER_GLASS_BOTTLE, 2, true, GoalOperation.DELIVER,
                    16, 5, Era2C7Models.PARENT_MED_PREP, "GLASS_BOTTLE", Map.of(), List.of(), null,
                    null, null, List.of(), List.of(), C7Restrictions.NONE),
            new C7Goal(Era2C7Models.GOAL_DELIVER_GLISTERING_MELON, 2, true, GoalOperation.DELIVER,
                    4, 8, Era2C7Models.PARENT_MED_PREP, "GLISTERING_MELON_SLICE", Map.of(), List.of(), null,
                    null, null, List.of(), List.of(), C7Restrictions.NONE),
            new C7Goal(Era2C7Models.GOAL_DELIVER_HONEY_BOTTLE, 2, true, GoalOperation.DELIVER,
                    2, 6, Era2C7Models.PARENT_MED_PREP, "HONEY_BOTTLE", Map.of(), List.of(), null,
                    null, null, List.of(), List.of(), C7Restrictions.NONE),
            new C7Goal(Era2C7Models.GOAL_DELIVER_IRON_INGOT, 2, true, GoalOperation.DELIVER,
                    16, 6, Era2C7Models.PARENT_TOOL_PREP, "IRON_INGOT", Map.of(), List.of(), null,
                    null, null, List.of(), List.of(), C7Restrictions.NONE),
            new C7Goal(Era2C7Models.GOAL_JOINT_RESCUE_GROUP, 3, true, GoalOperation.ADAPTER_ONE_OF_GROUP,
                    Era2C7Models.HYBRID_TARGET, 40, null, null, Map.of(), List.of(), null,
                    null, Era2C7Models.HYBRID_LEDGER_BLOCKER_NOTE, List.of(MEDICAL_TRACK, CLEAR_TRACK),
                    List.of(), C7Restrictions.NONE),
            new C7Goal(Era2C7Models.GOAL_VERIFY_MEDIC_STATION, 4, true, GoalOperation.FACILITY_VERIFY,
                    1, 10, null, null, Era2C7Models.STATION_COMPONENTS, List.of(Era2C7Models.HUB_SITE_ID),
                    null, null, null, List.of(), List.of(), STATION_VERIFY_GUARD),
            new C7Goal(Era2C7Models.GOAL_JOINT_SIGNOFF, 4, true, GoalOperation.NPC_INTERACT,
                    1, 10, null, null, Map.of(), List.of(Era2C7Models.MEDIC_SITE_ID),
                    Era2C7Models.MILESTONE_ARTISAN_MEDIC_COMPLETE, Era2C7Models.NPC_ROLE_MEDIC, null,
                    List.of(), List.of(), C7Restrictions.NONE),
            new C7Goal(Era2C7Models.GOAL_OPT_VARIANT_SAMPLE, 1, false, GoalOperation.VALID_COMBAT_KILL,
                    2, 0, null, null, Map.of(), List.of(), null, null, null, List.of(),
                    Era2C7Models.PREFERRED_VARIANTS, OPTIONAL_VARIANT_GUARD)
    );

    /** Candidate reward definition is retained for review only; no active C7 pool is frozen in this slice. */
    public static final Map<String, Integer> ACTIVE_FROZEN_SHARED_POOL = Map.of();

    /** Primary compile entry: real canonical C7 source + full-season candidate + ledger season + QA fixture. */
    public static CompiledC7 compile(Path c7SourceJson, Path fullSeasonJson, String ledgerSeasonId,
                                     Era2C7SiteFixture fixture) {
        return compile(c7SourceJson, fullSeasonJson, ledgerSeasonId, fixture, false);
    }

    /** P3-109 production canonical compile: same canonical source checks, fresh mode (no TEST_ONLY label). */
    public static CompiledC7 compileProduction(Path c7SourceJson, Path fullSeasonJson, String ledgerSeasonId,
                                               Era2C7SiteFixture fixture) {
        return compile(c7SourceJson, fullSeasonJson, ledgerSeasonId, fixture, true);
    }

    private static CompiledC7 compile(Path c7SourceJson, Path fullSeasonJson, String ledgerSeasonId,
                                      Era2C7SiteFixture fixture, boolean productionMode) {
        Objects.requireNonNull(c7SourceJson, "c7SourceJson");
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        Objects.requireNonNull(fixture, "fixture");
        if (ledgerSeasonId == null || !ledgerSeasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException(REFUSED + "invalid ledger seasonId");
        }
        Map<String, Object> sourceRaw = FullSeasonJson.readObjectFile(c7SourceJson);
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        ChapterView candidateChapter = findChapter7(manifest);
        validateSourceSignatureInputAgainstManifest(sourceRaw, manifest, candidateChapter);
        if (productionMode
                && !io.wasteland.progression.season.SeasonPluginGate.isProductionPlayerIdentity(fixture.medicNpcUuid())) {
            throw refused("production C7 fixture forbids QA/synthetic medic NPC UUID");
        }
        return compileInternal(sourceRaw, manifest, candidateChapter, ledgerSeasonId, fixture, productionMode);
    }

    /** Convenience: freezes using the candidate's own seasonId. */
    public static CompiledC7 compile(Path c7SourceJson, Path fullSeasonJson, Era2C7SiteFixture fixture) {
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        return compile(c7SourceJson, fullSeasonJson, manifest.seasonId(), fixture);
    }

    private static ChapterView findChapter7(FullSeasonManifest manifest) {
        return manifest.chapters().stream()
                .filter(c -> c.chapterId() == Era2C7Models.CHAPTER_ID)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(REFUSED + "full-season candidate has no chapter 7"));
    }

    private static CompiledC7 compileInternal(Map<String, Object> sourceRaw, FullSeasonManifest manifest,
                                              ChapterView candidateChapter, String ledgerSeasonId,
                                              Era2C7SiteFixture fixture, boolean productionMode) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(candidateChapter, "candidateChapter");
        Objects.requireNonNull(fixture, "fixture");
        if (!"PRODUCTION_CANDIDATE".equals(manifest.mode()) || manifest.activationAllowedFlag()) {
            throw new IllegalStateException(REFUSED
                    + "full-season candidate must remain PRODUCTION_CANDIDATE with activationAllowed=false");
        }
        if (!Era2C7Models.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw new IllegalStateException(REFUSED + "unexpected candidate world: " + manifest.worldName());
        }
        if (manifest.schemaVersion() != Era2C7Models.SOURCE_SCHEMA_VERSION) {
            throw refused("candidate schemaVersion must be 2, got " + manifest.schemaVersion());
        }
        if (!Era2C7Models.MANIFEST_VERSION.equals(manifest.manifestVersion())) {
            throw refused("candidate manifestVersion mismatch: " + manifest.manifestVersion());
        }
        if (!Era2C7Models.SOURCE_SEASON_ID.equals(manifest.seasonId())) {
            throw refused("candidate source seasonId mismatch: " + manifest.seasonId());
        }

        Map<String, Object> chapterRaw = FullSeasonJson.reqObject(sourceRaw, "chapter", "$.c7Source");
        List<C7Goal> parsedGoals = validateSourceChapterRaw(chapterRaw);
        validateCandidateSiteRegistry(manifest);
        validateSourceRelevantSites(FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.c7Source"));
        validateSourcePolicyRefs(FullSeasonJson.reqObject(sourceRaw, "policyRefs", "$.c7Source"));

        String sourceCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceRaw));
        String sourceSignature = FullSeasonJson.sha256Hex(sourceCanonical);
        String compilerSignature = FullSeasonCompiler.chapterSignature(manifest, candidateChapter);
        if (!sourceSignature.equals(compilerSignature)) {
            throw refused("C7 canonical source signature differs from FullSeasonCompiler chapter 7 signature");
        }

        // East Camp A is an existing C4 read-only landmark; the injected fixture must reference its frozen point.
        Map<String, Object> eastRaw = FullSeasonJson.asObject(
                FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.c7Source").get(Era2C7Models.EAST_CAMP_A_SITE_ID),
                "$.c7Source.relevantSites." + Era2C7Models.EAST_CAMP_A_SITE_ID);
        Double eastX = FullSeasonJson.optNullableDouble(eastRaw, "x", "$.c7Source.eastCampA");
        Double eastY = FullSeasonJson.optNullableDouble(eastRaw, "y", "$.c7Source.eastCampA");
        Double eastZ = FullSeasonJson.optNullableDouble(eastRaw, "z", "$.c7Source.eastCampA");
        if (eastX == null || eastY == null || eastZ == null
                || Double.compare(eastX, fixture.eastCampX()) != 0
                || Double.compare(eastY, fixture.eastCampY()) != 0
                || Double.compare(eastZ, fixture.eastCampZ()) != 0) {
            throw refused("C7 fixture eastCamp coordinates must equal the existing C4 landmark_p1_east_camp_a");
        }

        Map<String, C7Site> sites = new TreeMap<>();
        sites.put(Era2C7Models.MEDIC_SITE_ID, new C7Site(
                Era2C7Models.MEDIC_SITE_ID, Era2C7Models.MEDIC_DISPLAY, fixture.worldName(),
                fixture.medicX(), fixture.medicY(), fixture.medicZ()));
        sites.put(Era2C7Models.HUB_SITE_ID, new C7Site(
                Era2C7Models.HUB_SITE_ID, Era2C7Models.HUB_DISPLAY, fixture.worldName(),
                fixture.hubX(), fixture.hubY(), fixture.hubZ()));
        sites.put(Era2C7Models.EAST_CAMP_A_SITE_ID, new C7Site(
                Era2C7Models.EAST_CAMP_A_SITE_ID, Era2C7Models.EAST_CAMP_A_DISPLAY, fixture.worldName(),
                fixture.eastCampX(), fixture.eastCampY(), fixture.eastCampZ()));

        String sourceChapterCanonicalJson = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapterRaw));
        Map<String, Object> sourceReward = toRewardMap(chapterRaw.get("rewardDefinition"));
        String sourceManifestSig;
        try {
            sourceManifestSig = manifest.manifestSignature();
        } catch (RuntimeException ex) {
            throw new IllegalStateException(REFUSED + "candidate manifest signature unavailable", ex);
        }
        Era2C7Content content = new Era2C7Content(
                Era2C7Models.FORMAT_VERSION,
                ledgerSeasonId,
                manifest.seasonId(),
                Era2C7Models.LEDGER_SCHEMA_VERSION,
                Era2C7Models.SOURCE_SCHEMA_VERSION,
                manifest.manifestVersion(),
                sourceManifestSig,
                sourceSignature,
                productionMode ? Era2C7Models.MODE_PRODUCTION_CANONICAL : Era2C7Models.MODE_TEST_ONLY_SYNTHETIC,
                fixture.worldName(),
                fixture.medicNpcId(),
                fixture.medicNpcUuid(),
                Era2C7Models.STAGE_IDS,
                sites,
                parsedGoals,
                sourceChapterCanonicalJson,
                sourceCanonical,
                sourceReward);
        validateContent(content);

        String canonicalJson = FullSeasonJson.canonicalize(toRoot(content));
        byte[] bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > io.wasteland.progression.season.SeasonModels.MAX_CHAPTER_CONTENT_BYTES) {
            throw new IllegalStateException(REFUSED + "C7 frozen content exceeds ledger byte limit: " + bytes.length);
        }
        List<GoalSpec> specs = content.goals().stream().map(C7Goal::toGoalSpec).toList();
        FrozenChapterRules rules = FrozenChapterRules.freezeWithContent(
                ledgerSeasonId,
                Era2C7Models.LEDGER_SCHEMA_VERSION,
                Era2C7Models.CHAPTER_ID,
                Era2C7Models.ERA,
                List.of(6),
                specs,
                ACTIVE_FROZEN_SHARED_POOL,
                manifest.manifestVersion(),
                Era2C7Models.FORMAT_VERSION,
                bytes);
        // Round-trip verification: only content that strictly decodes from the frozen rules is returned.
        Era2C7Content decoded = decodeFrozenRules(rules);
        String signature = rules.contentBindingOpt().orElseThrow().contentHash();
        return new CompiledC7(rules, decoded, signature, sourceSignature, canonicalJson);
    }

    private static void validateSourceSignatureInputAgainstManifest(
            Map<String, Object> sourceRaw, FullSeasonManifest manifest, ChapterView candidateChapter) {
        rejectUnknownKeys(sourceRaw, SOURCE_SIGNATURE_ROOT_KEYS, "$.c7Source");
        for (String key : SOURCE_SIGNATURE_ROOT_KEYS) {
            if (!sourceRaw.containsKey(key)) throw refused("missing source signature field: " + key);
        }
        if (!Era2C7Models.SOURCE_SIGNATURE_FORMAT.equals(
                FullSeasonJson.reqString(sourceRaw, "format", "$.c7Source"))) {
            throw refused("C7 source format must be " + Era2C7Models.SOURCE_SIGNATURE_FORMAT);
        }
        if (!manifest.seasonId().equals(FullSeasonJson.reqString(sourceRaw, "seasonId", "$.c7Source"))
                || !Era2C7Models.SOURCE_SEASON_ID.equals(manifest.seasonId())) {
            throw refused("C7 source seasonId mismatch");
        }
        if (FullSeasonJson.reqInt(sourceRaw, "schemaVersion", "$.c7Source") != manifest.schemaVersion()
                || manifest.schemaVersion() != Era2C7Models.SOURCE_SCHEMA_VERSION) {
            throw refused("C7 source schemaVersion mismatch");
        }
        if (!manifest.manifestVersion().equals(FullSeasonJson.reqString(sourceRaw, "manifestVersion", "$.c7Source"))
                || !Era2C7Models.MANIFEST_VERSION.equals(manifest.manifestVersion())) {
            throw refused("C7 source manifestVersion mismatch");
        }
        if (!manifest.worldName().equals(FullSeasonJson.reqString(sourceRaw, "worldName", "$.c7Source"))
                || !Era2C7Models.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw refused("C7 source worldName mismatch");
        }
        if (FullSeasonJson.reqInt(sourceRaw, "chapterId", "$.c7Source") != Era2C7Models.CHAPTER_ID) {
            throw refused("C7 source chapterId must be 7");
        }

        Map<String, Object> chapterRaw = FullSeasonJson.reqObject(sourceRaw, "chapter", "$.c7Source");
        validateSourceChapterRaw(chapterRaw);
        validateSourceChapterRaw(candidateChapter.raw());
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapterRaw))
                .equals(FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(candidateChapter.raw())))) {
            throw refused("C7 canonical source chapter differs from full-season candidate chapter 7");
        }

        Map<String, Object> sourceSites = FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.c7Source");
        if (!sourceSites.keySet().equals(SITE_IDS)) {
            throw refused("C7 source relevantSites must be exactly the three referenced sites");
        }
        for (String refId : SITE_IDS) {
            Map<String, Object> sourceSite = FullSeasonJson.asObject(
                    sourceSites.get(refId), "$.c7Source.relevantSites." + refId);
            SiteEntry entry = manifest.siteRegistry().get(refId);
            if (entry == null) throw refused("candidate site registry missing " + refId);
            String sourceCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceSite));
            String manifestCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(entry.raw()));
            if (!sourceCanonical.equals(manifestCanonical)) {
                throw refused("C7 source relevantSites differs from candidate site registry for " + refId);
            }
        }

        Map<String, Object> sourceCatalog = FullSeasonJson.reqObject(sourceRaw, "typedRewardCatalog", "$.c7Source");
        TreeMap<String, Object> manifestCatalog = new TreeMap<>();
        for (var e : manifest.rewardCatalog().entrySet()) {
            RewardCatalogEntry entry = e.getValue();
            manifestCatalog.put(e.getKey(), entry.raw());
        }
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceCatalog))
                .equals(FullSeasonJson.canonicalize(manifestCatalog))) {
            throw refused("C7 source typedRewardCatalog differs from candidate reward catalog");
        }

        Map<String, Object> sourcePolicies = FullSeasonJson.reqObject(sourceRaw, "policyRefs", "$.c7Source");
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourcePolicies))
                .equals(FullSeasonJson.canonicalize(manifest.policyRefs()))) {
            throw refused("C7 source policyRefs differ from candidate policyRefs");
        }
    }

    private static void validateCandidateSiteRegistry(FullSeasonManifest manifest) {
        SiteEntry medic = manifest.siteRegistry().get(Era2C7Models.MEDIC_SITE_ID);
        if (medic == null || medic.status() != SiteStatus.TBD_FIELD_SURVEY || medic.isInventedCoordinateSet()
                || !medic.hideBeforeDiscovery() || medic.unlockChapterId() == null
                || medic.unlockChapterId() != 3) {
            throw refused("TBD_FIELD_SURVEY_MEDIC_NPC must remain an unlocated, hidden TBD site unlocked at C3; "
                    + "coordinates/UUID come only from Root's explicit QA fixture");
        }
        SiteEntry hub = manifest.siteRegistry().get(Era2C7Models.HUB_SITE_ID);
        if (hub == null || hub.status() != SiteStatus.CANDIDATE_NOT_AUTHORIZED) {
            throw refused("candidate_w1_west_hub must remain CANDIDATE_NOT_AUTHORIZED in the candidate; "
                    + "coordinates come only from Root's explicit QA fixture and must match C6's frozen hub");
        }
        SiteEntry east = manifest.siteRegistry().get(Era2C7Models.EAST_CAMP_A_SITE_ID);
        if (east == null || east.status() != SiteStatus.READ_ONLY_LANDMARK || !east.hasCoordinates()
                || !Era2C7Models.REQUIRED_WORLD.equals(east.worldName())
                || east.x() == null || east.y() == null || east.z() == null
                || Double.compare(east.x(), 59.0) != 0 || Double.compare(east.y(), 62.0) != 0
                || Double.compare(east.z(), 43.0) != 0) {
            throw refused("landmark_p1_east_camp_a must remain the existing C4 read-only landmark at 59/62/43");
        }
    }

    private static List<C7Goal> validateSourceChapterRaw(Map<String, Object> raw) {
        rejectUnknownKeys(raw, SOURCE_CHAPTER_KEYS, "$.c7Content");
        for (String key : SOURCE_CHAPTER_KEYS) {
            if (!raw.containsKey(key)) throw refused("missing source chapter field: " + key);
        }
        if (FullSeasonJson.reqInt(raw, "chapterId", "$.c7Content") != Era2C7Models.CHAPTER_ID) {
            throw refused("source chapterId must be 7");
        }
        if (!Era2C7Models.CHAPTER_CODE.equals(FullSeasonJson.reqString(raw, "chapterCode", "$.c7Content"))) {
            throw refused("source chapterCode mismatch");
        }
        if (FullSeasonJson.reqInt(raw, "era", "$.c7Content") != Era2C7Models.ERA) {
            throw refused("source chapter 7 era must be 1");
        }
        if (!Era2C7Models.CHAPTER_TITLE.equals(FullSeasonJson.reqString(raw, "title", "$.c7Content"))) {
            throw refused("source chapter 7 title mismatch");
        }
        if (!List.of(6).equals(FullSeasonJson.reqIntList(raw, "prerequisites", "$.c7Content"))) {
            throw refused("source chapter 7 prerequisites must be [6]");
        }
        if (!Era2C7Models.STAGE_IDS.equals(FullSeasonJson.reqStringList(raw, "stageIds", "$.c7Content"))) {
            throw refused("source chapter 7 stageIds differ from the authorized four stages");
        }
        List<Object> goalsRaw = FullSeasonJson.reqArray(raw, "goals", "$.c7Content");
        if (goalsRaw.size() != EXPECTED_GOALS.size()) {
            throw refused("source chapter 7 goal count must be " + EXPECTED_GOALS.size()
                    + ", got " + goalsRaw.size());
        }
        List<C7Goal> parsed = new ArrayList<>(goalsRaw.size());
        for (int i = 0; i < goalsRaw.size(); i++) {
            String gp = "$.c7Content.goals[" + i + "]";
            Map<String, Object> go = FullSeasonJson.asObject(goalsRaw.get(i), gp);
            rejectUnknownKeys(go, SOURCE_GOAL_KEYS, gp);
            C7Goal goal = parseSourceGoal(go, gp);
            C7Goal expected = EXPECTED_GOALS.get(i);
            if (!expected.goalId().equals(goal.goalId())) {
                throw refused("goal order/id mismatch at index " + i
                        + ": expected " + expected.goalId() + " got " + goal.goalId());
            }
            if (!expected.equals(goal)) {
                throw refused("source goal differs from the authorized C7 shape: " + expected.goalId());
            }
            parsed.add(goal);
        }
        int mandatoryWeight = 0;
        Set<Integer> mandatoryStages = new java.util.TreeSet<>();
        for (C7Goal g : parsed) {
            if (g.mandatory()) {
                mandatoryWeight += g.weightPct();
                mandatoryStages.add(g.stageIndex());
            }
        }
        if (mandatoryWeight != 100) {
            throw refused("chapter 7 mandatory weights must sum to 100, got " + mandatoryWeight);
        }
        for (int s = 1; s <= Era2C7Models.STAGE_IDS.size(); s++) {
            if (!mandatoryStages.contains(s)) throw refused("chapter 7 stage " + s + " has no mandatory goal");
        }
        Map<String, Object> reward = FullSeasonJson.reqObject(raw, "rewardDefinition", "$.c7Content");
        if (reward.isEmpty()) throw refused("source chapter 7 rewardDefinition archive must not be empty");
        return List.copyOf(parsed);
    }

    private static C7Goal parseSourceGoal(Map<String, Object> go, String gp) {
        String goalId = FullSeasonJson.reqString(go, "goalId", gp);
        int stageIndex = FullSeasonJson.reqInt(go, "stageIndex", gp);
        boolean mandatory = FullSeasonJson.reqBoolean(go, "mandatory", gp);
        GoalOperation op;
        try {
            op = GoalOperation.valueOf(FullSeasonJson.reqString(go, "operationKind", gp));
        } catch (IllegalArgumentException ex) {
            throw refused("unknown source C7 operation at " + gp);
        }
        int target = FullSeasonJson.reqInt(go, "target", gp);
        int weightPct = FullSeasonJson.reqInt(go, "weightPct", gp);
        String parent = FullSeasonJson.optString(go, "parentDisplayGroup", gp);
        String item = FullSeasonJson.optString(go, "itemMaterial", gp);
        Map<String, Integer> facilityComponents = FullSeasonJson.optIntMap(go, "facilityComponents", gp);
        List<String> siteRefs = FullSeasonJson.optStringList(go, "siteRefs", gp);
        String milestone = FullSeasonJson.optString(go, "milestoneEffect", gp);
        String npcRole = FullSeasonJson.optString(go, "npcRole", gp);
        String ledgerNote = FullSeasonJson.optString(go, "ledgerBlockerNote", gp);
        List<String> preferredVariants = FullSeasonJson.optStringList(go, "preferredVariants", gp);
        List<C7Track> tracks = parseSourceTracks(go, gp);
        C7Restrictions restrictions = new C7Restrictions(
                FullSeasonJson.optBoolean(go, "disallowCoordCouponShortcut", false, gp),
                FullSeasonJson.optBoolean(go, "allowExistingFacilityVerify", false, gp),
                FullSeasonJson.optBoolean(go, "verifyAllAtomicReadOnly", false, gp),
                FullSeasonJson.optBoolean(go, "requireBloodMoonWait", false, gp),
                FullSeasonJson.optBoolean(go, "requirePlayerDamage", false, gp),
                FullSeasonJson.optBoolean(go, "excludeAutomatedDeath", false, gp),
                FullSeasonJson.optBoolean(go, "excludeDefenseEventMobs", false, gp),
                FullSeasonJson.optBoolean(go, "excludeTurnedZombie", false, gp),
                FullSeasonJson.optBoolean(go, "requireManagedZombie", false, gp));
        return new C7Goal(goalId, stageIndex, mandatory, op, target, weightPct, parent, item,
                facilityComponents, siteRefs, milestone, npcRole, ledgerNote, tracks, preferredVariants, restrictions);
    }

    private static List<C7Track> parseSourceTracks(Map<String, Object> go, String gp) {
        if (!go.containsKey("oneOfTracks") || go.get("oneOfTracks") == null) return List.of();
        List<Object> arr = FullSeasonJson.reqArray(go, "oneOfTracks", gp);
        List<C7Track> out = new ArrayList<>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            String tp = gp + ".oneOfTracks[" + i + "]";
            Map<String, Object> to = FullSeasonJson.asObject(arr.get(i), tp);
            rejectUnknownKeys(to, SOURCE_TRACK_KEYS, tp);
            String trackId = FullSeasonJson.reqString(to, "trackId", tp);
            TrackOperation op;
            try {
                op = TrackOperation.valueOf(FullSeasonJson.reqString(to, "operationKind", tp));
            } catch (IllegalArgumentException ex) {
                throw refused("unknown source C7 track operation at " + tp);
            }
            out.add(new C7Track(
                    trackId, op,
                    FullSeasonJson.reqInt(to, "creditPerEvent", tp),
                    FullSeasonJson.reqInt(to, "maxEvents", tp),
                    FullSeasonJson.reqInt(to, "maxWeightPoints", tp),
                    FullSeasonJson.optStringList(to, "medicines", tp),
                    FullSeasonJson.optBoolean(to, "noSelfHarm", false, tp),
                    FullSeasonJson.optBoolean(to, "requireManagedZombie", false, tp),
                    FullSeasonJson.optBoolean(to, "excludeTurnedZombie", false, tp),
                    FullSeasonJson.optBoolean(to, "excludeDefenseEventMobs", false, tp),
                    FullSeasonJson.optBoolean(to, "requirePlayerDamage", false, tp),
                    FullSeasonJson.optBoolean(to, "excludeAutomatedDeath", false, tp)));
        }
        return out;
    }

    private static void validateContent(Era2C7Content c) {
        if (!Era2C7Models.FORMAT_VERSION.equals(c.formatVersion())) throw refused("formatVersion mismatch");
        if (!Era2C7Models.MODE_TEST_ONLY_SYNTHETIC.equals(c.mode())
                && !Era2C7Models.MODE_PRODUCTION_CANONICAL.equals(c.mode())) {
            throw refused("mode must be TEST_ONLY_SYNTHETIC or PRODUCTION_CANONICAL");
        }
        if (!Era2C7Models.REQUIRED_WORLD.equals(c.worldName())) {
            throw refused("world must be " + Era2C7Models.REQUIRED_WORLD);
        }
        if (c.seasonId() == null || !c.seasonId().matches("[A-Za-z0-9_-]{1,64}")) throw refused("invalid seasonId");
        if (!Era2C7Models.SOURCE_SEASON_ID.equals(c.sourceSeasonId())) {
            throw refused("sourceSeasonId mismatch");
        }
        if (c.schemaVersion() != Era2C7Models.LEDGER_SCHEMA_VERSION) throw refused("schemaVersion must be 1");
        if (c.sourceSchemaVersion() != Era2C7Models.SOURCE_SCHEMA_VERSION) {
            throw refused("sourceSchemaVersion must be 2");
        }
        if (!Era2C7Models.MANIFEST_VERSION.equals(c.manifestVersion())) throw refused("manifestVersion mismatch");
        if (c.sourceManifestSignature() == null || !c.sourceManifestSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceManifestSignature");
        }
        if (c.sourceCanonicalSignature() == null || !c.sourceCanonicalSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceCanonicalSignature");
        }
        if (c.medicNpcId() == null || !c.medicNpcId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw refused("invalid frozen medicNpcId");
        }
        if (c.medicNpcUuid() == null) throw refused("missing frozen medicNpcUuid");
        if (!Era2C7Models.STAGE_IDS.equals(c.stageIds())) {
            throw refused("frozen stageIds differ from the authorized four stages");
        }
        if (!c.sites().keySet().equals(SITE_IDS)) {
            throw refused("frozen sites must be exactly the three explicit fixture sites");
        }
        for (var e : c.sites().entrySet()) {
            C7Site s = e.getValue();
            if (s == null || !e.getKey().equals(s.refId()) || !c.worldName().equals(s.worldName())
                    || !finite(s.x(), s.y(), s.z())) {
                throw refused("frozen synthetic site invalid: " + e.getKey());
            }
            String expectedDisplay = switch (e.getKey()) {
                case Era2C7Models.MEDIC_SITE_ID -> Era2C7Models.MEDIC_DISPLAY;
                case Era2C7Models.HUB_SITE_ID -> Era2C7Models.HUB_DISPLAY;
                case Era2C7Models.EAST_CAMP_A_SITE_ID -> Era2C7Models.EAST_CAMP_A_DISPLAY;
                default -> throw refused("unexpected frozen site ref: " + e.getKey());
            };
            if (!expectedDisplay.equals(s.displayName()) || containsDisallowedLabelMarker(s.displayName())) {
                throw refused("frozen site display name invalid: " + e.getKey());
            }
        }
        if (c.goals().size() != EXPECTED_GOALS.size()) throw refused("frozen goal count mismatch");
        int mandatoryWeight = 0;
        for (int i = 0; i < EXPECTED_GOALS.size(); i++) {
            C7Goal expected = EXPECTED_GOALS.get(i);
            C7Goal actual = c.goals().get(i);
            if (!expected.equals(actual)) {
                throw refused("frozen goal differs from the authorized C7 shape at " + expected.goalId());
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
        List<C7Goal> sourceGoals;
        try {
            sourceRoot = FullSeasonJson.parseObject(c.sourceChapterCanonicalJson(), "frozen-c7-source");
            sourceGoals = validateSourceChapterRaw(sourceRoot);
        } catch (RuntimeException ex) {
            throw refused("frozen source chapter archive is invalid: " + ex.getMessage());
        }
        String sourceCanonical = FullSeasonJson.canonicalize(sourceRoot);
        if (!sourceCanonical.equals(c.sourceChapterCanonicalJson())) {
            throw refused("frozen source chapter archive is not canonical");
        }
        if (!sourceGoals.equals(c.goals())) {
            throw refused("frozen source chapter goals disagree with frozen C7 goals");
        }
        Map<String, Object> archiveReward = FullSeasonJson.reqObject(
                sourceRoot, "rewardDefinition", "frozen-c7-source");
        if (!FullSeasonJson.canonicalize(archiveReward)
                .equals(FullSeasonJson.canonicalize(c.sourceRewardDefinition()))) {
            throw refused("frozen sourceRewardDefinition disagrees with source chapter archive");
        }
        try {
            Map<String, Object> sigRoot = FullSeasonJson.parseObject(
                    c.sourceSignatureInputCanonicalJson(), "frozen-c7-signature-source");
            rejectUnknownKeys(sigRoot, SOURCE_SIGNATURE_ROOT_KEYS, "frozen-c7-signature-source");
            for (String key : SOURCE_SIGNATURE_ROOT_KEYS) {
                if (!sigRoot.containsKey(key)) throw refused("missing signature source field: " + key);
            }
            String sigCanonical = FullSeasonJson.canonicalize(sigRoot);
            if (!sigCanonical.equals(c.sourceSignatureInputCanonicalJson())) {
                throw refused("frozen signature source archive is not canonical");
            }
            if (!FullSeasonJson.sha256Hex(sigCanonical).equals(c.sourceCanonicalSignature())) {
                throw refused("frozen sourceCanonicalSignature does not match signature source archive");
            }
            if (!Era2C7Models.SOURCE_SIGNATURE_FORMAT.equals(
                    FullSeasonJson.reqString(sigRoot, "format", "frozen-c7-signature-source"))) {
                throw refused("frozen signature source format mismatch");
            }
            if (!Era2C7Models.SOURCE_SEASON_ID.equals(
                    FullSeasonJson.reqString(sigRoot, "seasonId", "frozen-c7-signature-source"))
                    || FullSeasonJson.reqInt(sigRoot, "schemaVersion", "frozen-c7-signature-source")
                    != Era2C7Models.SOURCE_SCHEMA_VERSION
                    || !Era2C7Models.MANIFEST_VERSION.equals(
                    FullSeasonJson.reqString(sigRoot, "manifestVersion", "frozen-c7-signature-source"))
                    || !Era2C7Models.REQUIRED_WORLD.equals(
                    FullSeasonJson.reqString(sigRoot, "worldName", "frozen-c7-signature-source"))
                    || FullSeasonJson.reqInt(sigRoot, "chapterId", "frozen-c7-signature-source")
                    != Era2C7Models.CHAPTER_ID) {
                throw refused("frozen signature source identity mismatch");
            }
            Map<String, Object> sigChapter = FullSeasonJson.reqObject(
                    sigRoot, "chapter", "frozen-c7-signature-source");
            String sigChapterCanonical = FullSeasonJson.canonicalize(sigChapter);
            if (!sigChapterCanonical.equals(c.sourceChapterCanonicalJson())) {
                throw refused("frozen signature source chapter differs from frozen source chapter archive");
            }
            validateSourceRelevantSites(FullSeasonJson.reqObject(
                    sigRoot, "relevantSites", "frozen-c7-signature-source"));
            validateSourcePolicyRefs(FullSeasonJson.reqObject(
                    sigRoot, "policyRefs", "frozen-c7-signature-source"));
            FullSeasonJson.reqObject(sigRoot, "typedRewardCatalog", "frozen-c7-signature-source");
            Map<String, Object> eastRaw = FullSeasonJson.asObject(
                    FullSeasonJson.reqObject(sigRoot, "relevantSites", "frozen-c7-signature-source")
                            .get(Era2C7Models.EAST_CAMP_A_SITE_ID),
                    "frozen-c7-signature-source.relevantSites.eastCampA");
            Double eastX = FullSeasonJson.optNullableDouble(eastRaw, "x", "frozen-c7.eastCampA");
            Double eastY = FullSeasonJson.optNullableDouble(eastRaw, "y", "frozen-c7.eastCampA");
            Double eastZ = FullSeasonJson.optNullableDouble(eastRaw, "z", "frozen-c7.eastCampA");
            C7Site frozenEast = c.sites().get(Era2C7Models.EAST_CAMP_A_SITE_ID);
            if (eastX == null || eastY == null || eastZ == null || frozenEast == null
                    || Double.compare(eastX, frozenEast.x()) != 0
                    || Double.compare(eastY, frozenEast.y()) != 0
                    || Double.compare(eastZ, frozenEast.z()) != 0) {
                throw refused("frozen eastCamp site does not match the existing C4 landmark coordinates");
            }
        } catch (RuntimeException ex) {
            throw refused("frozen signature source archive is invalid: " + ex.getMessage());
        }
    }

    private static void validateSourceRelevantSites(Map<String, Object> sitesRaw) {
        if (!sitesRaw.keySet().equals(SITE_IDS)) {
            throw refused("source relevantSites must be exactly the three referenced sites");
        }
        for (String refId : SITE_IDS) {
            Map<String, Object> so = FullSeasonJson.asObject(sitesRaw.get(refId), "$.source.relevantSites." + refId);
            rejectUnknownKeys(so, SOURCE_SITE_KEYS, "$.source.relevantSites." + refId);
            for (String key : SOURCE_SITE_KEYS) {
                if (!so.containsKey(key)) throw refused("missing source site field " + refId + "." + key);
            }
            String status = FullSeasonJson.reqString(so, "status", "$.source.relevantSites." + refId);
            String display = FullSeasonJson.reqString(so, "displayName", "$.source.relevantSites." + refId);
            if (display.isBlank()) throw refused("blank source site displayName: " + refId);
            boolean hide = FullSeasonJson.reqBoolean(so, "hideBeforeDiscovery", "$.source.relevantSites." + refId);
            int unlock = FullSeasonJson.reqInt(so, "unlockChapterId", "$.source.relevantSites." + refId);
            String world = FullSeasonJson.optNullableString(so, "worldName", "$.source.relevantSites." + refId);
            Double x = FullSeasonJson.optNullableDouble(so, "x", "$.source.relevantSites." + refId);
            Double y = FullSeasonJson.optNullableDouble(so, "y", "$.source.relevantSites." + refId);
            Double z = FullSeasonJson.optNullableDouble(so, "z", "$.source.relevantSites." + refId);
            switch (refId) {
                case Era2C7Models.MEDIC_SITE_ID -> {
                    if (!"TBD_FIELD_SURVEY".equals(status) || !hide || unlock != 3
                            || world != null || x != null || y != null || z != null) {
                        throw refused("TBD_FIELD_SURVEY_MEDIC_NPC must stay unresolved/hidden with no coordinates");
                    }
                }
                case Era2C7Models.HUB_SITE_ID -> {
                    if (!"CANDIDATE_NOT_AUTHORIZED".equals(status) || hide || unlock != 1
                            || !Era2C7Models.REQUIRED_WORLD.equals(world) || x == null || y == null || z == null
                            || Double.compare(x, -53.0) != 0 || Double.compare(y, 76.0) != 0
                            || Double.compare(z, 34.0) != 0) {
                        throw refused("candidate_w1_west_hub source site shape changed");
                    }
                }
                case Era2C7Models.EAST_CAMP_A_SITE_ID -> {
                    if (!"READ_ONLY_LANDMARK".equals(status) || hide || unlock != 1
                            || !Era2C7Models.REQUIRED_WORLD.equals(world) || x == null || y == null || z == null
                            || Double.compare(x, 59.0) != 0 || Double.compare(y, 62.0) != 0
                            || Double.compare(z, 43.0) != 0) {
                        throw refused("landmark_p1_east_camp_a must stay the existing C4 landmark 59/62/43");
                    }
                }
                default -> throw refused("unexpected source site ref: " + refId);
            }
        }
    }

    private static void validateSourcePolicyRefs(Map<String, Object> p) {
        expectPolicy(p, "noSecondLedger", true);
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

    private static boolean containsDisallowedLabelMarker(String label) {
        String upper = label == null ? "" : label.toUpperCase(Locale.ROOT);
        return upper.contains("TBD") || upper.contains("CANDIDATE") || upper.contains("TEST_ONLY")
                || upper.contains("TEST ONLY");
    }

    private static boolean finite(double... values) {
        for (double v : values) if (!Double.isFinite(v) || Math.abs(v) > 30_000_000.0) return false;
        return true;
    }

    /** Strictly decodes and cross-verifies C7 frozen content from a ledger's existing content binding. */
    public static Era2C7Content decodeFrozenRules(FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        if (rules.chapterId() != Era2C7Models.CHAPTER_ID || rules.era() != Era2C7Models.ERA
                || !List.of(6).equals(rules.prerequisites())) {
            throw refused("frozen rules are not chapter 7 / era 1 / prerequisite [6]");
        }
        ChapterContentBinding binding = rules.contentBindingOpt()
                .orElseThrow(() -> refused("chapter 7 has no frozen content binding"));
        if (!Era2C7Models.FORMAT_VERSION.equals(binding.contentFormat())) {
            throw refused("unsupported chapter 7 content format: " + binding.contentFormat());
        }
        ChapterContentBinding verified = ChapterContentBinding.decodeAndVerify(
                rules.rulesHash(), binding.manifestVersion(), binding.contentFormat(),
                binding.canonicalPayloadBase64(), binding.contentHash(), binding.combinedBindingHash());
        String json = verified.canonicalPayloadUtf8();
        Map<String, Object> root = FullSeasonJson.parseObject(json, "frozen-c7-chapter");
        Era2C7Content content = fromRoot(root);
        validateContent(content);
        if (!content.seasonId().equals(rules.seasonId())
                || !content.manifestVersion().equals(verified.manifestVersion())
                || content.schemaVersion() != rules.schemaVersion()) {
            throw refused("frozen content season/schema/manifestVersion mismatch with core rules");
        }
        List<GoalSpec> specs = content.goals().stream().map(C7Goal::toGoalSpec).toList();
        if (!specs.equals(rules.goals())) throw refused("frozen content goals mismatch with core rules");
        if (!rules.sharedPool().equals(ACTIVE_FROZEN_SHARED_POOL)) {
            throw refused("C7 slice must keep the unreviewed reward pool inactive (empty core sharedPool)");
        }
        FrozenChapterRules canonicalCore = FrozenChapterRules.freeze(
                rules.seasonId(), rules.schemaVersion(), Era2C7Models.CHAPTER_ID, Era2C7Models.ERA,
                List.of(6), specs, ACTIVE_FROZEN_SHARED_POOL);
        if (!canonicalCore.rulesHash().equals(rules.rulesHash())) {
            throw refused("core rulesHash is not the canonical C7 hash");
        }
        String canonicalRoundTrip = FullSeasonJson.canonicalize(toRoot(content));
        if (!canonicalRoundTrip.equals(json)) throw refused("C7 frozen content is not canonical JSON");
        return content;
    }

    /** Convenience decoder from an open ledger; never reads external mutable JSON. */
    public static Era2C7Content decodeFromLedger(SeasonLedger ledger) {
        Objects.requireNonNull(ledger, "ledger");
        FrozenChapterRules rules = ledger.frozenRules(Era2C7Models.CHAPTER_ID)
                .orElseThrow(() -> refused("chapter 7 is not tracked/frozen in this ledger"));
        return decodeFrozenRules(rules);
    }

    private static Map<String, Object> toRoot(Era2C7Content c) {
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
        root.put("medicNpcId", c.medicNpcId());
        root.put("medicNpcUuid", c.medicNpcUuid().toString());
        root.put("stageIds", new ArrayList<Object>(c.stageIds()));
        root.put("sourceChapterCanonicalJson", c.sourceChapterCanonicalJson());
        root.put("sourceSignatureInputCanonicalJson", c.sourceSignatureInputCanonicalJson());

        LinkedHashMap<String, Object> sites = new LinkedHashMap<>();
        for (C7Site s : new TreeMap<>(c.sites()).values()) {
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
        for (C7Goal g : c.goals()) {
            LinkedHashMap<String, Object> gm = new LinkedHashMap<>();
            gm.put("goalId", g.goalId());
            gm.put("stageIndex", num(g.stageIndex()));
            gm.put("mandatory", g.mandatory());
            gm.put("operationKind", g.operationKind().name());
            gm.put("target", num(g.target()));
            gm.put("weightPct", num(g.weightPct()));
            gm.put("parentDisplayGroup", g.parentDisplayGroup());
            gm.put("itemMaterial", g.itemMaterial());
            LinkedHashMap<String, Object> facilities = new LinkedHashMap<>();
            for (var e : new TreeMap<>(g.facilityComponents()).entrySet()) {
                facilities.put(e.getKey(), num(e.getValue()));
            }
            gm.put("facilityComponents", facilities);
            gm.put("siteRefs", new ArrayList<Object>(g.siteRefs()));
            gm.put("milestoneEffect", g.milestoneEffect());
            gm.put("npcRole", g.npcRole());
            gm.put("ledgerBlockerNote", g.ledgerBlockerNote());
            List<Object> tracks = new ArrayList<>();
            for (C7Track t : g.oneOfTracks()) {
                LinkedHashMap<String, Object> tm = new LinkedHashMap<>();
                tm.put("trackId", t.trackId());
                tm.put("operationKind", t.operationKind().name());
                tm.put("creditPerEvent", num(t.creditPerEvent()));
                tm.put("maxEvents", num(t.maxEvents()));
                tm.put("maxWeightPoints", num(t.maxWeightPoints()));
                tm.put("medicines", new ArrayList<Object>(t.medicines()));
                tm.put("noSelfHarm", t.noSelfHarm());
                tm.put("requireManagedZombie", t.requireManagedZombie());
                tm.put("excludeTurnedZombie", t.excludeTurnedZombie());
                tm.put("excludeDefenseEventMobs", t.excludeDefenseEventMobs());
                tm.put("requirePlayerDamage", t.requirePlayerDamage());
                tm.put("excludeAutomatedDeath", t.excludeAutomatedDeath());
                tracks.add(tm);
            }
            gm.put("oneOfTracks", tracks);
            gm.put("preferredVariants", new ArrayList<Object>(g.preferredVariants()));
            LinkedHashMap<String, Object> rm = new LinkedHashMap<>();
            C7Restrictions r = g.restrictions();
            rm.put("disallowCoordCouponShortcut", r.disallowCoordCouponShortcut());
            rm.put("allowExistingFacilityVerify", r.allowExistingFacilityVerify());
            rm.put("verifyAllAtomicReadOnly", r.verifyAllAtomicReadOnly());
            rm.put("requireBloodMoonWait", r.requireBloodMoonWait());
            rm.put("requirePlayerDamage", r.requirePlayerDamage());
            rm.put("excludeAutomatedDeath", r.excludeAutomatedDeath());
            rm.put("excludeDefenseEventMobs", r.excludeDefenseEventMobs());
            rm.put("excludeTurnedZombie", r.excludeTurnedZombie());
            rm.put("requireManagedZombie", r.requireManagedZombie());
            gm.put("restrictions", rm);
            goals.add(gm);
        }
        root.put("goals", goals);
        root.put("sourceRewardDefinition", FullSeasonJson.deepCopy(c.sourceRewardDefinition()));
        return root;
    }

    @SuppressWarnings("unchecked")
    private static Era2C7Content fromRoot(Map<String, Object> root) {
        requireExactKeys(root, ROOT_KEYS, "frozen C7 root");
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
        String medicNpcId = FullSeasonJson.reqString(root, "medicNpcId", "$");
        UUID medicNpcUuid;
        try {
            medicNpcUuid = UUID.fromString(FullSeasonJson.reqString(root, "medicNpcUuid", "$"));
        } catch (IllegalArgumentException ex) {
            throw refused("invalid frozen medicNpcUuid");
        }
        List<String> stageIds = FullSeasonJson.reqStringList(root, "stageIds", "$");
        String sourceChapterCanonicalJson = FullSeasonJson.reqString(root, "sourceChapterCanonicalJson", "$");
        String sourceSignatureInputCanonicalJson = FullSeasonJson.reqString(root, "sourceSignatureInputCanonicalJson", "$");

        Map<String, Object> sitesRaw = FullSeasonJson.reqObject(root, "sites", "$");
        Map<String, C7Site> sites = new TreeMap<>();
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
            sites.put(e.getKey(), new C7Site(e.getKey(), displayName, sw, sx, sy, sz));
        }

        List<Object> goalsRaw = FullSeasonJson.reqArray(root, "goals", "$");
        List<C7Goal> goals = new ArrayList<>(goalsRaw.size());
        for (int i = 0; i < goalsRaw.size(); i++) {
            String gp = "$.goals[" + i + "]";
            Map<String, Object> go = FullSeasonJson.asObject(goalsRaw.get(i), gp);
            requireExactKeys(go, GOAL_KEYS, gp);
            String goalId = FullSeasonJson.reqString(go, "goalId", gp);
            int stageIndex = FullSeasonJson.reqInt(go, "stageIndex", gp);
            boolean mandatory = FullSeasonJson.reqBoolean(go, "mandatory", gp);
            GoalOperation op;
            try {
                op = GoalOperation.valueOf(FullSeasonJson.reqString(go, "operationKind", gp));
            } catch (IllegalArgumentException ex) {
                throw refused("unknown frozen C7 operation at " + gp);
            }
            int target = FullSeasonJson.reqInt(go, "target", gp);
            int weightPct = FullSeasonJson.reqInt(go, "weightPct", gp);
            String parent = FullSeasonJson.optNullableString(go, "parentDisplayGroup", gp);
            String item = FullSeasonJson.optNullableString(go, "itemMaterial", gp);
            FullSeasonJson.reqObject(go, "facilityComponents", gp);
            Map<String, Integer> facilityComponents = FullSeasonJson.optIntMap(go, "facilityComponents", gp);
            List<String> siteRefs = FullSeasonJson.reqStringList(go, "siteRefs", gp);
            String milestone = FullSeasonJson.optNullableString(go, "milestoneEffect", gp);
            String npcRole = FullSeasonJson.optNullableString(go, "npcRole", gp);
            String ledgerNote = FullSeasonJson.optNullableString(go, "ledgerBlockerNote", gp);
            List<C7Track> tracks = new ArrayList<>();
            List<Object> tracksRaw = FullSeasonJson.reqArray(go, "oneOfTracks", gp);
            for (int ti = 0; ti < tracksRaw.size(); ti++) {
                String tp = gp + ".oneOfTracks[" + ti + "]";
                Map<String, Object> to = FullSeasonJson.asObject(tracksRaw.get(ti), tp);
                requireExactKeys(to, TRACK_KEYS, tp);
                TrackOperation top;
                try {
                    top = TrackOperation.valueOf(FullSeasonJson.reqString(to, "operationKind", tp));
                } catch (IllegalArgumentException ex) {
                    throw refused("unknown frozen C7 track operation at " + tp);
                }
                tracks.add(new C7Track(
                        FullSeasonJson.reqString(to, "trackId", tp),
                        top,
                        FullSeasonJson.reqInt(to, "creditPerEvent", tp),
                        FullSeasonJson.reqInt(to, "maxEvents", tp),
                        FullSeasonJson.reqInt(to, "maxWeightPoints", tp),
                        FullSeasonJson.reqStringList(to, "medicines", tp),
                        FullSeasonJson.reqBoolean(to, "noSelfHarm", tp),
                        FullSeasonJson.reqBoolean(to, "requireManagedZombie", tp),
                        FullSeasonJson.reqBoolean(to, "excludeTurnedZombie", tp),
                        FullSeasonJson.reqBoolean(to, "excludeDefenseEventMobs", tp),
                        FullSeasonJson.reqBoolean(to, "requirePlayerDamage", tp),
                        FullSeasonJson.reqBoolean(to, "excludeAutomatedDeath", tp)));
            }
            List<String> preferredVariants = FullSeasonJson.reqStringList(go, "preferredVariants", gp);
            Map<String, Object> ro = FullSeasonJson.reqObject(go, "restrictions", gp);
            requireExactKeys(ro, RESTRICTION_KEYS, gp + ".restrictions");
            C7Restrictions restrictions = new C7Restrictions(
                    FullSeasonJson.reqBoolean(ro, "disallowCoordCouponShortcut", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "allowExistingFacilityVerify", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "verifyAllAtomicReadOnly", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "requireBloodMoonWait", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "requirePlayerDamage", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "excludeAutomatedDeath", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "excludeDefenseEventMobs", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "excludeTurnedZombie", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "requireManagedZombie", gp + ".restrictions"));
            goals.add(new C7Goal(goalId, stageIndex, mandatory, op, target, weightPct, parent, item,
                    facilityComponents, siteRefs, milestone, npcRole, ledgerNote, tracks, preferredVariants,
                    restrictions));
        }
        Map<String, Object> sourceReward = FullSeasonJson.reqObject(root, "sourceRewardDefinition", "$");
        return new Era2C7Content(formatVersion, seasonId, sourceSeasonId, schemaVersion, sourceSchemaVersion,
                manifestVersion, sourceManifestSignature, sourceCanonicalSignature, mode, worldName, medicNpcId,
                medicNpcUuid, stageIds, sites, goals, sourceChapterCanonicalJson, sourceSignatureInputCanonicalJson,
                (Map<String, Object>) FullSeasonJson.deepCopy(sourceReward));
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
