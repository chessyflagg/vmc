package io.wasteland.progression;

import com.google.gson.*;
import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.RegionState;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/**
 * Fail-closed facility anchor audit, full-state snapshot, application, graceful decorative
 * degradation, pre-RESTORED Slimefun machine live verification, restart consistency check,
 * and all-precheck + readback-verified rollback engine.
 *
 * Guarantees:
 * 1. Never force-loads unloaded chunks.
 * 2. Fails closed when reliable LandClaim or Slimefun API is unavailable.
 * 3. CRITICAL anchors enforce exact pre-state BlockData & tile verification (no future-state bypass).
 * 4. Refuses automatic modification of any unsupported TileState (containers, Campfire, Beacon,
 *    PDC-bearing or rich-formatted tiles, etc.).
 * 5. Snapshots verify schema, region_id, world, and per-anchor coordinate bindings; record full
 *    block state (material, BlockData, Banner patterns, Sign front/back sides & waxed state).
 * 6. Rollback pre-checks ALL snapshotted anchors before any write and verifies full readback on
 *    every restored anchor; partial rollback is NEVER reported as success.
 * 7. Restart / chunk-load consistency check detects both world-ahead-of-ledger (write succeeded,
 *    ledger commit failed) and ledger-ahead-of-world (ledger committed, world save not persisted).
 */
final class RegionFacilityEngine {
    static final int SNAPSHOT_SCHEMA = 1;

    enum ClaimStatus { ALLOWED, PLAYER_CLAIMED, API_UNAVAILABLE }
    enum TechStatus { CLEAR, OCCUPIED_TECH_MACHINE, API_UNAVAILABLE }
    enum TileKind { NONE, BANNER, SIGN, UNSUPPORTED_TILE }
    enum MachineVerifyStatus { VALID, CHUNK_UNLOADED, MISSING_OR_WRONG_ID, DISABLED_ITEM, API_UNAVAILABLE }

    enum AuditCode {
        OK,
        CHUNK_UNLOADED,
        CLAIM_API_UNAVAILABLE,
        PLAYER_CLAIM_CONFLICT,
        TECH_API_UNAVAILABLE,
        TECH_MACHINE_CONFLICT,
        CONTAINER_OR_TILE_CONFLICT,
        UNEXPECTED_BLOCK_OR_DATA,
        SNAPSHOT_INVALID,
        WRITE_FAILED,
        READBACK_MISMATCH,
        LEDGER_INVALID,
        PLAYER_MODIFIED_CONFLICT
    }

    record SignStateSnapshot(
            List<String> frontLines,
            String frontColor,
            boolean frontGlowing,
            List<String> backLines,
            String backColor,
            boolean backGlowing,
            boolean waxed
    ) {
        SignStateSnapshot {
            frontLines = pad4(frontLines);
            backLines = pad4(backLines);
            frontColor = frontColor == null ? "" : frontColor.trim().toUpperCase(Locale.ROOT);
            backColor = backColor == null ? "" : backColor.trim().toUpperCase(Locale.ROOT);
        }

        static List<String> pad4(List<String> in) {
            List<String> out = new ArrayList<>(4);
            for (int i = 0; i < 4; i++) {
                String line = (in != null && i < in.size() && in.get(i) != null) ? in.get(i) : "";
                out.add(line);
            }
            return List.copyOf(out);
        }
    }

    record BlockSnapshot(
            String material,
            String blockDataString,
            TileKind tileKind,
            List<BannerPatternSpec> bannerPatterns,
            SignStateSnapshot signState
    ) {
        BlockSnapshot {
            material = material == null ? "" : material.trim().toUpperCase(Locale.ROOT);
            blockDataString = blockDataString == null ? "" : blockDataString.trim();
            tileKind = tileKind == null ? TileKind.NONE : tileKind;
            bannerPatterns = bannerPatterns == null ? List.of() : List.copyOf(bannerPatterns);
        }

        static BlockSnapshot simple(String material, String blockDataString) {
            return new BlockSnapshot(material, blockDataString, TileKind.NONE, List.of(), null);
        }

        static BlockSnapshot unsupportedTile(String material, String blockDataString) {
            return new BlockSnapshot(material, blockDataString, TileKind.UNSUPPORTED_TILE, List.of(), null);
        }

        static BlockSnapshot banner(String material, String blockDataString, List<BannerPatternSpec> patterns) {
            return new BlockSnapshot(material, blockDataString, TileKind.BANNER, patterns, null);
        }

        static BlockSnapshot sign(String material, String blockDataString, SignStateSnapshot signState) {
            return new BlockSnapshot(material, blockDataString, TileKind.SIGN, List.of(), signState);
        }

        boolean isUnsupportedTile() {
            return tileKind == TileKind.UNSUPPORTED_TILE;
        }

        boolean matchesExactly(BlockSnapshot other) {
            if (other == null) return false;
            if (!material.equalsIgnoreCase(other.material)) return false;
            if (tileKind != other.tileKind) return false;
            if (!RegionPlan.parseBlockDataProps(blockDataString).equals(RegionPlan.parseBlockDataProps(other.blockDataString))) {
                return false;
            }
            if (!bannerPatterns.equals(other.bannerPatterns)) return false;
            return Objects.equals(signState, other.signState);
        }
    }

    record MachineVerifyResult(MachineVerifyStatus status, String actualId, String detail) {}

    record MachineFailure(String goalKey, String coordKey, MachineVerifyStatus status, String detail) {}

    enum MachineAuditOutcome {
        ALL_VERIFIED,
        DEFERRED_UNLOADED,
        MACHINES_MISSING,
        API_UNAVAILABLE
    }

    record MachineAuditReport(String regionId, MachineAuditOutcome outcome, List<MachineFailure> failures, String message) {
        boolean verified() { return outcome == MachineAuditOutcome.ALL_VERIFIED; }
    }

    interface WorldAccess {
        boolean isChunkLoaded(String world, int chunkX, int chunkZ);
        BlockSnapshot readBlock(String world, int x, int y, int z);
        boolean writeAnchor(String world, int x, int y, int z, AnchorKind kind, AnchorStateSpec target);
        boolean restoreBlockSnapshot(String world, int x, int y, int z, BlockSnapshot baseline);
    }

    interface ClaimAccess {
        ClaimStatus checkLocation(String world, int x, int z);
        ClaimStatus checkChunk(String world, int chunkX, int chunkZ);
    }

    interface TechBlockAccess {
        TechStatus checkBlock(String world, int x, int y, int z);

        default MachineVerifyResult verifyMachineAt(String world, int x, int y, int z, Collection<String> allowedIds) {
            return new MachineVerifyResult(MachineVerifyStatus.API_UNAVAILABLE, "", "machine verification not implemented");
        }
    }

    record AnchorCheckResult(String anchorId, AnchorSeverity severity, BlockPos pos, AuditCode code, String detail) {
        boolean ok() { return code == AuditCode.OK; }
    }

    record ChunkCheckResult(ChunkPos chunk, AuditCode code, String detail) {
        boolean ok() { return code == AuditCode.OK; }
    }

    record AuditReport(String regionId, List<ChunkCheckResult> chunks, List<AnchorCheckResult> anchors) {
        boolean allCriticalOk() {
            return anchors.stream().filter(a -> a.severity() == AnchorSeverity.CRITICAL).allMatch(AnchorCheckResult::ok);
        }

        boolean anyCriticalChunkUnloaded() {
            return anchors.stream().anyMatch(a -> a.severity() == AnchorSeverity.CRITICAL && a.code() == AuditCode.CHUNK_UNLOADED);
        }

        boolean anyCriticalHardFailure() {
            return anchors.stream().anyMatch(a -> a.severity() == AnchorSeverity.CRITICAL
                    && a.code() != AuditCode.OK && a.code() != AuditCode.CHUNK_UNLOADED);
        }

        boolean coreChunksOk() {
            return chunks.stream().allMatch(ChunkCheckResult::ok);
        }

        boolean fullyClean() {
            return coreChunksOk() && anchors.stream().allMatch(AnchorCheckResult::ok);
        }

        String summaryLine() {
            long cFail = anchors.stream().filter(a -> a.severity() == AnchorSeverity.CRITICAL && !a.ok()).count();
            long dFail = anchors.stream().filter(a -> a.severity() == AnchorSeverity.DECORATIVE && !a.ok()).count();
            long chFail = chunks.stream().filter(c -> !c.ok()).count();
            return "audit region=" + regionId + " coreChunkIssues=" + chFail + " criticalIssues=" + cFail + " decorativeIssues=" + dFail;
        }
    }

    enum ApplyOutcome {
        SUCCESS,
        DEFERRED_UNLOADED,
        FAILED_CRITICAL_CONFLICT,
        FAILED_WRITE_ROLLED_BACK,
        FAILED_WRITE_ROLLBACK_INCOMPLETE
    }

    record ApplyResult(
            ApplyOutcome outcome,
            boolean criticalVerified,
            Map<String, String> degradedDecoratives,
            List<AnchorCheckResult> failures,
            String message
    ) {}

    enum ConsistencyStatus {
        CONSISTENT,
        DEFERRED_UNLOADED,
        WORLD_AHEAD_OF_LEDGER_APPLYING,
        WORLD_AHEAD_OF_LEDGER_SNAPSHOT,
        LEDGER_AHEAD_OF_WORLD,
        INTERRUPTED_APPLYING_OLD_WORLD,
        INTERRUPTED_APPLYING_MIXED,
        WORLD_DRIFT_CONFLICT
    }

    record ConsistencyReport(String regionId, ConsistencyStatus status, List<AnchorCheckResult> issues, String detail) {
        boolean ok() { return status == ConsistencyStatus.CONSISTENT; }
    }

    record StoredAnchorBaseline(
            String anchorId,
            String world,
            int x,
            int y,
            int z,
            BlockSnapshot snapshot,
            String recordedAt
    ) {
        String material() { return snapshot.material(); }
        String blockDataString() { return snapshot.blockDataString(); }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private final Path snapshotDir;
    private final WorldAccess world;
    private final ClaimAccess claims;
    private final TechBlockAccess tech;

    RegionFacilityEngine(Path snapshotDir, WorldAccess world, ClaimAccess claims, TechBlockAccess tech) {
        this.snapshotDir = Objects.requireNonNull(snapshotDir, "snapshotDir");
        this.world = Objects.requireNonNull(world, "world");
        this.claims = Objects.requireNonNull(claims, "claims");
        this.tech = Objects.requireNonNull(tech, "tech");
    }

    /** Read-only comprehensive audit assuming initial/current region state (zero world writes). */
    AuditReport audit(RegionDef region) {
        return audit(region, RegionState.UNDISCOVERED);
    }

    /** Read-only comprehensive audit relative to the region's current ledger state (zero world writes). */
    AuditReport audit(RegionDef region, RegionState currentState) {
        String w = region.bounds().world();
        List<ChunkCheckResult> chunkResults = new ArrayList<>();
        for (ChunkPos cp : region.bounds().protectedCoreChunks()) {
            ClaimStatus cs = claims.checkChunk(w, cp.x(), cp.z());
            chunkResults.add(switch (cs) {
                case ALLOWED -> new ChunkCheckResult(cp, AuditCode.OK, "clear");
                case PLAYER_CLAIMED -> new ChunkCheckResult(cp, AuditCode.PLAYER_CLAIM_CONFLICT, "claimed by non-admin player");
                case API_UNAVAILABLE -> new ChunkCheckResult(cp, AuditCode.CLAIM_API_UNAVAILABLE, "claim API unavailable (fail-closed)");
            });
        }

        Map<String, StoredAnchorBaseline> baselines;
        String snapError = null;
        try {
            baselines = loadSnapshot(region);
        } catch (IOException ex) {
            baselines = Map.of();
            snapError = ex.getMessage();
        }

        List<AnchorCheckResult> anchorResults = new ArrayList<>();
        for (ManagedAnchor a : region.managedAnchors()) {
            if (snapError != null) {
                anchorResults.add(new AnchorCheckResult(a.id(), a.severity(), a.pos(), AuditCode.SNAPSHOT_INVALID, snapError));
            } else {
                anchorResults.add(checkAnchor(w, a, currentState, null, baselines.containsKey(a.id()), false));
            }
        }
        return new AuditReport(region.id(), List.copyOf(chunkResults), List.copyOf(anchorResults));
    }

    AnchorCheckResult checkAnchor(
            String worldName,
            ManagedAnchor anchor,
            RegionState currentState,
            RegionState targetState,
            boolean hasBaseline,
            boolean allowTargetForReapply) {
        BlockPos pos = anchor.pos();
        if (!world.isChunkLoaded(worldName, pos.chunkX(), pos.chunkZ())) {
            return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.CHUNK_UNLOADED,
                    "chunk (" + pos.chunkX() + "," + pos.chunkZ() + ") not loaded");
        }
        ClaimStatus cs = claims.checkLocation(worldName, pos.x(), pos.z());
        if (cs == ClaimStatus.API_UNAVAILABLE) {
            return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.CLAIM_API_UNAVAILABLE,
                    "LandClaim API unavailable (fail-closed)");
        }
        if (cs == ClaimStatus.PLAYER_CLAIMED) {
            return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.PLAYER_CLAIM_CONFLICT,
                    "inside non-admin player claim");
        }
        TechStatus ts = tech.checkBlock(worldName, pos.x(), pos.y(), pos.z());
        if (ts == TechStatus.API_UNAVAILABLE) {
            return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.TECH_API_UNAVAILABLE,
                    "Slimefun storage check unavailable (fail-closed)");
        }
        if (ts == TechStatus.OCCUPIED_TECH_MACHINE) {
            return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.TECH_MACHINE_CONFLICT,
                    "occupied by Slimefun/tech machine");
        }
        BlockSnapshot snap = world.readBlock(worldName, pos.x(), pos.y(), pos.z());
        if (snap == null) {
            return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                    "unable to read block snapshot");
        }
        if (snap.isUnsupportedTile()) {
            return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.CONTAINER_OR_TILE_CONFLICT,
                    "occupied by container or unsupported TileState (" + snap.material() + ")");
        }
        if (!matchesPreState(anchor, currentState, targetState, snap, hasBaseline, allowTargetForReapply)) {
            return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                    "actual=" + snap.material() + " [" + snap.blockDataString() + "] tile=" + snap.tileKind()
                            + " fails exact pre-state validation for " + anchor.severity());
        }
        return new AnchorCheckResult(anchor.id(), anchor.severity(), pos, AuditCode.OK, "verified");
    }

    private static boolean matchesPreState(
            ManagedAnchor anchor,
            RegionState currentState,
            RegionState targetState,
            BlockSnapshot actual,
            boolean hasBaseline,
            boolean allowTargetForReapply) {
        if (anchor.severity() == AnchorSeverity.CRITICAL) {
            if (allowTargetForReapply && targetState != null) {
                AnchorStateSpec targetSpec = highestSpecAtOrBefore(anchor, targetState);
                if (targetSpec != null && matchesAnchorSpec(anchor.kind(), targetSpec, actual)) return true;
            }
            if (hasBaseline && currentState != null) {
                AnchorStateSpec currentSpec = highestSpecAtOrBefore(anchor, currentState);
                if (currentSpec != null) {
                    if (matchesAnchorSpec(anchor.kind(), currentSpec, actual)) return true;
                    // Allow exact expected_before ONLY during explicit reapply (e.g. ledger-ahead-of-world recovery)
                    if (!allowTargetForReapply) return false;
                }
            }
            // Strict exact pre-state match against expected_before (NO future-state bypass!)
            for (BlockStateMatcher m : anchor.expectedBefore()) {
                if (m.matchesExact(actual.material(), actual.blockDataString()) && tileKindCompatibleWithMaterial(actual)) {
                    return true;
                }
            }
            return false;
        }

        // DECORATIVE anchors still block unsupported tiles/claims/machines, allow expected_before or current/reapply managed state
        for (BlockStateMatcher m : anchor.expectedBefore()) {
            if (m.matches(actual.material(), actual.blockDataString()) && tileKindCompatibleWithMaterial(actual)) {
                return true;
            }
        }
        if (currentState != null && anchor.states().containsKey(currentState)
                && matchesAnchorSpec(anchor.kind(), anchor.states().get(currentState), actual)) {
            return true;
        }
        if (allowTargetForReapply && targetState != null && anchor.states().containsKey(targetState)
                && matchesAnchorSpec(anchor.kind(), anchor.states().get(targetState), actual)) {
            return true;
        }
        return false;
    }

    private static boolean tileKindCompatibleWithMaterial(BlockSnapshot snap) {
        if (snap == null || snap.isUnsupportedTile()) return false;
        if (RegionPlan.isUnsupportedTileMaterial(snap.material())) return false;
        if (snap.material().endsWith("_BANNER")) return snap.tileKind() == TileKind.BANNER;
        if (snap.material().endsWith("_SIGN")) return snap.tileKind() == TileKind.SIGN;
        return snap.tileKind() == TileKind.NONE;
    }

    private static final Set<String> LEGACY_COPPER_LIGHTS = Set.of(
            "COPPER_BULB", "EXPOSED_COPPER_BULB", "WEATHERED_COPPER_BULB", "OXIDIZED_COPPER_BULB",
            "WAXED_COPPER_BULB", "WAXED_EXPOSED_COPPER_BULB", "WAXED_WEATHERED_COPPER_BULB", "WAXED_OXIDIZED_COPPER_BULB");

    private static boolean legacyManagedCopper(AnchorKind kind, AnchorStateSpec spec) {
        return kind == AnchorKind.LIGHT && spec != null && "COPPER_BULB".equals(spec.material())
                && spec.blockDataProperties().keySet().equals(Set.of("lit", "powered"));
    }

    /** Physical application/rollback writes a waxed bulb, without mutating configuration or ledger fingerprint. */
    static AnchorStateSpec physicalManagedTarget(AnchorKind kind, AnchorStateSpec spec) {
        return legacyManagedCopper(kind, spec)
                ? new AnchorStateSpec("WAXED_COPPER_BULB", spec.blockDataProperties(), spec.bannerPatterns(), spec.signLines())
                : spec;
    }
    static boolean matchesAnchorSpec(AnchorKind kind, AnchorStateSpec spec, BlockSnapshot actual) {
        if (spec == null || actual == null || actual.isUnsupportedTile()) return false;
        if (!spec.matchesActual(actual.material(), actual.blockDataString())) {
            // Existing legacy managed copper lights can naturally oxidize. Preserve the
            // region definition fingerprint; this compatibility applies ONLY to state
            // specs for managed LIGHT anchors, not baseline/expected-before matching.
            if (!legacyManagedCopper(kind, spec) || actual.material() == null
                    || !LEGACY_COPPER_LIGHTS.contains(actual.material().toUpperCase(Locale.ROOT))
                    || !new BlockStateMatcher(actual.material(), spec.blockDataProperties())
                            .matchesExact(actual.material(), actual.blockDataString())) return false;
        }
        if (RegionPlan.isAirMaterial(spec.material())) {
            return actual.tileKind() == TileKind.NONE;
        }
        if (kind == AnchorKind.BANNER) {
            return actual.tileKind() == TileKind.BANNER
                    && actual.bannerPatterns().equals(spec.bannerPatterns());
        }
        if (kind == AnchorKind.SIGN) {
            return actual.tileKind() == TileKind.SIGN
                    && actual.signState() != null
                    && actual.signState().waxed()
                    && !actual.signState().frontGlowing()
                    && !actual.signState().backGlowing()
                    && actual.signState().frontLines().equals(SignStateSnapshot.pad4(spec.signLines()))
                    && actual.signState().backLines().equals(List.of("", "", "", ""));
        }
        return actual.tileKind() == TileKind.NONE;
    }

    ApplyResult applyState(RegionDef region, RegionState targetState) throws IOException {
        return applyState(region, null, targetState, false);
    }

    /**
     * Applies all registered anchors configured for targetState:
     * - Loads & validates existing snapshot schema/region_id/anchor-coord bindings first (fail-closed).
     * - Pre-verifies EVERY anchor using exact pre-state rules before writing a single block.
     * - Unloaded CRITICAL chunk -> DEFERRED_UNLOADED (zero writes, no force-load).
     * - Hard CRITICAL conflict -> FAILED_CRITICAL_CONFLICT (zero writes).
     * - Persists full original BlockSnapshot (incl. Banner/Sign state) atomically BEFORE mutating.
     * - Writes CRITICAL anchors with full readback verification; any failure rolls back all written
     *   critical anchors AND verifies readback of EVERY rollback (returning FAILED_WRITE_ROLLBACK_INCOMPLETE
     *   if rollback itself fails or mismatches!).
     * - Writes DECORATIVE anchors best-effort with readback verification & graceful degradation.
     */
    ApplyResult applyState(RegionDef region, RegionState fromState, RegionState targetState, boolean isReapply) throws IOException {
        String w = region.bounds().world();
        List<ManagedAnchor> applicable = region.managedAnchors().stream()
                .filter(a -> a.kind() != AnchorKind.MARKER_ONLY && a.states().containsKey(targetState))
                .toList();
        if (applicable.isEmpty()) {
            return new ApplyResult(ApplyOutcome.SUCCESS, true, Map.of(), List.of(), "no block anchors for state " + targetState);
        }

        // Validate existing snapshot binding BEFORE touching world
        Map<String, StoredAnchorBaseline> baselines;
        try {
            baselines = new LinkedHashMap<>(loadSnapshot(region));
        } catch (IOException ex) {
            AnchorCheckResult fail = new AnchorCheckResult("snapshot", AnchorSeverity.CRITICAL, region.bounds().center(),
                    AuditCode.SNAPSHOT_INVALID, ex.getMessage());
            return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(), List.of(fail),
                    "snapshot validation failed: " + ex.getMessage());
        }

        List<AnchorCheckResult> checks = new ArrayList<>();
        Map<String, AnchorCheckResult> byAnchor = new LinkedHashMap<>();
        for (ManagedAnchor a : applicable) {
            AnchorCheckResult cr = checkAnchor(w, a, fromState, targetState, baselines.containsKey(a.id()), isReapply);
            checks.add(cr);
            byAnchor.put(a.id(), cr);
        }

        List<AnchorCheckResult> criticalHardFails = checks.stream()
                .filter(c -> c.severity() == AnchorSeverity.CRITICAL && c.code() != AuditCode.OK && c.code() != AuditCode.CHUNK_UNLOADED)
                .toList();
        if (!criticalHardFails.isEmpty()) {
            return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(), criticalHardFails,
                    "critical anchor conflict: " + criticalHardFails.getFirst().anchorId() + " (" + criticalHardFails.getFirst().code() + ")");
        }

        List<AnchorCheckResult> criticalUnloaded = checks.stream()
                .filter(c -> c.severity() == AnchorSeverity.CRITICAL && c.code() == AuditCode.CHUNK_UNLOADED)
                .toList();
        if (!criticalUnloaded.isEmpty()) {
            return new ApplyResult(ApplyOutcome.DEFERRED_UNLOADED, false, Map.of(), criticalUnloaded,
                    "critical anchor chunk unloaded: " + criticalUnloaded.getFirst().anchorId());
        }

        // Record first-touch full snapshots for CRITICAL anchors BEFORE mutating them
        boolean critSnapChanged = false;
        for (ManagedAnchor a : applicable) {
            if (a.severity() != AnchorSeverity.CRITICAL || !byAnchor.get(a.id()).ok()) continue;
            if (!baselines.containsKey(a.id())) {
                BlockSnapshot bs = world.readBlock(w, a.pos().x(), a.pos().y(), a.pos().z());
                if (bs == null || bs.isUnsupportedTile()) {
                    AnchorCheckResult fail = new AnchorCheckResult(a.id(), a.severity(), a.pos(),
                            AuditCode.CONTAINER_OR_TILE_CONFLICT, "cannot snapshot unsupported tile");
                    return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(), List.of(fail),
                            "unsupported tile before snapshot on " + a.id());
                }
                baselines.put(a.id(), new StoredAnchorBaseline(
                        a.id(), w, a.pos().x(), a.pos().y(), a.pos().z(), bs, Instant.now().toString()));
                critSnapChanged = true;
            }
        }
        if (critSnapChanged) {
            saveSnapshot(region, baselines);
        }

        // Phase 1: Apply CRITICAL anchors first with full readback verification & verified rollback on error
        List<ManagedAnchor> criticalWritten = new ArrayList<>();
        Map<String, BlockSnapshot> preWriteForRollback = new LinkedHashMap<>();
        for (ManagedAnchor a : applicable) {
            if (a.severity() != AnchorSeverity.CRITICAL) continue;
            AnchorStateSpec targetSpec = physicalManagedTarget(a.kind(), a.states().get(targetState));
            BlockPos pos = a.pos();
            BlockSnapshot before = world.readBlock(w, pos.x(), pos.y(), pos.z());
            preWriteForRollback.put(a.id(), before);

            boolean wrote = false;
            try {
                wrote = world.writeAnchor(w, pos.x(), pos.y(), pos.z(), a.kind(), targetSpec);
            } catch (RuntimeException ex) {
                wrote = false;
            }
            BlockSnapshot after = wrote ? world.readBlock(w, pos.x(), pos.y(), pos.z()) : null;
            boolean verified = wrote && matchesAnchorSpec(a.kind(), targetSpec, after);
            if (!verified) {
                criticalWritten.add(a);
                Collections.reverse(criticalWritten);
                List<AnchorCheckResult> failures = new ArrayList<>();
                AuditCode code = wrote ? AuditCode.READBACK_MISMATCH : AuditCode.WRITE_FAILED;
                failures.add(new AnchorCheckResult(a.id(), a.severity(), pos, code,
                        "critical anchor write/readback verification failed"));

                boolean allRolledBackVerified = true;
                for (ManagedAnchor written : criticalWritten) {
                    BlockSnapshot prev = preWriteForRollback.get(written.id());
                    if (prev == null) {
                        allRolledBackVerified = false;
                        continue;
                    }
                    boolean rbOk = false;
                    try {
                        rbOk = world.restoreBlockSnapshot(w, written.pos().x(), written.pos().y(), written.pos().z(), prev);
                    } catch (RuntimeException ex) {
                        rbOk = false;
                    }
                    BlockSnapshot rbAfter = rbOk ? world.readBlock(w, written.pos().x(), written.pos().y(), written.pos().z()) : null;
                    if (!rbOk || rbAfter == null || !rbAfter.matchesExactly(prev)) {
                        allRolledBackVerified = false;
                        failures.add(new AnchorCheckResult(written.id(), written.severity(), written.pos(),
                                rbOk ? AuditCode.READBACK_MISMATCH : AuditCode.WRITE_FAILED,
                                "mid-apply rollback verification failed on " + written.id()));
                    }
                }
                ApplyOutcome failOutcome = allRolledBackVerified
                        ? ApplyOutcome.FAILED_WRITE_ROLLED_BACK
                        : ApplyOutcome.FAILED_WRITE_ROLLBACK_INCOMPLETE;
                return new ApplyResult(failOutcome, false, Map.of(), List.copyOf(failures),
                        (allRolledBackVerified ? "critical anchor failure rolled back: " : "critical anchor failure with INCOMPLETE rollback: ")
                                + a.id() + " (" + code + ")");
            }
            criticalWritten.add(a);
        }

        // Phase 2: Snapshot & apply DECORATIVE anchors conservatively (degrade gracefully on conflict/failure)
        boolean decoSnapChanged = false;
        for (ManagedAnchor a : applicable) {
            if (a.severity() != AnchorSeverity.DECORATIVE || !byAnchor.get(a.id()).ok()) continue;
            if (!baselines.containsKey(a.id())) {
                BlockSnapshot bs = world.readBlock(w, a.pos().x(), a.pos().y(), a.pos().z());
                if (bs != null && !bs.isUnsupportedTile()) {
                    baselines.put(a.id(), new StoredAnchorBaseline(
                            a.id(), w, a.pos().x(), a.pos().y(), a.pos().z(), bs, Instant.now().toString()));
                    decoSnapChanged = true;
                }
            }
        }
        if (decoSnapChanged) {
            saveSnapshot(region, baselines);
        }

        Map<String, String> degraded = new LinkedHashMap<>();
        for (ManagedAnchor a : applicable) {
            if (a.severity() != AnchorSeverity.DECORATIVE) continue;
            AnchorCheckResult check = byAnchor.get(a.id());
            if (!check.ok()) {
                degraded.put(a.id(), check.code().name() + ": " + check.detail());
                continue;
            }
            AnchorStateSpec targetSpec = physicalManagedTarget(a.kind(), a.states().get(targetState));
            BlockPos pos = a.pos();
            BlockSnapshot before = world.readBlock(w, pos.x(), pos.y(), pos.z());
            try {
                boolean wrote = world.writeAnchor(w, pos.x(), pos.y(), pos.z(), a.kind(), targetSpec);
                BlockSnapshot after = wrote ? world.readBlock(w, pos.x(), pos.y(), pos.z()) : null;
                if (!wrote || !matchesAnchorSpec(a.kind(), targetSpec, after)) {
                    if (before != null && !before.isUnsupportedTile()) {
                        try { world.restoreBlockSnapshot(w, pos.x(), pos.y(), pos.z(), before); } catch (RuntimeException ignored) {}
                    }
                    degraded.put(a.id(), (wrote ? AuditCode.READBACK_MISMATCH : AuditCode.WRITE_FAILED).name());
                }
            } catch (RuntimeException ex) {
                degraded.put(a.id(), "WRITE_EXCEPTION:" + ex.getClass().getSimpleName());
            }
        }

        return new ApplyResult(ApplyOutcome.SUCCESS, true, Collections.unmodifiableMap(degraded), List.of(),
                degraded.isEmpty() ? "all anchors verified" : "critical verified; decorative degraded=" + degraded.size());
    }

    /** Verifies whether all CRITICAL anchors of a region currently match expectedState with full readback check. */
    boolean verifyCriticalState(RegionDef region, RegionState expectedState) {
        String w = region.bounds().world();
        for (ManagedAnchor a : region.managedAnchors()) {
            if (a.severity() != AnchorSeverity.CRITICAL || a.kind() == AnchorKind.MARKER_ONLY) continue;
            AnchorStateSpec spec = a.states().get(expectedState);
            if (spec == null) continue;
            BlockPos pos = a.pos();
            if (!world.isChunkLoaded(w, pos.chunkX(), pos.chunkZ())) return false;
            if (claims.checkLocation(w, pos.x(), pos.z()) != ClaimStatus.ALLOWED) return false;
            if (tech.checkBlock(w, pos.x(), pos.y(), pos.z()) != TechStatus.CLEAR) return false;
            BlockSnapshot snap = world.readBlock(w, pos.x(), pos.y(), pos.z());
            if (!matchesAnchorSpec(a.kind(), spec, snap)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Live verification of all required Slimefun `sfplace` machines before entering RESTORED
     * (or during audit / recover new / consistency checks). Never force-loads chunks.
     */
    MachineAuditReport verifyRequiredMachines(RegionDef region, RegionLedger ledger) {
        String w = region.bounds().world();
        List<MachineFailure> failures = new ArrayList<>();
        boolean anyUnloaded = false;
        boolean anyApiUnavailable = false;

        for (RegionGoal g : region.allGoals()) {
            if (!"sfplace".equals(g.kind())) continue;
            List<String> activeCoords = ledger.activeMachineCoords(region.id(), g.key());
            List<String> allowedIds = g.allowedMachineIds();
            int verifiedCount = 0;

            for (String coordKey : activeCoords) {
                BlockPos pos = parseCoordKey(coordKey);
                if (pos == null) {
                    failures.add(new MachineFailure(g.key(), coordKey, MachineVerifyStatus.MISSING_OR_WRONG_ID, "malformed tracked coord"));
                    continue;
                }
                if (g.hasInstallSlots() && !g.matchesInstallSlot(pos.x(), pos.y(), pos.z())) {
                    failures.add(new MachineFailure(g.key(), coordKey, MachineVerifyStatus.MISSING_OR_WRONG_ID, "tracked machine outside designated install_slots"));
                    continue;
                }
                if (!world.isChunkLoaded(w, pos.chunkX(), pos.chunkZ())) {
                    anyUnloaded = true;
                    continue;
                }
                MachineVerifyResult res = tech.verifyMachineAt(w, pos.x(), pos.y(), pos.z(), allowedIds);
                switch (res.status()) {
                    case VALID -> verifiedCount++;
                    case CHUNK_UNLOADED -> anyUnloaded = true;
                    case API_UNAVAILABLE -> {
                        anyApiUnavailable = true;
                        failures.add(new MachineFailure(g.key(), coordKey, res.status(), res.detail()));
                    }
                    case MISSING_OR_WRONG_ID, DISABLED_ITEM ->
                            failures.add(new MachineFailure(g.key(), coordKey, res.status(), res.detail()));
                }
            }

            if (anyApiUnavailable) {
                return new MachineAuditReport(region.id(), MachineAuditOutcome.API_UNAVAILABLE, List.copyOf(failures),
                        "Slimefun verification API unavailable (fail-closed)");
            }
            if (!failures.isEmpty()) {
                return new MachineAuditReport(region.id(), MachineAuditOutcome.MACHINES_MISSING, List.copyOf(failures),
                        "required machine missing/invalid for " + g.key());
            }
            if (anyUnloaded) {
                return new MachineAuditReport(region.id(), MachineAuditOutcome.DEFERRED_UNLOADED, List.of(),
                        "sfplace machine chunk unloaded for " + g.key() + " (deferred, no force-load)");
            }
            if (verifiedCount < g.target()) {
                failures.add(new MachineFailure(g.key(), "", MachineVerifyStatus.MISSING_OR_WRONG_ID,
                        "only " + verifiedCount + "/" + g.target() + " live verified machines present"));
                return new MachineAuditReport(region.id(), MachineAuditOutcome.MACHINES_MISSING, List.copyOf(failures),
                        "insufficient live machines for " + g.key() + " (" + verifiedCount + "/" + g.target() + ")");
            }
        }
        return new MachineAuditReport(region.id(), MachineAuditOutcome.ALL_VERIFIED, List.of(), "all required machines verified");
    }

    /**
     * Restart / chunk-load world-vs-ledger consistency check.
     * Detects BOTH:
     * 1. World write succeeded while ledger commit failed (APPLYING with target already in world,
     *    or snapshot present with world ahead of ledger).
     * 2. Ledger commit succeeded while world save was not persisted (LEDGER_AHEAD_OF_WORLD:
     *    ledger at committed state while world still matches baseline/expected_before).
     * Never force-loads unloaded chunks (returns DEFERRED_UNLOADED until chunks load).
     */
    ConsistencyReport checkConsistency(
            RegionDef region,
            RegionState ledgerState,
            String transition,
            Optional<RegionState> transitionTarget,
            RegionLedger ledger) {
        String w = region.bounds().world();
        Map<String, StoredAnchorBaseline> baselines;
        try {
            baselines = loadSnapshot(region);
        } catch (IOException ex) {
            return new ConsistencyReport(region.id(), ConsistencyStatus.WORLD_DRIFT_CONFLICT,
                    List.of(new AnchorCheckResult("snapshot", AnchorSeverity.CRITICAL, region.bounds().center(),
                            AuditCode.SNAPSHOT_INVALID, ex.getMessage())),
                    "corrupt or mismatched snapshot: " + ex.getMessage());
        }

        List<ManagedAnchor> criticalAnchors = region.managedAnchors().stream()
                .filter(a -> a.severity() == AnchorSeverity.CRITICAL && a.kind() != AnchorKind.MARKER_ONLY)
                .toList();

        // Check chunk residency for all critical anchors (never force-load)
        for (ManagedAnchor a : criticalAnchors) {
            if (!world.isChunkLoaded(w, a.pos().chunkX(), a.pos().chunkZ())) {
                return new ConsistencyReport(region.id(), ConsistencyStatus.DEFERRED_UNLOADED, List.of(),
                        "critical anchor chunk unloaded (" + a.id() + "); consistency check deferred until chunk loads");
            }
        }

        // Case 1: Ledger crashed in APPLYING -> inspect whether world already matches target or still matches old state
        if ("APPLYING".equals(transition) && transitionTarget != null && transitionTarget.isPresent()) {
            RegionState target = transitionTarget.get();
            List<ManagedAnchor> targetCrit = criticalAnchors.stream()
                    .filter(a -> a.states().containsKey(target)).toList();
            if (targetCrit.isEmpty()) {
                return new ConsistencyReport(region.id(), ConsistencyStatus.INTERRUPTED_APPLYING_OLD_WORLD, List.of(),
                        "interrupted APPLYING->" + target + " with no critical block anchors");
            }
            boolean allMatchTarget = true;
            boolean allMatchOld = true;
            List<AnchorCheckResult> issues = new ArrayList<>();
            for (ManagedAnchor a : targetCrit) {
                BlockSnapshot cur = world.readBlock(w, a.pos().x(), a.pos().y(), a.pos().z());
                boolean isTarget = matchesAnchorSpec(a.kind(), a.states().get(target), cur);
                boolean isOld = matchesOldOrBaseline(a, ledgerState, baselines.get(a.id()), cur);
                if (!isTarget) allMatchTarget = false;
                if (!isOld) allMatchOld = false;
                issues.add(new AnchorCheckResult(a.id(), a.severity(), a.pos(), AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                        "actual=" + (cur == null ? "null" : cur.material() + "[" + cur.blockDataString() + "]")
                                + " matchesTarget=" + isTarget + " matchesOld=" + isOld));
            }
            if (allMatchTarget && !allMatchOld) {
                return new ConsistencyReport(region.id(), ConsistencyStatus.WORLD_AHEAD_OF_LEDGER_APPLYING,
                        List.copyOf(issues),
                        "world critical blocks already match target " + target + " while ledger stopped in APPLYING (world wrote, ledger commit failed)");
            }
            if (allMatchOld) {
                return new ConsistencyReport(region.id(), ConsistencyStatus.INTERRUPTED_APPLYING_OLD_WORLD,
                        List.copyOf(issues),
                        "world critical blocks still match pre-transition state " + ledgerState + " (safe to recover old)");
            }
            return new ConsistencyReport(region.id(), ConsistencyStatus.INTERRUPTED_APPLYING_MIXED,
                    List.copyOf(issues),
                    "world critical blocks are partially written or conflicted after interrupted APPLYING->" + target);
        }

        // Case 2: Truly unstarted UNDISCOVERED region (no snapshot, no transition, no progress)
        // Verify exact expected_before baseline without pre-writing or falsely reporting LEDGER_AHEAD_OF_WORLD!
        boolean unstartedNoSnapshot = ledgerState == RegionState.UNDISCOVERED
                && "NONE".equals(transition)
                && baselines.isEmpty()
                && (ledger == null || !ledger.hasAnyLifecycleProgress(region.id()));
        if (unstartedNoSnapshot) {
            List<AnchorCheckResult> initIssues = new ArrayList<>();
            for (ManagedAnchor a : criticalAnchors) {
                BlockSnapshot cur = world.readBlock(w, a.pos().x(), a.pos().y(), a.pos().z());
                if (cur == null || cur.isUnsupportedTile()) {
                    initIssues.add(new AnchorCheckResult(a.id(), a.severity(), a.pos(),
                            AuditCode.CONTAINER_OR_TILE_CONFLICT,
                            "initial UNDISCOVERED anchor holds unsupported tile or unreadable block"));
                    continue;
                }
                boolean matchesInitial = a.expectedBefore().stream()
                        .anyMatch(m -> m.matchesExact(cur.material(), cur.blockDataString()) && tileKindCompatibleWithMaterial(cur));
                if (!matchesInitial) {
                    initIssues.add(new AnchorCheckResult(a.id(), a.severity(), a.pos(),
                            AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                            "initial UNDISCOVERED anchor '" + a.id() + "' does not match expected_before (actual="
                                    + cur.material() + "[" + cur.blockDataString() + "] tile=" + cur.tileKind() + ")"));
                }
            }
            if (!initIssues.isEmpty()) {
                return new ConsistencyReport(region.id(), ConsistencyStatus.WORLD_DRIFT_CONFLICT,
                        List.copyOf(initIssues),
                        "initial UNDISCOVERED anchor(s) do not match expected_before baseline (no ledger transition committed)");
            }
            return new ConsistencyReport(region.id(), ConsistencyStatus.CONSISTENT, List.of(),
                    "unstarted UNDISCOVERED baseline verified read-only (zero world writes)");
        }

        // Case 2b: UNDISCOVERED with recorded lifecycle progress/timestamps yet missing snapshot -> fail-closed
        if (ledgerState == RegionState.UNDISCOVERED && baselines.isEmpty()
                && ledger != null && ledger.hasAnyLifecycleProgress(region.id())) {
            return new ConsistencyReport(region.id(), ConsistencyStatus.WORLD_DRIFT_CONFLICT,
                    List.of(new AnchorCheckResult("snapshot", AnchorSeverity.CRITICAL, region.bounds().center(),
                            AuditCode.SNAPSHOT_INVALID,
                            "region has lifecycle progress while UNDISCOVERED with no baseline snapshot")),
                    "non-unstarted UNDISCOVERED ledger missing baseline snapshot (fail-closed)");
        }

        // Case 2c: Ledger at committed state (transition != APPLYING) -> check critical anchors match ledgerState!
        List<ManagedAnchor> stateCrit = criticalAnchors.stream()
                .filter(a -> a.states().containsKey(ledgerState)).toList();
        List<AnchorCheckResult> mismatches = new ArrayList<>();
        boolean allMismatchesAreOldOrBaseline = true;
        for (ManagedAnchor a : stateCrit) {
            BlockSnapshot cur = world.readBlock(w, a.pos().x(), a.pos().y(), a.pos().z());
            if (!matchesAnchorSpec(a.kind(), a.states().get(ledgerState), cur)) {
                boolean isOldOrBase = matchesPriorOrBaseline(a, ledgerState, baselines.get(a.id()), cur);
                if (!isOldOrBase) allMismatchesAreOldOrBaseline = false;
                mismatches.add(new AnchorCheckResult(a.id(), a.severity(), a.pos(), AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                        "expected state " + ledgerState + " (" + a.states().get(ledgerState).toBlockDataString()
                                + "), actual=" + (cur == null ? "null" : cur.material() + "[" + cur.blockDataString() + "]")));
            }
        }
        if (!mismatches.isEmpty()) {
            if (allMismatchesAreOldOrBaseline) {
                return new ConsistencyReport(region.id(), ConsistencyStatus.LEDGER_AHEAD_OF_WORLD,
                        List.copyOf(mismatches),
                        "ledger committed " + ledgerState + " but world blocks still hold pre-transition state (world save not persisted)");
            }
            return new ConsistencyReport(region.id(), ConsistencyStatus.WORLD_DRIFT_CONFLICT,
                    List.copyOf(mismatches),
                    "world critical blocks drifted from committed ledger state " + ledgerState);
        }

        // Case 3: Snapshot exists while ledger is at an earlier state (e.g. UNDISCOVERED/REPAIRING) yet world already matches a HIGHER state!
        if (!baselines.isEmpty() && ledgerState != RegionState.RESTORED) {
            for (ManagedAnchor a : criticalAnchors) {
                StoredAnchorBaseline base = baselines.get(a.id());
                if (base == null) continue;
                BlockSnapshot cur = world.readBlock(w, a.pos().x(), a.pos().y(), a.pos().z());
                for (RegionState higher : RegionState.values()) {
                    if (higher.order() <= ledgerState.order()) continue;
                    AnchorStateSpec higherSpec = a.states().get(higher);
                    if (higherSpec != null && matchesAnchorSpec(a.kind(), higherSpec, cur)
                            && !matchesOldOrBaseline(a, ledgerState, base, cur)) {
                        return new ConsistencyReport(region.id(), ConsistencyStatus.WORLD_AHEAD_OF_LEDGER_SNAPSHOT,
                                List.of(new AnchorCheckResult(a.id(), a.severity(), a.pos(), AuditCode.UNEXPECTED_BLOCK_OR_DATA,
                                        "world matches higher state " + higher + " while ledger is " + ledgerState)),
                                "world block " + a.id() + " already matches " + higher + " while ledger is " + ledgerState);
                    }
                }
            }
        }

        // Case 4: Ledger is RESTORED -> verify tracked sfplace machines still exist in world (catches world save loss of newly placed machine!)
        if (ledgerState == RegionState.RESTORED && ledger != null) {
            MachineAuditReport mr = verifyRequiredMachines(region, ledger);
            if (mr.outcome() == MachineAuditOutcome.DEFERRED_UNLOADED) {
                return new ConsistencyReport(region.id(), ConsistencyStatus.DEFERRED_UNLOADED, List.of(), mr.message());
            }
            if (mr.outcome() == MachineAuditOutcome.MACHINES_MISSING) {
                List<AnchorCheckResult> mf = mr.failures().stream()
                        .map(f -> new AnchorCheckResult("sfplace:" + f.goalKey(), AnchorSeverity.CRITICAL,
                                Optional.ofNullable(parseCoordKey(f.coordKey())).orElse(region.bounds().center()),
                                AuditCode.UNEXPECTED_BLOCK_OR_DATA, f.detail()))
                        .toList();
                return new ConsistencyReport(region.id(), ConsistencyStatus.LEDGER_AHEAD_OF_WORLD, mf,
                        "ledger is RESTORED but required sfplace machine(s) missing in world: " + mr.message());
            }
            if (mr.outcome() == MachineAuditOutcome.API_UNAVAILABLE) {
                return new ConsistencyReport(region.id(), ConsistencyStatus.WORLD_DRIFT_CONFLICT, List.of(), mr.message());
            }
        }

        return new ConsistencyReport(region.id(), ConsistencyStatus.CONSISTENT, List.of(), "world and ledger consistent");
    }

    private static boolean matchesOldOrBaseline(ManagedAnchor a, RegionState oldState, StoredAnchorBaseline base, BlockSnapshot cur) {
        if (cur == null || cur.isUnsupportedTile()) return false;
        if (base != null && cur.matchesExactly(base.snapshot())) return true;
        if (oldState != null && a.states().containsKey(oldState) && matchesAnchorSpec(a.kind(), a.states().get(oldState), cur)) {
            return true;
        }
        for (BlockStateMatcher m : a.expectedBefore()) {
            if (m.matchesExact(cur.material(), cur.blockDataString())) return true;
        }
        return false;
    }

    private static boolean matchesPriorOrBaseline(ManagedAnchor a, RegionState committedState, StoredAnchorBaseline base, BlockSnapshot cur) {
        if (cur == null || cur.isUnsupportedTile()) return false;
        if (base != null && cur.matchesExactly(base.snapshot())) return true;
        for (RegionState prior : RegionState.values()) {
            if (prior.order() >= committedState.order()) continue;
            AnchorStateSpec priorSpec = a.states().get(prior);
            if (priorSpec != null && matchesAnchorSpec(a.kind(), priorSpec, cur)) return true;
        }
        for (BlockStateMatcher m : a.expectedBefore()) {
            if (m.matchesExact(cur.material(), cur.blockDataString())) return true;
        }
        return false;
    }

    /**
     * Strict P1-B rollback to a specific targetState:
     * 1. Validates RegionLedger FIRST (open, healthy, schema=1, disk==memory, legal state/transition)
     *    before reading snapshots or touching ANY world block.
     * 2. Validates snapshot schema, region_id, world, anchor coordinates, and completeness.
     * 3. Pre-checks EVERY planned anchor's chunk, claim, tech, tile type, and EXACT current world state
     *    (material + normalized BlockData + Banner patterns + Sign front/back/color/glow/waxed) against
     *    expected currentState (refusing to overwrite player modifications or unverified blocks!).
     * 4. Restores each anchor precisely to targetState (highest configured spec <= targetState, or baseline
     *    snapshot if none), skipping anchors already identical to targetState.
     * 5. Readback-verifies EVERY planned anchor; partial failure NEVER reports SUCCESS.
     */
    ApplyResult rollbackToState(RegionDef region, RegionLedger ledger, RegionState targetState) throws IOException {
        return executeStrictRollback(region, ledger, targetState, false, null);
    }

    ApplyResult rollbackToState(RegionDef region, RegionLedger ledger, RegionState targetState, List<String> trace) throws IOException {
        return executeStrictRollback(region, ledger, targetState, false, trace);
    }

    /**
     * Strict P1-B rollback for console `recover <id> old` (restores back to ledger's currentState,
     * allowing anchors to match either currentState or transitionTarget when recovering interrupted APPLYING).
     */
    ApplyResult rollbackForRecoverOld(RegionDef region, RegionLedger ledger) throws IOException {
        RegionState current = ledger != null && !ledger.storageFault() && region != null
                ? ledger.state(region.id()) : null;
        return executeStrictRollback(region, ledger, current, true, null);
    }

    ApplyResult rollbackForRecoverOld(RegionDef region, RegionLedger ledger, List<String> trace) throws IOException {
        RegionState current = ledger != null && !ledger.storageFault() && region != null
                ? ledger.state(region.id()) : null;
        return executeStrictRollback(region, ledger, current, true, trace);
    }

    private ApplyResult executeStrictRollback(
            RegionDef region,
            RegionLedger ledger,
            RegionState targetState,
            boolean forRecoverOld,
            List<String> trace) throws IOException {
        // STEP 1: Validate LEDGER strictly FIRST (before loading snapshot or reading/writing any world block!)
        if (ledger == null) {
            if (trace != null) trace.add("LEDGER_FAILED:null");
            return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(),
                    List.of(new AnchorCheckResult("ledger", AnchorSeverity.CRITICAL, region.bounds().center(),
                            AuditCode.LEDGER_INVALID, "region ledger unavailable (fail-closed)")),
                    "rollback refused: region ledger unavailable (zero world writes)");
        }
        var preflight = ledger.validateRollbackPreflight(region.id(), targetState, forRecoverOld);
        if (!preflight.ok()) {
            if (trace != null) trace.add("LEDGER_FAILED:" + preflight.reason());
            return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(),
                    List.of(new AnchorCheckResult("ledger", AnchorSeverity.CRITICAL, region.bounds().center(),
                            AuditCode.LEDGER_INVALID, preflight.reason())),
                    "rollback refused by ledger preflight: " + preflight.reason() + " (zero world writes)");
        }
        if (trace != null) trace.add("LEDGER_VALIDATED");

        RegionState currentState = preflight.currentState();
        Optional<RegionState> applyingTarget = forRecoverOld ? preflight.transitionTarget() : Optional.empty();
        RegionState maxAffectedState = applyingTarget.orElse(currentState);

        // STEP 2: Load & validate snapshot binding + completeness
        Map<String, StoredAnchorBaseline> baselines;
        try {
            baselines = loadSnapshot(region);
        } catch (IOException ex) {
            if (trace != null) trace.add("SNAPSHOT_FAILED:" + ex.getMessage());
            return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(),
                    List.of(new AnchorCheckResult("snapshot", AnchorSeverity.CRITICAL, region.bounds().center(),
                            AuditCode.SNAPSHOT_INVALID, ex.getMessage())),
                    "snapshot validation failed during rollback: " + ex.getMessage() + " (zero world writes)");
        }

        // Case B1 (Blocker B): Truly unstarted UNDISCOVERED region with NO snapshot file on disk.
        // Verify ALL critical anchors read-only against exact expected_before (no force-load, zero writes!).
        // If already started (state >= INVESTIGATING, transition != NONE, any progress, or partial/corrupt snapshot),
        // fall through to strict SNAPSHOT_INVALID refusal!
        if (baselines.isEmpty() && preflight.unstartedCleanInitial() && targetState == RegionState.UNDISCOVERED) {
            if (trace != null) trace.add("SNAPSHOT_ABSENT_UNSTARTED_OK");
            String w = region.bounds().world();
            List<ManagedAnchor> critAnchors = region.managedAnchors().stream()
                    .filter(a -> a.severity() == AnchorSeverity.CRITICAL && a.kind() != AnchorKind.MARKER_ONLY)
                    .toList();
            List<AnchorCheckResult> initFails = new ArrayList<>();
            for (ManagedAnchor a : critAnchors) {
                BlockPos pos = a.pos();
                if (!world.isChunkLoaded(w, pos.chunkX(), pos.chunkZ())) {
                    initFails.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                            AuditCode.CHUNK_UNLOADED, "chunk (" + pos.chunkX() + "," + pos.chunkZ() + ") unloaded during unstarted recover pre-check"));
                    continue;
                }
                ClaimStatus cs = claims.checkLocation(w, pos.x(), pos.z());
                if (cs == ClaimStatus.API_UNAVAILABLE) {
                    initFails.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                            AuditCode.CLAIM_API_UNAVAILABLE, "LandClaim API unavailable during unstarted recover pre-check"));
                    continue;
                }
                if (cs == ClaimStatus.PLAYER_CLAIMED) {
                    initFails.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                            AuditCode.PLAYER_CLAIM_CONFLICT, "player claim conflict during unstarted recover pre-check"));
                    continue;
                }
                TechStatus ts = tech.checkBlock(w, pos.x(), pos.y(), pos.z());
                if (ts == TechStatus.API_UNAVAILABLE) {
                    initFails.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                            AuditCode.TECH_API_UNAVAILABLE, "Slimefun API unavailable during unstarted recover pre-check"));
                    continue;
                }
                if (ts == TechStatus.OCCUPIED_TECH_MACHINE) {
                    initFails.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                            AuditCode.TECH_MACHINE_CONFLICT, "tech machine present during unstarted recover pre-check"));
                    continue;
                }
                BlockSnapshot cur = world.readBlock(w, pos.x(), pos.y(), pos.z());
                if (cur == null || cur.isUnsupportedTile()) {
                    initFails.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                            AuditCode.CONTAINER_OR_TILE_CONFLICT, "container/unsupported tile conflict during unstarted recover pre-check"));
                    continue;
                }
                boolean matchesInitial = a.expectedBefore().stream()
                        .anyMatch(m -> m.matchesExact(cur.material(), cur.blockDataString()) && tileKindCompatibleWithMaterial(cur));
                if (!matchesInitial) {
                    initFails.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                            AuditCode.PLAYER_MODIFIED_CONFLICT,
                            "unstarted anchor '" + a.id() + "' modified or drifted from expected_before (actual="
                                    + cur.material() + "[" + cur.blockDataString() + "] tile=" + cur.tileKind() + ")"));
                }
            }
            if (!initFails.isEmpty()) {
                if (trace != null) trace.add("WORLD_PRECHECK_FAILED");
                boolean allUnloaded = initFails.stream().allMatch(f -> f.code() == AuditCode.CHUNK_UNLOADED);
                return new ApplyResult(allUnloaded ? ApplyOutcome.DEFERRED_UNLOADED : ApplyOutcome.FAILED_CRITICAL_CONFLICT,
                        false, Map.of(), List.copyOf(initFails),
                        "unstarted no-op recover/rollback refused (" + initFails.size() + " issue(s); zero world writes): "
                                + initFails.getFirst().anchorId() + " " + initFails.getFirst().code());
            }
            if (trace != null) trace.add("WORLD_PRECHECKED_NOOP_UNSTARTED");
            return new ApplyResult(ApplyOutcome.SUCCESS, true, Map.of(), List.of(),
                    "no-op recover/rollback on unstarted UNDISCOVERED region (no snapshot; verified "
                            + critAnchors.size() + " critical anchor(s) at exact expected_before; zero world writes; actual baseline preserved)");
        }

        // If lifecycle progress exists (or non-NONE transition) with no baseline snapshot, NEVER treat absent states.UNDISCOVERED as a safe NO-OP!
        if (baselines.isEmpty() && !preflight.unstartedCleanInitial()
                && region.managedAnchors().stream().anyMatch(a -> a.kind() != AnchorKind.MARKER_ONLY && a.severity() == AnchorSeverity.CRITICAL)) {
            if (trace != null) trace.add("SNAPSHOT_INCOMPLETE");
            return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(),
                    List.of(new AnchorCheckResult("snapshot", AnchorSeverity.CRITICAL, region.bounds().center(),
                            AuditCode.SNAPSHOT_INVALID,
                            "missing baseline snapshot for non-unstarted region (lifecycle progress or transition recorded; fail-closed)")),
                    "rollback refused: missing baseline snapshot for started/dirty region (zero world writes)");
        }

        List<ManagedAnchor> plannedAnchors = new ArrayList<>();
        List<AnchorCheckResult> snapshotFailures = new ArrayList<>();
        for (ManagedAnchor a : region.managedAnchors()) {
            if (a.kind() == AnchorKind.MARKER_ONLY) continue;
            boolean affected = hasStateAtOrBefore(a, maxAffectedState);
            if (!affected) continue;
            if (baselines.containsKey(a.id())) {
                plannedAnchors.add(a);
                continue;
            }
            if (a.severity() == AnchorSeverity.CRITICAL) {
                snapshotFailures.add(new AnchorCheckResult(a.id(), AnchorSeverity.CRITICAL, a.pos(),
                        AuditCode.SNAPSHOT_INVALID,
                        "missing baseline snapshot for critical anchor '" + a.id() + "' (fail-closed)"));
            } else {
                // Decorative anchor absent from snapshot: allowed only if recorded degraded or recover-old before deco write
                if (!forRecoverOld && !preflight.degradedAnchors().containsKey(a.id())) {
                    snapshotFailures.add(new AnchorCheckResult(a.id(), AnchorSeverity.DECORATIVE, a.pos(),
                            AuditCode.SNAPSHOT_INVALID,
                            "missing baseline snapshot for non-degraded decorative anchor '" + a.id() + "'"));
                }
            }
        }
        if (!snapshotFailures.isEmpty()) {
            if (trace != null) trace.add("SNAPSHOT_INCOMPLETE");
            return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(),
                    List.copyOf(snapshotFailures),
                    "rollback refused: missing snapshot for " + snapshotFailures.size() + " anchor(s) (zero world writes)");
        }
        if (trace != null) trace.add("SNAPSHOT_VALIDATED");

        if (plannedAnchors.isEmpty()) {
            return new ApplyResult(ApplyOutcome.SUCCESS, true, Map.of(), List.of(),
                    "no managed block anchors affected for rollback to " + targetState);
        }

        // STEP 3: Pre-check EVERY planned anchor in the world (ZERO writes on any failure!)
        String w = region.bounds().world();
        List<AnchorCheckResult> preFailures = new ArrayList<>();
        Map<String, BlockSnapshot> currentSnapshots = new LinkedHashMap<>();
        for (ManagedAnchor a : plannedAnchors) {
            StoredAnchorBaseline base = baselines.get(a.id());
            BlockPos pos = a.pos();
            if (base.snapshot().isUnsupportedTile()) {
                preFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.CONTAINER_OR_TILE_CONFLICT, "snapshot baseline contains unsupported TileState"));
                continue;
            }
            if (!world.isChunkLoaded(w, pos.chunkX(), pos.chunkZ())) {
                preFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.CHUNK_UNLOADED, "chunk (" + pos.chunkX() + "," + pos.chunkZ() + ") unloaded during rollback pre-check"));
                continue;
            }
            ClaimStatus cs = claims.checkLocation(w, pos.x(), pos.z());
            if (cs == ClaimStatus.API_UNAVAILABLE) {
                preFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.CLAIM_API_UNAVAILABLE, "LandClaim API unavailable during rollback pre-check"));
                continue;
            }
            if (cs == ClaimStatus.PLAYER_CLAIMED) {
                preFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.PLAYER_CLAIM_CONFLICT, "player claim conflict during rollback pre-check"));
                continue;
            }
            TechStatus ts = tech.checkBlock(w, pos.x(), pos.y(), pos.z());
            if (ts == TechStatus.API_UNAVAILABLE) {
                preFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.TECH_API_UNAVAILABLE, "Slimefun API unavailable during rollback pre-check"));
                continue;
            }
            if (ts == TechStatus.OCCUPIED_TECH_MACHINE) {
                preFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.TECH_MACHINE_CONFLICT, "tech machine present during rollback pre-check"));
                continue;
            }
            BlockSnapshot cur = world.readBlock(w, pos.x(), pos.y(), pos.z());
            if (cur == null || cur.isUnsupportedTile()) {
                preFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.CONTAINER_OR_TILE_CONFLICT, "container/unsupported tile conflict during rollback pre-check"));
                continue;
            }
            boolean matchesExpected = matchesStateOrBaseline(a, currentState, base.snapshot(), cur);
            if (!matchesExpected && forRecoverOld && applyingTarget.isPresent()) {
                matchesExpected = matchesStateOrBaseline(a, applyingTarget.get(), base.snapshot(), cur);
            }
            if (!matchesExpected) {
                preFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.PLAYER_MODIFIED_CONFLICT,
                        "current world state modified or unverified on '" + a.id() + "' (actual="
                                + cur.material() + "[" + cur.blockDataString() + "] tile=" + cur.tileKind()
                                + ", expected state=" + currentState
                                + (applyingTarget.isPresent() ? " or " + applyingTarget.get() : "") + ")"));
                continue;
            }
            currentSnapshots.put(a.id(), cur);
        }
        if (!preFailures.isEmpty()) {
            if (trace != null) trace.add("WORLD_PRECHECK_FAILED");
            boolean allUnloaded = preFailures.stream().allMatch(f -> f.code() == AuditCode.CHUNK_UNLOADED);
            return new ApplyResult(allUnloaded ? ApplyOutcome.DEFERRED_UNLOADED : ApplyOutcome.FAILED_CRITICAL_CONFLICT,
                    false, Map.of(), List.copyOf(preFailures),
                    "rollback aborted in pre-check (" + preFailures.size() + " issues; zero blocks written): "
                            + preFailures.getFirst().anchorId() + " " + preFailures.getFirst().code());
        }
        if (trace != null) trace.add("WORLD_PRECHECKED");

        // STEP 4: Restore precisely to targetState (only write anchors whose current state differs from targetState!)
        int writtenCount = 0;
        int skippedAlreadyAtTarget = 0;
        List<AnchorCheckResult> postFailures = new ArrayList<>();
        for (ManagedAnchor a : plannedAnchors) {
            StoredAnchorBaseline base = baselines.get(a.id());
            BlockPos pos = a.pos();
            BlockSnapshot cur = currentSnapshots.get(a.id());
            AnchorStateSpec targetSpec = physicalManagedTarget(a.kind(), highestSpecAtOrBefore(a, targetState));

            boolean alreadyMatches = (targetSpec != null)
                    ? matchesAnchorSpec(a.kind(), targetSpec, cur)
                    : cur.matchesExactly(base.snapshot());
            if (alreadyMatches) {
                skippedAlreadyAtTarget++;
                continue;
            }

            boolean wrote = false;
            try {
                if (targetSpec != null) {
                    wrote = world.writeAnchor(w, pos.x(), pos.y(), pos.z(), a.kind(), targetSpec);
                } else {
                    wrote = world.restoreBlockSnapshot(w, pos.x(), pos.y(), pos.z(), base.snapshot());
                }
                writtenCount++;
                if (trace != null && writtenCount == 1) trace.add("WORLD_WRITE_STARTED");
            } catch (RuntimeException ex) {
                wrote = false;
            }
            if (!wrote) {
                postFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.WRITE_FAILED, "rollback write failed for target state " + targetState));
            }
        }

        // STEP 5: Readback verify EVERY planned anchor against targetState (partial failure NEVER reports SUCCESS!)
        for (ManagedAnchor a : plannedAnchors) {
            if (postFailures.stream().anyMatch(f -> f.anchorId().equals(a.id()))) continue;
            StoredAnchorBaseline base = baselines.get(a.id());
            BlockPos pos = a.pos();
            AnchorStateSpec targetSpec = physicalManagedTarget(a.kind(), highestSpecAtOrBefore(a, targetState));
            BlockSnapshot after = world.readBlock(w, pos.x(), pos.y(), pos.z());
            boolean verified = (targetSpec != null)
                    ? matchesAnchorSpec(a.kind(), targetSpec, after)
                    : (after != null && after.matchesExactly(base.snapshot()));
            if (!verified) {
                postFailures.add(new AnchorCheckResult(a.id(), a.severity(), pos,
                        AuditCode.READBACK_MISMATCH,
                        "rollback readback mismatch for target " + targetState + " on '" + a.id()
                                + "': actual=" + (after == null ? "null" : after.material() + "[" + after.blockDataString() + "] tile=" + after.tileKind())));
            }
        }
        if (!postFailures.isEmpty()) {
            if (trace != null) trace.add("WORLD_READBACK_FAILED");
            return new ApplyResult(ApplyOutcome.FAILED_WRITE_ROLLBACK_INCOMPLETE, false, Map.of(),
                    List.copyOf(postFailures),
                    "rollback incomplete/unverified (" + postFailures.size() + " write/readback failures)");
        }
        if (trace != null) trace.add("WORLD_READBACK_VERIFIED");
        return new ApplyResult(ApplyOutcome.SUCCESS, true, Map.of(), List.of(),
                "rolled back to " + targetState + " and readback-verified " + plannedAnchors.size()
                        + " anchor(s) (written=" + writtenCount + ", unchanged=" + skippedAlreadyAtTarget + ")");
    }

    private static boolean hasStateAtOrBefore(ManagedAnchor a, RegionState maxState) {
        if (maxState == null) return false;
        for (RegionState st : a.states().keySet()) {
            if (st.order() <= maxState.order()) return true;
        }
        return false;
    }

    private static AnchorStateSpec highestSpecAtOrBefore(ManagedAnchor a, RegionState targetState) {
        if (targetState == null) return null;
        AnchorStateSpec best = null;
        int bestOrder = -1;
        for (var e : a.states().entrySet()) {
            int ord = e.getKey().order();
            if (ord <= targetState.order() && ord > bestOrder) {
                bestOrder = ord;
                best = e.getValue();
            }
        }
        return best;
    }

    private static boolean matchesStateOrBaseline(ManagedAnchor a, RegionState state, BlockSnapshot baseline, BlockSnapshot actual) {
        AnchorStateSpec spec = highestSpecAtOrBefore(a, state);
        if (spec != null) {
            return matchesAnchorSpec(a.kind(), spec, actual);
        }
        return actual != null && actual.matchesExactly(baseline);
    }

    /**
     * Legacy snapshot-only rollback helper (retained for snapshot-binding tests; production RegionManager
     * exclusively uses rollbackToState / rollbackForRecoverOld which enforce ledger preflight first).
     * Hardened to fail closed on missing snapshot (when critical anchors exist), exact current-state
     * mismatches (refuses to overwrite player edits), and readback mismatches.
     */
    ApplyResult rollbackFromSnapshot(RegionDef region) throws IOException {
        Map<String, StoredAnchorBaseline> baselines;
        try {
            baselines = loadSnapshot(region);
        } catch (IOException ex) {
            AnchorCheckResult fail = new AnchorCheckResult("snapshot", AnchorSeverity.CRITICAL, region.bounds().center(),
                    AuditCode.SNAPSHOT_INVALID, ex.getMessage());
            return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(), List.of(fail),
                    "snapshot validation failed during rollback: " + ex.getMessage());
        }
        boolean hasCriticalAnchors = region.managedAnchors().stream()
                .anyMatch(a -> a.severity() == AnchorSeverity.CRITICAL && a.kind() != AnchorKind.MARKER_ONLY && !a.states().isEmpty());
        if (baselines.isEmpty()) {
            if (hasCriticalAnchors) {
                return new ApplyResult(ApplyOutcome.FAILED_CRITICAL_CONFLICT, false, Map.of(),
                        List.of(new AnchorCheckResult("snapshot", AnchorSeverity.CRITICAL, region.bounds().center(),
                                AuditCode.SNAPSHOT_INVALID, "snapshot missing for region with critical anchors")),
                        "rollback refused: snapshot missing for critical anchors (zero world writes)");
            }
            return new ApplyResult(ApplyOutcome.SUCCESS, true, Map.of(), List.of(), "no snapshot to rollback");
        }

        // Phase 1: ALL-PRECHECK before touching a single block in the world!
        List<AnchorCheckResult> preFailures = new ArrayList<>();
        for (StoredAnchorBaseline base : baselines.values()) {
            BlockPos pos = new BlockPos(base.x(), base.y(), base.z());
            ManagedAnchor configured = region.findAnchor(base.anchorId()).orElse(null);
            if (configured == null) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.SNAPSHOT_INVALID, "snapshot anchor not configured in region"));
                continue;
            }
            if (base.snapshot().isUnsupportedTile()) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.CONTAINER_OR_TILE_CONFLICT, "snapshot baseline contains unsupported TileState"));
                continue;
            }
            if (!world.isChunkLoaded(base.world(), pos.chunkX(), pos.chunkZ())) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.CHUNK_UNLOADED, "chunk unloaded during rollback pre-check"));
                continue;
            }
            ClaimStatus cs = claims.checkLocation(base.world(), pos.x(), pos.z());
            if (cs == ClaimStatus.API_UNAVAILABLE) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.CLAIM_API_UNAVAILABLE, "LandClaim API unavailable during rollback pre-check"));
                continue;
            }
            if (cs == ClaimStatus.PLAYER_CLAIMED) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.PLAYER_CLAIM_CONFLICT, "player claim conflict during rollback pre-check"));
                continue;
            }
            TechStatus ts = tech.checkBlock(base.world(), pos.x(), pos.y(), pos.z());
            if (ts == TechStatus.API_UNAVAILABLE) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.TECH_API_UNAVAILABLE, "Slimefun API unavailable during rollback pre-check"));
                continue;
            }
            if (ts == TechStatus.OCCUPIED_TECH_MACHINE) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.TECH_MACHINE_CONFLICT, "tech machine present during rollback pre-check"));
                continue;
            }
            BlockSnapshot cur = world.readBlock(base.world(), pos.x(), pos.y(), pos.z());
            if (cur == null || cur.isUnsupportedTile()) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.CONTAINER_OR_TILE_CONFLICT, "container/unsupported tile conflict during rollback pre-check"));
                continue;
            }
            boolean matchesAnyKnownState = cur.matchesExactly(base.snapshot())
                    || configured.states().values().stream().anyMatch(spec -> matchesAnchorSpec(configured.kind(), spec, cur));
            if (!matchesAnyKnownState) {
                preFailures.add(new AnchorCheckResult(base.anchorId(), configured.severity(), pos,
                        AuditCode.PLAYER_MODIFIED_CONFLICT,
                        "current world state modified or unverified on '" + base.anchorId() + "' (actual="
                                + cur.material() + "[" + cur.blockDataString() + "] tile=" + cur.tileKind() + ")"));
            }
        }
        if (!preFailures.isEmpty()) {
            boolean allUnloaded = preFailures.stream().allMatch(f -> f.code() == AuditCode.CHUNK_UNLOADED);
            return new ApplyResult(allUnloaded ? ApplyOutcome.DEFERRED_UNLOADED : ApplyOutcome.FAILED_CRITICAL_CONFLICT,
                    false, Map.of(), List.copyOf(preFailures),
                    "rollback aborted in pre-check (" + preFailures.size() + " issues; zero blocks written)");
        }

        // Phase 2: Restore ALL snapshotted anchors and verify exact readback on EVERY single anchor!
        List<AnchorCheckResult> postFailures = new ArrayList<>();
        for (StoredAnchorBaseline base : baselines.values()) {
            BlockPos pos = new BlockPos(base.x(), base.y(), base.z());
            boolean wrote = false;
            try {
                wrote = world.restoreBlockSnapshot(base.world(), pos.x(), pos.y(), pos.z(), base.snapshot());
            } catch (RuntimeException ex) {
                wrote = false;
            }
            if (!wrote) {
                postFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.WRITE_FAILED, "restoreBlockSnapshot returned false"));
                continue;
            }
            BlockSnapshot after = world.readBlock(base.world(), pos.x(), pos.y(), pos.z());
            if (after == null || !after.matchesExactly(base.snapshot())) {
                postFailures.add(new AnchorCheckResult(base.anchorId(), AnchorSeverity.CRITICAL, pos,
                        AuditCode.READBACK_MISMATCH,
                        "rollback readback mismatch: expected=" + base.material() + "[" + base.blockDataString()
                                + "] tile=" + base.snapshot().tileKind()
                                + ", actual=" + (after == null ? "null" : after.material() + "[" + after.blockDataString() + "] tile=" + after.tileKind())));
            }
        }
        if (!postFailures.isEmpty()) {
            return new ApplyResult(ApplyOutcome.FAILED_WRITE_ROLLBACK_INCOMPLETE, false, Map.of(), List.copyOf(postFailures),
                    "rollback incomplete/unverified (" + postFailures.size() + " write/readback failures)");
        }
        return new ApplyResult(ApplyOutcome.SUCCESS, true, Map.of(), List.of(),
                "rolled back and readback-verified " + baselines.size() + " anchors");
    }

    Path snapshotPath(String regionId) {
        return snapshotDir.resolve(regionId + ".json");
    }

    /**
     * Loads and strictly verifies snapshot schema, region_id, world, and per-anchor coordinate bindings.
     * Throws IOException (fail-closed) on any schema mismatch, region_id mismatch, unknown anchor,
     * coordinate drift, or corrupt JSON.
     */
    Map<String, StoredAnchorBaseline> loadSnapshot(RegionDef region) throws IOException {
        Path file = snapshotPath(region.id());
        if (!Files.isRegularFile(file)) return Map.of();
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        JsonElement el;
        try {
            el = JsonParser.parseString(raw);
        } catch (JsonParseException ex) {
            throw new IOException("corrupt snapshot JSON for " + region.id() + ": " + ex.getMessage(), ex);
        }
        if (!el.isJsonObject()) throw new IOException("corrupt snapshot JSON root for " + region.id());
        JsonObject root = el.getAsJsonObject();

        // 1. Strict schema check
        if (!root.has("schema") || !root.get("schema").isJsonPrimitive() || !root.get("schema").getAsJsonPrimitive().isNumber()) {
            throw new IOException("snapshot missing numeric schema for " + region.id());
        }
        int schema = root.get("schema").getAsInt();
        if (schema != SNAPSHOT_SCHEMA) {
            throw new IOException("unsupported snapshot schema=" + schema + " (expected " + SNAPSHOT_SCHEMA + ") for " + region.id());
        }

        // 2. Strict region_id binding check
        if (!root.has("region_id") || !root.get("region_id").isJsonPrimitive()
                || !region.id().equals(root.get("region_id").getAsString())) {
            throw new IOException("snapshot region_id mismatch for " + region.id() + " (found " + root.get("region_id") + ")");
        }

        // 3. World binding check (if root world present)
        if (root.has("world")) {
            if (!root.get("world").isJsonPrimitive() || !region.bounds().world().equals(root.get("world").getAsString())) {
                throw new IOException("snapshot world mismatch for " + region.id());
            }
        }

        if (!root.has("anchors") || !root.get("anchors").isJsonObject()) {
            throw new IOException("snapshot missing anchors object for " + region.id());
        }
        JsonObject anchors = root.getAsJsonObject("anchors");
        Map<String, StoredAnchorBaseline> out = new LinkedHashMap<>();
        for (var e : anchors.entrySet()) {
            String anchorId = e.getKey();
            ManagedAnchor configured = region.findAnchor(anchorId).orElseThrow(() ->
                    new IOException("snapshot contains unknown anchor '" + anchorId + "' not configured in region " + region.id()));
            if (!e.getValue().isJsonObject()) {
                throw new IOException("snapshot anchor '" + anchorId + "' is not a JSON object");
            }
            JsonObject o = e.getValue().getAsJsonObject();
            String worldName = reqJsonString(o, "world", anchorId);
            int x = reqJsonInt(o, "x", anchorId);
            int y = reqJsonInt(o, "y", anchorId);
            int z = reqJsonInt(o, "z", anchorId);

            // 4. Strict per-anchor world & coordinate binding check
            if (!region.bounds().world().equals(worldName)
                    || configured.pos().x() != x || configured.pos().y() != y || configured.pos().z() != z) {
                throw new IOException("snapshot anchor '" + anchorId + "' coordinate binding mismatch: snapshot="
                        + worldName + ":" + x + "," + y + "," + z + " vs config="
                        + region.bounds().world() + ":" + configured.pos().key());
            }

            String material = reqJsonString(o, "material", anchorId);
            String blockData = reqJsonString(o, "block_data", anchorId);
            TileKind tileKind = TileKind.NONE;
            if (o.has("tile_kind") && o.get("tile_kind").isJsonPrimitive()) {
                try {
                    tileKind = TileKind.valueOf(o.get("tile_kind").getAsString().trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException ex) {
                    throw new IOException("snapshot anchor '" + anchorId + "' has invalid tile_kind");
                }
            } else if (material.toUpperCase(Locale.ROOT).endsWith("_BANNER")) {
                tileKind = TileKind.BANNER;
            } else if (material.toUpperCase(Locale.ROOT).endsWith("_SIGN")) {
                tileKind = TileKind.SIGN;
            }
            if (tileKind == TileKind.UNSUPPORTED_TILE || RegionPlan.isUnsupportedTileMaterial(material)) {
                throw new IOException("snapshot anchor '" + anchorId + "' references unsupported TileState " + material);
            }

            List<BannerPatternSpec> patterns = new ArrayList<>();
            if (o.has("banner_patterns") && o.get("banner_patterns").isJsonArray()) {
                for (JsonElement pe : o.getAsJsonArray("banner_patterns")) {
                    String[] parts = pe.getAsString().split(":", -1);
                    if (parts.length != 2) throw new IOException("malformed banner pattern in snapshot for " + anchorId);
                    patterns.add(new BannerPatternSpec(parts[0], parts[1]));
                }
            }

            SignStateSnapshot signState = null;
            if (o.has("sign_state") && o.get("sign_state").isJsonObject()) {
                JsonObject so = o.getAsJsonObject("sign_state");
                signState = new SignStateSnapshot(
                        readStringArray(so.get("front_lines")),
                        so.has("front_color") && !so.get("front_color").isJsonNull() ? so.get("front_color").getAsString() : "",
                        so.has("front_glowing") && so.get("front_glowing").getAsBoolean(),
                        readStringArray(so.get("back_lines")),
                        so.has("back_color") && !so.get("back_color").isJsonNull() ? so.get("back_color").getAsString() : "",
                        so.has("back_glowing") && so.get("back_glowing").getAsBoolean(),
                        so.has("waxed") && so.get("waxed").getAsBoolean()
                );
            }

            BlockSnapshot snap = new BlockSnapshot(material, blockData, tileKind, patterns, signState);
            String recordedAt = o.has("recorded_at") && o.get("recorded_at").isJsonPrimitive()
                    ? o.get("recorded_at").getAsString() : "";
            out.put(anchorId, new StoredAnchorBaseline(anchorId, worldName, x, y, z, snap, recordedAt));
        }
        return Collections.unmodifiableMap(out);
    }

    private void saveSnapshot(RegionDef region, Map<String, StoredAnchorBaseline> baselines) throws IOException {
        Files.createDirectories(snapshotDir);
        JsonObject root = new JsonObject();
        root.addProperty("schema", SNAPSHOT_SCHEMA);
        root.addProperty("region_id", region.id());
        root.addProperty("world", region.bounds().world());
        JsonObject anchorsObj = new JsonObject();
        for (var b : baselines.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("world", b.world());
            o.addProperty("x", b.x());
            o.addProperty("y", b.y());
            o.addProperty("z", b.z());
            o.addProperty("material", b.snapshot().material());
            o.addProperty("block_data", b.snapshot().blockDataString());
            o.addProperty("tile_kind", b.snapshot().tileKind().name());
            JsonArray patArr = new JsonArray();
            for (BannerPatternSpec ps : b.snapshot().bannerPatterns()) {
                patArr.add(ps.patternType() + ":" + ps.dyeColor());
            }
            o.add("banner_patterns", patArr);
            if (b.snapshot().signState() != null) {
                SignStateSnapshot ss = b.snapshot().signState();
                JsonObject so = new JsonObject();
                JsonArray fl = new JsonArray();
                ss.frontLines().forEach(fl::add);
                so.add("front_lines", fl);
                so.addProperty("front_color", ss.frontColor());
                so.addProperty("front_glowing", ss.frontGlowing());
                JsonArray bl = new JsonArray();
                ss.backLines().forEach(bl::add);
                so.add("back_lines", bl);
                so.addProperty("back_color", ss.backColor());
                so.addProperty("back_glowing", ss.backGlowing());
                so.addProperty("waxed", ss.waxed());
                o.add("sign_state", so);
            }
            o.addProperty("recorded_at", b.recordedAt());
            anchorsObj.add(b.anchorId(), o);
        }
        root.add("anchors", anchorsObj);
        byte[] bytes = (GSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
        Path target = snapshotPath(region.id());
        Path tmp = Files.createTempFile(snapshotDir, region.id() + ".", ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp.toFile())) {
                out.write(bytes);
                out.getFD().sync();
            }
            Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static BlockPos parseCoordKey(String coordKey) {
        if (coordKey == null || coordKey.isBlank()) return null;
        String[] parts = coordKey.split("_");
        if (parts.length != 3) return null;
        try {
            return new BlockPos(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String reqJsonString(JsonObject o, String field, String anchorId) throws IOException {
        if (!o.has(field) || !o.get(field).isJsonPrimitive()) {
            throw new IOException("snapshot anchor '" + anchorId + "' missing string field '" + field + "'");
        }
        return o.get(field).getAsString();
    }

    private static int reqJsonInt(JsonObject o, String field, String anchorId) throws IOException {
        if (!o.has(field) || !o.get(field).isJsonPrimitive() || !o.get(field).getAsJsonPrimitive().isNumber()) {
            throw new IOException("snapshot anchor '" + anchorId + "' missing int field '" + field + "'");
        }
        return o.get(field).getAsInt();
    }

    private static List<String> readStringArray(JsonElement el) {
        if (el == null || !el.isJsonArray()) return List.of("", "", "", "");
        List<String> out = new ArrayList<>();
        for (JsonElement item : el.getAsJsonArray()) {
            out.add(item.isJsonNull() ? "" : item.getAsString());
        }
        return SignStateSnapshot.pad4(out);
    }
}
