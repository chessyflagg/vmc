package io.wasteland.progression.era2;

import io.wasteland.progression.era2.Era2C5Models.C5Goal;
import io.wasteland.progression.era2.Era2C5Models.C5Site;
import io.wasteland.progression.era2.Era2C5Models.CompiledC5;
import io.wasteland.progression.era2.Era2C5Models.Era2C5Content;
import io.wasteland.progression.era2.Era2C5Models.GoalOperation;
import io.wasteland.progression.fullseason.FullSeasonJson;
import io.wasteland.progression.fullseason.FullSeasonLoader;
import io.wasteland.progression.fullseason.FullSeasonModels.ChapterView;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.fullseason.FullSeasonModels.GoalView;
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

/**
 * Reviewable compiler/freezer/decoder for the isolated Era II C5 chapter.
 *
 * <p>Goals and stages are taken strictly from chapter 5 of the normalized full-season candidate JSON.
 * The two unresolved candidate sites are NEVER read as real coordinates: Root must inject an explicit
 * synthetic {@link Era2C5SiteFixture}. The compiled rules are bound into the existing SeasonLedger via
 * its standard {@link ChapterContentBinding}; no new ledger and no edits to C1-C4 frozen formats occur.
 *
 * <p>Reward-pool policy for this native slice: the candidate C5 reward definition is retained read-only in
 * {@code sourceRewardDefinition} for later reward/land review, but the frozen {@link FrozenChapterRules}
 * carries an EMPTY shared pool and the frozen payload deliberately does not expose a root
 * {@code rewardDefinition}. Thus older C4 pools / attached 9-or-18 TPA coupon logic remain untouched and no
 * unreviewed C5 pool, choice, land entitlement or bonus receipt is activated by this task.
 */
public final class Era2C5Catalog {
    private Era2C5Catalog() {}

    private static final String REFUSED = "ERA2_C5_REFUSED: ";
    private static final Set<String> ROOT_KEYS = Set.of(
            "formatVersion", "seasonId", "sourceSeasonId", "schemaVersion", "sourceSchemaVersion",
            "manifestVersion", "sourceManifestSignature", "mode", "worldName", "engineerNpcId",
            "sites", "goals", "sourceChapterCanonicalJson", "sourceRewardDefinition");
    private static final Set<String> SITE_KEYS = Set.of("displayName", "worldName", "x", "y", "z", "synthetic");
    private static final Set<String> GOAL_KEYS = Set.of(
            "goalId", "stageIndex", "mandatory", "operationKind", "target", "weightPct",
            "parentDisplayGroup", "itemMaterial", "slimefunMachineId", "slimefunComponents",
            "siteRefs", "milestoneEffect", "eventSource");

    private record ExpectedGoal(
            String goalId, int stageIndex, boolean mandatory, GoalOperation operationKind,
            int target, int weightPct, String parentDisplayGroup, String itemMaterial,
            String slimefunMachineId, List<String> slimefunComponents, List<String> siteRefs,
            String milestoneEffect, String eventSource) {}

    private static final List<ExpectedGoal> EXPECTED_GOALS = List.of(
            new ExpectedGoal(Era2C5Models.GOAL_NPC_BRIEF, 1, true, GoalOperation.NPC_INTERACT,
                    1, 5, null, null, null, List.of(), List.of(Era2C5Models.ENGINEER_SITE_ID), null, null),
            new ExpectedGoal(Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE, 1, true, GoalOperation.FIELD_NODE_VISIT,
                    1, 5, null, null, null, List.of(), List.of(Era2C5Models.WORKSHOP_SITE_ID), null, null),
            new ExpectedGoal(Era2C5Models.GOAL_DELIVER_IRON_INGOT, 2, true, GoalOperation.DELIVER,
                    24, 8, "c5_prep_metals", "IRON_INGOT", null, List.of(), List.of(), null, null),
            new ExpectedGoal(Era2C5Models.GOAL_DELIVER_COPPER_INGOT, 2, true, GoalOperation.DELIVER,
                    24, 6, "c5_prep_metals", "COPPER_INGOT", null, List.of(), List.of(), null, null),
            new ExpectedGoal(Era2C5Models.GOAL_DELIVER_COAL, 2, true, GoalOperation.DELIVER,
                    32, 6, "c5_prep_fuel", "COAL", null, List.of(), List.of(), null, null),
            new ExpectedGoal(Era2C5Models.GOAL_DELIVER_REDSTONE, 2, true, GoalOperation.DELIVER,
                    24, 5, "c5_prep_fuel", "REDSTONE", null, List.of(), List.of(), null, null),
            new ExpectedGoal(Era2C5Models.GOAL_VERIFY_SMELT_RIG, 2, true, GoalOperation.FACILITY_VERIFY,
                    1, 10, null, null, null,
                    List.of(Era2C5Models.MACHINE_COAL_GENERATOR, Era2C5Models.MACHINE_ENERGY_REGULATOR,
                            Era2C5Models.MACHINE_ELECTRIC_FURNACE),
                    List.of(Era2C5Models.WORKSHOP_SITE_ID), null, null),
            new ExpectedGoal(Era2C5Models.GOAL_TEAM_FURNACE_BATCH, 3, true, GoalOperation.TEAM_PRODUCTION_ORDER,
                    8, 20, null, null, Era2C5Models.MACHINE_ELECTRIC_FURNACE, List.of(), List.of(), null,
                    Era2C5Models.EVENT_SOURCE),
            new ExpectedGoal(Era2C5Models.GOAL_TEAM_GRINDER_BATCH, 3, true, GoalOperation.TEAM_PRODUCTION_ORDER,
                    4, 15, null, null, Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER, List.of(), List.of(), null,
                    Era2C5Models.EVENT_SOURCE),
            new ExpectedGoal(Era2C5Models.GOAL_DELIVER_SMOOTH_STONE, 4, true, GoalOperation.DELIVER,
                    16, 5, null, "SMOOTH_STONE", null, List.of(), List.of(), null, null),
            new ExpectedGoal(Era2C5Models.GOAL_WORKSHOP_SIGNOFF, 4, true, GoalOperation.NPC_INTERACT,
                    1, 15, null, null, null, List.of(), List.of(Era2C5Models.ENGINEER_SITE_ID),
                    "ERA2_SMELTING_WORKSHOP_COMPLETE", null),
            new ExpectedGoal(Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY, 2, false, GoalOperation.FACILITY_VERIFY,
                    1, 0, null, null, null, List.of(Era2C5Models.MACHINE_SOLAR_GENERATOR),
                    List.of(Era2C5Models.WORKSHOP_SITE_ID), null, null)
    );

    /** Candidate reward definition is retained for review only; no active C5 pool is frozen in this slice. */
    public static final Map<String, Integer> ACTIVE_FROZEN_SHARED_POOL = Map.of();

    /** Compiles chapter 5 from the full-season candidate using the ledger's own season id. */
    public static CompiledC5 compileFromFullSeason(Path fullSeasonJson, String ledgerSeasonId, Era2C5SiteFixture fixture) {
        return compileFromFullSeason(fullSeasonJson, ledgerSeasonId, fixture, false);
    }

    /** P3-109 production canonical compile: same verified canonical source checks, fresh mode (no TEST_ONLY label). */
    public static CompiledC5 compileProductionFromFullSeason(Path fullSeasonJson, String ledgerSeasonId, Era2C5SiteFixture fixture) {
        return compileFromFullSeason(fullSeasonJson, ledgerSeasonId, fixture, true);
    }

    private static CompiledC5 compileFromFullSeason(Path fullSeasonJson, String ledgerSeasonId,
                                                    Era2C5SiteFixture fixture, boolean productionMode) {
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        Objects.requireNonNull(fixture, "fixture");
        if (ledgerSeasonId == null || !ledgerSeasonId.matches("[A-Za-z0-9_-]{1,64}")) {
            throw new IllegalArgumentException(REFUSED + "invalid ledger seasonId");
        }
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        return compileFromManifest(manifest, ledgerSeasonId, fixture, productionMode);
    }

    /** Test/tool convenience: freezes using the candidate's own seasonId. */
    public static CompiledC5 compileFromFullSeason(Path fullSeasonJson, Era2C5SiteFixture fixture) {
        Objects.requireNonNull(fullSeasonJson, "fullSeasonJson");
        FullSeasonManifest manifest = FullSeasonLoader.load(fullSeasonJson);
        return compileFromManifest(manifest, manifest.seasonId(), fixture, false);
    }

    private static CompiledC5 compileFromManifest(FullSeasonManifest manifest, String ledgerSeasonId,
                                                  Era2C5SiteFixture fixture, boolean productionMode) {
        Objects.requireNonNull(manifest, "manifest");
        Objects.requireNonNull(fixture, "fixture");
        if (!"PRODUCTION_CANDIDATE".equals(manifest.mode()) || manifest.activationAllowedFlag()) {
            throw new IllegalStateException(REFUSED + "full-season candidate must remain PRODUCTION_CANDIDATE with activationAllowed=false");
        }
        if (!Era2C5Models.REQUIRED_WORLD.equals(manifest.worldName())) {
            throw new IllegalStateException(REFUSED + "unexpected candidate world: " + manifest.worldName());
        }
        ChapterView chapter = manifest.chapters().stream()
                .filter(c -> c.chapterId() == Era2C5Models.CHAPTER_ID)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(REFUSED + "full-season candidate has no chapter 5"));
        validateCandidateChapter(manifest, chapter);

        Map<String, C5Site> sites = new TreeMap<>();
        sites.put(Era2C5Models.ENGINEER_SITE_ID, new C5Site(
                Era2C5Models.ENGINEER_SITE_ID, Era2C5Models.ENGINEER_DISPLAY, fixture.worldName(),
                fixture.engineerX(), fixture.engineerY(), fixture.engineerZ()));
        sites.put(Era2C5Models.WORKSHOP_SITE_ID, new C5Site(
                Era2C5Models.WORKSHOP_SITE_ID, Era2C5Models.WORKSHOP_DISPLAY, fixture.worldName(),
                fixture.workshopX(), fixture.workshopY(), fixture.workshopZ()));

        List<C5Goal> goals = new ArrayList<>();
        for (int i = 0; i < EXPECTED_GOALS.size(); i++) {
            ExpectedGoal e = EXPECTED_GOALS.get(i);
            GoalView raw = chapter.goals().get(i);
            GoalOperation op = GoalOperation.valueOf(raw.operationKind().name());
            String frozenEventSource = op == GoalOperation.TEAM_PRODUCTION_ORDER ? Era2C5Models.EVENT_SOURCE : null;
            goals.add(new C5Goal(e.goalId(), e.stageIndex(), e.mandatory(), op, e.target(), e.weightPct(),
                    e.parentDisplayGroup(), e.itemMaterial(), e.slimefunMachineId(),
                    e.slimefunComponents(), e.siteRefs(), e.milestoneEffect(), frozenEventSource));
        }

        String sourceChapterCanonicalJson = FullSeasonJson.canonicalize(FullSeasonJson.deepCopy(chapter.raw()));
        @SuppressWarnings("unchecked")
        Map<String, Object> sourceReward = FullSeasonJson.deepCopy(chapter.rewardDefinition()) instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Collections.<String, Object>emptyMap();
        String sourceManifestSig;
        try {
            sourceManifestSig = manifest.manifestSignature();
        } catch (RuntimeException ex) {
            throw new IllegalStateException(REFUSED + "candidate manifest signature unavailable", ex);
        }
        Era2C5Content content = new Era2C5Content(
                Era2C5Models.FORMAT_VERSION,
                ledgerSeasonId,
                manifest.seasonId(),
                Era2C5Models.LEDGER_SCHEMA_VERSION,
                Era2C5Models.SOURCE_SCHEMA_VERSION,
                manifest.manifestVersion(),
                sourceManifestSig,
                productionMode ? Era2C5Models.MODE_PRODUCTION_CANONICAL : Era2C5Models.MODE_TEST_ONLY_SYNTHETIC,
                fixture.worldName(),
                fixture.engineerNpcId(),
                sites,
                goals,
                sourceChapterCanonicalJson,
                sourceReward);
        validateContent(content);

        String canonicalJson = FullSeasonJson.canonicalize(toRoot(content));
        byte[] bytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > io.wasteland.progression.season.SeasonModels.MAX_CHAPTER_CONTENT_BYTES) {
            throw new IllegalStateException(REFUSED + "C5 frozen content exceeds ledger byte limit: " + bytes.length);
        }
        List<GoalSpec> specs = content.goals().stream().map(C5Goal::toGoalSpec).toList();
        FrozenChapterRules rules = FrozenChapterRules.freezeWithContent(
                ledgerSeasonId,
                Era2C5Models.LEDGER_SCHEMA_VERSION,
                Era2C5Models.CHAPTER_ID,
                Era2C5Models.ERA,
                List.of(4),
                specs,
                ACTIVE_FROZEN_SHARED_POOL,
                manifest.manifestVersion(),
                Era2C5Models.FORMAT_VERSION,
                bytes);
        // Round-trip verification: only content that can be strictly decoded from the frozen rules is returned.
        Era2C5Content decoded = decodeFrozenRules(rules);
        String signature = rules.contentBindingOpt().orElseThrow().contentHash();
        return new CompiledC5(rules, decoded, signature, canonicalJson);
    }

    private static void validateCandidateChapter(FullSeasonManifest manifest, ChapterView chapter) {
        if (!Era2C5Models.CHAPTER_CODE.equals(chapter.chapterCode())) {
            throw refused("chapterCode mismatch: " + chapter.chapterCode());
        }
        if (chapter.era() != Era2C5Models.ERA) {
            throw refused("chapter 5 era must be 1, got " + chapter.era());
        }
        if (!List.of(4).equals(chapter.prerequisites())) {
            throw refused("chapter 5 prerequisites must be [4], got " + chapter.prerequisites());
        }
        if (!Era2C5Models.STAGE_IDS.equals(chapter.stageIds())) {
            throw refused("chapter 5 stageIds differ from the normalized candidate: " + chapter.stageIds());
        }
        String title = FullSeasonJson.reqString(chapter.raw(), "title", "$.chapter5");
        if (!Era2C5Models.CHAPTER_TITLE.equals(title)) {
            throw refused("chapter 5 title mismatch: " + title);
        }
        if (chapter.goals().size() != EXPECTED_GOALS.size()) {
            throw refused("chapter 5 goal count must be " + EXPECTED_GOALS.size() + ", got " + chapter.goals().size());
        }
        SiteEntry eng = manifest.siteRegistry().get(Era2C5Models.ENGINEER_SITE_ID);
        if (eng == null || eng.status() != SiteStatus.TBD_FIELD_SURVEY || eng.isInventedCoordinateSet()) {
            throw refused("TBD_FIELD_SURVEY_ENGINEER_NPC must remain an unlocated TBD site in the candidate; "
                    + "coordinates come only from Root's explicit synthetic fixture");
        }
        SiteEntry ws = manifest.siteRegistry().get(Era2C5Models.WORKSHOP_SITE_ID);
        if (ws == null || ws.status() != SiteStatus.CANDIDATE_NOT_AUTHORIZED) {
            throw refused("candidate_w1_west_hub must remain CANDIDATE_NOT_AUTHORIZED in the candidate; "
                    + "coordinates come only from Root's explicit synthetic fixture");
        }

        int mandatoryWeight = 0;
        for (int i = 0; i < EXPECTED_GOALS.size(); i++) {
            ExpectedGoal e = EXPECTED_GOALS.get(i);
            GoalView g = chapter.goals().get(i);
            if (!e.goalId().equals(g.goalId())) {
                throw refused("goal order/id mismatch at index " + i + ": expected " + e.goalId() + " got " + g.goalId());
            }
            if (g.stageIndex() != e.stageIndex() || g.mandatory() != e.mandatory()
                    || g.target() != e.target() || g.weightPct() != e.weightPct()) {
                throw refused("goal shape mismatch for " + e.goalId());
            }
            if (!e.operationKind().name().equals(g.operationKind().name())) {
                throw refused("goal operation mismatch for " + e.goalId() + ": " + g.operationKind());
            }
            if (!Objects.equals(e.parentDisplayGroup(), g.parentDisplayGroup())
                    || !Objects.equals(e.itemMaterial(), g.itemMaterial())
                    || !Objects.equals(e.slimefunMachineId(), g.slimefunMachineId())
                    || !Objects.equals(e.slimefunComponents(), g.slimefunComponents())
                    || !Objects.equals(e.siteRefs(), g.siteRefs())
                    || !Objects.equals(e.milestoneEffect(), g.milestoneEffect())) {
                throw refused("goal semantic fields mismatch for " + e.goalId());
            }
            if (e.mandatory()) mandatoryWeight += e.weightPct();
            if (e.operationKind() == GoalOperation.FIELD_NODE_VISIT
                    && !g.filter("disallowCoordCouponShortcut")) {
                throw refused("c5_inspect_workshop_site must keep disallowCoordCouponShortcut=true");
            }
            if (e.operationKind() == GoalOperation.FACILITY_VERIFY) {
                if (!g.filter("verifyAllAtomicReadOnly")) {
                    throw refused(e.goalId() + " must keep verifyAllAtomicReadOnly=true");
                }
                boolean expectedExisting = Era2C5Models.GOAL_VERIFY_SMELT_RIG.equals(e.goalId());
                if (g.filter("allowExistingFacilityVerify") != expectedExisting) {
                    throw refused(e.goalId() + " allowExistingFacilityVerify mismatch");
                }
            }
            if (e.operationKind() == GoalOperation.TEAM_PRODUCTION_ORDER
                    && !g.filter("noGuessedPersonalOwner")) {
                throw refused(e.goalId() + " must keep noGuessedPersonalOwner=true");
            }
        }
        if (mandatoryWeight != 100) {
            throw refused("chapter 5 mandatory weights must sum to 100, got " + mandatoryWeight);
        }
        Set<Integer> mandatoryStages = new java.util.TreeSet<>();
        for (ExpectedGoal e : EXPECTED_GOALS) if (e.mandatory()) mandatoryStages.add(e.stageIndex());
        for (int s = 1; s <= Era2C5Models.STAGE_IDS.size(); s++) {
            if (!mandatoryStages.contains(s)) throw refused("chapter 5 stage " + s + " has no mandatory goal");
        }
    }

    private static void validateContent(Era2C5Content c) {
        if (!Era2C5Models.FORMAT_VERSION.equals(c.formatVersion())) throw refused("formatVersion mismatch");
        if (!Era2C5Models.MODE_TEST_ONLY_SYNTHETIC.equals(c.mode())
                && !Era2C5Models.MODE_PRODUCTION_CANONICAL.equals(c.mode())) {
            throw refused("mode must be TEST_ONLY_SYNTHETIC or PRODUCTION_CANONICAL");
        }
        if (!Era2C5Models.REQUIRED_WORLD.equals(c.worldName())) throw refused("world must be " + Era2C5Models.REQUIRED_WORLD);
        if (c.seasonId() == null || !c.seasonId().matches("[A-Za-z0-9_-]{1,64}")) throw refused("invalid seasonId");
        if (c.sourceSeasonId() == null || !c.sourceSeasonId().matches("[A-Za-z0-9_-]{1,64}")) {
            throw refused("invalid sourceSeasonId");
        }
        if (c.schemaVersion() != Era2C5Models.LEDGER_SCHEMA_VERSION) throw refused("schemaVersion must be 1");
        if (c.sourceSchemaVersion() != Era2C5Models.SOURCE_SCHEMA_VERSION) throw refused("sourceSchemaVersion must be 2");
        if (c.manifestVersion() == null || !c.manifestVersion().matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw refused("invalid manifestVersion");
        }
        if (c.sourceManifestSignature() == null || !c.sourceManifestSignature().matches("[0-9a-f]{64}")) {
            throw refused("invalid sourceManifestSignature");
        }
        if (c.engineerNpcId() == null || !c.engineerNpcId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw refused("invalid frozen engineerNpcId");
        }
        if (c.sourceChapterCanonicalJson() == null || c.sourceChapterCanonicalJson().isBlank()) {
            throw refused("missing sourceChapterCanonicalJson");
        }
        if (c.sourceRewardDefinition() == null || c.sourceRewardDefinition().isEmpty()) {
            throw refused("missing sourceRewardDefinition for review");
        }
        if (!c.sites().keySet().equals(Set.of(Era2C5Models.ENGINEER_SITE_ID, Era2C5Models.WORKSHOP_SITE_ID))) {
            throw refused("frozen sites must be exactly the two explicit synthetic fixture sites");
        }
        C5Site eng = c.sites().get(Era2C5Models.ENGINEER_SITE_ID);
        C5Site ws = c.sites().get(Era2C5Models.WORKSHOP_SITE_ID);
        if (eng == null || ws == null
                || !Era2C5Models.ENGINEER_DISPLAY.equals(eng.displayName())
                || !Era2C5Models.WORKSHOP_DISPLAY.equals(ws.displayName())
                || !c.worldName().equals(eng.worldName()) || !c.worldName().equals(ws.worldName())
                || !finite(eng.x(), eng.y(), eng.z()) || !finite(ws.x(), ws.y(), ws.z())) {
            throw refused("frozen synthetic site coordinates/display names invalid");
        }
        if (c.goals().size() != EXPECTED_GOALS.size()) throw refused("frozen goal count mismatch");
        for (int i = 0; i < EXPECTED_GOALS.size(); i++) {
            ExpectedGoal e = EXPECTED_GOALS.get(i);
            C5Goal g = c.goals().get(i);
            if (!e.goalId().equals(g.goalId()) || g.stageIndex() != e.stageIndex()
                    || g.mandatory() != e.mandatory() || g.operationKind() != e.operationKind()
                    || g.target() != e.target() || g.weightPct() != e.weightPct()
                    || !Objects.equals(e.parentDisplayGroup(), g.parentDisplayGroup())
                    || !Objects.equals(e.itemMaterial(), g.itemMaterial())
                    || !Objects.equals(e.slimefunMachineId(), g.slimefunMachineId())
                    || !Objects.equals(e.slimefunComponents(), g.slimefunComponents())
                    || !Objects.equals(e.siteRefs(), g.siteRefs())
                    || !Objects.equals(e.milestoneEffect(), g.milestoneEffect())
                    || !Objects.equals(e.eventSource(), g.eventSource())) {
                throw refused("frozen goal differs from the authorized C5 shape at " + e.goalId());
            }
        }
    }

    private static boolean finite(double... values) {
        for (double v : values) if (!Double.isFinite(v) || Math.abs(v) > 30_000_000.0) return false;
        return true;
    }

    /** Strictly decodes and cross-verifies C5 frozen content from a ledger's existing content binding. */
    public static Era2C5Content decodeFrozenRules(FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        if (rules.chapterId() != Era2C5Models.CHAPTER_ID || rules.era() != Era2C5Models.ERA
                || !List.of(4).equals(rules.prerequisites())) {
            throw refused("frozen rules are not chapter 5 / era 1 / prerequisite [4]");
        }
        ChapterContentBinding binding = rules.contentBindingOpt()
                .orElseThrow(() -> refused("chapter 5 has no frozen content binding"));
        if (!Era2C5Models.FORMAT_VERSION.equals(binding.contentFormat())) {
            throw refused("unsupported chapter 5 content format: " + binding.contentFormat());
        }
        ChapterContentBinding verified = ChapterContentBinding.decodeAndVerify(
                rules.rulesHash(), binding.manifestVersion(), binding.contentFormat(),
                binding.canonicalPayloadBase64(), binding.contentHash(), binding.combinedBindingHash());
        String json = verified.canonicalPayloadUtf8();
        Map<String, Object> root = FullSeasonJson.parseObject(json, "frozen-c5-chapter");
        Era2C5Content content = fromRoot(root);
        validateContent(content);
        if (!content.seasonId().equals(rules.seasonId())
                || !content.manifestVersion().equals(verified.manifestVersion())
                || content.schemaVersion() != rules.schemaVersion()) {
            throw refused("frozen content season/schema/manifestVersion mismatch with core rules");
        }
        List<GoalSpec> specs = content.goals().stream().map(C5Goal::toGoalSpec).toList();
        if (!specs.equals(rules.goals())) throw refused("frozen content goals mismatch with core rules");
        if (!rules.sharedPool().equals(ACTIVE_FROZEN_SHARED_POOL)) {
            throw refused("C5 native slice must keep the unreviewed reward pool inactive (empty core sharedPool)");
        }
        String canonicalRoundTrip = FullSeasonJson.canonicalize(toRoot(content));
        if (!canonicalRoundTrip.equals(json)) throw refused("C5 frozen content is not canonical JSON");
        return content;
    }

    /** Convenience decoder from an open ledger; never reads external mutable JSON. */
    public static Era2C5Content decodeFromLedger(SeasonLedger ledger) {
        Objects.requireNonNull(ledger, "ledger");
        FrozenChapterRules rules = ledger.frozenRules(Era2C5Models.CHAPTER_ID)
                .orElseThrow(() -> refused("chapter 5 is not tracked/frozen in this ledger"));
        return decodeFrozenRules(rules);
    }

    private static Map<String, Object> toRoot(Era2C5Content c) {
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
        root.put("sourceChapterCanonicalJson", c.sourceChapterCanonicalJson());

        LinkedHashMap<String, Object> sites = new LinkedHashMap<>();
        for (C5Site s : new TreeMap<>(c.sites()).values()) {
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
        for (C5Goal g : c.goals()) {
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
            goals.add(gm);
        }
        root.put("goals", goals);
        root.put("sourceRewardDefinition", FullSeasonJson.deepCopy(c.sourceRewardDefinition()));
        return root;
    }

    @SuppressWarnings("unchecked")
    private static Era2C5Content fromRoot(Map<String, Object> root) {
        rejectUnknownKeys(root, ROOT_KEYS, "frozen C5 root");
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
        String sourceChapterCanonicalJson = FullSeasonJson.reqString(root, "sourceChapterCanonicalJson", "$");

        Map<String, Object> sitesRaw = FullSeasonJson.reqObject(root, "sites", "$");
        Map<String, C5Site> sites = new TreeMap<>();
        for (var e : sitesRaw.entrySet()) {
            Map<String, Object> so = FullSeasonJson.asObject(e.getValue(), "$.sites." + e.getKey());
            rejectUnknownKeys(so, SITE_KEYS, "$.sites." + e.getKey());
            String displayName = FullSeasonJson.reqString(so, "displayName", "$.sites." + e.getKey());
            String sw = FullSeasonJson.reqString(so, "worldName", "$.sites." + e.getKey());
            Double sx = FullSeasonJson.optNullableDouble(so, "x", "$.sites." + e.getKey());
            Double sy = FullSeasonJson.optNullableDouble(so, "y", "$.sites." + e.getKey());
            Double sz = FullSeasonJson.optNullableDouble(so, "z", "$.sites." + e.getKey());
            boolean synthetic = FullSeasonJson.reqBoolean(so, "synthetic", "$.sites." + e.getKey());
            if (!synthetic || sx == null || sy == null || sz == null) {
                throw refused("frozen site missing explicit synthetic coordinates: " + e.getKey());
            }
            sites.put(e.getKey(), new C5Site(e.getKey(), displayName, sw, sx, sy, sz));
        }

        List<Object> goalsRaw = FullSeasonJson.reqArray(root, "goals", "$");
        List<C5Goal> goals = new ArrayList<>(goalsRaw.size());
        for (int i = 0; i < goalsRaw.size(); i++) {
            String gp = "$.goals[" + i + "]";
            Map<String, Object> go = FullSeasonJson.asObject(goalsRaw.get(i), gp);
            rejectUnknownKeys(go, GOAL_KEYS, gp);
            String goalId = FullSeasonJson.reqString(go, "goalId", gp);
            int stageIndex = FullSeasonJson.reqInt(go, "stageIndex", gp);
            boolean mandatory = FullSeasonJson.reqBoolean(go, "mandatory", gp);
            GoalOperation op;
            try {
                op = GoalOperation.valueOf(FullSeasonJson.reqString(go, "operationKind", gp));
            } catch (IllegalArgumentException ex) {
                throw refused("unknown frozen C5 operation at " + gp);
            }
            int target = FullSeasonJson.reqInt(go, "target", gp);
            int weightPct = FullSeasonJson.reqInt(go, "weightPct", gp);
            String parent = FullSeasonJson.optNullableString(go, "parentDisplayGroup", gp);
            String item = FullSeasonJson.optNullableString(go, "itemMaterial", gp);
            String machine = FullSeasonJson.optNullableString(go, "slimefunMachineId", gp);
            List<String> components = FullSeasonJson.optStringList(go, "slimefunComponents", gp);
            List<String> siteRefs = FullSeasonJson.optStringList(go, "siteRefs", gp);
            String milestone = FullSeasonJson.optNullableString(go, "milestoneEffect", gp);
            String eventSource = FullSeasonJson.optNullableString(go, "eventSource", gp);
            goals.add(new C5Goal(goalId, stageIndex, mandatory, op, target, weightPct, parent, item,
                    machine, components, siteRefs, milestone, eventSource));
        }
        Map<String, Object> sourceReward = FullSeasonJson.reqObject(root, "sourceRewardDefinition", "$");
        return new Era2C5Content(formatVersion, seasonId, sourceSeasonId, schemaVersion, sourceSchemaVersion,
                manifestVersion, sourceManifestSignature, mode, worldName, engineerNpcId, sites, goals,
                sourceChapterCanonicalJson, (Map<String, Object>) FullSeasonJson.deepCopy(sourceReward));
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
