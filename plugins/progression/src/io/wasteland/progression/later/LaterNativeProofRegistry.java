package io.wasteland.progression.later;

import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeKind;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One shared, bounded, in-memory in-flight window registry for both C10 and C13 native adapters.
 * It issues opaque one-shot window tokens, enforces a single active window per kind, a bounded TTL,
 * bounded scan cadence/count and bounded completed-slot storage. A slot becomes claimable exactly once
 * and only for the matching kind; a window can never be reopened or replayed under the same token.
 * No persistence, no ledger write, no Bukkit access. Restart/close loses all in-flight evidence (fail-closed).
 */
public final class LaterNativeProofRegistry {
    public static final int MAX_COMPLETED_SLOTS = 8;
    public static final long COMPLETED_SLOT_TTL_MS = 10L * 60_000L;

    public record CompletedSlot(
            NativeKind kind, String token, String goalId, String worldName, String siteRefId,
            UUID creditedPlayer, int units, List<RecipeItem> consumed, List<RecipeItem> produced,
            List<String> machines, int sustainedTicks, long observedEpochMs, long completedAtMs,
            String gridId) {
        public CompletedSlot {
            token = trim(token);
            goalId = trim(goalId);
            worldName = trim(worldName);
            siteRefId = trim(siteRefId);
            consumed = consumed == null ? List.of() : List.copyOf(consumed);
            produced = produced == null ? List.of() : List.copyOf(produced);
            machines = machines == null ? List.of() : List.copyOf(machines);
            gridId = trim(gridId);
        }

        private static String trim(String v) { return v == null ? "" : v.trim(); }
    }

    private static final class ActiveWindow {
        final NativeKind kind;
        final String token;
        final String goalId;
        final String worldName;
        final String siteRefId;
        final UUID creditedPlayer;
        final long startMs;
        final long deadlineMs;
        int scans;
        long lastScanMs;

        ActiveWindow(NativeKind kind, String token, String goalId, String worldName, String siteRefId,
                     UUID creditedPlayer, long startMs, long deadlineMs) {
            this.kind = kind;
            this.token = token;
            this.goalId = goalId;
            this.worldName = worldName;
            this.siteRefId = siteRefId;
            this.creditedPlayer = creditedPlayer;
            this.startMs = startMs;
            this.deadlineMs = deadlineMs;
        }
    }

    private final Map<NativeKind, ActiveWindow> active = new EnumMap<>(NativeKind.class);
    private final LinkedHashMap<String, CompletedSlot> completed = new LinkedHashMap<>();

    /** Opens the single fixed window for a kind. Returns an opaque token or null when one is already active. */
    public synchronized String open(NativeKind kind, String goalId, String worldName, String siteRefId,
                                    UUID creditedPlayer, long nowMs) {
        if (kind == null || creditedPlayer == null || nowMs <= 0L) return null;
        prune(nowMs);
        if (active.containsKey(kind)) return null;
        if (!LaterNativeProofPolicy.validId(goalId, 64) || !LaterNativeProofPolicy.validToken(siteRefId, 128)
                || worldName == null || worldName.trim().isEmpty() || worldName.trim().length() > 64) {
            return null;
        }
        String token = (kind == NativeKind.NETWORK_IO_BATCH ? "c10-" : "c13-") + UUID.randomUUID();
        if (!LaterNativeProofPolicy.validWindowToken(token)) return null;
        long deadline = nowMs + LaterNativeProofPolicy.ttlFor(kind);
        active.put(kind, new ActiveWindow(kind, token, goalId.trim(), worldName.trim(), siteRefId.trim(),
                creditedPlayer, nowMs, deadline));
        return token;
    }

    /** Bounded low-frequency scan bookkeeping for the exact active token. */
    public synchronized boolean recordScan(NativeKind kind, String token, long nowMs) {
        ActiveWindow a = active.get(kind);
        if (a == null || token == null || !a.token.equals(token)) return false;
        if (!LaterNativeProofPolicy.withinWindow(a.startMs, nowMs, LaterNativeProofPolicy.ttlFor(kind))) return false;
        if (!LaterNativeProofPolicy.scanIntervalOk(a.lastScanMs, nowMs)) return false;
        if (a.scans >= LaterNativeProofPolicy.maxScansFor(kind)) return false;
        a.scans++;
        a.lastScanMs = nowMs;
        return true;
    }

    /** Marks the active window void; any already-observed partial state is discarded with it. */
    public synchronized void abort(NativeKind kind, String token) {
        ActiveWindow a = active.get(kind);
        if (a != null && token != null && a.token.equals(token)) active.remove(kind);
    }

    /** Registers the single completed proof slot for the active window after strict qualification. */
    public synchronized boolean complete(CompletedSlot slot) {
        if (slot == null || slot.kind() == null) return false;
        ActiveWindow a = active.get(slot.kind());
        if (a == null || !a.token.equals(slot.token())) return false;
        if (!a.goalId.equals(slot.goalId()) || !a.worldName.equals(slot.worldName())
                || !a.siteRefId.equals(slot.siteRefId()) || slot.creditedPlayer() == null
                || !a.creditedPlayer.equals(slot.creditedPlayer())) return false;
        if (!LaterNativeProofPolicy.withinWindow(a.startMs, slot.observedEpochMs(),
                LaterNativeProofPolicy.ttlFor(slot.kind()))) return false;
        if (slot.completedAtMs() < slot.observedEpochMs()
                || slot.completedAtMs() - slot.observedEpochMs() > 5_000L) return false;
        if (!LaterNativeProofPolicy.validUnits(slot.kind(), slot.units())) return false;
        if (slot.kind() == NativeKind.NETWORK_IO_BATCH) {
            if (!LaterNativeProofPolicy.matchesNetworkItems(slot.consumed(), slot.produced(), slot.units())
                    || !slot.machines().isEmpty() || slot.sustainedTicks() != 0 || !slot.gridId().isEmpty()) {
                return false;
            }
        } else {
            if (slot.units() != LaterNativeProofPolicy.C13_REQUIRED_SEGMENTS
                    || !LaterNativeProofPolicy.matchesGridMachines(slot.machines())
                    || !LaterNativeProofPolicy.validLoadTicks(slot.sustainedTicks())
                    || !LaterNativeProofPolicy.validGridId(slot.gridId())
                    || !slot.consumed().isEmpty() || !slot.produced().isEmpty()) {
                return false;
            }
        }
        prune(slot.completedAtMs());
        if (completed.size() >= MAX_COMPLETED_SLOTS || completed.containsKey(slot.token())) return false;
        active.remove(slot.kind());
        completed.put(slot.token(), slot);
        return true;
    }

    /**
     * One-shot claim by the bound trusted authority. Returns the registered slot exactly once for the
     * matching kind/token; all other/duplicate/replayed claims return null.
     */
    public synchronized CompletedSlot claim(NativeKind kind, String token) {
        if (kind == null || token == null) return null;
        CompletedSlot slot = completed.get(token.trim());
        if (slot == null || slot.kind() != kind) return null;
        completed.remove(token.trim());
        return slot;
    }

    private void prune(long nowMs) {
        if (nowMs <= 0L) return;
        completed.entrySet().removeIf(e -> nowMs - e.getValue().completedAtMs() > COMPLETED_SLOT_TTL_MS);
    }
}
