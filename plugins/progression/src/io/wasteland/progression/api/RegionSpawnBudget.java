package io.wasteland.progression.api;

import java.util.Objects;
import java.util.Optional;
import org.bukkit.Location;

/**
 * Unified spawn budget contract owned by SpawnBalance.
 * Enforces a hard maximum of 1 concurrent regional activity lease within the
 * existing global era zombie cap, without modifying P0/P2 global spawn rates.
 */
public interface RegionSpawnBudget {
    int MAX_CONCURRENT_ACTIVITIES = 1;

    record ActivityLease(
            String leaseId,
            String regionId,
            String activityId,
            int reservedBudget,
            long acquiredAtMs,
            long expiresAtMs
    ) {
        public ActivityLease {
            Objects.requireNonNull(leaseId, "leaseId");
            Objects.requireNonNull(regionId, "regionId");
            Objects.requireNonNull(activityId, "activityId");
            if (reservedBudget < 0) throw new IllegalArgumentException("reservedBudget");
        }

        public boolean isExpired(long nowMs) {
            return nowMs >= expiresAtMs;
        }
    }

    default int maxConcurrentActivities() {
        return MAX_CONCURRENT_ACTIVITIES;
    }

    int currentGlobalCap();

    Optional<ActivityLease> activeLease();

    /**
     * Attempts to acquire the single global regional activity budget lease.
     * Never exceeds currentGlobalCap() and never allows more than 1 concurrent lease.
     */
    Optional<ActivityLease> tryAcquireActivityLease(String regionId, String activityId, int requestedBudget, long ttlMs);

    boolean releaseActivityLease(String leaseId);

    boolean isRestoredSafeZone(Location loc);
}
