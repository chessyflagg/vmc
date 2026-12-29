package io.wasteland.progression.later;

import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Closed, immutable typed evidence for native mechanisms that do not already have a reusable record
 * in C5/C6/C7/C8/C9. No record carries a credit amount or an arbitrary target player; none is accepted
 * as proof without the corresponding Root-owned authority/verification path.
 */
public final class LaterEvidence {
    private LaterEvidence() {}

    /** Direct-interaction node sample; coordinates and world are still checked against the frozen site. */
    public record NodeSample(
            String worldName,
            String siteRefId,
            String nodeId,
            double playerX, double playerY, double playerZ,
            boolean usedCoordCoupon,
            boolean teleportOrReconnectShortcut,
            boolean naturalWalkObserved,
            boolean chunkLoaded,
            boolean directInteraction,
            long observedEpochMs) {
        public NodeSample {
            worldName = trim(worldName);
            siteRefId = trim(siteRefId);
            nodeId = trim(nodeId);
        }
    }

    /**
     * One real PDC-tagged elite/miniboss mob that was spawned under the event lease, its real native
     * xApocalypse variant and whether it really died during this event. No fake/guessed UUID or variant.
     */
    public record EliteMobEvidence(UUID mobUuid, String variant, boolean dead) {
        public EliteMobEvidence {
            if (mobUuid == null) throw new IllegalArgumentException("mobUuid");
            variant = trim(variant).toUpperCase(Locale.ROOT);
        }
    }

    /**
     * Controlled immutable receipt for one completed controlled elite/miniboss event. It carries ONLY
     * real facts collected by the single native adapter: participants, each real mob UUID/variant/death
     * state, the single RegionSpawnBudget lease and deterministic post-mitigation effective-damage
     * weights (integer fixed-point units, capped at remaining HP, never last-hit exclusive). There is
     * no bonus amount, no arbitrary target player and no free-form score. The engine + Root authority
     * verify it; the shared ledger writes target=1 shared weights from it atomically.
     */
    public record EliteContributionReceipt(
            UUID eventId,
            String chapterGoalId,
            String siteId,
            String worldName,
            String leaseServiceRef,
            String leaseId,
            String mobTagPdc,
            List<EliteMobEvidence> mobs,
            Set<UUID> participants,
            Map<UUID, Integer> effectiveDamageUnits,
            long startedAtMs,
            long completedAtMs) {

        public EliteContributionReceipt {
            chapterGoalId = trim(chapterGoalId);
            siteId = trim(siteId);
            worldName = trim(worldName);
            leaseServiceRef = trim(leaseServiceRef);
            leaseId = trim(leaseId);
            mobTagPdc = trim(mobTagPdc);
            mobs = mobs == null ? List.of() : List.copyOf(mobs);
            LinkedHashSet<UUID> participantsCopy = new LinkedHashSet<>();
            if (participants != null) participantsCopy.addAll(participants);
            participants = Collections.unmodifiableSet(participantsCopy);
            LinkedHashMap<UUID, Integer> weightsCopy = new LinkedHashMap<>();
            if (effectiveDamageUnits != null) {
                java.util.TreeMap<UUID, Integer> sorted =
                        new java.util.TreeMap<>(java.util.Comparator.comparing(UUID::toString));
                for (Map.Entry<UUID, Integer> e : effectiveDamageUnits.entrySet()) {
                    if (e.getKey() != null) sorted.put(e.getKey(), e.getValue());
                }
                weightsCopy.putAll(sorted);
            }
            effectiveDamageUnits = Collections.unmodifiableMap(weightsCopy);
        }
    }

    /**
     * Root-owned verifier for the real elite/miniboss in-flight receipt identity, the single
     * RegionSpawnBudget lease release, the PDC-tagged mob set, real native variants, legal
     * participants and effective-damage accounting. Without it the engine explicitly blocks
     * ({@code ELITE_NATIVE_ADAPTER_PENDING}) and never credits.
     */
    @FunctionalInterface
    public interface EliteContributionAuthority {
        boolean verify(EliteContributionReceipt receipt, String expectedGoalId,
                       String expectedSiteRef, String expectedWorld);
    }

    /** Typed evidence shape for the pending C10 NETWORK_IO_BATCH_PROOF adapter (never auto-accepted). */
    public record NetworkIoBatchProof(
            String eventToken,
            String goalId,
            String worldName,
            String siteRefId,
            String eventSource,
            long observedEpochMs,
            List<RecipeItem> consumed,
            List<RecipeItem> produced) {
        public NetworkIoBatchProof {
            eventToken = trim(eventToken);
            goalId = trim(goalId);
            worldName = trim(worldName);
            siteRefId = trim(siteRefId);
            eventSource = trim(eventSource);
            consumed = consumed == null ? List.of() : List.copyOf(consumed);
            produced = produced == null ? List.of() : List.copyOf(produced);
        }
    }

    /** Typed evidence shape for the pending C13 ENERGY_GRID_LOAD_PROOF adapter (never auto-accepted). */
    public record EnergyGridLoadProof(
            String eventToken,
            String goalId,
            String worldName,
            String siteRefId,
            String gridId,
            long observedEpochMs,
            int sustainedLoadTicks,
            List<String> machines) {
        public EnergyGridLoadProof {
            eventToken = trim(eventToken);
            goalId = trim(goalId);
            worldName = trim(worldName);
            siteRefId = trim(siteRefId);
            gridId = trim(gridId);
            machines = machines == null ? List.of() : List.copyOf(machines);
        }
    }

    /**
     * Strict typed verdict returned by a ROOT-owned trusted in-flight native proof authority. The authority
     * only returns verified=true for a registered, bounded, one-shot native window it itself observed; units
     * and the verified machine/ticks fields are derived from that in-flight observation, never from caller input.
     */
    public record NativeProofVerdict(
            boolean verified,
            int units,
            UUID creditedPlayer,
            List<String> verifiedMachines,
            int verifiedTicks,
            String code,
            String message) {
        public NativeProofVerdict {
            verifiedMachines = verifiedMachines == null ? List.of() : List.copyOf(verifiedMachines);
            code = trim(code);
            message = trim(message);
        }

        public static NativeProofVerdict denied(String code, String message) {
            return new NativeProofVerdict(false, 0, null, List.of(), 0, code, message);
        }

        public static NativeProofVerdict accepted(int units, UUID creditedPlayer, List<String> verifiedMachines,
                                                  int verifiedTicks, String message) {
            return new NativeProofVerdict(true, units, creditedPlayer, verifiedMachines, verifiedTicks, "OK", message);
        }
    }

    /**
     * ROOT-owned trusted in-flight authority for C10. Implementations must only claim one-shot completed slots
     * registered by the real native window adapter; an unbound engine or any arbitrary proof is rejected.
     */
    @FunctionalInterface
    public interface NetworkIoBatchAuthority {
        NativeProofVerdict verifyNetworkIoBatch(NetworkIoBatchProof proof, String expectedGoalId,
                                                String expectedWorld, String expectedSiteRef);
    }

    /**
     * ROOT-owned trusted in-flight authority for C13. Same one-shot in-flight contract as C10; it never makes a
     * solar-only output claim and never reads daylight/rated output/inventory as production.
     */
    @FunctionalInterface
    public interface EnergyGridLoadAuthority {
        NativeProofVerdict verifyEnergyGridLoad(EnergyGridLoadProof proof, String expectedGoalId,
                                                String expectedWorld, String expectedSiteRef);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
