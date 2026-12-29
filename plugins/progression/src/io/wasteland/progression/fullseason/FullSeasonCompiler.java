package io.wasteland.progression.fullseason;

import io.wasteland.progression.fullseason.FullSeasonModels.ChapterView;
import io.wasteland.progression.fullseason.FullSeasonModels.CompiledChapter;
import io.wasteland.progression.fullseason.FullSeasonModels.CompileResult;
import io.wasteland.progression.fullseason.FullSeasonModels.FullSeasonManifest;
import io.wasteland.progression.fullseason.FullSeasonModels.GoalLocation;
import io.wasteland.progression.fullseason.FullSeasonModels.GoalView;
import io.wasteland.progression.fullseason.FullSeasonModels.IssueSeverity;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.fullseason.FullSeasonModels.RewardCatalogEntry;
import io.wasteland.progression.fullseason.FullSeasonModels.RewardKind;
import io.wasteland.progression.fullseason.FullSeasonModels.SiteEntry;
import io.wasteland.progression.fullseason.FullSeasonModels.SiteStatus;
import io.wasteland.progression.season.TypedChapterRewardModels;
import io.wasteland.progression.fullseason.FullSeasonModels.ValidationIssue;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Pure offline validator / compiler for the generic 16-chapter full-season candidate (schemaVersion 2).
 *
 * Guarantees implemented here (all fail-closed, zero runtime side effects):
 * - chapters 1..16 sequential, era == (chapterId-1)/4, linear prerequisites, 2..4 stages;
 * - mandatory weights sum to exactly 100 per chapter, optional goals weigh 0, every stage has a mandatory goal;
 * - globally unique goal / track / choice ids, normalized targets and reward ids (no deprecated aliases);
 * - same-stage machine-readable prerequisites, lease mutual exclusion + lease release ordering, all acyclic;
 * - siteRegistry references valid, hidden / authorization gates respected, no invented coordinates;
 * - deterministic frozen signature per chapter over ALL semantic fields (generic canonical JSON);
 * - unknown operators are rejected at load time; the 8 pending-native operator kinds are compiled but BLOCKED;
 * - activation is never granted: {@link CompileResult#activationAllowed()} is constant {@code false}.
 *
 * This class does NOT modify Era1Compiler, C1-C4 native engines, reward services, ledgers or live servers.
 */
public final class FullSeasonCompiler {
    private FullSeasonCompiler() {}

    /** Blocker classes that the documented candidate is expected to carry until native adaptation / site survey. */
    public static final Set<String> EXPECTED_CANDIDATE_BLOCKER_CODES = Set.of(
            "PENDING_NATIVE_OPERATOR", "NATIVE_IMPL_PENDING", "UNRESOLVED_SITE_REF", "UNAUTHORIZED_SITE_REF");

    public static final String MODE_PRODUCTION_CANDIDATE = "PRODUCTION_CANDIDATE";
    public static final String DISCLOSURE_GATE_REQUIRE_PUBLIC_OR_C4 = "REQUIRE_PUBLIC_OR_C4_UNLOCKED";
    public static final String ERA_TOP3_POLICY_TEXT = "3/1/1 (C4, C8, C12, C16; fillEmptyRanks=false)";
    public static final String HYBRID_RESCUE_KIND = OperationKind.ADAPTER_ONE_OF_GROUP.name();
    public static final int HYBRID_RESCUE_TARGET = 48;
    public static final int HYBRID_MEDICAL_CREDIT = 16;
    public static final int HYBRID_KILL_CREDIT = 3;

    /** Vanilla materials allowed in shared pools / choices (normalized catalog of the reference validator). */
    public static final Set<String> VANILLA_REWARD_MATERIALS = Set.of(
            "IRON_INGOT", "COPPER_INGOT", "GOLD_INGOT", "COAL", "REDSTONE", "DIAMOND",
            "TORCH", "LANTERN", "COOKED_BEEF", "COOKED_CHICKEN", "BONE_MEAL",
            "EXPERIENCE_BOTTLE", "WATER_BUCKET", "HOPPER", "BARREL", "SHIELD",
            "GLASS_BOTTLE", "SUGAR", "PAPER", "GOLDEN_APPLE", "OAK_BOAT");

    /** Vanilla item/block materials known to be used by goal operators (superset of the reward list). */
    public static final Set<String> KNOWN_GOAL_MATERIALS = Set.of(
            "IRON_INGOT", "COPPER_INGOT", "GOLD_INGOT", "COAL", "REDSTONE", "DIAMOND",
            "TORCH", "LANTERN", "COOKED_BEEF", "COOKED_CHICKEN", "BONE_MEAL",
            "EXPERIENCE_BOTTLE", "WATER_BUCKET", "HOPPER", "BARREL", "SHIELD",
            "GLASS_BOTTLE", "SUGAR", "PAPER", "GOLDEN_APPLE", "OAK_BOAT",
            "OAK_FENCE", "OAK_PLANKS", "BREAD", "WHEAT", "POTATO", "CARROT", "BAKED_POTATO",
            "WHEAT_SEEDS", "BEETROOT_SEEDS", "WHITE_WOOL", "GLISTERING_MELON_SLICE", "HONEY_BOTTLE",
            "GLASS", "SMOOTH_STONE", "CHEST", "REPEATER", "IRON_BLOCK", "COPPER_BLOCK",
            "REDSTONE_BLOCK", "LIGHTNING_ROD", "COBBLESTONE", "GOLD_BLOCK");

    public static final Set<String> CROP_BLOCK_MATERIALS = Set.of("WHEAT", "POTATOES", "CARROTS");
    public static final Set<String> KNOWN_MEDICINE_IDS = Set.of("bandage", "antibiotics", "z_antidote");
    public static final Set<String> P1_REGION_STATES = Set.of("UNDISCOVERED", "INVESTIGATING", "REPAIRING", "RESTORED");

    // ------------------------------------------------------------------ compile

    public static CompileResult compile(FullSeasonManifest manifest) {
        Objects.requireNonNull(manifest, "manifest");
        List<ValidationIssue> issues = new ArrayList<>();
        Set<String> globalGoalIds = new HashSet<>();
        Set<String> globalChoiceIds = new HashSet<>();
        Map<String, String> milestoneOwners = new HashMap<>();
        Set<String> pendingKinds = new TreeSet<>();
        List<String> pendingGoals = new ArrayList<>();

        validateRootPolicies(manifest, issues);
        validateRewardCatalog(manifest, issues);
        validateSites(manifest, issues);

        if (manifest.chapters().size() != FullSeasonModels.CHAPTER_COUNT) {
            issues.add(blocker("INVALID_CHAPTER_COUNT", 0, "-", "manifest must contain exactly 16 chapters, got "
                    + manifest.chapters().size()));
        }

        Map<Integer, CompiledChapter> compiled = new TreeMap<>();
        Map<Integer, String> signatures = new TreeMap<>();
        Map<Integer, List<String>> pendingByChapter = new TreeMap<>();

        for (ChapterView ch : manifest.chapters()) {
            int expectedId = ch.index() + 1;
            int chapterId = ch.chapterId();
            if (chapterId != expectedId) {
                issues.add(blocker("NON_SEQUENTIAL_CHAPTER_ID", chapterId, "-",
                        "expected chapterId " + expectedId + " at position " + ch.index() + ", got " + chapterId));
            }
            int expectedEra = (chapterId - 1) / 4;
            if (chapterId < FullSeasonModels.MIN_CHAPTER_ID || chapterId > FullSeasonModels.MAX_CHAPTER_ID
                    || ch.era() != expectedEra) {
                issues.add(blocker("INVALID_ERA", chapterId, "-",
                        "chapter " + chapterId + " must have era == (chapterId-1)/4 == " + expectedEra + ", got " + ch.era()));
            }
            List<Integer> expectedPrereqs = expectedId == 1 ? List.of() : List.of(expectedId - 1);
            if (!ch.prerequisites().equals(expectedPrereqs)) {
                issues.add(blocker("INVALID_PREREQS", chapterId, "-",
                        "expected prerequisites " + expectedPrereqs + ", got " + ch.prerequisites()));
            }
            int stageCount = ch.stageIds().size();
            if (stageCount < FullSeasonModels.MIN_STAGES || stageCount > FullSeasonModels.MAX_STAGES) {
                issues.add(blocker("INVALID_STAGE_COUNT", chapterId, "-",
                        "chapter must have 2..4 stages, got " + stageCount));
            }
            if (new HashSet<>(ch.stageIds()).size() != stageCount) {
                issues.add(blocker("DUPLICATE_STAGE_ID", chapterId, "-", "stageIds must be unique"));
            }
            if (ch.goals().isEmpty()) {
                issues.add(blocker("EMPTY_CHAPTER", chapterId, "-", "chapter has no goals"));
            }

            int weightSum = 0;
            Set<Integer> mandatoryStages = new HashSet<>();
            List<String> chapterPending = new ArrayList<>();

            for (GoalView g : ch.goals()) {
                String gid = g.goalId();
                if (!gid.matches("[a-z0-9_]{1,48}")) {
                    issues.add(blocker("INVALID_GOAL_ID", chapterId, gid, "goalId must match [a-z0-9_]{1,48}"));
                }
                if (!globalGoalIds.add(gid)) {
                    issues.add(blocker("DUPLICATE_GOAL_ID", chapterId, gid, "duplicate global goal/track id"));
                }
                if (g.stageIndex() < 1 || g.stageIndex() > stageCount) {
                    issues.add(blocker("INVALID_STAGE_INDEX", chapterId, gid,
                            "stageIndex " + g.stageIndex() + " outside 1.." + stageCount));
                }
                if (g.target() < 1 || g.target() > FullSeasonModels.MAX_TARGET) {
                    issues.add(blocker("INVALID_TARGET", chapterId, gid,
                            "target must be 1.." + FullSeasonModels.MAX_TARGET + ", got " + g.target()));
                }
                if (g.mandatory()) {
                    if (g.weightPct() <= 0) {
                        issues.add(blocker("INVALID_MANDATORY_WEIGHT", chapterId, gid, "mandatory weight must be > 0"));
                    }
                    weightSum += g.weightPct();
                    mandatoryStages.add(g.stageIndex());
                } else if (g.weightPct() != 0) {
                    issues.add(blocker("INVALID_OPTIONAL_WEIGHT", chapterId, gid,
                            "optional goal weight must be 0, got " + g.weightPct()));
                }
                if (g.parentDisplayGroup() != null && !g.parentDisplayGroup().matches("[a-z0-9_]{1,48}")) {
                    issues.add(blocker("INVALID_DISPLAY_GROUP", chapterId, gid,
                            "parentDisplayGroup must match [a-z0-9_]{1,48}"));
                }
                String milestone = g.milestoneEffect();
                if (milestone != null) {
                    if (!milestone.matches("[A-Z0-9_]{1,64}")) {
                        issues.add(blocker("INVALID_MILESTONE_EFFECT", chapterId, gid,
                                "milestoneEffect must match [A-Z0-9_]{1,64}"));
                    }
                    String owner = milestoneOwners.putIfAbsent(milestone, gid);
                    if (owner != null && !owner.equals(gid)) {
                        issues.add(blocker("DUPLICATE_MILESTONE_EFFECT", chapterId, gid,
                                "milestoneEffect " + milestone + " already used by " + owner));
                    }
                }

                OperationKind op = g.operationKind();
                if (!op.isNativeReady()) {
                    pendingKinds.add(op.name());
                    chapterPending.add(gid);
                    pendingGoals.add(gid + ":" + op.name());
                    issues.add(blocker("PENDING_NATIVE_OPERATOR", chapterId, gid,
                            "operator " + op + " has no live-server native adapter; compiled but BLOCKED (not activatable)"));
                }
                String impl = g.nativeImplStatus();
                if (impl != null) {
                    if (impl.startsWith("PENDING")) {
                        issues.add(blocker("NATIVE_IMPL_PENDING", chapterId, gid,
                                "nativeImplStatus=" + impl + "; goal BLOCKED until native adaptation lands"));
                    } else if (!impl.equals("NATIVE_READY")) {
                        issues.add(blocker("NATIVE_IMPL_STATUS_UNKNOWN", chapterId, gid,
                                "unrecognized nativeImplStatus: " + impl));
                    }
                }
                if (g.ledgerBlockerNote() != null) {
                    issues.add(warning("LEDGER_BLOCKER_NOTED", chapterId, g.ledgerBlockerNote()));
                }

                validateGoalSites(manifest, ch, g, issues);
                validateOperation(ch, g, globalGoalIds, issues);
            }

            if (weightSum != 100) {
                issues.add(blocker("WEIGHT_SUM_NOT_100", chapterId, "-",
                        "mandatory weights sum to " + weightSum + ", must be exactly 100"));
            }
            for (int s = 1; s <= stageCount; s++) {
                if (!mandatoryStages.contains(s)) {
                    issues.add(blocker("EMPTY_MANDATORY_STAGE", chapterId, "-", "stage " + s + " has no mandatory goal"));
                }
            }
            validateRewards(manifest, ch, globalChoiceIds, issues);

            signatures.put(chapterId, chapterSignature(manifest, ch));
            pendingByChapter.put(chapterId, chapterPending);
        }

        validateDependencies(manifest, issues);
        validateChapterPolicies(manifest, issues);

        // Assemble per-chapter results only after ALL validations so that dependency / chapter-policy
        // findings are visible in the chapter's own issue list and defect classification.
        for (ChapterView ch : manifest.chapters()) {
            int chapterId = ch.chapterId();
            List<ValidationIssue> chapterIssues = issues.stream()
                    .filter(i -> i.chapterId() == chapterId).toList();
            boolean defectFree = chapterIssues.stream()
                    .filter(ValidationIssue::isBlocker)
                    .noneMatch(i -> !EXPECTED_CANDIDATE_BLOCKER_CODES.contains(i.code()));
            compiled.put(chapterId, new CompiledChapter(
                    chapterId, ch.era(), ch.chapterCode(), signatures.get(chapterId),
                    FullSeasonJson.canonicalize(chapterSignatureInput(manifest, ch)),
                    defectFree, pendingByChapter.getOrDefault(chapterId, List.of()), chapterIssues));
        }

        return new CompileResult(manifest, issues, compiled, manifest.manifestSignature(), pendingKinds, pendingGoals);
    }

    // ------------------------------------------------------------------ root policies

    private static void validateRootPolicies(FullSeasonManifest m, List<ValidationIssue> issues) {
        if (!MODE_PRODUCTION_CANDIDATE.equals(m.mode())) {
            issues.add(blocker("INVALID_MODE", 0, "-", "mode must be " + MODE_PRODUCTION_CANDIDATE + ", got " + m.mode()));
        }
        if (m.activationAllowedFlag()) {
            issues.add(blocker("ACTIVATION_FORBIDDEN", 0, "-",
                    "activationAllowed must be false: this layer never activates future chapters"));
        }
        Map<String, Object> p = m.policyRefs();
        expectFlag(p, "nativeWarpUnchanged1219", true, "NATIVE_WARP_POLICY_VIOLATION",
                "12:19 native land warp must remain unchanged", issues);
        expectFlag(p, "noResourceWorldOrMapResetInP3", true, "MAP_RESET_POLICY_VIOLATION",
                "P3 must not add a resource world or reset the map", issues);
        expectFlag(p, "noSecondLedger", true, "LEDGER_POLICY_VIOLATION", "no second ledger allowed", issues);
        expectFlag(p, "singlePlayerCanReachFull100", true, "SOLO_POLICY_VIOLATION",
                "a single player must be able to reach full 100", issues);
        expectFlag(p, "requireMultiPlayer", false, "SOLO_POLICY_VIOLATION", "multi-player must not be required", issues);
        expectFlag(p, "noMythicMobsRequired", true, "DEPENDENCY_POLICY_VIOLATION", "MythicMobs must not be required", issues);
        expectFlag(p, "noMandatoryUnopenedDimension", true, "DEPENDENCY_POLICY_VIOLATION",
                "unopened dimensions must not be mandatory", issues);
        expectFlag(p, "noFifthEra", true, "FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN", "no fifth era allowed", issues);
        expectFlag(p, "noFifthDifficulty", true, "FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN", "no fifth difficulty allowed", issues);
        if (FullSeasonJson.reqInt(p, "finalDifficultyIndex", "$.policyRefs") != FullSeasonModels.FINAL_DIFFICULTY_INDEX) {
            issues.add(blocker("FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN", 0, "-",
                    "finalDifficultyIndex must be " + FullSeasonModels.FINAL_DIFFICULTY_INDEX));
        }
        if (FullSeasonJson.reqInt(p, "maxConcurrentActivityLeases", "$.policyRefs")
                != FullSeasonModels.MAX_CONCURRENT_ACTIVITY_LEASES) {
            issues.add(blocker("GLOBAL_LEASE_POLICY_VIOLATION", 0, "-",
                    "maxConcurrentActivityLeases must be " + FullSeasonModels.MAX_CONCURRENT_ACTIVITY_LEASES));
        }
        if (p.get("tpaCooldownCouponHoldingCap") != null) {
            issues.add(blocker("TPA_COUPON_CAP_VIOLATION", 0, "-", "tpaCooldownCouponHoldingCap must be null (no cap)"));
        }
        if (!ERA_TOP3_POLICY_TEXT.equals(p.get("eraTop3CoordCouponPolicy"))) {
            issues.add(blocker("ERA_TOP3_POLICY_MISMATCH", 0, "-",
                    "eraTop3CoordCouponPolicy must be exactly: " + ERA_TOP3_POLICY_TEXT));
        }
    }

    private static void expectFlag(Map<String, Object> p, String key, boolean expected, String code, String msg,
                                   List<ValidationIssue> issues) {
        if (FullSeasonJson.reqBoolean(p, key, "$.policyRefs") != expected) {
            issues.add(blocker(code, 0, "-", key + " must be " + expected + ": " + msg));
        }
    }

    /** When the flag is present it must be exactly {@code true}; absence is allowed (schema optional keys). */
    private static void checkTrueIfPresent(GoalView g, int chapterId, String key, String code, String msg,
                                           List<ValidationIssue> issues) {
        if (g.has(key) && !FullSeasonJson.reqBoolean(g.raw(), key, "goal")) {
            issues.add(blocker(code, chapterId, g.goalId(), msg));
        }
    }

    // ------------------------------------------------------------------ reward catalog

    private static void validateRewardCatalog(FullSeasonManifest m, List<ValidationIssue> issues) {
        for (RewardCatalogEntry e : m.rewardCatalog().values()) {
            if (DEPRECATED.contains(e.rewardId())) {
                issues.add(blocker("DEPRECATED_REWARD_ALIAS", 0, e.rewardId(),
                        "deprecated reward alias is forbidden: " + e.rewardId()));
            }
            if (e.kind() == RewardKind.UNRESOLVED_TYPED_BOX) {
                issues.add(warning("UNRESOLVED_TYPED_BOX", 0,
                        "typed box " + e.rewardId() + " is data-compiled but unresolved until P3C implementation"));
            }
            String status = e.status();
            if (status != null && status.startsWith("PENDING")) {
                issues.add(warning("REWARD_STATUS_PENDING", 0,
                        "reward " + e.rewardId() + " carries status " + status));
            }
        }
    }

    private static final Set<String> DEPRECATED = FullSeasonLoader.DEPRECATED_REWARD_ALIASES;

    // ------------------------------------------------------------------ sites

    private static void validateSites(FullSeasonManifest m, List<ValidationIssue> issues) {
        for (SiteEntry s : m.siteRegistry().values()) {
            Integer unlock = s.unlockChapterId();
            if (unlock != null && (unlock < 1 || unlock > FullSeasonModels.MAX_CHAPTER_ID)) {
                issues.add(blocker("INVALID_SITE_UNLOCK_CHAPTER", 0, s.refId(),
                        "unlockChapterId must be 1..16, got " + unlock));
            }
            switch (s.status()) {
                case TBD_FIELD_SURVEY -> {
                    if (unlock == null) {
                        issues.add(blocker("TBD_SITE_MISSING_UNLOCK", 0, s.refId(),
                                "TBD_FIELD_SURVEY site must declare unlockChapterId"));
                    }
                    if (!s.hideBeforeDiscovery()) {
                        issues.add(blocker("TBD_SITE_NOT_HIDDEN", 0, s.refId(),
                                "TBD_FIELD_SURVEY site must set hideBeforeDiscovery=true"));
                    }
                    if (s.isInventedCoordinateSet()) {
                        issues.add(blocker("INVENTED_SITE_COORDINATES", 0, s.refId(),
                                "TBD_FIELD_SURVEY site must not carry world/coordinates before survey"));
                    }
                }
                case FIXED_NPC, READ_ONLY_LANDMARK -> {
                    if (!s.hasCoordinates() || !FullSeasonModels.REQUIRED_WORLD_NAME.equals(s.worldName())) {
                        issues.add(blocker("INCOMPLETE_SITE_COORDS", 0, s.refId(),
                                "resolved site must carry wasteland world + x/y/z coordinates"));
                    }
                }
                case CANDIDATE_NOT_AUTHORIZED -> {
                    if (s.worldName() != null && !FullSeasonModels.REQUIRED_WORLD_NAME.equals(s.worldName())) {
                        issues.add(blocker("SITE_WORLD_MISMATCH", 0, s.refId(),
                                "candidate site world must be " + FullSeasonModels.REQUIRED_WORLD_NAME));
                    }
                }
                default -> throw new IllegalStateException("unhandled site status " + s.status());
            }
            String gate = s.siteDisclosureGate();
            if (gate != null) {
                if (!DISCLOSURE_GATE_REQUIRE_PUBLIC_OR_C4.equals(gate)) {
                    issues.add(blocker("UNKNOWN_DISCLOSURE_GATE", 0, s.refId(), "unknown siteDisclosureGate: " + gate));
                }
                if (!s.hideBeforeDiscovery()) {
                    issues.add(blocker("SITE_GATE_INCONSISTENT", 0, s.refId(),
                            "siteDisclosureGate requires hideBeforeDiscovery=true"));
                }
                if (unlock == null || unlock < 4) {
                    issues.add(blocker("SITE_GATE_INCONSISTENT", 0, s.refId(),
                            "REQUIRE_PUBLIC_OR_C4_UNLOCKED requires unlockChapterId >= 4"));
                }
            }
        }
    }

    private static void validateGoalSites(FullSeasonManifest m, ChapterView ch, GoalView g, List<ValidationIssue> issues) {
        int chapterId = ch.chapterId();
        List<String> refs = g.siteRefs();
        if (new HashSet<>(refs).size() != refs.size()) {
            issues.add(blocker("DUPLICATE_SITE_REF", chapterId, g.goalId(), "siteRefs contains duplicates: " + refs));
        }
        String gate = g.siteDisclosureGate();
        if (gate != null && !DISCLOSURE_GATE_REQUIRE_PUBLIC_OR_C4.equals(gate)) {
            issues.add(blocker("UNKNOWN_DISCLOSURE_GATE", chapterId, g.goalId(), "unknown goal siteDisclosureGate: " + gate));
        }
        if (gate != null) {
            if (!g.hideBeforeDiscovery()) {
                issues.add(blocker("DISCLOSURE_GATE_INCONSISTENT", chapterId, g.goalId(),
                        "siteDisclosureGate requires hideBeforeDiscovery=true"));
            }
            if (chapterId < 4) {
                issues.add(blocker("DISCLOSURE_GATE_INCONSISTENT", chapterId, g.goalId(),
                        DISCLOSURE_GATE_REQUIRE_PUBLIC_OR_C4 + " cannot be used before chapter 4"));
            }
        }
        for (String refId : refs) {
            SiteEntry site = m.siteRegistry().get(refId);
            if (site == null) {
                issues.add(blocker("UNKNOWN_SITE_REF", chapterId, g.goalId(), "siteRef not in registry: " + refId));
                continue;
            }
            if (site.status() == SiteStatus.TBD_FIELD_SURVEY) {
                issues.add(blocker("UNRESOLVED_SITE_REF", chapterId, g.goalId(),
                        "site pending field survey: " + refId));
            } else if (site.status() == SiteStatus.CANDIDATE_NOT_AUTHORIZED) {
                issues.add(blocker("UNAUTHORIZED_SITE_REF", chapterId, g.goalId(),
                        "candidate site not authorized for placement: " + refId));
            }
            if (site.unlockChapterId() != null && site.unlockChapterId() > chapterId) {
                issues.add(blocker("SITE_DISCLOSURE_VIOLATION", chapterId, g.goalId(),
                        "site " + refId + " unlocks at chapter " + site.unlockChapterId()
                                + " but is referenced by chapter " + chapterId));
            }
            if (g.hideBeforeDiscovery() && !site.hideBeforeDiscovery()) {
                issues.add(blocker("DISCLOSURE_GATE_INCONSISTENT", chapterId, g.goalId(),
                        "goal hides before discovery but site " + refId + " does not"));
            }
            if (gate != null && site.siteDisclosureGate() == null
                    && !(site.unlockChapterId() != null && site.unlockChapterId() == 1 && !site.hideBeforeDiscovery())) {
                issues.add(blocker("DISCLOSURE_GATE_INCONSISTENT", chapterId, g.goalId(),
                        "gated goal references non-public site without gate: " + refId));
            }
        }
    }

    // ------------------------------------------------------------------ operator semantics

    private static void validateOperation(ChapterView ch, GoalView g, Set<String> globalIds, List<ValidationIssue> issues) {
        int chapterId = ch.chapterId();
        String gid = g.goalId();
        switch (g.operationKind()) {
            case DELIVER -> {
                if (g.itemMaterial() == null) {
                    issues.add(blocker("MISSING_MATERIAL", chapterId, gid, "DELIVER requires itemMaterial"));
                } else if (!g.facilityComponents().isEmpty()) {
                    issues.add(blocker("INVALID_DELIVER_SHAPE", chapterId, gid,
                            "DELIVER must specify exactly one itemMaterial, not facilityComponents"));
                } else {
                    checkMaterial(g.itemMaterial(), chapterId, gid, "itemMaterial", issues);
                }
            }
            case PLACE_IN_REGISTERED_ZONE -> {
                if (g.itemMaterial() == null) {
                    issues.add(blocker("MISSING_MATERIAL", chapterId, gid, "PLACE_IN_REGISTERED_ZONE requires itemMaterial"));
                } else {
                    checkMaterial(g.itemMaterial(), chapterId, gid, "itemMaterial", issues);
                }
                if (g.siteRefs().isEmpty()) {
                    issues.add(blocker("MISSING_SITE_REF", chapterId, gid, "PLACE_IN_REGISTERED_ZONE requires a zone siteRef"));
                }
            }
            case MATURE_CROP_HARVEST -> {
                if (g.blockMaterial() == null || !CROP_BLOCK_MATERIALS.contains(g.blockMaterial())) {
                    issues.add(blocker("UNKNOWN_CROP_BLOCK", chapterId, gid, "unknown crop blockMaterial: " + g.blockMaterial()));
                }
                if (g.itemMaterial() == null) {
                    issues.add(blocker("MISSING_MATERIAL", chapterId, gid, "MATURE_CROP_HARVEST requires itemMaterial"));
                } else {
                    checkMaterial(g.itemMaterial(), chapterId, gid, "itemMaterial", issues);
                }
                if (!g.filter("requireFullGrowthAge")) {
                    issues.add(blocker("MISSING_CROP_AGE_FILTER", chapterId, gid,
                            "MATURE_CROP_HARVEST must require full growth age"));
                }
            }
            case FACILITY_VERIFY -> {
                boolean hasComponents = !g.facilityComponents().isEmpty()
                        || !g.slimefunComponents().isEmpty()
                        || !g.slimefunComponentsAnyOf().isEmpty();
                if (!hasComponents) {
                    issues.add(blocker("MISSING_FACILITY_COMPONENTS", chapterId, gid,
                            "FACILITY_VERIFY has no components (facilityComponents / slimefunComponents / slimefunComponentsAnyOf)"));
                }
                for (var e : g.facilityComponents().entrySet()) {
                    if (!e.getKey().matches("[A-Z][A-Z0-9_]{1,63}") || e.getValue() <= 0) {
                        issues.add(blocker("INVALID_FACILITY_COMPONENT", chapterId, gid,
                                "invalid facility component: " + e.getKey() + ":" + e.getValue()));
                    }
                }
                for (String id : g.slimefunComponents()) {
                    if (!id.matches("[A-Z][A-Z0-9_]{1,63}")) {
                        issues.add(blocker("INVALID_SLIMEFUN_COMPONENT", chapterId, gid, "invalid slimefun component: " + id));
                    }
                }
                for (String id : g.slimefunComponentsAnyOf()) {
                    if (!id.matches("[A-Z][A-Z0-9_]{1,63}")) {
                        issues.add(blocker("INVALID_SLIMEFUN_COMPONENT", chapterId, gid, "invalid slimefun any-of component: " + id));
                    }
                }
                if (!g.filter("verifyAllAtomicReadOnly")) {
                    issues.add(blocker("NON_ATOMIC_FACILITY_VERIFY", chapterId, gid,
                            "FACILITY_VERIFY must set verifyAllAtomicReadOnly=true"));
                }
                if (g.siteRefs().isEmpty() && !g.filter("allowPublicOrOwnLegitCamp")) {
                    issues.add(blocker("MISSING_SITE_REF", chapterId, gid,
                            "FACILITY_VERIFY requires a siteRef unless allowPublicOrOwnLegitCamp=true"));
                }
            }
            case FIELD_NODE_VISIT -> {
                if (!g.filter("disallowCoordCouponShortcut")) {
                    issues.add(blocker("MISSING_SHORTCUT_GUARD", chapterId, gid,
                            "FIELD_NODE_VISIT must disallow coordinate coupon shortcut"));
                }
                if (new HashSet<>(g.siteRefs()).size() != g.target()) {
                    issues.add(blocker("INVALID_NODE_COUNT", chapterId, gid,
                            "expected " + g.target() + " unique siteRefs, got " + new HashSet<>(g.siteRefs()).size()));
                }
            }
            case MULTI_NODE_SAMPLE_VERIFY -> {
                // One siteRef may denote a whole surveyed node group, so target != siteRef count is allowed.
                if (g.siteRefs().isEmpty()) {
                    issues.add(blocker("MISSING_SITE_REF", chapterId, gid, "MULTI_NODE_SAMPLE_VERIFY requires node siteRefs"));
                }
                if (!g.filter("disallowCoordCouponShortcut")) {
                    issues.add(blocker("MISSING_SHORTCUT_GUARD", chapterId, gid,
                            "MULTI_NODE_SAMPLE_VERIFY must disallow coordinate coupon shortcut"));
                }
                if (!g.hideBeforeDiscovery()) {
                    issues.add(blocker("NODES_NOT_HIDDEN", chapterId, gid, "MULTI_NODE_SAMPLE_VERIFY must hide before discovery"));
                }
            }
            case NPC_INTERACT -> {
                if (g.siteRefs().size() != 1) {
                    issues.add(blocker("MISSING_NPC_REF", chapterId, gid, "NPC_INTERACT must reference exactly 1 NPC siteRef"));
                }
                if (g.npcRole() != null && !g.npcRole().matches("[A-Z][A-Z0-9_]{0,31}")) {
                    issues.add(blocker("INVALID_NPC_ROLE", chapterId, gid, "npcRole must be an uppercase role id"));
                }
            }
            case VALID_COMBAT_KILL -> {
                if (!g.filter("requirePlayerDamage") || !g.filter("excludeAutomatedDeath")
                        || !g.filter("excludeDefenseEventMobs")) {
                    issues.add(blocker("WEAK_COMBAT_FILTERS", chapterId, gid,
                            "VALID_COMBAT_KILL must require player damage and exclude automated/defense deaths"));
                }
            }
            case MEDICAL_EFFECTIVE_USE -> {
                for (String med : g.filterList("medicines")) {
                    if (!KNOWN_MEDICINE_IDS.contains(med)) {
                        issues.add(blocker("UNKNOWN_MEDICINE_ID", chapterId, gid, "unknown medicine id: " + med));
                    }
                }
                if (g.filterList("medicines").isEmpty()) {
                    issues.add(blocker("MISSING_MEDICINES", chapterId, gid, "MEDICAL_EFFECTIVE_USE requires medicines"));
                }
            }
            case TEAM_PRODUCTION_ORDER -> {
                if (g.slimefunMachineId() == null || g.slimefunMachineId().isBlank()) {
                    issues.add(blocker("MISSING_SLIMEFUN_MACHINE", chapterId, gid,
                            "TEAM_PRODUCTION_ORDER requires slimefunMachineId"));
                }
                if (!g.filter("noGuessedPersonalOwner")) {
                    issues.add(blocker("UNSAFE_OWNER_FABRICATION", chapterId, gid,
                            "Slimefun team output must set noGuessedPersonalOwner=true"));
                }
            }
            case CONTROLLED_DEFENSE_EVENT, CONTROLLED_ELITE_OR_MINIBOSS_EVENT -> {
                if (g.leaseServiceRef() == null || g.leaseServiceRef().isBlank()) {
                    issues.add(blocker("MISSING_LEASE_SERVICE", chapterId, gid,
                            g.operationKind() + " requires leaseServiceRef (single global lease)"));
                }
                if (g.filter("blockedByDailyStationCd") || g.filter("stackDailyRewardPool")) {
                    issues.add(blocker("DAILY_LEASE_CONFLICT", chapterId, gid,
                            "mainline lease event must not be blocked by daily CD or stack the daily pool"));
                }
                if (!g.variantPool().isEmpty()) {
                    for (String v : g.variantPool()) {
                        if (!v.matches("[A-Z][A-Z0-9_]{0,31}")) {
                            issues.add(blocker("INVALID_VARIANT", chapterId, gid, "invalid variant id: " + v));
                        }
                    }
                }
            }
            case DEFENSE_BONUS_CONDITION -> {
                if (g.bonusCondition() == null || !g.bonusCondition().matches("[a-z][a-z0-9_]{0,47}")) {
                    issues.add(blocker("MISSING_BONUS_CONDITION", chapterId, gid,
                            "DEFENSE_BONUS_CONDITION requires a bonusCondition id"));
                }
                if (g.mandatory()) {
                    issues.add(blocker("BONUS_CONDITION_NOT_OPTIONAL", chapterId, gid,
                            "DEFENSE_BONUS_CONDITION must be an optional goal"));
                }
            }
            case ADAPTER_ONE_OF_GROUP -> {
                validateOneOfGroup(ch, g, globalIds, issues);
            }
            case P1_REGION_STATE_CHECK -> {
                if (g.requiredStates().isEmpty()) {
                    issues.add(blocker("MISSING_REQUIRED_STATES", chapterId, gid, "P1_REGION_STATE_CHECK requires requiredStates"));
                }
                for (String st : g.requiredStates()) {
                    if (!P1_REGION_STATES.contains(st)) {
                        issues.add(blocker("UNKNOWN_P1_STATE", chapterId, gid, "unknown P1 region state: " + st));
                    }
                }
                if (!g.has("noDirectSetState") || !FullSeasonJson.reqBoolean(g.raw(), "noDirectSetState", "goal")) {
                    issues.add(blocker("P1_DIRECT_STATE_FORBIDDEN", chapterId, gid,
                            "P1_REGION_STATE_CHECK must set noDirectSetState=true"));
                }
                if (!g.has("noDuplicateItemDebit") || !FullSeasonJson.reqBoolean(g.raw(), "noDuplicateItemDebit", "goal")) {
                    issues.add(blocker("P1_DUPLICATE_DEBIT_FORBIDDEN", chapterId, gid,
                            "P1_REGION_STATE_CHECK must set noDuplicateItemDebit=true"));
                }
            }
            case BOAT_ROUTE_RUN -> {
                if (g.siteRefs().isEmpty()) {
                    issues.add(blocker("MISSING_SITE_REF", chapterId, gid, "BOAT_ROUTE_RUN requires route siteRefs"));
                }
                if (!g.filter("requireRealWater")) {
                    issues.add(blocker("UNREALISTIC_BOAT_ROUTE", chapterId, gid, "BOAT_ROUTE_RUN must require real water"));
                }
                if (g.has("allowBlockShips") && FullSeasonJson.reqBoolean(g.raw(), "allowBlockShips", "goal")) {
                    issues.add(blocker("UNREALISTIC_BOAT_ROUTE", chapterId, gid, "BOAT_ROUTE_RUN must not allow block ships"));
                }
                if (g.has("allowBoatSwap") && FullSeasonJson.reqBoolean(g.raw(), "allowBoatSwap", "goal")) {
                    issues.add(blocker("UNREALISTIC_BOAT_ROUTE", chapterId, gid, "BOAT_ROUTE_RUN must not allow boat swaps"));
                }
                if (!g.filter("disallowCoordCouponShortcut")) {
                    issues.add(blocker("MISSING_SHORTCUT_GUARD", chapterId, gid, "BOAT_ROUTE_RUN must disallow coordinate coupon shortcut"));
                }
                if (!g.hideBeforeDiscovery()) {
                    issues.add(blocker("ROUTE_NOT_HIDDEN", chapterId, gid, "BOAT_ROUTE_RUN must hide before discovery"));
                }
                String ns = g.receiptNamespace();
                if (ns != null && !ns.matches("[a-z0-9_]{3,64}")) {
                    issues.add(blocker("INVALID_RECEIPT_NAMESPACE", chapterId, gid,
                            "BOAT_ROUTE_RUN receiptNamespace must match [a-z0-9_]{3,64}, got '" + ns + "'"));
                }
                checkTrueIfPresent(g, chapterId, "disallowReusingC8RouteReceipt", "ROUTE_RECEIPT_REUSE_FORBIDDEN",
                        "BOAT_ROUTE_RUN must not reuse the C8 route receipt", issues);
                checkTrueIfPresent(g, chapterId, "disallowReusingC8OrC12RouteReceipt", "ROUTE_RECEIPT_REUSE_FORBIDDEN",
                        "BOAT_ROUTE_RUN must not reuse C8/C12 route receipts", issues);
            }
            case VOYAGE_WATER_CHUNKS -> {
                if (g.siteRefs().isEmpty()) {
                    issues.add(blocker("MISSING_SITE_REF", chapterId, gid, "VOYAGE_WATER_CHUNKS requires route siteRefs"));
                }
                if (!g.hideBeforeDiscovery()) {
                    issues.add(blocker("ROUTE_NOT_HIDDEN", chapterId, gid, "VOYAGE_WATER_CHUNKS must hide before discovery"));
                }
            }
            case NETWORK_IO_BATCH_PROOF, ENERGY_GRID_LOAD_PROOF -> {
                if (g.siteRefs().isEmpty()) {
                    issues.add(blocker("MISSING_SITE_REF", chapterId, gid,
                            g.operationKind() + " requires the registered hub siteRef"));
                }
                if (!g.filter("noGuessedPersonalOwner")) {
                    issues.add(blocker("UNSAFE_OWNER_FABRICATION", chapterId, gid,
                            g.operationKind() + " must set noGuessedPersonalOwner=true"));
                }
            }
            default -> throw new IllegalStateException("unhandled operation " + g.operationKind());
        }
    }

    private static void validateOneOfGroup(ChapterView ch, GoalView g, Set<String> globalIds, List<ValidationIssue> issues) {
        int chapterId = ch.chapterId();
        String gid = g.goalId();
        List<GoalView> tracks = g.oneOfTracks();
        if (tracks.size() < 2) {
            issues.add(blocker("INVALID_ONE_OF_GROUP", chapterId, gid, "ADAPTER_ONE_OF_GROUP requires at least 2 tracks"));
        }
        boolean hasMed = false;
        boolean hasKill = false;
        for (GoalView tr : tracks) {
            if (!tr.id().matches("[a-z0-9_]{1,48}")) {
                issues.add(blocker("INVALID_GOAL_ID", chapterId, tr.id(), "trackId must match [a-z0-9_]{1,48}"));
            }
            if (!globalIds.add(tr.id())) {
                issues.add(blocker("DUPLICATE_GOAL_ID", chapterId, tr.id(), "duplicate global track id"));
            }
            int credit = FullSeasonJson.reqInt(tr.raw(), "creditPerEvent", "track");
            int maxEvents = FullSeasonJson.reqInt(tr.raw(), "maxEvents", "track");
            int maxWeight = FullSeasonJson.reqInt(tr.raw(), "maxWeightPoints", "track");
            if (credit <= 0 || maxEvents <= 0) {
                issues.add(blocker("INVALID_TRACK_SHAPE", chapterId, tr.id(),
                        "creditPerEvent and maxEvents must be > 0"));
            }
            if (credit * maxEvents != g.target()) {
                issues.add(blocker("ONE_OF_NORMALIZATION_MISMATCH", chapterId, tr.id(),
                        "creditPerEvent*maxEvents=" + (credit * maxEvents) + " != group target " + g.target()));
            }
            if (maxWeight != g.weightPct()) {
                issues.add(blocker("ONE_OF_CAP_MISMATCH", chapterId, tr.id(),
                        "maxWeightPoints " + maxWeight + " != group weight " + g.weightPct()));
            }
            switch (tr.operationKind()) {
                case MEDICAL_EFFECTIVE_USE -> {
                    hasMed = true;
                    if (credit != HYBRID_MEDICAL_CREDIT) {
                        issues.add(blocker("INVALID_HYBRID_RESCUE_SHAPE", chapterId, tr.id(),
                                "medical track creditPerEvent must be " + HYBRID_MEDICAL_CREDIT));
                    }
                    for (String med : tr.filterList("medicines")) {
                        if (!KNOWN_MEDICINE_IDS.contains(med)) {
                            issues.add(blocker("UNKNOWN_MEDICINE_ID", chapterId, tr.id(), "unknown medicine id: " + med));
                        }
                    }
                    if (tr.filterList("medicines").isEmpty()) {
                        issues.add(blocker("MISSING_MEDICINES", chapterId, tr.id(), "medical track requires medicines"));
                    }
                    if (tr.has("noSelfHarm") && !FullSeasonJson.reqBoolean(tr.raw(), "noSelfHarm", "track")) {
                        issues.add(blocker("SELF_HARM_TRACK", chapterId, tr.id(),
                                "medical track must set noSelfHarm=true (no forced deliberate infection)"));
                    }
                }
                case VALID_COMBAT_KILL -> {
                    hasKill = true;
                    if (credit != HYBRID_KILL_CREDIT) {
                        issues.add(blocker("INVALID_HYBRID_RESCUE_SHAPE", chapterId, tr.id(),
                                "kill track creditPerEvent must be " + HYBRID_KILL_CREDIT));
                    }
                    if (!tr.filter("requirePlayerDamage") || !tr.filter("excludeAutomatedDeath")
                            || !tr.filter("excludeDefenseEventMobs") || !tr.filter("requireManagedZombie")
                            || !tr.filter("excludeTurnedZombie")) {
                        issues.add(blocker("WEAK_COMBAT_FILTERS", chapterId, tr.id(),
                                "kill track must require player damage on managed zombies and exclude automated/defense/turned deaths"));
                    }
                }
                default -> issues.add(blocker("INVALID_HYBRID_RESCUE_SHAPE", chapterId, tr.id(),
                        "unsupported track operationKind: " + tr.operationKind()));
            }
        }
        if (g.target() != HYBRID_RESCUE_TARGET || !hasMed || !hasKill) {
            issues.add(blocker("INVALID_HYBRID_RESCUE_SHAPE", chapterId, gid,
                    "one-of group requires target=" + HYBRID_RESCUE_TARGET
                            + " with one MEDICAL_EFFECTIVE_USE track and one VALID_COMBAT_KILL track"));
        }
    }

    private static void checkMaterial(String material, int chapterId, String gid, String field, List<ValidationIssue> issues) {
        if (!material.matches("[A-Z][A-Z0-9_]{1,63}")) {
            issues.add(blocker("INVALID_MATERIAL_ID", chapterId, gid, field + " must be an uppercase material id: " + material));
            return;
        }
        if (material.startsWith("SLIMEFUN_") || material.startsWith("SF_")) {
            issues.add(blocker("NON_VANILLA_MATERIAL", chapterId, gid, field + " must be a vanilla material: " + material));
            return;
        }
        if (!KNOWN_GOAL_MATERIALS.contains(material)) {
            issues.add(warning("UNVERIFIED_MATERIAL_ID", chapterId, field + " not in known vanilla list (verify): " + material));
        }
    }

    // ------------------------------------------------------------------ rewards

    private static void validateRewards(FullSeasonManifest m, ChapterView ch, Set<String> globalChoiceIds,
                                        List<ValidationIssue> issues) {
        int chapterId = ch.chapterId();
        Map<String, Object> rd = ch.rewardDefinition();
        String rp = ch.path() + ".rewardDefinition";
        Map<String, Integer> shared = FullSeasonJson.optIntMap(rd, "sharedPool", rp);
        if (shared.isEmpty()) {
            issues.add(blocker("EMPTY_SHARED_POOL", chapterId, "-", "sharedPool must not be empty"));
        }
        for (var e : shared.entrySet()) {
            if (DEPRECATED.contains(e.getKey())) {
                issues.add(blocker("DEPRECATED_REWARD_ALIAS", chapterId, "sharedPool", "deprecated alias: " + e.getKey()));
            } else if (!VANILLA_REWARD_MATERIALS.contains(e.getKey())) {
                issues.add(blocker("NON_VANILLA_IN_SHARED_POOL", chapterId, "sharedPool",
                        "sharedPool may only contain vanilla materials, got " + e.getKey()));
            }
            if (e.getValue() <= 0) {
                issues.add(blocker("INVALID_REWARD_QTY", chapterId, "sharedPool", "non-positive qty for " + e.getKey()));
            }
        }
        String memento = FullSeasonJson.reqString(rd, "guaranteedMementoId", rp);
        RewardCatalogEntry memEntry = m.rewardCatalog().get(memento);
        if (memEntry == null || memEntry.kind() != RewardKind.TYPED_MEMENTO) {
            issues.add(blocker("UNKNOWN_MEMENTO_ID", chapterId, "memento",
                    "guaranteedMementoId must be a TYPED_MEMENTO in typedRewardCatalog: " + memento));
        }
        validateChoices(m, chapterId, "tier10", FullSeasonJson.reqArray(rd, "tier10Choices", rp), 10, memento,
                globalChoiceIds, issues);
        validateChoices(m, chapterId, "tier35", FullSeasonJson.reqArray(rd, "tier35Choices", rp), 35, memento,
                globalChoiceIds, issues);
        if (!FullSeasonJson.reqBoolean(rd, "oneTierChoiceOnly", rp)) {
            issues.add(blocker("INVALID_CHOICE_POLICY", chapterId, "rewardPool",
                    "tier10/tier35 choices must be mutually exclusive (oneTierChoiceOnly=true)"));
        }
        if (!FullSeasonJson.reqBoolean(rd, "noCouponHoldingCap", rp)) {
            issues.add(blocker("INVALID_COUPON_POLICY", chapterId, "rewardPool",
                    "TPA cooldown coupon must have no holding cap"));
        }
        for (var attachedKey : List.of("tier10AttachedEntitlements", "tier35AttachedEntitlements")) {
            if (!rd.containsKey(attachedKey)) continue;
            Map<String, Integer> attached = FullSeasonJson.optIntMap(rd, attachedKey, rp);
            int expected = attachedKey.startsWith("tier10")
                    ? TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS
                    : TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS;
            if (attached.size() != 1
                    || !attached.containsKey(TypedChapterRewardModels.ATTACHED_COUPON_KEY)
                    || attached.get(TypedChapterRewardModels.ATTACHED_COUPON_KEY) != expected) {
                issues.add(blocker("INVALID_ATTACHED_ENTITLEMENTS", chapterId, "rewardPool",
                        attachedKey + " must be exactly {" + TypedChapterRewardModels.ATTACHED_COUPON_KEY
                                + ": " + expected + "}, got " + attached));
            }
        }
        Map<String, Object> rank = FullSeasonJson.optObject(rd, "eraRankCoordCouponPolicy", rp);
        boolean eraEnd = chapterId % 4 == 0;
        if (eraEnd) {
            if (rank == null
                    || FullSeasonJson.reqInt(rank, "rank1", rp) != 3
                    || FullSeasonJson.reqInt(rank, "rank2", rp) != 1
                    || FullSeasonJson.reqInt(rank, "rank3", rp) != 1
                    || FullSeasonJson.reqBoolean(rank, "fillEmptyRanks", rp)) {
                issues.add(blocker("INVALID_ERA_RANK_POOL", chapterId, "eraRankCoordCouponPolicy",
                        "era-end chapter must define top-3 coord coupon 3/1/1 with fillEmptyRanks=false"));
            }
        } else if (rank != null) {
            issues.add(blocker("UNEXPECTED_ERA_RANK_POOL", chapterId, "eraRankCoordCouponPolicy",
                    "era rank coupon policy is only allowed on C4/C8/C12/C16"));
        }
    }

    private static void validateChoices(FullSeasonManifest m, int chapterId, String tier, List<Object> arr,
                                        int expectedMinScore, String memento, Set<String> globalChoiceIds,
                                        List<ValidationIssue> issues) {
        if (arr.isEmpty()) {
            issues.add(blocker("EMPTY_CHOICE_TIER", chapterId, tier, tier + " must not be empty"));
            return;
        }
        for (int i = 0; i < arr.size(); i++) {
            String cp = "$.chapters[" + (chapterId - 1) + "].rewardDefinition." + tier + "Choices[" + i + "]";
            Map<String, Object> co = FullSeasonJson.asObject(arr.get(i), cp);
            String choiceId = FullSeasonJson.reqString(co, "choiceId", cp);
            if (!choiceId.matches("[a-z0-9_]{1,48}")) {
                issues.add(blocker("INVALID_CHOICE_ID", chapterId, choiceId, "choiceId must match [a-z0-9_]{1,48}"));
            }
            if (!globalChoiceIds.add(choiceId)) {
                issues.add(blocker("DUPLICATE_CHOICE_ID", chapterId, choiceId, "duplicate global reward choiceId"));
            }
            if (FullSeasonJson.reqInt(co, "tierMinScore", cp) != expectedMinScore) {
                issues.add(blocker("INVALID_CHOICE_MIN_SCORE", chapterId, choiceId,
                        "expected minScore " + expectedMinScore + " got " + FullSeasonJson.reqInt(co, "tierMinScore", cp)));
            }
            Map<String, Integer> rewards = FullSeasonJson.optIntMap(co, "rewards", cp);
            if (rewards.isEmpty()) {
                issues.add(blocker("EMPTY_CHOICE_REWARD", chapterId, choiceId, "choice option has empty rewards"));
            }
            for (var e : rewards.entrySet()) {
                String key = e.getKey();
                if (DEPRECATED.contains(key)) {
                    issues.add(blocker("DEPRECATED_REWARD_ALIAS", chapterId, choiceId, "deprecated alias: " + key));
                } else if (!VANILLA_REWARD_MATERIALS.contains(key) && !m.rewardCatalog().containsKey(key)) {
                    issues.add(blocker("UNKNOWN_REWARD_KEY", chapterId, choiceId,
                            "reward key is neither vanilla material nor typed catalog entry: " + key));
                }
                if (e.getValue() <= 0) {
                    issues.add(blocker("INVALID_REWARD_QTY", chapterId, choiceId, "non-positive qty for " + key));
                }
                if (key.equals(memento)) {
                    issues.add(blocker("DUPLICATE_GUARANTEED_MEMENTO_IN_CHOICE", chapterId, choiceId,
                            "choice must not repeat the guaranteed memento " + memento));
                }
            }
        }
    }

    // ------------------------------------------------------------------ dependencies & lease ordering

    private static void validateDependencies(FullSeasonManifest m, List<ValidationIssue> issues) {
        Map<String, List<String>> edges = new HashMap<>();
        for (ChapterView ch : m.chapters()) {
            int chapterId = ch.chapterId();
            for (GoalView g : ch.goals()) {
                String gid = g.goalId();
                edges.computeIfAbsent(gid, k -> new ArrayList<>());
                for (String dep : g.requiresCompletedGoalIds()) {
                    if (dep.equals(gid)) {
                        issues.add(blocker("SELF_DEPENDENCY", chapterId, gid, "goal requires itself"));
                        continue;
                    }
                    GoalLocation loc = FullSeasonModels.locateGoal(m, dep).orElse(null);
                    if (loc == null) {
                        issues.add(blocker("MISSING_DEPENDENCY", chapterId, gid, "requiresCompletedGoalIds target missing: " + dep));
                        continue;
                    }
                    if (loc.chapterIndex() != ch.index()) {
                        issues.add(blocker("CROSS_CHAPTER_DEPENDENCY", chapterId, gid,
                                "same-stage prerequisites must live in the same chapter: " + dep));
                        continue;
                    }
                    GoalView d = loc.goal();
                    if (d.stageIndex() > g.stageIndex()) {
                        issues.add(blocker("STAGE_ORDER_VIOLATION", chapterId, gid,
                                "prerequisite " + dep + " is in a later stage (" + d.stageIndex() + " > " + g.stageIndex() + ")"));
                    }
                    if (g.mandatory() && !d.mandatory()) {
                        issues.add(blocker("MANDATORY_DEPENDS_ON_OPTIONAL", chapterId, gid,
                                "mandatory goal must not depend on optional goal " + dep));
                    }
                    edges.computeIfAbsent(dep, k -> new ArrayList<>()).add(gid);
                }
                for (String other : g.forbidSimultaneousLeaseWith()) {
                    GoalLocation loc = FullSeasonModels.locateGoal(m, other).orElse(null);
                    if (loc == null) {
                        issues.add(blocker("MISSING_LEASE_MUTEX_TARGET", chapterId, gid,
                                "forbidSimultaneousLeaseWith target missing: " + other));
                        continue;
                    }
                    if (loc.chapterIndex() != ch.index()) {
                        issues.add(blocker("CROSS_CHAPTER_LEASE_MUTEX", chapterId, gid,
                                "lease mutual exclusion must be intra-chapter: " + other));
                        continue;
                    }
                    if (!g.holdsLease()) {
                        issues.add(blocker("LEASE_MUTEX_WITHOUT_LEASE", chapterId, gid,
                                "forbidSimultaneousLeaseWith requires a lease-holding goal"));
                    }
                    if (!loc.goal().holdsLease()) {
                        issues.add(blocker("LEASE_MUTEX_WITHOUT_LEASE", chapterId, gid,
                                "lease mutex target does not hold a lease: " + other));
                    }
                    if (!g.requiresCompletedGoalIds().contains(other)) {
                        issues.add(blocker("LEASE_MUTEX_WITHOUT_ORDERING", chapterId, gid,
                                "lease mutex must be paired with requiresCompletedGoalIds ordering: " + other));
                    }
                }
                if (g.releasesLeaseBeforeNextGoal()) {
                    if (!g.holdsLease()) {
                        issues.add(blocker("LEASE_RELEASE_WITHOUT_LEASE", chapterId, gid,
                                "releasesLeaseBeforeNextGoal requires a lease-holding goal"));
                    }
                    boolean ordered = false;
                    for (GoalView s : ch.goals()) {
                        if (s.forbidSimultaneousLeaseWith().contains(gid)) {
                            if (s.requiresCompletedGoalIds().contains(gid) && s.stageIndex() >= g.stageIndex()) {
                                edges.computeIfAbsent(gid, k -> new ArrayList<>()).add(s.goalId());
                                ordered = true;
                            } else {
                                issues.add(blocker("LEASE_RELEASE_WITHOUT_ORDERED_SUCCESSOR", chapterId, gid,
                                        "successor " + s.goalId() + " forbids simultaneous lease but does not require "
                                                + gid + " in order"));
                            }
                        }
                    }
                    if (!ordered) {
                        issues.add(blocker("LEASE_RELEASE_WITHOUT_SUCCESSOR", chapterId, gid,
                                "no same-chapter successor forbids simultaneous lease with " + gid));
                    }
                }
            }
        }
        // Cycle detection over requires + lease-release ordering edges.
        Map<String, Integer> state = new HashMap<>();
        List<String> cycle = new ArrayList<>();
        for (String start : new TreeSet<>(edges.keySet())) {
            if (state.getOrDefault(start, 0) != 0) continue;
            if (dfs(start, edges, state, new ArrayDeque<>(), cycle)) {
                issues.add(blocker("DEPENDENCY_CYCLE", 0, cycle.isEmpty() ? start : cycle.get(cycle.size() - 1),
                        "dependency / lease ordering cycle: " + String.join(" -> ", cycle)));
                break;
            }
        }
    }

    private static boolean dfs(String node, Map<String, List<String>> edges, Map<String, Integer> state,
                               ArrayDeque<String> stack, List<String> cycleOut) {
        int s = state.getOrDefault(node, 0);
        if (s == 2) return false;
        if (s == 1) {
            // reconstruct cycle from stack
            boolean inCycle = false;
            for (String n : stack) {
                if (n.equals(node)) inCycle = true;
                if (inCycle) cycleOut.add(n);
            }
            cycleOut.add(node);
            return true;
        }
        state.put(node, 1);
        stack.push(node);
        for (String next : edges.getOrDefault(node, List.of())) {
            if (dfs(next, edges, state, stack, cycleOut)) return true;
        }
        stack.pop();
        state.put(node, 2);
        return false;
    }

    // ------------------------------------------------------------------ chapter policies (C8 / C12 / C16)

    private static void validateChapterPolicies(FullSeasonManifest m, List<ValidationIssue> issues) {
        Set<String> milestonesByChapter = new HashSet<>();
        for (ChapterView ch : m.chapters()) {
            int chapterId = ch.chapterId();
            for (GoalView g : ch.goals()) {
                if (g.milestoneEffect() != null) milestonesByChapter.add(chapterId + "|" + g.milestoneEffect());
            }
            Map<String, Object> p1 = ch.p1OldSignalStationBinding();
            if (p1 != null) {
                String bp = ch.path() + ".p1OldSignalStationBinding";
                if (chapterId != 8) {
                    issues.add(blocker("P1_BINDING_MISPLACED", chapterId, "-",
                            "p1OldSignalStationBinding is only allowed on chapter 8"));
                }
                if (!"old_signal_station".equals(p1.get("regionId"))) {
                    issues.add(blocker("P1_BINDING_REGION_MISMATCH", chapterId, "-", "regionId must be old_signal_station"));
                }
                if (!"RESTORED".equals(p1.get("targetState"))) {
                    issues.add(blocker("P1_BINDING_TARGET_STATE", chapterId, "-", "targetState must be RESTORED"));
                }
                expectFlag(p1, "noDirectSetState", true, "P1_DIRECT_STATE_FORBIDDEN", chapterId, bp, issues);
                expectFlag(p1, "noDuplicateItemDebit", true, "P1_DUPLICATE_DEBIT_FORBIDDEN", chapterId, bp, issues);
                expectFlag(p1, "noDuplicateLegacyReward", true, "P1_DUPLICATE_REWARD_FORBIDDEN", chapterId, bp, issues);
                expectFlag(p1, "preserveLegacyDailySupplyPool", true, "P1_LEGACY_POOL_VIOLATION", chapterId, bp, issues);
                expectFlag(p1, "stackDailySupplyOnCompletion", false, "P1_LEGACY_POOL_VIOLATION", chapterId, bp, issues);
                expectFlag(p1, "hideHiddenLandmarksBeforeDiscovery", true, "P1_HIDDEN_LANDMARK_VIOLATION", chapterId, bp, issues);
                Map<String, Object> center = FullSeasonJson.optObject(p1, "center", bp);
                if (center == null || !FullSeasonModels.REQUIRED_WORLD_NAME.equals(center.get("worldName"))) {
                    issues.add(blocker("P1_BINDING_CENTER_INVALID", chapterId, "-", "center.worldName must be wasteland"));
                }
                Object milestone = p1.get("newSeasonMilestone");
                if (!(milestone instanceof String ms) || !milestonesByChapter.contains(chapterId + "|" + ms)) {
                    issues.add(blocker("P1_BINDING_MILESTONE_MISMATCH", chapterId, "-",
                            "newSeasonMilestone must match a milestoneEffect of chapter 8"));
                }
                if (!Boolean.TRUE.equals(p1.get("unlocksPublicRouteNode"))) {
                    issues.add(blocker("P1_BINDING_ROUTE_LOCKED", chapterId, "-", "unlocksPublicRouteNode must be true"));
                }
            }
            Map<String, Object> route = ch.p1RouteReusePolicy();
            if (route != null) {
                String rp = ch.path() + ".p1RouteReusePolicy";
                if (chapterId != 12) {
                    issues.add(blocker("ROUTE_REUSE_POLICY_MISPLACED", chapterId, "-",
                            "p1RouteReusePolicy is only allowed on chapter 12"));
                }
                expectFlag(route, "requireIndependentNewNodes", true, "ROUTE_REUSE_POLICY_VIOLATION", chapterId, rp, issues);
                expectFlag(route, "requireIndependentChapterReceipt", true, "ROUTE_REUSE_POLICY_VIOLATION", chapterId, rp, issues);
                expectFlag(route, "disallowReusingC8RouteReceipt", true, "ROUTE_REUSE_POLICY_VIOLATION", chapterId, rp, issues);
                expectFlag(route, "noDuplicateC8DebitOrReward", true, "ROUTE_REUSE_POLICY_VIOLATION", chapterId, rp, issues);
                Object ns = route.get("receiptNamespace");
                boolean matched = false;
                for (GoalView g : ch.goals()) {
                    if (g.receiptNamespace() != null && g.receiptNamespace().equals(ns)) matched = true;
                }
                if (!(ns instanceof String) || !matched) {
                    issues.add(blocker("ROUTE_REUSE_NAMESPACE_MISMATCH", chapterId, "-",
                            "p1RouteReusePolicy.receiptNamespace must equal a chapter-12 goal receiptNamespace"));
                }
            }
            Map<String, Object> finale = ch.seasonFinalePolicy();
            if (finale != null) {
                String fp = ch.path() + ".seasonFinalePolicy";
                if (chapterId != 16) {
                    issues.add(blocker("FINALE_POLICY_MISPLACED", chapterId, "-",
                            "seasonFinalePolicy is only allowed on chapter 16"));
                }
                if (FullSeasonJson.reqInt(finale, "finalEraIndex", fp) != 3) {
                    issues.add(blocker("FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN", chapterId, "-", "finalEraIndex must be 3"));
                }
                if (FullSeasonJson.reqInt(finale, "finalDifficultyIndex", fp) != FullSeasonModels.FINAL_DIFFICULTY_INDEX) {
                    issues.add(blocker("FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN", chapterId, "-", "finalDifficultyIndex must be 3"));
                }
                expectFlag(finale, "noFifthDifficulty", true, "FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN", chapterId, fp, issues);
                expectFlag(finale, "noFifthEra", true, "FIFTH_ERA_OR_DIFFICULTY_FORBIDDEN", chapterId, fp, issues);
                expectFlag(finale, "sequentialSingleLeasePhases", true, "FINALE_PHASES_NOT_SEQUENTIAL", chapterId, fp, issues);
                Object monument = finale.get("permanentMonumentMilestone");
                if (!(monument instanceof String ms) || !milestonesByChapter.contains(chapterId + "|" + ms)) {
                    issues.add(blocker("FINALE_MILESTONE_MISMATCH", chapterId, "-",
                            "permanentMonumentMilestone must match a milestoneEffect of chapter 16"));
                }
                boolean hasRelease = ch.goals().stream().anyMatch(GoalView::releasesLeaseBeforeNextGoal);
                boolean hasMutex = ch.goals().stream().anyMatch(g -> !g.forbidSimultaneousLeaseWith().isEmpty());
                if (!hasRelease || !hasMutex) {
                    issues.add(blocker("FINALE_PHASES_NOT_SEQUENTIAL", chapterId, "-",
                            "chapter 16 needs machine-readable sequential lease phases (release + forbid)"));
                }
            }
        }
    }

    private static void expectFlag(Map<String, Object> obj, String key, boolean expected, String code, int chapterId,
                                   String path, List<ValidationIssue> issues) {
        if (!obj.containsKey(key)) {
            issues.add(blocker(code, chapterId, "-", "missing required flag " + path + "." + key));
            return;
        }
        Object v = obj.get(key);
        if (!(v instanceof Boolean b) || b != expected) {
            issues.add(blocker(code, chapterId, "-", path + "." + key + " must be " + expected + ", got " + v));
        }
    }

    // ------------------------------------------------------------------ signatures

    /** All semantic inputs of one chapter: chapter subtree, referenced sites, catalog, policies, manifest ids. */
    private static Map<String, Object> chapterSignatureInput(FullSeasonManifest m, ChapterView ch) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("format", FullSeasonModels.FROZEN_SIGNATURE_FORMAT);
        input.put("seasonId", m.seasonId());
        input.put("schemaVersion", FullSeasonModels.num(m.schemaVersion()));
        input.put("manifestVersion", m.manifestVersion());
        input.put("worldName", m.worldName());
        input.put("chapterId", FullSeasonModels.num(ch.chapterId()));
        input.put("chapter", ch.raw());
        Map<String, Object> sites = new TreeMap<>();
        for (GoalView g : ch.goals()) {
            for (String refId : g.siteRefs()) {
                SiteEntry s = m.siteRegistry().get(refId);
                if (s != null) sites.put(refId, s.raw());
            }
        }
        input.put("relevantSites", sites);
        Map<String, Object> catalogRaw = new TreeMap<>();
        for (var e : m.rewardCatalog().entrySet()) catalogRaw.put(e.getKey(), e.getValue().raw());
        input.put("typedRewardCatalog", catalogRaw);
        input.put("policyRefs", m.policyRefs());
        return input;
    }

    public static String chapterSignature(FullSeasonManifest m, ChapterView ch) {
        return FullSeasonJson.sha256Hex(FullSeasonJson.canonicalize(chapterSignatureInput(m, ch)));
    }

    // ------------------------------------------------------------------ issue helpers

    private static ValidationIssue blocker(String code, int chapterId, String goalId, String message) {
        return new ValidationIssue(IssueSeverity.BLOCKER, code, chapterId, goalId, message);
    }

    private static ValidationIssue warning(String code, int chapterId, String message) {
        return new ValidationIssue(IssueSeverity.WARNING, code, chapterId, "-", message);
    }

    // ------------------------------------------------------------------ deterministic export

    /** Deterministic JSON review export (never contains player data; purely derived from the manifest). */
    public static String exportSummaryJson(CompileResult result) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("{\n");
        sb.append("  \"seasonId\": ").append(FullSeasonJson.quote(result.manifest().seasonId())).append(",\n");
        sb.append("  \"schemaVersion\": ").append(result.manifest().schemaVersion()).append(",\n");
        sb.append("  \"manifestVersion\": ").append(FullSeasonJson.quote(result.manifest().manifestVersion())).append(",\n");
        sb.append("  \"mode\": ").append(FullSeasonJson.quote(result.manifest().mode())).append(",\n");
        sb.append("  \"activationAllowed\": false,\n");
        sb.append("  \"manifestSignature\": ").append(FullSeasonJson.quote(result.manifestSignature())).append(",\n");
        sb.append("  \"signatureFormat\": ").append(FullSeasonJson.quote(FullSeasonModels.FROZEN_SIGNATURE_FORMAT)).append(",\n");
        sb.append("  \"blockerCount\": ").append(result.blockers().size()).append(",\n");
        sb.append("  \"warningCount\": ").append(result.warnings().size()).append(",\n");
        sb.append("  \"expectedCandidateBlockerCount\": ").append(result.blockers().size() - result.structuralDefects().size()).append(",\n");
        sb.append("  \"structuralDefectCount\": ").append(result.structuralDefects().size()).append(",\n");
        sb.append("  \"pendingNativeOperatorKinds\": ").append(stringArray(result.pendingNativeOperatorKinds())).append(",\n");
        sb.append("  \"pendingNativeGoalCount\": ").append(result.pendingNativeGoals().size()).append(",\n");
        sb.append("  \"pendingNativeGoals\": ").append(stringArray(result.pendingNativeGoals())).append(",\n");
        sb.append("  \"chapters\": [\n");
        int ci = 0;
        for (var e : result.chapters().entrySet()) {
            CompiledChapter c = e.getValue();
            sb.append("    {\"chapterId\": ").append(c.chapterId())
                    .append(", \"era\": ").append(c.era())
                    .append(", \"chapterCode\": ").append(FullSeasonJson.quote(c.chapterCode()))
                    .append(", \"structuralDefectFree\": ").append(c.structuralDefectFree())
                    .append(", \"pendingNativeGoalIds\": ").append(stringArray(c.pendingNativeGoalIds()))
                    .append(", \"contentSignature\": ").append(FullSeasonJson.quote(c.contentSignature()))
                    .append('}').append(++ci < result.chapters().size() ? ",\n" : "\n");
        }
        sb.append("  ],\n");
        sb.append("  \"issues\": [\n");
        List<ValidationIssue> sorted = new ArrayList<>(result.issues());
        sorted.sort((a, b) -> {
            int c = Integer.compare(a.chapterId(), b.chapterId());
            if (c != 0) return c;
            c = a.code().compareTo(b.code());
            if (c != 0) return c;
            return String.valueOf(a.goalId()).compareTo(String.valueOf(b.goalId()));
        });
        for (int i = 0; i < sorted.size(); i++) {
            ValidationIssue is = sorted.get(i);
            sb.append("    {\"severity\": ").append(FullSeasonJson.quote(is.severity().name()))
                    .append(", \"code\": ").append(FullSeasonJson.quote(is.code()))
                    .append(", \"chapterId\": ").append(is.chapterId())
                    .append(", \"goalId\": ").append(FullSeasonJson.quote(is.goalId() == null ? "-" : is.goalId()))
                    .append(", \"message\": ").append(FullSeasonJson.quote(is.message()))
                    .append('}').append(i + 1 < sorted.size() ? ",\n" : "\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String stringArray(Iterable<String> values) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String v : values) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(FullSeasonJson.quote(v));
        }
        return sb.append(']').toString();
    }
}
