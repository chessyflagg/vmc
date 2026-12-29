package io.wasteland.progression.era2;

import java.util.regex.Pattern;

/**
 * Root-injected synthetic fixture for the two unresolved C5 field sites.
 *
 * <p>{@code TBD_FIELD_SURVEY_ENGINEER_NPC} and {@code candidate_w1_west_hub} must never be treated as
 * real coordinates from the candidate JSON. Root supplies one concrete world, one exact FancyNpcs ID and
 * two concrete coordinate triples. The factory is used only in the isolated QA synthetic flow and is
 * frozen into the C5 chapter binding; changing it later cannot rewrite an already opened chapter.
 */
public record Era2C5SiteFixture(
        String worldName,
        String engineerNpcId,
        double engineerX,
        double engineerY,
        double engineerZ,
        double workshopX,
        double workshopY,
        double workshopZ) {

    private static final Pattern WORLD_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern NPC_ID_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final double MAX_COORD = 30_000_000.0;

    public Era2C5SiteFixture {
        worldName = worldName == null ? "" : worldName.trim();
        engineerNpcId = engineerNpcId == null ? "" : engineerNpcId.trim();
        if (!Era2C5Models.REQUIRED_WORLD.equals(worldName) || !WORLD_RE.matcher(worldName).matches()) {
            throw new IllegalArgumentException("C5 fixture world must be " + Era2C5Models.REQUIRED_WORLD);
        }
        if (!NPC_ID_RE.matcher(engineerNpcId).matches()) {
            throw new IllegalArgumentException("C5 fixture requires an explicit valid engineer Npcs ID");
        }
        requireFinite("engineerX", engineerX);
        requireFinite("engineerY", engineerY);
        requireFinite("engineerZ", engineerZ);
        requireFinite("workshopX", workshopX);
        requireFinite("workshopY", workshopY);
        requireFinite("workshopZ", workshopZ);
    }

    private static void requireFinite(String name, double value) {
        if (!Double.isFinite(value) || Math.abs(value) > MAX_COORD) {
            throw new IllegalArgumentException("C5 fixture coordinate invalid: " + name + "=" + value);
        }
    }

    public static Era2C5SiteFixture of(
            String worldName,
            String engineerNpcId,
            double engineerX, double engineerY, double engineerZ,
            double workshopX, double workshopY, double workshopZ) {
        return new Era2C5SiteFixture(worldName, engineerNpcId,
                engineerX, engineerY, engineerZ,
                workshopX, workshopY, workshopZ);
    }
}
