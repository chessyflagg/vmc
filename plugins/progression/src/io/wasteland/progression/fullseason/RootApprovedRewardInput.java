package io.wasteland.progression.fullseason;

import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * P3-123 explicit ROOT-approved reward input for the full-season reward compiler.
 *
 * <p>Two independent inputs are required and bound together by the compiler:</p>
 * <ul>
 *   <li>SF62-OBSERVED-REGISTRY.json: the actual observed Slimefun item id/research key/id/max stack
 *       evidence. The registry itself is explicitly QA_OBSERVED_NOT_FORMAL_APPROVAL and is never
 *       treated as safety approval.</li>
 *   <li>The ROOT approval JSON: an explicit per-item safety decision for every registry id plus an
 *       explicit allow-list of numeric account entitlements whose native runtime hookup ROOT has
 *       actually approved. Missing/unknown/extra records fail closed.</li>
 * </ul>
 *
 * <p>The built-in safe category allow-list reflects ROOT's P3-123 instruction: ordinary registered
 * safe components/materials, first aid, portable crafter and ordinary machine options may be
 * enabled. Area-damaging/explosive/special-effect tools and equipment remain deferred until real
 * safety confirmation. This class never grants anything and never unlocks research.</p>
 */
public final class RootApprovedRewardInput {
    public static final String SCHEMA = "p3-root-reward-approval-v1";
    public static final String APPROVED_BY = "ROOT";
    public static final String EXPECTED_REGISTRY_SOURCE = "SF62-OBSERVED-REGISTRY.json";

    /** ROOT P3-123 safe categories: components/materials, first aid, portable crafter, ordinary machines. */
    public static final Set<String> SAFE_SLIMEFUN_IDS = Collections.unmodifiableSet(new TreeSet<>(List.of(
            "ADVANCED_CIRCUIT_BOARD",
            "BANDAGE",
            "BASIC_CIRCUIT_BOARD",
            "BATTERY",
            "COOLING_UNIT",
            "COPPER_WIRE",
            "ELECTRIC_FURNACE",
            "ELECTRIC_INGOT_FACTORY",
            "ELECTRIC_MOTOR",
            "ENERGY_CONNECTOR",
            "HARDENED_GLASS",
            "LARGE_CAPACITOR",
            "MEDIUM_CAPACITOR",
            "PORTABLE_CRAFTER",
            "REINFORCED_ALLOY_INGOT",
            "REINFORCED_PLATE",
            "SMALL_CAPACITOR",
            "SOLAR_GENERATOR",
            "STEEL_INGOT")));

    /** Deferred until actual safety confirmation: explosive/area/special-effect or unconfirmed tools. */
    public static final Set<String> DEFERRED_SLIMEFUN_IDS = Collections.unmodifiableSet(new TreeSet<>(List.of(
            "EXPLOSIVE_BOW",
            "ICY_BOW",
            "PICKAXE_OF_THE_SEEKER",
            "REINFORCED_ALLOY_MULTI_TOOL",
            "STEEL_MULTI_TOOL")));

    /** Numeric entitlements whose native consume/hook is defined and may be explicitly allowed by ROOT. */
    public static final Set<String> ALLOWED_ENTITLEMENT_IDS = Collections.unmodifiableSet(new TreeSet<>(List.of(
            "CAMP_RESET_COUPON",
            "PUBLIC_ROUTE_COUPON", "ERA_COORD_COUPON")));

    /** Defined but not emitted as choice rewards until reliable native support exists. */
    public static final Set<String> DEFERRED_ENTITLEMENT_IDS = Collections.unmodifiableSet(new TreeSet<>(List.of(
            "EXTRA_WARP_SLOT")));

    private static final Set<String> REGISTRY_ROOT_KEYS = Set.of(
            "schema", "mode", "pluginVersion", "verifiedAt", "records");
    private static final Set<String> REGISTRY_RECORD_KEYS = Set.of(
            "id", "researchKey", "researchId", "maxStackSize", "foundAndEnabled",
            "identityVerified", "qaBothResearchStates", "formalSafetyApproval");
    private static final Set<String> APPROVAL_ROOT_KEYS = Set.of(
            "schema", "approvalId", "approvedBy", "registrySource", "slimefunApprovals",
            "allowedEntitlements", "deferredEntitlements");
    private static final Set<String> APPROVAL_DECISION_KEYS = Set.of("id", "safetyApproved", "reason");

    /** One actual observed registry record. */
    public record RegistryRecord(
            String id,
            String researchKey,
            long researchId,
            int maxStackSize,
            boolean foundAndEnabled,
            boolean identityVerified,
            boolean qaBothResearchStates,
            boolean formalSafetyApproval) {
        public boolean observedAndUsable() {
            return foundAndEnabled && identityVerified && qaBothResearchStates
                    && researchKey != null && !researchKey.isBlank() && researchId >= 0
                    && maxStackSize >= 1 && maxStackSize <= 64;
        }
    }

    /** Explicit per-id ROOT decision (reason is retained for audit). */
    public record SlimefunDecision(String id, boolean safetyApproved, String reason) {}

    private final String approvalId;
    private final Map<String, RegistryRecord> registry;
    private final Set<String> approvedSlimefunIds;
    private final Set<String> allowedEntitlements;
    private final Map<String, SlimefunDecision> decisions;
    private final Map<String, String> deferredEntitlements;

    private RootApprovedRewardInput(String approvalId,
                                    Map<String, RegistryRecord> registry,
                                    Set<String> approvedSlimefunIds,
                                    Set<String> allowedEntitlements,
                                    Map<String, SlimefunDecision> decisions,
                                    Map<String, String> deferredEntitlements) {
        this.approvalId = approvalId;
        this.registry = Collections.unmodifiableMap(new TreeMap<>(registry));
        this.approvedSlimefunIds = Collections.unmodifiableSet(new TreeSet<>(approvedSlimefunIds));
        this.allowedEntitlements = Collections.unmodifiableSet(new TreeSet<>(allowedEntitlements));
        this.decisions = Collections.unmodifiableMap(new TreeMap<>(decisions));
        this.deferredEntitlements = Collections.unmodifiableMap(new TreeMap<>(deferredEntitlements));
    }

    public static RootApprovedRewardInput load(Path registryPath, Path approvalPath) throws IOException {
        Objects.requireNonNull(registryPath, "registryPath");
        Objects.requireNonNull(approvalPath, "approvalPath");
        return parse(Files.readString(registryPath, StandardCharsets.UTF_8),
                Files.readString(approvalPath, StandardCharsets.UTF_8));
    }

    /** Strict parser binding observed registry evidence to explicit ROOT decisions. */
    public static RootApprovedRewardInput parse(String registryJson, String approvalJson) {
        Map<String, RegistryRecord> registry = parseRegistry(registryJson);
        Map<String, Object> approval = FullSeasonJson.parseObject(approvalJson, "ROOT reward approval");
        if (!approval.keySet().equals(APPROVAL_ROOT_KEYS)) {
            throw new IllegalArgumentException("ROOT approval keys must be exactly " + APPROVAL_ROOT_KEYS);
        }
        if (!SCHEMA.equals(FullSeasonJson.reqString(approval, "schema", "approval"))) {
            throw new IllegalArgumentException("unsupported ROOT approval schema");
        }
        if (!APPROVED_BY.equals(FullSeasonJson.reqString(approval, "approvedBy", "approval"))) {
            throw new IllegalArgumentException("ROOT approval must be approvedBy=ROOT");
        }
        String approvalId = FullSeasonJson.reqString(approval, "approvalId", "approval");
        if (!approvalId.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new IllegalArgumentException("invalid approvalId");
        }
        String registrySource = FullSeasonJson.reqString(approval, "registrySource", "approval");
        if (!EXPECTED_REGISTRY_SOURCE.equals(registrySource)) {
            throw new IllegalArgumentException("registrySource must be " + EXPECTED_REGISTRY_SOURCE);
        }

        List<Object> rawDecisions = FullSeasonJson.reqArray(approval, "slimefunApprovals", "approval");
        Map<String, SlimefunDecision> decisions = new TreeMap<>();
        Set<String> approved = new TreeSet<>();
        for (Object raw : rawDecisions) {
            Map<String, Object> obj = FullSeasonJson.asObject(raw, "approval.slimefunApprovals");
            if (!obj.keySet().equals(APPROVAL_DECISION_KEYS)) {
                throw new IllegalArgumentException("approval decision keys must be exactly " + APPROVAL_DECISION_KEYS);
            }
            String id = FullSeasonJson.reqString(obj, "id", "approval.decision");
            if (!SlimefunFrozenRewardCatalog.validId(id)) throw new IllegalArgumentException("invalid approval id: " + id);
            RegistryRecord rec = registry.get(id);
            if (rec == null) throw new IllegalArgumentException("approval decision for unknown registry id: " + id);
            boolean safetyApproved = FullSeasonJson.reqBoolean(obj, "safetyApproved", "approval.decision");
            String reason = FullSeasonJson.reqString(obj, "reason", "approval.decision");
            if (reason.isBlank() || reason.length() > 240) {
                throw new IllegalArgumentException("approval decision requires a concise reason: " + id);
            }
            if (decisions.put(id, new SlimefunDecision(id, safetyApproved, reason)) != null) {
                throw new IllegalArgumentException("duplicate approval decision: " + id);
            }
            if (safetyApproved) {
                if (!SAFE_SLIMEFUN_IDS.contains(id)) {
                    throw new IllegalArgumentException("ROOT approval marks non-safe/deferred/unknown Slimefun id: " + id);
                }
                if (!rec.observedAndUsable()) {
                    throw new IllegalArgumentException("registry evidence incomplete or unverified for " + id);
                }
                approved.add(id);
            }
        }
        if (!decisions.keySet().equals(registry.keySet())) {
            Set<String> missing = new TreeSet<>(registry.keySet());
            missing.removeAll(decisions.keySet());
            throw new IllegalArgumentException("approval must record every registry id individually; missing=" + missing);
        }
        if (approved.isEmpty()) throw new IllegalArgumentException("no Slimefun ids approved by ROOT");

        Set<String> allowedEntitlements = new TreeSet<>();
        for (String raw : FullSeasonJson.reqStringList(approval, "allowedEntitlements", "approval")) {
            EntitlementKind kind = EntitlementKind.fromKey(raw)
                    .orElseThrow(() -> new IllegalArgumentException("unknown entitlement in allowedEntitlements: " + raw));
            if (!ALLOWED_ENTITLEMENT_IDS.contains(raw)) {
                throw new IllegalArgumentException("entitlement not allowed for compilation: " + raw
                        + (DEFERRED_ENTITLEMENT_IDS.contains(raw) ? " (lacks reliable native support)" : ""));
            }
            if (!kind.isGrantableNumeric()) {
                throw new IllegalArgumentException("entitlement is not numeric/grantable: " + raw);
            }
            allowedEntitlements.add(raw);
        }
        Map<String, String> deferredEntitlements = new TreeMap<>();
        Map<String, Object> rawDeferred = FullSeasonJson.reqObject(approval, "deferredEntitlements", "approval");
        for (var e : rawDeferred.entrySet()) {
            EntitlementKind kind = EntitlementKind.fromKey(e.getKey())
                    .orElseThrow(() -> new IllegalArgumentException("unknown deferred entitlement: " + e.getKey()));
            if (!(e.getValue() instanceof String s) || s.isBlank() || s.length() > 240) {
                throw new IllegalArgumentException("deferred entitlement requires concise reason: " + e.getKey());
            }
            if (!kind.isGrantableNumeric() || !kind.isConsumable()) {
                // EXTRA_WARP_SLOT is a permanent unit and remains explicitly deferred.
                if (!DEFERRED_ENTITLEMENT_IDS.contains(e.getKey())) {
                    throw new IllegalArgumentException("unexpected deferred entitlement: " + e.getKey());
                }
            }
            if (allowedEntitlements.contains(e.getKey())) {
                throw new IllegalArgumentException("entitlement cannot be both allowed and deferred: " + e.getKey());
            }
            deferredEntitlements.put(e.getKey(), s);
        }
        if (!deferredEntitlements.keySet().containsAll(DEFERRED_ENTITLEMENT_IDS)) {
            throw new IllegalArgumentException("deferredEntitlements must explicitly record " + DEFERRED_ENTITLEMENT_IDS);
        }
        return new RootApprovedRewardInput(approvalId, registry, approved, allowedEntitlements, decisions, deferredEntitlements);
    }

    private static Map<String, RegistryRecord> parseRegistry(String registryJson) {
        Map<String, Object> root = FullSeasonJson.parseObject(registryJson, EXPECTED_REGISTRY_SOURCE);
        if (!root.keySet().equals(REGISTRY_ROOT_KEYS)) {
            throw new IllegalArgumentException("SF62 registry keys must be exactly " + REGISTRY_ROOT_KEYS);
        }
        int schema = FullSeasonJson.reqInt(root, "schema", "registry");
        if (schema != 1) throw new IllegalArgumentException("unsupported SF62 registry schema: " + schema);
        String mode = FullSeasonJson.reqString(root, "mode", "registry");
        if (!"QA_OBSERVED_NOT_FORMAL_APPROVAL".equals(mode)) {
            throw new IllegalArgumentException("unexpected SF62 registry mode: " + mode);
        }
        String pluginVersion = FullSeasonJson.reqString(root, "pluginVersion", "registry");
        if (!SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION.equals(pluginVersion)) {
            throw new IllegalArgumentException("SF62 registry pluginVersion must be "
                    + SlimefunRewardApproval.VERIFIED_SLIMEFUN_VERSION);
        }
        FullSeasonJson.reqString(root, "verifiedAt", "registry");
        List<Object> records = FullSeasonJson.reqArray(root, "records", "registry");
        if (records.isEmpty()) throw new IllegalArgumentException("SF62 registry records must be non-empty");
        TreeMap<String, RegistryRecord> out = new TreeMap<>();
        for (Object raw : records) {
            Map<String, Object> obj = FullSeasonJson.asObject(raw, "registry.record");
            if (!obj.keySet().equals(REGISTRY_RECORD_KEYS)) {
                throw new IllegalArgumentException("SF62 registry record keys must be exactly " + REGISTRY_RECORD_KEYS);
            }
            String id = FullSeasonJson.reqString(obj, "id", "registry.record");
            if (!SlimefunFrozenRewardCatalog.validId(id)) throw new IllegalArgumentException("invalid registry id: " + id);
            String researchKey = FullSeasonJson.reqString(obj, "researchKey", "registry.record");
            if (researchKey.isBlank() || researchKey.length() > 160) {
                throw new IllegalArgumentException("invalid registry researchKey for " + id);
            }
            int researchId = FullSeasonJson.reqInt(obj, "researchId", "registry.record");
            if (researchId < 0) throw new IllegalArgumentException("invalid registry researchId for " + id);
            int maxStackSize = FullSeasonJson.reqInt(obj, "maxStackSize", "registry.record");
            if (maxStackSize < 1 || maxStackSize > 64) {
                throw new IllegalArgumentException("invalid registry maxStackSize for " + id);
            }
            boolean found = FullSeasonJson.reqBoolean(obj, "foundAndEnabled", "registry.record");
            boolean identity = FullSeasonJson.reqBoolean(obj, "identityVerified", "registry.record");
            boolean both = FullSeasonJson.reqBoolean(obj, "qaBothResearchStates", "registry.record");
            boolean formal = FullSeasonJson.reqBoolean(obj, "formalSafetyApproval", "registry.record");
            if (formal) {
                throw new IllegalArgumentException("observed QA registry must not claim formalSafetyApproval: " + id);
            }
            RegistryRecord rec = new RegistryRecord(id, researchKey, researchId, maxStackSize, found, identity, both, formal);
            if (out.put(id, rec) != null) throw new IllegalArgumentException("duplicate registry id: " + id);
        }
        Set<String> classified = new TreeSet<>(SAFE_SLIMEFUN_IDS);
        classified.addAll(DEFERRED_SLIMEFUN_IDS);
        if (!classified.equals(out.keySet())) {
            throw new IllegalArgumentException("registry ids must exactly match ROOT safe+deferred classification; registry="
                    + out.keySet() + " classified=" + classified);
        }
        return out;
    }

    /** Returns a copy with an explicitly different ROOT-allowed numeric entitlement set (still validated). */
    public RootApprovedRewardInput withAllowedEntitlements(Set<String> allowed) {
        Objects.requireNonNull(allowed, "allowed");
        Set<String> clean = new TreeSet<>();
        for (String raw : allowed) {
            EntitlementKind kind = EntitlementKind.fromKey(raw)
                    .orElseThrow(() -> new IllegalArgumentException("unknown entitlement: " + raw));
            if (!ALLOWED_ENTITLEMENT_IDS.contains(raw) || !kind.isGrantableNumeric()) {
                throw new IllegalArgumentException("entitlement not allowed for compilation: " + raw);
            }
            clean.add(raw);
        }
        if (!Collections.disjoint(clean, deferredEntitlements.keySet())) {
            throw new IllegalArgumentException("entitlement cannot be both allowed and deferred");
        }
        return new RootApprovedRewardInput(approvalId, registry, approvedSlimefunIds, clean, decisions, deferredEntitlements);
    }

    public String approvalId() { return approvalId; }
    public Map<String, RegistryRecord> registry() { return registry; }
    public Set<String> approvedSlimefunIds() { return approvedSlimefunIds; }
    public Set<String> allowedEntitlements() { return allowedEntitlements; }
    public Map<String, SlimefunDecision> decisions() { return decisions; }
    public Map<String, String> deferredEntitlements() { return deferredEntitlements; }
}
