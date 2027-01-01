package io.wasteland.progression;

import io.wasteland.progression.RegionPlan.BlockPos;
import io.wasteland.progression.RegionPlan.BoatRouteSpec;
import io.wasteland.progression.RegionPlan.Bounds;
import io.wasteland.progression.RegionPlan.Checkpoint;
import io.wasteland.progression.RegionPlan.VoyageScope;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.Optional;

/**
 * Thin public adapter around the already-verified P1 {@link BoatRouteTracker}.
 *
 * <p>This class exists only because {@code BoatRouteTracker} and its {@code RegionPlan} value types
 * are package-private in {@code io.wasteland.progression}. It introduces no second route tracker,
 * no second ledger and no independent scoring rule: every sample is evaluated by the real
 * {@code BoatRouteTracker.sample(...)} / {@code sampleVoyage(...)} implementation and the returned
 * event id is the real tracker event id.
 */
public final class Era2C8RouteBridge {
    public enum Outcome {
        IGNORED,
        RESET,
        STARTED,
        CHECKPOINT_ADVANCED,
        COMPLETED
    }

    /** Public copy of the primitive facts in {@code BoatRouteTracker.Sample}. */
    public record RouteSample(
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
            long nowMs) {}

    /** Public copy of the real tracker step result (no scoring or credit decision is made here). */
    public record Step(
            Outcome outcome,
            int checkpointIndex,
            int totalCheckpoints,
            String eventId,
            String reason) {
        static Step ignored(String reason) {
            return new Step(Outcome.IGNORED, -1, 0, "", reason == null ? "" : reason);
        }
    }

    /** Public checkpoint input converted to the package-private {@code RegionPlan.Checkpoint}. */
    public record CheckpointInput(int x, int y, int z, int radius) {}

    private final BoatRouteTracker tracker = new BoatRouteTracker();
    private final String regionId;
    private final String routeGoalKey;
    private final String voyageGoalKey;
    private final String expectedWorld;
    private final BoatRouteSpec routeSpec;
    private final VoyageScope voyageScope;
    private final Bounds regionBounds;

    public Era2C8RouteBridge(
            String regionId,
            String routeGoalKey,
            String voyageGoalKey,
            String expectedWorld,
            List<CheckpointInput> checkpoints,
            boolean ordered,
            boolean requireWater,
            boolean allowBlockShips,
            boolean allowBoatSwap,
            boolean oncePerPlayer,
            int routeTimeoutSeconds,
            long minCheckpointIntervalMs,
            double maxJumpDistance,
            double maxCorridorDeviation,
            int discoverRadius,
            int activeRadius,
            int safeRadius,
            int centerX,
            int centerY,
            int centerZ,
            int minX,
            int maxX,
            int minZ,
            int maxZ,
            int minY,
            int maxY) {
        this.regionId = Objects.requireNonNull(regionId, "regionId");
        this.routeGoalKey = Objects.requireNonNull(routeGoalKey, "routeGoalKey");
        this.voyageGoalKey = Objects.requireNonNull(voyageGoalKey, "voyageGoalKey");
        this.expectedWorld = Objects.requireNonNull(expectedWorld, "expectedWorld");
        if (checkpoints == null || checkpoints.size() < 2) {
            throw new IllegalArgumentException("C8 route requires at least two checkpoints");
        }
        List<Checkpoint> cps = new ArrayList<>(checkpoints.size());
        for (CheckpointInput cp : checkpoints) {
            if (cp == null || cp.radius() <= 0) throw new IllegalArgumentException("invalid route checkpoint");
            cps.add(new Checkpoint(cp.x(), cp.y(), cp.z(), cp.radius()));
        }
        this.routeSpec = new BoatRouteSpec(
                List.copyOf(cps), ordered, requireWater, allowBlockShips, allowBoatSwap,
                oncePerPlayer, routeTimeoutSeconds, minCheckpointIntervalMs,
                maxJumpDistance, maxCorridorDeviation);
        this.voyageScope = new VoyageScope(
                allowBlockShips, requireWater, allowBoatSwap, maxJumpDistance,
                false, null, 0,
                minX, maxX, minZ, maxZ, minY, maxY);
        this.regionBounds = new Bounds(
                expectedWorld,
                new BlockPos(centerX, centerY, centerZ),
                discoverRadius, activeRadius, safeRadius,
                false, List.of(), List.of());
    }

    /** Evaluates one sample through the real {@code BoatRouteTracker.sample}. */
    public synchronized Step sampleRoute(RouteSample sample) {
        if (sample == null) return Step.ignored("invalid_sample");
        BoatRouteTracker.StepResult r = tracker.sample(
                regionId, routeGoalKey, expectedWorld, routeSpec, toTrackerSample(sample));
        return convert(r);
    }

    /** Evaluates one sample through the real {@code BoatRouteTracker.sampleVoyage}. */
    public synchronized Step sampleVoyage(RouteSample sample) {
        if (sample == null) return Step.ignored("invalid_sample");
        BoatRouteTracker.StepResult r = tracker.sampleVoyage(
                regionId, voyageGoalKey, regionBounds, voyageScope, toTrackerSample(sample));
        return convert(r);
    }

    /** Main-thread bridge hook: disconnect/reconnect/teleport/dismount clears all partial sessions. */
    public synchronized void clearPlayer(UUID playerId) {
        tracker.clearPlayer(playerId);
    }

    public synchronized void clearAll() {
        tracker.clearRegion(regionId);
    }

    public synchronized int currentRouteCheckpointIndex(UUID playerId) {
        return tracker.currentCheckpointIndex(regionId, routeGoalKey, playerId);
    }

    public synchronized Optional<CheckpointInput> nextCheckpoint(UUID playerId){
        int index=currentRouteCheckpointIndex(playerId)+1;
        if(index<0||index>=routeSpec.checkpoints().size())return Optional.empty();
        var c=routeSpec.checkpoints().get(index);
        return Optional.of(new CheckpointInput(c.x(),c.y(),c.z(),c.radius()));
    }
    private static BoatRouteTracker.Sample toTrackerSample(RouteSample s) {
        return new BoatRouteTracker.Sample(
                s.playerId(), s.playerName(), s.worldName(),
                s.x(), s.y(), s.z(),
                s.survival(), s.vanillaBoat(), s.blockShip(),
                s.vesselEntityId(), s.inWater(), s.nowMs());
    }

    private static Step convert(BoatRouteTracker.StepResult r) {
        if (r == null) return Step.ignored("no_tracker_result");
        Outcome outcome = switch (r.outcome()) {
            case IGNORED -> Outcome.IGNORED;
            case RESET -> Outcome.RESET;
            case STARTED -> Outcome.STARTED;
            case CHECKPOINT_ADVANCED -> Outcome.CHECKPOINT_ADVANCED;
            case COMPLETED -> Outcome.COMPLETED;
        };
        return new Step(outcome, r.checkpointIndex(), r.totalCheckpoints(),
                r.eventId() == null ? "" : r.eventId(),
                r.reason() == null ? "" : r.reason());
    }
}
