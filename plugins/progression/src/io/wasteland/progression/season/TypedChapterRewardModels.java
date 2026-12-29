package io.wasteland.progression.season;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.CatalogEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ApprovalEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ResearchClaim;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.SettlementContext;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Typed chapter reward models & frozen content reward parser for P3-C1.
 *
 * Key invariants:
 * - Exact rational tier qualification (10/35 mutually exclusive; solo=100 -> TIER_35; max 2 TIER_35 & max 10 total).
 * - Parses ONLY from the already-frozen chapter JSON payload persisted inside SeasonLedger (NEVER runtime mutable JSON).
 * - Strictly classifies reward keys into vanillaMaterials vs accountEntitlements vs unresolvedTypedStubs;
 *   typed keys (TPA_COOLDOWN_COUPON, MEMENTO_*, PET_*, TECH_BOX_*, EXTRA_LAND_CHUNK, etc.) are NEVER
 *   flattened into Bukkit Materials.
 */
public final class TypedChapterRewardModels {
    private TypedChapterRewardModels() {}

    public static final BigInteger TIER_10_THRESHOLD = BigInteger.valueOf(10);
    public static final BigInteger TIER_35_THRESHOLD = BigInteger.valueOf(35);

    /** Task-37 policy: attached TPA coupons are fixed, single-grant tier entitlements. */
    public static final String ATTACHED_COUPON_KEY = "TPA_COOLDOWN_COUPON";
    public static final int TIER10_ATTACHED_TPA_COUPONS = 9;
    public static final int TIER35_ATTACHED_TPA_COUPONS = 18;

    public enum TierQualification {
        NONE(0),
        TIER_10(10),
        TIER_35(35);

        private final int minScore;
        TierQualification(int minScore) { this.minScore = minScore; }
        public int minScore() { return minScore; }
    }

    public enum ChildEffectStatus { NONE, PENDING, DONE }

    public record RationalScore(BigInteger num, BigInteger den) implements Comparable<RationalScore> {
        public RationalScore {
            Objects.requireNonNull(num, "num");
            Objects.requireNonNull(den, "den");
            if (den.signum() <= 0) throw new IllegalArgumentException("den must be > 0");
            BigInteger g = num.gcd(den);
            num = num.divide(g);
            den = den.divide(g);
        }

        public static RationalScore parse(String text) {
            String[] parts = Objects.requireNonNull(text, "score").split("/", -1);
            if (parts.length != 2) throw new IllegalArgumentException("malformed rational score: " + text);
            return new RationalScore(new BigInteger(parts[0]), new BigInteger(parts[1]));
        }

        public RationalScore add(RationalScore other) {
            BigInteger n = this.num.multiply(other.den).add(other.num.multiply(this.den));
            BigInteger d = this.den.multiply(other.den);
            return new RationalScore(n, d);
        }

        @Override
        public int compareTo(RationalScore other) {
            return this.num.multiply(other.den).compareTo(other.num.multiply(this.den));
        }
    }

    /** Exact rational qualification: >= 35 -> TIER_35; else >= 10 -> TIER_10; else NONE (mutually exclusive). */
    public static TierQualification qualifyTier(BigInteger scoreNum, BigInteger scoreDen) {
        Objects.requireNonNull(scoreNum, "scoreNum");
        Objects.requireNonNull(scoreDen, "scoreDen");
        if (scoreDen.signum() <= 0) throw new IllegalArgumentException("scoreDen must be > 0");
        if (scoreNum.compareTo(TIER_35_THRESHOLD.multiply(scoreDen)) >= 0) {
            return TierQualification.TIER_35;
        }
        if (scoreNum.compareTo(TIER_10_THRESHOLD.multiply(scoreDen)) >= 0) {
            return TierQualification.TIER_10;
        }
        return TierQualification.NONE;
    }

    /** Frozen chapter schema tag for an explicit optional Slimefun personal-choice definition. */
    public static final String SF_CHOICE_FREEZE_SCHEMA = "p3-sf-choice-freeze/v1";
    public static final String SF_CHOICE_APPROVED_BY = "ROOT";
    public static final String SF_CHOICE_RECEIPT_KIND = "PERSONAL_CHOICE";

    /** Frozen binding source of an SF personal-choice definition inside the chapter rewardDefinition. */
    public record SlimefunChoiceBinding(String seasonId, int chapterId, String choiceId, String receiptKind) {
        public SlimefunChoiceBinding {
            if (seasonId == null || !seasonId.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("invalid slimefunChoice binding seasonId");
            }
            if (chapterId < 1 || chapterId > 16) {
                throw new IllegalArgumentException("invalid slimefunChoice binding chapterId: " + chapterId);
            }
            if (choiceId == null || !choiceId.matches("[A-Za-z0-9_-]{1,48}")) {
                throw new IllegalArgumentException("invalid slimefunChoice binding choiceId");
            }
            if (!SF_CHOICE_RECEIPT_KIND.equals(receiptKind)) {
                throw new IllegalArgumentException("slimefunChoice binding must target PERSONAL_CHOICE receipts");
            }
        }
    }

    /**
     * Complete frozen catalog + Root approval snapshot embedded in the frozen chapter JSON.
     * Nothing here is loaded from an external mutable file or reconstructed from a digest alone.
     */
    public record FrozenSlimefunChoice(
            String approvedBy,
            SettlementContext settlement,
            SlimefunFrozenRewardCatalog.FrozenCatalog catalog,
            SlimefunRewardApproval.FrozenApproval approval,
            SlimefunChoiceBinding binding,
            List<RewardLine> lines) {
        public FrozenSlimefunChoice {
            if (!SF_CHOICE_APPROVED_BY.equals(approvedBy)) {
                throw new IllegalArgumentException("slimefunChoice must be frozen as approvedBy=ROOT");
            }
            if (settlement == null) throw new IllegalArgumentException("slimefunChoice settlement context missing");
            if (catalog == null) throw new IllegalArgumentException("slimefunChoice catalog missing");
            if (approval == null) throw new IllegalArgumentException("slimefunChoice approval missing");
            if (binding == null) throw new IllegalArgumentException("slimefunChoice binding missing");
            if (lines == null || lines.isEmpty()) {
                throw new IllegalArgumentException("slimefunChoice lines must be non-empty");
            }
            if (lines.size() > SlimefunRewardEligibility.MAX_GROUP_LINES) {
                throw new IllegalArgumentException("too many slimefunChoice lines: " + lines.size());
            }
            if (!SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(settlement.slimefunVersion())
                    || !SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(approval.slimefunVersion())) {
                throw new IllegalArgumentException("slimefunChoice requires verified version "
                        + SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);
            }
            if (!approval.catalogDigestSha256().equals(catalog.digestSha256())) {
                throw new IllegalArgumentException("slimefunChoice approval catalog digest mismatch (APPROVAL_STALE)");
            }
            if (settlement.frozenEra() != (binding.chapterId() - 1) / 4) {
                throw new IllegalArgumentException("slimefunChoice settlement era does not match chapter era");
            }
            TreeMap<String, RewardLine> byRawId = new TreeMap<>();
            List<RewardLine> sorted = new ArrayList<>(lines.size());
            int sfCount = 0;
            for (RewardLine line : lines) {
                if (line == null || line.kind() == null) {
                    throw new IllegalArgumentException("null slimefunChoice line");
                }
                if (line.kind() != LineKind.SLIMEFUN_ITEM && line.kind() != LineKind.VANILLA_MATERIAL) {
                    throw new IllegalArgumentException("slimefunChoice rejects non SF/vanilla typed line kind: " + line.kind());
                }
                int q = line.quantity();
                if (q < SlimefunRewardEligibility.MIN_QUANTITY || q > SlimefunRewardEligibility.MAX_QUANTITY) {
                    throw new IllegalArgumentException("invalid slimefunChoice line quantity: " + q);
                }
                if (line.kind() == LineKind.SLIMEFUN_ITEM) {
                    if (!SlimefunFrozenRewardCatalog.validId(line.id())) {
                        throw new IllegalArgumentException("invalid slimefunChoice SF id: " + line.id());
                    }
                    sfCount++;
                } else if (!UnifiedRewardCatalog.defaultPureItemKeyCheck(line.id())) {
                    throw new IllegalArgumentException("invalid slimefunChoice vanilla id: " + line.id());
                }
                if (byRawId.putIfAbsent(line.id(), line) != null) {
                    throw new IllegalArgumentException("duplicate/ambiguous raw id across slimefunChoice lines: " + line.id());
                }
                sorted.add(line);
            }
            if (sfCount == 0) {
                throw new IllegalArgumentException("slimefunChoice requires at least one SLIMEFUN_ITEM line");
            }
            sorted.sort((a, b) -> {
                int byKind = Integer.compare(a.kind().ordinal(), b.kind().ordinal());
                return byKind != 0 ? byKind : a.id().compareTo(b.id());
            });
            // Root approval may omit unrelated catalog entries, but every approved id must be catalogued.
            for (String approvedId : approval.entries().keySet()) {
                if (catalog.lookup(approvedId).isEmpty()) {
                    throw new IllegalArgumentException("slimefunChoice approval id not in frozen catalog: " + approvedId);
                }
            }
            // Every SF reward line must be statically valid under this same frozen catalog/approval/era.
            for (RewardLine line : sorted) {
                if (line.kind() != LineKind.SLIMEFUN_ITEM) continue;
                var catalogEntry = catalog.lookup(line.id()).orElseThrow(
                        () -> new IllegalArgumentException("slimefunChoice SF id not in frozen catalog: " + line.id()));
                if (catalogEntry.minEra() > settlement.frozenEra()) {
                    throw new IllegalArgumentException("slimefunChoice SF id era too high: " + line.id());
                }
                var approvalEntry = approval.lookup(line.id()).orElseThrow(
                        () -> new IllegalArgumentException("slimefunChoice SF id missing Root approval: " + line.id()));
                if (!approvalEntry.safetyApproved()) {
                    throw new IllegalArgumentException("slimefunChoice SF id not safety approved: " + line.id());
                }
                if (!approvalEntry.researchMappingVerified()) {
                    throw new IllegalArgumentException("slimefunChoice SF id research mapping not verified: " + line.id());
                }
                if (approvalEntry.researchClaim().kind() == SlimefunRewardApproval.ResearchKind.NO_RESEARCH
                        && !approvalEntry.noResearchApproved()) {
                    throw new IllegalArgumentException("slimefunChoice SF id lacks explicit no-research approval: " + line.id());
                }
            }
            lines = List.copyOf(sorted);
        }
    }

    public record FrozenChoiceOption(
            String choiceId,
            int tierMinScore,
            Map<String, Integer> rewards,
            FrozenSlimefunChoice slimefunChoice,
            TechBoxRewardModels.FrozenTechBox techBox) {
        public FrozenChoiceOption {
            if (choiceId == null || !choiceId.matches("[A-Za-z0-9_-]{1,48}")) {
                throw new IllegalArgumentException("invalid choiceId: " + choiceId);
            }
            if (tierMinScore != 10 && tierMinScore != 35) {
                throw new IllegalArgumentException("invalid tierMinScore: " + tierMinScore);
            }
            if (rewards == null || rewards.isEmpty()) {
                throw new IllegalArgumentException("choice rewards must be non-empty: " + choiceId);
            }
            rewards = Collections.unmodifiableMap(new TreeMap<>(rewards));
            if (slimefunChoice != null && techBox != null) {
                throw new IllegalArgumentException("choice cannot be both slimefunChoice and techBox: " + choiceId);
            }
            if (slimefunChoice != null) {
                if (!choiceId.equals(slimefunChoice.binding().choiceId())) {
                    throw new IllegalArgumentException("slimefunChoice binding choiceId mismatch for " + choiceId);
                }
                TreeMap<String, Integer> projected = new TreeMap<>();
                for (RewardLine line : slimefunChoice.lines()) projected.put(line.id(), line.quantity());
                if (!projected.equals(rewards)) {
                    throw new IllegalArgumentException("slimefunChoice lines must exactly match rewards map for " + choiceId);
                }
            }
            if (techBox != null && !choiceId.equals(techBox.binding().choiceId())) {
                throw new IllegalArgumentException("techBox binding choiceId mismatch for " + choiceId);
            }
        }

        /** Backward-compatible constructor for legacy (non-SF) frozen choice options. */
        public FrozenChoiceOption(String choiceId, int tierMinScore, Map<String, Integer> rewards) {
            this(choiceId, tierMinScore, rewards, null, null);
        }

        /** Backward-compatible constructor for SF-only frozen choice options. */
        public FrozenChoiceOption(String choiceId, int tierMinScore, Map<String, Integer> rewards,
                                  FrozenSlimefunChoice slimefunChoice) {
            this(choiceId, tierMinScore, rewards, slimefunChoice, null);
        }
    }

    public record FrozenChapterRewardSpec(
            List<FrozenChoiceOption> tier10Choices,
            List<FrozenChoiceOption> tier35Choices,
            String guaranteedMementoId,
            String guaranteedMementoLabel,
            boolean oneTierChoiceOnly) {
        public FrozenChapterRewardSpec {
            tier10Choices = tier10Choices == null ? List.of() : List.copyOf(tier10Choices);
            tier35Choices = tier35Choices == null ? List.of() : List.copyOf(tier35Choices);
        }

        public List<FrozenChoiceOption> optionsForTier(TierQualification tier) {
            return switch (tier) {
                case TIER_35 -> tier35Choices;
                case TIER_10 -> tier10Choices;
                case NONE -> List.of();
            };
        }
    }

    public record PersistedChoiceReceipt(
            String receiptId,
            int chapterId,
            UUID player,
            TierQualification tier,
            ReceiptStatus status,
            String lockedChoiceId,
            Map<String, Map<String, Integer>> options,
            ChildEffectStatus materialEffectStatus,
            ChildEffectStatus entitlementEffectStatus,
            Optional<SlimefunFrozenChoiceEvidence> slimefunEvidence) {
        public PersistedChoiceReceipt {
            slimefunEvidence = slimefunEvidence == null ? Optional.empty() : slimefunEvidence;
        }

        public PersistedChoiceReceipt(
                String receiptId, int chapterId, UUID player, TierQualification tier, ReceiptStatus status,
                String lockedChoiceId, Map<String, Map<String, Integer>> options,
                ChildEffectStatus materialEffectStatus, ChildEffectStatus entitlementEffectStatus) {
            this(receiptId, chapterId, player, tier, status, lockedChoiceId, options,
                    materialEffectStatus, entitlementEffectStatus, Optional.empty());
        }
    }

    public record PersistedMementoReceipt(
            String receiptId,
            int chapterId,
            UUID player,
            String mementoId,
            String label,
            ReceiptStatus status) {}

    /** Immutable attached entitlement definition parsed only from frozen chapter content. */
    public record FrozenAttachedEntitlements(
            Map<EntitlementKind, Long> tier10,
            Map<EntitlementKind, Long> tier35) {
        public static final FrozenAttachedEntitlements EMPTY =
                new FrozenAttachedEntitlements(Map.of(), Map.of());

        public FrozenAttachedEntitlements {
            tier10 = tier10 == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(tier10));
            tier35 = tier35 == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(tier35));
        }

        public Map<EntitlementKind, Long> forTier(TierQualification tier) {
            return switch (tier) {
                case TIER_35 -> tier35;
                case TIER_10 -> tier10;
                case NONE -> Map.of();
            };
        }

        public boolean isEmpty() { return tier10.isEmpty() && tier35.isEmpty(); }
    }

    /** Independent chapter contribution-bonus receipt; separate from pool/choice/memento receipts. */
    public record PersistedBonusReceipt(
            String receiptId,
            int chapterId,
            UUID player,
            TierQualification tier,
            Map<EntitlementKind, Long> coupons,
            ReceiptStatus status) {
        public PersistedBonusReceipt {
            coupons = coupons == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(coupons));
        }
    }

    public record ClassifiedRewardPayload(
            Map<String, Integer> vanillaMaterials,
            Map<EntitlementKind, Long> accountEntitlements,
            Map<String, Integer> unresolvedTypedStubs,
            Map<String, Integer> displayMementos) {
        public ClassifiedRewardPayload {
            displayMementos = displayMementos == null ? Map.of()
                    : Collections.unmodifiableMap(new TreeMap<>(displayMementos));
        }
        public boolean hasUnresolvedStubs() { return !unresolvedTypedStubs.isEmpty(); }
        public boolean hasVanillaMaterials() { return !vanillaMaterials.isEmpty(); }
        public boolean hasAccountEntitlements() { return !accountEntitlements.isEmpty(); }
        public boolean hasDisplayMementos() { return !displayMementos.isEmpty(); }

        /**
         * Complete material-child delivery map: ordinary vanilla materials plus the three
         * known high-tier PDC display collectibles. Used by the existing atomic material
         * sub-receipt so both kinds are preflighted/staged/written in one package.
         */
        public Map<String, Integer> materialDeliveryItems() {
            TreeMap<String, Integer> out = new TreeMap<>(vanillaMaterials);
            for (var e : displayMementos.entrySet()) {
                if (out.putIfAbsent(e.getKey(), e.getValue()) != null) {
                    throw new IllegalArgumentException("ambiguous display memento key: " + e.getKey());
                }
            }
            return Collections.unmodifiableMap(out);
        }
    }

    /**
     * Strictly classifies reward keys into vanilla materials, grantable account entitlements,
     * unresolved typed stubs, and the three known high-tier display memento choice keys
     * (NEVER flattens typed keys into Bukkit Materials).
     */
    public static ClassifiedRewardPayload classifyRewardMap(Map<String, Integer> rawRewards) {
        TreeMap<String, Integer> vanilla = new TreeMap<>();
        EnumMap<EntitlementKind, Long> entitlements = new EnumMap<>(EntitlementKind.class);
        TreeMap<String, Integer> unresolved = new TreeMap<>();
        TreeMap<String, Integer> displayMementos = new TreeMap<>();
        if (rawRewards != null) {
            for (var e : rawRewards.entrySet()) {
                String k = e.getKey();
                int qty = e.getValue() == null ? 0 : e.getValue();
                if (k == null || qty <= 0) {
                    throw new IllegalArgumentException("invalid reward entry: " + k + ":" + qty);
                }
                Optional<EntitlementKind> ek = EntitlementKind.fromKey(k);
                if (ek.isPresent()) {
                    if (ek.get().isGrantableNumeric()) {
                        entitlements.merge(ek.get(), (long) qty, Math::addExact);
                    } else {
                        unresolved.merge(k, qty, Math::addExact);
                    }
                } else if (TypedMementoCatalog.isChoiceDisplayMementoId(k) && qty == 1) {
                    displayMementos.merge(k, qty, Math::addExact);
                } else if (k.startsWith("MEMENTO_") || k.startsWith("PET_") || k.startsWith("TECH_BOX_")
                        || k.startsWith("CUSTOM_") || k.startsWith("SF_") || k.startsWith("COUPON_")
                        || "XP".equals(k) || "EXPERIENCE".equals(k)) {
                    unresolved.merge(k, qty, Math::addExact);
                } else if (UnifiedRewardCatalog.defaultPureItemKeyCheck(k)) {
                    vanilla.merge(k, qty, Math::addExact);
                } else {
                    unresolved.merge(k, qty, Math::addExact);
                }
            }
        }
        return new ClassifiedRewardPayload(
                Collections.unmodifiableMap(vanilla),
                Collections.unmodifiableMap(entitlements),
                Collections.unmodifiableMap(unresolved),
                Collections.unmodifiableMap(displayMementos));
    }

    /**
     * Parses `rewardDefinition` from the immutable frozen chapter JSON persisted in SeasonLedger.
     * Returns Optional.empty() if the frozen payload has no `rewardDefinition` object.
     */
    public static Optional<FrozenChapterRewardSpec> parseFrozenRewardSpec(String frozenCanonicalUtf8Json) {
        if (frozenCanonicalUtf8Json == null || frozenCanonicalUtf8Json.isBlank()) return Optional.empty();
        JsonElement rootEl = JsonParser.parseString(frozenCanonicalUtf8Json);
        if (!rootEl.isJsonObject()) return Optional.empty();
        JsonObject root = rootEl.getAsJsonObject();
        JsonElement rdEl = root.get("rewardDefinition");
        if ((rdEl == null || rdEl.isJsonNull()) && root.has("chapter") && root.get("chapter").isJsonObject()) {
            rdEl = root.getAsJsonObject("chapter").get("rewardDefinition");
        }
        if (rdEl == null || rdEl.isJsonNull() || !rdEl.isJsonObject()) return Optional.empty();
        JsonObject rd = rdEl.getAsJsonObject();

        List<FrozenChoiceOption> t10 = parseChoiceArray(rd.get("tier10Choices"), 10);
        List<FrozenChoiceOption> t35 = parseChoiceArray(rd.get("tier35Choices"), 35);
        String mementoId = optString(rd, "guaranteedMementoId");
        String mementoLabel = optString(rd, "guaranteedMementoLabel");
        boolean oneTierOnly = !rd.has("oneTierChoiceOnly") || rd.get("oneTierChoiceOnly").getAsBoolean();

        if (t10.isEmpty() && t35.isEmpty() && (mementoId == null || mementoId.isBlank())) {
            return Optional.empty();
        }
        return Optional.of(new FrozenChapterRewardSpec(t10, t35, mementoId, mementoLabel == null ? "" : mementoLabel, oneTierOnly));
    }

    private static List<FrozenChoiceOption> parseChoiceArray(JsonElement el, int expectedMin) {
        if (el == null || el.isJsonNull() || !el.isJsonArray()) return List.of();
        JsonArray arr = el.getAsJsonArray();
        List<FrozenChoiceOption> out = new ArrayList<>(arr.size());
        Set<String> seen = new HashSet<>();
        for (JsonElement item : arr) {
            JsonObject obj = item.getAsJsonObject();
            String cid = obj.get("choiceId").getAsString();
            int min = obj.get("tierMinScore").getAsInt();
            if (min != expectedMin) {
                throw new IllegalArgumentException("tierMinScore mismatch for " + cid + ": expected " + expectedMin + " got " + min);
            }
            if (!seen.add(cid)) {
                throw new IllegalArgumentException("duplicate choiceId in frozen rewardDefinition: " + cid);
            }
            if (obj.has("typedCandidates")) {
                throw new IllegalArgumentException("typedCandidates are not allowed in frozen chapter choices: " + cid);
            }
            JsonObject rewObj = obj.getAsJsonObject("rewards");
            TreeMap<String, Integer> map = new TreeMap<>();
            for (var e : rewObj.entrySet()) {
                int q = e.getValue().getAsInt();
                if (q <= 0) throw new IllegalArgumentException("non-positive reward qty in " + cid);
                map.put(e.getKey(), q);
            }
            FrozenSlimefunChoice sfChoice = null;
            if (obj.has("slimefunChoice")) {
                JsonElement sfEl = obj.get("slimefunChoice");
                if (sfEl == null || sfEl.isJsonNull() || !sfEl.isJsonObject()) {
                    throw new IllegalArgumentException("slimefunChoice must be an object for " + cid);
                }
                sfChoice = parseSlimefunChoice(sfEl.getAsJsonObject(), cid);
            }
            TechBoxRewardModels.FrozenTechBox techBox = null;
            if (obj.has("techBox")) {
                JsonElement boxEl = obj.get("techBox");
                if (boxEl == null || boxEl.isJsonNull() || !boxEl.isJsonObject()) {
                    throw new IllegalArgumentException("techBox must be an object for " + cid);
                }
                techBox = TechBoxRewardModels.parseTechBox(boxEl.getAsJsonObject(), cid);
            }
            out.add(new FrozenChoiceOption(cid, min, map, sfChoice, techBox));
        }
        return List.copyOf(out);
    }

    private static FrozenSlimefunChoice parseSlimefunChoice(JsonObject sf, String parentChoiceId) {
        requireExactKeys(sf, "slimefunChoice",
                Set.of("schema", "approvedBy", "settlementEra", "slimefunVersion", "binding", "catalog", "approval", "lines"));
        if (!SF_CHOICE_FREEZE_SCHEMA.equals(requireString(sf, "schema", "slimefunChoice.schema"))) {
            throw new IllegalArgumentException("unsupported slimefunChoice schema");
        }
        String approvedBy = requireString(sf, "approvedBy", "slimefunChoice.approvedBy");
        if (!SF_CHOICE_APPROVED_BY.equals(approvedBy)) {
            throw new IllegalArgumentException("slimefunChoice approvedBy must be ROOT");
        }
        int settlementEra = requireNonNegativeInt(sf, "settlementEra", "slimefunChoice.settlementEra");
        String slimefunVersion = requireString(sf, "slimefunVersion", "slimefunChoice.slimefunVersion");
        if (!SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(slimefunVersion)) {
            throw new IllegalArgumentException("slimefunChoice version must be "
                    + SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);
        }

        JsonObject bindingObj = requireObject(sf, "binding", "slimefunChoice.binding");
        requireExactKeys(bindingObj, "slimefunChoice.binding",
                Set.of("seasonId", "chapterId", "choiceId", "receiptKind"));
        SlimefunChoiceBinding binding = new SlimefunChoiceBinding(
                requireString(bindingObj, "seasonId", "binding.seasonId"),
                requireNonNegativeInt(bindingObj, "chapterId", "binding.chapterId"),
                requireString(bindingObj, "choiceId", "binding.choiceId"),
                requireString(bindingObj, "receiptKind", "binding.receiptKind"));
        if (!binding.choiceId().equals(parentChoiceId)) {
            throw new IllegalArgumentException("slimefunChoice binding choiceId mismatch: " + parentChoiceId);
        }

        JsonObject catalogObj = requireObject(sf, "catalog", "slimefunChoice.catalog");
        requireExactKeys(catalogObj, "slimefunChoice.catalog", Set.of("sourceVersion", "entries"));
        String sourceVersion = requireString(catalogObj, "sourceVersion", "catalog.sourceVersion");
        JsonArray catalogEntries = requireArray(catalogObj, "entries", "catalog.entries");
        TreeMap<String, CatalogEntry> catalogMap = new TreeMap<>();
        for (JsonElement el : catalogEntries) {
            if (el == null || !el.isJsonObject()) {
                throw new IllegalArgumentException("catalog entry must be an object");
            }
            JsonObject entryObj = el.getAsJsonObject();
            requireExactKeys(entryObj, "catalog.entry", Set.of("id", "minEra"));
            String id = requireString(entryObj, "id", "catalog.entry.id");
            if (!SlimefunFrozenRewardCatalog.validId(id)) {
                throw new IllegalArgumentException("invalid slimefun catalog id: " + id);
            }
            int minEra = requireNonNegativeInt(entryObj, "minEra", "catalog.entry.minEra");
            if (minEra < SlimefunRewardEligibility.MIN_ERA || minEra > SlimefunRewardEligibility.MAX_ERA) {
                throw new IllegalArgumentException("invalid minEra for " + id + ": " + minEra);
            }
            if (catalogMap.put(id, new CatalogEntry(id, minEra)) != null) {
                throw new IllegalArgumentException("duplicate slimefun catalog id: " + id);
            }
        }
        if (catalogMap.isEmpty()) throw new IllegalArgumentException("slimefunChoice catalog entries must be non-empty");
        SlimefunFrozenRewardCatalog.FrozenCatalog catalog = new SlimefunFrozenRewardCatalog.FrozenCatalog(
                sourceVersion, catalogMap, SlimefunFrozenRewardCatalog.computeDigest(catalogMap));

        JsonObject approvalObj = requireObject(sf, "approval", "slimefunChoice.approval");
        requireExactKeys(approvalObj, "slimefunChoice.approval", Set.of("approvalId", "entries"));
        String approvalId = requireString(approvalObj, "approvalId", "approval.approvalId");
        JsonArray approvalEntries = requireArray(approvalObj, "entries", "approval.entries");
        TreeMap<String, ApprovalEntry> approvalMap = new TreeMap<>();
        for (JsonElement el : approvalEntries) {
            if (el == null || !el.isJsonObject()) {
                throw new IllegalArgumentException("approval entry must be an object");
            }
            JsonObject entryObj = el.getAsJsonObject();
            requireExactKeys(entryObj, "approval.entry", Set.of("id", "safetyApproved", "researchMappingVerified",
                    "researchKind", "researchKey", "researchId", "noResearchApproved"));
            String id = requireString(entryObj, "id", "approval.entry.id");
            boolean safetyApproved = requireBoolean(entryObj, "safetyApproved", "approval.entry.safetyApproved");
            boolean mappingVerified = requireBoolean(entryObj, "researchMappingVerified",
                    "approval.entry.researchMappingVerified");
            boolean noResearchApproved = requireBoolean(entryObj, "noResearchApproved",
                    "approval.entry.noResearchApproved");
            String researchKind = requireString(entryObj, "researchKind", "approval.entry.researchKind");
            JsonElement keyEl = entryObj.get("researchKey");
            JsonElement idEl = entryObj.get("researchId");
            ResearchClaim claim;
            if ("HAS_RESEARCH".equals(researchKind)) {
                if (keyEl == null || !keyEl.isJsonPrimitive() || !keyEl.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("HAS_RESEARCH requires string researchKey for " + id);
                }
                if (idEl == null || !idEl.isJsonPrimitive() || !idEl.getAsJsonPrimitive().isNumber()) {
                    throw new IllegalArgumentException("HAS_RESEARCH requires numeric researchId for " + id);
                }
                String rawId = idEl.getAsString();
                if (!rawId.matches("0|[1-9][0-9]{0,17}")) {
                    throw new IllegalArgumentException("invalid researchId for " + id);
                }
                long researchId;
                try {
                    researchId = Long.parseLong(rawId);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("invalid researchId for " + id, ex);
                }
                claim = ResearchClaim.hasResearch(keyEl.getAsString(), researchId);
            } else if ("NO_RESEARCH".equals(researchKind)) {
                if (keyEl == null || !keyEl.isJsonNull() || idEl == null || !idEl.isJsonNull()) {
                    throw new IllegalArgumentException("NO_RESEARCH requires null researchKey/researchId for " + id);
                }
                claim = ResearchClaim.noResearch();
            } else {
                throw new IllegalArgumentException("unknown researchKind for " + id + ": " + researchKind);
            }
            ApprovalEntry entry = new ApprovalEntry(id, safetyApproved, mappingVerified, claim, noResearchApproved);
            if (approvalMap.put(id, entry) != null) {
                throw new IllegalArgumentException("duplicate slimefun approval id: " + id);
            }
        }
        if (approvalMap.isEmpty()) throw new IllegalArgumentException("slimefunChoice approval entries must be non-empty");
        FrozenApproval approval = new FrozenApproval(approvalId, slimefunVersion, catalog.digestSha256(), approvalMap);

        JsonArray rawLines = requireArray(sf, "lines", "slimefunChoice.lines");
        List<RewardLine> lines = new ArrayList<>(rawLines.size());
        for (JsonElement el : rawLines) {
            if (el == null || !el.isJsonObject()) {
                throw new IllegalArgumentException("slimefunChoice line must be an object");
            }
            JsonObject lineObj = el.getAsJsonObject();
            requireExactKeys(lineObj, "slimefunChoice.line", Set.of("kind", "id", "qty"));
            String kindRaw = requireString(lineObj, "kind", "line.kind");
            LineKind kind = switch (kindRaw) {
                case "SLIMEFUN_ITEM" -> LineKind.SLIMEFUN_ITEM;
                case "VANILLA_MATERIAL" -> LineKind.VANILLA_MATERIAL;
                default -> throw new IllegalArgumentException("unsupported slimefunChoice line kind: " + kindRaw);
            };
            lines.add(new RewardLine(kind,
                    requireString(lineObj, "id", "line.id"),
                    requireNonNegativeInt(lineObj, "qty", "line.qty")));
        }
        return new FrozenSlimefunChoice(approvedBy,
                new SettlementContext(settlementEra, slimefunVersion),
                catalog, approval, binding, lines);
    }

    private static void requireExactKeys(JsonObject obj, String name, Set<String> expected) {
        if (!obj.keySet().equals(expected)) {
            throw new IllegalArgumentException("unexpected/missing fields in " + name + ": " + obj.keySet());
        }
    }

    private static JsonObject requireObject(JsonObject parent, String key, String name) {
        JsonElement el = parent.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonObject()) {
            throw new IllegalArgumentException(name + " must be an object");
        }
        return el.getAsJsonObject();
    }

    private static JsonArray requireArray(JsonObject parent, String key, String name) {
        JsonElement el = parent.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonArray()) {
            throw new IllegalArgumentException(name + " must be an array");
        }
        return el.getAsJsonArray();
    }

    private static String requireString(JsonObject parent, String key, String name) {
        JsonElement el = parent.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(name + " must be a string");
        }
        return el.getAsString();
    }

    private static boolean requireBoolean(JsonObject parent, String key, String name) {
        JsonElement el = parent.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(name + " must be a boolean");
        }
        return el.getAsBoolean();
    }

    private static int requireNonNegativeInt(JsonObject parent, String key, String name) {
        JsonElement el = parent.get(key);
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(name + " must be an exact integer");
        }
        String raw = el.getAsString();
        if (!raw.matches("0|[1-9][0-9]{0,8}")) {
            throw new IllegalArgumentException(name + " must be a canonical non-negative integer");
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + " is out of range", ex);
        }
    }

    private static String optString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el == null || el.isJsonNull()) ? null : el.getAsString();
    }

    /**
     * Parses the task-37 attached entitlement fields from immutable frozen chapter JSON.
     * Missing fields are the backward-compatible old format and intentionally yield EMPTY.
     * Present fields fail closed unless they are exactly the authorized 9/18 TPA grants.
     */
    public static FrozenAttachedEntitlements parseAttachedEntitlements(String frozenCanonicalUtf8Json) {
        if (frozenCanonicalUtf8Json == null || frozenCanonicalUtf8Json.isBlank()) {
            return FrozenAttachedEntitlements.EMPTY;
        }
        JsonElement rootEl = JsonParser.parseString(frozenCanonicalUtf8Json);
        if (!rootEl.isJsonObject()) return FrozenAttachedEntitlements.EMPTY;
        JsonObject root = rootEl.getAsJsonObject();
        JsonElement rdEl = root.get("rewardDefinition");
        if ((rdEl == null || rdEl.isJsonNull()) && root.has("chapter") && root.get("chapter").isJsonObject()) {
            rdEl = root.getAsJsonObject("chapter").get("rewardDefinition");
        }
        if (rdEl == null || rdEl.isJsonNull() || !rdEl.isJsonObject()) {
            return FrozenAttachedEntitlements.EMPTY;
        }
        JsonObject rd = rdEl.getAsJsonObject();
        Map<EntitlementKind, Long> t10 = parseAttachedTier(
                rd, "tier10AttachedEntitlements", TIER10_ATTACHED_TPA_COUPONS);
        Map<EntitlementKind, Long> t35 = parseAttachedTier(
                rd, "tier35AttachedEntitlements", TIER35_ATTACHED_TPA_COUPONS);
        return t10.isEmpty() && t35.isEmpty()
                ? FrozenAttachedEntitlements.EMPTY
                : new FrozenAttachedEntitlements(t10, t35);
    }

    private static Map<EntitlementKind, Long> parseAttachedTier(JsonObject rewardDefinition,
                                                                  String key,
                                                                  int expectedQty) {
        JsonElement el = rewardDefinition.get(key);
        if (el == null || el.isJsonNull()) return Map.of();
        if (!el.isJsonObject()) {
            throw new IllegalArgumentException("attached entitlement field must be an object: " + key);
        }
        JsonObject obj = el.getAsJsonObject();
        if (!obj.has(ATTACHED_COUPON_KEY) || !obj.keySet().stream().allMatch(k -> k.equals(ATTACHED_COUPON_KEY)||k.equals("PUBLIC_ROUTE_COUPON"))) {
            throw new IllegalArgumentException("unauthorized or multiple attached entitlements at " + key);
        }
        JsonElement qtyEl = obj.get(ATTACHED_COUPON_KEY);
        if (qtyEl == null || qtyEl.isJsonNull() || !qtyEl.isJsonPrimitive()
                || !qtyEl.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("attached entitlement quantity must be an exact integer at " + key);
        }
        EntitlementKind kind = EntitlementKind.fromKey(ATTACHED_COUPON_KEY).orElseThrow(
                () -> new IllegalArgumentException("unknown attached entitlement kind: " + ATTACHED_COUPON_KEY));
        if (!kind.isGrantableNumeric()) {
            throw new IllegalArgumentException("attached entitlement is not grantable: " + kind);
        }
        int qty;
        try {
            String raw = qtyEl.getAsString();
            if (!raw.matches("[+-]?\\d+")) throw new NumberFormatException("non-integer: " + raw);
            qty = Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("attached entitlement quantity must be an exact integer at " + key, ex);
        }
        if (qty <= 0 || qty != expectedQty) {
            throw new IllegalArgumentException("attached entitlement quantity for " + key
                    + " must be exactly " + expectedQty + ", got " + qty);
        }
        if(obj.has("PUBLIC_ROUTE_COUPON")){
            var route=obj.get("PUBLIC_ROUTE_COUPON");
            int expectedRoute=expectedQty;
            if(!route.isJsonPrimitive()||!route.getAsJsonPrimitive().isNumber()||!route.getAsString().equals(Integer.toString(expectedRoute)))
                throw new IllegalArgumentException("invalid attached public route coupons");
            return Map.of(kind,(long)expectedQty,EntitlementKind.PUBLIC_ROUTE_COUPON,(long)expectedRoute);
        }
        return Map.of(kind, (long) expectedQty);
    }

    public static String encodeChoiceOptions(List<FrozenChoiceOption> options) {
        if (options == null || options.isEmpty()) return "-";
        StringBuilder sb = new StringBuilder();
        for (FrozenChoiceOption o : options) {
            if (sb.length() > 0) sb.append(';');
            sb.append(o.choiceId()).append('=').append(SeasonModels.encodeItems(o.rewards()));
        }
        return sb.toString();
    }

    public static Map<String, Map<String, Integer>> decodeChoiceOptions(String raw) {
        if (raw == null || raw.isEmpty() || "-".equals(raw)) return Map.of();
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        for (String part : raw.split(";", -1)) {
            int eq = part.indexOf('=');
            if (eq <= 0 || eq == part.length() - 1) throw new IllegalArgumentException("malformed choice option: " + part);
            String cid = part.substring(0, eq);
            Map<String, Integer> items = SeasonModels.decodeItems(part.substring(eq + 1));
            if (items.isEmpty()) throw new IllegalArgumentException("empty items for choice option: " + cid);
            if (out.putIfAbsent(cid, items) != null) throw new IllegalArgumentException("duplicate choiceId: " + cid);
        }
        return Collections.unmodifiableMap(out);
    }

    public static String encodeLabelB64(String utf8) {
        if (utf8 == null || utf8.isEmpty()) return "-";
        return Base64.getEncoder().encodeToString(utf8.getBytes(StandardCharsets.UTF_8));
    }

    public static String decodeLabelB64(String b64) {
        if (b64 == null || b64.isEmpty() || "-".equals(b64)) return "";
        return new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
    }
}
