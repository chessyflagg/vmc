package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.SeasonModels.*;
import java.util.*;

/**
 * Pure-Java deterministic synthetic event adapters for unit testing Era I goal semantics.
 * NEVER claims Paper/Bukkit runtime events were tested.
 */
public final class Era1RuntimeSimulator {
    private Era1RuntimeSimulator() {}

    /** Synthetic mature crop harvest event (separates blockMaterial from dropped itemMaterial). */
    public record SyntheticCropHarvestEvent(
            String rawEventId, UUID player, String blockMaterial, int age, int maxAge, boolean playerBroken) {}

    public static boolean acceptsMatureCrop(GoalMetadata goal, SyntheticCropHarvestEvent ev) {
        return ev.playerBroken()
                && ev.blockMaterial() != null
                && ev.blockMaterial().equals(goal.blockMaterial())
                && ev.age() == ev.maxAge()
                && ev.maxAge() > 0;
    }

    /** Synthetic read-only atomic facility snapshot. */
    public static boolean verifyFacilityAtomicReadOnly(GoalMetadata goal, Map<String, Integer> presentBlocks) {
        if (goal.facilityComponents().isEmpty() || !goal.filters().verifyAllAtomicReadOnly()) return false;
        for (var req : goal.facilityComponents().entrySet()) {
            if (presentBlocks.getOrDefault(req.getKey(), 0) < req.getValue()) {
                return false;
            }
        }
        return true;
    }

    /** Synthetic field node interaction receipt (blocks teleport/coord-coupon shortcuts and duplicates). */
    public record SyntheticNodeVisitEvent(
            String rawEventId, UUID player, String siteRefId, boolean directInteraction, boolean usedCoordCoupon) {}

    public static final class UniqueNodeVisitTracker {
        private final GoalMetadata goal;
        private final Set<String> acceptedNodes = new HashSet<>();
        private final Set<String> seenEventIds = new HashSet<>();

        public UniqueNodeVisitTracker(GoalMetadata goal) {
            this.goal = Objects.requireNonNull(goal);
        }

        public int accept(SyntheticNodeVisitEvent ev) {
            if (!ev.directInteraction() || (goal.filters().disallowCoordCouponShortcut() && ev.usedCoordCoupon())) {
                return 0;
            }
            if (!goal.siteRefs().contains(ev.siteRefId())) return 0;
            if (!seenEventIds.add(ev.rawEventId())) return 0;
            if (!acceptedNodes.add(ev.siteRefId())) return 0;
            return 1;
        }

        public int count() {
            return acceptedNodes.size();
        }
    }

    /** Synthetic combat kill proof mirroring 02-native ApocalypseProbeListener semantics. */
    public record SyntheticCombatKillEvent(
            String rawEventId, UUID player, String zombieType, boolean managedZombie,
            boolean turnedZombie, boolean defenseEventMob, String lastDamageCause,
            double playerDamageRatio) {
        private static final Set<String> AUTOMATED = Set.of(
                "FALL", "CRAMMING", "SUFFOCATION", "DROWNING", "VOID",
                "STARVATION", "FLY_INTO_WALL", "CONTACT", "FREEZE"
        );

        public boolean isAutomatedDeath() {
            return lastDamageCause != null && AUTOMATED.contains(lastDamageCause.toUpperCase(Locale.ROOT));
        }
    }

    public static boolean acceptsCombatKill(GoalFilters filters, SyntheticCombatKillEvent ev) {
        if (filters.requirePlayerDamage() && ev.playerDamageRatio() < 0.5) return false;
        if (filters.excludeAutomatedDeath() && ev.isAutomatedDeath()) return false;
        if (filters.excludeDefenseEventMobs() && ev.defenseEventMob()) return false;
        if (filters.requireManagedZombie() && !ev.managedZombie()) return false;
        if (filters.excludeTurnedZombie() && ev.turnedZombie()) return false;
        return true;
    }

    /** Synthetic medicine before/after diff mirroring 02-native InfectionManager probe. */
    public record SyntheticMedicalUseEvent(
            String rawEventId, UUID actor, UUID target, String medicineId,
            int amountBefore, int amountAfter, boolean infectedBefore, boolean infectedAfter,
            long remBefore, long remAfter) {}

    public static boolean acceptsEffectiveMedicalUse(GoalFilters filters, SyntheticMedicalUseEvent ev) {
        if (ev.actor() == null || ev.target() == null) return false;
        if (!filters.medicines().contains(ev.medicineId())) return false;
        boolean consumed = ev.amountAfter() == ev.amountBefore() - 1;
        if (!consumed) return false;
        boolean cured = ev.infectedBefore() && !ev.infectedAfter();
        boolean rewound = ev.infectedBefore() && ev.infectedAfter() && ev.remAfter() > ev.remBefore();
        boolean validBandage = "bandage".equals(ev.medicineId()) && ev.infectedBefore();
        return cured || rewound || validBandage;
    }

    /**
     * Synthetic async Slimefun machine handoff resolver.
     * NEVER fabricates individual player UUID from machine output; credits ONLY registered facility owner/team.
     */
    public static Optional<EventCredit> resolveAsyncTeamOrder(
            AsyncMachineSnapshot snap,
            GoalMetadata goal,
            Map<String, UUID> registeredFacilityOwners,
            int activeChapterId,
            String rawEventId) {
        if (!snap.machineSlimefunId().equals(goal.slimefunMachineId())) return Optional.empty();
        if (snap.outputAmount() <= 0) return Optional.empty();
        UUID owner = registeredFacilityOwners.get(snap.facilityCoordKey());
        if (owner == null) return Optional.empty(); // unregistered machine -> refuse, do NOT guess owner
        return Optional.of(new EventCredit(activeChapterId, goal.goalId(), owner, rawEventId, 1));
    }

    /**
     * Deterministic simulator for C3 `c3_rescue_group` (normalized target=48, mandatory weight=40).
     * Track A: MEDICAL_EFFECTIVE_USE (+16 credit, max 3 events)
     * Track B: VALID_COMBAT_KILL (+3 credit, max 16 events)
     *
     * Proves mixed medical + kill works strictly once with global event deduplication and exact cap at 48.
     */
    public static final class C3MixedRescueTracker {
        public static final int TARGET = 48;
        public static final int MEDICAL_CREDIT = 16;
        public static final int KILL_CREDIT = 3;
        public static final int WEIGHT_POINTS = 40;

        private final OneOfTrack medTrack;
        private final OneOfTrack killTrack;
        private final Set<String> seenRawEventIds = new HashSet<>();
        private final Map<UUID, Integer> contribByPlayer = new LinkedHashMap<>();
        private int totalNormalized;

        public C3MixedRescueTracker(GoalMetadata c3GroupGoal) {
            this.medTrack = c3GroupGoal.oneOfTracks().stream()
                    .filter(t -> t.operationKind() == OperationKind.MEDICAL_EFFECTIVE_USE)
                    .findFirst().orElseThrow();
            this.killTrack = c3GroupGoal.oneOfTracks().stream()
                    .filter(t -> t.operationKind() == OperationKind.VALID_COMBAT_KILL)
                    .findFirst().orElseThrow();
        }

        public int recordMedical(SyntheticMedicalUseEvent ev) {
            if (totalNormalized >= TARGET) return 0;
            if (!acceptsEffectiveMedicalUse(medTrack.filters(), ev)) return 0;
            if (!seenRawEventIds.add(ev.rawEventId())) return 0;
            int accepted = Math.min(MEDICAL_CREDIT, TARGET - totalNormalized);
            totalNormalized += accepted;
            contribByPlayer.merge(ev.actor(), accepted, Integer::sum);
            return accepted;
        }

        public int recordKill(SyntheticCombatKillEvent ev) {
            if (totalNormalized >= TARGET) return 0;
            if (!acceptsCombatKill(killTrack.filters(), ev)) return 0;
            if (!seenRawEventIds.add(ev.rawEventId())) return 0;
            int accepted = Math.min(KILL_CREDIT, TARGET - totalNormalized);
            totalNormalized += accepted;
            contribByPlayer.merge(ev.player(), accepted, Integer::sum);
            return accepted;
        }

        public int totalNormalized() {
            return totalNormalized;
        }

        public boolean isComplete() {
            return totalNormalized == TARGET;
        }

        public Map<UUID, Integer> contribByPlayer() {
            return Collections.unmodifiableMap(contribByPlayer);
        }

        public double weightPointsFor(UUID player) {
            int c = contribByPlayer.getOrDefault(player, 0);
            return (c * (double) WEIGHT_POINTS) / TARGET;
        }
    }

    /** Mutually exclusive tier choice resolver (10 / 35) strictly at settlement. */
    public static Optional<RewardChoiceOption> selectExclusiveTierChoice(
            ChapterRewardDefinition def, double settledScore, String requestedChoiceId) {
        if (settledScore < 10.0) return Optional.empty();
        // High tier (>=35) unlocks ONLY tier35 choices (no stacking lower tier10!)
        List<RewardChoiceOption> eligible = settledScore >= 35.0 ? def.tier35Choices() : def.tier10Choices();
        return eligible.stream().filter(o -> o.choiceId().equals(requestedChoiceId)).findFirst();
    }

    /** Era I top-3 coordinate coupon distribution (3 / 1 / 1; empty ranks NOT redistributed). */
    public static Map<UUID, Integer> computeEraTop3CoordCoupons(
            EraRankCoordCouponPolicy policy, List<Map.Entry<UUID, Double>> sortedDescending) {
        int[] payouts = {policy.rank1(), policy.rank2(), policy.rank3()};
        Map<UUID, Integer> out = new LinkedHashMap<>();
        int count = Math.min(3, sortedDescending.size());
        for (int i = 0; i < count; i++) {
            if (sortedDescending.get(i).getValue() > 0.0) {
                out.put(sortedDescending.get(i).getKey(), payouts[i]);
            }
        }
        return Collections.unmodifiableMap(out);
    }
}
