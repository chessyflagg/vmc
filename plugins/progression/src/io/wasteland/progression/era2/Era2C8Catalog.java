package io.wasteland.progression.era2;

import io.wasteland.progression.era2.Era2C8Models.C8Checkpoint;
import io.wasteland.progression.era2.Era2C8Models.C8Goal;
import io.wasteland.progression.era2.Era2C8Models.C8Site;
import io.wasteland.progression.era2.Era2C8Models.C8VoyageBounds;
import io.wasteland.progression.era2.Era2C8Models.CompiledC8;
import io.wasteland.progression.era2.Era2C8Models.Era2C8Content;
import io.wasteland.progression.era2.Era2C8Models.GoalOperation;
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
 * Reviewable compiler/freezer/decoder for the isolated Era II C8 chapter ("第一条补给航线").
 *
 * <p>Source policy:
 * <ul>
 *   <li>{@code C8-CANONICAL-SOURCE.json} is the real normalized signature input produced by
 *       {@link FullSeasonCompiler#chapterSignature}; it must canonical-match the corresponding parts
 *       of {@code reference/full-season-candidate.json} and its SHA-256 must equal the compiler signature.</li>
 *   <li>All four stages, ten goals (nine mandatory + one optional), targets, weights (mandatory sum 100),
 *       route checkpoints, bounded voyage box, P1 old_signal_station binding and every restriction are pinned
 *       to the canonical chapter shape.</li>
 *   <li>Coordinates come from an explicit Root-confirmed {@link Era2C8SiteFixture}, which must equal the pinned
 *       canonical values (terminal 36.5/72/36.5, 5 CPs, voyage box 88..168 / 28..132 / 55..72, generator 39/72/36).</li>
 *   <li>Frozen content is bound into the existing {@link SeasonLedger} through the existing
 *       {@link ChapterContentBinding}. No second ledger and no C1-C7 format/hash rewrite occurs.</li>
 *   <li>The candidate reward definition is retained only as read-only {@code sourceRewardDefinition}; the active
 *       frozen shared pool is EMPTY and no active root {@code rewardDefinition} is serialized.</li>
 * </ul>
 */
public final class Era2C8Catalog {
    private Era2C8Catalog() {}

    private static final String REFUSED = "ERA2_C8_REFUSED: ";

    private static final Set<String> ROOT_KEYS = Set.of(
            "formatVersion", "seasonId", "sourceSeasonId", "schemaVersion", "sourceSchemaVersion",
            "manifestVersion", "sourceManifestSignature", "sourceCanonicalSignature", "mode", "worldName",
            "terminalNpcId", "terminalNpcUuid", "terminalNpcRole", "stageIds", "sites", "goals",
            "routeCheckpoints", "voyageBounds", "sourceChapterCanonicalJson",
            "sourceSignatureInputCanonicalJson", "sourceRewardDefinition");
    private static final Set<String> SITE_KEYS = Set.of("displayName", "worldName", "x", "y", "z", "synthetic");
    private static final Set<String> CHECKPOINT_KEYS = Set.of("index", "x", "y", "z", "r");
    private static final Set<String> VOYAGE_BOUNDS_KEYS = Set.of("minX", "maxX", "minZ", "maxZ", "minY", "maxY");
    private static final Set<String> GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct", "siteRefs",
            "itemMaterial", "note", "requiredStates", "noDirectSetState", "noDuplicateItemDebit",
            "allowBlockShips", "allowBoatSwap", "requireRealWater", "disallowCoordCouponShortcut",
            "hideBeforeDiscovery", "leaseServiceRef", "mobTagPdc", "blockedByDailyStationCd",
            "stackDailyRewardPool", "slimefunComponentsAnyOf", "allowExistingFacilityVerify",
            "verifyAllAtomicReadOnly", "requireNativeRestoredAfterSafeDawn", "ifAlreadyRestoredVerifyOnly",
            "milestoneEffect", "bonusCondition");
    private static final Set<String> SOURCE_SIGNATURE_ROOT_KEYS = Set.of(
            "format", "seasonId", "schemaVersion", "manifestVersion", "worldName", "chapterId", "chapter",
            "relevantSites", "typedRewardCatalog", "policyRefs");
    private static final Set<String> SOURCE_CHAPTER_KEYS = Set.of(
            "chapterId", "chapterCode", "era", "title", "prerequisites", "stageIds", "goals",
            "rewardDefinition", "p1OldSignalStationBinding");
    private static final Set<String> SOURCE_GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct", "siteRefs",
            "itemMaterial", "note", "requiredStates", "noDirectSetState", "noDuplicateItemDebit",
            "allowBlockShips", "allowBoatSwap", "requireRealWater", "disallowCoordCouponShortcut",
            "hideBeforeDiscovery", "leaseServiceRef", "mobTagPdc", "blockedByDailyStationCd",
            "stackDailyRewardPool", "slimefunComponentsAnyOf", "allowExistingFacilityVerify",
            "verifyAllAtomicReadOnly", "requireNativeRestoredAfterSafeDawn", "ifAlreadyRestoredVerifyOnly",
            "milestoneEffect", "bonusCondition");
    private static final Set<String> SITE_IDS = Set.of(
            Era2C8Models.TERMINAL_SITE_ID,
            Era2C8Models.ROUTE_SITE_ID,
            Era2C8Models.GENERATOR_SITE_ID);
    private static final Set<String> SOURCE_SITE_BASE_KEYS = Set.of(
            "displayName", "hideBeforeDiscovery", "provenance", "status", "unlockChapterId",
            "worldName", "x", "y", "z");
    private static final Set<String> SOURCE_SITE_TERMINAL_KEYS = Set.of(
            "displayName", "hideBeforeDiscovery", "provenance", "siteDisclosureGate", "status",
            "unlockChapterId", "worldName", "x", "y", "z");

    private static final Set<String> BINDING_KEYS = Set.of(
            "regionId", "observedBaselineState", "center", "discoverRadius", "activeRadius", "safeRadius",
            "protectedCoreChunk", "readonlySign", "transitions", "noDirectSetState", "noDuplicateItemDebit",
            "noDuplicateLegacyReward", "preserveLegacyDailySupplyPool", "stackDailySupplyOnCompletion",
            "hideHiddenLandmarksBeforeDiscovery", "targetState", "stateCompatibilityMatrix",
            "nativeRequirementsReference", "nativeBoatRouteSpec", "completionSourceBlocker",
            "newSeasonMilestone", "unlocksPublicRouteNode");
    private static final Set<String> CENTER_KEYS = Set.of("worldName", "x", "y", "z");
    private static final Set<String> CORE_KEYS = Set.of("cx", "cz");
    private static final Set<String> SIGN_KEYS = Set.of("x", "y", "z");
    private static final Set<String> TRANSITION_KEYS = Set.of("toInvestigating", "toRepairing", "toRestored");
    private static final Set<String> MATRIX_KEYS = Set.of("UNDISCOVERED", "INVESTIGATING", "REPAIRING", "RESTORED");
    private static final Set<String> NATIVE_REQ_KEYS = Set.of("investigating", "repairing");
    private static final Set<String> INVESTIGATING_REQ_KEYS = Set.of(
            "deliverTorch", "eastCargoBarrelVisit", "managedKill", "minEra", "minScore",
            "nativeOnceReward", "stationVisit");
    private static final Set<String> REPAIRING_REQ_KEYS = Set.of(
            "boatRoute", "deliverBasicCircuitBoard", "deliverBattery", "deliverBread",
            "deliverCopperIngot", "generatorAt39_72_36", "minEra", "minScore", "nativeOnceReward",
            "voyageWaterChunks");
    private static final Set<String> EAST_BARREL_KEYS = Set.of("hideBeforeDiscovery", "r", "x", "y", "z");
    private static final Set<String> STATION_VISIT_KEYS = Set.of("r", "x", "y", "z");
    private static final Set<String> INVESTIGATING_REWARD_KEYS = Set.of(
            "BREAD", "COPPER_INGOT", "EXPERIENCE_BOTTLE");
    private static final Set<String> REPAIRING_REWARD_KEYS = Set.of(
            "EXPERIENCE_BOTTLE", "GOLDEN_CARROT", "customBanner");
    private static final Set<String> BOAT_SPEC_KEYS = Set.of(
            "allowBlockShips", "allowBoatSwap", "checkpoints", "corridorDeviationBlocks",
            "hideBeforeDiscovery", "maxJumpBlocks", "minIntervalMs", "oncePerPlayer", "ordered",
            "requireRealWater", "timeoutSeconds", "voyageBounds", "waterReverifyRequired");

    /** Every frozen goal is pinned here in canonical source order; changes are rejected, never corrected. */
    private static final List<C8Goal> EXPECTED_GOALS = List.of(
            new C8Goal(Era2C8Models.GOAL_NPC_START, 1, true, GoalOperation.NPC_INTERACT,
                    1, 5, List.of(Era2C8Models.TERMINAL_SITE_ID), null, null, List.of(),
                    false, false, false, false, false, false, false, null, null, false, false,
                    List.of(), false, false, false, false, null, null),
            new C8Goal(Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED, 1, true, GoalOperation.P1_REGION_STATE_CHECK,
                    1, 10, List.of(Era2C8Models.TERMINAL_SITE_ID), null, null,
                    Era2C8Models.P1_REQUIRED_INVESTIGATING,
                    true, true, false, false, false, false, false, null, null, false, false,
                    List.of(), false, false, false, false, null, null),
            new C8Goal(Era2C8Models.GOAL_DELIVER_OAK_BOAT, 1, true, GoalOperation.DELIVER,
                    1, 5, List.of(), "OAK_BOAT", Era2C8Models.DELIVER_OAK_BOAT_NOTE, List.of(),
                    false, false, false, false, false, false, false, null, null, false, false,
                    List.of(), false, false, false, false, null, null),
            new C8Goal(Era2C8Models.GOAL_VERIFY_P1_REPAIRING, 2, true, GoalOperation.P1_REGION_STATE_CHECK,
                    1, 10, List.of(Era2C8Models.TERMINAL_SITE_ID), null, null,
                    Era2C8Models.P1_REQUIRED_REPAIRING,
                    true, true, false, false, false, false, false, null, null, false, false,
                    List.of(), false, false, false, false, null, null),
            new C8Goal(Era2C8Models.GOAL_BOAT_ROUTE_RUN, 2, true, GoalOperation.BOAT_ROUTE_RUN,
                    1, 20, List.of(Era2C8Models.ROUTE_SITE_ID), null, null, List.of(),
                    false, false, false, false, true, true, true, null, null, false, false,
                    List.of(), false, false, false, false, null, null),
            new C8Goal(Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS, 2, true, GoalOperation.VOYAGE_WATER_CHUNKS,
                    12, 10, List.of(Era2C8Models.ROUTE_SITE_ID), null,
                    Era2C8Models.VOYAGE_WATER_CHUNKS_NOTE, List.of(),
                    false, false, false, false, false, false, true, null, null, false, false,
                    List.of(), false, false, false, false, null, null),
            new C8Goal(Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE, 3, true,
                    GoalOperation.CONTROLLED_DEFENSE_EVENT,
                    1, 20, List.of(Era2C8Models.TERMINAL_SITE_ID), null, null, List.of(),
                    false, false, false, false, false, false, false,
                    Era2C8Models.LEASE_SERVICE_REF, Era2C8Models.MOB_TAG_PDC, false, false,
                    List.of(), false, false, false, false, null, null),
            new C8Goal(Era2C8Models.GOAL_VERIFY_P1_SIGNAL_STATION, 4, true, GoalOperation.FACILITY_VERIFY,
                    1, 10, List.of(Era2C8Models.GENERATOR_SITE_ID), null, null, List.of(),
                    false, false, false, false, false, false, false, null, null, false, false,
                    Era2C8Models.ALLOWED_GENERATOR_IDS, true, true, true, true, null, null),
            new C8Goal(Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE, 4, true, GoalOperation.NPC_INTERACT,
                    1, 10, List.of(Era2C8Models.TERMINAL_SITE_ID), null, null, List.of(),
                    false, false, false, false, false, false, false, null, null, false, false,
                    List.of(), false, false, false, false,
                    Era2C8Models.MILESTONE_FIRST_SUPPLY_ROUTE_COMPLETE, null),
            new C8Goal(Era2C8Models.GOAL_OPT_ZERO_CORE_DAMAGE, 3, false,
                    GoalOperation.DEFENSE_BONUS_CONDITION,
                    1, 0, List.of(), null, null, List.of(),
                    false, false, false, false, false, false, false, null, null, false, false,
                    List.of(), false, false, false, false, null, Era2C8Models.BONUS_ZERO_CORE_DAMAGE)
    );

    /** Candidate reward definition is retained for review only; no active C8 pool is frozen in this slice. */
    public static final Map<String, Integer> ACTIVE_FROZEN_SHARED_POOL = Map.of();

    /** Primary compile entry: real C8 canonical source + full-season candidate + ledger season + QA fixture. */
    public static CompiledC8 compile(Path c8SourceJson, Path fullSeasonJson, String ledgerSeasonId,
                                     Era2C8SiteFixture fixture) {
        return compile(c8SourceJson, fullSeasonJson, ledgerSeasonId, fixture, false);
    }

    /** P3-109 production canonical compile: same canonical source checks, fresh mode (no TEST_ONLY label). */
    public static CompiledC8 compileProduction(Path c8SourceJson, Path fullSeasonJson, String ledgerSeasonId,
                                               Era2C8SiteFixture fixture) {
        return compile(c8SourceJson, fullSeasonJson, ledgerSeasonId, fixture, true);
    }

    private static CompiledC8 compile(Path c8SourceJson, Path fullSeasonJson, String ledgerSeasonId,
                                      Era2C8SiteFixture fixture, boolean productionMode) {
        Objects.requireNonNull(c8SourceJson, "c8SourceJson");
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        Objects.requireNonNull(fixture, "fixture");
        if (ledgerSeasonId == null || !ledgerSeasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException(REFUSED + "invalid ledger seasonId");
        }
        Map<String, Object> sourceRaw = FullSeasonJson.readObjectFile(c8SourceJson);
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        ChapterView candidateChapter = findChapter8(manifest);
        validateSourceSignatureInputAgainstManifest(sourceRaw, manifest, candidateChapter);
        return compileInternal(sourceRaw, manifest, candidateChapter, ledgerSeasonId, fixture, productionMode);
    }

    /** Convenience: freezes using the candidate's own seasonId. */
    public static CompiledC8 compile(Path c8SourceJson, Path fullSeasonJson, Era2C8SiteFixture fixture) {
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        return compile(c8SourceJson, fullSeasonJson, manifest.seasonId(), fixture);
    }

    private static ChapterView findChapter8(FullSeasonManifest manifest) {
        return manifest.chapters().stream()
                .filter(c -> c.chapterId() == Era2C8Models.CHAPTER_ID)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(REFUSED + "full-season candidate has no chapter 8"));
    }

    private static CompiledC8 compileInternal(Map<String, Object> sourceRaw, FullSeasonManifest manifest,
                                              ChapterView candidateChapter, String ledgerSeasonId,
                                              Era2C8SiteFixture fixture, boolean productionMode) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(candidateChapter, "candidateChapter");
        Objects.requireNonNull(fixture, "fixture");
        if (!"PRODUCTION_CANDIDATE".equals(manifest.mode()) || manifest.activationAllowedFlag()) {
            throw new IllegalStateException(REFUSED
                    + "full-season candidate must remain PRODUCTION_CANDIDATE with activationAllowed=false");
        }
        if (!Era2C8Models.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw new IllegalStateException(REFUSED + "unexpected candidate world: " + manifest.worldName());
        }
        if (manifest.schemaVersion() != Era2C8Models.SOURCE_SCHEMA_VERSION) {
            throw refused("candidate schemaVersion must be 2, got " + manifest.schemaVersion());
        }
        if (!Era2C8Models.MANIFEST_VERSION.equals(manifest.manifestVersion())) {
            throw refused("candidate manifestVersion mismatch: " + manifest.manifestVersion());
        }
        if (!Era2C8Models.SOURCE_SEASON_ID.equals(manifest.seasonId())) {
            throw refused("candidate source seasonId mismatch: " + manifest.seasonId());
        }

        Map<String, Object> chapterRaw = FullSeasonJson.reqObject(sourceRaw, "chapter", "$.c8Source");
        List<C8Goal> parsedGoals = validateSourceChapterRaw(chapterRaw);
        validateCandidateSiteRegistry(manifest);
        validateSourceRelevantSites(FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.c8Source"));
        validateSourcePolicyRefs(FullSeasonJson.reqObject(sourceRaw, "policyRefs", "$.c8Source"));
        validateFixtureAgainstCanonical(fixture);
        if (productionMode
                && !io.wasteland.progression.season.SeasonPluginGate.isProductionPlayerIdentity(fixture.terminalNpcUuid())) {
            throw refused("production C8 fixture forbids QA/synthetic terminal NPC UUID");
        }

        String sourceCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceRaw));
        String sourceSignature = FullSeasonJson.sha256Hex(sourceCanonical);
        String compilerSignature = FullSeasonCompiler.chapterSignature(manifest, candidateChapter);
        if (!sourceSignature.equals(compilerSignature)) {
            throw refused("C8 canonical source signature differs from FullSeasonCompiler chapter 8 signature");
        }

        Map<String, C8Site> sites = new TreeMap<>();
        sites.put(Era2C8Models.TERMINAL_SITE_ID, new C8Site(
                Era2C8Models.TERMINAL_SITE_ID, Era2C8Models.TERMINAL_DISPLAY, fixture.worldName(),
                fixture.terminalX(), fixture.terminalY(), fixture.terminalZ()));
        C8Checkpoint firstCp = fixture.routeCheckpoints().get(0);
        sites.put(Era2C8Models.ROUTE_SITE_ID, new C8Site(
                Era2C8Models.ROUTE_SITE_ID, Era2C8Models.ROUTE_DISPLAY, fixture.worldName(),
                firstCp.x(), firstCp.y(), firstCp.z()));
        sites.put(Era2C8Models.GENERATOR_SITE_ID, new C8Site(
                Era2C8Models.GENERATOR_SITE_ID, Era2C8Models.GENERATOR_DISPLAY, fixture.worldName(),
                fixture.generatorX(), fixture.generatorY(), fixture.generatorZ()));

        String sourceChapterCanonicalJson = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapterRaw));
        Map<String, Object> sourceReward = toRewardMap(chapterRaw.get("rewardDefinition"));
        String sourceManifestSig;
        try {
            sourceManifestSig = manifest.manifestSignature();
        } catch (RuntimeException ex) {
            throw new IllegalStateException(REFUSED + "candidate manifest signature unavailable", ex);
        }
        Era2C8Content content = new Era2C8Content(
                Era2C8Models.FORMAT_VERSION,
                ledgerSeasonId,
                manifest.seasonId(),
                Era2C8Models.LEDGER_SCHEMA_VERSION,
                Era2C8Models.SOURCE_SCHEMA_VERSION,
                manifest.manifestVersion(),
                sourceManifestSig,
                sourceSignature,
                productionMode ? Era2C8Models.MODE_PRODUCTION_CANONICAL : Era2C8Models.MODE_TEST_ONLY_SYNTHETIC,
                fixture.worldName(),
                fixture.terminalNpcId(),
                fixture.terminalNpcUuid(),
                fixture.terminalNpcRole(),
                Era2C8Models.STAGE_IDS,
                sites,
                parsedGoals,
                fixture.routeCheckpoints(),
                fixture.voyageBounds(),
                sourceChapterCanonicalJson,
                sourceCanonical,
                sourceReward);
        validateContent(content);

        String canonicalJson = FullSeasonJson.canonicalize(toRoot(content));
        byte[] bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > io.wasteland.progression.season.SeasonModels.MAX_CHAPTER_CONTENT_BYTES) {
            throw new IllegalStateException(REFUSED + "C8 frozen content exceeds ledger byte limit: " + bytes.length);
        }
        List<GoalSpec> specs = content.goals().stream().map(C8Goal::toGoalSpec).toList();
        FrozenChapterRules rules = FrozenChapterRules.freezeWithContent(
                ledgerSeasonId,
                Era2C8Models.LEDGER_SCHEMA_VERSION,
                Era2C8Models.CHAPTER_ID,
                Era2C8Models.ERA,
                List.of(7),
                specs,
                ACTIVE_FROZEN_SHARED_POOL,
                manifest.manifestVersion(),
                Era2C8Models.FORMAT_VERSION,
                bytes);
        Era2C8Content decoded = decodeFrozenRules(rules);
        String signature = rules.contentBindingOpt().orElseThrow().contentHash();
        return new CompiledC8(rules, decoded, signature, sourceSignature, canonicalJson);
    }

    private static void validateFixtureAgainstCanonical(Era2C8SiteFixture fixture) {
        if (!Era2C8Models.REQUIRED_WORLD.equals(fixture.worldName()) || !fixture.rootConfirmed()) {
            throw refused("C8 fixture must be an explicit Root-confirmed wasteland fixture");
        }
        if (Double.compare(fixture.terminalX(), Era2C8Models.TERMINAL_X) != 0
                || Double.compare(fixture.terminalY(), Era2C8Models.TERMINAL_Y) != 0
                || Double.compare(fixture.terminalZ(), Era2C8Models.TERMINAL_Z) != 0) {
            throw refused("C8 fixture terminal coordinates must equal the frozen P1/C4 signal terminal 36.5/72/36.5");
        }
        if (!Era2C8Models.ROUTE_CHECKPOINTS.equals(fixture.routeCheckpoints())) {
            throw refused("C8 fixture route checkpoints must exactly equal the frozen P1 five-checkpoint route");
        }
        if (!Era2C8Models.ROUTE_VOYAGE_BOUNDS.equals(fixture.voyageBounds())) {
            throw refused("C8 fixture voyage bounds must exactly equal 88..168 / 28..132 / 55..72");
        }
        if (fixture.generatorX() != Era2C8Models.GENERATOR_X
                || fixture.generatorY() != Era2C8Models.GENERATOR_Y
                || fixture.generatorZ() != Era2C8Models.GENERATOR_Z) {
            throw refused("C8 fixture generator slot must equal the frozen P1 slot 39/72/36");
        }
    }

    private static void validateSourceSignatureInputAgainstManifest(
            Map<String, Object> sourceRaw, FullSeasonManifest manifest, ChapterView candidateChapter) {
        rejectUnknownKeys(sourceRaw, SOURCE_SIGNATURE_ROOT_KEYS, "$.c8Source");
        for (String key : SOURCE_SIGNATURE_ROOT_KEYS) {
            if (!sourceRaw.containsKey(key)) throw refused("missing source signature field: " + key);
        }
        if (!Era2C8Models.SOURCE_SIGNATURE_FORMAT.equals(
                FullSeasonJson.reqString(sourceRaw, "format", "$.c8Source"))) {
            throw refused("C8 source format must be " + Era2C8Models.SOURCE_SIGNATURE_FORMAT);
        }
        if (!manifest.seasonId().equals(FullSeasonJson.reqString(sourceRaw, "seasonId", "$.c8Source"))
                || !Era2C8Models.SOURCE_SEASON_ID.equals(manifest.seasonId())) {
            throw refused("C8 source seasonId mismatch");
        }
        if (FullSeasonJson.reqInt(sourceRaw, "schemaVersion", "$.c8Source") != manifest.schemaVersion()
                || manifest.schemaVersion() != Era2C8Models.SOURCE_SCHEMA_VERSION) {
            throw refused("C8 source schemaVersion mismatch");
        }
        if (!manifest.manifestVersion().equals(FullSeasonJson.reqString(sourceRaw, "manifestVersion", "$.c8Source"))
                || !Era2C8Models.MANIFEST_VERSION.equals(manifest.manifestVersion())) {
            throw refused("C8 source manifestVersion mismatch");
        }
        if (!manifest.worldName().equals(FullSeasonJson.reqString(sourceRaw, "worldName", "$.c8Source"))
                || !Era2C8Models.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw refused("C8 source worldName mismatch");
        }
        if (FullSeasonJson.reqInt(sourceRaw, "chapterId", "$.c8Source") != Era2C8Models.CHAPTER_ID) {
            throw refused("C8 source chapterId must be 8");
        }

        Map<String, Object> chapterRaw = FullSeasonJson.reqObject(sourceRaw, "chapter", "$.c8Source");
        validateSourceChapterRaw(chapterRaw);
        validateSourceChapterRaw(candidateChapter.raw());
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapterRaw))
                .equals(FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(candidateChapter.raw())))) {
            throw refused("C8 canonical source chapter differs from full-season candidate chapter 8");
        }

        Map<String, Object> sourceSites = FullSeasonJson.reqObject(sourceRaw, "relevantSites", "$.c8Source");
        if (!sourceSites.keySet().equals(SITE_IDS)) {
            throw refused("C8 source relevantSites must be exactly the three referenced sites");
        }
        for (String refId : SITE_IDS) {
            Map<String, Object> sourceSite = FullSeasonJson.asObject(
                    sourceSites.get(refId), "$.c8Source.relevantSites." + refId);
            SiteEntry entry = manifest.siteRegistry().get(refId);
            if (entry == null) throw refused("candidate site registry missing " + refId);
            String sourceCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceSite));
            String manifestCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(entry.raw()));
            if (!sourceCanonical.equals(manifestCanonical)) {
                throw refused("C8 source relevantSites differs from candidate site registry for " + refId);
            }
        }

        Map<String, Object> sourceCatalog = FullSeasonJson.reqObject(sourceRaw, "typedRewardCatalog", "$.c8Source");
        TreeMap<String, Object> manifestCatalog = new TreeMap<>();
        for (var e : manifest.rewardCatalog().entrySet()) {
            RewardCatalogEntry entry = e.getValue();
            manifestCatalog.put(e.getKey(), entry.raw());
        }
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourceCatalog))
                .equals(FullSeasonJson.canonicalize(manifestCatalog))) {
            throw refused("C8 source typedRewardCatalog differs from candidate reward catalog");
        }

        Map<String, Object> sourcePolicies = FullSeasonJson.reqObject(sourceRaw, "policyRefs", "$.c8Source");
        if (!FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(sourcePolicies))
                .equals(FullSeasonJson.canonicalize(manifest.policyRefs()))) {
            throw refused("C8 source policyRefs differ from candidate policyRefs");
        }
    }

    private static void validateCandidateSiteRegistry(FullSeasonManifest manifest) {
        SiteEntry terminal = manifest.siteRegistry().get(Era2C8Models.TERMINAL_SITE_ID);
        if (terminal == null || terminal.status() != SiteStatus.FIXED_NPC || !terminal.hasCoordinates()
                || !Era2C8Models.REQUIRED_WORLD.equals(terminal.worldName())
                || terminal.x() == null || terminal.y() == null || terminal.z() == null
                || Double.compare(terminal.x(), Era2C8Models.TERMINAL_X) != 0
                || Double.compare(terminal.y(), Era2C8Models.TERMINAL_Y) != 0
                || Double.compare(terminal.z(), Era2C8Models.TERMINAL_Z) != 0
                || terminal.unlockChapterId() == null || terminal.unlockChapterId() != 4
                || !terminal.hideBeforeDiscovery()) {
            throw refused("npc_signal_terminal must remain the fixed C4 signal terminal at wasteland 36.5/72/36.5");
        }
        SiteEntry route = manifest.siteRegistry().get(Era2C8Models.ROUTE_SITE_ID);
        if (route == null || route.status() != SiteStatus.CANDIDATE_NOT_AUTHORIZED
                || !route.hasCoordinates() || !Era2C8Models.REQUIRED_WORLD.equals(route.worldName())
                || route.x() == null || route.y() == null || route.z() == null
                || Double.compare(route.x(), Era2C8Models.ROUTE_X) != 0
                || Double.compare(route.y(), Era2C8Models.ROUTE_Y) != 0
                || Double.compare(route.z(), Era2C8Models.ROUTE_Z) != 0
                || route.unlockChapterId() == null || route.unlockChapterId() != 8
                || !route.hideBeforeDiscovery()) {
            throw refused("p1_boat_route_5cp must remain the hidden CANDIDATE_NOT_AUTHORIZED P1 five-CP route");
        }
        SiteEntry generator = manifest.siteRegistry().get(Era2C8Models.GENERATOR_SITE_ID);
        if (generator == null || generator.status() != SiteStatus.READ_ONLY_LANDMARK
                || !generator.hasCoordinates() || !Era2C8Models.REQUIRED_WORLD.equals(generator.worldName())
                || generator.x() == null || generator.y() == null || generator.z() == null
                || Double.compare(generator.x(), Era2C8Models.GENERATOR_X) != 0
                || Double.compare(generator.y(), Era2C8Models.GENERATOR_Y) != 0
                || Double.compare(generator.z(), Era2C8Models.GENERATOR_Z) != 0
                || generator.unlockChapterId() == null || generator.unlockChapterId() != 8
                || !generator.hideBeforeDiscovery()) {
            throw refused("p1_generator_slot_39_72_36 must remain the hidden READ_ONLY_LANDMARK slot 39/72/36");
        }
    }

    private static List<C8Goal> validateSourceChapterRaw(Map<String, Object> raw) {
        rejectUnknownKeys(raw, SOURCE_CHAPTER_KEYS, "$.c8Content");
        for (String key : SOURCE_CHAPTER_KEYS) {
            if (!raw.containsKey(key)) throw refused("missing source chapter field: " + key);
        }
        if (FullSeasonJson.reqInt(raw, "chapterId", "$.c8Content") != Era2C8Models.CHAPTER_ID) {
            throw refused("source chapterId must be 8");
        }
        if (!Era2C8Models.CHAPTER_CODE.equals(FullSeasonJson.reqString(raw, "chapterCode", "$.c8Content"))) {
            throw refused("source chapterCode mismatch");
        }
        if (FullSeasonJson.reqInt(raw, "era", "$.c8Content") != Era2C8Models.ERA) {
            throw refused("source chapter 8 era must be 1");
        }
        if (!Era2C8Models.CHAPTER_TITLE.equals(FullSeasonJson.reqString(raw, "title", "$.c8Content"))) {
            throw refused("source chapter 8 title mismatch");
        }
        if (!List.of(7).equals(FullSeasonJson.reqIntList(raw, "prerequisites", "$.c8Content"))) {
            throw refused("source chapter 8 prerequisites must be [7]");
        }
        if (!Era2C8Models.STAGE_IDS.equals(FullSeasonJson.reqStringList(raw, "stageIds", "$.c8Content"))) {
            throw refused("source chapter 8 stageIds differ from the authorized four stages");
        }
        List<Object> goalsRaw = FullSeasonJson.reqArray(raw, "goals", "$.c8Content");
        if (goalsRaw.size() != EXPECTED_GOALS.size()) {
            throw refused("source chapter 8 goal count must be " + EXPECTED_GOALS.size()
                    + ", got " + goalsRaw.size());
        }
        List<C8Goal> parsed = new ArrayList<>(goalsRaw.size());
        for (int i = 0; i < goalsRaw.size(); i++) {
            String gp = "$.c8Content.goals[" + i + "]";
            Map<String, Object> go = FullSeasonJson.asObject(goalsRaw.get(i), gp);
            rejectUnknownKeys(go, SOURCE_GOAL_KEYS, gp);
            C8Goal goal = parseGoal(go, gp);
            C8Goal expected = EXPECTED_GOALS.get(i);
            if (!expected.goalId().equals(goal.goalId())) {
                throw refused("goal order/id mismatch at index " + i
                        + ": expected " + expected.goalId() + " got " + goal.goalId());
            }
            if (!expected.equals(goal)) {
                throw refused("source goal differs from the authorized C8 shape: " + expected.goalId());
            }
            parsed.add(goal);
        }
        int mandatoryWeight = 0;
        Set<Integer> mandatoryStages = new java.util.TreeSet<>();
        for (C8Goal g : parsed) {
            if (g.mandatory()) {
                mandatoryWeight += g.weightPct();
                mandatoryStages.add(g.stageIndex());
            }
        }
        if (mandatoryWeight != 100) {
            throw refused("chapter 8 mandatory weights must sum to 100, got " + mandatoryWeight);
        }
        for (int s = 1; s <= Era2C8Models.STAGE_IDS.size(); s++) {
            if (!mandatoryStages.contains(s)) throw refused("chapter 8 stage " + s + " has no mandatory goal");
        }
        Map<String, Object> reward = FullSeasonJson.reqObject(raw, "rewardDefinition", "$.c8Content");
        if (reward.isEmpty()) throw refused("source chapter 8 rewardDefinition archive must not be empty");
        validateSourceP1Binding(FullSeasonJson.reqObject(
                raw, "p1OldSignalStationBinding", "$.c8Content"));
        return List.copyOf(parsed);
    }

    private static C8Goal parseGoal(Map<String, Object> go, String gp) {
        String goalId = FullSeasonJson.reqString(go, "goalId", gp);
        int stageIndex = FullSeasonJson.reqInt(go, "stageIndex", gp);
        boolean mandatory = FullSeasonJson.reqBoolean(go, "mandatory", gp);
        GoalOperation op;
        try {
            op = GoalOperation.valueOf(FullSeasonJson.reqString(go, "operationKind", gp));
        } catch (IllegalArgumentException ex) {
            throw refused("unknown source C8 operation at " + gp);
        }
        int target = FullSeasonJson.reqInt(go, "target", gp);
        int weightPct = FullSeasonJson.reqInt(go, "weightPct", gp);
        return new C8Goal(
                goalId, stageIndex, mandatory, op, target, weightPct,
                FullSeasonJson.optStringList(go, "siteRefs", gp),
                FullSeasonJson.optString(go, "itemMaterial", gp),
                FullSeasonJson.optString(go, "note", gp),
                FullSeasonJson.optStringList(go, "requiredStates", gp),
                FullSeasonJson.optBoolean(go, "noDirectSetState", false, gp),
                FullSeasonJson.optBoolean(go, "noDuplicateItemDebit", false, gp),
                FullSeasonJson.optBoolean(go, "allowBlockShips", false, gp),
                FullSeasonJson.optBoolean(go, "allowBoatSwap", false, gp),
                FullSeasonJson.optBoolean(go, "requireRealWater", false, gp),
                FullSeasonJson.optBoolean(go, "disallowCoordCouponShortcut", false, gp),
                FullSeasonJson.optBoolean(go, "hideBeforeDiscovery", false, gp),
                FullSeasonJson.optString(go, "leaseServiceRef", gp),
                FullSeasonJson.optString(go, "mobTagPdc", gp),
                FullSeasonJson.optBoolean(go, "blockedByDailyStationCd", false, gp),
                FullSeasonJson.optBoolean(go, "stackDailyRewardPool", false, gp),
                FullSeasonJson.optStringList(go, "slimefunComponentsAnyOf", gp),
                FullSeasonJson.optBoolean(go, "allowExistingFacilityVerify", false, gp),
                FullSeasonJson.optBoolean(go, "verifyAllAtomicReadOnly", false, gp),
                FullSeasonJson.optBoolean(go, "requireNativeRestoredAfterSafeDawn", false, gp),
                FullSeasonJson.optBoolean(go, "ifAlreadyRestoredVerifyOnly", false, gp),
                FullSeasonJson.optString(go, "milestoneEffect", gp),
                FullSeasonJson.optString(go, "bonusCondition", gp));
    }

    private static void validateSourceP1Binding(Map<String, Object> b) {
        requireExactKeys(b, BINDING_KEYS, "$.c8Content.p1OldSignalStationBinding");
        expectString(b, "regionId", Era2C8Models.P1_REGION_ID, "$.p1Binding");
        expectString(b, "observedBaselineState", "UNDISCOVERED", "$.p1Binding");
        Map<String, Object> center = FullSeasonJson.reqObject(b, "center", "$.p1Binding");
        requireExactKeys(center, CENTER_KEYS, "$.p1Binding.center");
        expectString(center, "worldName", Era2C8Models.REQUIRED_WORLD, "$.p1Binding.center");
        expectInt(center, "x", Era2C8Models.P1_CENTER_X, "$.p1Binding.center");
        expectInt(center, "y", Era2C8Models.P1_CENTER_Y, "$.p1Binding.center");
        expectInt(center, "z", Era2C8Models.P1_CENTER_Z, "$.p1Binding.center");
        expectInt(b, "discoverRadius", Era2C8Models.P1_DISCOVER_RADIUS, "$.p1Binding");
        expectInt(b, "activeRadius", Era2C8Models.P1_ACTIVE_RADIUS, "$.p1Binding");
        expectInt(b, "safeRadius", Era2C8Models.P1_SAFE_RADIUS, "$.p1Binding");
        Map<String, Object> core = FullSeasonJson.reqObject(b, "protectedCoreChunk", "$.p1Binding");
        requireExactKeys(core, CORE_KEYS, "$.p1Binding.protectedCoreChunk");
        expectInt(core, "cx", Era2C8Models.P1_PROTECTED_CORE_CX, "$.p1Binding.protectedCoreChunk");
        expectInt(core, "cz", Era2C8Models.P1_PROTECTED_CORE_CZ, "$.p1Binding.protectedCoreChunk");
        Map<String, Object> sign = FullSeasonJson.reqObject(b, "readonlySign", "$.p1Binding");
        requireExactKeys(sign, SIGN_KEYS, "$.p1Binding.readonlySign");
        expectInt(sign, "x", Era2C8Models.P1_READONLY_SIGN_X, "$.p1Binding.readonlySign");
        expectInt(sign, "y", Era2C8Models.P1_READONLY_SIGN_Y, "$.p1Binding.readonlySign");
        expectInt(sign, "z", Era2C8Models.P1_READONLY_SIGN_Z, "$.p1Binding.readonlySign");
        Map<String, Object> transitions = FullSeasonJson.reqObject(b, "transitions", "$.p1Binding");
        requireExactKeys(transitions, TRANSITION_KEYS, "$.p1Binding.transitions");
        expectString(transitions, "toInvestigating", "IMMEDIATE", "$.p1Binding.transitions");
        expectString(transitions, "toRepairing", "IMMEDIATE", "$.p1Binding.transitions");
        expectString(transitions, "toRestored", "SAFE_DAWN", "$.p1Binding.transitions");
        expectBool(b, "noDirectSetState", true, "$.p1Binding");
        expectBool(b, "noDuplicateItemDebit", true, "$.p1Binding");
        expectBool(b, "noDuplicateLegacyReward", true, "$.p1Binding");
        expectBool(b, "preserveLegacyDailySupplyPool", true, "$.p1Binding");
        expectBool(b, "stackDailySupplyOnCompletion", false, "$.p1Binding");
        expectBool(b, "hideHiddenLandmarksBeforeDiscovery", true, "$.p1Binding");
        expectString(b, "targetState", "RESTORED", "$.p1Binding");

        Map<String, Object> matrix = FullSeasonJson.reqObject(b, "stateCompatibilityMatrix", "$.p1Binding");
        requireExactKeys(matrix, MATRIX_KEYS, "$.p1Binding.stateCompatibilityMatrix");
        for (String key : MATRIX_KEYS) {
            if (FullSeasonJson.reqString(matrix, key, "$.p1Binding.stateCompatibilityMatrix").isBlank()) {
                throw refused("blank stateCompatibilityMatrix entry: " + key);
            }
        }

        Map<String, Object> req = FullSeasonJson.reqObject(b, "nativeRequirementsReference", "$.p1Binding");
        requireExactKeys(req, NATIVE_REQ_KEYS, "$.p1Binding.nativeRequirementsReference");
        Map<String, Object> inv = FullSeasonJson.reqObject(req, "investigating",
                "$.p1Binding.nativeRequirementsReference");
        requireExactKeys(inv, INVESTIGATING_REQ_KEYS, "$.p1Binding.nativeRequirementsReference.investigating");
        expectInt(inv, "deliverTorch", 32, "$.investigating");
        expectInt(inv, "managedKill", 16, "$.investigating");
        expectInt(inv, "minEra", 0, "$.investigating");
        expectInt(inv, "minScore", 10, "$.investigating");
        Map<String, Object> barrel = FullSeasonJson.reqObject(inv, "eastCargoBarrelVisit", "$.investigating");
        requireExactKeys(barrel, EAST_BARREL_KEYS, "$.investigating.eastCargoBarrelVisit");
        expectBool(barrel, "hideBeforeDiscovery", true, "$.investigating.eastCargoBarrelVisit");
        expectInt(barrel, "r", 12, "$.investigating.eastCargoBarrelVisit");
        expectInt(barrel, "x", 84, "$.investigating.eastCargoBarrelVisit");
        expectInt(barrel, "y", 64, "$.investigating.eastCargoBarrelVisit");
        expectInt(barrel, "z", 39, "$.investigating.eastCargoBarrelVisit");
        Map<String, Object> stationVisit = FullSeasonJson.reqObject(inv, "stationVisit", "$.investigating");
        requireExactKeys(stationVisit, STATION_VISIT_KEYS, "$.investigating.stationVisit");
        expectInt(stationVisit, "r", 8, "$.investigating.stationVisit");
        expectInt(stationVisit, "x", 36, "$.investigating.stationVisit");
        expectInt(stationVisit, "y", 72, "$.investigating.stationVisit");
        expectInt(stationVisit, "z", 36, "$.investigating.stationVisit");
        Map<String, Object> invReward = FullSeasonJson.reqObject(inv, "nativeOnceReward", "$.investigating");
        requireExactKeys(invReward, INVESTIGATING_REWARD_KEYS, "$.investigating.nativeOnceReward");
        expectInt(invReward, "BREAD", 4, "$.investigating.nativeOnceReward");
        expectInt(invReward, "COPPER_INGOT", 8, "$.investigating.nativeOnceReward");
        expectInt(invReward, "EXPERIENCE_BOTTLE", 3, "$.investigating.nativeOnceReward");

        Map<String, Object> rep = FullSeasonJson.reqObject(req, "repairing",
                "$.p1Binding.nativeRequirementsReference");
        requireExactKeys(rep, REPAIRING_REQ_KEYS, "$.p1Binding.nativeRequirementsReference.repairing");
        expectInt(rep, "boatRoute", 1, "$.repairing");
        expectInt(rep, "deliverBasicCircuitBoard", 6, "$.repairing");
        expectInt(rep, "deliverBattery", 4, "$.repairing");
        expectInt(rep, "deliverBread", 32, "$.repairing");
        expectInt(rep, "deliverCopperIngot", 32, "$.repairing");
        expectInt(rep, "minEra", 1, "$.repairing");
        expectInt(rep, "minScore", 20, "$.repairing");
        expectInt(rep, "voyageWaterChunks", 12, "$.repairing");
        if (!Era2C8Models.ALLOWED_GENERATOR_IDS.equals(
                FullSeasonJson.reqStringList(rep, "generatorAt39_72_36", "$.repairing"))) {
            throw refused("P1 repairing generator list must be SOLAR_GENERATOR/COAL_GENERATOR");
        }
        Map<String, Object> repReward = FullSeasonJson.reqObject(rep, "nativeOnceReward", "$.repairing");
        requireExactKeys(repReward, REPAIRING_REWARD_KEYS, "$.repairing.nativeOnceReward");
        expectInt(repReward, "EXPERIENCE_BOTTLE", 8, "$.repairing.nativeOnceReward");
        expectInt(repReward, "GOLDEN_CARROT", 8, "$.repairing.nativeOnceReward");
        if (!"东岸复航纪念旗".equals(
                FullSeasonJson.reqString(repReward, "customBanner", "$.repairing.nativeOnceReward"))) {
            throw refused("P1 repairing nativeOnceReward.customBanner changed");
        }

        Map<String, Object> boat = FullSeasonJson.reqObject(b, "nativeBoatRouteSpec", "$.p1Binding");
        requireExactKeys(boat, BOAT_SPEC_KEYS, "$.p1Binding.nativeBoatRouteSpec");
        expectBool(boat, "allowBlockShips", false, "$.nativeBoatRouteSpec");
        expectBool(boat, "allowBoatSwap", false, "$.nativeBoatRouteSpec");
        expectBool(boat, "hideBeforeDiscovery", true, "$.nativeBoatRouteSpec");
        expectBool(boat, "oncePerPlayer", true, "$.nativeBoatRouteSpec");
        expectBool(boat, "ordered", true, "$.nativeBoatRouteSpec");
        expectBool(boat, "requireRealWater", true, "$.nativeBoatRouteSpec");
        expectBool(boat, "waterReverifyRequired", true, "$.nativeBoatRouteSpec");
        expectInt(boat, "corridorDeviationBlocks", 48, "$.nativeBoatRouteSpec");
        expectInt(boat, "maxJumpBlocks", 48, "$.nativeBoatRouteSpec");
        expectInt(boat, "minIntervalMs", 2000, "$.nativeBoatRouteSpec");
        expectInt(boat, "timeoutSeconds", 600, "$.nativeBoatRouteSpec");
        List<Object> cpsRaw = FullSeasonJson.reqArray(boat, "checkpoints", "$.nativeBoatRouteSpec");
        if (cpsRaw.size() != Era2C8Models.ROUTE_CHECKPOINTS.size()) {
            throw refused("P1 nativeBoatRouteSpec checkpoint count changed");
        }
        for (int i = 0; i < cpsRaw.size(); i++) {
            Map<String, Object> cp = FullSeasonJson.asObject(cpsRaw.get(i),
                    "$.nativeBoatRouteSpec.checkpoints[" + i + "]");
            requireExactKeys(cp, CHECKPOINT_KEYS, "$.nativeBoatRouteSpec.checkpoints[" + i + "]");
            C8Checkpoint e = Era2C8Models.ROUTE_CHECKPOINTS.get(i);
            expectInt(cp, "index", e.index(), "$.nativeBoatRouteSpec.checkpoints[" + i + "]");
            expectInt(cp, "x", e.x(), "$.nativeBoatRouteSpec.checkpoints[" + i + "]");
            expectInt(cp, "y", e.y(), "$.nativeBoatRouteSpec.checkpoints[" + i + "]");
            expectInt(cp, "z", e.z(), "$.nativeBoatRouteSpec.checkpoints[" + i + "]");
            expectInt(cp, "r", e.r(), "$.nativeBoatRouteSpec.checkpoints[" + i + "]");
        }
        Map<String, Object> vb = FullSeasonJson.reqObject(boat, "voyageBounds", "$.nativeBoatRouteSpec");
        requireExactKeys(vb, VOYAGE_BOUNDS_KEYS, "$.nativeBoatRouteSpec.voyageBounds");
        C8VoyageBounds evb = Era2C8Models.ROUTE_VOYAGE_BOUNDS;
        expectInt(vb, "minX", evb.minX(), "$.nativeBoatRouteSpec.voyageBounds");
        expectInt(vb, "maxX", evb.maxX(), "$.nativeBoatRouteSpec.voyageBounds");
        expectInt(vb, "minZ", evb.minZ(), "$.nativeBoatRouteSpec.voyageBounds");
        expectInt(vb, "maxZ", evb.maxZ(), "$.nativeBoatRouteSpec.voyageBounds");
        expectInt(vb, "minY", evb.minY(), "$.nativeBoatRouteSpec.voyageBounds");
        expectInt(vb, "maxY", evb.maxY(), "$.nativeBoatRouteSpec.voyageBounds");

        if (FullSeasonJson.reqString(b, "completionSourceBlocker", "$.p1Binding").isBlank()) {
            throw refused("P1 completionSourceBlocker must remain recorded");
        }
        expectString(b, "newSeasonMilestone", Era2C8Models.MILESTONE_FIRST_SUPPLY_ROUTE_COMPLETE, "$.p1Binding");
        expectBool(b, "unlocksPublicRouteNode", true, "$.p1Binding");
    }

    private static void validateSourceRelevantSites(Map<String, Object> sitesRaw) {
        if (!sitesRaw.keySet().equals(SITE_IDS)) {
            throw refused("source relevantSites must be exactly the three referenced sites");
        }
        Map<String, Object> terminal = FullSeasonJson.asObject(sitesRaw.get(Era2C8Models.TERMINAL_SITE_ID),
                "$.source.relevantSites." + Era2C8Models.TERMINAL_SITE_ID);
        requireExactKeys(terminal, SOURCE_SITE_TERMINAL_KEYS,
                "$.source.relevantSites." + Era2C8Models.TERMINAL_SITE_ID);
        requireSiteValues(terminal, Era2C8Models.TERMINAL_DISPLAY, "FIXED_NPC", 4,
                Era2C8Models.TERMINAL_X, Era2C8Models.TERMINAL_Y, Era2C8Models.TERMINAL_Z,
                "$.source.relevantSites." + Era2C8Models.TERMINAL_SITE_ID);
        expectString(terminal, "siteDisclosureGate", "REQUIRE_PUBLIC_OR_C4_UNLOCKED",
                "$.source.relevantSites." + Era2C8Models.TERMINAL_SITE_ID);

        Map<String, Object> route = FullSeasonJson.asObject(sitesRaw.get(Era2C8Models.ROUTE_SITE_ID),
                "$.source.relevantSites." + Era2C8Models.ROUTE_SITE_ID);
        requireExactKeys(route, SOURCE_SITE_BASE_KEYS,
                "$.source.relevantSites." + Era2C8Models.ROUTE_SITE_ID);
        requireSiteValues(route, Era2C8Models.ROUTE_DISPLAY, "CANDIDATE_NOT_AUTHORIZED", 8,
                Era2C8Models.ROUTE_X, Era2C8Models.ROUTE_Y, Era2C8Models.ROUTE_Z,
                "$.source.relevantSites." + Era2C8Models.ROUTE_SITE_ID);

        Map<String, Object> generator = FullSeasonJson.asObject(sitesRaw.get(Era2C8Models.GENERATOR_SITE_ID),
                "$.source.relevantSites." + Era2C8Models.GENERATOR_SITE_ID);
        requireExactKeys(generator, SOURCE_SITE_BASE_KEYS,
                "$.source.relevantSites." + Era2C8Models.GENERATOR_SITE_ID);
        requireSiteValues(generator, Era2C8Models.GENERATOR_DISPLAY, "READ_ONLY_LANDMARK", 8,
                Era2C8Models.GENERATOR_X, Era2C8Models.GENERATOR_Y, Era2C8Models.GENERATOR_Z,
                "$.source.relevantSites." + Era2C8Models.GENERATOR_SITE_ID);
    }

    private static void requireSiteValues(Map<String, Object> site, String expectedDisplay, String expectedStatus,
                                          int expectedUnlock, double x, double y, double z, String path) {
        expectString(site, "displayName", expectedDisplay, path);
        expectString(site, "status", expectedStatus, path);
        expectBool(site, "hideBeforeDiscovery", true, path);
        expectInt(site, "unlockChapterId", expectedUnlock, path);
        expectString(site, "worldName", Era2C8Models.REQUIRED_WORLD, path);
        if (FullSeasonJson.reqString(site, "provenance", path).isBlank()) {
            throw refused("blank source site provenance at " + path);
        }
        Double sx = FullSeasonJson.optNullableDouble(site, "x", path);
        Double sy = FullSeasonJson.optNullableDouble(site, "y", path);
        Double sz = FullSeasonJson.optNullableDouble(site, "z", path);
        if (sx == null || sy == null || sz == null
                || Double.compare(sx, x) != 0 || Double.compare(sy, y) != 0 || Double.compare(sz, z) != 0) {
            throw refused("source site coordinates changed at " + path);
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

    private static void validateContent(Era2C8Content c) {
        if (!Era2C8Models.FORMAT_VERSION.equals(c.formatVersion())) throw refused("formatVersion mismatch");
        if (!Era2C8Models.MODE_TEST_ONLY_SYNTHETIC.equals(c.mode())
                && !Era2C8Models.MODE_PRODUCTION_CANONICAL.equals(c.mode())) {
            throw refused("mode must be TEST_ONLY_SYNTHETIC or PRODUCTION_CANONICAL");
        }
        if (!Era2C8Models.REQUIRED_WORLD.equals(c.worldName())) {
            throw refused("world must be " + Era2C8Models.REQUIRED_WORLD);
        }
        if (c.seasonId() == null || !c.seasonId().matches("[A-Za-z0-9_-]{1,64}")) throw refused("invalid seasonId");
        if (!Era2C8Models.SOURCE_SEASON_ID.equals(c.sourceSeasonId())) throw refused("sourceSeasonId mismatch");
        if (c.schemaVersion() != Era2C8Models.LEDGER_SCHEMA_VERSION) throw refused("schemaVersion must be 1");
        if (c.sourceSchemaVersion() != Era2C8Models.SOURCE_SCHEMA_VERSION) throw refused("sourceSchemaVersion must be 2");
        if (!Era2C8Models.MANIFEST_VERSION.equals(c.manifestVersion())) throw refused("manifestVersion mismatch");
        if (c.sourceManifestSignature() == null || !c.sourceManifestSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceManifestSignature");
        }
        if (c.sourceCanonicalSignature() == null || !c.sourceCanonicalSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceCanonicalSignature");
        }
        if (c.terminalNpcId() == null || !c.terminalNpcId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw refused("invalid frozen terminalNpcId");
        }
        if (c.terminalNpcUuid() == null) throw refused("missing frozen terminalNpcUuid");
        if (!Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL.equals(c.terminalNpcRole())) {
            throw refused("invalid frozen terminalNpcRole");
        }
        if (!Era2C8Models.STAGE_IDS.equals(c.stageIds())) {
            throw refused("frozen stageIds differ from the authorized four stages");
        }
        if (!c.sites().keySet().equals(SITE_IDS)) {
            throw refused("frozen sites must be exactly the three explicit fixture sites");
        }
        for (var e : c.sites().entrySet()) {
            C8Site s = e.getValue();
            if (s == null || !e.getKey().equals(s.refId()) || !c.worldName().equals(s.worldName())
                    || !finite(s.x(), s.y(), s.z())) {
                throw refused("frozen synthetic site invalid: " + e.getKey());
            }
            String expectedDisplay;
            double ex, ey, ez;
            switch (e.getKey()) {
                case Era2C8Models.TERMINAL_SITE_ID -> {
                    expectedDisplay = Era2C8Models.TERMINAL_DISPLAY;
                    ex = Era2C8Models.TERMINAL_X; ey = Era2C8Models.TERMINAL_Y; ez = Era2C8Models.TERMINAL_Z;
                }
                case Era2C8Models.ROUTE_SITE_ID -> {
                    expectedDisplay = Era2C8Models.ROUTE_DISPLAY;
                    ex = Era2C8Models.ROUTE_X; ey = Era2C8Models.ROUTE_Y; ez = Era2C8Models.ROUTE_Z;
                }
                case Era2C8Models.GENERATOR_SITE_ID -> {
                    expectedDisplay = Era2C8Models.GENERATOR_DISPLAY;
                    ex = Era2C8Models.GENERATOR_X; ey = Era2C8Models.GENERATOR_Y; ez = Era2C8Models.GENERATOR_Z;
                }
                default -> throw refused("unexpected frozen site ref: " + e.getKey());
            }
            if (!expectedDisplay.equals(s.displayName()) || containsDisallowedLabelMarker(s.displayName())
                    || Double.compare(s.x(), ex) != 0 || Double.compare(s.y(), ey) != 0
                    || Double.compare(s.z(), ez) != 0) {
                throw refused("frozen site label/coordinate invalid: " + e.getKey());
            }
        }
        if (c.goals().size() != EXPECTED_GOALS.size()) throw refused("frozen goal count mismatch");
        int mandatoryWeight = 0;
        for (int i = 0; i < EXPECTED_GOALS.size(); i++) {
            C8Goal expected = EXPECTED_GOALS.get(i);
            C8Goal actual = c.goals().get(i);
            if (!expected.equals(actual)) {
                throw refused("frozen goal differs from the authorized C8 shape at " + expected.goalId());
            }
            if (actual.mandatory()) mandatoryWeight += actual.weightPct();
        }
        if (mandatoryWeight != 100) throw refused("frozen mandatory weight sum must be 100");
        if (!Era2C8Models.ROUTE_CHECKPOINTS.equals(c.routeCheckpoints())) {
            throw refused("frozen route checkpoints differ from the authorized five CPs");
        }
        if (!Era2C8Models.ROUTE_VOYAGE_BOUNDS.equals(c.voyageBounds())) {
            throw refused("frozen voyage bounds differ from the authorized bounded box");
        }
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
        List<C8Goal> sourceGoals;
        try {
            sourceRoot = FullSeasonJson.parseObject(c.sourceChapterCanonicalJson(), "frozen-c8-source");
            sourceGoals = validateSourceChapterRaw(sourceRoot);
        } catch (RuntimeException ex) {
            throw refused("frozen source chapter archive is invalid: " + ex.getMessage());
        }
        String sourceCanonical = FullSeasonJson.canonicalize(sourceRoot);
        if (!sourceCanonical.equals(c.sourceChapterCanonicalJson())) {
            throw refused("frozen source chapter archive is not canonical");
        }
        if (!sourceGoals.equals(c.goals())) {
            throw refused("frozen source chapter goals disagree with frozen C8 goals");
        }
        Map<String, Object> archiveReward = FullSeasonJson.reqObject(
                sourceRoot, "rewardDefinition", "frozen-c8-source");
        if (!FullSeasonJson.canonicalize(archiveReward)
                .equals(FullSeasonJson.canonicalize(c.sourceRewardDefinition()))) {
            throw refused("frozen sourceRewardDefinition disagrees with source chapter archive");
        }
        try {
            Map<String, Object> sigRoot = FullSeasonJson.parseObject(
                    c.sourceSignatureInputCanonicalJson(), "frozen-c8-signature-source");
            rejectUnknownKeys(sigRoot, SOURCE_SIGNATURE_ROOT_KEYS, "frozen-c8-signature-source");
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
            if (!Era2C8Models.SOURCE_SIGNATURE_FORMAT.equals(
                    FullSeasonJson.reqString(sigRoot, "format", "frozen-c8-signature-source"))) {
                throw refused("frozen signature source format mismatch");
            }
            if (!Era2C8Models.SOURCE_SEASON_ID.equals(
                    FullSeasonJson.reqString(sigRoot, "seasonId", "frozen-c8-signature-source"))
                    || FullSeasonJson.reqInt(sigRoot, "schemaVersion", "frozen-c8-signature-source")
                    != Era2C8Models.SOURCE_SCHEMA_VERSION
                    || !Era2C8Models.MANIFEST_VERSION.equals(
                    FullSeasonJson.reqString(sigRoot, "manifestVersion", "frozen-c8-signature-source"))
                    || !Era2C8Models.REQUIRED_WORLD.equals(
                    FullSeasonJson.reqString(sigRoot, "worldName", "frozen-c8-signature-source"))
                    || FullSeasonJson.reqInt(sigRoot, "chapterId", "frozen-c8-signature-source")
                    != Era2C8Models.CHAPTER_ID) {
                throw refused("frozen signature source identity mismatch");
            }
            Map<String, Object> sigChapter = FullSeasonJson.reqObject(
                    sigRoot, "chapter", "frozen-c8-signature-source");
            String sigChapterCanonical = FullSeasonJson.canonicalize(sigChapter);
            if (!sigChapterCanonical.equals(c.sourceChapterCanonicalJson())) {
                throw refused("frozen signature source chapter differs from frozen source chapter archive");
            }
            validateSourceRelevantSites(FullSeasonJson.reqObject(
                    sigRoot, "relevantSites", "frozen-c8-signature-source"));
            validateSourcePolicyRefs(FullSeasonJson.reqObject(
                    sigRoot, "policyRefs", "frozen-c8-signature-source"));
            FullSeasonJson.reqObject(sigRoot, "typedRewardCatalog", "frozen-c8-signature-source");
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

    /** Strictly decodes and cross-verifies C8 frozen content from a ledger's existing content binding. */
    public static Era2C8Content decodeFrozenRules(FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        if (rules.chapterId() != Era2C8Models.CHAPTER_ID || rules.era() != Era2C8Models.ERA
                || !List.of(7).equals(rules.prerequisites())) {
            throw refused("frozen rules are not chapter 8 / era 1 / prerequisite [7]");
        }
        ChapterContentBinding binding = rules.contentBindingOpt()
                .orElseThrow(() -> refused("chapter 8 has no frozen content binding"));
        if (!Era2C8Models.FORMAT_VERSION.equals(binding.contentFormat())) {
            throw refused("unsupported chapter 8 content format: " + binding.contentFormat());
        }
        ChapterContentBinding verified = ChapterContentBinding.decodeAndVerify(
                rules.rulesHash(), binding.manifestVersion(), binding.contentFormat(),
                binding.canonicalPayloadBase64(), binding.contentHash(), binding.combinedBindingHash());
        String json = verified.canonicalPayloadUtf8();
        Map<String, Object> root = FullSeasonJson.parseObject(json, "frozen-c8-chapter");
        Era2C8Content content = fromRoot(root);
        validateContent(content);
        if (!content.seasonId().equals(rules.seasonId())
                || !content.manifestVersion().equals(verified.manifestVersion())
                || content.schemaVersion() != rules.schemaVersion()) {
            throw refused("frozen content season/schema/manifestVersion mismatch with core rules");
        }
        List<GoalSpec> specs = content.goals().stream().map(C8Goal::toGoalSpec).toList();
        if (!specs.equals(rules.goals())) throw refused("frozen content goals mismatch with core rules");
        if (!rules.sharedPool().equals(ACTIVE_FROZEN_SHARED_POOL)) {
            throw refused("C8 slice must keep the unreviewed reward pool inactive (empty core sharedPool)");
        }
        FrozenChapterRules canonicalCore = FrozenChapterRules.freeze(
                rules.seasonId(), rules.schemaVersion(), Era2C8Models.CHAPTER_ID, Era2C8Models.ERA,
                List.of(7), specs, ACTIVE_FROZEN_SHARED_POOL);
        if (!canonicalCore.rulesHash().equals(rules.rulesHash())) {
            throw refused("core rulesHash is not the canonical C8 hash");
        }
        String canonicalRoundTrip = FullSeasonJson.canonicalize(toRoot(content));
        if (!canonicalRoundTrip.equals(json)) throw refused("C8 frozen content is not canonical JSON");
        return content;
    }

    /** Convenience decoder from an open ledger; never reads external mutable JSON. */
    public static Era2C8Content decodeFromLedger(SeasonLedger ledger) {
        Objects.requireNonNull(ledger, "ledger");
        FrozenChapterRules rules = ledger.frozenRules(Era2C8Models.CHAPTER_ID)
                .orElseThrow(() -> refused("chapter 8 is not tracked/frozen in this ledger"));
        return decodeFrozenRules(rules);
    }

    private static Map<String, Object> toRoot(Era2C8Content c) {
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
        root.put("terminalNpcId", c.terminalNpcId());
        root.put("terminalNpcUuid", c.terminalNpcUuid().toString());
        root.put("terminalNpcRole", c.terminalNpcRole());
        root.put("stageIds", new ArrayList<Object>(c.stageIds()));
        root.put("sourceChapterCanonicalJson", c.sourceChapterCanonicalJson());
        root.put("sourceSignatureInputCanonicalJson", c.sourceSignatureInputCanonicalJson());

        LinkedHashMap<String, Object> sites = new LinkedHashMap<>();
        for (C8Site s : new TreeMap<>(c.sites()).values()) {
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

        List<Object> cps = new ArrayList<>();
        for (C8Checkpoint cp : c.routeCheckpoints()) {
            LinkedHashMap<String, Object> cm = new LinkedHashMap<>();
            cm.put("index", num(cp.index()));
            cm.put("x", num(cp.x()));
            cm.put("y", num(cp.y()));
            cm.put("z", num(cp.z()));
            cm.put("r", num(cp.r()));
            cps.add(cm);
        }
        root.put("routeCheckpoints", cps);
        LinkedHashMap<String, Object> vb = new LinkedHashMap<>();
        C8VoyageBounds b = c.voyageBounds();
        vb.put("minX", num(b.minX()));
        vb.put("maxX", num(b.maxX()));
        vb.put("minZ", num(b.minZ()));
        vb.put("maxZ", num(b.maxZ()));
        vb.put("minY", num(b.minY()));
        vb.put("maxY", num(b.maxY()));
        root.put("voyageBounds", vb);

        List<Object> goals = new ArrayList<>();
        for (C8Goal g : c.goals()) {
            LinkedHashMap<String, Object> gm = new LinkedHashMap<>();
            gm.put("goalId", g.goalId());
            gm.put("stageIndex", num(g.stageIndex()));
            gm.put("mandatory", g.mandatory());
            gm.put("operationKind", g.operationKind().name());
            gm.put("target", num(g.target()));
            gm.put("weightPct", num(g.weightPct()));
            gm.put("siteRefs", new ArrayList<Object>(g.siteRefs()));
            gm.put("itemMaterial", g.itemMaterial());
            gm.put("note", g.note());
            gm.put("requiredStates", new ArrayList<Object>(g.requiredStates()));
            gm.put("noDirectSetState", g.noDirectSetState());
            gm.put("noDuplicateItemDebit", g.noDuplicateItemDebit());
            gm.put("allowBlockShips", g.allowBlockShips());
            gm.put("allowBoatSwap", g.allowBoatSwap());
            gm.put("requireRealWater", g.requireRealWater());
            gm.put("disallowCoordCouponShortcut", g.disallowCoordCouponShortcut());
            gm.put("hideBeforeDiscovery", g.hideBeforeDiscovery());
            gm.put("leaseServiceRef", g.leaseServiceRef());
            gm.put("mobTagPdc", g.mobTagPdc());
            gm.put("blockedByDailyStationCd", g.blockedByDailyStationCd());
            gm.put("stackDailyRewardPool", g.stackDailyRewardPool());
            gm.put("slimefunComponentsAnyOf", new ArrayList<Object>(g.slimefunComponentsAnyOf()));
            gm.put("allowExistingFacilityVerify", g.allowExistingFacilityVerify());
            gm.put("verifyAllAtomicReadOnly", g.verifyAllAtomicReadOnly());
            gm.put("requireNativeRestoredAfterSafeDawn", g.requireNativeRestoredAfterSafeDawn());
            gm.put("ifAlreadyRestoredVerifyOnly", g.ifAlreadyRestoredVerifyOnly());
            gm.put("milestoneEffect", g.milestoneEffect());
            gm.put("bonusCondition", g.bonusCondition());
            goals.add(gm);
        }
        root.put("goals", goals);
        root.put("sourceRewardDefinition", FullSeasonJson.deepCopy(c.sourceRewardDefinition()));
        return root;
    }

    @SuppressWarnings("unchecked")
    private static Era2C8Content fromRoot(Map<String, Object> root) {
        requireExactKeys(root, ROOT_KEYS, "frozen C8 root");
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
        String terminalNpcId = FullSeasonJson.reqString(root, "terminalNpcId", "$");
        UUID terminalNpcUuid;
        try {
            terminalNpcUuid = UUID.fromString(FullSeasonJson.reqString(root, "terminalNpcUuid", "$"));
        } catch (IllegalArgumentException ex) {
            throw refused("invalid frozen terminalNpcUuid");
        }
        String terminalNpcRole = FullSeasonJson.reqString(root, "terminalNpcRole", "$");
        List<String> stageIds = FullSeasonJson.reqStringList(root, "stageIds", "$");
        String sourceChapterCanonicalJson = FullSeasonJson.reqString(root, "sourceChapterCanonicalJson", "$");
        String sourceSignatureInputCanonicalJson = FullSeasonJson.reqString(
                root, "sourceSignatureInputCanonicalJson", "$");

        Map<String, Object> sitesRaw = FullSeasonJson.reqObject(root, "sites", "$");
        Map<String, C8Site> sites = new TreeMap<>();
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
            sites.put(e.getKey(), new C8Site(e.getKey(), displayName, sw, sx, sy, sz));
        }

        List<Object> cpsRaw = FullSeasonJson.reqArray(root, "routeCheckpoints", "$");
        List<C8Checkpoint> checkpoints = new ArrayList<>(cpsRaw.size());
        for (int i = 0; i < cpsRaw.size(); i++) {
            String cpPath = "$.routeCheckpoints[" + i + "]";
            Map<String, Object> co = FullSeasonJson.asObject(cpsRaw.get(i), cpPath);
            requireExactKeys(co, CHECKPOINT_KEYS, cpPath);
            checkpoints.add(new C8Checkpoint(
                    FullSeasonJson.reqInt(co, "index", cpPath),
                    FullSeasonJson.reqInt(co, "x", cpPath),
                    FullSeasonJson.reqInt(co, "y", cpPath),
                    FullSeasonJson.reqInt(co, "z", cpPath),
                    FullSeasonJson.reqInt(co, "r", cpPath)));
        }
        Map<String, Object> vbRaw = FullSeasonJson.reqObject(root, "voyageBounds", "$");
        requireExactKeys(vbRaw, VOYAGE_BOUNDS_KEYS, "$.voyageBounds");
        C8VoyageBounds voyageBounds = new C8VoyageBounds(
                FullSeasonJson.reqInt(vbRaw, "minX", "$.voyageBounds"),
                FullSeasonJson.reqInt(vbRaw, "maxX", "$.voyageBounds"),
                FullSeasonJson.reqInt(vbRaw, "minZ", "$.voyageBounds"),
                FullSeasonJson.reqInt(vbRaw, "maxZ", "$.voyageBounds"),
                FullSeasonJson.reqInt(vbRaw, "minY", "$.voyageBounds"),
                FullSeasonJson.reqInt(vbRaw, "maxY", "$.voyageBounds"));

        List<Object> goalsRaw = FullSeasonJson.reqArray(root, "goals", "$");
        List<C8Goal> goals = new ArrayList<>(goalsRaw.size());
        for (int i = 0; i < goalsRaw.size(); i++) {
            String gp = "$.goals[" + i + "]";
            Map<String, Object> go = FullSeasonJson.asObject(goalsRaw.get(i), gp);
            requireExactKeys(go, GOAL_KEYS, gp);
            GoalOperation op;
            try {
                op = GoalOperation.valueOf(FullSeasonJson.reqString(go, "operationKind", gp));
            } catch (IllegalArgumentException ex) {
                throw refused("unknown frozen C8 operation at " + gp);
            }
            goals.add(new C8Goal(
                    FullSeasonJson.reqString(go, "goalId", gp),
                    FullSeasonJson.reqInt(go, "stageIndex", gp),
                    FullSeasonJson.reqBoolean(go, "mandatory", gp),
                    op,
                    FullSeasonJson.reqInt(go, "target", gp),
                    FullSeasonJson.reqInt(go, "weightPct", gp),
                    FullSeasonJson.reqStringList(go, "siteRefs", gp),
                    FullSeasonJson.optNullableString(go, "itemMaterial", gp),
                    FullSeasonJson.optNullableString(go, "note", gp),
                    FullSeasonJson.reqStringList(go, "requiredStates", gp),
                    FullSeasonJson.reqBoolean(go, "noDirectSetState", gp),
                    FullSeasonJson.reqBoolean(go, "noDuplicateItemDebit", gp),
                    FullSeasonJson.reqBoolean(go, "allowBlockShips", gp),
                    FullSeasonJson.reqBoolean(go, "allowBoatSwap", gp),
                    FullSeasonJson.reqBoolean(go, "requireRealWater", gp),
                    FullSeasonJson.reqBoolean(go, "disallowCoordCouponShortcut", gp),
                    FullSeasonJson.reqBoolean(go, "hideBeforeDiscovery", gp),
                    FullSeasonJson.optNullableString(go, "leaseServiceRef", gp),
                    FullSeasonJson.optNullableString(go, "mobTagPdc", gp),
                    FullSeasonJson.reqBoolean(go, "blockedByDailyStationCd", gp),
                    FullSeasonJson.reqBoolean(go, "stackDailyRewardPool", gp),
                    FullSeasonJson.reqStringList(go, "slimefunComponentsAnyOf", gp),
                    FullSeasonJson.reqBoolean(go, "allowExistingFacilityVerify", gp),
                    FullSeasonJson.reqBoolean(go, "verifyAllAtomicReadOnly", gp),
                    FullSeasonJson.reqBoolean(go, "requireNativeRestoredAfterSafeDawn", gp),
                    FullSeasonJson.reqBoolean(go, "ifAlreadyRestoredVerifyOnly", gp),
                    FullSeasonJson.optNullableString(go, "milestoneEffect", gp),
                    FullSeasonJson.optNullableString(go, "bonusCondition", gp)));
        }
        Map<String, Object> sourceReward = FullSeasonJson.reqObject(root, "sourceRewardDefinition", "$");
        return new Era2C8Content(formatVersion, seasonId, sourceSeasonId, schemaVersion, sourceSchemaVersion,
                manifestVersion, sourceManifestSignature, sourceCanonicalSignature, mode, worldName,
                terminalNpcId, terminalNpcUuid, terminalNpcRole, stageIds, sites, goals, checkpoints,
                voyageBounds, sourceChapterCanonicalJson, sourceSignatureInputCanonicalJson,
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
