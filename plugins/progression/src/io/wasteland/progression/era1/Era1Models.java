package io.wasteland.progression.era1;

import io.wasteland.progression.season.SeasonModels;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.*;

/**
 * Typed immutable domain models for P3-B1 Era I (C1-C4) content adaptation.
 * Zero Bukkit dependency; compiles cleanly against 11-season-transaction-candidate's SeasonModels.
 */
public final class Era1Models {
    private Era1Models() {}

    /**
     * Canonical operation kind for Era I goals, mapped onto SeasonModels GoalSpec kinds.
     */
    public enum OperationKind {
        NPC_INTERACT("visit", false),
        FIELD_NODE_VISIT("visit", false),
        DELIVER("donate", true),
        PLACE_IN_REGISTERED_ZONE("place", false),
        FACILITY_VERIFY("sfplace", false),
        MATURE_CROP_HARVEST("harvest", false),
        VALID_COMBAT_KILL("kill", false),
        MEDICAL_EFFECTIVE_USE("medicine", true),
        TEAM_PRODUCTION_ORDER("team_order", false),
        CONTROLLED_DEFENSE_EVENT("visit", false),
        DEFENSE_BONUS_CONDITION("visit", false),
        ADAPTER_ONE_OF_GROUP(SeasonModels.HYBRID_RESCUE_KIND, false);

        private final String ledgerKind;
        private final boolean sideEffectTx;

        OperationKind(String ledgerKind, boolean sideEffectTx) {
            this.ledgerKind = ledgerKind;
            this.sideEffectTx = sideEffectTx;
        }

        public String ledgerKind() {
            return ledgerKind;
        }

        public boolean isSideEffectTx() {
            return sideEffectTx;
        }
    }

    /** Environment mode strictly separating production activation from TEST_ONLY synthetic harnesses. */
    public enum CompileMode {
        PRODUCTION_CANDIDATE,
        TEST_ONLY_SYNTHETIC
    }

    /** Resolution status for physical landmarks, NPCs, and placement zones. */
    public enum SiteStatus {
        FIXED_NPC,
        READ_ONLY_LANDMARK,
        CANDIDATE_NOT_AUTHORIZED,
        TBD_FIELD_SURVEY,
        TEST_ONLY_SYNTHETIC
    }

    /** Typed reward entry class preventing Bukkit Material guesses for non-item entitlements. */
    public enum RewardValueKind {
        VANILLA_MATERIAL,
        TYPED_ENTITLEMENT,
        TYPED_MEMENTO
    }

    /** Resolved or unresolved coordinate / landmark binding. */
    public record SiteRef(
            String refId,
            String displayName,
            SiteStatus status,
            String worldName,
            Double x,
            Double y,
            Double z) {
        public boolean isProductionReady() {
            return (status == SiteStatus.FIXED_NPC || status == SiteStatus.READ_ONLY_LANDMARK)
                    && worldName != null && !worldName.isBlank()
                    && x != null && y != null && z != null;
        }

        public boolean isSynthetic() {
            return status == SiteStatus.TEST_ONLY_SYNTHETIC
                    || (refId != null && refId.startsWith("TEST_ONLY_"));
        }

        public String canonicalKey() {
            return refId + "|" + status.name() + "|" + nullToDash(worldName)
                    + "|" + numToDash(x) + "|" + numToDash(y) + "|" + numToDash(z);
        }
    }

    /** Filter specification for combat / medical / crop / recon / Slimefun goals. */
    public record GoalFilters(
            boolean requirePlayerDamage,
            boolean excludeAutomatedDeath,
            boolean excludeDefenseEventMobs,
            boolean requireManagedZombie,
            boolean excludeTurnedZombie,
            boolean requireSpecificVariant,
            List<String> preferredVariants,
            boolean requireBloodMoonWait,
            boolean requireFullGrowthAge,
            boolean disallowCoordCouponShortcut,
            boolean verifyAllAtomicReadOnly,
            boolean allowExistingFacilityVerify,
            boolean allowPublicOrOwnLegitCamp,
            boolean decoupledFromP1Restored,
            boolean noGuessedPersonalOwner,
            boolean blockedByDailyStationCd,
            boolean stackDailyRewardPool,
            List<String> medicines) {

        public GoalFilters {
            preferredVariants = preferredVariants == null ? List.of() : List.copyOf(preferredVariants);
            medicines = medicines == null ? List.of() : List.copyOf(medicines);
        }

        public static GoalFilters none() {
            return new GoalFilters(false, false, false, false, false, false,
                    List.of(), false, false, false, false, false, false, false, false, false, false, List.of());
        }

        public String canonicalKey() {
            return "pd=" + requirePlayerDamage
                    + ",exAuto=" + excludeAutomatedDeath
                    + ",exDef=" + excludeDefenseEventMobs
                    + ",manZ=" + requireManagedZombie
                    + ",exTurn=" + excludeTurnedZombie
                    + ",specVar=" + requireSpecificVariant
                    + ",prefVar=" + String.join("+", preferredVariants)
                    + ",bmWait=" + requireBloodMoonWait
                    + ",fullAge=" + requireFullGrowthAge
                    + ",noCoord=" + disallowCoordCouponShortcut
                    + ",atomicRO=" + verifyAllAtomicReadOnly
                    + ",allowExist=" + allowExistingFacilityVerify
                    + ",pubOrOwn=" + allowPublicOrOwnLegitCamp
                    + ",decP1=" + decoupledFromP1Restored
                    + ",noOwner=" + noGuessedPersonalOwner
                    + ",blkDaily=" + blockedByDailyStationCd
                    + ",stkDaily=" + stackDailyRewardPool
                    + ",meds=" + String.join("+", medicines);
        }
    }

    /** Child track inside a capped normalized one-of goal (used for C3 active rescue). */
    public record OneOfTrack(
            String trackId,
            OperationKind operationKind,
            int creditPerEvent,
            int maxEvents,
            int maxWeightPoints,
            GoalFilters filters) {
        public String canonicalKey() {
            return trackId + "|" + operationKind.name()
                    + "|cpe=" + creditPerEvent
                    + "|maxEv=" + maxEvents
                    + "|maxW=" + maxWeightPoints
                    + "|" + filters.canonicalKey();
        }
    }

    /** Complete typed goal metadata (all semantics included in contentSignature). */
    public record GoalMetadata(
            String goalId,
            int stageIndex,
            boolean mandatory,
            OperationKind operationKind,
            int target,
            int weightPct,
            String parentDisplayGroup,
            String itemMaterial,
            String blockMaterial,
            Map<String, Integer> facilityComponents,
            List<String> siteRefs,
            String slimefunMachineId,
            String leaseServiceRef,
            String mobTagPdc,
            String milestoneEffect,
            Boolean modifiesP1OldSignalStationState,
            String bonusCondition,
            GoalFilters filters,
            List<OneOfTrack> oneOfTracks,
            String ledgerBlockerNote) {

        public GoalMetadata {
            facilityComponents = facilityComponents == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new TreeMap<>(facilityComponents));
            siteRefs = siteRefs == null ? List.of() : List.copyOf(siteRefs);
            oneOfTracks = oneOfTracks == null ? List.of() : List.copyOf(oneOfTracks);
            filters = filters == null ? GoalFilters.none() : filters;
        }

        public GoalSpec toGoalSpec() {
            return new GoalSpec(goalId, stageIndex, mandatory, operationKind.ledgerKind(), target, weightPct);
        }

        public String canonicalKey() {
            return "id=" + goalId
                    + "|st=" + stageIndex
                    + "|m=" + mandatory
                    + "|op=" + operationKind.name()
                    + "|lk=" + operationKind.ledgerKind()
                    + "|t=" + target
                    + "|w=" + weightPct
                    + "|grp=" + nullToDash(parentDisplayGroup)
                    + "|item=" + nullToDash(itemMaterial)
                    + "|blk=" + nullToDash(blockMaterial)
                    + "|fac=" + encodeSortedMap(facilityComponents)
                    + "|sites=" + String.join("+", siteRefs)
                    + "|sf=" + nullToDash(slimefunMachineId)
                    + "|lease=" + nullToDash(leaseServiceRef)
                    + "|pdc=" + nullToDash(mobTagPdc)
                    + "|mile=" + nullToDash(milestoneEffect)
                    + "|modP1=" + (modifiesP1OldSignalStationState == null ? "-" : modifiesP1OldSignalStationState)
                    + "|cond=" + nullToDash(bonusCondition)
                    + "|flt=" + filters.canonicalKey()
                    + "|tracks=" + oneOfTracks.stream().map(OneOfTrack::canonicalKey).reduce((a, b) -> a + ";" + b).orElse("-")
                    + "|blkNote=" + nullToDash(ledgerBlockerNote);
        }
    }

    /** A typed reward choice option under tier10 or tier35 (mutually exclusive at settlement). */
    public record RewardChoiceOption(
            String choiceId,
            int tierMinScore,
            Map<String, Integer> rewards) {
        public RewardChoiceOption {
            rewards = rewards == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(rewards));
        }

        public String canonicalKey() {
            return choiceId + "|min=" + tierMinScore + "|r=" + encodeSortedMap(rewards);
        }
    }

    /** Era top-3 coordinate coupon pool (separate from shared chapter pools and TPA coupons). */
    public record EraRankCoordCouponPolicy(int rank1, int rank2, int rank3, boolean fillEmptyRanks) {
        public int maxTotal() {
            return rank1 + rank2 + rank3;
        }

        public String canonicalKey() {
            return rank1 + "/" + rank2 + "/" + rank3 + "|fill=" + fillEmptyRanks;
        }
    }

    /** Complete typed reward definition for one chapter. */
    public record ChapterRewardDefinition(
            Map<String, Integer> sharedPool,
            List<RewardChoiceOption> tier10Choices,
            List<RewardChoiceOption> tier35Choices,
            String guaranteedMementoId,
            String guaranteedMementoLabel,
            EraRankCoordCouponPolicy eraRankCoordCouponPolicy,
            boolean oneTierChoiceOnly,
            boolean noCouponHoldingCap,
            boolean landRewardsPending12,
            Map<String, Integer> tier10AttachedEntitlements,
            Map<String, Integer> tier35AttachedEntitlements) {

        /** Backward-compatible constructor for pre-task-37 data and existing callers. */
        public ChapterRewardDefinition(
                Map<String, Integer> sharedPool,
                List<RewardChoiceOption> tier10Choices,
                List<RewardChoiceOption> tier35Choices,
                String guaranteedMementoId,
                String guaranteedMementoLabel,
                EraRankCoordCouponPolicy eraRankCoordCouponPolicy,
                boolean oneTierChoiceOnly,
                boolean noCouponHoldingCap,
                boolean landRewardsPending12) {
            this(sharedPool, tier10Choices, tier35Choices, guaranteedMementoId, guaranteedMementoLabel,
                    eraRankCoordCouponPolicy, oneTierChoiceOnly, noCouponHoldingCap, landRewardsPending12,
                    Map.of(), Map.of());
        }

        public ChapterRewardDefinition {
            sharedPool = Collections.unmodifiableMap(new TreeMap<>(sharedPool));
            tier10Choices = List.copyOf(tier10Choices);
            tier35Choices = List.copyOf(tier35Choices);
            tier10AttachedEntitlements = tier10AttachedEntitlements == null
                    ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(tier10AttachedEntitlements));
            tier35AttachedEntitlements = tier35AttachedEntitlements == null
                    ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(tier35AttachedEntitlements));
        }

        public String canonicalKey() {
            return "pool=" + encodeSortedMap(sharedPool)
                    + "|t10=" + tier10Choices.stream().map(RewardChoiceOption::canonicalKey).reduce((a, b) -> a + ";" + b).orElse("-")
                    + "|t35=" + tier35Choices.stream().map(RewardChoiceOption::canonicalKey).reduce((a, b) -> a + ";" + b).orElse("-")
                    + "|mem=" + nullToDash(guaranteedMementoId) + ":" + nullToDash(guaranteedMementoLabel)
                    + "|rank=" + (eraRankCoordCouponPolicy == null ? "-" : eraRankCoordCouponPolicy.canonicalKey())
                    + "|oneChoice=" + oneTierChoiceOnly
                    + "|noCap=" + noCouponHoldingCap
                    + "|land12=" + landRewardsPending12
                    + "|t10Attached=" + encodeSortedMap(tier10AttachedEntitlements)
                    + "|t35Attached=" + encodeSortedMap(tier35AttachedEntitlements);
        }
    }

    /** Full chapter definition before compilation. */
    public record ChapterDefinition(
            int chapterId,
            String chapterCode,
            int era,
            String title,
            List<Integer> prerequisites,
            List<String> stageIds,
            List<GoalMetadata> goals,
            ChapterRewardDefinition rewardDefinition,
            boolean modifiesP1OldSignalStationState,
            boolean grantsP1DailySuppliesEarly) {

        public ChapterDefinition {
            prerequisites = List.copyOf(prerequisites);
            stageIds = List.copyOf(stageIds);
            goals = List.copyOf(goals);
        }
    }

    /** Canonical contentFormat identifier stored in SeasonModels.ChapterContentBinding. */
    public static final String FROZEN_CHAPTER_JSON_FORMAT = "era1-chapter-json/v1";

    /**
     * Authoritative self-contained single-chapter content snapshot frozen inside SeasonLedger.
     * Contains ONLY sites relevant to this chapter (sorted deterministically) plus full chapter metadata.
     */
    public record FrozenChapterContentSnapshot(
            String formatVersion,
            String seasonId,
            int schemaVersion,
            String manifestVersion,
            CompileMode mode,
            Map<String, SiteRef> relevantSites,
            ChapterDefinition chapter) {

        public FrozenChapterContentSnapshot {
            if (!FROZEN_CHAPTER_JSON_FORMAT.equals(formatVersion)) {
                throw new IllegalArgumentException("unsupported frozen chapter formatVersion: " + formatVersion);
            }
            Objects.requireNonNull(seasonId, "seasonId");
            Objects.requireNonNull(manifestVersion, "manifestVersion");
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(chapter, "chapter");
            relevantSites = relevantSites == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new TreeMap<>(relevantSites));
        }
    }

    /** Full Era I manifest (C1-C4). */
    public record Era1Manifest(
            String seasonId,
            int schemaVersion,
            String manifestVersion,
            CompileMode mode,
            Map<String, SiteRef> siteRegistry,
            List<ChapterDefinition> chapters) {

        public Era1Manifest {
            siteRegistry = Collections.unmodifiableMap(new TreeMap<>(siteRegistry));
            chapters = List.copyOf(chapters);
        }
    }

    public enum IssueSeverity {
        BLOCKER,
        WARNING
    }

    public record ValidationIssue(
            IssueSeverity severity,
            String code,
            int chapterId,
            String goalId,
            String message) {}

    public record ValidationReport(
            CompileMode mode,
            boolean activationAllowed,
            List<ValidationIssue> issues) {

        public ValidationReport {
            issues = List.copyOf(issues);
        }

        public List<ValidationIssue> blockers() {
            return issues.stream().filter(i -> i.severity() == IssueSeverity.BLOCKER).toList();
        }

        public List<ValidationIssue> warnings() {
            return issues.stream().filter(i -> i.severity() == IssueSeverity.WARNING).toList();
        }

        public boolean hasBlockerCode(String code) {
            return issues.stream().anyMatch(i -> i.severity() == IssueSeverity.BLOCKER && i.code().equals(code));
        }
    }

    /** Compiled per-chapter binding pairing core FrozenChapterRules with semantic contentSignature. */
    public record CompiledChapterBundle(
            ChapterDefinition definition,
            FrozenChapterRules frozenRules,
            String contentSignature,
            String combinedBindingHash,
            boolean hasLedgerHybridBlocker) {}

    /** Result of compiling an Era I manifest. */
    public record CompiledEra1Bundle(
            String seasonId,
            int schemaVersion,
            String manifestVersion,
            CompileMode mode,
            ValidationReport report,
            Map<Integer, CompiledChapterBundle> chapters) {

        public CompiledEra1Bundle {
            chapters = Collections.unmodifiableMap(new TreeMap<>(chapters));
        }

        public FrozenChapterRules frozenRulesFor(int chapterId) {
            CompiledChapterBundle b = chapters.get(chapterId);
            if (b == null) throw new IllegalArgumentException("chapter not compiled: " + chapterId);
            return b.frozenRules();
        }

        public String contentSignatureFor(int chapterId) {
            CompiledChapterBundle b = chapters.get(chapterId);
            if (b == null) throw new IllegalArgumentException("chapter not compiled: " + chapterId);
            return b.contentSignature();
        }

        public String combinedBindingHashFor(int chapterId) {
            CompiledChapterBundle b = chapters.get(chapterId);
            if (b == null) throw new IllegalArgumentException("chapter not compiled: " + chapterId);
            return b.combinedBindingHash();
        }
    }

    /** Known typed reward catalog preventing unknown or Bukkit-guessed reward keys. */
    public static final Map<String, RewardValueKind> KNOWN_REWARD_KEYS;
    public static final Set<String> KNOWN_VANILLA_ITEM_MATERIALS;
    public static final Set<String> KNOWN_CROP_BLOCK_MATERIALS;
    public static final Set<String> KNOWN_FACILITY_BLOCK_MATERIALS;
    public static final Set<String> KNOWN_MEDICINE_IDS = Set.of("bandage", "antibiotics", "z_antidote");

    static {
        TreeMap<String, RewardValueKind> rw = new TreeMap<>();
        // Vanilla materials used in pools and choices
        for (String m : List.of(
                "IRON_INGOT", "COPPER_INGOT", "GOLD_INGOT", "COAL", "REDSTONE",
                "TORCH", "LANTERN", "COOKED_BEEF", "COOKED_CHICKEN", "BONE_MEAL",
                "EXPERIENCE_BOTTLE", "WATER_BUCKET", "HOPPER", "BARREL", "SHIELD",
                "GLASS_BOTTLE", "SUGAR", "PAPER", "GOLDEN_APPLE")) {
            rw.put(m, RewardValueKind.VANILLA_MATERIAL);
        }
        // Typed account-bound entitlements (never NBT, never Bukkit Material)
        rw.put("TPA_COOLDOWN_COUPON", RewardValueKind.TYPED_ENTITLEMENT);
        // Typed commemorative mementos (resolved via native meta later, never guessed as Material)
        rw.put("MEMENTO_CAMP_BANNER", RewardValueKind.TYPED_MEMENTO);
        rw.put("MEMENTO_GRANARY_BANNER", RewardValueKind.TYPED_MEMENTO);
        rw.put("MEMENTO_RESCUE_MEDAL", RewardValueKind.TYPED_MEMENTO);
        rw.put("MEMENTO_ERA1_MONUMENT", RewardValueKind.TYPED_MEMENTO);
        KNOWN_REWARD_KEYS = Collections.unmodifiableMap(rw);

        KNOWN_VANILLA_ITEM_MATERIALS = Set.of(
                "TORCH", "OAK_FENCE", "OAK_PLANKS", "COAL", "BREAD",
                "WHEAT", "POTATO", "CARROT", "BAKED_POTATO", "COOKED_BEEF",
                "BARREL", "WHEAT_SEEDS", "BEETROOT_SEEDS",
                "PAPER", "GLASS_BOTTLE", "WHITE_WOOL", "GLISTERING_MELON_SLICE", "HONEY_BOTTLE",
                "COPPER_INGOT", "REDSTONE", "IRON_INGOT", "GLASS"
        );
        // Block Material names strictly separated from item names (e.g., POTATOES vs POTATO, CARROTS vs CARROT)
        KNOWN_CROP_BLOCK_MATERIALS = Set.of("WHEAT", "POTATOES", "CARROTS");
        KNOWN_FACILITY_BLOCK_MATERIALS = Set.of(
                "CRAFTING_TABLE", "FURNACE", "CHEST", "WHITE_BED",
                "BARREL", "COMPOSTER", "CAMPFIRE",
                "COPPER_BLOCK", "REDSTONE_LAMP", "LIGHTNING_ROD", "LEVER"
        );
    }

    static String nullToDash(String s) {
        return (s == null || s.isBlank()) ? "-" : s;
    }

    static String numToDash(Double d) {
        return d == null ? "-" : Double.toString(d);
    }

    static String encodeSortedMap(Map<String, Integer> map) {
        if (map == null || map.isEmpty()) return "-";
        return SeasonModels.encodeItems(map);
    }
}
