package io.wasteland.progression;

import io.wasteland.progression.RegionPlan.BoatRouteSpec;
import io.wasteland.progression.RegionPlan.Bounds;
import io.wasteland.progression.RegionPlan.Checkpoint;
import io.wasteland.progression.RegionPlan.VoyageScope;
import java.util.*;

/**
 * Stateful anti-farm tracker for both:
 * 1. Controlled vanilla-boat multi-checkpoint arrival goals (`boat_route`)
 * 2. Supply-route-bounded chunk patrol goals (`voyage`)
 *
 * Pure Java (zero Bukkit runtime dependency) so every anti-bypass & scope rule is thoroughly unit-tested:
 * - Vanilla Boat priority: BlockShips strictly rejected unless explicitly permitted on the goal
 * - Real water status required (blocks dry-land / ice-highway / BlockShip water-bypass cheese)
 * - Strict sequential checkpoint order (0 -> 1 -> ... -> N-1) + corridor deviation enforcement
 * - Bounded supply route scope for `voyage` (blocks arbitrary-world sailing from scoring)
 * - Per-(region, goal, player) isolation (never collides across multiple regions or goals)
 * - Continuous same-vessel entity UUID (blocks carry-on-foot & re-place cheese)
 * - Anti-teleport / impossible jump detection, min checkpoint interval, route timeout,
 *   finish-zone oscillation lock, and deterministic deduplicated eventIds.
 */
final class BoatRouteTracker {
    record Sample(
            UUID playerId,
            String playerName,
            String worldName,
            double x,
            double y,
            double z,
            boolean survival,
            boolean vanillaBoat,
            boolean blockShip,
            UUID vesselEntityId,
            boolean inWater,
            long nowMs
    ) {
        /** Convenience constructor for vanilla-boat-only samples. */
        Sample(UUID playerId, String playerName, String worldName,
               double x, double y, double z,
               boolean survival, boolean inVanillaBoat, UUID vesselEntityId, boolean inWater, long nowMs) {
            this(playerId, playerName, worldName, x, y, z, survival, inVanillaBoat, false, vesselEntityId, inWater, nowMs);
        }

        boolean isValidVessel(boolean allowBlockShips) {
            return vanillaBoat || (allowBlockShips && blockShip);
        }
    }

    enum StepOutcome {
        IGNORED,
        RESET,
        STARTED,
        CHECKPOINT_ADVANCED,
        COMPLETED
    }

    record StepResult(
            StepOutcome outcome,
            String regionId,
            String goalKey,
            int checkpointIndex,
            int totalCheckpoints,
            String eventId,
            String reason
    ) {
        static StepResult ignored(String regionId, String goalKey, String reason) {
            return new StepResult(StepOutcome.IGNORED, regionId, goalKey, -1, 0, "", reason);
        }
        static StepResult reset(String regionId, String goalKey, String reason) {
            return new StepResult(StepOutcome.RESET, regionId, goalKey, -1, 0, "", reason);
        }
    }

    private static final class ActiveSession {
        UUID vesselEntityId;
        String worldName;
        int lastPassedIndex;
        long startedAtMs;
        long lastCheckpointMs;
        double lastX, lastY, lastZ;
        long lastSampleMs;
    }

    private static final class VoyageSession {
        UUID vesselEntityId;
        int lastChunkX;
        int lastChunkZ;
        double lastX, lastY, lastZ;
    }

    private final Map<String, ActiveSession> sessions = new HashMap<>();
    private final Map<String, VoyageSession> voyageSessions = new HashMap<>();
    private final Map<String, Long> lastCompletedMs = new HashMap<>();
    private final Map<String, Integer> completedRuns = new HashMap<>();
    private final Map<String, Boolean> waitingLeaveFinish = new HashMap<>();

    static final long REPEAT_COOLDOWN_MS = 60_000L;

    private static String sessionKey(String regionId, String goalKey, UUID playerId) {
        return regionId + "|" + goalKey + "|" + playerId;
    }

    synchronized void clearPlayer(UUID playerId) {
        if (playerId == null) return;
        String suffix = "|" + playerId;
        sessions.keySet().removeIf(k -> k.endsWith(suffix));
        voyageSessions.keySet().removeIf(k -> k.endsWith(suffix));
        waitingLeaveFinish.keySet().removeIf(k -> k.endsWith(suffix));
    }

    synchronized void clearRegion(String regionId) {
        if (regionId == null) return;
        String prefix = regionId + "|";
        sessions.keySet().removeIf(k -> k.startsWith(prefix));
        voyageSessions.keySet().removeIf(k -> k.startsWith(prefix));
        waitingLeaveFinish.keySet().removeIf(k -> k.startsWith(prefix));
    }

    synchronized int currentCheckpointIndex(String regionId, String goalKey, UUID playerId) {
        ActiveSession s = sessions.get(sessionKey(regionId, goalKey, playerId));
        return s == null ? -1 : s.lastPassedIndex;
    }

    /**
     * Evaluates one periodic sample against a configured `boat_route` goal.
     */
    synchronized StepResult sample(String regionId, String goalKey, String expectedWorld, BoatRouteSpec spec, Sample s) {
        if (spec == null || spec.checkpoints().size() < 2 || s == null || s.playerId() == null) {
            return StepResult.ignored(regionId, goalKey, "invalid_spec");
        }
        String key = sessionKey(regionId, goalKey, s.playerId());
        ActiveSession active = sessions.get(key);
        List<Checkpoint> cps = spec.checkpoints();
        Checkpoint finishCp = cps.get(cps.size() - 1);

        if (Boolean.TRUE.equals(waitingLeaveFinish.get(key))) {
            if (!finishCp.containsHorizontalAndY(s.x(), s.y(), s.z())) {
                waitingLeaveFinish.remove(key);
            } else {
                return StepResult.ignored(regionId, goalKey, "must_leave_finish_zone");
            }
        }

        if (!s.survival() || !expectedWorld.equals(s.worldName())) {
            if (active != null) {
                sessions.remove(key);
                return StepResult.reset(regionId, goalKey, "left_world_or_not_survival");
            }
            return StepResult.ignored(regionId, goalKey, "ineligible");
        }

        if (!s.isValidVessel(spec.allowBlockShips()) || s.vesselEntityId() == null) {
            String reason = s.blockShip() && !spec.allowBlockShips() ? "blockship_not_allowed" : "dismounted_vessel";
            if (active != null) {
                sessions.remove(key);
                return StepResult.reset(regionId, goalKey, reason);
            }
            return StepResult.ignored(regionId, goalKey, s.blockShip() && !spec.allowBlockShips() ? "blockship_not_allowed" : "not_in_vessel");
        }

        if (spec.requireWater() && !s.inWater()) {
            if (active != null) {
                sessions.remove(key);
                return StepResult.reset(regionId, goalKey, "vessel_not_in_water");
            }
            return StepResult.ignored(regionId, goalKey, "not_in_water");
        }

        if (active != null) {
            if (s.nowMs() < active.startedAtMs || s.nowMs() - active.startedAtMs > spec.routeTimeoutSeconds() * 1000L) {
                sessions.remove(key);
                return StepResult.reset(regionId, goalKey, "route_timeout");
            }
            if (!spec.allowBoatSwap() && !active.vesselEntityId.equals(s.vesselEntityId())) {
                sessions.remove(key);
                return StepResult.reset(regionId, goalKey, "boat_swapped");
            }
            double jump = Math.hypot(s.x() - active.lastX, s.z() - active.lastZ);
            if (jump > spec.maxJumpDistance()) {
                sessions.remove(key);
                return StepResult.reset(regionId, goalKey, "teleport_or_impossible_jump");
            }

            // Enforce corridor scope between current checkpoint and next checkpoint
            int nextIdx = active.lastPassedIndex + 1;
            Checkpoint prevCp = cps.get(active.lastPassedIndex);
            Checkpoint nextCp = cps.get(nextIdx);
            double deviation = distanceToSegment2D(s.x(), s.z(), prevCp.x() + 0.5, prevCp.z() + 0.5, nextCp.x() + 0.5, nextCp.z() + 0.5);
            double allowedCorridor = spec.maxCorridorDeviation() + Math.max(prevCp.radius(), nextCp.radius());
            if (deviation > allowedCorridor) {
                sessions.remove(key);
                return StepResult.reset(regionId, goalKey, "left_route_corridor");
            }

            active.lastX = s.x();
            active.lastY = s.y();
            active.lastZ = s.z();
            active.lastSampleMs = s.nowMs();

            if (!nextCp.containsHorizontalAndY(s.x(), s.y(), s.z())) {
                return StepResult.ignored(regionId, goalKey, "en_route_to_cp_" + nextIdx);
            }
            if (s.nowMs() - active.lastCheckpointMs < spec.minCheckpointIntervalMs()) {
                return StepResult.ignored(regionId, goalKey, "min_checkpoint_interval_not_elapsed");
            }

            active.lastPassedIndex = nextIdx;
            active.lastCheckpointMs = s.nowMs();

            if (nextIdx == cps.size() - 1) {
                sessions.remove(key);
                waitingLeaveFinish.put(key, true);
                lastCompletedMs.put(key, s.nowMs());
                int runNum = completedRuns.merge(key, 1, Integer::sum);
                String eventId = spec.oncePerPlayer()
                        ? "boatroute-" + goalKey + "-" + s.playerId()
                        : "boatroute-" + goalKey + "-" + s.playerId() + "-run" + runNum;
                return new StepResult(StepOutcome.COMPLETED, regionId, goalKey, nextIdx, cps.size(), eventId, "arrived");
            }
            return new StepResult(StepOutcome.CHECKPOINT_ADVANCED, regionId, goalKey, nextIdx, cps.size(), "", "checkpoint_" + nextIdx);
        }

        if (!spec.oncePerPlayer()) {
            long prevDone = lastCompletedMs.getOrDefault(key, Long.MIN_VALUE);
            if (prevDone != Long.MIN_VALUE && s.nowMs() >= prevDone && s.nowMs() - prevDone < REPEAT_COOLDOWN_MS) {
                return StepResult.ignored(regionId, goalKey, "repeat_cooldown");
            }
        }
        Checkpoint startCp = cps.get(0);
        if (!startCp.containsHorizontalAndY(s.x(), s.y(), s.z())) {
            return StepResult.ignored(regionId, goalKey, "not_at_start_checkpoint");
        }
        ActiveSession fresh = new ActiveSession();
        fresh.vesselEntityId = s.vesselEntityId();
        fresh.worldName = s.worldName();
        fresh.lastPassedIndex = 0;
        fresh.startedAtMs = s.nowMs();
        fresh.lastCheckpointMs = s.nowMs();
        fresh.lastX = s.x();
        fresh.lastY = s.y();
        fresh.lastZ = s.z();
        fresh.lastSampleMs = s.nowMs();
        sessions.put(key, fresh);
        return new StepResult(StepOutcome.STARTED, regionId, goalKey, 0, cps.size(), "", "started_at_cp_0");
    }

    /**
     * Evaluates one periodic sample against a bounded supply-route `voyage` goal.
     * Prevents arbitrary-world scoring, BlockShip bypass of `arg: boat`, dry-land/ice sailing,
     * boat-swap carry-across-chunk cheese, teleport jumps, and multi-region map collisions.
     */
    synchronized StepResult sampleVoyage(
            String regionId, String goalKey, Bounds regionBounds, VoyageScope scope, Sample s) {
        if (regionBounds == null || scope == null || s == null || s.playerId() == null) {
            return StepResult.ignored(regionId, goalKey, "invalid_voyage_spec");
        }
        String key = sessionKey(regionId, goalKey, s.playerId());
        VoyageSession prev = voyageSessions.get(key);

        if (!s.survival() || !regionBounds.world().equals(s.worldName())) {
            if (prev != null) {
                voyageSessions.remove(key);
                return StepResult.reset(regionId, goalKey, "left_world_or_not_survival");
            }
            return StepResult.ignored(regionId, goalKey, "ineligible");
        }

        if (!s.isValidVessel(scope.allowBlockShips()) || s.vesselEntityId() == null) {
            String reason = s.blockShip() && !scope.allowBlockShips() ? "blockship_not_allowed" : "dismounted_vessel";
            if (prev != null) {
                voyageSessions.remove(key);
                return StepResult.reset(regionId, goalKey, reason);
            }
            return StepResult.ignored(regionId, goalKey, s.blockShip() && !scope.allowBlockShips() ? "blockship_not_allowed" : "not_in_vessel");
        }

        if (scope.requireWater() && !s.inWater()) {
            if (prev != null) {
                voyageSessions.remove(key);
                return StepResult.reset(regionId, goalKey, "vessel_not_in_water");
            }
            return StepResult.ignored(regionId, goalKey, "not_in_water");
        }

        // Strict supply-route scope check (NEVER score outside configured supply route!)
        if (!scope.contains(regionBounds.world(), regionBounds, s.worldName(), s.x(), s.y(), s.z())) {
            if (prev != null) {
                voyageSessions.remove(key);
                return StepResult.reset(regionId, goalKey, "outside_voyage_route_scope");
            }
            return StepResult.ignored(regionId, goalKey, "outside_voyage_route_scope");
        }

        int cx = ((int) Math.floor(s.x())) >> 4;
        int cz = ((int) Math.floor(s.z())) >> 4;

        if (prev == null) {
            VoyageSession fresh = new VoyageSession();
            fresh.vesselEntityId = s.vesselEntityId();
            fresh.lastChunkX = cx;
            fresh.lastChunkZ = cz;
            fresh.lastX = s.x();
            fresh.lastY = s.y();
            fresh.lastZ = s.z();
            voyageSessions.put(key, fresh);
            return new StepResult(StepOutcome.STARTED, regionId, goalKey, 0, 1, "", "voyage_entered_route");
        }

        if (!scope.allowBoatSwap() && !prev.vesselEntityId.equals(s.vesselEntityId())) {
            voyageSessions.remove(key);
            return StepResult.reset(regionId, goalKey, "boat_swapped");
        }
        double jump = Math.hypot(s.x() - prev.lastX, s.z() - prev.lastZ);
        if (jump > scope.maxJumpDistance()) {
            voyageSessions.remove(key);
            return StepResult.reset(regionId, goalKey, "teleport_or_impossible_jump");
        }

        prev.lastX = s.x();
        prev.lastY = s.y();
        prev.lastZ = s.z();
        if (cx == prev.lastChunkX && cz == prev.lastChunkZ) {
            return StepResult.ignored(regionId, goalKey, "same_chunk");
        }
        prev.lastChunkX = cx;
        prev.lastChunkZ = cz;
        String eventId = "rvoyage-" + goalKey + "-" + cx + "-" + cz;
        return new StepResult(StepOutcome.COMPLETED, regionId, goalKey, 1, 1, eventId, "voyage_chunk_crossed");
    }

    private static double distanceToSegment2D(double px, double pz, double ax, double az, double bx, double bz) {
        double dx = bx - ax;
        double dz = bz - az;
        double lenSq = dx * dx + dz * dz;
        if (lenSq < 1e-9) return Math.hypot(px - ax, pz - az);
        double t = Math.max(0.0, Math.min(1.0, ((px - ax) * dx + (pz - az) * dz) / lenSq));
        double projX = ax + t * dx;
        double projZ = az + t * dz;
        return Math.hypot(px - projX, pz - projZ);
    }
}
