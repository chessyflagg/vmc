package io.wasteland.progression.era3;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Explicit Root-confirmed QA fixture for every physical site / NPC identity referenced by C9.
 *
 * <p>The canonical source marks {@code TBD_FIELD_SURVEY_ENGINEER_NPC} as {@code TBD_FIELD_SURVEY}
 * (no world/coordinates) and {@code candidate_w1_west_hub} as {@code CANDIDATE_NOT_AUTHORIZED}
 * at wasteland -53/76/34. This fixture therefore requires an explicit {@code rootConfirmed=true},
 * one persisted engineer NPC id + UUID and explicit coordinates. It is a synthetic QA declaration,
 * never proof of a live server NPC/placement; the catalog still requires the hub coordinates to equal
 * the frozen canonical -53/76/34 and the opening gate requires them to equal the frozen C6 hub.
 *
 * <p>Changing this fixture later cannot rewrite an already-opened C9 chapter because the accepted values
 * are bound inside the existing SeasonLedger content snapshot.
 */
public record Era3C9SiteFixture(
        String worldName,
        boolean rootConfirmed,
        String engineerNpcId,
        UUID engineerNpcUuid,
        double engineerX,
        double engineerY,
        double engineerZ,
        double hubX,
        double hubY,
        double hubZ) {

    private static final Pattern WORLD_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern NPC_ID_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final double MAX_COORD = 30_000_000.0;

    public Era3C9SiteFixture {
        worldName = worldName == null ? "" : worldName.trim();
        engineerNpcId = engineerNpcId == null ? "" : engineerNpcId.trim();
        if (!Era3C9Models.REQUIRED_WORLD.equals(worldName) || !WORLD_RE.matcher(worldName).matches()) {
            throw new IllegalArgumentException("C9 fixture world must be " + Era3C9Models.REQUIRED_WORLD);
        }
        if (!rootConfirmed) {
            throw new IllegalArgumentException("C9 fixture requires explicit Root confirmation (rootConfirmed=true)");
        }
        if (!NPC_ID_RE.matcher(engineerNpcId).matches()) {
            throw new IllegalArgumentException("C9 fixture requires an explicit valid persisted engineer NPC id");
        }
        if (engineerNpcUuid == null) {
            throw new IllegalArgumentException("C9 fixture requires an explicit persisted engineer NPC UUID");
        }
        requireFinite("engineerX", engineerX);
        requireFinite("engineerY", engineerY);
        requireFinite("engineerZ", engineerZ);
        requireFinite("hubX", hubX);
        requireFinite("hubY", hubY);
        requireFinite("hubZ", hubZ);
    }

    private static void requireFinite(String name, double value) {
        if (!Double.isFinite(value) || Math.abs(value) > MAX_COORD) {
            throw new IllegalArgumentException("C9 fixture coordinate invalid: " + name + "=" + value);
        }
    }

    public static Era3C9SiteFixture of(
            String worldName,
            String engineerNpcId,
            UUID engineerNpcUuid,
            double engineerX, double engineerY, double engineerZ,
            double hubX, double hubY, double hubZ) {
        return new Era3C9SiteFixture(worldName, true, engineerNpcId, engineerNpcUuid,
                engineerX, engineerY, engineerZ, hubX, hubY, hubZ);
    }
}
