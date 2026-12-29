package io.wasteland.progression.era2;

import java.util.Locale;
import java.util.UUID;

/**
 * Closed evidence semantics for the pure C8 engine.
 *
 * <p>The engine never accepts a caller-supplied "state string" or arbitrary "success" token as
 * authorization. P1 state is read directly from the real {@code RegionQueryService}; defense is
 * checked through the real {@code SeasonDefenseReceipt} plus the Root-owned
 * {@code Era1C4Engine.DefenseReceiptAuthority}; the generator slot is queried through the explicit
 * read-only {@link GeneratorSlotReader}. The NPC record below carries only observed FancyNpcs /
 * player facts from the future main-thread bridge (same contract as C6/C7); it is not by itself
 * proof of a live interaction.
 */
public final class Era2C8Evidence {
    private Era2C8Evidence() {}

    /** FancyNpcs identity (exact id + UUID + role) plus observed NPC/player positions. */
    public record NpcInteraction(
            boolean registeredInNpcManager,
            String npcName,
            String npcId,
            UUID npcUuid,
            String npcRole,
            String worldName,
            double npcX, double npcY, double npcZ,
            double playerX, double playerY, double playerZ) {
        public NpcInteraction {
            npcName = trim(npcName);
            npcId = trim(npcId);
            npcRole = upper(npcRole);
            worldName = trim(worldName);
        }
    }

    /**
     * One atomic read-only observation of the frozen P1 generator install slot. The future bridge
     * must construct this from an already-loaded chunk/block and the real Slimefun machine registry;
     * it must never write, reset, rebuild or force-load the old_signal_station region.
     */
    public record GeneratorSlotReading(
            String worldName,
            int x,
            int y,
            int z,
            boolean chunkLoaded,
            boolean slimefunRegistered,
            String slimefunMachineId,
            long observedEpochMs) {
        public GeneratorSlotReading {
            worldName = trim(worldName);
            slimefunMachineId = upper(slimefunMachineId);
        }

        public boolean matchesFrozenSlot(String expectedWorld, int expectedX, int expectedY, int expectedZ) {
            return expectedWorld != null && expectedWorld.equals(worldName)
                    && x == expectedX && y == expectedY && z == expectedZ;
        }
    }

    /** Root/bridge read-only probe for the existing native Slimefun generator in the frozen slot. */
    @FunctionalInterface
    public interface GeneratorSlotReader {
        GeneratorSlotReading readSlot(String worldName, int x, int y, int z);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String upper(String value) {
        return trim(value).toUpperCase(Locale.ROOT);
    }
}
