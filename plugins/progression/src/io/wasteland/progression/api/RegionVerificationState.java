package io.wasteland.progression.api;

/**
 * Live runtime verification status of a region's required chunks, facility anchors,
 * and tracked Slimefun machines after startup, reload, or chunk residency changes.
 *
 * Orthogonal to permanent RegionState and persisted RegionOperationalState.
 * Facility protection remains 100% ACTIVE regardless of verification state.
 */
public enum RegionVerificationState {
    UNVERIFIED_STARTUP("启动核实中"),
    WAITING_UNLOADED("等待区块加载核实"),
    VERIFIED("已核实就绪"),
    FAULT_MISMATCH("一致性异常");

    private final String displayName;

    RegionVerificationState(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }

    public boolean isReady() {
        return this == VERIFIED;
    }
}
