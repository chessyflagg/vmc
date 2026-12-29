package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Closed, immutable event/evidence semantics for the pure Era II C6 stage engine.
 *
 * <p>Every record carries only observed facts copied by a future main-thread bridge from real
 * Bukkit/Slimefun events. None carries a credit amount or an arbitrary target player; the engine derives the
 * fixed delta (always 1) and, for machine orders, the credited player exclusively from the explicit registered
 * team representative. These records are NOT proof that a native event occurred: that remains the bridge's
 * responsibility, and the pure engine must never expose a "mark as native proof" helper.
 */
public final class Era2C6Evidence {
    private Era2C6Evidence() {}

    /** Sealed marker for all action evidence accepted by {@link Era2C6Engine}. */
    public sealed interface Evidence
            permits NpcInteraction, SiteVisit, FacilitySnapshot, CoalBurnOperation,
                    LanternPlacement, LanternRemoval, SignoffSnapshot, CombatKill {
    }

    public enum KillOrigin {
        NATURAL,
        DEFENSE_EVENT
    }

    /** FancyNpcs identity plus actual NPC/player positions observed on the primary thread. */
    public record NpcInteraction(
            boolean registeredInNpcManager,
            String npcName,
            String npcId,
            String worldName,
            double npcX, double npcY, double npcZ,
            double playerX, double playerY, double playerZ) implements Evidence {
        public NpcInteraction {
            npcName = trim(npcName);
            npcId = trim(npcId);
            worldName = trim(worldName);
        }
    }

    /** Walk-in site evidence for the C4 signal terminal; no coupon/teleport shortcut is accepted. */
    public record SiteVisit(
            String worldName,
            double playerX, double playerY, double playerZ,
            boolean usedCoordCoupon,
            boolean chunkLoaded,
            boolean visibleOrC4Unlocked,
            long observedEpochMs) implements Evidence {
        public SiteVisit {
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
     * One atomic read-only facility snapshot. All listed components must be in the same authorized scope and
     * inside the frozen hub zone; required components/counts are counted by the engine, never supplied as counts.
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
     * Observed completed native coal-generator operation. {@code operationId} is the stable identity of the
     * real native operation used for persistent ledger deduplication; no player or amount is carried.
     */
    public record CoalBurnOperation(
            String worldName,
            int blockX, int blockY, int blockZ,
            String machineId,
            String eventSource,
            String operationId,
            String fuelItemId,
            long observedEpochMs) implements Evidence {
        public CoalBurnOperation {
            worldName = trim(worldName);
            machineId = upper(machineId);
            eventSource = trim(eventSource);
            operationId = trim(operationId);
            fuelItemId = upper(fuelItemId);
        }

        public String facilityCoordKey() {
            return worldName + ":" + blockX + ":" + blockY + ":" + blockZ;
        }
    }

    /**
     * Explicit fixed facility/team registration. The native finish event has no operator field, so credit is
     * attributed ONLY to {@code teamRepresentative}; members are validated but never guessed as operators.
     */
    public record CoalFacilityRegistration(
            String worldName,
            int x, int y, int z,
            String machineId,
            String teamId,
            UUID teamRepresentative,
            Set<UUID> teamMembers,
            FacilityScope scope) {
        public CoalFacilityRegistration {
            worldName = trim(worldName);
            machineId = upper(machineId);
            teamId = trim(teamId);
            teamMembers = teamMembers == null
                    ? Set.of()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(teamMembers));
        }

        public String facilityKey() {
            return worldName + ":" + x + ":" + y + ":" + z;
        }
    }

    /** A real block-place event for a lantern; the engine derives the unique-position receipt itself. */
    public record LanternPlacement(String worldName, int x, int y, int z, String itemId) implements Evidence {
        public LanternPlacement {
            worldName = trim(worldName);
            itemId = upper(itemId);
        }
    }

    /** A real block-break event for a lantern. Removal never refunds or resets ledger progress. */
    public record LanternRemoval(String worldName, int x, int y, int z, String itemId) implements Evidence {
        public LanternRemoval {
            worldName = trim(worldName);
            itemId = upper(itemId);
        }
    }

    /** One lantern actually present at sign-off (scanned read-only on the primary thread). */
    public record LanternPresence(String blockId, int x, int y, int z) {
        public LanternPresence {
            blockId = upper(blockId);
        }

        public String positionKey() {
            return x + ":" + y + ":" + z;
        }
    }

    /**
     * Fresh sign-off evidence: real hub facility still present and actual lantern blocks still present at the
     * registered positions. The engine re-checks these against the current ledger placement receipts.
     */
    public record SignoffSnapshot(
            String worldName,
            FacilitySnapshot facility,
            List<LanternPresence> presentLanterns) implements Evidence {
        public SignoffSnapshot {
            worldName = trim(worldName);
            presentLanterns = presentLanterns == null ? List.of() : List.copyOf(presentLanterns);
        }
    }

    /**
     * Valid-combat-kill evidence. Death cause is checked against direct player causes and automated causes;
     * defense-event mobs are explicit origin; recent player damage ratio uses basis points (0..10000).
     */
    public record CombatKill(
            String rawEventId,
            String worldName,
            String victimType,
            String deathCause,
            long lastPlayerDamageEpochMs,
            int playerDamageBasisPoints,
            KillOrigin origin,
            long observedEpochMs) implements Evidence {
        public CombatKill {
            rawEventId = trim(rawEventId);
            worldName = trim(worldName);
            victimType = upper(victimType);
            deathCause = upper(deathCause);
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String upper(String value) {
        return trim(value).toUpperCase(Locale.ROOT);
    }
}
