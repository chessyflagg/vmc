package io.wasteland.progression.era2;

import java.util.regex.Pattern;

/**
 * Root-injected synthetic QA fixture for every physical site referenced by C6.
 *
 * <p>The unique site refs in the real chapter 6 content are exactly:
 * <ul>
 *   <li>{@code TBD_FIELD_SURVEY_ENGINEER_NPC} (unresolved engineer NPC, also used by C5);</li>
 *   <li>{@code candidate_w1_west_hub} (west hub / C5 workshop ref, unauthorized candidate);</li>
 *   <li>{@code npc_signal_terminal} (already opened C4 signal station terminal).</li>
 * </ul>
 * Candidate TBD/candidate coordinates are NEVER read into the frozen payload. Root must explicitly inject one
 * primary world, one exact FancyNpcs engineer ID and all three concrete coordinate triples here. Changing a
 * fixture later cannot rewrite an already opened C6 chapter because the coordinates are bound inside the
 * existing ledger content snapshot.
 */
public record Era2C6SiteFixture(
        String worldName,
        String engineerNpcId,
        double engineerX,
        double engineerY,
        double engineerZ,
        double hubX,
        double hubY,
        double hubZ,
        double terminalX,
        double terminalY,
        double terminalZ) {

    private static final Pattern WORLD_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final Pattern NPC_ID_RE = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final double MAX_COORD = 30_000_000.0;

    public Era2C6SiteFixture {
        worldName = worldName == null ? "" : worldName.trim();
        engineerNpcId = engineerNpcId == null ? "" : engineerNpcId.trim();
        if (!Era2C6Models.REQUIRED_WORLD.equals(worldName) || !WORLD_RE.matcher(worldName).matches()) {
            throw new IllegalArgumentException("C6 fixture world must be " + Era2C6Models.REQUIRED_WORLD);
        }
        if (!NPC_ID_RE.matcher(engineerNpcId).matches()) {
            throw new IllegalArgumentException("C6 fixture requires an explicit valid engineer Npcs ID");
        }
        requireFinite("engineerX", engineerX);
        requireFinite("engineerY", engineerY);
        requireFinite("engineerZ", engineerZ);
        requireFinite("hubX", hubX);
        requireFinite("hubY", hubY);
        requireFinite("hubZ", hubZ);
        requireFinite("terminalX", terminalX);
        requireFinite("terminalY", terminalY);
        requireFinite("terminalZ", terminalZ);
    }

    private static void requireFinite(String name, double value) {
        if (!Double.isFinite(value) || Math.abs(value) > MAX_COORD) {
            throw new IllegalArgumentException("C6 fixture coordinate invalid: " + name + "=" + value);
        }
    }

    public static Era2C6SiteFixture of(
            String worldName,
            String engineerNpcId,
            double engineerX, double engineerY, double engineerZ,
            double hubX, double hubY, double hubZ,
            double terminalX, double terminalY, double terminalZ) {
        return new Era2C6SiteFixture(worldName, engineerNpcId,
                engineerX, engineerY, engineerZ,
                hubX, hubY, hubZ,
                terminalX, terminalY, terminalZ);
    }
}
