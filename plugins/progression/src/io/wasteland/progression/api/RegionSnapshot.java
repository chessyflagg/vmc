package io.wasteland.progression.api;

import java.util.Objects;

/**
 * Immutable read-only snapshot of a configured region's current state and bounds.
 */
public record RegionSnapshot(
        String id,
        String title,
        RegionState state,
        RegionOperationalState operationalState,
        String transitionState,
        String transitionTarget,
        boolean publicVisible,
        boolean hideUntilDiscovered,
        String world,
        int centerX,
        int centerY,
        int centerZ,
        int discoverRadius,
        int activeRadius,
        int safeRadius,
        boolean safeZoneSuppressNormalSpawns,
        boolean verifiedReady,
        String verificationState
) {
    public RegionSnapshot(
            String id,
            String title,
            RegionState state,
            RegionOperationalState operationalState,
            String transitionState,
            String transitionTarget,
            boolean publicVisible,
            boolean hideUntilDiscovered,
            String world,
            int centerX,
            int centerY,
            int centerZ,
            int discoverRadius,
            int activeRadius,
            int safeRadius,
            boolean safeZoneSuppressNormalSpawns) {
        this(id, title, state, operationalState, transitionState, transitionTarget,
                publicVisible, hideUntilDiscovered, world, centerX, centerY, centerZ,
                discoverRadius, activeRadius, safeRadius, safeZoneSuppressNormalSpawns,
                true, RegionVerificationState.VERIFIED.name());
    }

    public RegionSnapshot {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(title, "title");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(operationalState, "operationalState");
        transitionState = transitionState == null ? "NONE" : transitionState;
        transitionTarget = transitionTarget == null ? "" : transitionTarget;
        verificationState = (verificationState == null || verificationState.isBlank())
                ? RegionVerificationState.UNVERIFIED_STARTUP.name() : verificationState;
        Objects.requireNonNull(world, "world");
    }

    public boolean isPaused() {
        return operationalState == RegionOperationalState.PAUSED || operationalState == RegionOperationalState.FAULT_PAUSED;
    }

    public boolean isFaulted() {
        return operationalState == RegionOperationalState.FAULT_PAUSED;
    }

    public boolean isRestoredFeaturesActive() {
        return state == RegionState.RESTORED
                && operationalState == RegionOperationalState.ACTIVE
                && "NONE".equals(transitionState)
                && verifiedReady;
    }

    public boolean isRestoredSafeZoneActive() {
        return state == RegionState.RESTORED
                && safeZoneSuppressNormalSpawns
                && safeRadius > 0
                && operationalState == RegionOperationalState.ACTIVE
                && "NONE".equals(transitionState)
                && verifiedReady;
    }
}
