package io.wasteland.progression.season;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import io.wasteland.progression.season.TypedChapterRewardModels.TierQualification;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.CatalogEntry;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.FrozenCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ApprovalEntry;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.ResearchClaim;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.RewardLine;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.SettlementContext;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Frozen technology loot-box specification, deterministic selection and durable result codec.
 *
 * <p>This is a pure model/codec class: it never opens a ledger, never touches Bukkit inventory,
 * never unlocks research and never grants anything. The frozen box spec is embedded in the
 * existing personal choice option ({@code techBox} next to {@code rewards}); the rolled result is
 * stored on the same existing {@code choice.c<ch>.<uuid>} receipt group ({@code boxResult}).
 * Selection happens once from a server roll and is persisted together with pity state before any
 * item write; replay/restart always reuses the stored result.</p>
 */
public final class TechBoxRewardModels {
    private TechBoxRewardModels() {}

    public static final String SPEC_SCHEMA = "p3-tech-box-freeze/v1";
    public static final String RESULT_SCHEMA = "p3-tech-box-result/v1";
    public static final String APPROVED_BY = "ROOT";
    public static final String RECEIPT_KIND = "PERSONAL_CHOICE";
    public static final String FIELD = "boxResult";
    public static final String PITY_KEY_PREFIX = "boxPity.";
    public static final int PITY_THRESHOLD = 2;
    public static final int COMPONENT_WEIGHT = 60;
    public static final int TOOL_WEIGHT = 30;
    public static final int MACHINE_WEIGHT = 10;
    private static final int MAX_QTY = 64;
    private static final int MAX_FALLBACK_LINES = 16;
    private static final String HEX64 = "[0-9a-f]{64}";
    private static final String SEASON_RE = "[A-Za-z0-9_-]{1,64}";
    private static final String BOX_ID_RE = "TECH_BOX_ERA[1-4]";
    private static final String RECEIPT_RE = "[A-Za-z0-9_.:-]{1,160}";
    private static final Set<String> SPEC_KEYS = Set.of(
            "schema", "approvedBy", "settlementEra", "slimefunVersion", "binding", "weights",
            "pity", "catalog", "approval", "categories", "fallbackVanilla", "specSha256");
    private static final Set<String> BINDING_KEYS = Set.of(
            "seasonId", "chapterId", "choiceId", "boxId", "receiptKind");
    private static final Set<String> WEIGHT_KEYS = Set.of("component", "toolOrEquipment", "machineOrRare");
    private static final Set<String> PITY_KEYS = Set.of(
            "afterConsecutiveNonAdvanced", "guaranteeOnNextOpen", "advancedCategories");
    private static final Set<String> CATEGORY_KEYS = Set.of("component", "toolOrEquipment", "machineOrRare");
    private static final Set<String> ITEM_KEYS = Set.of("kind", "id", "qty");
    private static final Set<String> RESULT_FIELDS = Set.of(
            "v", "receipt", "ch", "player", "choice", "box", "era", "spec", "before", "after",
            "guar", "mode", "cat", "roll", "pool", "lines");

    public enum Category {
        COMPONENT("component", COMPONENT_WEIGHT, false),
        TOOL_OR_EQUIPMENT("toolOrEquipment", TOOL_WEIGHT, true),
        MACHINE_OR_RARE("machineOrRare", MACHINE_WEIGHT, true);

        private final String token;
        private final int weight;
        private final boolean advanced;

        Category(String token, int weight, boolean advanced) {
            this.token = token;
            this.weight = weight;
            this.advanced = advanced;
        }

        public String token() { return token; }
        public int weight() { return weight; }
        public boolean advanced() { return advanced; }

        public static Optional<Category> fromToken(String token) {
            if (token == null) return Optional.empty();
            for (Category c : values()) if (c.token.equals(token)) return Optional.of(c);
            return Optional.empty();
        }
    }

    public record Binding(String seasonId, int chapterId, String choiceId, String boxId, String receiptKind) {
        public Binding {
            if (seasonId == null || !seasonId.matches(SEASON_RE)) {
                throw new IllegalArgumentException("invalid techBox binding seasonId");
            }
            if (chapterId < 1 || chapterId > 16) {
                throw new IllegalArgumentException("invalid techBox binding chapterId: " + chapterId);
            }
            if (choiceId == null || !choiceId.matches("[A-Za-z0-9_-]{1,48}")) {
                throw new IllegalArgumentException("invalid techBox binding choiceId");
            }
            if (boxId == null || !boxId.matches(BOX_ID_RE)) {
                throw new IllegalArgumentException("invalid techBox binding boxId: " + boxId);
            }
            if (!RECEIPT_KIND.equals(receiptKind)) {
                throw new IllegalArgumentException("techBox binding must target PERSONAL_CHOICE receipts");
            }
        }
    }

    /** One frozen candidate line inside a category; only explicit SF/vanilla kinds are allowed. */
    public record BoxItem(Category category, LineKind kind, String id, int qty) {
        public BoxItem {
            if (category == null) throw new IllegalArgumentException("category required");
            if (kind != LineKind.SLIMEFUN_ITEM && kind != LineKind.VANILLA_MATERIAL) {
                throw new IllegalArgumentException("unsupported techBox item kind: " + kind);
            }
            if (kind == LineKind.SLIMEFUN_ITEM) {
                if (!SlimefunFrozenRewardCatalog.validId(id)) {
                    throw new IllegalArgumentException("invalid techBox slimefun id: " + id);
                }
            } else if (!validVanillaId(id)) {
                throw new IllegalArgumentException("invalid techBox vanilla id: " + id);
            }
            if (qty < 1 || qty > MAX_QTY) {
                throw new IllegalArgumentException("invalid techBox item quantity for " + id + ": " + qty);
            }
        }

        public String token() {
            return category.token() + ":" + (kind == LineKind.SLIMEFUN_ITEM ? "S" : "V") + ":" + id + ":" + qty;
        }
    }

    public record BoxLine(LineKind kind, String id, int qty) {
        public BoxLine {
            if (kind != LineKind.SLIMEFUN_ITEM && kind != LineKind.VANILLA_MATERIAL) {
                throw new IllegalArgumentException("unsupported techBox result line kind: " + kind);
            }
            if (kind == LineKind.SLIMEFUN_ITEM) {
                if (!SlimefunFrozenRewardCatalog.validId(id)) {
                    throw new IllegalArgumentException("invalid result slimefun id: " + id);
                }
            } else if (!validVanillaId(id)) {
                throw new IllegalArgumentException("invalid result vanilla id: " + id);
            }
            if (qty < 1 || qty > MAX_QTY) {
                throw new IllegalArgumentException("invalid result line quantity for " + id + ": " + qty);
            }
        }

        public String token() {
            return (kind == LineKind.SLIMEFUN_ITEM ? "S" : "V") + ":" + id + ":" + qty;
        }
    }

    /**
     * Complete frozen box definition. {@code categories} and {@code fallbackVanilla} bind the
     * actual candidate IDs + quantities; {@code specSha256} binds the whole canonical definition
     * (including catalog/approval snapshot and binding) so no free-standing TECH_BOX_STUB exists.
     */
    public record FrozenTechBox(
            String approvedBy,
            SettlementContext settlement,
            FrozenCatalog catalog,
            FrozenApproval approval,
            Binding binding,
            Map<Category, List<BoxItem>> categories,
            Map<String, Integer> fallbackVanilla,
            String specSha256) {
        public FrozenTechBox {
            if (!APPROVED_BY.equals(approvedBy)) {
                throw new IllegalArgumentException("techBox must be frozen as approvedBy=ROOT");
            }
            if (settlement == null || catalog == null || approval == null || binding == null) {
                throw new IllegalArgumentException("techBox frozen context missing");
            }
            if (!SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(settlement.slimefunVersion())
                    || !SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(approval.slimefunVersion())) {
                throw new IllegalArgumentException("techBox requires verified version "
                        + SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);
            }
            if (!approval.catalogDigestSha256().equals(catalog.digestSha256())
                    || !approval.forVerifiedVersion()) {
                throw new IllegalArgumentException("techBox approval catalog/version binding mismatch");
            }
            if (!catalog.entries().keySet().equals(approval.entries().keySet())) {
                throw new IllegalArgumentException("techBox catalog/approval id sets must match");
            }
            int expectedEra = (binding.chapterId() - 1) / 4;
            if (settlement.frozenEra() != expectedEra) {
                throw new IllegalArgumentException("techBox settlement era does not match chapter era");
            }
            String expectedBoxId = "TECH_BOX_ERA" + (expectedEra + 1);
            if (!expectedBoxId.equals(binding.boxId())) {
                throw new IllegalArgumentException("techBox boxId/chapter era mismatch: expected "
                        + expectedBoxId + " got " + binding.boxId());
            }
            if (specSha256 == null || !specSha256.matches(HEX64)) {
                throw new IllegalArgumentException("invalid techBox specSha256");
            }
            if (categories == null) throw new IllegalArgumentException("techBox categories required");
            EnumMap<Category, List<BoxItem>> clean = new EnumMap<>(Category.class);
            Set<String> seenIds = new java.util.HashSet<>();
            int sfCount = 0;
            for (Category category : Category.values()) {
                List<BoxItem> raw = categories.get(category);
                List<BoxItem> list = raw == null ? List.of() : new ArrayList<>(raw);
                for (BoxItem item : list) {
                    if (item == null || item.category() != category) {
                        throw new IllegalArgumentException("techBox category/item mismatch: " + category);
                    }
                    if (!seenIds.add(item.id())) {
                        throw new IllegalArgumentException("duplicate techBox candidate id: " + item.id());
                    }
                    validateCandidate(catalog, approval, settlement, item);
                    if (item.kind() == LineKind.SLIMEFUN_ITEM) sfCount++;
                }
                list.sort((a, b) -> {
                    int k = Integer.compare(a.kind().ordinal(), b.kind().ordinal());
                    return k != 0 ? k : a.id().compareTo(b.id());
                });
                clean.put(category, List.copyOf(list));
            }
            if (sfCount == 0) {
                throw new IllegalArgumentException("techBox requires at least one frozen Slimefun candidate");
            }
            if (fallbackVanilla == null || fallbackVanilla.isEmpty()
                    || fallbackVanilla.size() > MAX_FALLBACK_LINES) {
                throw new IllegalArgumentException("techBox fallbackVanilla must be non-empty and bounded");
            }
            TreeMap<String, Integer> fb = new TreeMap<>();
            for (var e : fallbackVanilla.entrySet()) {
                String id = e.getKey();
                int qty = e.getValue() == null ? 0 : e.getValue();
                if (!validVanillaId(id) || qty < 1 || qty > MAX_QTY) {
                    throw new IllegalArgumentException("invalid techBox fallback entry: " + id + ":" + qty);
                }
                var cls = TypedChapterRewardModels.classifyRewardMap(Map.of(id, qty));
                if (!cls.hasVanillaMaterials() || cls.hasUnresolvedStubs()
                        || cls.hasAccountEntitlements() || cls.hasDisplayMementos()) {
                    throw new IllegalArgumentException("techBox fallback must be pure vanilla: " + id);
                }
                fb.put(id, qty);
            }
            categories = Collections.unmodifiableMap(clean);
            fallbackVanilla = Collections.unmodifiableMap(fb);
        }

        public List<BoxItem> items(Category category) {
            return categories.getOrDefault(category, List.of());
        }

        public List<BoxLine> fallbackLines() {
            List<BoxLine> out = new ArrayList<>();
            for (var e : fallbackVanilla.entrySet()) {
                out.add(new BoxLine(LineKind.VANILLA_MATERIAL, e.getKey(), e.getValue()));
            }
            return List.copyOf(out);
        }
    }

    /** One durable rolled box result. Selection metadata is fixed once persisted. */
    public record TechBoxResult(
            String receiptId,
            int chapterId,
            UUID player,
            String choiceId,
            String boxId,
            int settlementEra,
            String specSha256,
            int pityBefore,
            int pityAfter,
            boolean guaranteed,
            boolean fallback,
            Category category,
            long roll,
            List<BoxItem> eligiblePool,
            List<BoxLine> lines) {
        public TechBoxResult {
            if (receiptId == null || !receiptId.matches(RECEIPT_RE)) {
                throw new IllegalArgumentException("invalid techBox result receiptId");
            }
            if (chapterId < 1 || chapterId > 16) {
                throw new IllegalArgumentException("invalid techBox result chapterId");
            }
            if (player == null) throw new IllegalArgumentException("player required");
            if (choiceId == null || !choiceId.matches("[A-Za-z0-9_-]{1,48}")) {
                throw new IllegalArgumentException("invalid techBox result choiceId");
            }
            if (boxId == null || !boxId.matches(BOX_ID_RE)) {
                throw new IllegalArgumentException("invalid techBox result boxId");
            }
            if (specSha256 == null || !specSha256.matches(HEX64)) {
                throw new IllegalArgumentException("invalid techBox result spec digest");
            }
            if (pityBefore < 0 || pityBefore > PITY_THRESHOLD
                    || pityAfter < 0 || pityAfter > PITY_THRESHOLD) {
                throw new IllegalArgumentException("invalid techBox pity range");
            }
            if (roll < 0) throw new IllegalArgumentException("invalid negative techBox roll");
            if (fallback && category != null) {
                throw new IllegalArgumentException("fallback techBox result must not carry a category");
            }
            if (!fallback && category == null) {
                throw new IllegalArgumentException("category techBox result must carry a category");
            }
            if (eligiblePool == null || lines == null || lines.isEmpty()) {
                throw new IllegalArgumentException("techBox result pool/lines required");
            }
            eligiblePool = sortPool(eligiblePool);
            List<BoxLine> cleanLines = new ArrayList<>(lines);
            if (cleanLines.size() > 16) throw new IllegalArgumentException("too many techBox result lines");
            Set<String> lineIds = new java.util.HashSet<>();
            for (BoxLine l : cleanLines) {
                if (l == null || !lineIds.add(l.id())) {
                    throw new IllegalArgumentException("null/duplicate techBox result line");
                }
            }
            cleanLines.sort((a, b) -> {
                int k = Integer.compare(a.kind().ordinal(), b.kind().ordinal());
                return k != 0 ? k : a.id().compareTo(b.id());
            });
            lines = List.copyOf(cleanLines);
        }

        public List<BoxLine> slimefunLines() {
            return lines.stream().filter(l -> l.kind() == LineKind.SLIMEFUN_ITEM).toList();
        }

        public boolean hasSlimefun() {
            return !slimefunLines().isEmpty();
        }

        public Map<String, Integer> lineMap() {
            TreeMap<String, Integer> out = new TreeMap<>();
            for (BoxLine l : lines) out.put(l.id(), l.qty());
            return Collections.unmodifiableMap(out);
        }
    }

    /** Read-only claim context derived from ledger/frozen chapter; carries no grant authority. */
    public record ClaimContext(
            String receiptId,
            int chapterId,
            UUID player,
            TierQualification tier,
            String choiceId,
            FrozenTechBox spec,
            Optional<TechBoxResult> lockedResult,
            int currentPity) {
        public ClaimContext {
            if (receiptId == null || receiptId.isBlank()) throw new IllegalArgumentException("receiptId required");
            if (chapterId < 1 || chapterId > 16) throw new IllegalArgumentException("chapterId must be 1..16");
            if (player == null || tier == null || tier == TierQualification.NONE) {
                throw new IllegalArgumentException("player/tier required");
            }
            if (choiceId == null || choiceId.isBlank()) throw new IllegalArgumentException("choiceId required");
            if (spec == null) throw new IllegalArgumentException("techBox spec required");
            Optional<TechBoxResult> locked = lockedResult == null ? Optional.empty() : lockedResult;
            if (currentPity < 0 || currentPity > PITY_THRESHOLD) {
                throw new IllegalArgumentException("currentPity out of range");
            }
            if (!spec.binding().choiceId().equals(choiceId)) {
                throw new IllegalArgumentException("techBox context choice binding mismatch");
            }
            locked.ifPresent(r -> validateResult(spec, r, receiptId, chapterId, player, choiceId));
            lockedResult = locked;
        }

        public DeliveryContext withResult(TechBoxResult result) {
            return new DeliveryContext(this, result);
        }

        /**
         * Builds the existing SlimefunChoiceContext for an SF-containing rolled result, bound to
         * the same existing choice receipt/choice ID. Used only for immediate live delivery proof.
         */
        public SeasonLedger.SlimefunChoiceContext slimefunChoiceContext(TechBoxResult result) {
            validateResult(spec, result, receiptId, chapterId, player, choiceId);
            if (result == null || !result.hasSlimefun()) {
                throw new IllegalArgumentException("rolled result has no Slimefun lines");
            }
            List<RewardLine> rewardLines = result.lines().stream()
                    .map(l -> new RewardLine(l.kind(), l.id(), l.qty()))
                    .toList();
            SlimefunFrozenChoiceEvidence evidence = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                    spec.catalog(), spec.approval(), spec.settlement(), spec.binding().seasonId(),
                    chapterId, player, receiptId, choiceId, rewardLines);
            return new SeasonLedger.SlimefunChoiceContext(
                    receiptId, chapterId, player, tier, choiceId,
                    spec.settlement(), spec.catalog(), spec.approval(), evidence);
        }
    }

    public record DeliveryContext(ClaimContext claim, TechBoxResult result) {
        public DeliveryContext {
            if (claim == null || result == null) throw new IllegalArgumentException("delivery context required");
            validateResult(claim.spec(), result, claim.receiptId(), claim.chapterId(),
                    claim.player(), claim.choiceId());
        }

        public String code() {
            return claim.receiptId() + "|" + TechBoxRewardModels.encodeResult(result);
        }
    }

    public record Selection(boolean fallback, Category category, List<BoxLine> lines,
                            int pityAfter, boolean guaranteed, long roll) {
        public Selection {
            if (lines == null || lines.isEmpty()) throw new IllegalArgumentException("selection lines required");
            if (roll < 0) throw new IllegalArgumentException("negative roll");
            lines = List.copyOf(lines);
        }
    }

    // ------------------------------------------------------------------ strict frozen spec parser

    public static String computeSpecDigest(JsonObject fullSpec) {
        return computeSpecDigestWithoutField(fullSpec);
    }

    private static String computeSpecDigestWithoutField(JsonObject fullSpec) {
        JsonObject copy = new JsonObject();
        for (var e : fullSpec.entrySet()) {
            if (!"specSha256".equals(e.getKey())) copy.add(e.getKey(), e.getValue());
        }
        return sha256Hex(canonicalizeJson(copy));
    }

    public static FrozenTechBox parseTechBox(JsonObject obj, String parentChoiceId) {
        requireExactKeys(obj, "techBox", SPEC_KEYS);
        if (!SPEC_SCHEMA.equals(requireString(obj, "schema", "techBox.schema"))) {
            throw new IllegalArgumentException("unsupported techBox schema");
        }
        String approvedBy = requireString(obj, "approvedBy", "techBox.approvedBy");
        if (!APPROVED_BY.equals(approvedBy)) {
            throw new IllegalArgumentException("techBox approvedBy must be ROOT");
        }
        int settlementEra = requireStrictInt(obj, "settlementEra", "techBox.settlementEra", 0, 3);
        String slimefunVersion = requireString(obj, "slimefunVersion", "techBox.slimefunVersion");
        if (!SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(slimefunVersion)) {
            throw new IllegalArgumentException("techBox version must be "
                    + SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);
        }

        JsonObject bindingObj = requireObject(obj, "binding", "techBox.binding");
        requireExactKeys(bindingObj, "techBox.binding", BINDING_KEYS);
        Binding binding = new Binding(
                requireString(bindingObj, "seasonId", "techBox.binding.seasonId"),
                requireStrictInt(bindingObj, "chapterId", "techBox.binding.chapterId", 1, 16),
                requireString(bindingObj, "choiceId", "techBox.binding.choiceId"),
                requireString(bindingObj, "boxId", "techBox.binding.boxId"),
                requireString(bindingObj, "receiptKind", "techBox.binding.receiptKind"));
        if (!binding.choiceId().equals(parentChoiceId)) {
            throw new IllegalArgumentException("techBox binding choiceId mismatch: " + parentChoiceId);
        }

        JsonObject weightsObj = requireObject(obj, "weights", "techBox.weights");
        requireExactKeys(weightsObj, "techBox.weights", WEIGHT_KEYS);
        if (requireStrictInt(weightsObj, "component", "weights.component", 0, 1000) != COMPONENT_WEIGHT
                || requireStrictInt(weightsObj, "toolOrEquipment", "weights.toolOrEquipment", 0, 1000) != TOOL_WEIGHT
                || requireStrictInt(weightsObj, "machineOrRare", "weights.machineOrRare", 0, 1000) != MACHINE_WEIGHT) {
            throw new IllegalArgumentException("techBox weights must be exactly 60/30/10");
        }

        JsonObject pityObj = requireObject(obj, "pity", "techBox.pity");
        requireExactKeys(pityObj, "techBox.pity", PITY_KEYS);
        if (requireStrictInt(pityObj, "afterConsecutiveNonAdvanced", "pity.afterConsecutiveNonAdvanced", 1, 100)
                != PITY_THRESHOLD) {
            throw new IllegalArgumentException("techBox pity threshold must be exactly " + PITY_THRESHOLD);
        }
        if (!requireBoolean(pityObj, "guaranteeOnNextOpen", "pity.guaranteeOnNextOpen")) {
            throw new IllegalArgumentException("techBox pity.guaranteeOnNextOpen must be true");
        }
        JsonArray advanced = requireArray(pityObj, "advancedCategories", "pity.advancedCategories");
        if (advanced.size() != 2
                || !"toolOrEquipment".equals(requireStringElement(advanced.get(0), "pity.advancedCategories[0]"))
                || !"machineOrRare".equals(requireStringElement(advanced.get(1), "pity.advancedCategories[1]"))) {
            throw new IllegalArgumentException("techBox advancedCategories must be toolOrEquipment,machineOrRare");
        }

        JsonObject catalogObj = requireObject(obj, "catalog", "techBox.catalog");
        requireExactKeys(catalogObj, "techBox.catalog", Set.of("sourceVersion", "entries"));
        String sourceVersion = requireString(catalogObj, "sourceVersion", "techBox.catalog.sourceVersion");
        JsonArray catalogEntries = requireArray(catalogObj, "entries", "techBox.catalog.entries");
        TreeMap<String, CatalogEntry> catalogMap = new TreeMap<>();
        for (JsonElement el : catalogEntries) {
            if (el == null || !el.isJsonObject()) throw new IllegalArgumentException("catalog entry must be an object");
            JsonObject entryObj = el.getAsJsonObject();
            requireExactKeys(entryObj, "techBox.catalog.entry", Set.of("id", "minEra"));
            String id = requireString(entryObj, "id", "catalog.entry.id");
            if (!SlimefunFrozenRewardCatalog.validId(id)) {
                throw new IllegalArgumentException("invalid techBox catalog id: " + id);
            }
            int minEra = requireStrictInt(entryObj, "minEra", "catalog.entry.minEra", 0, 3);
            if (catalogMap.put(id, new CatalogEntry(id, minEra)) != null) {
                throw new IllegalArgumentException("duplicate techBox catalog id: " + id);
            }
        }
        if (catalogMap.isEmpty()) throw new IllegalArgumentException("techBox catalog entries must be non-empty");
        FrozenCatalog catalog = new FrozenCatalog(sourceVersion, catalogMap,
                SlimefunFrozenRewardCatalog.computeDigest(catalogMap));

        JsonObject approvalObj = requireObject(obj, "approval", "techBox.approval");
        requireExactKeys(approvalObj, "techBox.approval", Set.of("approvalId", "entries"));
        String approvalId = requireString(approvalObj, "approvalId", "techBox.approval.approvalId");
        JsonArray approvalEntries = requireArray(approvalObj, "entries", "techBox.approval.entries");
        TreeMap<String, ApprovalEntry> approvalMap = new TreeMap<>();
        for (JsonElement el : approvalEntries) {
            if (el == null || !el.isJsonObject()) throw new IllegalArgumentException("approval entry must be an object");
            JsonObject entryObj = el.getAsJsonObject();
            requireExactKeys(entryObj, "techBox.approval.entry", Set.of("id", "safetyApproved",
                    "researchMappingVerified", "researchKind", "researchKey", "researchId", "noResearchApproved"));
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
                String key = requireString(entryObj, "researchKey", "approval.entry.researchKey");
                String rawId = requireCanonicalNumberText(entryObj.get("researchId"), "approval.entry.researchId");
                long rid = Long.parseLong(rawId);
                claim = ResearchClaim.hasResearch(key, rid);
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
                throw new IllegalArgumentException("duplicate techBox approval id: " + id);
            }
        }
        if (approvalMap.isEmpty()) throw new IllegalArgumentException("techBox approval entries must be non-empty");
        FrozenApproval approval = new FrozenApproval(approvalId, slimefunVersion, catalog.digestSha256(), approvalMap);

        JsonObject catsObj = requireObject(obj, "categories", "techBox.categories");
        requireExactKeys(catsObj, "techBox.categories", CATEGORY_KEYS);
        EnumMap<Category, List<BoxItem>> cats = new EnumMap<>(Category.class);
        Set<String> seenIds = new java.util.HashSet<>();
        for (Category category : Category.values()) {
            JsonArray arr = requireArray(catsObj, category.token(), "techBox.categories." + category.token());
            List<BoxItem> items = new ArrayList<>();
            for (JsonElement el : arr) {
                if (el == null || !el.isJsonObject()) {
                    throw new IllegalArgumentException("techBox category item must be an object");
                }
                JsonObject itemObj = el.getAsJsonObject();
                requireExactKeys(itemObj, "techBox.category.item", ITEM_KEYS);
                String kindRaw = requireString(itemObj, "kind", "techBox.item.kind");
                LineKind kind = switch (kindRaw) {
                    case "SLIMEFUN_ITEM" -> LineKind.SLIMEFUN_ITEM;
                    case "VANILLA_MATERIAL" -> LineKind.VANILLA_MATERIAL;
                    default -> throw new IllegalArgumentException("unsupported techBox item kind: " + kindRaw);
                };
                String id = requireString(itemObj, "id", "techBox.item.id");
                int qty = requireStrictInt(itemObj, "qty", "techBox.item.qty", 1, MAX_QTY);
                BoxItem item = new BoxItem(category, kind, id, qty);
                if (!seenIds.add(id)) {
                    throw new IllegalArgumentException("duplicate techBox candidate id: " + id);
                }
                validateCandidate(catalog, approval, new SettlementContext(settlementEra, slimefunVersion), item);
                items.add(item);
            }
            items.sort((a, b) -> {
                int k = Integer.compare(a.kind().ordinal(), b.kind().ordinal());
                return k != 0 ? k : a.id().compareTo(b.id());
            });
            cats.put(category, List.copyOf(items));
        }

        JsonObject fbObj = requireObject(obj, "fallbackVanilla", "techBox.fallbackVanilla");
        if (fbObj.size() < 1 || fbObj.size() > MAX_FALLBACK_LINES) {
            throw new IllegalArgumentException("techBox fallbackVanilla must be non-empty and bounded");
        }
        TreeMap<String, Integer> fallback = new TreeMap<>();
        for (var e : fbObj.entrySet()) {
            String id = e.getKey();
            int qty = requireStrictInt(fbObj, id, "techBox.fallbackVanilla." + id, 1, MAX_QTY);
            if (!validVanillaId(id)) throw new IllegalArgumentException("invalid fallback vanilla id: " + id);
            var cls = TypedChapterRewardModels.classifyRewardMap(Map.of(id, qty));
            if (!cls.hasVanillaMaterials() || cls.hasUnresolvedStubs()
                    || cls.hasAccountEntitlements() || cls.hasDisplayMementos()) {
                throw new IllegalArgumentException("techBox fallback must be pure vanilla: " + id);
            }
            fallback.put(id, qty);
        }

        String specSha = requireString(obj, "specSha256", "techBox.specSha256");
        if (!specSha.matches(HEX64)) throw new IllegalArgumentException("invalid techBox specSha256");
        String computed = computeSpecDigestWithoutField(obj);
        if (!computed.equals(specSha)) {
            throw new IllegalArgumentException("techBox specSha256 mismatch (frozen box spec tampered)");
        }
        return new FrozenTechBox(approvedBy, new SettlementContext(settlementEra, slimefunVersion),
                catalog, approval, binding, cats, fallback, specSha);
    }

    private static void validateCandidate(FrozenCatalog catalog, FrozenApproval approval,
                                          SettlementContext settlement, BoxItem item) {
        if (item.kind() != LineKind.SLIMEFUN_ITEM) return;
        CatalogEntry ce = catalog.lookup(item.id()).orElseThrow(
                () -> new IllegalArgumentException("techBox SF id not in frozen catalog: " + item.id()));
        if (ce.minEra() > settlement.frozenEra()) {
            throw new IllegalArgumentException("techBox SF id era too high: " + item.id());
        }
        ApprovalEntry ae = approval.lookup(item.id()).orElseThrow(
                () -> new IllegalArgumentException("techBox SF id missing Root approval: " + item.id()));
        if (!ae.safetyApproved()) {
            throw new IllegalArgumentException("techBox SF id not safety approved: " + item.id());
        }
        if (!ae.researchMappingVerified()) {
            throw new IllegalArgumentException("techBox SF id research mapping not verified: " + item.id());
        }
        if (ae.researchClaim().kind() == SlimefunRewardApproval.ResearchKind.NO_RESEARCH
                && !ae.noResearchApproved()) {
            throw new IllegalArgumentException("techBox SF id lacks explicit no-research approval: " + item.id());
        }
    }

    // ------------------------------------------------------------------ pure deterministic selection

    public static List<BoxItem> sortPool(List<BoxItem> pool) {
        if (pool == null) throw new IllegalArgumentException("pool required");
        List<BoxItem> sorted = new ArrayList<>(pool);
        Set<String> seen = new java.util.HashSet<>();
        for (BoxItem item : sorted) {
            if (item == null) throw new IllegalArgumentException("null pool item");
            String key = item.category().token() + "|" + item.kind() + "|" + item.id();
            if (!seen.add(key)) throw new IllegalArgumentException("duplicate techBox pool item: " + item.id());
        }
        sorted.sort((a, b) -> {
            int c = Integer.compare(a.category().ordinal(), b.category().ordinal());
            if (c != 0) return c;
            int k = Integer.compare(a.kind().ordinal(), b.kind().ordinal());
            return k != 0 ? k : a.id().compareTo(b.id());
        });
        return List.copyOf(sorted);
    }

    private static boolean hasAdvanced(List<BoxItem> pool) {
        for (BoxItem item : pool) if (item.category().advanced()) return true;
        return false;
    }

    private static List<Category> targetCategories(List<BoxItem> pool, int pityBefore, boolean[] guaranteedOut) {
        boolean advanced = hasAdvanced(pool);
        guaranteedOut[0] = false;
        List<Category> targets = new ArrayList<>();
        if (pityBefore >= PITY_THRESHOLD) {
            if (!advanced) return List.of();
            guaranteedOut[0] = true;
            for (Category category : Category.values()) {
                if (!category.advanced()) continue;
                if (hasCategory(pool, category)) targets.add(category);
            }
            return targets;
        }
        for (Category category : Category.values()) {
            if (hasCategory(pool, category)) targets.add(category);
        }
        return targets;
    }

    private static boolean hasCategory(List<BoxItem> pool, Category category) {
        for (BoxItem item : pool) if (item.category() == category) return true;
        return false;
    }

    /** Bound for the next single server roll; 0 means a deterministic fallback needs no roll. */
    public static int selectionBound(List<BoxItem> rawPool, int pityBefore) {
        if (pityBefore < 0 || pityBefore > PITY_THRESHOLD) {
            throw new IllegalArgumentException("pityBefore out of range");
        }
        List<BoxItem> pool = sortPool(rawPool);
        boolean[] guaranteed = new boolean[1];
        List<Category> targets = targetCategories(pool, pityBefore, guaranteed);
        int total = 0;
        for (Category c : targets) total += c.weight();
        return total;
    }

    public static Selection select(FrozenTechBox spec, List<BoxItem> rawPool, int pityBefore, long roll) {
        Objects.requireNonNull(spec, "spec");
        if (pityBefore < 0 || pityBefore > PITY_THRESHOLD) {
            throw new IllegalArgumentException("pityBefore out of range");
        }
        List<BoxItem> pool = sortPool(rawPool);
        boolean[] guaranteed = new boolean[1];
        List<Category> targets = targetCategories(pool, pityBefore, guaranteed);
        if (targets.isEmpty()) {
            if (roll != 0) throw new IllegalArgumentException("fallback selection requires roll=0");
            return new Selection(true, null, spec.fallbackLines(), pityBefore, false, 0);
        }
        int totalWeight = 0;
        for (Category c : targets) totalWeight += c.weight();
        if (roll < 0 || roll >= totalWeight) {
            throw new IllegalArgumentException("techBox roll out of range: " + roll + "/" + totalWeight);
        }
        long remaining = roll;
        Category chosenCategory = null;
        int within = 0;
        for (Category category : targets) {
            int w = category.weight();
            if (remaining < w) {
                chosenCategory = category;
                within = (int) remaining;
                break;
            }
            remaining -= w;
        }
        if (chosenCategory == null) throw new IllegalArgumentException("techBox category selection failed");
        List<BoxItem> items = new ArrayList<>();
        for (BoxItem item : pool) if (item.category() == chosenCategory) items.add(item);
        items.sort((a, b) -> {
            int k = Integer.compare(a.kind().ordinal(), b.kind().ordinal());
            return k != 0 ? k : a.id().compareTo(b.id());
        });
        int chosenIndex = (int) (((long) within * items.size()) / chosenCategory.weight());
        if (chosenIndex < 0 || chosenIndex >= items.size()) {
            throw new IllegalStateException("techBox candidate index out of range");
        }
        BoxItem chosen = items.get(chosenIndex);
        int after = chosenCategory.advanced() ? 0 : Math.min(PITY_THRESHOLD, pityBefore + 1);
        return new Selection(false, chosenCategory,
                List.of(new BoxLine(chosen.kind(), chosen.id(), chosen.qty())),
                after, guaranteed[0], roll);
    }

    public static TechBoxResult rollResult(ClaimContext ctx, List<BoxItem> eligiblePool, long roll) {
        Objects.requireNonNull(ctx, "ctx");
        if (ctx.lockedResult().isPresent()) throw new IllegalArgumentException("box result already locked");
        List<BoxItem> pool = sortPool(eligiblePool);
        Selection sel = select(ctx.spec(), pool, ctx.currentPity(), roll);
        return new TechBoxResult(ctx.receiptId(), ctx.chapterId(), ctx.player(), ctx.choiceId(),
                ctx.spec().binding().boxId(), ctx.spec().settlement().frozenEra(), ctx.spec().specSha256(),
                ctx.currentPity(), sel.pityAfter(), sel.guaranteed(), sel.fallback(), sel.category(),
                sel.roll(), pool, sel.lines());
    }

    // ------------------------------------------------------------------ result codec + validation

    public static String encodeResult(TechBoxResult r) {
        if (r == null) throw new IllegalArgumentException("result required");
        StringBuilder sb = new StringBuilder(512);
        sb.append("v=").append(RESULT_SCHEMA)
                .append(";receipt=").append(r.receiptId())
                .append(";ch=").append(r.chapterId())
                .append(";player=").append(r.player())
                .append(";choice=").append(r.choiceId())
                .append(";box=").append(r.boxId())
                .append(";era=").append(r.settlementEra())
                .append(";spec=").append(r.specSha256())
                .append(";before=").append(r.pityBefore())
                .append(";after=").append(r.pityAfter())
                .append(";guar=").append(r.guaranteed() ? "1" : "0")
                .append(";mode=").append(r.fallback() ? "FALLBACK" : "CATEGORY")
                .append(";cat=").append(r.category() == null ? "-" : r.category().token())
                .append(";roll=").append(r.roll())
                .append(";pool=");
        if (r.eligiblePool().isEmpty()) sb.append('-');
        else {
            for (int i = 0; i < r.eligiblePool().size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(r.eligiblePool().get(i).token());
            }
        }
        sb.append(";lines=");
        for (int i = 0; i < r.lines().size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(r.lines().get(i).token());
        }
        return sb.toString();
    }

    public static TechBoxResult decodeResult(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 4096) {
            throw new IllegalArgumentException("empty/oversized techBox result");
        }
        String[] parts = raw.split(";", -1);
        if (parts.length != RESULT_FIELDS.size()) {
            throw new IllegalArgumentException("unexpected techBox result field count");
        }
        LinkedHashMap<String, String> f = new LinkedHashMap<>();
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0 || eq == part.length() - 1) throw new IllegalArgumentException("malformed techBox result field");
            String key = part.substring(0, eq);
            if (f.putIfAbsent(key, part.substring(eq + 1)) != null) {
                throw new IllegalArgumentException("duplicate techBox result field: " + key);
            }
        }
        if (!f.keySet().equals(RESULT_FIELDS)) throw new IllegalArgumentException("unknown/missing techBox result field");
        if (!RESULT_SCHEMA.equals(f.get("v"))) throw new IllegalArgumentException("unsupported techBox result schema");
        int ch = parseStrictInt(f.get("ch"), "ch", 1, 16);
        UUID player = parseCanonicalUuid(f.get("player"));
        int era = parseStrictInt(f.get("era"), "era", 0, 3);
        int before = parseStrictInt(f.get("before"), "before", 0, PITY_THRESHOLD);
        int after = parseStrictInt(f.get("after"), "after", 0, PITY_THRESHOLD);
        boolean guar = parseBoolToken(f.get("guar"), "guar");
        boolean fallback;
        switch (f.get("mode")) {
            case "CATEGORY" -> fallback = false;
            case "FALLBACK" -> fallback = true;
            default -> throw new IllegalArgumentException("unknown techBox result mode");
        }
        Category category;
        if ("-".equals(f.get("cat"))) category = null;
        else category = Category.fromToken(f.get("cat")).orElseThrow(
                () -> new IllegalArgumentException("unknown techBox result category"));
        long roll = parseStrictLong(f.get("roll"), "roll");
        List<BoxItem> pool = parsePool(f.get("pool"));
        List<BoxLine> lines = parseLines(f.get("lines"));
        TechBoxResult r = new TechBoxResult(f.get("receipt"), ch, player, f.get("choice"), f.get("box"),
                era, f.get("spec"), before, after, guar, fallback, category, roll, pool, lines);
        if (!encodeResult(r).equals(raw)) {
            throw new IllegalArgumentException("non-canonical techBox result encoding");
        }
        return r;
    }

    private static List<BoxItem> parsePool(String raw) {
        if (raw == null || raw.isEmpty()) throw new IllegalArgumentException("empty techBox pool");
        if ("-".equals(raw)) return List.of();
        String[] tokens = raw.split(",", -1);
        if (tokens.length > 64) throw new IllegalArgumentException("too many techBox pool items");
        List<BoxItem> out = new ArrayList<>(tokens.length);
        for (String token : tokens) {
            String[] f = token.split(":", -1);
            if (f.length != 4) throw new IllegalArgumentException("malformed techBox pool item");
            Category category = Category.fromToken(f[0]).orElseThrow(
                    () -> new IllegalArgumentException("unknown techBox pool category: " + f[0]));
            LineKind kind = switch (f[1]) {
                case "S" -> LineKind.SLIMEFUN_ITEM;
                case "V" -> LineKind.VANILLA_MATERIAL;
                default -> throw new IllegalArgumentException("unknown techBox pool kind: " + f[1]);
            };
            int qty = parseStrictInt(f[3], "pool qty", 1, MAX_QTY);
            out.add(new BoxItem(category, kind, f[2], qty));
        }
        return List.copyOf(out);
    }

    private static List<BoxLine> parseLines(String raw) {
        if (raw == null || raw.isEmpty() || "-".equals(raw)) {
            throw new IllegalArgumentException("empty techBox result lines");
        }
        String[] tokens = raw.split(",", -1);
        if (tokens.length > 16) throw new IllegalArgumentException("too many techBox result lines");
        List<BoxLine> out = new ArrayList<>(tokens.length);
        for (String token : tokens) {
            String[] f = token.split(":", -1);
            if (f.length != 3) throw new IllegalArgumentException("malformed techBox result line");
            LineKind kind = switch (f[0]) {
                case "S" -> LineKind.SLIMEFUN_ITEM;
                case "V" -> LineKind.VANILLA_MATERIAL;
                default -> throw new IllegalArgumentException("unknown techBox result line kind: " + f[0]);
            };
            int qty = parseStrictInt(f[2], "line qty", 1, MAX_QTY);
            out.add(new BoxLine(kind, f[1], qty));
        }
        return List.copyOf(out);
    }

    /** Strict validation of a persisted result against its frozen spec and receipt identity. */
    public static void validateResult(FrozenTechBox spec, TechBoxResult r, String expectedReceiptId,
                                      int chapterId, UUID player, String choiceId) {
        Objects.requireNonNull(spec, "spec");
        if (r == null) throw new IllegalArgumentException("techBox result required");
        if (!expectedReceiptId.equals(r.receiptId())
                || chapterId != r.chapterId()
                || !player.equals(r.player())
                || !choiceId.equals(r.choiceId())
                || !spec.binding().boxId().equals(r.boxId())
                || spec.settlement().frozenEra() != r.settlementEra()
                || !spec.specSha256().equals(r.specSha256())) {
            throw new IllegalArgumentException("techBox result binding mismatch");
        }
        String expectedBindingReceipt = spec.binding().seasonId() + ":c" + chapterId + ":" + player + ":choice";
        if (!expectedBindingReceipt.equals(expectedReceiptId)) {
            throw new IllegalArgumentException("techBox result receipt/season binding mismatch");
        }
        if (!r.eligiblePool().equals(sortPool(r.eligiblePool()))) {
            throw new IllegalArgumentException("non-canonical techBox eligible pool");
        }
        for (BoxItem item : r.eligiblePool()) {
            List<BoxItem> cat = spec.items(item.category());
            if (!cat.contains(item)) {
                throw new IllegalArgumentException("techBox pool item not in frozen spec: " + item.token());
            }
        }
        Selection expected = select(spec, r.eligiblePool(), r.pityBefore(), r.roll());
        if (expected.fallback() != r.fallback()
                || expected.category() != r.category()
                || !expected.lines().equals(r.lines())
                || expected.pityAfter() != r.pityAfter()
                || expected.guaranteed() != r.guaranteed()
                || expected.roll() != r.roll()) {
            throw new IllegalArgumentException("techBox result is not consistent with frozen spec/pool/roll/pity");
        }
        if (r.fallback() && r.roll() != 0) {
            throw new IllegalArgumentException("fallback techBox result must use roll=0");
        }
        if (r.pityBefore() >= PITY_THRESHOLD && r.guaranteed() && r.category() == null) {
            throw new IllegalArgumentException("guaranteed techBox result missing advanced category");
        }
    }

    // ------------------------------------------------------------------ helpers

    public static boolean validVanillaId(String id) {
        if (!UnifiedRewardCatalog.defaultPureItemKeyCheck(id)) return false;
        return !(id.startsWith("MEMENTO_") || id.startsWith("PET_") || id.startsWith("TECH_BOX_")
                || id.startsWith("CUSTOM_") || id.startsWith("SF_") || id.startsWith("COUPON_")
                || "XP".equals(id) || "EXPERIENCE".equals(id));
    }

    private static String canonicalizeJson(JsonElement value) {
        StringBuilder sb = new StringBuilder(4096);
        writeCanonical(sb, value);
        return sb.toString();
    }

    private static void writeCanonical(StringBuilder sb, JsonElement v) {
        if (v == null || v.isJsonNull()) {
            sb.append("null");
        } else if (v.isJsonPrimitive()) {
            JsonPrimitive p = v.getAsJsonPrimitive();
            if (p.isString()) quote(sb, p.getAsString());
            else if (p.isBoolean()) sb.append(p.getAsBoolean() ? "true" : "false");
            else sb.append(p.getAsBigInteger().toString());
        } else if (v.isJsonArray()) {
            sb.append('[');
            JsonArray a = v.getAsJsonArray();
            for (int i = 0; i < a.size(); i++) {
                if (i > 0) sb.append(',');
                writeCanonical(sb, a.get(i));
            }
            sb.append(']');
        } else if (v.isJsonObject()) {
            TreeMap<String, JsonElement> sorted = new TreeMap<>();
            for (var e : v.getAsJsonObject().entrySet()) sorted.put(e.getKey(), e.getValue());
            sb.append('{');
            boolean first = true;
            for (var e : sorted.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                quote(sb, e.getKey());
                sb.append(':');
                writeCanonical(sb, e.getValue());
            }
            sb.append('}');
        } else {
            throw new IllegalArgumentException("cannot canonicalize techBox JSON element");
        }
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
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

    private static String requireStringElement(JsonElement el, String name) {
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

    private static int requireStrictInt(JsonObject parent, String key, String name, int min, int max) {
        return parseStrictInt(requireCanonicalNumberText(parent.get(key), name), name, min, max);
    }

    private static String requireCanonicalNumberText(JsonElement el, String name) {
        if (el == null || !el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException(name + " must be an exact integer");
        }
        String raw = el.getAsString();
        if (!raw.matches("0|[1-9][0-9]{0,17}")) {
            throw new IllegalArgumentException(name + " must be a canonical non-negative integer");
        }
        return raw;
    }

    private static int parseStrictInt(String raw, String field, int min, int max) {
        if (raw == null || !raw.matches("0|[1-9][0-9]{0,8}")) {
            throw new IllegalArgumentException("invalid integer field: " + field);
        }
        int v = Integer.parseInt(raw);
        if (v < min || v > max) throw new IllegalArgumentException("integer out of range: " + field);
        return v;
    }

    private static long parseStrictLong(String raw, String field) {
        if (raw == null || !raw.matches("0|[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("invalid long field: " + field);
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("long out of range: " + field, ex);
        }
    }

    private static boolean parseBoolToken(String raw, String field) {
        if ("1".equals(raw)) return true;
        if ("0".equals(raw)) return false;
        throw new IllegalArgumentException("invalid boolean token: " + field);
    }

    private static UUID parseCanonicalUuid(String raw) {
        try {
            UUID parsed = UUID.fromString(raw);
            if (!parsed.toString().equals(raw)) throw new IllegalArgumentException("non-canonical player UUID");
            return parsed;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("invalid player UUID", ex);
        }
    }
}
