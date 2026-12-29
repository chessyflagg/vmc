package io.wasteland.progression.fullseason;

import io.wasteland.progression.fullseason.FullSeasonJson.Num;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Typed, immutable view models for the generic 16-chapter full-season compile layer (schemaVersion 2).
 *
 * Zero Bukkit / SeasonLedger / Era1Compiler dependency. Runtime hookup is explicitly left to Root:
 * nothing in this package writes ledgers, activates chapters or touches live servers.
 */
public final class FullSeasonModels {
    private FullSeasonModels() {}

    /** Contract identifier of the normalized full-season candidate this compiler layer understands. */
    public static final int SUPPORTED_SCHEMA_VERSION = 2;
    public static final int CHAPTER_COUNT = 16;
    public static final int MIN_CHAPTER_ID = 1;
    public static final int MAX_CHAPTER_ID = 16;
    public static final String REQUIRED_WORLD_NAME = "wasteland";
    public static final int MAX_CONCURRENT_ACTIVITY_LEASES = 1;
    public static final int FINAL_DIFFICULTY_INDEX = 3;
    public static final int MAX_TARGET = 100_000;
    public static final int MIN_STAGES = 2;
    public static final int MAX_STAGES = 4;
    public static final String FROZEN_SIGNATURE_FORMAT = "full-season-chapter-canonical-json-sha256/v1";

    /**
     * Generic operation vocabulary of schema 2. The first group has native adapters (C1-C4 style);
     * the second group has NO live-server adapter yet and is compiled but reported as BLOCKED.
     */
    public enum OperationKind {
        // ---- native-ready generic operators (unchanged semantics from the Era I compiler) ----
        NPC_INTERACT(true, false),
        FIELD_NODE_VISIT(true, false),
        DELIVER(true, false),
        PLACE_IN_REGISTERED_ZONE(true, false),
        FACILITY_VERIFY(true, false),
        MATURE_CROP_HARVEST(true, false),
        VALID_COMBAT_KILL(true, false),
        MEDICAL_EFFECTIVE_USE(true, false),
        TEAM_PRODUCTION_ORDER(true, false),
        CONTROLLED_DEFENSE_EVENT(true, true),
        DEFENSE_BONUS_CONDITION(true, false),
        // ---- pending native implementation (data compiles; runtime is BLOCKED) ----
        ADAPTER_ONE_OF_GROUP(false, false),
        P1_REGION_STATE_CHECK(false, false),
        BOAT_ROUTE_RUN(false, false),
        VOYAGE_WATER_CHUNKS(false, false),
        NETWORK_IO_BATCH_PROOF(false, false),
        MULTI_NODE_SAMPLE_VERIFY(false, false),
        CONTROLLED_ELITE_OR_MINIBOSS_EVENT(false, true),
        ENERGY_GRID_LOAD_PROOF(false, false);

        private final boolean nativeReady;
        private final boolean leaseHolding;

        OperationKind(boolean nativeReady, boolean leaseHolding) {
            this.nativeReady = nativeReady;
            this.leaseHolding = leaseHolding;
        }

        /** True when a live-server adapter already exists (Era I native C1-C4 family). */
        public boolean isNativeReady() { return nativeReady; }

        /** True when the operator semantically owns the single global activity lease while running. */
        public boolean isLeaseHolding() { return leaseHolding; }

        public static Optional<OperationKind> parse(String raw) {
            if (raw == null) return Optional.empty();
            for (OperationKind k : values()) {
                if (k.name().equals(raw)) return Optional.of(k);
            }
            return Optional.empty();
        }

        public static Set<String> pendingNativeKindNames() {
            java.util.TreeSet<String> out = new java.util.TreeSet<>();
            for (OperationKind k : values()) {
                if (!k.nativeReady) out.add(k.name());
            }
            return Collections.unmodifiableSet(out);
        }
    }

    /** Site resolution status (schema 2 has no TEST_ONLY synthetic sites). */
    public enum SiteStatus {
        FIXED_NPC(true),
        READ_ONLY_LANDMARK(true),
        CANDIDATE_NOT_AUTHORIZED(false),
        TBD_FIELD_SURVEY(false);

        private final boolean resolvable;
        SiteStatus(boolean resolvable) { this.resolvable = resolvable; }
        public boolean isResolvable() { return resolvable; }

        public static Optional<SiteStatus> parse(String raw) {
            if (raw == null) return Optional.empty();
            for (SiteStatus s : values()) {
                if (s.name().equals(raw)) return Optional.of(s);
            }
            return Optional.empty();
        }
    }

    /** Typed reward entry classes of the normalized catalog (never Bukkit Material guesses). */
    public enum RewardKind {
        VANILLA_MATERIAL,
        TYPED_ENTITLEMENT,
        UNRESOLVED_TYPED_BOX,
        TYPED_MEMENTO
    }

    public enum IssueSeverity { BLOCKER, WARNING }

    /** One validation finding. Codes are stable machine-readable identifiers (see FullSeasonCompiler). */
    public record ValidationIssue(IssueSeverity severity, String code, int chapterId, String goalId, String message) {
        public boolean isBlocker() { return severity == IssueSeverity.BLOCKER; }

        @Override
        public String toString() {
            return severity + " " + code + " C" + chapterId + " [" + (goalId == null ? "-" : goalId) + "] " + message;
        }
    }

    /** Registry entry for a physical landmark / NPC / zone, including disclosure & authorization gates. */
    public record SiteEntry(
            String refId,
            String displayName,
            SiteStatus status,
            String worldName,
            Double x, Double y, Double z,
            Integer unlockChapterId,
            boolean hideBeforeDiscovery,
            String siteDisclosureGate,
            String provenance,
            Map<String, Object> raw) {

        public SiteEntry {
            raw = Collections.unmodifiableMap(new TreeMap<>(raw));
        }

        public boolean hasCoordinates() {
            return worldName != null && x != null && y != null && z != null;
        }

        public boolean isInventedCoordinateSet() {
            // TBD sites must not carry any coordinate/world guess at all
            return worldName != null || x != null || y != null || z != null;
        }
    }

    /** Normalized typed reward catalog entry (raw retained for signature coverage). */
    public record RewardCatalogEntry(String rewardId, RewardKind kind, String status, Map<String, Object> raw) {
        public RewardCatalogEntry {
            raw = Collections.unmodifiableMap(new TreeMap<>(raw));
        }
    }

    /**
     * Typed read-only view over one goal node. Filter flags may live under {@code filters} (verbose Era I
     * layout) or flattened at goal level (compact layout); {@link #filter(String)} merges both.
     */
    public static final class GoalView {
        private final Map<String, Object> raw;
        private final Map<String, Object> filters;

        public GoalView(Map<String, Object> raw) {
            this.raw = raw;
            Map<String, Object> f = FullSeasonJson.optObject(raw, "filters", "goal");
            this.filters = f == null ? Map.of() : f;
        }

        public Map<String, Object> raw() { return raw; }
        public boolean has(String key) { return raw.containsKey(key); }
        public Object get(String key) { return raw.get(key); }

        public String goalId() { return FullSeasonJson.reqString(raw, "goalId", "goal"); }

        /** Identity of this node: top-level goals use {@code goalId}, one-of tracks use {@code trackId}. */
        public String id() {
            if (raw.containsKey("trackId")) return FullSeasonJson.reqString(raw, "trackId", "track");
            return goalId();
        }

        public boolean isTrack() { return raw.containsKey("trackId"); }
        public int stageIndex() { return FullSeasonJson.reqInt(raw, "stageIndex", "goal"); }
        public boolean mandatory() { return FullSeasonJson.reqBoolean(raw, "mandatory", "goal"); }
        public OperationKind operationKind() {
            String name = FullSeasonJson.reqString(raw, "operationKind", "goal");
            return OperationKind.parse(name).orElseThrow(() -> new FullSeasonJson.JsonException(
                    "unknown operationKind '" + name + "' on goal " + goalId() + " (fail closed)"));
        }
        public int target() { return FullSeasonJson.reqInt(raw, "target", "goal"); }
        public int weightPct() { return FullSeasonJson.reqInt(raw, "weightPct", "goal"); }
        public String parentDisplayGroup() { return FullSeasonJson.optString(raw, "parentDisplayGroup", "goal"); }
        public String itemMaterial() { return FullSeasonJson.optString(raw, "itemMaterial", "goal"); }
        public String blockMaterial() { return FullSeasonJson.optString(raw, "blockMaterial", "goal"); }
        public String slimefunMachineId() { return FullSeasonJson.optString(raw, "slimefunMachineId", "goal"); }
        public String leaseServiceRef() { return FullSeasonJson.optString(raw, "leaseServiceRef", "goal"); }
        public String mobTagPdc() { return FullSeasonJson.optString(raw, "mobTagPdc", "goal"); }
        public String milestoneEffect() { return FullSeasonJson.optString(raw, "milestoneEffect", "goal"); }
        public String bonusCondition() { return FullSeasonJson.optString(raw, "bonusCondition", "goal"); }
        public String ledgerBlockerNote() { return FullSeasonJson.optString(raw, "ledgerBlockerNote", "goal"); }
        public String npcRole() { return FullSeasonJson.optString(raw, "npcRole", "goal"); }
        public String siteDisclosureGate() { return FullSeasonJson.optString(raw, "siteDisclosureGate", "goal"); }
        public String nativeImplStatus() { return FullSeasonJson.optString(raw, "nativeImplStatus", "goal"); }
        public String eventSource() { return FullSeasonJson.optString(raw, "eventSource", "goal"); }
        public String receiptNamespace() { return FullSeasonJson.optString(raw, "receiptNamespace", "goal"); }

        public boolean hideBeforeDiscovery() { return FullSeasonJson.optBoolean(raw, "hideBeforeDiscovery", false, "goal"); }
        public boolean releasesLeaseBeforeNextGoal() { return FullSeasonJson.optBoolean(raw, "releasesLeaseBeforeNextGoal", false, "goal"); }

        public List<String> siteRefs() { return FullSeasonJson.optStringList(raw, "siteRefs", "goal"); }
        public List<String> requiresCompletedGoalIds() { return FullSeasonJson.optStringList(raw, "requiresCompletedGoalIds", "goal"); }
        public List<String> forbidSimultaneousLeaseWith() { return FullSeasonJson.optStringList(raw, "forbidSimultaneousLeaseWith", "goal"); }
        public List<String> requiredStates() { return FullSeasonJson.optStringList(raw, "requiredStates", "goal"); }
        public List<String> variantPool() { return FullSeasonJson.optStringList(raw, "variantPool", "goal"); }
        public List<String> slimefunComponents() { return FullSeasonJson.optStringList(raw, "slimefunComponents", "goal"); }
        public List<String> slimefunComponentsAnyOf() { return FullSeasonJson.optStringList(raw, "slimefunComponentsAnyOf", "goal"); }

        public Map<String, Integer> facilityComponents() { return FullSeasonJson.optIntMap(raw, "facilityComponents", "goal"); }

        public boolean filter(String name) {
            Object v = raw.get(name);
            if (v == null) v = filters.get(name);
            return v instanceof Boolean b && b;
        }

        public List<String> filterList(String name) {
            Object v = raw.get(name);
            if (v == null) v = filters.get(name);
            if (v == null) return List.of();
            List<Object> arr = FullSeasonJson.asArray(v, "goal." + name);
            List<String> out = new ArrayList<>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                if (!(arr.get(i) instanceof String s)) {
                    throw new FullSeasonJson.JsonException("expected string at goal." + name + "[" + i + "]");
                }
                out.add(s);
            }
            return out;
        }

        public boolean hasFlattenedFilter(String name) {
            return raw.containsKey(name);
        }

        /** True when this goal itself needs the single global lease (defense / elite events). */
        public boolean holdsLease() {
            return operationKind().isLeaseHolding()
                    || (leaseServiceRef() != null && !leaseServiceRef().isBlank());
        }

        public List<GoalView> oneOfTracks() {
            if (!raw.containsKey("oneOfTracks") || raw.get("oneOfTracks") == null) return List.of();
            List<Object> arr = FullSeasonJson.reqArray(raw, "oneOfTracks", "goal");
            List<GoalView> out = new ArrayList<>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                out.add(new GoalView(FullSeasonJson.asObject(arr.get(i), "goal.oneOfTracks[" + i + "]")));
            }
            return out;
        }
    }

    /** Typed view over one chapter node (raw retained). */
    public static final class ChapterView {
        private final Map<String, Object> raw;
        private final int index;
        private final List<GoalView> goals;

        public ChapterView(Map<String, Object> raw, int index) {
            this.raw = raw;
            this.index = index;
            List<Object> arr = FullSeasonJson.reqArray(raw, "goals", path());
            List<GoalView> tmp = new ArrayList<>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                tmp.add(new GoalView(FullSeasonJson.asObject(arr.get(i), path() + ".goals[" + i + "]")));
            }
            this.goals = List.copyOf(tmp);
        }

        public Map<String, Object> raw() { return raw; }
        public int index() { return index; }
        public String path() { return "$.chapters[" + index + "]"; }
        public int chapterId() { return FullSeasonJson.reqInt(raw, "chapterId", path()); }
        public int era() { return FullSeasonJson.reqInt(raw, "era", path()); }
        public String chapterCode() { return FullSeasonJson.reqString(raw, "chapterCode", path()); }
        public List<Integer> prerequisites() { return FullSeasonJson.reqIntList(raw, "prerequisites", path()); }
        public List<String> stageIds() { return FullSeasonJson.reqStringList(raw, "stageIds", path()); }
        public List<GoalView> goals() { return goals; }
        public Map<String, Object> rewardDefinition() { return FullSeasonJson.reqObject(raw, "rewardDefinition", path()); }
        public Map<String, Object> p1OldSignalStationBinding() { return FullSeasonJson.optObject(raw, "p1OldSignalStationBinding", path()); }
        public Map<String, Object> p1RouteReusePolicy() { return FullSeasonJson.optObject(raw, "p1RouteReusePolicy", path()); }
        public Map<String, Object> seasonFinalePolicy() { return FullSeasonJson.optObject(raw, "seasonFinalePolicy", path()); }
    }

    /** Parsed full-season manifest: generic tree plus typed views. */
    public static final class FullSeasonManifest {
        private final Map<String, Object> root;
        private final Map<String, Object> policyRefs;
        private final Map<String, RewardCatalogEntry> rewardCatalog;
        private final Map<String, SiteEntry> siteRegistry;
        private final List<ChapterView> chapters;
        private final String canonicalRootJson;

        FullSeasonManifest(Map<String, Object> root,
                           Map<String, Object> policyRefs,
                           Map<String, RewardCatalogEntry> rewardCatalog,
                           Map<String, SiteEntry> siteRegistry,
                           List<ChapterView> chapters) {
            this.root = root;
            this.policyRefs = policyRefs;
            this.rewardCatalog = Collections.unmodifiableMap(new TreeMap<>(rewardCatalog));
            this.siteRegistry = Collections.unmodifiableMap(new TreeMap<>(siteRegistry));
            this.chapters = List.copyOf(chapters);
            this.canonicalRootJson = FullSeasonJson.canonicalize(root);
        }

        public Map<String, Object> root() { return root; }
        public Map<String, Object> policyRefs() { return policyRefs; }
        public Map<String, RewardCatalogEntry> rewardCatalog() { return rewardCatalog; }
        public Map<String, SiteEntry> siteRegistry() { return siteRegistry; }
        public List<ChapterView> chapters() { return chapters; }
        public String canonicalRootJson() { return canonicalRootJson; }
        public String manifestSignature() { return FullSeasonJson.sha256Hex(canonicalRootJson); }

        public String seasonId() { return FullSeasonJson.reqString(root, "seasonId", "$"); }
        public int schemaVersion() { return FullSeasonJson.reqInt(root, "schemaVersion", "$"); }
        public String manifestVersion() { return FullSeasonJson.reqString(root, "manifestVersion", "$"); }
        public String mode() { return FullSeasonJson.reqString(root, "mode", "$"); }
        public boolean activationAllowedFlag() { return FullSeasonJson.reqBoolean(root, "activationAllowed", "$"); }
        public String worldName() { return FullSeasonJson.reqString(root, "worldName", "$"); }
    }

    /** Per-chapter compile output: deterministic frozen signature + chapter-scoped findings. */
    public record CompiledChapter(
            int chapterId,
            int era,
            String chapterCode,
            String contentSignature,
            String canonicalChapterJson,
            boolean structuralDefectFree,
            List<String> pendingNativeGoalIds,
            List<ValidationIssue> issues) {

        public CompiledChapter {
            pendingNativeGoalIds = List.copyOf(pendingNativeGoalIds);
            issues = List.copyOf(issues);
        }
    }

    /** Overall compile result. Activation is NEVER granted by this layer (see {@link #activationAllowed()}). */
    public static final class CompileResult {
        private final FullSeasonManifest manifest;
        private final List<ValidationIssue> issues;
        private final Map<Integer, CompiledChapter> chapters;
        private final String manifestSignature;
        private final Set<String> pendingNativeOperatorKinds;
        private final List<String> pendingNativeGoals;

        CompileResult(FullSeasonManifest manifest,
                      List<ValidationIssue> issues,
                      Map<Integer, CompiledChapter> chapters,
                      String manifestSignature,
                      Set<String> pendingNativeOperatorKinds,
                      List<String> pendingNativeGoals) {
            this.manifest = manifest;
            this.issues = List.copyOf(issues);
            this.chapters = Collections.unmodifiableMap(new TreeMap<>(chapters));
            this.manifestSignature = manifestSignature;
            this.pendingNativeOperatorKinds = Collections.unmodifiableSet(new java.util.TreeSet<>(pendingNativeOperatorKinds));
            this.pendingNativeGoals = List.copyOf(pendingNativeGoals);
        }

        /** Always {@code false}: this layer compiles data only and never activates future chapters. */
        public boolean activationAllowed() { return false; }

        public FullSeasonManifest manifest() { return manifest; }
        public List<ValidationIssue> issues() { return issues; }
        public Map<Integer, CompiledChapter> chapters() { return chapters; }
        public String manifestSignature() { return manifestSignature; }
        public Set<String> pendingNativeOperatorKinds() { return pendingNativeOperatorKinds; }
        public List<String> pendingNativeGoals() { return pendingNativeGoals; }

        public List<ValidationIssue> blockers() {
            return issues.stream().filter(ValidationIssue::isBlocker).toList();
        }

        public List<ValidationIssue> warnings() {
            return issues.stream().filter(i -> !i.isBlocker()).toList();
        }

        /** Blockers that are NOT part of the documented candidate-blocker classes (real data defects). */
        public List<ValidationIssue> structuralDefects() {
            return blockers().stream().filter(i -> !FullSeasonCompiler.EXPECTED_CANDIDATE_BLOCKER_CODES.contains(i.code())).toList();
        }

        public CompiledChapter chapter(int chapterId) {
            CompiledChapter c = chapters.get(chapterId);
            if (c == null) throw new IllegalArgumentException("chapter not compiled: " + chapterId);
            return c;
        }

        public boolean hasBlockerCode(String code) {
            return issues.stream().anyMatch(i -> i.isBlocker() && i.code().equals(code));
        }

        public Map<String, String> chapterSignatures() {
            LinkedHashMap<String, String> out = new LinkedHashMap<>();
            for (var e : chapters.entrySet()) out.put("C" + e.getKey(), e.getValue().contentSignature());
            return out;
        }
    }

    /** Deterministic location of a goal inside the manifest (chapter index + goal index). */
    public record GoalLocation(int chapterIndex, int goalIndex, GoalView goal) {}

    /** Locate a goal id across all chapters (tracks are nested, not top-level goals). */
    public static Optional<GoalLocation> locateGoal(FullSeasonManifest manifest, String goalId) {
        for (ChapterView ch : manifest.chapters()) {
            for (int i = 0; i < ch.goals().size(); i++) {
                if (ch.goals().get(i).goalId().equals(goalId)) {
                    return Optional.of(new GoalLocation(ch.index(), i, ch.goals().get(i)));
                }
            }
        }
        return Optional.empty();
    }

    /** Helper for tests/tools: numeric value wrapper. */
    public static Num num(int v) { return new Num(Integer.toString(v)); }
}
