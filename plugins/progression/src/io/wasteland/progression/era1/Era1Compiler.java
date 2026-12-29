package io.wasteland.progression.era1;

import static io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.SeasonModels;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import io.wasteland.progression.season.TypedChapterRewardModels;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Strict deterministic validator and compiler from Era1Manifest -> FrozenChapterRules + contentSignature.
 *
 * Zero mutations to SeasonLedger or production files.
 * Production activation is blocked whenever ANY ValidationIssue has severity BLOCKER.
 */
public final class Era1Compiler {
    private Era1Compiler() {}

    public static CompiledEra1Bundle compile(Era1Manifest manifest) {
        Objects.requireNonNull(manifest, "manifest");
        List<ValidationIssue> issues = new ArrayList<>();
        Set<String> globalGoalIds = new HashSet<>();
        Set<String> globalChoiceIds = new HashSet<>();
        Map<Integer, CompiledChapterBundle> compiled = new TreeMap<>();

        if (manifest.chapters().size() != 4) {
            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_CHAPTER_COUNT",
                    0, "-", "Era I manifest must contain exactly 4 chapters (1..4), got " + manifest.chapters().size()));
        }

        List<ChapterDefinition> ordered = new ArrayList<>(manifest.chapters());
        ordered.sort(Comparator.comparingInt(ChapterDefinition::chapterId));

        for (int idx = 0; idx < ordered.size(); idx++) {
            ChapterDefinition ch = ordered.get(idx);
            int expectedChId = idx + 1;
            if (ch.chapterId() != expectedChId) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "NON_SEQUENTIAL_CHAPTER_ID",
                        ch.chapterId(), "-", "expected chapterId " + expectedChId + " got " + ch.chapterId()));
            }
            if (ch.era() != 0) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_ERA",
                        ch.chapterId(), "-", "Era I chapter must have era=0, got " + ch.era()));
            }
            List<Integer> expectedPrereqs = expectedChId == 1 ? List.of() : List.of(expectedChId - 1);
            if (!ch.prerequisites().equals(expectedPrereqs)) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_PREREQS",
                        ch.chapterId(), "-", "expected prerequisites " + expectedPrereqs + " got " + ch.prerequisites()));
            }
            if (ch.chapterId() == 4) {
                if (ch.modifiesP1OldSignalStationState()) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "P1_ISOLATION_VIOLATION",
                            4, "-", "Era I C4 must not modify P1 old_signal_station state"));
                }
                if (ch.grantsP1DailySuppliesEarly()) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "P1_ISOLATION_VIOLATION",
                            4, "-", "Era I C4 must not grant P1 daily supplies early"));
                }
            }

            // Stage count & sequential mandatory stage checks
            int stageCount = ch.stageIds().size();
            if (stageCount < 2 || stageCount > 4) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_STAGE_COUNT",
                        ch.chapterId(), "-", "chapter must have 2..4 stages, got " + stageCount));
            }
            Set<Integer> mandatoryStagesSeen = new TreeSet<>();
            int mandatoryWeightSum = 0;
            boolean chapterHasHybridBlocker = false;
            List<GoalSpec> specs = new ArrayList<>();

            for (GoalMetadata g : ch.goals()) {
                if (!globalGoalIds.add(g.goalId())) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "DUPLICATE_GOAL_ID",
                            ch.chapterId(), g.goalId(), "duplicate global goalId"));
                }
                if (!g.goalId().matches("[a-z0-9_]{1,48}")) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_GOAL_ID",
                            ch.chapterId(), g.goalId(), "goalId must match [a-z0-9_]{1,48}"));
                }
                if (g.stageIndex() < 1 || g.stageIndex() > stageCount) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_STAGE_INDEX",
                            ch.chapterId(), g.goalId(), "stageIndex " + g.stageIndex() + " outside 1.." + stageCount));
                }
                if (g.target() < 1) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_TARGET",
                            ch.chapterId(), g.goalId(), "target must be >= 1, got " + g.target()));
                }
                if (g.mandatory()) {
                    if (g.weightPct() <= 0) {
                        issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_MANDATORY_WEIGHT",
                                ch.chapterId(), g.goalId(), "mandatory goal weight must be > 0"));
                    }
                    mandatoryWeightSum += g.weightPct();
                    mandatoryStagesSeen.add(g.stageIndex());
                } else {
                    if (g.weightPct() != 0) {
                        issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_OPTIONAL_WEIGHT",
                                ch.chapterId(), g.goalId(), "optional goal weight must be 0, got " + g.weightPct()));
                    }
                }

                // Site reference checks
                for (String refId : g.siteRefs()) {
                    validateSiteRef(manifest, ch.chapterId(), g.goalId(), refId, issues);
                }

                // Operation-specific semantic checks
                switch (g.operationKind()) {
                    case DELIVER -> {
                        if (g.itemMaterial() == null || !KNOWN_VANILLA_ITEM_MATERIALS.contains(g.itemMaterial())) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_MATERIAL",
                                    ch.chapterId(), g.goalId(), "unknown DELIVER itemMaterial: " + g.itemMaterial()));
                        }
                        if (!g.facilityComponents().isEmpty()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_DELIVER_SHAPE",
                                    ch.chapterId(), g.goalId(), "DELIVER must specify exactly one itemMaterial, not facilityComponents"));
                        }
                    }
                    case PLACE_IN_REGISTERED_ZONE -> {
                        if (g.itemMaterial() == null || !KNOWN_VANILLA_ITEM_MATERIALS.contains(g.itemMaterial())) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_MATERIAL",
                                    ch.chapterId(), g.goalId(), "unknown PLACE itemMaterial: " + g.itemMaterial()));
                        }
                        if (g.siteRefs().isEmpty()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_SITE_REF",
                                    ch.chapterId(), g.goalId(), "PLACE_IN_REGISTERED_ZONE requires a registered zone siteRef"));
                        }
                    }
                    case MATURE_CROP_HARVEST -> {
                        if (g.blockMaterial() == null || !KNOWN_CROP_BLOCK_MATERIALS.contains(g.blockMaterial())) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_CROP_BLOCK",
                                    ch.chapterId(), g.goalId(), "unknown crop blockMaterial: " + g.blockMaterial()));
                        }
                        if (g.itemMaterial() == null || !KNOWN_VANILLA_ITEM_MATERIALS.contains(g.itemMaterial())) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_CROP_ITEM",
                                    ch.chapterId(), g.goalId(), "unknown crop itemMaterial: " + g.itemMaterial()));
                        }
                        if (!g.filters().requireFullGrowthAge()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_CROP_AGE_FILTER",
                                    ch.chapterId(), g.goalId(), "MATURE_CROP_HARVEST must require full growth age"));
                        }
                    }
                    case FACILITY_VERIFY -> {
                        if (g.facilityComponents().isEmpty()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_FACILITY_COMPONENTS",
                                    ch.chapterId(), g.goalId(), "FACILITY_VERIFY has no components defined (gated for site survey)"));
                        } else {
                            for (var e : g.facilityComponents().entrySet()) {
                                if (!KNOWN_FACILITY_BLOCK_MATERIALS.contains(e.getKey()) || e.getValue() <= 0) {
                                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_FACILITY_COMPONENT",
                                            ch.chapterId(), g.goalId(), "invalid facility component: " + e.getKey() + ":" + e.getValue()));
                                }
                            }
                        }
                        if (!g.filters().verifyAllAtomicReadOnly()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "NON_ATOMIC_FACILITY_VERIFY",
                                    ch.chapterId(), g.goalId(), "FACILITY_VERIFY must set verifyAllAtomicReadOnly=true"));
                        }
                        if (g.siteRefs().isEmpty() && !g.filters().allowPublicOrOwnLegitCamp()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_SITE_REF",
                                    ch.chapterId(), g.goalId(), "FACILITY_VERIFY requires siteRef unless allowPublicOrOwnLegitCamp=true"));
                        }
                    }
                    case FIELD_NODE_VISIT -> {
                        if (!g.filters().disallowCoordCouponShortcut()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_SHORTCUT_GUARD",
                                    ch.chapterId(), g.goalId(), "FIELD_NODE_VISIT must disallow coord coupon shortcut"));
                        }
                        Set<String> uniqueRefs = new HashSet<>(g.siteRefs());
                        if (uniqueRefs.size() != g.target()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_RECON_NODE_COUNT",
                                    ch.chapterId(), g.goalId(), "expected " + g.target() + " unique siteRefs, got " + uniqueRefs.size()));
                        }
                    }
                    case NPC_INTERACT -> {
                        if (g.siteRefs().size() != 1) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_NPC_REF",
                                    ch.chapterId(), g.goalId(), "NPC_INTERACT must reference exactly 1 NPC siteRef"));
                        }
                        if (g.goalId().equals("c4_confirm_outpost") && Boolean.TRUE.equals(g.modifiesP1OldSignalStationState())) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "P1_ISOLATION_VIOLATION",
                                    ch.chapterId(), g.goalId(), "c4_confirm_outpost must not modify P1 old_signal_station state"));
                        }
                    }
                    case VALID_COMBAT_KILL -> {
                        if (!g.filters().requirePlayerDamage() || !g.filters().excludeAutomatedDeath() || !g.filters().excludeDefenseEventMobs()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "WEAK_COMBAT_FILTERS",
                                    ch.chapterId(), g.goalId(), "VALID_COMBAT_KILL must require player damage and exclude automated/defense deaths"));
                        }
                    }
                    case TEAM_PRODUCTION_ORDER -> {
                        if (g.slimefunMachineId() == null || g.slimefunMachineId().isBlank()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_SLIMEFUN_MACHINE",
                                    ch.chapterId(), g.goalId(), "TEAM_PRODUCTION_ORDER requires slimefunMachineId"));
                        }
                        if (!g.filters().noGuessedPersonalOwner()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNSAFE_OWNER_FABRICATION",
                                    ch.chapterId(), g.goalId(), "Async Slimefun output must set noGuessedPersonalOwner=true"));
                        }
                    }
                    case CONTROLLED_DEFENSE_EVENT -> {
                        if (g.leaseServiceRef() == null || g.leaseServiceRef().isBlank()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_LEASE_SERVICE",
                                    ch.chapterId(), g.goalId(), "CONTROLLED_DEFENSE_EVENT requires leaseServiceRef"));
                        }
                        if (g.filters().blockedByDailyStationCd() || g.filters().stackDailyRewardPool()) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "DAILY_LEASE_CONFLICT",
                                    ch.chapterId(), g.goalId(), "Mainline defense must not be blocked by daily CD or stack daily pool"));
                        }
                    }
                    case DEFENSE_BONUS_CONDITION -> {
                        if (g.goalId().equals("c4_opt_zero_core_damage") && g.stageIndex() != 3) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISATTACHED_DEFENSE_OPTIONAL",
                                    ch.chapterId(), g.goalId(), "c4_opt_zero_core_damage must attach to stage 3 (defense), got stage " + g.stageIndex()));
                        }
                    }
                    case ADAPTER_ONE_OF_GROUP -> {
                        if (g.oneOfTracks().size() < 2) {
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_ONE_OF_GROUP",
                                    ch.chapterId(), g.goalId(), "ADAPTER_ONE_OF_GROUP requires at least 2 tracks"));
                        }
                        boolean hasMedTrack = false;
                        boolean hasKillTrack = false;
                        for (OneOfTrack tr : g.oneOfTracks()) {
                            if (!globalGoalIds.add(tr.trackId())) {
                                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "DUPLICATE_GOAL_ID",
                                        ch.chapterId(), tr.trackId(), "duplicate global track/goalId"));
                            }
                            if (tr.creditPerEvent() * tr.maxEvents() != g.target()) {
                                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "ONE_OF_NORMALIZATION_MISMATCH",
                                        ch.chapterId(), tr.trackId(),
                                        "track creditPerEvent*maxEvents=" + (tr.creditPerEvent() * tr.maxEvents())
                                                + " != group target " + g.target()));
                            }
                            if (tr.maxWeightPoints() != g.weightPct()) {
                                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "ONE_OF_CAP_MISMATCH",
                                        ch.chapterId(), tr.trackId(),
                                        "track maxWeightPoints " + tr.maxWeightPoints() + " != group weight " + g.weightPct()));
                            }
                            if (tr.operationKind() == OperationKind.MEDICAL_EFFECTIVE_USE) {
                                hasMedTrack = true;
                                if (tr.creditPerEvent() != SeasonModels.HYBRID_RESCUE_MEDICAL_INCREMENT) {
                                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_HYBRID_RESCUE_SHAPE",
                                            ch.chapterId(), tr.trackId(),
                                            "medical track creditPerEvent must be " + SeasonModels.HYBRID_RESCUE_MEDICAL_INCREMENT));
                                }
                                for (String med : tr.filters().medicines()) {
                                    if (!SeasonModels.HYBRID_RESCUE_MEDICINE_IDS.contains(med)) {
                                        issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_MEDICINE_ID",
                                                ch.chapterId(), tr.trackId(), "unknown medicine id: " + med));
                                    }
                                }
                            } else if (tr.operationKind() == OperationKind.VALID_COMBAT_KILL) {
                                hasKillTrack = true;
                                if (tr.creditPerEvent() != SeasonModels.HYBRID_RESCUE_KILL_INCREMENT) {
                                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_HYBRID_RESCUE_SHAPE",
                                            ch.chapterId(), tr.trackId(),
                                            "kill track creditPerEvent must be " + SeasonModels.HYBRID_RESCUE_KILL_INCREMENT));
                                }
                            } else {
                                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_HYBRID_RESCUE_SHAPE",
                                        ch.chapterId(), tr.trackId(),
                                        "unsupported track operationKind in hybrid_rescue: " + tr.operationKind()));
                            }
                        }
                        if (g.target() != SeasonModels.HYBRID_RESCUE_TARGET || !hasMedTrack || !hasKillTrack) {
                            chapterHasHybridBlocker = true;
                            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_HYBRID_RESCUE_SHAPE",
                                    ch.chapterId(), g.goalId(),
                                    "hybrid_rescue goal requires target=" + SeasonModels.HYBRID_RESCUE_TARGET
                                            + " with MEDICAL_EFFECTIVE_USE (+16) and VALID_COMBAT_KILL (+3) tracks"));
                        }
                    }
                    case MEDICAL_EFFECTIVE_USE -> {
                        for (String med : g.filters().medicines()) {
                            if (!KNOWN_MEDICINE_IDS.contains(med)) {
                                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_MEDICINE_ID",
                                        ch.chapterId(), g.goalId(), "unknown medicine id: " + med));
                            }
                        }
                    }
                }

                boolean goalSpecOk = g.goalId().matches("[a-z0-9_]{1,48}")
                        && g.stageIndex() >= 1 && g.target() >= 1 && g.target() <= 100_000
                        && ((g.mandatory() && g.weightPct() > 0) || (!g.mandatory() && g.weightPct() == 0))
                        && (g.operationKind() != OperationKind.ADAPTER_ONE_OF_GROUP
                                || g.target() == SeasonModels.HYBRID_RESCUE_TARGET);
                if (goalSpecOk) {
                    specs.add(g.toGoalSpec());
                }
            }

            if (mandatoryWeightSum != 100) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "WEIGHT_SUM_NOT_100",
                        ch.chapterId(), "-", "mandatory weights sum to " + mandatoryWeightSum + ", must be 100"));
            }
            for (int s = 1; s <= stageCount; s++) {
                if (!mandatoryStagesSeen.contains(s)) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "EMPTY_MANDATORY_STAGE",
                            ch.chapterId(), "-", "stage " + s + " has no mandatory goals"));
                }
            }

            // Reward validation
            validateRewards(ch, globalChoiceIds, issues);

            // Build canonical per-chapter structured JSON snapshot (relevant sites only, <= 64 KiB)
            FrozenChapterContentSnapshot chapterSnap = buildFrozenChapterSnapshot(manifest, ch);
            byte[] canonicalJsonBytes = Era1JsonLoader.serializeFrozenChapterJsonBytes(chapterSnap);
            if (canonicalJsonBytes.length > SeasonModels.MAX_CHAPTER_CONTENT_BYTES) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "CONTENT_PAYLOAD_TOO_LARGE",
                        ch.chapterId(), "-",
                        "canonical per-chapter JSON exceeds " + SeasonModels.MAX_CHAPTER_CONTENT_BYTES
                                + " bytes: " + canonicalJsonBytes.length));
            }
            String contentSig = DurableCanonicalStore.sha256Hex(canonicalJsonBytes);

            Set<String> chSeen = new HashSet<>();
            boolean uniqueChIds = specs.stream().allMatch(s -> chSeen.add(s.goalId()));
            boolean prereqsOk = ch.prerequisites().stream().allMatch(pre -> pre >= 1 && pre < ch.chapterId());
            boolean canFreeze = specs.size() == ch.goals().size()
                    && uniqueChIds
                    && prereqsOk
                    && specs.stream().filter(GoalSpec::mandatory).mapToInt(GoalSpec::weightPct).sum() == 100
                    && ch.era() == (ch.chapterId() - 1) / 4
                    && ch.chapterId() >= 1 && ch.chapterId() <= 16
                    && canonicalJsonBytes.length <= SeasonModels.MAX_CHAPTER_CONTENT_BYTES;
            if (canFreeze) {
                FrozenChapterRules frozen = FrozenChapterRules.freezeWithContent(
                        manifest.seasonId(),
                        manifest.schemaVersion(),
                        ch.chapterId(),
                        ch.era(),
                        ch.prerequisites(),
                        specs,
                        ch.rewardDefinition().sharedPool(),
                        manifest.manifestVersion(),
                        Era1Models.FROZEN_CHAPTER_JSON_FORMAT,
                        canonicalJsonBytes
                );
                String combinedHash = frozen.contentBinding().combinedBindingHash();
                compiled.put(ch.chapterId(), new CompiledChapterBundle(
                        ch, frozen, contentSig, combinedHash, chapterHasHybridBlocker));
            }
        }

        if (manifest.mode() == CompileMode.PRODUCTION_CANDIDATE) {
            for (int chId = 1; chId <= 4; chId++) {
                CompiledChapterBundle cb = compiled.get(chId);
                if (cb == null || !cb.frozenRules().hasContentBinding()) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "MISSING_CONTENT_BINDING",
                            chId, "-", "production chapter must carry verified frozen content binding"));
                }
            }
        }

        boolean hasBlockers = issues.stream().anyMatch(i -> i.severity() == IssueSeverity.BLOCKER);
        boolean activationAllowed = manifest.mode() == CompileMode.PRODUCTION_CANDIDATE && !hasBlockers;
        ValidationReport report = new ValidationReport(manifest.mode(), activationAllowed, issues);
        return new CompiledEra1Bundle(
                manifest.seasonId(), manifest.schemaVersion(), manifest.manifestVersion(),
                manifest.mode(), report, compiled);
    }

    private static void validateSiteRef(
            Era1Manifest manifest, int chapterId, String goalId, String refId, List<ValidationIssue> issues) {
        SiteRef ref = manifest.siteRegistry().get(refId);
        if (ref == null) {
            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_SITE_REF",
                    chapterId, goalId, "siteRef not found in registry: " + refId));
            return;
        }
        if (manifest.mode() == CompileMode.PRODUCTION_CANDIDATE) {
            if (ref.isSynthetic()) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "SYNTHETIC_SITE_IN_PRODUCTION",
                        chapterId, goalId, "TEST_ONLY synthetic site forbidden in PRODUCTION_CANDIDATE: " + refId));
            } else if (ref.status() == SiteStatus.TBD_FIELD_SURVEY) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNRESOLVED_SITE_REF",
                        chapterId, goalId, "unresolved TBD_FIELD_SURVEY siteRef: " + refId));
            } else if (ref.status() == SiteStatus.CANDIDATE_NOT_AUTHORIZED) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNAUTHORIZED_SITE_REF",
                        chapterId, goalId, "candidate site not authorized for placement: " + refId));
            } else if (!ref.isProductionReady()) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INCOMPLETE_SITE_COORDS",
                        chapterId, goalId, "site missing world or coordinates: " + refId));
            }
        } else {
            // TEST_ONLY_SYNTHETIC allows TEST_ONLY_SYNTHETIC + FIXED_NPC + READ_ONLY_LANDMARK
            if (ref.status() == SiteStatus.TBD_FIELD_SURVEY || ref.status() == SiteStatus.CANDIDATE_NOT_AUTHORIZED) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNRESOLVED_SITE_REF",
                        chapterId, goalId, "even TEST_ONLY manifest must resolve siteRef: " + refId));
            } else if (ref.worldName() == null || ref.x() == null || ref.y() == null || ref.z() == null) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INCOMPLETE_SITE_COORDS",
                        chapterId, goalId, "site missing world or coordinates: " + refId));
            }
        }
    }

    private static void validateRewards(
            ChapterDefinition ch, Set<String> globalChoiceIds, List<ValidationIssue> issues) {
        ChapterRewardDefinition rd = ch.rewardDefinition();
        for (var e : rd.sharedPool().entrySet()) {
            RewardValueKind kind = KNOWN_REWARD_KEYS.get(e.getKey());
            if (kind == null) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_REWARD_KEY",
                        ch.chapterId(), "rewardPool", "unknown sharedPool reward key: " + e.getKey()));
            } else if (kind != RewardValueKind.VANILLA_MATERIAL) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "NON_MATERIAL_IN_SHARED_POOL",
                        ch.chapterId(), "rewardPool", "sharedPool may only contain VANILLA_MATERIAL, got " + e.getKey() + " (" + kind + ")"));
            }
            if (e.getValue() == null || e.getValue() <= 0) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_REWARD_QTY",
                        ch.chapterId(), "rewardPool", "non-positive qty for " + e.getKey()));
            }
        }
        validateChoiceList(ch.chapterId(), "tier10", rd.tier10Choices(), 10, rd.guaranteedMementoId(), globalChoiceIds, issues);
        validateChoiceList(ch.chapterId(), "tier35", rd.tier35Choices(), 35, rd.guaranteedMementoId(), globalChoiceIds, issues);
        if (rd.guaranteedMementoId() == null || KNOWN_REWARD_KEYS.get(rd.guaranteedMementoId()) != RewardValueKind.TYPED_MEMENTO) {
            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_MEMENTO_ID",
                    ch.chapterId(), "memento", "guaranteedMementoId must be a known TYPED_MEMENTO: " + rd.guaranteedMementoId()));
        }
        if (!rd.oneTierChoiceOnly()) {
            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_CHOICE_POLICY",
                    ch.chapterId(), "rewardPool", "tier10/tier35 choices must be mutually exclusive (oneTierChoiceOnly=true)"));
        }
        if (!rd.noCouponHoldingCap()) {
            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_COUPON_POLICY",
                    ch.chapterId(), "rewardPool", "TPA cooldown coupon must have no holding cap"));
        }
        validateAttachedEntitlements(ch.chapterId(), rd.tier10AttachedEntitlements(),
                TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS, "tier10AttachedEntitlements", issues);
        validateAttachedEntitlements(ch.chapterId(), rd.tier35AttachedEntitlements(),
                TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS, "tier35AttachedEntitlements", issues);
        if (ch.chapterId() == 4) {
            EraRankCoordCouponPolicy p = rd.eraRankCoordCouponPolicy();
            if (p == null || p.rank1() != 3 || p.rank2() != 1 || p.rank3() != 1 || p.fillEmptyRanks()) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_ERA_RANK_POOL",
                        4, "eraRankCoordCouponPolicy", "Era I top-3 coord coupon policy must be 3/1/1 with fillEmptyRanks=false"));
            }
        }
    }

    private static void validateAttachedEntitlements(
            int chapterId, Map<String, Integer> attached, int expectedQty, String field, List<ValidationIssue> issues) {
        if (attached.isEmpty()) return;
        int qty = attached.getOrDefault(TypedChapterRewardModels.ATTACHED_COUPON_KEY, 0);
        if (attached.size() != 1
                || !attached.containsKey(TypedChapterRewardModels.ATTACHED_COUPON_KEY)
                || qty != expectedQty) {
            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_ATTACHED_ENTITLEMENTS",
                    chapterId, "rewardPool", field + " must be exactly {"
                    + TypedChapterRewardModels.ATTACHED_COUPON_KEY + ": " + expectedQty + "}, got " + attached));
        }
    }

    private static void validateChoiceList(
            int chapterId, String tierName, List<RewardChoiceOption> list, int expectedMinScore,
            String guaranteedMementoId, Set<String> globalChoiceIds, List<ValidationIssue> issues) {
        if (list.isEmpty()) {
            issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "EMPTY_CHOICE_TIER",
                    chapterId, tierName, "choice tier must not be empty"));
            return;
        }
        for (RewardChoiceOption opt : list) {
            if (guaranteedMementoId != null && !guaranteedMementoId.isBlank()
                    && opt.rewards().containsKey(guaranteedMementoId)) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "DUPLICATE_GUARANTEED_MEMENTO_IN_CHOICE",
                        chapterId, opt.choiceId(),
                        "choice option must not duplicate chapter guaranteedMementoId: " + guaranteedMementoId));
            }
        }
        for (RewardChoiceOption opt : list) {
            if (!globalChoiceIds.add(opt.choiceId())) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "DUPLICATE_CHOICE_ID",
                        chapterId, opt.choiceId(), "duplicate reward choiceId"));
            }
            if (opt.tierMinScore() != expectedMinScore) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_CHOICE_MIN_SCORE",
                        chapterId, opt.choiceId(), "expected minScore " + expectedMinScore + " got " + opt.tierMinScore()));
            }
            if (opt.rewards().isEmpty()) {
                issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "EMPTY_CHOICE_REWARD",
                        chapterId, opt.choiceId(), "choice option has empty rewards"));
            }
            for (var e : opt.rewards().entrySet()) {
                if (!KNOWN_REWARD_KEYS.containsKey(e.getKey())) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "UNKNOWN_REWARD_KEY",
                            chapterId, opt.choiceId(), "unknown reward key in choice: " + e.getKey()));
                }
                if (e.getValue() == null || e.getValue() <= 0) {
                    issues.add(new ValidationIssue(IssueSeverity.BLOCKER, "INVALID_REWARD_QTY",
                            chapterId, opt.choiceId(), "non-positive qty for " + e.getKey()));
                }
            }
        }
    }

    /**
     * Builds the authoritative single-chapter snapshot containing ONLY sites referenced by this chapter.
     */
    public static FrozenChapterContentSnapshot buildFrozenChapterSnapshot(Era1Manifest manifest, ChapterDefinition ch) {
        Map<String, SiteRef> relevant = new TreeMap<>();
        for (GoalMetadata g : ch.goals()) {
            for (String refId : g.siteRefs()) {
                SiteRef sr = manifest.siteRegistry().get(refId);
                if (sr != null) {
                    relevant.put(refId, sr);
                }
            }
        }
        return new FrozenChapterContentSnapshot(
                Era1Models.FROZEN_CHAPTER_JSON_FORMAT,
                manifest.seasonId(),
                manifest.schemaVersion(),
                manifest.manifestVersion(),
                manifest.mode(),
                relevant,
                ch
        );
    }

    /**
     * Canonical semantic signature aligned 1:1 with the actual frozen per-chapter canonical JSON bytes.
     */
    public static String computeContentSignature(Era1Manifest manifest, ChapterDefinition ch) {
        return DurableCanonicalStore.sha256Hex(
                Era1JsonLoader.serializeFrozenChapterJsonBytes(buildFrozenChapterSnapshot(manifest, ch)));
    }

    /**
     * Deterministic JSON export of the compiled production-candidate manifest (for review/tooling).
     */
    public static String exportSummaryJson(CompiledEra1Bundle bundle) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"seasonId\": \"").append(esc(bundle.seasonId())).append("\",\n");
        sb.append("  \"schemaVersion\": ").append(bundle.schemaVersion()).append(",\n");
        sb.append("  \"manifestVersion\": \"").append(esc(bundle.manifestVersion())).append("\",\n");
        sb.append("  \"mode\": \"").append(bundle.mode().name()).append("\",\n");
        sb.append("  \"activationAllowed\": ").append(bundle.report().activationAllowed()).append(",\n");
        sb.append("  \"blockerCount\": ").append(bundle.report().blockers().size()).append(",\n");
        sb.append("  \"warningCount\": ").append(bundle.report().warnings().size()).append(",\n");
        sb.append("  \"chapters\": [\n");
        int ci = 0;
        for (CompiledChapterBundle cb : bundle.chapters().values()) {
            ChapterDefinition d = cb.definition();
            int mandatoryWeight = d.goals().stream().filter(GoalMetadata::mandatory).mapToInt(GoalMetadata::weightPct).sum();
            int mandatoryCount = (int) d.goals().stream().filter(GoalMetadata::mandatory).count();
            int optionalCount = d.goals().size() - mandatoryCount;
            sb.append("    {\n");
            sb.append("      \"chapterId\": ").append(d.chapterId()).append(",\n");
            sb.append("      \"chapterCode\": \"").append(esc(d.chapterCode())).append("\",\n");
            sb.append("      \"era\": ").append(d.era()).append(",\n");
            sb.append("      \"prerequisites\": ").append(d.prerequisites()).append(",\n");
            sb.append("      \"stages\": ").append(d.stageIds().size()).append(",\n");
            sb.append("      \"mandatoryGoals\": ").append(mandatoryCount).append(",\n");
            sb.append("      \"optionalGoals\": ").append(optionalCount).append(",\n");
            sb.append("      \"mandatoryWeightSum\": ").append(mandatoryWeight).append(",\n");
            sb.append("      \"coreRulesHash\": \"").append(cb.frozenRules().rulesHash()).append("\",\n");
            sb.append("      \"contentSignature\": \"").append(cb.contentSignature()).append("\",\n");
            sb.append("      \"combinedBindingHash\": \"").append(cb.combinedBindingHash()).append("\",\n");
            sb.append("      \"frozenContentFormat\": \"").append(cb.frozenRules().hasContentBinding() ? esc(cb.frozenRules().contentBinding().contentFormat()) : "").append("\",\n");
            sb.append("      \"frozenContentBytes\": ").append(cb.frozenRules().hasContentBinding() ? cb.frozenRules().contentBinding().payloadByteLength() : 0).append(",\n");
            sb.append("      \"hasLedgerHybridBlocker\": ").append(cb.hasLedgerHybridBlocker()).append("\n");
            sb.append("    }").append(++ci < bundle.chapters().size() ? ",\n" : "\n");
        }
        sb.append("  ],\n");
        sb.append("  \"issues\": [\n");
        for (int i = 0; i < bundle.report().issues().size(); i++) {
            ValidationIssue is = bundle.report().issues().get(i);
            sb.append("    {\"severity\": \"").append(is.severity().name())
                    .append("\", \"code\": \"").append(esc(is.code()))
                    .append("\", \"chapterId\": ").append(is.chapterId())
                    .append(", \"goalId\": \"").append(esc(is.goalId()))
                    .append("\", \"message\": \"").append(esc(is.message())).append("\"}")
                    .append(i + 1 < bundle.report().issues().size() ? ",\n" : "\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
