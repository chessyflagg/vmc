package io.wasteland.progression.api;

import java.util.UUID;

/**
 * Controlled main-thread write entry for validated gameplay credits and discovery.
 * All mutations pass through RegionLedger idempotency, prerequisites, and cap checks.
 */
public interface RegionContributionService {
    /**
     * Records a non-donation gameplay event credit (visit/kill/sfplace/boat_route/voyage).
     * Must only be called on the main server thread with a stable idempotent eventId.
     *
     * @return actual credited units (0 if locked, duplicate, full, or blocked)
     */
    int creditGoal(String regionId, String goalKey, UUID playerId, String playerName, String eventId, int amount);

    /**
     * Attempts to transition an UNDISCOVERED region to INVESTIGATING if prerequisites are met.
     */
    boolean tryDiscover(String regionId, UUID playerId, String playerName);

    double getPlayerStageScore(String regionId, RegionState stage, UUID playerId);

    double getPlayerTotalScore(String regionId, UUID playerId);
}
