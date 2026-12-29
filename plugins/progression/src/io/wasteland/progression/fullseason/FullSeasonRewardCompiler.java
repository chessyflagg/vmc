package io.wasteland.progression.fullseason;

import io.wasteland.progression.fullseason.RootApprovedRewardInput.RegistryRecord;
import io.wasteland.progression.season.ApprovedSeasonRewardCatalog;
import io.wasteland.progression.season.TechBoxRewardModels;
import io.wasteland.progression.season.TypedChapterRewardModels;
import io.wasteland.progression.season.TypedMementoCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Offline compiler from the reviewed (but not locked) reward draft to exact frozen overlays.
 *
 * <p>Default (legacy, task 113 compatible) mode never guesses typed draft candidates into Bukkit
 * materials or Slimefun approvals: typed candidates are omitted and the deterministic vanilla
 * fallback remains. The explicit {@link #compile(String, String, Map, RootApprovedRewardInput)}
 * overload is the P3-123 ROOT-approved release path: it emits strict frozen {@code slimefunChoice}
 * definitions backed by SF62-OBSERVED-REGISTRY + explicit ROOT decisions, explicit numeric
 * entitlements only when ROOT allows them, the three PDC display collectibles, full shared-pool
 * fallbacks and practical replacements for deferred/not-yet-implemented items. It never unlocks
 * research, never grants anything itself and never creates a second receipt/ledger.</p>
 */
public final class FullSeasonRewardCompiler {
    private FullSeasonRewardCompiler() {}
    private static final String LAND_POLICY = "p3-land-shared-v2";
    private static final String HASH = "[0-9a-f]{64}";
    private static final Set<String> DRAFT_KEYS = Set.of("id", "theme", "vanillaItems", "typedCandidates");
    private static final Set<String> TYPED_KEYS = Set.of("kind", "id", "qty");
    private static final Set<String> SHARED_LOT_KEYS = Set.of("kind", "id", "qty", "fallbackVanilla");
    private static final Set<String> RESERVED_CHOICE_KEYS = Set.of(
            "TPA_COOLDOWN_COUPON", "EXTRA_LAND_CHUNK", "EXTRA_WARP_SLOT");

    /** No verified shared-pool typed claim receipt path exists in this task; use explicit fallback only. */
    private static final boolean SHARED_TYPED_LOT_VERIFIED_CLAIM_PATH = false;

    /** Practical, non-empty vanilla replacements for ROOT-deferred Slimefun items. */
    private static final Map<String, Map<String, Integer>> DEFERRED_SLIMEFUN_REPLACEMENTS;
    /** Safe vanilla equipment + rare materials appended to the frozen box fallback (never SF stubs). */
    private static final Map<String, Map<String, Integer>> TECH_BOX_FALLBACK_ADDITIONS;

    static {
        TreeMap<String, Map<String, Integer>> m = new TreeMap<>();
        m.put("ICY_BOW", Map.of("BOW", 1, "ARROW", 32, "EXPERIENCE_BOTTLE", 12));
        m.put("PICKAXE_OF_THE_SEEKER", Map.of("IRON_PICKAXE", 1, "EXPERIENCE_BOTTLE", 16, "TORCH", 16));
        m.put("EXPLOSIVE_BOW", Map.of("BOW", 1, "ARROW", 48, "EXPERIENCE_BOTTLE", 16));
        m.put("STEEL_MULTI_TOOL", Map.of("IRON_PICKAXE", 1, "IRON_AXE", 1, "IRON_SWORD", 1, "GOLD_INGOT", 8, "EXPERIENCE_BOTTLE", 16));
        m.put("REINFORCED_ALLOY_MULTI_TOOL", Map.of("DIAMOND_PICKAXE", 1, "DIAMOND_AXE", 1, "DIAMOND_SWORD", 1, "GOLD_INGOT", 12, "EXPERIENCE_BOTTLE", 24));
        DEFERRED_SLIMEFUN_REPLACEMENTS = Collections.unmodifiableMap(m);

        TreeMap<String, Map<String, Integer>> b = new TreeMap<>();
        b.put("TECH_BOX_ERA2", Map.of(
                "DIAMOND", 2, "IRON_PICKAXE", 1, "IRON_SWORD", 1, "IRON_CHESTPLATE", 1));
        b.put("TECH_BOX_ERA3", Map.of(
                "DIAMOND", 3, "DIAMOND_PICKAXE", 1, "DIAMOND_SWORD", 1, "IRON_CHESTPLATE", 1));
        b.put("TECH_BOX_ERA4", Map.of(
                "AMETHYST_SHARD", 16, "DIAMOND_PICKAXE", 1, "DIAMOND_AXE", 1,
                "DIAMOND_SWORD", 1, "DIAMOND_CHESTPLATE", 1));
        TECH_BOX_FALLBACK_ADDITIONS = Collections.unmodifiableMap(b);
    }

    public record CompileReport(String seasonId, String catalogSha256, String canonicalCatalogJson,
                                Map<Integer, String> overlaySha256, List<String> disclosures) {}

    /**
     * Task-113 compatible default: draft/fallback-only compiler (no typed/SF/entitlement approval).
     */
    public static CompileReport compile(String seasonId, String draftJson, Map<Integer, String> gameplayBindingHashes) {
        return compileInternal(seasonId, draftJson, gameplayBindingHashes, null);
    }

    /**
     * P3-123 ROOT-approved release path. Requires the explicit approval input built from the real
     * SF62 observed registry plus per-item ROOT decisions; never inferred from the draft.
     */
    public static CompileReport compile(String seasonId, String draftJson, Map<Integer, String> gameplayBindingHashes,
                                        RootApprovedRewardInput rootApproved) {
        Objects.requireNonNull(rootApproved, "rootApproved");
        return compileInternal(seasonId, draftJson, gameplayBindingHashes, rootApproved);
    }

    private static CompileReport compileInternal(String seasonId, String draftJson,
                                                Map<Integer, String> gameplayBindingHashes,
                                                RootApprovedRewardInput rootApproved) {
        Objects.requireNonNull(draftJson, "draftJson");
        Objects.requireNonNull(gameplayBindingHashes, "gameplayBindingHashes");
        if (seasonId == null || !seasonId.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("invalid seasonId");
        Map<String,Object> draft = FullSeasonJson.parseObject(draftJson, "reward-draft-review");
        List<Object> rawChapters = FullSeasonJson.reqArray(draft, "chapters", "draft");
        if (rawChapters.size() != ApprovedSeasonRewardCatalog.CHAPTER_COUNT) throw new IllegalArgumentException("draft must contain exactly 16 chapters");
        ApprovedContext approved = rootApproved == null ? null : ApprovedContext.from(draft, rootApproved);
        List<Object> catalogRows = new ArrayList<>();
        Map<Integer,String> overlayHashes = new TreeMap<>();
        List<String> disclosures = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (Object raw : rawChapters) {
            Map<String,Object> chapter = FullSeasonJson.asObject(raw, "draft.chapter");
            int ch = FullSeasonJson.reqInt(chapter, "chapterId", "draft.chapter");
            if (!seen.add(ch) || ch < 1 || ch > 16) throw new IllegalArgumentException("duplicate/invalid draft chapter " + ch);
            String gameplay = gameplayBindingHashes.get(ch);
            if (gameplay == null || !gameplay.matches(HASH)) throw new IllegalArgumentException("missing actual gameplayBindingHash for C" + ch);
            Map<String,Object> overlay = approved == null
                    ? compileOverlay(seasonId, ch, gameplay, chapter, disclosures)
                    : compileApprovedOverlay(seasonId, ch, gameplay, chapter, approved, disclosures);
            String canonicalOverlay = FullSeasonJson.canonicalize(overlay);
            String overlaySha = FullSeasonJson.sha256Hex(canonicalOverlay);
            overlayHashes.put(ch, overlaySha);
            Map<String,Object> row = new TreeMap<>();
            row.put("chapterId", ch);
            row.put("gameplayBindingHash", gameplay);
            row.put("overlaySha256", overlaySha);
            row.put("overlay", canonicalOverlay);
            catalogRows.add(row);
        }
        if (seen.size() != 16) throw new IllegalArgumentException("draft chapter IDs must be exactly 1..16");
        catalogRows.sort(Comparator.comparingInt(x -> ((Number) FullSeasonJson.asObject(x, "row").get("chapterId")).intValue()));
        Map<String,Object> root = new TreeMap<>();
        root.put("chapters", catalogRows);
        root.put("schema", ApprovedSeasonRewardCatalog.SCHEMA);
        root.put("seasonId", seasonId);
        String canonical = FullSeasonJson.canonicalize(root);
        return new CompileReport(seasonId, FullSeasonJson.sha256Hex(canonical), canonical,
                Collections.unmodifiableMap(overlayHashes), List.copyOf(disclosures));
    }

    /** Task-113 compatible path overload (default fallback-only behavior). */
    public static CompileReport compile(Path draft, Path gameplayHashJson, Path output) throws java.io.IOException {
        Map<Integer,String> byChapter = readGameplayHashes(gameplayHashJson);
        CompileReport report = compile(readSeasonId(gameplayHashJson), Files.readString(draft, StandardCharsets.UTF_8), byChapter);
        Files.writeString(output, report.canonicalCatalogJson(), StandardCharsets.UTF_8);
        return report;
    }

    /** P3-123 ROOT-approved path overload using already parsed approval input. */
    public static CompileReport compile(Path draft, Path gameplayHashJson, RootApprovedRewardInput approvedInput,
                                        Path output) throws java.io.IOException {
        Objects.requireNonNull(approvedInput, "approvedInput");
        Map<Integer,String> byChapter = readGameplayHashes(gameplayHashJson);
        CompileReport report = compile(readSeasonId(gameplayHashJson), Files.readString(draft, StandardCharsets.UTF_8), byChapter, approvedInput);
        Files.writeString(output, report.canonicalCatalogJson(), StandardCharsets.UTF_8);
        return report;
    }

    /** P3-123 ROOT-approved path overload reading the real SF62 registry and explicit ROOT approval JSON. */
    public static CompileReport compile(Path draft, Path gameplayHashJson, Path registryJson, Path approvalJson, Path output)
            throws java.io.IOException {
        RootApprovedRewardInput approvedInput = RootApprovedRewardInput.load(registryJson, approvalJson);
        return compile(draft, gameplayHashJson, approvedInput, output);
    }

    private static String readSeasonId(Path gameplayHashJson) {
        Map<String,Object> hashes = FullSeasonJson.readObjectFile(gameplayHashJson);
        return FullSeasonJson.reqString(hashes, "seasonId", "hashes");
    }

    private static Map<Integer,String> readGameplayHashes(Path gameplayHashJson) {
        Map<String,Object> hashes = FullSeasonJson.readObjectFile(gameplayHashJson);
        Map<String,Object> h = FullSeasonJson.reqObject(hashes, "chapters", "hashes");
        Map<Integer,String> byChapter = new TreeMap<>();
        for (var e : h.entrySet()) byChapter.put(Integer.parseInt(e.getKey()), String.valueOf(e.getValue()));
        return byChapter;
    }

    // ------------------------------------------------------------------ legacy task-113 path (unchanged behavior)

    private static Map<String,Object> compileOverlay(String seasonId, int chapterId, String gameplayHash,
                                                       Map<String,Object> chapter, List<String> disclosures) {
        Map<String,Object> draft = chapter;
        if (draft.get("sharedTypedLots") != null) {
            disclosures.add("C" + chapterId + ": sharedTypedLots not enabled; explicit vanilla fallback only");
        }
        Map<String,Object> shared = FullSeasonJson.optObject(draft, "sharedVanilla", "rewardDefinition");
        if (shared == null) throw new IllegalArgumentException("missing sharedVanilla C" + chapterId);
        Map<String,Object> floor = FullSeasonJson.optObject(draft, "personalFloor", "rewardDefinition");
        if (floor == null) throw new IllegalArgumentException("missing personalFloor C" + chapterId);
        List<Object> tier10 = compileChoices(FullSeasonJson.reqArray(draft, "tier10", "rewardDefinition"), 10, chapterId, disclosures);
        List<Object> tier35 = compileChoices(FullSeasonJson.reqArray(draft, "tier35", "rewardDefinition"), 35, chapterId, disclosures);
        if (tier10.size() != 3 || tier35.size() != 4) throw new IllegalArgumentException("C" + chapterId + " must have exactly 3/4 choices");
        String memento = FullSeasonJson.reqString(draft, "mementoId", "rewardDefinition");
        Map<String,Object> rd = new TreeMap<>();
        rd.put("guaranteedMementoId", memento);
        rd.put("guaranteedMementoLabel", FullSeasonJson.optString(draft, "mementoLabel", "rewardDefinition") == null ? memento : FullSeasonJson.optString(draft, "mementoLabel", "rewardDefinition"));
        rd.put("landSharedPolicy", LAND_POLICY);
        if (draft.containsKey("scoreWeights")) {
            var scoreWeights = normalizeScoreWeights(FullSeasonJson.reqObject(draft, "scoreWeights", "rewardDefinition"));
            if (scoreWeights.values().stream().mapToInt(Integer::intValue).sum() != 100)
                throw new IllegalArgumentException("chapter score weights must total 100");
            rd.put("scoreWeights",scoreWeights);
        }
        rd.put("noCouponHoldingCap", true);
        rd.put("oneTierChoiceOnly", true);
        rd.put("tier10AttachedEntitlements", draft.containsKey("scoreWeights")
                ? Map.of(TypedChapterRewardModels.ATTACHED_COUPON_KEY, TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS,"PUBLIC_ROUTE_COUPON",9)
                : Map.of(TypedChapterRewardModels.ATTACHED_COUPON_KEY, TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS));
        rd.put("tier10Choices", tier10);
        rd.put("tier35AttachedEntitlements", draft.containsKey("scoreWeights")
                ? Map.of(TypedChapterRewardModels.ATTACHED_COUPON_KEY, TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS,"PUBLIC_ROUTE_COUPON",18)
                : Map.of(TypedChapterRewardModels.ATTACHED_COUPON_KEY, TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS));
        rd.put("tier35Choices", tier35);
        Map<String,Object> out = new TreeMap<>();
        out.put("chapterId", chapterId);
        out.put("gameplayBindingHash", gameplayHash);
        out.put("personalFloor", normalizeIntMap(floor, "personalFloor"));
        out.put("rewardDefinition", rd);
        out.put("schema", "p3-reward-overlay-v1");
        out.put("seasonId", seasonId);
        out.put("sharedVanilla", normalizeIntMap(shared, "sharedVanilla"));
        return out;
    }

    private static List<Object> compileChoices(List<Object> rawChoices, int tier, int chapterId, List<String> disclosures) {
        List<Object> out = new ArrayList<>();
        for (Object raw : rawChoices) {
            Map<String,Object> c = FullSeasonJson.asObject(raw, "draft.choice");
            for (String key : c.keySet()) if (!DRAFT_KEYS.contains(key)) throw new IllegalArgumentException("unknown draft choice key " + key);
            String id = FullSeasonJson.reqString(c, "id", "draft.choice");
            Map<String,Object> vanilla = FullSeasonJson.optObject(c, "vanillaItems", "draft.choice");
            Map<String,Integer> fallback = vanilla == null ? new TreeMap<>() : normalizeIntMap(vanilla, "choice.vanillaItems");
            Object typed = c.get("typedCandidates");
            if (typed != null) {
                List<Object> candidates = FullSeasonJson.asArray(typed, "draft.choice.typedCandidates");
                if (!candidates.isEmpty()) disclosures.add("C" + chapterId + " " + id + ": typedCandidates retained as NOT_APPROVED metadata; vanilla fallback only");
            }
            if (fallback.isEmpty()) fallback = deterministicFallback(chapterId, tier);
            Map<String,Object> compiled = new TreeMap<>();
            compiled.put("choiceId", id);
            compiled.put("rewards", fallback);
            compiled.put("tierMinScore", tier);
            out.add(compiled);
        }
        return out;
    }

    // ------------------------------------------------------------------ P3-123 ROOT-approved path

    private record BoxDraftEntry(String id, int qty) {}
    private record BoxDraft(Map<String, List<BoxDraftEntry>> categories, Map<String, Integer> fallbackVanilla) {}

    private record ApprovedContext(
            RootApprovedRewardInput input,
            Map<String, Integer> minEraById,
            List<Object> catalogEntriesJson,
            List<Object> approvalEntriesJson,
            String catalogSourceVersion,
            Map<String, BoxDraft> techBoxes) {

        static ApprovedContext from(Map<String, Object> draft, RootApprovedRewardInput input) {
            Map<String, Object> rawCatalog = FullSeasonJson.reqObject(draft, "slimefunCatalog", "draft");
            if (!rawCatalog.keySet().equals(input.registry().keySet())) {
                throw new IllegalArgumentException("draft slimefunCatalog ids must exactly match SF62 observed registry; draft="
                        + new TreeSet<>(rawCatalog.keySet()) + " registry=" + input.registry().keySet());
            }
            TreeMap<String, Integer> minEra = new TreeMap<>();
            for (var e : rawCatalog.entrySet()) {
                Map<String, Object> entry = FullSeasonJson.asObject(e.getValue(), "draft.slimefunCatalog." + e.getKey());
                int me = FullSeasonJson.reqInt(entry, "minEra", "draft.slimefunCatalog." + e.getKey());
                if (me < 0 || me > 3) throw new IllegalArgumentException("invalid draft minEra for " + e.getKey() + ": " + me);
                minEra.put(e.getKey(), me);
            }
            for (String approvedId : input.approvedSlimefunIds()) {
                if (!input.registry().containsKey(approvedId)) {
                    throw new IllegalArgumentException("approved id absent from registry: " + approvedId);
                }
                if (!minEra.containsKey(approvedId)) {
                    throw new IllegalArgumentException("approved id absent from draft slimefunCatalog: " + approvedId);
                }
            }
            List<Object> catalogEntries = new ArrayList<>();
            List<Object> approvalEntries = new ArrayList<>();
            for (RegistryRecord rec : input.registry().values()) {
                if (!rec.observedAndUsable()) {
                    throw new IllegalArgumentException("SF62 registry record is not observed/usable for id " + rec.id());
                }
                if (!minEra.containsKey(rec.id())) throw new IllegalArgumentException("draft slimefunCatalog missing " + rec.id());
                Map<String, Object> ce = new TreeMap<>();
                ce.put("id", rec.id());
                ce.put("minEra", minEra.get(rec.id()));
                catalogEntries.add(ce);

                Map<String, Object> ae = new TreeMap<>();
                ae.put("id", rec.id());
                ae.put("safetyApproved", input.approvedSlimefunIds().contains(rec.id()));
                ae.put("researchMappingVerified", true);
                ae.put("researchKind", "HAS_RESEARCH");
                ae.put("researchKey", rec.researchKey());
                ae.put("researchId", rec.researchId());
                ae.put("noResearchApproved", false);
                approvalEntries.add(ae);
            }
            String version = FullSeasonJson.optString(draft, "version", "draft");
            String sourceVersion = "reward-draft-review@" + (version == null || version.isBlank() ? "unversioned" : version);

            TreeMap<String, BoxDraft> techBoxes = new TreeMap<>();
            Map<String, Object> boxes = FullSeasonJson.optObject(draft, "techBoxes", "draft");
            if (boxes != null) {
                FullSeasonJson.reqBoolean(boxes, "enabled", "draft.techBoxes");
                Map<String, Object> weights = FullSeasonJson.reqObject(boxes, "weights", "draft.techBoxes");
                if (weights.size() != 3
                        || FullSeasonJson.reqInt(weights, "component", "draft.techBoxes.weights") != TechBoxRewardModels.COMPONENT_WEIGHT
                        || FullSeasonJson.reqInt(weights, "toolOrEquipment", "draft.techBoxes.weights") != TechBoxRewardModels.TOOL_WEIGHT
                        || FullSeasonJson.reqInt(weights, "machineOrRare", "draft.techBoxes.weights") != TechBoxRewardModels.MACHINE_WEIGHT) {
                    throw new IllegalArgumentException("draft techBoxes weights must be exactly 60/30/10");
                }
                Map<String, Object> pity = FullSeasonJson.reqObject(boxes, "pity", "draft.techBoxes");
                if (FullSeasonJson.reqInt(pity, "afterConsecutiveNonAdvanced", "draft.techBoxes.pity")
                        != TechBoxRewardModels.PITY_THRESHOLD
                        || !FullSeasonJson.reqBoolean(pity, "guaranteeOnNextOpen", "draft.techBoxes.pity")
                        || !FullSeasonJson.reqStringList(pity, "advancedCategories", "draft.techBoxes.pity")
                            .equals(List.of("toolOrEquipment", "machineOrRare"))) {
                    throw new IllegalArgumentException("draft techBoxes pity policy mismatch");
                }
                for (var mapping : Map.of("TECH_BOX_ERA2", "era2", "TECH_BOX_ERA3", "era3", "TECH_BOX_ERA4", "era4").entrySet()) {
                    Map<String, Object> boxObj = FullSeasonJson.optObject(boxes, mapping.getValue(), "draft.techBoxes");
                    if (boxObj == null) continue;
                    TreeMap<String, List<BoxDraftEntry>> cats = new TreeMap<>();
                    for (String catName : List.of("component", "toolOrEquipment", "machineOrRare")) {
                        List<Object> arr = FullSeasonJson.reqArray(boxObj, catName,
                                "draft.techBoxes." + mapping.getValue());
                        List<BoxDraftEntry> entries = new ArrayList<>();
                        Set<String> seenIds = new HashSet<>();
                        for (Object rawEntry : arr) {
                            Map<String, Object> entry = FullSeasonJson.asObject(rawEntry,
                                    "draft.techBoxes." + mapping.getValue() + "." + catName);
                            if (!entry.keySet().equals(Set.of("id", "qty"))) {
                                throw new IllegalArgumentException("draft techBoxes." + mapping.getValue() + "."
                                        + catName + " entry keys must be exactly [id, qty]");
                            }
                            String id = FullSeasonJson.reqString(entry, "id", "draft.techBoxes." + mapping.getValue());
                            if (!id.matches("[A-Z0-9_]{1,64}")) {
                                throw new IllegalArgumentException("invalid draft techBoxes id: " + id);
                            }
                            int qty = FullSeasonJson.reqInt(entry, "qty", "draft.techBoxes." + mapping.getValue());
                            if (qty < 1 || qty > 64) {
                                throw new IllegalArgumentException("invalid draft techBoxes qty for " + id + ": " + qty);
                            }
                            if (!seenIds.add(id)) {
                                throw new IllegalArgumentException("duplicate draft techBoxes id in "
                                        + mapping.getValue() + "." + catName + ": " + id);
                            }
                            entries.add(new BoxDraftEntry(id, qty));
                        }
                        cats.put(catName, List.copyOf(entries));
                    }
                    Map<String, Object> fb = FullSeasonJson.optObject(boxObj, "fallbackVanilla",
                            "draft.techBoxes." + mapping.getValue());
                    if (fb == null) throw new IllegalArgumentException("draft techBoxes." + mapping.getValue() + " missing fallbackVanilla");
                    Map<String, Integer> normalized = normalizeIntMap(fb, "techBoxes." + mapping.getValue() + ".fallbackVanilla");
                    if (normalized.isEmpty()) {
                        throw new IllegalArgumentException("draft techBoxes." + mapping.getValue() + " fallbackVanilla must be non-empty");
                    }
                    techBoxes.put(mapping.getKey(), new BoxDraft(Collections.unmodifiableMap(cats),
                            Collections.unmodifiableMap(normalized)));
                }
            }
            return new ApprovedContext(input, Collections.unmodifiableMap(minEra), List.copyOf(catalogEntries),
                    List.copyOf(approvalEntries), sourceVersion, Collections.unmodifiableMap(techBoxes));
        }
    }

    private static Map<String,Object> compileApprovedOverlay(String seasonId, int chapterId, String gameplayHash,
                                                              Map<String,Object> draft, ApprovedContext ctx,
                                                              List<String> disclosures) {
        int era = (chapterId - 1) / 4;
        Map<String,Object> sharedRaw = FullSeasonJson.optObject(draft, "sharedVanilla", "rewardDefinition");
        if (sharedRaw == null) throw new IllegalArgumentException("missing sharedVanilla C" + chapterId);
        TreeMap<String,Integer> shared = new TreeMap<>(normalizeIntMap(sharedRaw, "sharedVanilla"));

        Object rawLotsObj = draft.get("sharedTypedLots");
        if (rawLotsObj != null) {
            List<Object> lots = FullSeasonJson.asArray(rawLotsObj, "draft.sharedTypedLots");
            for (Object rawLot : lots) {
                Map<String,Object> lot = FullSeasonJson.asObject(rawLot, "draft.sharedTypedLots");
                if (!lot.keySet().equals(SHARED_LOT_KEYS)) {
                    throw new IllegalArgumentException("C" + chapterId + " sharedTypedLots entry keys must be exactly " + SHARED_LOT_KEYS);
                }
                String kind = FullSeasonJson.reqString(lot, "kind", "sharedTypedLots");
                if (!"SLIMEFUN_ITEM".equals(kind)) throw new IllegalArgumentException("C" + chapterId + " unsupported sharedTypedLots kind: " + kind);
                String id = FullSeasonJson.reqString(lot, "id", "sharedTypedLots");
                RegistryRecord rec = ctx.input().registry().get(id);
                if (rec == null) throw new IllegalArgumentException("C" + chapterId + " sharedTypedLots unknown SF id: " + id);
                if (!rec.observedAndUsable()) throw new IllegalArgumentException("C" + chapterId + " sharedTypedLots registry record unusable: " + id);
                int qty = FullSeasonJson.reqInt(lot, "qty", "sharedTypedLots");
                if (qty < 1 || qty > Math.min(64, rec.maxStackSize())) {
                    throw new IllegalArgumentException("C" + chapterId + " sharedTypedLots invalid qty for " + id + ": " + qty);
                }
                Map<String,Object> fbRaw = FullSeasonJson.optObject(lot, "fallbackVanilla", "sharedTypedLots");
                if (fbRaw == null) {
                    throw new IllegalArgumentException("C" + chapterId + " sharedTypedLots " + id + " missing explicit fallbackVanilla");
                }
                Map<String,Integer> fallback = normalizeIntMap(fbRaw, "sharedTypedLots.fallbackVanilla");
                if (fallback.isEmpty()) {
                    throw new IllegalArgumentException("C" + chapterId + " sharedTypedLots " + id + " fallbackVanilla must be non-empty");
                }
                if (!SHARED_TYPED_LOT_VERIFIED_CLAIM_PATH) {
                    mergeInto(shared, fallback, "C" + chapterId + " sharedVanilla+fallback");
                    disclosures.add("C" + chapterId + ": sharedTypedLot " + id + ":" + qty
                            + " has no verified shared typed claim path; explicit fallbackVanilla "
                            + new TreeMap<>(fallback) + " fully appended to sharedVanilla");
                }
            }
        }

        Map<String,Object> floorRaw = FullSeasonJson.optObject(draft, "personalFloor", "rewardDefinition");
        if (floorRaw == null) throw new IllegalArgumentException("missing personalFloor C" + chapterId);
        List<Object> tier10 = compileApprovedChoices(FullSeasonJson.reqArray(draft, "tier10", "rewardDefinition"),
                10, chapterId, era, seasonId, ctx, disclosures);
        List<Object> tier35 = compileApprovedChoices(FullSeasonJson.reqArray(draft, "tier35", "rewardDefinition"),
                35, chapterId, era, seasonId, ctx, disclosures);
        if (tier10.size() != 3 || tier35.size() != 4) throw new IllegalArgumentException("C" + chapterId + " must have exactly 3/4 choices");
        String memento = FullSeasonJson.reqString(draft, "mementoId", "rewardDefinition");
        Map<String,Object> rd = new TreeMap<>();
        rd.put("guaranteedMementoId", memento);
        rd.put("guaranteedMementoLabel", FullSeasonJson.optString(draft, "mementoLabel", "rewardDefinition") == null ? memento : FullSeasonJson.optString(draft, "mementoLabel", "rewardDefinition"));
        rd.put("landSharedPolicy", LAND_POLICY);
        if (draft.containsKey("scoreWeights")) {
            var scoreWeights = normalizeScoreWeights(FullSeasonJson.reqObject(draft, "scoreWeights", "rewardDefinition"));
            if (scoreWeights.values().stream().mapToInt(Integer::intValue).sum() != 100)
                throw new IllegalArgumentException("chapter score weights must total 100");
            rd.put("scoreWeights",scoreWeights);
        }
        rd.put("noCouponHoldingCap", true);
        rd.put("oneTierChoiceOnly", true);
        rd.put("tier10AttachedEntitlements", draft.containsKey("scoreWeights")
                ? Map.of(TypedChapterRewardModels.ATTACHED_COUPON_KEY, TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS,"PUBLIC_ROUTE_COUPON",9)
                : Map.of(TypedChapterRewardModels.ATTACHED_COUPON_KEY, TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS));
        rd.put("tier10Choices", tier10);
        rd.put("tier35AttachedEntitlements", draft.containsKey("scoreWeights")
                ? Map.of(TypedChapterRewardModels.ATTACHED_COUPON_KEY, TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS,"PUBLIC_ROUTE_COUPON",18)
                : Map.of(TypedChapterRewardModels.ATTACHED_COUPON_KEY, TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS));
        rd.put("tier35Choices", tier35);
        Map<String,Object> out = new TreeMap<>();
        out.put("chapterId", chapterId);
        out.put("gameplayBindingHash", gameplayHash);
        out.put("personalFloor", normalizeIntMap(floorRaw, "personalFloor"));
        out.put("rewardDefinition", rd);
        out.put("schema", "p3-reward-overlay-v1");
        out.put("seasonId", seasonId);
        out.put("sharedVanilla", shared);
        return out;
    }

    private static List<Object> compileApprovedChoices(List<Object> rawChoices, int tier, int chapterId, int era,
                                                       String seasonId, ApprovedContext ctx, List<String> disclosures) {
        List<Object> out = new ArrayList<>();
        Set<String> choiceIds = new HashSet<>();
        for (Object raw : rawChoices) {
            Map<String,Object> c = FullSeasonJson.asObject(raw, "draft.choice");
            for (String key : c.keySet()) if (!DRAFT_KEYS.contains(key)) throw new IllegalArgumentException("unknown draft choice key " + key);
            String id = FullSeasonJson.reqString(c, "id", "draft.choice");
            if (!id.matches("[A-Za-z0-9_-]{1,48}")) throw new IllegalArgumentException("invalid draft choice id: " + id);
            if (!choiceIds.add(id)) throw new IllegalArgumentException("C" + chapterId + " duplicate choice id: " + id);
            Map<String,Object> vanillaRaw = FullSeasonJson.optObject(c, "vanillaItems", "draft.choice");
            TreeMap<String,Integer> baseVanilla = vanillaRaw == null
                    ? new TreeMap<>() : new TreeMap<>(normalizeIntMap(vanillaRaw, "choice.vanillaItems"));
            TreeMap<String,Integer> rewards = new TreeMap<>(baseVanilla);
            TreeMap<String,Integer> sfLines = new TreeMap<>();
            boolean hasEntitlement = false;
            boolean hasMemento = false;
            boolean hasTechBox = false;
            Map<String,Object> techBoxJson = null;
            Object typed = c.get("typedCandidates");
            if (typed != null) {
                List<Object> candidates = FullSeasonJson.asArray(typed, "draft.choice.typedCandidates");
                for (Object rawTc : candidates) {
                    Map<String,Object> tc = FullSeasonJson.asObject(rawTc, "draft.choice.typedCandidate");
                    if (!tc.keySet().equals(TYPED_KEYS)) {
                        throw new IllegalArgumentException("C" + chapterId + " " + id + " typedCandidate keys must be exactly " + TYPED_KEYS);
                    }
                    String kind = FullSeasonJson.reqString(tc, "kind", "typedCandidate");
                    String tid = FullSeasonJson.reqString(tc, "id", "typedCandidate");
                    int tqty = FullSeasonJson.reqInt(tc, "qty", "typedCandidate");
                    if (tqty < 1 || tqty > 4096) throw new IllegalArgumentException("C" + chapterId + " " + id + " invalid typed qty " + tqty);
                    switch (kind) {
                        case "SLIMEFUN_ITEM" -> {
                            RegistryRecord rec = ctx.input().registry().get(tid);
                            if (rec == null) throw new IllegalArgumentException("C" + chapterId + " " + id + " unknown SF id: " + tid);
                            if (!rec.observedAndUsable()) {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " SF registry record unusable: " + tid);
                            }
                            if (ctx.input().approvedSlimefunIds().contains(tid)) {
                                if (tqty > rec.maxStackSize() || tqty > 64) {
                                    throw new IllegalArgumentException("C" + chapterId + " " + id + " SF qty exceeds maxStackSize for " + tid + ": " + tqty);
                                }
                                if (sfLines.putIfAbsent(tid, tqty) != null) {
                                    throw new IllegalArgumentException("C" + chapterId + " " + id + " duplicate SF line: " + tid);
                                }
                                Integer minEra = ctx.minEraById().get(tid);
                                if (minEra == null) throw new IllegalArgumentException("missing draft minEra for " + tid);
                                if (minEra > era) {
                                    throw new IllegalArgumentException("C" + chapterId + " " + id + " SF id era too high: " + tid + " minEra=" + minEra + " era=" + era);
                                }
                                disclosures.add("C" + chapterId + " " + id + ": approved SLIMEFUN_ITEM " + tid + " x" + tqty
                                        + " (researchKey=" + rec.researchKey() + ", researchId=" + rec.researchId() + ", minEra=" + minEra + ")");
                            } else if (RootApprovedRewardInput.SAFE_SLIMEFUN_IDS.contains(tid)) {
                                Map<String,Integer> replacement = deterministicFallback(chapterId, tier);
                                mergeInto(rewards, replacement, "C" + chapterId + " " + id);
                                disclosures.add("C" + chapterId + " " + id + ": safe SLIMEFUN_ITEM " + tid
                                        + " omitted from explicit ROOT approval; deterministic vanilla replacement "
                                        + new TreeMap<>(replacement) + " added");
                            } else {
                                Map<String,Integer> replacement = DEFERRED_SLIMEFUN_REPLACEMENTS.get(tid);
                                if (replacement == null) {
                                    throw new IllegalArgumentException("C" + chapterId + " " + id + " no practical replacement for deferred SF id: " + tid);
                                }
                                mergeInto(rewards, replacement, "C" + chapterId + " " + id);
                                disclosures.add("C" + chapterId + " " + id + ": deferred SLIMEFUN_ITEM " + tid
                                        + " not granted; practical vanilla replacement " + new TreeMap<>(replacement) + " added");
                            }
                        }
                        case "ENTITLEMENT" -> {
                            if (RootApprovedRewardInput.ALLOWED_ENTITLEMENT_IDS.contains(tid)) {
                                if (ctx.input().allowedEntitlements().contains(tid)) {
                                    putDistinct(rewards, tid, tqty, "C" + chapterId + " " + id);
                                    hasEntitlement = true;
                                    disclosures.add("C" + chapterId + " " + id + ": numeric entitlement " + tid + " x" + tqty
                                            + " emitted; grant only through existing typed choice receipt");
                                } else {
                                    disclosures.add("C" + chapterId + " " + id + ": numeric entitlement " + tid
                                            + " not in ROOT allowed runtime input; existing vanilla fallback retained");
                                }
                            } else if (RootApprovedRewardInput.DEFERRED_ENTITLEMENT_IDS.contains(tid)) {
                                disclosures.add("C" + chapterId + " " + id + ": deferred entitlement " + tid
                                        + " lacks reliable native support; not emitted; existing vanilla replacement retained");
                            } else {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " unknown ENTITLEMENT id: " + tid);
                            }
                        }
                        case "MEMENTO" -> {
                            if (!TypedMementoCatalog.isChoiceDisplayMementoId(tid)) {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " MEMENTO is not a registered display choice: " + tid);
                            }
                            if (tqty != 1) throw new IllegalArgumentException("C" + chapterId + " " + id + " display memento qty must be 1: " + tid);
                            if (TypedMementoCatalog.lookup(tid, chapterId).isEmpty()) {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " display memento chapter mismatch: " + tid);
                            }
                            putDistinct(rewards, tid, tqty, "C" + chapterId + " " + id);
                            hasMemento = true;
                            disclosures.add("C" + chapterId + " " + id + ": display collectible " + tid
                                    + " x1 emitted through existing typed choice material sub-receipt (PDC item)");
                        }
                        case "TECH_BOX" -> {
                            if (techBoxJson != null) {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " multiple TECH_BOX candidates not supported");
                            }
                            BoxDraft boxDraft = ctx.techBoxes().get(tid);
                            if (boxDraft == null) {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " TECH_BOX lacks frozen draft box specification: " + tid);
                            }
                            if (tqty != 1) throw new IllegalArgumentException("C" + chapterId + " " + id + " TECH_BOX qty must be 1: " + tid);
                            if (!baseVanilla.isEmpty()) {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " TECH_BOX cannot mix vanillaItems; box spec owns all outcomes");
                            }
                            TreeMap<String,Integer> draftFallback = new TreeMap<>(boxDraft.fallbackVanilla());
                            mergeInto(rewards, draftFallback, "C" + chapterId + " " + id);
                            if (!rewards.equals(draftFallback)) {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " TECH_BOX legacy fallback mismatch");
                            }
                            TreeMap<String,Integer> boxFallback = new TreeMap<>(draftFallback);
                            Map<String,Integer> additions = TECH_BOX_FALLBACK_ADDITIONS.get(tid);
                            if (additions == null) {
                                throw new IllegalArgumentException("C" + chapterId + " " + id + " TECH_BOX lacks safe vanilla fallback additions: " + tid);
                            }
                            mergeInto(boxFallback, additions, "C" + chapterId + " " + id + " techBox fallback");
                            for (var fe : boxFallback.entrySet()) {
                                if (!TechBoxRewardModels.validVanillaId(fe.getKey())
                                        || fe.getValue() == null || fe.getValue() < 1 || fe.getValue() > 64) {
                                    throw new IllegalArgumentException("C" + chapterId + " " + id
                                            + " invalid techBox fallback vanilla entry: " + fe.getKey() + ":" + fe.getValue());
                                }
                            }
                            Map<String,Object> categoriesJson = buildTechBoxCategories(
                                    ctx, chapterId, era, id, tid, boxDraft, disclosures);
                            techBoxJson = buildTechBoxJson(ctx, seasonId, chapterId, era, id, tid,
                                    categoriesJson, boxFallback);
                            hasTechBox = true;
                            disclosures.add("C" + chapterId + " " + id + ": TECH_BOX " + tid
                                    + " emitted as frozen real one-choice techBox (boxId=" + tid
                                    + ", specSha256=" + techBoxJson.get("specSha256")
                                    + ", fallbackVanilla=" + new TreeMap<>(boxFallback)
                                    + "); legacy option rewards retains draft fallback "
                                    + new TreeMap<>(draftFallback) + "; no TECH_BOX stub key");
                        }
                        default -> throw new IllegalArgumentException("C" + chapterId + " " + id + " unknown typed candidate kind: " + kind);
                    }
                }
            }
            if (hasMemento && baseVanilla.isEmpty()) {
                throw new IllegalArgumentException("C" + chapterId + " " + id + " display memento choice requires a vanilla material component for the existing material receipt");
            }
            Map<String,Object> compiled = new TreeMap<>();
            compiled.put("choiceId", id);
            if (!sfLines.isEmpty()) {
                if (hasEntitlement || hasMemento || hasTechBox) {
                    throw new IllegalArgumentException("C" + chapterId + " " + id + " slimefunChoice cannot mix with entitlement/memento/tech-box typed rewards");
                }
                for (String sfId : sfLines.keySet()) {
                    if (rewards.containsKey(sfId)) {
                        throw new IllegalArgumentException("C" + chapterId + " " + id + " duplicate/ambiguous raw reward id across SF and vanilla: " + sfId);
                    }
                }
                rewards.putAll(sfLines);
                compiled.put("slimefunChoice", buildSlimefunChoiceJson(ctx, seasonId, chapterId, era, id, rewards, sfLines.keySet()));
            }
            if (hasTechBox) {
                if (techBoxJson == null) {
                    throw new IllegalArgumentException("C" + chapterId + " " + id + " TECH_BOX missing frozen spec");
                }
                compiled.put("techBox", techBoxJson);
            }
            if (rewards.isEmpty()) rewards = new TreeMap<>(deterministicFallback(chapterId, tier));
            validateApprovedRewardMap(rewards, chapterId, id);
            compiled.put("rewards", rewards);
            compiled.put("tierMinScore", tier);
            out.add(compiled);
        }
        return out;
    }

    private static void putDistinct(TreeMap<String,Integer> rewards, String key, int qty, String label) {
        if (key == null || !key.matches("[A-Z0-9_]{1,64}") || qty < 1 || qty > 4096) {
            throw new IllegalArgumentException("invalid reward entry at " + label + ": " + key + ":" + qty);
        }
        if (rewards.putIfAbsent(key, qty) != null) {
            throw new IllegalArgumentException("duplicate reward key at " + label + ": " + key);
        }
    }

    private static void validateApprovedRewardMap(TreeMap<String,Integer> rewards, int chapterId, String choiceId) {
        if (rewards.isEmpty()) throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " empty rewards");
        for (var e : rewards.entrySet()) {
            String k = e.getKey();
            int q = e.getValue() == null ? 0 : e.getValue();
            if (!k.matches("[A-Z0-9_]{1,64}") || q < 1 || q > 4096) {
                throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " invalid reward " + k + ":" + q);
            }
            if (RESERVED_CHOICE_KEYS.contains(k)) {
                throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " reserved reward key cannot be emitted: " + k);
            }
            if (k.startsWith("MEMENTO_") && !TypedMementoCatalog.isChoiceDisplayMementoId(k)) {
                throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " non-display memento key cannot be emitted: " + k);
            }
            if (k.startsWith("TECH_BOX_")) {
                throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " TECH_BOX stub cannot be emitted: " + k);
            }
        }
    }

    private static Map<String,Object> buildTechBoxCategories(ApprovedContext ctx, int chapterId, int era,
                                                             String choiceId, String boxId, BoxDraft box,
                                                             List<String> disclosures) {
        Map<String,Object> out = new TreeMap<>();
        int sfCount = 0;
        for (String catName : List.of("component", "toolOrEquipment", "machineOrRare")) {
            List<Object> lines = new ArrayList<>();
            for (BoxDraftEntry e : box.categories().getOrDefault(catName, List.of())) {
                RegistryRecord rec = ctx.input().registry().get(e.id());
                if (rec == null) {
                    throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " techBox " + boxId
                            + " unknown SF candidate id: " + e.id());
                }
                if (!rec.observedAndUsable()) {
                    throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " techBox " + boxId
                            + " SF candidate registry record unusable: " + e.id());
                }
                if (ctx.input().approvedSlimefunIds().contains(e.id())) {
                    Integer minEra = ctx.minEraById().get(e.id());
                    if (minEra == null) {
                        throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " techBox " + boxId
                                + " missing draft minEra for " + e.id());
                    }
                    if (minEra > era) {
                        throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " techBox " + boxId
                                + " SF candidate era too high: " + e.id() + " minEra=" + minEra + " era=" + era);
                    }
                    if (e.qty() > Math.min(64, rec.maxStackSize())) {
                        throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " techBox " + boxId
                                + " SF candidate qty exceeds maxStackSize: " + e.id() + " x" + e.qty());
                    }
                    Map<String,Object> line = new TreeMap<>();
                    line.put("kind", "SLIMEFUN_ITEM");
                    line.put("id", e.id());
                    line.put("qty", e.qty());
                    lines.add(line);
                    sfCount++;
                    disclosures.add("C" + chapterId + " " + choiceId + ": techBox " + boxId + " candidate "
                            + catName + " " + e.id() + " x" + e.qty()
                            + " (researchKey=" + rec.researchKey() + ", researchId=" + rec.researchId() + ")");
                } else if (RootApprovedRewardInput.DEFERRED_SLIMEFUN_IDS.contains(e.id())) {
                    disclosures.add("C" + chapterId + " " + choiceId + ": techBox " + boxId + " deferred/unsafe SF candidate "
                            + e.id() + " omitted; never granted");
                } else if (RootApprovedRewardInput.SAFE_SLIMEFUN_IDS.contains(e.id())) {
                    disclosures.add("C" + chapterId + " " + choiceId + ": techBox " + boxId + " SF candidate "
                            + e.id() + " not in explicit ROOT approval; omitted");
                } else {
                    throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " techBox " + boxId
                            + " unknown/unclassified SF candidate id: " + e.id());
                }
            }
            lines.sort((a, b) -> ((String) ((Map<?,?>) a).get("id"))
                    .compareTo((String) ((Map<?,?>) b).get("id")));
            out.put(catName, lines);
        }
        if (sfCount == 0) {
            throw new IllegalArgumentException("C" + chapterId + " " + choiceId + " techBox " + boxId
                    + " has no approved safe SF candidate");
        }
        return out;
    }

    private static Map<String,Object> buildTechBoxJson(ApprovedContext ctx, String seasonId, int chapterId, int era,
                                                       String choiceId, String boxId,
                                                       Map<String,Object> categoriesJson,
                                                       Map<String,Integer> fallbackVanilla) {
        Map<String,Object> spec = new TreeMap<>();
        spec.put("schema", TechBoxRewardModels.SPEC_SCHEMA);
        spec.put("approvedBy", TechBoxRewardModels.APPROVED_BY);
        spec.put("settlementEra", era);
        spec.put("slimefunVersion", SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);

        Map<String,Object> binding = new TreeMap<>();
        binding.put("seasonId", seasonId);
        binding.put("chapterId", chapterId);
        binding.put("choiceId", choiceId);
        binding.put("boxId", boxId);
        binding.put("receiptKind", TechBoxRewardModels.RECEIPT_KIND);
        spec.put("binding", binding);

        Map<String,Object> weights = new TreeMap<>();
        weights.put("component", TechBoxRewardModels.COMPONENT_WEIGHT);
        weights.put("toolOrEquipment", TechBoxRewardModels.TOOL_WEIGHT);
        weights.put("machineOrRare", TechBoxRewardModels.MACHINE_WEIGHT);
        spec.put("weights", weights);

        Map<String,Object> pity = new TreeMap<>();
        pity.put("afterConsecutiveNonAdvanced", TechBoxRewardModels.PITY_THRESHOLD);
        pity.put("guaranteeOnNextOpen", true);
        pity.put("advancedCategories", List.of("toolOrEquipment", "machineOrRare"));
        spec.put("pity", pity);

        Map<String,Object> catalog = new TreeMap<>();
        catalog.put("sourceVersion", ctx.catalogSourceVersion());
        catalog.put("entries", ctx.catalogEntriesJson());
        spec.put("catalog", catalog);

        Map<String,Object> approval = new TreeMap<>();
        approval.put("approvalId", ctx.input().approvalId());
        approval.put("entries", ctx.approvalEntriesJson());
        spec.put("approval", approval);

        spec.put("categories", categoriesJson);
        spec.put("fallbackVanilla", new TreeMap<>(fallbackVanilla));
        String digest = FullSeasonJson.sha256Hex(FullSeasonJson.canonicalize(spec));
        spec.put("specSha256", digest);
        return spec;
    }

    private static Map<String,Object> buildSlimefunChoiceJson(ApprovedContext ctx, String seasonId, int chapterId, int era,
                                                              String choiceId, TreeMap<String,Integer> rewards,
                                                              Set<String> sfIds) {
        Map<String,Object> sf = new TreeMap<>();
        sf.put("schema", TypedChapterRewardModels.SF_CHOICE_FREEZE_SCHEMA);
        sf.put("approvedBy", TypedChapterRewardModels.SF_CHOICE_APPROVED_BY);
        sf.put("settlementEra", era);
        sf.put("slimefunVersion", SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);

        Map<String,Object> binding = new TreeMap<>();
        binding.put("seasonId", seasonId);
        binding.put("chapterId", chapterId);
        binding.put("choiceId", choiceId);
        binding.put("receiptKind", TypedChapterRewardModels.SF_CHOICE_RECEIPT_KIND);
        sf.put("binding", binding);

        Map<String,Object> catalog = new TreeMap<>();
        catalog.put("sourceVersion", ctx.catalogSourceVersion());
        catalog.put("entries", ctx.catalogEntriesJson());
        sf.put("catalog", catalog);

        Map<String,Object> approval = new TreeMap<>();
        approval.put("approvalId", ctx.input().approvalId());
        approval.put("entries", ctx.approvalEntriesJson());
        sf.put("approval", approval);

        List<Object> lines = new ArrayList<>();
        TreeMap<String,Integer> sfSorted = new TreeMap<>();
        TreeMap<String,Integer> vanillaSorted = new TreeMap<>();
        for (var e : rewards.entrySet()) {
            if (sfIds.contains(e.getKey())) sfSorted.put(e.getKey(), e.getValue());
            else vanillaSorted.put(e.getKey(), e.getValue());
        }
        for (var e : sfSorted.entrySet()) {
            Map<String,Object> line = new TreeMap<>();
            line.put("kind", "SLIMEFUN_ITEM");
            line.put("id", e.getKey());
            line.put("qty", e.getValue());
            lines.add(line);
        }
        for (var e : vanillaSorted.entrySet()) {
            Map<String,Object> line = new TreeMap<>();
            line.put("kind", "VANILLA_MATERIAL");
            line.put("id", e.getKey());
            line.put("qty", e.getValue());
            lines.add(line);
        }
        sf.put("lines", lines);
        return sf;
    }

    private static void mergeInto(TreeMap<String,Integer> target, Map<String,Integer> addition, String label) {
        for (var e : new TreeMap<>(addition).entrySet()) {
            String key = e.getKey();
            int qty = e.getValue() == null ? 0 : e.getValue();
            if (key == null || !key.matches("[A-Z0-9_]{1,64}") || qty < 1) {
                throw new IllegalArgumentException("invalid merge reward at " + label + ": " + key + ":" + qty);
            }
            int sum = Math.addExact(target.getOrDefault(key, 0), qty);
            if (sum > 4096) throw new IllegalArgumentException("merged reward qty exceeds 4096 at " + label + ": " + key);
            target.put(key, sum);
        }
    }

    private static Map<String,Integer> normalizeScoreWeights(Map<String,Object> raw) {
        var out=new TreeMap<String,Integer>();
        for(var e:raw.entrySet()){
            if(!e.getKey().matches("[a-z0-9_]{1,80}")||!(e.getValue() instanceof FullSeasonJson.Num n)||!n.isInteger())
                throw new IllegalArgumentException("invalid score goal");
            int weight=n.value().intValueExact();if(weight<1||weight>100)throw new IllegalArgumentException("score weight bounds");
            out.put(e.getKey(),weight);
        }
        return out;
    }
    private static Map<String,Integer> normalizeIntMap(Map<String,Object> raw, String label) {
        TreeMap<String,Integer> out = new TreeMap<>();
        for (var e : raw.entrySet()) {
            if (!e.getKey().matches("[A-Z0-9_]{1,64}")) throw new IllegalArgumentException("invalid reward key " + e.getKey());
            int q;
            Object v = e.getValue();
            if (!(v instanceof FullSeasonJson.Num n) || !n.isInteger()) throw new IllegalArgumentException("non-integer " + label);
            q = n.value().intValueExact();
            if (q <= 0 || q > 4096) throw new IllegalArgumentException("invalid quantity " + label);
            if (TypedChapterRewardModels.classifyRewardMap(Map.of(e.getKey(), q)).hasAccountEntitlements()
                    || TypedChapterRewardModels.classifyRewardMap(Map.of(e.getKey(), q)).hasUnresolvedStubs()
                    || TypedChapterRewardModels.classifyRewardMap(Map.of(e.getKey(), q)).hasDisplayMementos())
                throw new IllegalArgumentException("typed reward is not allowed in " + label + ": " + e.getKey());
            out.put(e.getKey(), q);
        }
        return out;
    }

    private static Map<String,Integer> deterministicFallback(int chapterId, int tier) {
        int era = (chapterId - 1) / 4;
        TreeMap<String,Integer> out = new TreeMap<>();
        out.put("IRON_INGOT", tier == 35 ? 16 + era * 4 : 8 + era * 2);
        out.put("EXPERIENCE_BOTTLE", tier == 35 ? 8 + era * 4 : 4 + era * 2);
        if (era >= 1) out.put("COPPER_INGOT", tier == 35 ? 16 : 8);
        return out;
    }
}
