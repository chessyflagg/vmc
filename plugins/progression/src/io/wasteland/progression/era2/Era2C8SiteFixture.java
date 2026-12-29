package io.wasteland.progression.era2;

import io.wasteland.progression.era2.Era2C8Models.C8Checkpoint;
import io.wasteland.progression.era2.Era2C8Models.C8VoyageBounds;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Explicit Root-confirmed QA fixture for every physical site / identity referenced by C8.
 *
 * <p>The canonical source marks {@code p1_boat_route_5cp} as {@code CANDIDATE_NOT_AUTHORIZED}
 * ("待水面与隔离复验") and {@code p1_generator_slot_39_72_36} as a read-only landmark. This fixture
 * therefore requires an explicit {@code rootConfirmed=true} plus explicit checkpoints, voyage box,
 * generator slot and terminal NPC identity. It is a synthetic QA declaration, never proof of a live
 * survey; the catalog still requires every value to match the frozen canonical source exactly.
 * Changing this fixture later cannot rewrite an already-opened C8 chapter because the accepted
 * values are bound inside the existing SeasonLedger content snapshot.
 */
public record Era2C8SiteFixture(
        String worldName,
        boolean rootConfirmed,
        String terminalNpcId,
        UUID terminalNpcUuid,
        String terminalNpcRole,
        double terminalX,
        double terminalY,
        double terminalZ,
        List<C8Checkpoint> routeCheckpoints,
        C8VoyageBounds voyageBounds,
        int generatorX,
        int generatorY,
        int generatorZ) {

    private static final Pattern WORLD_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern NPC_ID_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final double MAX_COORD = 30_000_000.0;

    public Era2C8SiteFixture {
        worldName = worldName == null ? "" : worldName.trim();
        terminalNpcId = terminalNpcId == null ? "" : terminalNpcId.trim();
        terminalNpcRole = terminalNpcRole == null ? "" : terminalNpcRole.trim();
        if (!Era2C8Models.REQUIRED_WORLD.equals(worldName) || !WORLD_RE.matcher(worldName).matches()) {
            throw new IllegalArgumentException("C8 fixture world must be " + Era2C8Models.REQUIRED_WORLD);
        }
        if (!rootConfirmed) {
            throw new IllegalArgumentException("C8 fixture requires explicit Root confirmation (rootConfirmed=true)");
        }
        if (!NPC_ID_RE.matcher(terminalNpcId).matches()) {
            throw new IllegalArgumentException("C8 fixture requires an explicit valid terminal Npcs ID");
        }
        if (terminalNpcUuid == null) {
            throw new IllegalArgumentException("C8 fixture requires an explicit confirmed terminal NPC UUID");
        }
        if (!Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL.equals(terminalNpcRole)) {
            throw new IllegalArgumentException("C8 fixture terminal NPC role must be "
                    + Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL);
        }
        requireFinite("terminalX", terminalX);
        requireFinite("terminalY", terminalY);
        requireFinite("terminalZ", terminalZ);
        if (routeCheckpoints == null || routeCheckpoints.size() != Era2C8Models.ROUTE_CHECKPOINTS.size()) {
            throw new IllegalArgumentException("C8 fixture requires exactly "
                    + Era2C8Models.ROUTE_CHECKPOINTS.size() + " confirmed route checkpoints");
        }
        for (int i = 0; i < routeCheckpoints.size(); i++) {
            C8Checkpoint cp = routeCheckpoints.get(i);
            if (cp == null || cp.index() != i || cp.r() <= 0
                    || Math.abs((long) cp.x()) > MAX_COORD
                    || Math.abs((long) cp.y()) > MAX_COORD
                    || Math.abs((long) cp.z()) > MAX_COORD) {
                throw new IllegalArgumentException("C8 fixture route checkpoint invalid at index " + i);
            }
        }
        routeCheckpoints = List.copyOf(routeCheckpoints);
        if (voyageBounds == null
                || voyageBounds.minX() > voyageBounds.maxX()
                || voyageBounds.minZ() > voyageBounds.maxZ()
                || voyageBounds.minY() > voyageBounds.maxY()) {
            throw new IllegalArgumentException("C8 fixture voyage bounds invalid");
        }
        if (Math.abs((long) generatorX) > MAX_COORD
                || Math.abs((long) generatorY) > MAX_COORD
                || Math.abs((long) generatorZ) > MAX_COORD) {
            throw new IllegalArgumentException("C8 fixture generator slot coordinate invalid");
        }
    }

    private static void requireFinite(String name, double value) {
        if (!Double.isFinite(value) || Math.abs(value) > MAX_COORD) {
            throw new IllegalArgumentException("C8 fixture coordinate invalid: " + name + "=" + value);
        }
    }
}
