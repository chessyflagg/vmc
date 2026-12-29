package io.wasteland.progression.season;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Immutable domain models, exact-rational scoring (100 points per chapter),
 * largest-remainder shared pool settlement, and async Slimefun team-order snapshot contract.
 */
public final class SeasonModels {
    private SeasonModels() {}

    public enum RewardSourceKind { LEGACY_CAMPAIGN, LEGACY_P2A, MIGRATION_COMPENSATION, SEASON_CHAPTER, REVISION_COMPENSATION, OPTIONAL_BOUNTY }
    public enum ReceiptStatus { AVAILABLE, IN_FLIGHT, DONE, EMPTY }
    public enum EraTransitionState { NONE, REQUESTED, APPLYING, RECONCILIATION_REQUIRED }

    public record EraTransitionSnapshot(
            EraTransitionState state,
            int fromEra,
            int toEra,
            UUID applicant,
            String reason) {
        public static EraTransitionSnapshot none(int currentEra) {
            return new EraTransitionSnapshot(EraTransitionState.NONE, currentEra, currentEra, null, "");
        }
    }

    /**
     * External side-effect kinds (player inventory deduction / voucher spend) MUST use
     * explicit two-phase reservation transactions (reserveDonationTx -> debit -> resolveDonationTx),
     * NEVER volatile observation queues (creditBatch).
     */
    public static final Set<String> SIDE_EFFECT_KINDS = Set.of("donate", "sf", "medicine");

    /** Observation-only high-frequency or verified-action kinds eligible for creditBatch. */
    public static final Set<String> OBSERVATION_KINDS = Set.of("visit", "place", "sfplace", "harvest", "kill", "voyage", "team_order");

    /**
     * Explicit C3 hybrid rescue kind combining two-phase side-effect medical effective-use (+16, max 3)
     * and observation-only valid combat kill (+3, max 16) onto ONE normalized goal (target=48) with
     * global event deduplication and strict source-specific typed APIs.
     */
    public static final String HYBRID_RESCUE_KIND = "hybrid_rescue";
    public static final Set<String> HYBRID_KINDS = Set.of(HYBRID_RESCUE_KIND);
    public static final int HYBRID_RESCUE_TARGET = 48;
    public static final int HYBRID_RESCUE_MEDICAL_INCREMENT = 16;
    public static final int HYBRID_RESCUE_KILL_INCREMENT = 3;
    public static final Set<String> HYBRID_RESCUE_MEDICINE_IDS = Set.of("bandage", "antibiotics", "z_antidote");
    public static final Set<String> DISALLOWED_HYBRID_KILL_SOURCES = Set.of(
            "fall", "cramming", "suffocation", "drowning", "void",
            "starvation", "fly_into_wall", "contact", "freeze",
            "defense_event", "turned_zombie", "spawner"
    );

    /** Per-chapter raw UTF-8 canonical content payload limit (64 KiB; Base64 <= 87,384 ASCII bytes). */
    public static final int MAX_CHAPTER_CONTENT_BYTES = 65_536;
    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern CONTENT_MANIFEST_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern CONTENT_FORMAT_RE = Pattern.compile("[a-z0-9_./-]{1,48}");
    private static final Pattern HYBRID_KILL_SOURCE_RE = Pattern.compile("[a-z0-9_:-]{1,64}");

    public static void validateHybridMedicineId(String medicineId) {
        if (medicineId == null || !HYBRID_RESCUE_MEDICINE_IDS.contains(medicineId)) {
            throw new IllegalArgumentException("unsupported hybrid medicineId: " + medicineId);
        }
    }

    public static void validateHybridKillSourceId(String killSourceId) {
        if (killSourceId == null || !HYBRID_KILL_SOURCE_RE.matcher(killSourceId).matches()) {
            throw new IllegalArgumentException("invalid hybrid killSourceId: " + killSourceId);
        }
        if (HYBRID_RESCUE_MEDICINE_IDS.contains(killSourceId)) {
            throw new IllegalArgumentException("medicineId cannot be used as hybrid killSourceId: " + killSourceId);
        }
        if (DISALLOWED_HYBRID_KILL_SOURCES.contains(killSourceId)) {
            throw new IllegalArgumentException("disallowed hybrid killSourceId: " + killSourceId);
        }
    }

    public record GoalSpec(String goalId, int stageIndex, boolean mandatory, String kind, int target, int weightPct) {
        public GoalSpec {
            if (goalId == null || !goalId.matches("[a-z0-9_]{1,48}")) throw new IllegalArgumentException("goalId");
            if (stageIndex < 1 || target < 1 || target > 100_000) throw new IllegalArgumentException("stage/target");
            if (kind == null || (!SIDE_EFFECT_KINDS.contains(kind) && !OBSERVATION_KINDS.contains(kind) && !HYBRID_KINDS.contains(kind))) {
                throw new IllegalArgumentException("unsupported goal kind: " + kind);
            }
            if (HYBRID_RESCUE_KIND.equals(kind) && target != HYBRID_RESCUE_TARGET) {
                throw new IllegalArgumentException("hybrid_rescue target must be " + HYBRID_RESCUE_TARGET + ", got " + target);
            }
            if (mandatory && weightPct <= 0) throw new IllegalArgumentException("mandatory weight > 0");
            if (!mandatory && weightPct != 0) throw new IllegalArgumentException("optional weight == 0");
        }

        public boolean requiresSideEffectTx() {
            return SIDE_EFFECT_KINDS.contains(kind);
        }

        public boolean isHybridGoal() {
            return HYBRID_KINDS.contains(kind);
        }

        public boolean isObservationOnly() {
            return OBSERVATION_KINDS.contains(kind);
        }
    }

    /**
     * Immutable, integrity-verified frozen chapter content binding persisted directly inside
     * the durable season ledger snapshot (no external mutable config dependency after chapter open).
     *
     * Serialization contract in CanonicalKV:
     * - Raw payload: 1..MAX_CHAPTER_CONTENT_BYTES (65,536) bytes of strict UTF-8 without NUL (0x00).
     * - Stored value: canonical RFC 4648 Base64 (no line breaks; strictly [A-Za-z0-9+/=], zero '|' or '\n').
     * - contentHash = SHA-256(raw canonicalPayloadBytes).
     * - combinedBindingHash = SHA-256(coreRulesHash + "|" + contentHash).
     */
    public static final class ChapterContentBinding {
        private final String manifestVersion;
        private final String contentFormat;
        private final byte[] canonicalPayload;
        private final String canonicalPayloadUtf8;
        private final String canonicalPayloadBase64;
        private final String contentHash;
        private final String combinedBindingHash;

        private ChapterContentBinding(
                String manifestVersion,
                String contentFormat,
                byte[] canonicalPayload,
                String canonicalPayloadUtf8,
                String canonicalPayloadBase64,
                String contentHash,
                String combinedBindingHash) {
            this.manifestVersion = manifestVersion;
            this.contentFormat = contentFormat;
            this.canonicalPayload = canonicalPayload;
            this.canonicalPayloadUtf8 = canonicalPayloadUtf8;
            this.canonicalPayloadBase64 = canonicalPayloadBase64;
            this.contentHash = contentHash;
            this.combinedBindingHash = combinedBindingHash;
        }

        public static ChapterContentBinding bind(
                String coreRulesHash,
                String manifestVersion,
                String contentFormat,
                byte[] canonicalPayloadUtf8Bytes) {
            if (coreRulesHash == null || !HEX64.matcher(coreRulesHash).matches()) {
                throw new IllegalArgumentException("invalid coreRulesHash");
            }
            if (manifestVersion == null || !CONTENT_MANIFEST_RE.matcher(manifestVersion).matches()) {
                throw new IllegalArgumentException("invalid manifestVersion: " + manifestVersion);
            }
            if (contentFormat == null || !CONTENT_FORMAT_RE.matcher(contentFormat).matches()) {
                throw new IllegalArgumentException("invalid contentFormat: " + contentFormat);
            }
            if (canonicalPayloadUtf8Bytes == null || canonicalPayloadUtf8Bytes.length == 0) {
                throw new IllegalArgumentException("canonicalPayload must not be empty");
            }
            if (canonicalPayloadUtf8Bytes.length > MAX_CHAPTER_CONTENT_BYTES) {
                throw new IllegalArgumentException("canonicalPayload exceeds max bytes ("
                        + MAX_CHAPTER_CONTENT_BYTES + "): " + canonicalPayloadUtf8Bytes.length);
            }
            byte[] copy = canonicalPayloadUtf8Bytes.clone();
            for (int i = 0; i < copy.length; i++) {
                if (copy[i] == 0) {
                    throw new IllegalArgumentException("canonicalPayload contains NUL byte at index " + i);
                }
            }
            String utf8;
            try {
                utf8 = StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(copy))
                        .toString();
            } catch (CharacterCodingException e) {
                throw new IllegalArgumentException("canonicalPayload is not valid UTF-8", e);
            }
            String b64 = Base64.getEncoder().encodeToString(copy);
            String cHash = DurableCanonicalStore.sha256Hex(copy);
            String combined = DurableCanonicalStore.sha256Hex(
                    (coreRulesHash + "|" + cHash).getBytes(StandardCharsets.UTF_8));
            return new ChapterContentBinding(manifestVersion, contentFormat, copy, utf8, b64, cHash, combined);
        }

        public static ChapterContentBinding bindUtf8(
                String coreRulesHash,
                String manifestVersion,
                String contentFormat,
                String canonicalPayloadUtf8) {
            if (canonicalPayloadUtf8 == null) {
                throw new IllegalArgumentException("canonicalPayloadUtf8 must not be null");
            }
            return bind(coreRulesHash, manifestVersion, contentFormat,
                    canonicalPayloadUtf8.getBytes(StandardCharsets.UTF_8));
        }

        public static ChapterContentBinding decodeAndVerify(
                String coreRulesHash,
                String manifestVersion,
                String contentFormat,
                String payloadBase64,
                String expectedContentHash,
                String expectedCombinedBindingHash) {
            if (payloadBase64 == null || payloadBase64.isEmpty()) {
                throw new IllegalArgumentException("missing payloadBase64");
            }
            if (expectedContentHash == null || !HEX64.matcher(expectedContentHash).matches()) {
                throw new IllegalArgumentException("invalid expectedContentHash");
            }
            if (expectedCombinedBindingHash == null || !HEX64.matcher(expectedCombinedBindingHash).matches()) {
                throw new IllegalArgumentException("invalid expectedCombinedBindingHash");
            }
            byte[] decoded;
            try {
                decoded = Base64.getDecoder().decode(payloadBase64);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("invalid Base64 content payload", e);
            }
            if (!Base64.getEncoder().encodeToString(decoded).equals(payloadBase64)) {
                throw new IllegalArgumentException("non-canonical Base64 content payload encoding");
            }
            ChapterContentBinding binding = bind(coreRulesHash, manifestVersion, contentFormat, decoded);
            if (!binding.contentHash().equals(expectedContentHash)) {
                throw new IllegalArgumentException("content payload SHA-256 mismatch");
            }
            if (!binding.combinedBindingHash().equals(expectedCombinedBindingHash)) {
                throw new IllegalArgumentException("combinedBindingHash mismatch");
            }
            return binding;
        }

        public String manifestVersion() { return manifestVersion; }
        public String contentFormat() { return contentFormat; }
        public byte[] canonicalPayloadBytes() { return canonicalPayload.clone(); }
        public String canonicalPayloadUtf8() { return canonicalPayloadUtf8; }
        public String canonicalPayloadBase64() { return canonicalPayloadBase64; }
        public int payloadByteLength() { return canonicalPayload.length; }
        public String contentHash() { return contentHash; }
        public String combinedBindingHash() { return combinedBindingHash; }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ChapterContentBinding other)) return false;
            return manifestVersion.equals(other.manifestVersion)
                    && contentFormat.equals(other.contentFormat)
                    && contentHash.equals(other.contentHash)
                    && combinedBindingHash.equals(other.combinedBindingHash)
                    && Arrays.equals(canonicalPayload, other.canonicalPayload);
        }

        @Override
        public int hashCode() {
            int r = Objects.hash(manifestVersion, contentFormat, contentHash, combinedBindingHash);
            return 31 * r + Arrays.hashCode(canonicalPayload);
        }

        @Override
        public String toString() {
            return "ChapterContentBinding[manifest=" + manifestVersion
                    + ", format=" + contentFormat
                    + ", bytes=" + canonicalPayload.length
                    + ", contentHash=" + contentHash
                    + ", combinedBindingHash=" + combinedBindingHash + "]";
        }
    }

    public record FrozenChapterRules(
            String seasonId, int schemaVersion, int chapterId, int era,
            List<Integer> prerequisites, List<GoalSpec> goals,
            Map<String, Integer> sharedPool, String rulesHash,
            ChapterContentBinding contentBinding, ChapterRewardOverlay rewardOverlay) {

        public FrozenChapterRules {
            if (rewardOverlay != null) {
                if (contentBinding == null) throw new IllegalArgumentException("overlay requires content");
                rewardOverlay.requireMatches(seasonId,chapterId,contentBinding.combinedBindingHash());
            }
        }

        public FrozenChapterRules(String seasonId, int schemaVersion, int chapterId, int era,
                List<Integer> prerequisites, List<GoalSpec> goals, Map<String,Integer> sharedPool,
                String rulesHash, ChapterContentBinding contentBinding) {
            this(seasonId,schemaVersion,chapterId,era,prerequisites,goals,sharedPool,rulesHash,contentBinding,null);
        }

        /** Backward-compatible 8-arg constructor for legacy synthetic fixtures without content binding. */
        public FrozenChapterRules(
                String seasonId, int schemaVersion, int chapterId, int era,
                List<Integer> prerequisites, List<GoalSpec> goals,
                Map<String, Integer> sharedPool, String rulesHash) {
            this(seasonId, schemaVersion, chapterId, era, prerequisites, goals, sharedPool, rulesHash, null);
        }

        public Optional<ChapterContentBinding> contentBindingOpt() {
            return Optional.ofNullable(contentBinding);
        }

        public boolean hasContentBinding() {
            return contentBinding != null;
        }

        public String gameplayBindingHash() {
            return contentBinding != null ? contentBinding.combinedBindingHash() : rulesHash;
        }
        public String effectiveBindingHash() {
            return rewardOverlay == null ? gameplayBindingHash() : rewardOverlay.binding().combinedBindingHash();
        }
        public String rewardPayloadUtf8() {
            return rewardOverlay != null ? rewardOverlay.binding().canonicalPayloadUtf8()
                    : contentBinding == null ? null : contentBinding.canonicalPayloadUtf8();
        }
        public Map<String,Integer> effectiveSharedPool() {
            return rewardOverlay == null ? sharedPool : rewardOverlay.sharedPool();
        }
        public FrozenChapterRules withRewardOverlay(ChapterRewardOverlay overlay) {
            if (rewardOverlay != null || overlay == null) throw new IllegalArgumentException("cannot rebind reward overlay");
            return new FrozenChapterRules(seasonId,schemaVersion,chapterId,era,prerequisites,goals,
                    sharedPool,rulesHash,contentBinding,overlay);
        }

        public FrozenChapterRules withContentBinding(
                String manifestVersion, String contentFormat, byte[] canonicalPayloadUtf8Bytes) {
            if (rewardOverlay != null) throw new IllegalStateException("cannot rebind gameplay with reward overlay");
            ChapterContentBinding binding = ChapterContentBinding.bind(
                    rulesHash, manifestVersion, contentFormat, canonicalPayloadUtf8Bytes);
            return new FrozenChapterRules(seasonId, schemaVersion, chapterId, era,
                    prerequisites, goals, sharedPool, rulesHash, binding);
        }

        public FrozenChapterRules withContentBindingUtf8(
                String manifestVersion, String contentFormat, String canonicalPayloadUtf8) {
            if (rewardOverlay != null) throw new IllegalStateException("cannot rebind gameplay with reward overlay");
            ChapterContentBinding binding = ChapterContentBinding.bindUtf8(
                    rulesHash, manifestVersion, contentFormat, canonicalPayloadUtf8);
            return new FrozenChapterRules(seasonId, schemaVersion, chapterId, era,
                    prerequisites, goals, sharedPool, rulesHash, binding);
        }

        public static FrozenChapterRules freeze(String seasonId, int schemaVersion, int chapterId, int era,
                                                List<Integer> prerequisites, List<GoalSpec> goals,
                                                Map<String, Integer> sharedPool) {
            if (seasonId == null || !seasonId.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("seasonId");
            if (chapterId < 1 || chapterId > 16) throw new IllegalArgumentException("chapterId must be 1..16");
            if (era < 0 || era > 3) throw new IllegalArgumentException("era must be 0..3");
            int expectedEra = (chapterId - 1) / 4;
            if (era != expectedEra) {
                throw new IllegalArgumentException("chapter " + chapterId + " belongs to era " + expectedEra + ", got " + era);
            }
            for (int pre : prerequisites) {
                if (pre < 1 || pre >= chapterId) {
                    throw new IllegalArgumentException("invalid prerequisite " + pre + " for chapter " + chapterId);
                }
            }
            int sum = goals.stream().filter(GoalSpec::mandatory).mapToInt(GoalSpec::weightPct).sum();
            if (sum != 100) throw new IllegalArgumentException("mandatory weight sum must be 100, got " + sum);
            Set<String> seen = new HashSet<>();
            for (GoalSpec g : goals) {
                if (!seen.add(g.goalId())) throw new IllegalArgumentException("duplicate goalId: " + g.goalId());
            }
            TreeMap<String, Integer> sortedPool = new TreeMap<>(sharedPool);
            String canonical = seasonId + "|v" + schemaVersion + "|c" + chapterId + "|e" + era
                    + "|" + prerequisites + "|" + goals + "|" + sortedPool;
            String hash = DurableCanonicalStore.sha256Hex(canonical.getBytes(StandardCharsets.UTF_8));
            return new FrozenChapterRules(seasonId, schemaVersion, chapterId, era,
                    List.copyOf(prerequisites), List.copyOf(goals),
                    Collections.unmodifiableMap(sortedPool), hash, null);
        }

        public static FrozenChapterRules freezeWithContent(
                String seasonId, int schemaVersion, int chapterId, int era,
                List<Integer> prerequisites, List<GoalSpec> goals,
                Map<String, Integer> sharedPool,
                String manifestVersion, String contentFormat, byte[] canonicalPayloadUtf8Bytes) {
            return freeze(seasonId, schemaVersion, chapterId, era, prerequisites, goals, sharedPool)
                    .withContentBinding(manifestVersion, contentFormat, canonicalPayloadUtf8Bytes);
        }

        public static FrozenChapterRules freezeWithContentUtf8(
                String seasonId, int schemaVersion, int chapterId, int era,
                List<Integer> prerequisites, List<GoalSpec> goals,
                Map<String, Integer> sharedPool,
                String manifestVersion, String contentFormat, String canonicalPayloadUtf8) {
            return freeze(seasonId, schemaVersion, chapterId, era, prerequisites, goals, sharedPool)
                    .withContentBindingUtf8(manifestVersion, contentFormat, canonicalPayloadUtf8);
        }
    }

    public record PlayerSettlement(
            UUID player, BigInteger scoreNum, BigInteger scoreDen, BigDecimal displayScore,
            Map<String, Integer> poolItems) {}

    public record EventCredit(int chapterId, String goalId, UUID player, String rawEventId, int amount) {}

    public record PendingDonationTx(String txId, int chapterId, String goalId, UUID player, int amount) {}

    public record PendingHybridMedicalTx(
            String txId, int chapterId, String goalId, UUID player, String medicineId, int amount) {}

    public record HybridKillCredit(
            int chapterId, String goalId, UUID player, String rawEventId, String killSourceId) {}

    /**
     * Main-thread handoff snapshot for async Slimefun AsyncMachineOperationFinishEvent.
     * Slimefun machine operations carry NO player operator ID; they must NEVER fabricate
     * individual player production credit. Instead, verified facility coordinates feed
     * team-order fulfillment credited via explicit registered team/facility ownership or
     * legitimate delivery handoff on the main thread.
     */
    public record AsyncMachineSnapshot(
            String worldName, int blockX, int blockY, int blockZ,
            String machineSlimefunId, String outputItemId, int outputAmount, long observedEpochMs) {
        public String facilityCoordKey() {
            return worldName + ":" + blockX + ":" + blockY + ":" + blockZ;
        }
    }

    /** Adapter contract for future P3-B/E main-thread team-order verification (zero Bukkit dependency here). */
    @FunctionalInterface
    public interface TeamOrderResolver {
        Optional<EventCredit> resolveOnMainThread(AsyncMachineSnapshot snapshot, int activeChapterId);
    }

    public static Map<UUID, PlayerSettlement> settleChapterExact(
            FrozenChapterRules rules, Map<String, Map<UUID, Integer>> contribByGoal) {
        return settleChapterExactInternal(rules, contribByGoal, Map.of());
    }

    /**
     * Narrow shared-target=1 settlement used only by the defensive shared-contribution path.
     * Normal goals keep the original exact rational formula. For a shared goal, the supplied
     * positive per-player weights are normalized to the goal's target while the persisted goal
     * count still completes exactly at target=1. This preserves the frozen weight/target and never
     * invents extra goal counts. Package-private: never expose this as a generic command grant API.
     */
    static Map<UUID, PlayerSettlement> settleChapterExactWithSharedWeights(
            FrozenChapterRules rules,
            Map<String, Map<UUID, Integer>> contribByGoal,
            Map<String, Map<UUID, Integer>> sharedWeightsByGoal) {
        return settleChapterExactInternal(rules, contribByGoal, sharedWeightsByGoal);
    }

    private static Map<UUID, PlayerSettlement> settleChapterExactInternal(
            FrozenChapterRules rules,
            Map<String, Map<UUID, Integer>> contribByGoal,
            Map<String, Map<UUID, Integer>> sharedWeightsByGoal) {
        Objects.requireNonNull(rules, "rules");
        Map<String, Map<UUID, Integer>> contributions = contribByGoal == null ? Map.of() : contribByGoal;
        Map<String, Map<UUID, Integer>> sharedWeights = sharedWeightsByGoal == null ? Map.of() : sharedWeightsByGoal;

        List<GoalSpec> mandatory = rules.goals().stream().filter(GoalSpec::mandatory).toList();
        Set<String> mandatoryIds = new HashSet<>();
        for (GoalSpec g : mandatory) mandatoryIds.add(g.goalId());

        for (var entry : sharedWeights.entrySet()) {
            if (!mandatoryIds.contains(entry.getKey())) {
                throw new IllegalArgumentException("shared weights for non-mandatory/unknown goal: " + entry.getKey());
            }
            Map<UUID, Integer> weights = entry.getValue();
            if (weights == null || weights.isEmpty()) {
                throw new IllegalArgumentException("empty shared weights for goal: " + entry.getKey());
            }
            boolean mixedNormalContribution = contributions.getOrDefault(entry.getKey(), Map.of())
                    .values().stream().anyMatch(v -> v != null && v > 0);
            if (mixedNormalContribution) {
                throw new IllegalStateException("goal has both normal and shared contributions: " + entry.getKey());
            }
            for (var weight : weights.entrySet()) {
                if (weight.getKey() == null || weight.getValue() == null || weight.getValue() <= 0) {
                    throw new IllegalArgumentException("invalid shared weight: " + weight);
                }
            }
        }

        Map<String, Integer> denominatorByGoal = new HashMap<>();
        BigInteger lcm = BigInteger.ONE;
        for (GoalSpec g : mandatory) {
            Map<UUID, Integer> weights = sharedWeights.get(g.goalId());
            int denominator;
            if (weights != null && !weights.isEmpty()) {
                long sum = 0L;
                for (int value : weights.values()) sum += value;
                if (sum <= 0L || sum > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("shared weight total out of bounds: " + sum);
                }
                denominator = (int) sum;
            } else {
                denominator = g.target();
            }
            denominatorByGoal.put(g.goalId(), denominator);
            BigInteger t = BigInteger.valueOf(denominator);
            lcm = lcm.divide(lcm.gcd(t)).multiply(t);
        }

        Map<UUID, BigInteger> nums = new TreeMap<>(Comparator.comparing(UUID::toString));
        for (GoalSpec g : mandatory) {
            int denominator = denominatorByGoal.get(g.goalId());
            BigInteger factor = BigInteger.valueOf(rules.rewardOverlay()==null?g.weightPct():rules.rewardOverlay().scoreWeight(g))
                    .multiply(lcm.divide(BigInteger.valueOf(denominator)));
            Map<UUID, Integer> weights = sharedWeights.get(g.goalId());
            if (weights != null && !weights.isEmpty()) {
                for (var e : weights.entrySet()) {
                    if (e.getValue() > 0) {
                        nums.merge(e.getKey(), factor.multiply(BigInteger.valueOf(e.getValue())), BigInteger::add);
                    }
                }
            } else {
                Map<UUID, Integer> perPlayer = contributions.getOrDefault(g.goalId(), Map.of());
                for (var e : perPlayer.entrySet()) {
                    if (e.getValue() != null && e.getValue() > 0) {
                        nums.merge(e.getKey(), factor.multiply(BigInteger.valueOf(e.getValue())), BigInteger::add);
                    }
                }
            }
        }
        BigInteger denom100 = lcm.multiply(BigInteger.valueOf(100));
        BigInteger total = nums.values().stream().reduce(BigInteger.ZERO, BigInteger::add);
        if (!total.equals(denom100)) {
            throw new IllegalStateException("chapter scores do not sum to 100");
        }

        List<UUID> order = new ArrayList<>(nums.keySet());
        int n = order.size();
        BigInteger[] playerNums = new BigInteger[n];
        List<TreeMap<String, Integer>> shares = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            playerNums[i] = nums.get(order.get(i));
            shares.add(new TreeMap<>());
        }

        for (var poolEntry : rules.effectiveSharedPool().entrySet()) {
            String mat = poolEntry.getKey();
            int qty = poolEntry.getValue();
            BigInteger q = BigInteger.valueOf(qty);
            int[] floor = new int[n];
            BigInteger[] rem = new BigInteger[n];
            int assigned = 0;
            for (int i = 0; i < n; i++) {
                BigInteger[] qr = q.multiply(playerNums[i]).divideAndRemainder(denom100);
                floor[i] = qr[0].intValueExact();
                rem[i] = qr[1];
                assigned += floor[i];
            }
            int left = qty - assigned;
            Integer[] idx = new Integer[n];
            for (int i = 0; i < n; i++) idx[i] = i;
            Arrays.sort(idx, (a, b) -> {
                int c = rem[b].compareTo(rem[a]);
                return c != 0 ? c : Integer.compare(a, b);
            });
            for (int k = 0; k < left; k++) floor[idx[k]]++;
            for (int i = 0; i < n; i++) {
                if (floor[i] > 0) shares.get(i).put(mat, floor[i]);
            }
        }

        Map<UUID, PlayerSettlement> out = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            if (rules.rewardOverlay() != null && playerNums[i].compareTo(lcm.multiply(BigInteger.TEN))>=0)
                for (var entry:rules.rewardOverlay().personalFloor().entrySet()) shares.get(i).merge(entry.getKey(),entry.getValue(),Math::addExact);
            BigInteger gcd = playerNums[i].gcd(lcm);
            BigInteger sn = playerNums[i].divide(gcd);
            BigInteger sd = lcm.divide(gcd);
            BigDecimal disp = new BigDecimal(sn).divide(new BigDecimal(sd), 6, RoundingMode.HALF_EVEN);
            out.put(order.get(i), new PlayerSettlement(order.get(i), sn, sd, disp, Collections.unmodifiableMap(shares.get(i))));
        }
        return Collections.unmodifiableMap(out);
    }

    public record ContributionLine(String goalId,boolean mandatory,int weight,int credited,int denominator,
            boolean shared,TypedChapterRewardModels.RationalScore score) {}
    /**
     * Non-settling read projection. Uses the exact frozen normal target denominator or the actual
     * shared contribution weight total; no pool allocation, no fake 100-point completion.
     */
    static List<ContributionLine> partialContributionLines(FrozenChapterRules rules,
            Map<String,Map<UUID,Integer>> normal,Map<String,Map<UUID,Integer>> shared,UUID player){
        List<ContributionLine> out=new ArrayList<>();
        for(GoalSpec g:rules.goals()){
            Map<UUID,Integer> n=normal.getOrDefault(g.goalId(),Map.of());
            Map<UUID,Integer> sh=shared.getOrDefault(g.goalId(),Map.of());
            boolean isShared=!sh.isEmpty();
            long total;
            if(isShared){
                if(!g.mandatory()||n.values().stream().anyMatch(v->v!=null&&v>0))throw new IllegalStateException("mixed shared goal");
                total=sh.values().stream().mapToLong(v->{if(v==null||v<=0)throw new IllegalStateException("invalid shared weight");return v;}).sum();
                if(total<=0||total>Integer.MAX_VALUE)throw new IllegalStateException("shared denominator");
            }else{
                total=g.target();
                long sum=n.values().stream().mapToLong(v->{if(v==null||v<0)throw new IllegalStateException("bad normal count");return v;}).sum();
                if(sum>total)throw new IllegalStateException("contribution count exceeds target");
            }
            int credited=(isShared?sh:n).getOrDefault(player,0);
            int weight=g.mandatory()?(rules.rewardOverlay()==null?g.weightPct():rules.rewardOverlay().scoreWeight(g)):0;
            var rational=new TypedChapterRewardModels.RationalScore(BigInteger.valueOf(weight).multiply(BigInteger.valueOf(credited)),BigInteger.valueOf(total));
            out.add(new ContributionLine(g.goalId(),g.mandatory(),weight,credited,(int)total,isShared,rational));
        }
        return List.copyOf(out);
    }

    public static String encodeItems(Map<String, Integer> map) {
        if (map == null || map.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        for (var e : new TreeMap<>(map).entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }

    public static Map<String, Integer> decodeItems(String text) {
        if (text == null || text.isEmpty() || "-".equals(text)) return Map.of();
        TreeMap<String, Integer> out = new TreeMap<>();
        for (String pair : text.split(",", -1)) {
            String[] kv = pair.split(":", -1);
            if (kv.length != 2) throw new IllegalArgumentException("bad item entry: " + pair);
            int q = Integer.parseInt(kv[1]);
            if (q <= 0) throw new IllegalArgumentException("non-positive qty: " + pair);
            if (out.putIfAbsent(kv[0], q) != null) throw new IllegalArgumentException("duplicate item: " + kv[0]);
        }
        return Collections.unmodifiableMap(out);
    }
}
