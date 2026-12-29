package io.wasteland.progression.era2;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Root-injected explicit QA fixture for every physical site and NPC referenced by C7.
 *
 * <p>The unique site refs in the canonical chapter 7 content are exactly:
 * <ul>
 *   <li>{@code TBD_FIELD_SURVEY_MEDIC_NPC} (unresolved MEDIC NPC; requires confirmed field coordinates and UUID);</li>
 *   <li>{@code candidate_w1_west_hub} (candidate west hub; coordinates must match the already frozen C6 hub site);</li>
 *   <li>{@code landmark_p1_east_camp_a} (existing C4 read-only landmark at wasteland 59/62/43).</li>
 * </ul>
 * Candidate TBD/candidate coordinates are NEVER read into the frozen payload. Root must explicitly inject one
 * primary world, one exact FancyNpcs medic ID + UUID and all three concrete coordinate triples here. Changing a
 * fixture later cannot rewrite an already opened C7 chapter because the coordinates are bound inside the
 * existing ledger content snapshot. This is a synthetic QA fixture, never proof of live server placement.
 */
public record Era2C7SiteFixture(
        String worldName,
        String medicNpcId,
        UUID medicNpcUuid,
        double medicX,
        double medicY,
        double medicZ,
        double hubX,
        double hubY,
        double hubZ,
        double eastCampX,
        double eastCampY,
        double eastCampZ) {

    private static final Pattern WORLD_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern NPC_ID_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final double MAX_COORD = 30_000_000.0;

    public Era2C7SiteFixture {
        worldName = worldName == null ? "" : worldName.trim();
        medicNpcId = medicNpcId == null ? "" : medicNpcId.trim();
        if (!Era2C7Models.REQUIRED_WORLD.equals(worldName) || !WORLD_RE.matcher(worldName).matches()) {
            throw new IllegalArgumentException("C7 fixture world must be " + Era2C7Models.REQUIRED_WORLD);
        }
        if (!NPC_ID_RE.matcher(medicNpcId).matches()) {
            throw new IllegalArgumentException("C7 fixture requires an explicit valid medic Npcs ID");
        }
        if (medicNpcUuid == null) {
            throw new IllegalArgumentException("C7 fixture requires an explicit confirmed medic NPC UUID");
        }
        requireFinite("medicX", medicX);
        requireFinite("medicY", medicY);
        requireFinite("medicZ", medicZ);
        requireFinite("hubX", hubX);
        requireFinite("hubY", hubY);
        requireFinite("hubZ", hubZ);
        requireFinite("eastCampX", eastCampX);
        requireFinite("eastCampY", eastCampY);
        requireFinite("eastCampZ", eastCampZ);
    }

    private static void requireFinite(String name, double value) {
        if (!Double.isFinite(value) || Math.abs(value) > MAX_COORD) {
            throw new IllegalArgumentException("C7 fixture coordinate invalid: " + name + "=" + value);
        }
    }

    public static Era2C7SiteFixture of(
            String worldName,
            String medicNpcId,
            UUID medicNpcUuid,
            double medicX, double medicY, double medicZ,
            double hubX, double hubY, double hubZ,
            double eastCampX, double eastCampY, double eastCampZ) {
        return new Era2C7SiteFixture(worldName, medicNpcId, medicNpcUuid,
                medicX, medicY, medicZ,
                hubX, hubY, hubZ,
                eastCampX, eastCampY, eastCampZ);
    }
}
