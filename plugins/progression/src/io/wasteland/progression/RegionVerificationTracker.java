package io.wasteland.progression;

import io.wasteland.progression.api.RegionVerificationState;
import java.util.*;
import java.util.logging.Logger;

/**
 * Tracks per-region live verification status and deduplicates waiting/deferral logs so
 * logs are emitted strictly on state or reason transitions (never on repeated tick polls).
 */
final class RegionVerificationTracker {
    record Entry(RegionVerificationState state, String reason) {
        Entry {
            state = state == null ? RegionVerificationState.UNVERIFIED_STARTUP : state;
            reason = reason == null ? "" : reason.trim();
        }
    }

    private final Logger logger;
    private final Map<String, Entry> states = new LinkedHashMap<>();
    private final Map<String, String> lastDeferredTransition = new HashMap<>();

    RegionVerificationTracker(Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    synchronized void seedInitial(Collection<String> regionIds, RegionVerificationState initial, String reason) {
        String normReason = reason == null ? "" : reason.trim();
        for (String id : regionIds) {
            states.putIfAbsent(id, new Entry(initial, normReason));
        }
    }

    synchronized RegionVerificationState state(String regionId) {
        Entry e = states.get(regionId);
        return e == null ? RegionVerificationState.UNVERIFIED_STARTUP : e.state();
    }

    synchronized String reason(String regionId) {
        Entry e = states.get(regionId);
        return e == null ? "" : e.reason();
    }

    synchronized boolean isReady(String regionId) {
        return state(regionId).isReady();
    }

    /**
     * Transitions a region's verification state.
     * Logs strictly ONCE when either state or normalized reason changes.
     *
     * @return true if state or reason changed (and logged), false if suppressed duplicate
     */
    synchronized boolean transition(String regionId, RegionVerificationState nextState, String reason) {
        Objects.requireNonNull(regionId, "regionId");
        Objects.requireNonNull(nextState, "nextState");
        String normReason = reason == null ? "" : reason.trim();
        Entry prev = states.get(regionId);
        if (prev != null && prev.state() == nextState && prev.reason().equals(normReason)) {
            return false;
        }
        String fromLabel = prev == null ? "INIT" : prev.state().name();
        states.put(regionId, new Entry(nextState, normReason));
        String msg = "[Regions] Verification " + regionId + ": " + fromLabel + " -> " + nextState.name()
                + (normReason.isBlank() ? "" : " (" + normReason + ")");
        if (nextState == RegionVerificationState.FAULT_MISMATCH) {
            logger.severe(msg);
        } else {
            logger.info(msg);
        }
        return true;
    }

    /**
     * Deduplicated logger for deferred transition waits (e.g. unloaded chunks or machines).
     * Logs strictly ONCE per (regionId, key, detail) change.
     */
    synchronized boolean logTransitionDeferred(String regionId, String key, String detail) {
        String normDetail = detail == null ? "" : detail.trim();
        String combined = (key == null ? "" : key.trim()) + "|" + normDetail;
        String prev = lastDeferredTransition.put(regionId, combined);
        if (combined.equals(prev)) {
            return false;
        }
        logger.info("[Regions] Deferred " + regionId + " [" + (key == null ? "" : key.trim()) + "]"
                + (normDetail.isBlank() ? "" : ": " + normDetail));
        return true;
    }

    synchronized void clearTransitionDeferred(String regionId) {
        lastDeferredTransition.remove(regionId);
    }

    synchronized Map<String, RegionVerificationState> snapshotStates() {
        Map<String, RegionVerificationState> out = new LinkedHashMap<>();
        for (var e : states.entrySet()) {
            out.put(e.getKey(), e.getValue().state());
        }
        return Collections.unmodifiableMap(out);
    }
}
