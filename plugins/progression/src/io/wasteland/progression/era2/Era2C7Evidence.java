package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C3Engine;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Closed, immutable event/evidence semantics for the pure Era II C7 stage engine.
 *
 * <p>Every record carries only observed facts copied by a future main-thread bridge from real
 * Bukkit/Slimefun/xApocalypse events. None carries a credit amount or an arbitrary target player; the engine
 * derives the fixed delta (always 1 for observations, 16 for medical, 3 for hybrid kills) and credits only the
 * explicit acting player. These records are NOT proof that a native event occurred: that remains the bridge's
 * responsibility, and the pure engine never exposes a "mark as native proof" helper.
 */
public final class Era2C7Evidence {
    private Era2C7Evidence() {}

    /** Sealed marker for all action evidence accepted by {@link Era2C7Engine}. */
    public sealed interface Evidence
            permits NpcInteraction, SiteVisit, FacilitySnapshot, MedicalUse, CombatKill, SignoffSnapshot {
    }

    /** FancyNpcs identity (exact id + UUID + role) plus actual NPC/player positions observed on main thread. */
    public record NpcInteraction(
            boolean registeredInNpcManager,
            String npcName,
            String npcId,
            UUID npcUuid,
            String npcRole,
            String worldName,
            double npcX, double npcY, double npcZ,
            double playerX, double playerY, double playerZ) implements Evidence {
        public NpcInteraction {
            npcName = trim(npcName);
            npcId = trim(npcId);
            npcRole = upper(npcRole);
            worldName = trim(worldName);
        }
    }

    /**
     * Natural-walk site evidence for the existing C4 East Camp A landmark. Coordinate coupons, teleport and
     * reconnect shortcuts are explicit observed facts rejected by the engine; no coupon/teleport shortcut is
     * accepted. The engine additionally keeps per-player teleport/reconnect arrival guards.
     */
    public record SiteVisit(
            String worldName,
            double playerX, double playerY, double playerZ,
            boolean usedCoordCoupon,
            boolean teleportOrReconnectShortcut,
            boolean naturalWalkObserved,
            boolean chunkLoaded,
            long observedEpochMs) implements Evidence {
        public SiteVisit {
            worldName = trim(worldName);
        }
    }

    /** One read-only scanned vanilla block with its exact world position. */
    public record FacilityBlock(String blockId, int x, int y, int z) {
        public FacilityBlock {
            blockId = upper(blockId);
        }

        public String blockKey() {
            return x + ":" + y + ":" + z;
        }
    }

    /**
     * One atomic read-only facility snapshot. All listed vanilla blocks must be in the same authorized scope
     * and inside the frozen hub zone; required vanilla block counts are counted by the engine, never supplied
     * as counts. Existing facility verification is allowed, so no placement receipt is required.
     */
    public record FacilitySnapshot(
            String worldName,
            String siteRefId,
            FacilityScope scope,
            List<FacilityBlock> blocks) implements Evidence {
        public FacilitySnapshot {
            worldName = trim(worldName);
            siteRefId = trim(siteRefId);
            blocks = blocks == null ? List.of() : List.copyOf(blocks);
        }
    }

    /**
     * Native before/after snapshot of one medicine use. {@code infectionObservable=false} means the
     * InfectionManager read FAILED and infected/remainingSeconds are unknown (never treated as healthy).
     * {@code selfHarmOrForcedInfection=true} marks deliberate self-harm/forced infection and is excluded.
     */
    public record MedicalUse(
            String medicineId,
            int handAmount,
            boolean infected,
            long remainingSeconds,
            boolean infectionObservable,
            boolean selfHarmOrForcedInfection) implements Evidence {
        public MedicalUse {
            medicineId = trim(medicineId);
        }

        public MedicalUse(String medicineId, int handAmount, boolean infected, long remainingSeconds,
                          boolean infectionObservable) {
            this(medicineId, handAmount, infected, remainingSeconds, infectionObservable, false);
        }

        public MedicalUse(String medicineId, int handAmount, boolean infected, long remainingSeconds) {
            this(medicineId, handAmount, infected, remainingSeconds, true, false);
        }

        public static MedicalUse unobservable(String medicineId, int handAmount) {
            return new MedicalUse(medicineId, handAmount, false, 0L, false, false);
        }

        public static MedicalUse selfHarm(String medicineId, int handAmount, boolean infected, long remainingSeconds) {
            return new MedicalUse(medicineId, handAmount, infected, remainingSeconds, true, true);
        }

        public Era1C3Engine.MedicalUseSnapshot toC3Snapshot() {
            return new Era1C3Engine.MedicalUseSnapshot(
                    medicineId, handAmount, infected, remainingSeconds, infectionObservable);
        }
    }

    public enum KillOrigin {
        NATURAL,
        DEFENSE_EVENT,
        SPAWNER_FARM
    }

    /**
     * Valid-combat-kill evidence. Death cause is checked against direct player causes and automated causes;
     * defense-event / spawner-farm origins and turned/unmanaged zombies are explicit observed facts rejected by
     * the engine. Recent player damage ratio uses basis points (0..10000). {@code zombieVariant} is only used by
     * the optional NURSE/SPITTER/FROST sample goal; no blood-moon field is required or checked.
     */
    public record CombatKill(
            String rawEventId,
            String worldName,
            String victimType,
            String zombieVariant,
            String deathCause,
            long lastPlayerDamageEpochMs,
            int playerDamageBasisPoints,
            KillOrigin origin,
            boolean managedZombie,
            boolean turnedZombie,
            long observedEpochMs) implements Evidence {
        public CombatKill {
            rawEventId = trim(rawEventId);
            worldName = trim(worldName);
            victimType = upper(victimType);
            zombieVariant = upper(zombieVariant);
            deathCause = upper(deathCause);
        }

        public CombatKill(String rawEventId, String worldName, String victimType, String deathCause,
                          long lastPlayerDamageEpochMs, int playerDamageBasisPoints, KillOrigin origin,
                          boolean managedZombie, boolean turnedZombie, long observedEpochMs) {
            this(rawEventId, worldName, victimType, "", deathCause, lastPlayerDamageEpochMs,
                    playerDamageBasisPoints, origin, managedZombie, turnedZombie, observedEpochMs);
        }
    }

    /**
     * Fresh sign-off evidence: the real medic station facility still present and valid at sign-off. The engine
     * re-checks these blocks against the frozen station goal and the current acting player's scope.
     */
    public record SignoffSnapshot(String worldName, FacilitySnapshot facility) implements Evidence {
        public SignoffSnapshot {
            worldName = trim(worldName);
        }
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String upper(String value) {
        return trim(value).toUpperCase(Locale.ROOT);
    }
}
