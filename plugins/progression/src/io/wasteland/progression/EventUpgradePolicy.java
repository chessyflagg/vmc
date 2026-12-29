package io.wasteland.progression;
/** Creation switch only. Frozen snapshot reader/claimant must never depend on this mode. */
final class EventUpgradePolicy {
    private EventUpgradePolicy(){}
    static boolean createV2(){return true;}
}
