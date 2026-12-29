package io.wasteland.progression.api;

/**
 * Orthogonal operational state of a region so maintenance pauses and
 * transaction/facility faults remain strictly isolated per region.
 */
public enum RegionOperationalState {
    ACTIVE("运行中"),
    PAUSED("运维暂停"),
    FAULT_PAUSED("异常暂停（待核查恢复）");

    private final String displayName;

    RegionOperationalState(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }

    public boolean isBlocked() {
        return this != ACTIVE;
    }
}
