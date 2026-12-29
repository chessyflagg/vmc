package io.wasteland.progression.api;

/**
 * Permanent monotonic lifecycle state of a restoration region,
 * independent from the four world eras in CampaignLedger.
 */
public enum RegionState {
    UNDISCOVERED("未发现", 0),
    INVESTIGATING("调查中", 1),
    REPAIRING("修复中", 2),
    RESTORED("已恢复", 3);

    private final String displayName;
    private final int order;

    RegionState(String displayName, int order) {
        this.displayName = displayName;
        this.order = order;
    }

    public String displayName() {
        return displayName;
    }

    public int order() {
        return order;
    }

    public boolean isAtLeast(RegionState other) {
        return other != null && this.order >= other.order;
    }

    public RegionState next() {
        return switch (this) {
            case UNDISCOVERED -> INVESTIGATING;
            case INVESTIGATING -> REPAIRING;
            case REPAIRING -> RESTORED;
            case RESTORED -> null;
        };
    }

    public boolean canAdvanceDirectlyTo(RegionState target) {
        return target != null && target == next();
    }
}
