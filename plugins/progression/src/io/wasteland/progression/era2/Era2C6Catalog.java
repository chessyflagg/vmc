package io.wasteland.progression.era2;

import io.wasteland.progression.era2.Era2C6Models.C6Goal;
import io.wasteland.progression.era2.Era2C6Models.C6Restrictions;
import io.wasteland.progression.era2.Era2C6Models.C6Site;
import io.wasteland.progression.era2.Era2C6Models.CompiledC6;
import io.wasteland.progression.era2.Era2C6Models.Era2C6Content;
import io.wasteland.progression.era2.Era2C6Models.GoalOperation;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels.ChapterView;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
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
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * Reviewable compiler/freezer/decoder for the isolated Era II C6 chapter ("点亮营地").
 *
 * <p>Source policy:
 * <ul>
 *   <li>{@code C6-CONTENT.json} is the authoritative real chapter 6 object and must canonical-match chapter 6
 *       of {@code reference/full-season-candidate.json}; any source change fails closed.</li>
 *   <li>All four stages, thirteen goals, targets, weights (mandatory sum 100), items, native machine fields,
 *       site refs and every restriction are pinned to the reviewed chapter shape.</li>
 *   <li>Coordinates for the three referenced sites come ONLY from an explicit {@link Era2C6SiteFixture}.
 *       Candidate TBD / unauthorized entries are validated as unresolved and never copied as real points.</li>
 *   <li>Frozen content is bound into the existing {@link SeasonLedger} with the existing
 *       {@link ChapterContentBinding}. No second ledger and no C1-C5 format/hash rewrite occurs.</li>
 *   <li>The candidate reward definition is retained only as read-only {@code sourceRewardDefinition}; the
 *       active frozen shared pool is EMPTY and no active root {@code rewardDefinition} is serialized.</li>
 * </ul>
 */
public final class Era2C6Catalog {
    private Era2C6Catalog() {}

    private static final String REFUSED = "ERA2_C6_REFUSED: ";

    private static final Set<String> ROOT_KEYS = Set.of(
            "formatVersion", "seasonId", "sourceSeasonId", "schemaVersion", "sourceSchemaVersion",
            "manifestVersion", "sourceManifestSignature", "mode", "worldName", "engineerNpcId",
            "stageIds", "sites", "goals", "sourceChapterCanonicalJson", "sourceRewardDefinition");
    private static final Set<String> SITE_KEYS = Set.of("displayName", "worldName", "x", "y", "z", "synthetic");
    private static final Set<String> GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "slimefunMachineId", "slimefunComponents",
            "facilityComponents", "siteRefs", "milestoneEffect", "eventSource", "restrictions");
    private static final Set<String> RESTRICTION_KEYS = Set.of(
            "disallowCoordCouponShortcut", "siteDisclosureGate", "hideBeforeDiscovery",
            "allowExistingFacilityVerify", "verifyAllAtomicReadOnly", "noGuessedPersonalOwner",
            "requirePlayerDamage", "excludeAutomatedDeath", "excludeDefenseEventMobs");
    private static final Set<String> SOURCE_CHAPTER_KEYS = Set.of(
            "chapterId", "chapterCode", "era", "title", "prerequisites", "stageIds", "goals", "rewardDefinition");
    private static final Set<String> SOURCE_GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "slimefunMachineId", "slimefunComponents",
            "facilityComponents", "siteRefs", "milestoneEffect", "eventSource",
            "disallowCoordCouponShortcut", "siteDisclosureGate", "hideBeforeDiscovery",
            "allowExistingFacilityVerify", "verifyAllAtomicReadOnly", "noGuessedPersonalOwner",
            "requirePlayerDamage", "excludeAutomatedDeath", "excludeDefenseEventMobs");
    private static final Set<String> SITE_IDS = Set.of(
            Era2C6Models.ENGINEER_SITE_ID,
            Era2C6Models.HUB_SITE_ID,
            Era2C6Models.SIGNAL_TERMINAL_SITE_ID);

    private static final C6Restrictions HUB_TERMINAL_GUARD = new C6Restrictions(
            true, Era2C6Models.DISCLOSURE_GATE_PUBLIC_OR_C4, true, false, false, false, false, false, false);
    private static final C6Restrictions POWER_HUB_VERIFY_GUARD = new C6Restrictions(
            false, null, false, true, true, false, false, false, false);
    private static final C6Restrictions TEAM_ORDER_GUARD = new C6Restrictions(
            false, null, false, false, false, true, false, false, false);
    private static final C6Restrictions PERIMETER_COMBAT_GUARD = new C6Restrictions(
            false, null, false, false, false, false, true, true, true);
    private static final C6Restrictions OPTIONAL_LAMP_GUARD = new C6Restrictions(
            false, null, false, false, true, false, false, false, false);

    /** Every frozen goal is pinned here in source order; field changes are rejected, never silently corrected. */
    private static final List<C6Goal> EXPECTED_GOALS = List.of(
            new C6Goal(Era2C6Models.GOAL_NPC_BRIEF, 1, true, GoalOperation.NPC_INTERACT,
                    1, 5, null, null, null, List.of(), Map.of(),
                    List.of(Era2C6Models.ENGINEER_SITE_ID), null, null, C6Restrictions.NONE),
            new C6Goal(Era2C6Models.GOAL_VISIT_HUB_TERMINAL, 1, true, GoalOperation.FIELD_NODE_VISIT,
                    1, 5, null, null, null, List.of(), Map.of(),
                    List.of(Era2C6Models.SIGNAL_TERMINAL_SITE_ID), null, null, HUB_TERMINAL_GUARD),
            new C6Goal(Era2C6Models.GOAL_DELIVER_COPPER_INGOT, 2, true, GoalOperation.DELIVER,
                    32, 6, "c6_grid_parts", "COPPER_INGOT", null, List.of(), Map.of(),
                    List.of(), null, null, C6Restrictions.NONE),
            new C6Goal(Era2C6Models.GOAL_DELIVER_REDSTONE, 2, true, GoalOperation.DELIVER,
                    32, 6, "c6_grid_parts", "REDSTONE", null, List.of(), Map.of(),
                    List.of(), null, null, C6Restrictions.NONE),
            new C6Goal(Era2C6Models.GOAL_DELIVER_GOLD_INGOT, 2, true, GoalOperation.DELIVER,
                    12, 8, "c6_grid_parts", "GOLD_INGOT", null, List.of(), Map.of(),
                    List.of(), null, null, C6Restrictions.NONE),
            new C6Goal(Era2C6Models.GOAL_DELIVER_LANTERN, 2, true, GoalOperation.DELIVER,
                    16, 5, "c6_lighting", "LANTERN", null, List.of(), Map.of(),
                    List.of(), null, null, C6Restrictions.NONE),
            new C6Goal(Era2C6Models.GOAL_DELIVER_GLASS, 2, true, GoalOperation.DELIVER,
                    24, 5, "c6_lighting", "GLASS", null, List.of(), Map.of(),
                    List.of(), null, null, C6Restrictions.NONE),
            new C6Goal(Era2C6Models.GOAL_VERIFY_POWER_HUB, 3, true, GoalOperation.FACILITY_VERIFY,
                    1, 15, null, null, null,
                    List.of(Era2C6Models.MACHINE_COAL_GENERATOR, Era2C6Models.MACHINE_ENERGY_REGULATOR),
                    Map.of(), List.of(Era2C6Models.HUB_SITE_ID), null, null, POWER_HUB_VERIFY_GUARD),
            new C6Goal(Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER, 3, true, GoalOperation.TEAM_PRODUCTION_ORDER,
                    6, 15, null, null, Era2C6Models.MACHINE_COAL_GENERATOR, List.of(), Map.of(),
                    List.of(), null, Era2C6Models.EVENT_SOURCE, TEAM_ORDER_GUARD),
            new C6Goal(Era2C6Models.GOAL_PLACE_CAMP_LIGHTS, 3, true, GoalOperation.PLACE_IN_REGISTERED_ZONE,
                    8, 10, null, "LANTERN", null, List.of(), Map.of(),
                    List.of(Era2C6Models.HUB_SITE_ID), null, null, C6Restrictions.NONE),
            new C6Goal(Era2C6Models.GOAL_PATROL_LIT_PERIMETER, 4, true, GoalOperation.VALID_COMBAT_KILL,
                    12, 10, null, null, null, List.of(), Map.of(),
                    List.of(), null, null, PERIMETER_COMBAT_GUARD),
            new C6Goal(Era2C6Models.GOAL_ENGINEER_SIGNOFF, 4, true, GoalOperation.NPC_INTERACT,
                    1, 10, null, null, null, List.of(), Map.of(),
                    List.of(Era2C6Models.ENGINEER_SITE_ID), Era2C6Models.MILESTONE_POWER_HUB_COMPLETE,
                    null, C6Restrictions.NONE),
            new C6Goal(Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK, 3, false, GoalOperation.FACILITY_VERIFY,
                    1, 0, null, null, null, List.of(),
                    Map.of(Era2C6Models.MACHINE_REDSTONE_LAMP, 2),
                    List.of(Era2C6Models.HUB_SITE_ID), null, null, OPTIONAL_LAMP_GUARD)
    );

    /** Candidate reward definition is retained for review only; no active C6 pool is frozen in this slice. */
    public static final Map<String, Integer> ACTIVE_FROZEN_SHARED_POOL = Map.of();

    /** Primary compile entry: real C6 chapter file + full-season candidate + ledger season + explicit QA fixture. */
    public static CompiledC6 compile(Path c6ContentJson, Path fullSeasonJson, String ledgerSeasonId,
                                     Era2C6SiteFixture fixture) {
        Objects.requireNonNull(c6ContentJson, "c6ContentJson");
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        Objects.requireNonNull(fixture, "fixture");
        if (ledgerSeasonId == null || !ledgerSeasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException(REFUSED + "invalid ledger seasonId");
        }
        Map<String, Object> c6Raw = FullSeasonJson.readObjectFile(c6ContentJson);
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        ChapterView candidateChapter = findChapter6(manifest);
        validateSourceChapterRaw(c6Raw);
        validateSourceChapterRaw(candidateChapter.raw());
        String c6Canonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(c6Raw));
        String candidateCanonical = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(candidateChapter.raw()));
        if (!c6Canonical.equals(candidateCanonical)) {
            throw refused("C6-CONTENT.json canonical chapter differs from full-season candidate chapter 6");
        }
        return compileInternal(c6Raw, manifest, ledgerSeasonId, fixture, false);
    }

    /** Convenience: freezes using the candidate's own seasonId. */
    public static CompiledC6 compile(Path c6ContentJson, Path fullSeasonJson, Era2C6SiteFixture fixture) {
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        return compile(c6ContentJson, fullSeasonJson, manifest.seasonId(), fixture);
    }

    /** Convenience for callers holding only the normalized full-season candidate; chapter 6 is extracted strictly. */
    public static CompiledC6 compileFromFullSeason(Path fullSeasonJson, String ledgerSeasonId,
                                                   Era2C6SiteFixture fixture) {
        return compileFromFullSeasonInternal(fullSeasonJson, ledgerSeasonId, fixture, false);
    }

    /** P3-109 production canonical compile: same canonical source checks, fresh mode (no TEST_ONLY label). */
    public static CompiledC6 compileProductionFromFullSeason(Path fullSeasonJson, String ledgerSeasonId,
                                                             Era2C6SiteFixture fixture) {
        return compileFromFullSeasonInternal(fullSeasonJson, ledgerSeasonId, fixture, true);
    }

    private static CompiledC6 compileFromFullSeasonInternal(Path fullSeasonJson, String ledgerSeasonId,
                                                            Era2C6SiteFixture fixture, boolean productionMode) {
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        Objects.requireNonNull(fixture, "fixture");
        if (ledgerSeasonId == null || !ledgerSeasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException(REFUSED + "invalid ledger seasonId");
        }
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        Map<String, Object> raw = FullSeasonJson.asObject(
                FullSeasonJson.deepCopy(findChapter6(manifest).raw()), "$.chapters[5]");
        return compileInternal(raw, manifest, ledgerSeasonId, fixture, productionMode);
    }

    /** Convenience: freezes from the candidate's own chapter 6 using the candidate's own seasonId. */
    public static CompiledC6 compileFromFullSeason(Path fullSeasonJson, Era2C6SiteFixture fixture) {
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        return compileFromFullSeason(fullSeasonJson, manifest.seasonId(), fixture);
    }

    private static ChapterView findChapter6(FullSeasonManifest manifest) {
        return manifest.chapters().stream()
                .filter(c -> c.chapterId() == Era2C6Models.CHAPTER_ID)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(REFUSED + "full-season candidate has no chapter 6"));
    }

    private static CompiledC6 compileInternal(Map<String, Object> c6Raw, FullSeasonManifest manifest,
                                              String ledgerSeasonId, Era2C6SiteFixture fixture,
                                              boolean productionMode) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(fixture, "fixture");
        if (!"PRODUCTION_CANDIDATE".equals(manifest.mode()) || manifest.activationAllowedFlag()) {
            throw new IllegalStateException(REFUSED
                    + "full-season candidate must remain PRODUCTION_CANDIDATE with activationAllowed=false");
        }
        if (!Era2C6Models.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw new IllegalStateException(REFUSED + "unexpected candidate world: " + manifest.worldName());
        }
        if (manifest.schemaVersion() != Era2C6Models.SOURCE_SCHEMA_VERSION) {
            throw refused("candidate schemaVersion must be 2, got " + manifest.schemaVersion());
        }
        if (!Era2C6Models.MANIFEST_VERSION.equals(manifest.manifestVersion())) {
            throw refused("candidate manifestVersion mismatch: " + manifest.manifestVersion());
        }
        if (!Era2C6Models.SOURCE_SEASON_ID.equals(manifest.seasonId())) {
            throw refused("candidate source seasonId mismatch: " + manifest.seasonId());
        }

        List<C6Goal> parsedGoals = validateSourceChapterRaw(c6Raw);
        validateCandidateSiteRegistry(manifest);

        Map<String, C6Site> sites = new TreeMap<>();
        sites.put(Era2C6Models.ENGINEER_SITE_ID, new C6Site(
                Era2C6Models.ENGINEER_SITE_ID, Era2C6Models.ENGINEER_DISPLAY, fixture.worldName(),
                fixture.engineerX(), fixture.engineerY(), fixture.engineerZ()));
        sites.put(Era2C6Models.HUB_SITE_ID, new C6Site(
                Era2C6Models.HUB_SITE_ID, Era2C6Models.HUB_DISPLAY, fixture.worldName(),
                fixture.hubX(), fixture.hubY(), fixture.hubZ()));
        sites.put(Era2C6Models.SIGNAL_TERMINAL_SITE_ID, new C6Site(
                Era2C6Models.SIGNAL_TERMINAL_SITE_ID, Era2C6Models.SIGNAL_TERMINAL_DISPLAY, fixture.worldName(),
                fixture.terminalX(), fixture.terminalY(), fixture.terminalZ()));

        String sourceChapterCanonicalJson = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(c6Raw));
        Map<String, Object> sourceReward = toRewardMap(c6Raw.get("rewardDefinition"));
        String sourceManifestSig;
        try {
            sourceManifestSig = manifest.manifestSignature();
        } catch (RuntimeException ex) {
            throw new IllegalStateException(REFUSED + "candidate manifest signature unavailable", ex);
        }
        Era2C6Content content = new Era2C6Content(
                Era2C6Models.FORMAT_VERSION,
                ledgerSeasonId,
                manifest.seasonId(),
                Era2C6Models.LEDGER_SCHEMA_VERSION,
                Era2C6Models.SOURCE_SCHEMA_VERSION,
                manifest.manifestVersion(),
                sourceManifestSig,
                productionMode ? Era2C6Models.MODE_PRODUCTION_CANONICAL : Era2C6Models.MODE_TEST_ONLY_SYNTHETIC,
                fixture.worldName(),
                fixture.engineerNpcId(),
                Era2C6Models.STAGE_IDS,
                sites,
                parsedGoals,
                sourceChapterCanonicalJson,
                sourceReward);
        validateContent(content);

        String canonicalJson = FullSeasonJson.canonicalize(toRoot(content));
        byte[] bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > io.wasteland.progression.season.SeasonModels.MAX_CHAPTER_CONTENT_BYTES) {
            throw new IllegalStateException(REFUSED + "C6 frozen content exceeds ledger byte limit: " + bytes.length);
        }
        List<GoalSpec> specs = content.goals().stream().map(C6Goal::toGoalSpec).toList();
        FrozenChapterRules rules = FrozenChapterRules.freezeWithContent(
                ledgerSeasonId,
                Era2C6Models.LEDGER_SCHEMA_VERSION,
                Era2C6Models.CHAPTER_ID,
                Era2C6Models.ERA,
                List.of(5),
                specs,
                ACTIVE_FROZEN_SHARED_POOL,
                manifest.manifestVersion(),
                Era2C6Models.FORMAT_VERSION,
                bytes);
        // Round-trip verification: only content that strictly decodes from the frozen rules is returned.
        Era2C6Content decoded = decodeFrozenRules(rules);
        String signature = rules.contentBindingOpt().orElseThrow().contentHash();
        return new CompiledC6(rules, decoded, signature, canonicalJson);
    }

    private static void validateCandidateSiteRegistry(FullSeasonManifest manifest) {
        SiteEntry eng = manifest.siteRegistry().get(Era2C6Models.ENGINEER_SITE_ID);
        if (eng == null || eng.status() != SiteStatus.TBD_FIELD_SURVEY || eng.isInventedCoordinateSet()) {
            throw refused("TBD_FIELD_SURVEY_ENGINEER_NPC must remain an unlocated TBD site in the candidate; "
                    + "coordinates come only from Root's explicit QA fixture");
        }
        SiteEntry hub = manifest.siteRegistry().get(Era2C6Models.HUB_SITE_ID);
        if (hub == null || hub.status() != SiteStatus.CANDIDATE_NOT_AUTHORIZED) {
            throw refused("candidate_w1_west_hub must remain CANDIDATE_NOT_AUTHORIZED in the candidate; "
                    + "coordinates come only from Root's explicit QA fixture");
        }
        SiteEntry terminal = manifest.siteRegistry().get(Era2C6Models.SIGNAL_TERMINAL_SITE_ID);
        if (terminal == null || terminal.status() != SiteStatus.FIXED_NPC || !terminal.hasCoordinates()
                || !Era2C6Models.REQUIRED_WORLD.equals(terminal.worldName())
                || terminal.unlockChapterId() == null || terminal.unlockChapterId() != 4) {
            throw refused("npc_signal_terminal must remain the already-opened C4 FIXED_NPC signal terminal; "
                    + "C6 coordinates come only from Root's explicit QA fixture");
        }
    }

    private static List<C6Goal> validateSourceChapterRaw(Map<String, Object> raw) {
        rejectUnknownKeys(raw, SOURCE_CHAPTER_KEYS, "$.c6Content");
        for (String key : SOURCE_CHAPTER_KEYS) {
            if (!raw.containsKey(key)) throw refused("missing source chapter field: " + key);
        }
        if (FullSeasonJson.reqInt(raw, "chapterId", "$.c6Content") != Era2C6Models.CHAPTER_ID) {
            throw refused("source chapterId must be 6");
        }
        if (!Era2C6Models.CHAPTER_CODE.equals(FullSeasonJson.reqString(raw, "chapterCode", "$.c6Content"))) {
            throw refused("source chapterCode mismatch");
        }
        if (FullSeasonJson.reqInt(raw, "era", "$.c6Content") != Era2C6Models.ERA) {
            throw refused("source chapter 6 era must be 1");
        }
        if (!Era2C6Models.CHAPTER_TITLE.equals(FullSeasonJson.reqString(raw, "title", "$.c6Content"))) {
            throw refused("source chapter 6 title mismatch");
        }
        if (!List.of(5).equals(FullSeasonJson.reqIntList(raw, "prerequisites", "$.c6Content"))) {
            throw refused("source chapter 6 prerequisites must be [5]");
        }
        if (!Era2C6Models.STAGE_IDS.equals(FullSeasonJson.reqStringList(raw, "stageIds", "$.c6Content"))) {
            throw refused("source chapter 6 stageIds differ from the authorized four stages");
        }
        List<Object> goalsRaw = FullSeasonJson.reqArray(raw, "goals", "$.c6Content");
        if (goalsRaw.size() != EXPECTED_GOALS.size()) {
            throw refused("source chapter 6 goal count must be " + EXPECTED_GOALS.size()
                    + ", got " + goalsRaw.size());
        }
        List<C6Goal> parsed = new ArrayList<>(goalsRaw.size());
        for (int i = 0; i < goalsRaw.size(); i++) {
            String gp = "$.c6Content.goals[" + i + "]";
            Map<String, Object> go = FullSeasonJson.asObject(goalsRaw.get(i), gp);
            rejectUnknownKeys(go, SOURCE_GOAL_KEYS, gp);
            C6Goal goal = parseSourceGoal(go, gp);
            C6Goal expected = EXPECTED_GOALS.get(i);
            if (!expected.goalId().equals(goal.goalId())) {
                throw refused("goal order/id mismatch at index " + i
                        + ": expected " + expected.goalId() + " got " + goal.goalId());
            }
            if (!expected.equals(goal)) {
                throw refused("source goal differs from the authorized C6 shape: " + expected.goalId());
            }
            parsed.add(goal);
        }
        int mandatoryWeight = 0;
        Set<Integer> mandatoryStages = new java.util.TreeSet<>();
        for (C6Goal g : parsed) {
            if (g.mandatory()) {
                mandatoryWeight += g.weightPct();
                mandatoryStages.add(g.stageIndex());
            }
        }
        if (mandatoryWeight != 100) {
            throw refused("chapter 6 mandatory weights must sum to 100, got " + mandatoryWeight);
        }
        for (int s = 1; s <= Era2C6Models.STAGE_IDS.size(); s++) {
            if (!mandatoryStages.contains(s)) throw refused("chapter 6 stage " + s + " has no mandatory goal");
        }
        Map<String, Object> reward = FullSeasonJson.reqObject(raw, "rewardDefinition", "$.c6Content");
        if (reward.isEmpty()) throw refused("source chapter 6 rewardDefinition archive must not be empty");
        return List.copyOf(parsed);
    }

    private static C6Goal parseSourceGoal(Map<String, Object> go, String gp) {
        String goalId = FullSeasonJson.reqString(go, "goalId", gp);
        int stageIndex = FullSeasonJson.reqInt(go, "stageIndex", gp);
        boolean mandatory = FullSeasonJson.reqBoolean(go, "mandatory", gp);
        GoalOperation op;
        try {
            op = GoalOperation.valueOf(FullSeasonJson.reqString(go, "operationKind", gp));
        } catch (IllegalArgumentException ex) {
            throw refused("unknown source C6 operation at " + gp);
        }
        int target = FullSeasonJson.reqInt(go, "target", gp);
        int weightPct = FullSeasonJson.reqInt(go, "weightPct", gp);
        String parent = FullSeasonJson.optString(go, "parentDisplayGroup", gp);
        String item = FullSeasonJson.optString(go, "itemMaterial", gp);
        String machine = FullSeasonJson.optString(go, "slimefunMachineId", gp);
        List<String> components = FullSeasonJson.optStringList(go, "slimefunComponents", gp);
        Map<String, Integer> facilityComponents = FullSeasonJson.optIntMap(go, "facilityComponents", gp);
        List<String> siteRefs = FullSeasonJson.optStringList(go, "siteRefs", gp);
        String milestone = FullSeasonJson.optString(go, "milestoneEffect", gp);
        String eventSource = FullSeasonJson.optString(go, "eventSource", gp);
        C6Restrictions restrictions = new C6Restrictions(
                FullSeasonJson.optBoolean(go, "disallowCoordCouponShortcut", false, gp),
                FullSeasonJson.optString(go, "siteDisclosureGate", gp),
                FullSeasonJson.optBoolean(go, "hideBeforeDiscovery", false, gp),
                FullSeasonJson.optBoolean(go, "allowExistingFacilityVerify", false, gp),
                FullSeasonJson.optBoolean(go, "verifyAllAtomicReadOnly", false, gp),
                FullSeasonJson.optBoolean(go, "noGuessedPersonalOwner", false, gp),
                FullSeasonJson.optBoolean(go, "requirePlayerDamage", false, gp),
                FullSeasonJson.optBoolean(go, "excludeAutomatedDeath", false, gp),
                FullSeasonJson.optBoolean(go, "excludeDefenseEventMobs", false, gp));
        return new C6Goal(goalId, stageIndex, mandatory, op, target, weightPct, parent, item, machine,
                components, facilityComponents, siteRefs, milestone, eventSource, restrictions);
    }

    private static void validateContent(Era2C6Content c) {
        if (!Era2C6Models.FORMAT_VERSION.equals(c.formatVersion())) throw refused("formatVersion mismatch");
        if (!Era2C6Models.MODE_TEST_ONLY_SYNTHETIC.equals(c.mode())
                && !Era2C6Models.MODE_PRODUCTION_CANONICAL.equals(c.mode())) {
            throw refused("mode must be TEST_ONLY_SYNTHETIC or PRODUCTION_CANONICAL");
        }
        if (!Era2C6Models.REQUIRED_WORLD.equals(c.worldName())) {
            throw refused("world must be " + Era2C6Models.REQUIRED_WORLD);
        }
        if (c.seasonId() == null || !c.seasonId().matches("[A-Za-z0-9_-]{1,64}")) throw refused("invalid seasonId");
        if (!Era2C6Models.SOURCE_SEASON_ID.equals(c.sourceSeasonId())) {
            throw refused("sourceSeasonId mismatch");
        }
        if (c.schemaVersion() != Era2C6Models.LEDGER_SCHEMA_VERSION) throw refused("schemaVersion must be 1");
        if (c.sourceSchemaVersion() != Era2C6Models.SOURCE_SCHEMA_VERSION) {
            throw refused("sourceSchemaVersion must be 2");
        }
        if (!Era2C6Models.MANIFEST_VERSION.equals(c.manifestVersion())) throw refused("manifestVersion mismatch");
        if (c.sourceManifestSignature() == null || !c.sourceManifestSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceManifestSignature");
        }
        if (c.engineerNpcId() == null || !c.engineerNpcId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw refused("invalid frozen engineerNpcId");
        }
        if (!Era2C6Models.STAGE_IDS.equals(c.stageIds())) {
            throw refused("frozen stageIds differ from the authorized four stages");
        }
        if (!c.sites().keySet().equals(SITE_IDS)) {
            throw refused("frozen sites must be exactly the three explicit fixture sites");
        }
        for (var e : c.sites().entrySet()) {
            C6Site s = e.getValue();
            if (s == null || !e.getKey().equals(s.refId()) || !c.worldName().equals(s.worldName())
                    || !finite(s.x(), s.y(), s.z())) {
                throw refused("frozen synthetic site invalid: " + e.getKey());
            }
            String expectedDisplay = switch (e.getKey()) {
                case Era2C6Models.ENGINEER_SITE_ID -> Era2C6Models.ENGINEER_DISPLAY;
                case Era2C6Models.HUB_SITE_ID -> Era2C6Models.HUB_DISPLAY;
                case Era2C6Models.SIGNAL_TERMINAL_SITE_ID -> Era2C6Models.SIGNAL_TERMINAL_DISPLAY;
                default -> throw refused("unexpected frozen site ref: " + e.getKey());
            };
            if (!expectedDisplay.equals(s.displayName()) || containsDisallowedLabelMarker(s.displayName())) {
                throw refused("frozen site display name invalid: " + e.getKey());
            }
        }
        if (c.goals().size() != EXPECTED_GOALS.size()) throw refused("frozen goal count mismatch");
        int mandatoryWeight = 0;
        for (int i = 0; i < EXPECTED_GOALS.size(); i++) {
            C6Goal expected = EXPECTED_GOALS.get(i);
            C6Goal actual = c.goals().get(i);
            if (!expected.equals(actual)) {
                throw refused("frozen goal differs from the authorized C6 shape at " + expected.goalId());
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
        Map<String, Object> sourceRoot;
        List<C6Goal> sourceGoals;
        try {
            sourceRoot = FullSeasonJson.parseObject(c.sourceChapterCanonicalJson(), "frozen-c6-source");
            sourceGoals = validateSourceChapterRaw(sourceRoot);
        } catch (RuntimeException ex) {
            throw refused("frozen source chapter archive is invalid: " + ex.getMessage());
        }
        String sourceCanonical = FullSeasonJson.canonicalize(sourceRoot);
        if (!sourceCanonical.equals(c.sourceChapterCanonicalJson())) {
            throw refused("frozen source chapter archive is not canonical");
        }
        if (!sourceGoals.equals(c.goals())) {
            throw refused("frozen source chapter goals disagree with frozen C6 goals");
        }
        Map<String, Object> archiveReward = FullSeasonJson.reqObject(
                sourceRoot, "rewardDefinition", "frozen-c6-source");
        if (!FullSeasonJson.canonicalize(archiveReward)
                .equals(FullSeasonJson.canonicalize(c.sourceRewardDefinition()))) {
            throw refused("frozen sourceRewardDefinition disagrees with source chapter archive");
        }
    }

    private static boolean containsDisallowedLabelMarker(String label) {
        String upper = label == null ? "" : label.toUpperCase(java.util.Locale.ROOT);
        return upper.contains("TBD") || upper.contains("CANDIDATE") || upper.contains("TEST_ONLY")
                || upper.contains("TEST ONLY");
    }

    private static boolean finite(double... values) {
        for (double v : values) if (!Double.isFinite(v) || Math.abs(v) > 30_000_000.0) return false;
        return true;
    }

    /** Strictly decodes and cross-verifies C6 frozen content from a ledger's existing content binding. */
    public static Era2C6Content decodeFrozenRules(FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        if (rules.chapterId() != Era2C6Models.CHAPTER_ID || rules.era() != Era2C6Models.ERA
                || !List.of(5).equals(rules.prerequisites())) {
            throw refused("frozen rules are not chapter 6 / era 1 / prerequisite [5]");
        }
        ChapterContentBinding binding = rules.contentBindingOpt()
                .orElseThrow(() -> refused("chapter 6 has no frozen content binding"));
        if (!Era2C6Models.FORMAT_VERSION.equals(binding.contentFormat())) {
            throw refused("unsupported chapter 6 content format: " + binding.contentFormat());
        }
        ChapterContentBinding verified = ChapterContentBinding.decodeAndVerify(
                rules.rulesHash(), binding.manifestVersion(), binding.contentFormat(),
                binding.canonicalPayloadBase64(), binding.contentHash(), binding.combinedBindingHash());
        String json = verified.canonicalPayloadUtf8();
        Map<String, Object> root = FullSeasonJson.parseObject(json, "frozen-c6-chapter");
        Era2C6Content content = fromRoot(root);
        validateContent(content);
        if (!content.seasonId().equals(rules.seasonId())
                || !content.manifestVersion().equals(verified.manifestVersion())
                || content.schemaVersion() != rules.schemaVersion()) {
            throw refused("frozen content season/schema/manifestVersion mismatch with core rules");
        }
        List<GoalSpec> specs = content.goals().stream().map(C6Goal::toGoalSpec).toList();
        if (!specs.equals(rules.goals())) throw refused("frozen content goals mismatch with core rules");
        if (!rules.sharedPool().equals(ACTIVE_FROZEN_SHARED_POOL)) {
            throw refused("C6 slice must keep the unreviewed reward pool inactive (empty core sharedPool)");
        }
        FrozenChapterRules canonicalCore = FrozenChapterRules.freeze(
                rules.seasonId(), rules.schemaVersion(), Era2C6Models.CHAPTER_ID, Era2C6Models.ERA,
                List.of(5), specs, ACTIVE_FROZEN_SHARED_POOL);
        if (!canonicalCore.rulesHash().equals(rules.rulesHash())) {
            throw refused("core rulesHash is not the canonical C6 hash");
        }
        String canonicalRoundTrip = FullSeasonJson.canonicalize(toRoot(content));
        if (!canonicalRoundTrip.equals(json)) throw refused("C6 frozen content is not canonical JSON");
        return content;
    }

    /** Convenience decoder from an open ledger; never reads external mutable JSON. */
    public static Era2C6Content decodeFromLedger(SeasonLedger ledger) {
        Objects.requireNonNull(ledger, "ledger");
        FrozenChapterRules rules = ledger.frozenRules(Era2C6Models.CHAPTER_ID)
                .orElseThrow(() -> refused("chapter 6 is not tracked/frozen in this ledger"));
        return decodeFrozenRules(rules);
    }

    private static Map<String, Object> toRoot(Era2C6Content c) {
        LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("formatVersion", c.formatVersion());
        root.put("seasonId", c.seasonId());
        root.put("sourceSeasonId", c.sourceSeasonId());
        root.put("schemaVersion", num(c.schemaVersion()));
        root.put("sourceSchemaVersion", num(c.sourceSchemaVersion()));
        root.put("manifestVersion", c.manifestVersion());
        root.put("sourceManifestSignature", c.sourceManifestSignature());
        root.put("mode", c.mode());
        root.put("worldName", c.worldName());
        root.put("engineerNpcId", c.engineerNpcId());
        root.put("stageIds", new ArrayList<Object>(c.stageIds()));
        root.put("sourceChapterCanonicalJson", c.sourceChapterCanonicalJson());

        LinkedHashMap<String, Object> sites = new LinkedHashMap<>();
        for (C6Site s : new TreeMap<>(c.sites()).values()) {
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
        for (C6Goal g : c.goals()) {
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
            LinkedHashMap<String, Object> facilities = new LinkedHashMap<>();
            for (var e : new TreeMap<>(g.facilityComponents()).entrySet()) {
                facilities.put(e.getKey(), num(e.getValue()));
            }
            gm.put("facilityComponents", facilities);
            gm.put("siteRefs", new ArrayList<Object>(g.siteRefs()));
            gm.put("milestoneEffect", g.milestoneEffect());
            gm.put("eventSource", g.eventSource());
            LinkedHashMap<String, Object> rm = new LinkedHashMap<>();
            C6Restrictions r = g.restrictions();
            rm.put("disallowCoordCouponShortcut", r.disallowCoordCouponShortcut());
            rm.put("siteDisclosureGate", r.siteDisclosureGate());
            rm.put("hideBeforeDiscovery", r.hideBeforeDiscovery());
            rm.put("allowExistingFacilityVerify", r.allowExistingFacilityVerify());
            rm.put("verifyAllAtomicReadOnly", r.verifyAllAtomicReadOnly());
            rm.put("noGuessedPersonalOwner", r.noGuessedPersonalOwner());
            rm.put("requirePlayerDamage", r.requirePlayerDamage());
            rm.put("excludeAutomatedDeath", r.excludeAutomatedDeath());
            rm.put("excludeDefenseEventMobs", r.excludeDefenseEventMobs());
            gm.put("restrictions", rm);
            goals.add(gm);
        }
        root.put("goals", goals);
        root.put("sourceRewardDefinition", FullSeasonJson.deepCopy(c.sourceRewardDefinition()));
        return root;
    }

    @SuppressWarnings("unchecked")
    private static Era2C6Content fromRoot(Map<String, Object> root) {
        requireExactKeys(root, ROOT_KEYS, "frozen C6 root");
        String formatVersion = FullSeasonJson.reqString(root, "formatVersion", "$");
        String seasonId = FullSeasonJson.reqString(root, "seasonId", "$");
        String sourceSeasonId = FullSeasonJson.reqString(root, "sourceSeasonId", "$");
        int schemaVersion = FullSeasonJson.reqInt(root, "schemaVersion", "$");
        int sourceSchemaVersion = FullSeasonJson.reqInt(root, "sourceSchemaVersion", "$");
        String manifestVersion = FullSeasonJson.reqString(root, "manifestVersion", "$");
        String sourceManifestSignature = FullSeasonJson.reqString(root, "sourceManifestSignature", "$");
        String mode = FullSeasonJson.reqString(root, "mode", "$");
        String worldName = FullSeasonJson.reqString(root, "worldName", "$");
        String engineerNpcId = FullSeasonJson.reqString(root, "engineerNpcId", "$");
        List<String> stageIds = FullSeasonJson.reqStringList(root, "stageIds", "$");
        String sourceChapterCanonicalJson = FullSeasonJson.reqString(root, "sourceChapterCanonicalJson", "$");

        Map<String, Object> sitesRaw = FullSeasonJson.reqObject(root, "sites", "$");
        Map<String, C6Site> sites = new TreeMap<>();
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
            sites.put(e.getKey(), new C6Site(e.getKey(), displayName, sw, sx, sy, sz));
        }

        List<Object> goalsRaw = FullSeasonJson.reqArray(root, "goals", "$");
        List<C6Goal> goals = new ArrayList<>(goalsRaw.size());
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
                throw refused("unknown frozen C6 operation at " + gp);
            }
            int target = FullSeasonJson.reqInt(go, "target", gp);
            int weightPct = FullSeasonJson.reqInt(go, "weightPct", gp);
            String parent = FullSeasonJson.optNullableString(go, "parentDisplayGroup", gp);
            String item = FullSeasonJson.optNullableString(go, "itemMaterial", gp);
            String machine = FullSeasonJson.optNullableString(go, "slimefunMachineId", gp);
            List<String> components = FullSeasonJson.reqStringList(go, "slimefunComponents", gp);
            FullSeasonJson.reqObject(go, "facilityComponents", gp);
            Map<String, Integer> facilityComponents = FullSeasonJson.optIntMap(go, "facilityComponents", gp);
            List<String> siteRefs = FullSeasonJson.reqStringList(go, "siteRefs", gp);
            String milestone = FullSeasonJson.optNullableString(go, "milestoneEffect", gp);
            String eventSource = FullSeasonJson.optNullableString(go, "eventSource", gp);
            Map<String, Object> ro = FullSeasonJson.reqObject(go, "restrictions", gp);
            requireExactKeys(ro, RESTRICTION_KEYS, gp + ".restrictions");
            C6Restrictions restrictions = new C6Restrictions(
                    FullSeasonJson.reqBoolean(ro, "disallowCoordCouponShortcut", gp + ".restrictions"),
                    FullSeasonJson.optNullableString(ro, "siteDisclosureGate", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "hideBeforeDiscovery", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "allowExistingFacilityVerify", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "verifyAllAtomicReadOnly", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "noGuessedPersonalOwner", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "requirePlayerDamage", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "excludeAutomatedDeath", gp + ".restrictions"),
                    FullSeasonJson.reqBoolean(ro, "excludeDefenseEventMobs", gp + ".restrictions"));
            goals.add(new C6Goal(goalId, stageIndex, mandatory, op, target, weightPct, parent, item,
                    machine, components, facilityComponents, siteRefs, milestone, eventSource, restrictions));
        }
        Map<String, Object> sourceReward = FullSeasonJson.reqObject(root, "sourceRewardDefinition", "$");
        return new Era2C6Content(formatVersion, seasonId, sourceSeasonId, schemaVersion, sourceSchemaVersion,
                manifestVersion, sourceManifestSignature, mode, worldName, engineerNpcId, stageIds, sites, goals,
                sourceChapterCanonicalJson, (Map<String, Object>) FullSeasonJson.deepCopy(sourceReward));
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
