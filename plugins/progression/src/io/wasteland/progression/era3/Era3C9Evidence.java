package io.wasteland.progression.era3;

import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Closed, immutable event/evidence semantics for the pure Era III C9 stage engine.
 *
 * <p>Every record carries only observed facts copied by a future main-thread bridge from real
 * Bukkit/Slimefun events (same contract as the verified C5/C6 slices). No record carries a credit amount
 * or an arbitrary target player; the engine derives the fixed delta (always 1) and, for machine orders,
 * credits ONLY the explicit registered team representative. These records are NOT proof that a native
 * event occurred: that remains the bridge's responsibility, and the pure engine must never expose a
 * "mark as native proof" helper.
 *
 * <p>GUI input, polling ticks, arbitrary external "success" strings and inventory guesses are not part of
 * this contract. A production record must carry the exact native finish event source
 * ({@code AsyncMachineOperationFinishEvent}), the stable native event token, exact copied input/output
 * multisets and real block coordinates.
 */
public final class Era3C9Evidence {
    private Era3C9Evidence() {}

    /** Sealed marker for all action evidence accepted by {@link Era3C9Engine}. */
    public sealed interface Evidence permits NpcInteraction, FacilitySnapshot, MachineFinishSnapshot {}

    /** FancyNpcs identity (exact persisted id + UUID) plus actual NPC/player positions on the primary thread. */
    public record NpcInteraction(
            boolean registeredInNpcManager,
            String npcName,
            String npcId,
            UUID npcUuid,
            String worldName,
            double npcX, double npcY, double npcZ,
            double playerX, double playerY, double playerZ) implements Evidence {
        public NpcInteraction {
            npcName = trim(npcName);
            npcId = trim(npcId);
            worldName = trim(worldName);
        }
    }

    /** One read-only scanned component block with its native energy network identity when applicable. */
    public record FacilityComponent(String machineId, int x, int y, int z, String networkId) {
        public FacilityComponent {
            machineId = upper(machineId);
            networkId = trim(networkId);
        }

        public String blockKey() {
            return x + ":" + y + ":" + z;
        }
    }

    /**
     * One atomic read-only industrial facility snapshot. All listed components must be in the same
     * authorized scope and inside the frozen hub zone; required components are counted by the engine.
     */
    public record FacilitySnapshot(
            String worldName,
            String siteRefId,
            FacilityScope scope,
            List<FacilityComponent> components) implements Evidence {
        public FacilitySnapshot {
            worldName = trim(worldName);
            siteRefId = trim(siteRefId);
            components = components == null ? List.of() : List.copyOf(components);
        }
    }

    /**
     * Observed completed native machine operation copied from {@code AsyncMachineOperationFinishEvent}.
     *
     * <p>{@code machineSlimefunId} must be the exact native Slimefun machine id
     * ({@code ELECTRIC_DUST_WASHER} or {@code ELECTRIC_INGOT_FACTORY}). {@code eventToken} is the stable
     * native operation identity used for persistent ledger deduplication; no player or amount is carried.
     * {@code recipeInputs} / {@code recipeOutputs} are the exact copied item multisets of that completed
     * operation and must match a Root-verified concrete recipe for the exact machine.
     */
    public record MachineFinishSnapshot(
            String worldName,
            int blockX, int blockY, int blockZ,
            String machineSlimefunId,
            String eventSource,
            String eventToken,
            long observedEpochMs,
            List<RecipeItem> recipeInputs,
            List<RecipeItem> recipeOutputs) implements Evidence {

        public MachineFinishSnapshot {
            worldName = trim(worldName);
            machineSlimefunId = upper(machineSlimefunId);
            eventSource = trim(eventSource);
            eventToken = trim(eventToken);
            recipeInputs = recipeInputs == null ? List.of() : List.copyOf(recipeInputs);
            recipeOutputs = recipeOutputs == null ? List.of() : List.copyOf(recipeOutputs);
        }

        public String facilityCoordKey() {
            return worldName + ":" + blockX + ":" + blockY + ":" + blockZ;
        }
    }

    /**
     * Explicit fixed facility/team registration. The native finish event has no operator field, so credit is
     * attributed ONLY to {@code teamRepresentative}; members are validated but never guessed as operators.
     */
    public record TeamFacilityRegistration(
            String worldName,
            int x, int y, int z,
            String machineSlimefunId,
            String teamId,
            UUID teamRepresentative,
            Set<UUID> teamMembers,
            FacilityScope scope) {

        public TeamFacilityRegistration {
            worldName = trim(worldName);
            machineSlimefunId = upper(machineSlimefunId);
            teamId = trim(teamId);
            teamMembers = teamMembers == null
                    ? Set.of()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(teamMembers));
        }

        public String facilityKey() {
            return worldName + ":" + x + ":" + y + ":" + z;
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String upper(String value) {
        return trim(value).toUpperCase(Locale.ROOT);
    }
}
