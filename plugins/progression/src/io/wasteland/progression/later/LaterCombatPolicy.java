package io.wasteland.progression.later;

import io.wasteland.progression.later.LaterEvidence.EliteContributionReceipt;
import io.wasteland.progression.later.LaterEvidence.EliteMobEvidence;
import io.wasteland.progression.season.SeasonDefensePolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Pure, zero-Bukkit policy for the later-chapter shared combat targets (C11/C15/C16 controlled
 * elite/miniboss and C13/C16 controlled defense). It is the single explicit allowlist used by the
 * shared {@link io.wasteland.progression.season.SeasonLedger} target=1 shared contribution path,
 * the pure {@link LaterChapterEngine} defense/elite methods and the native runtime adapters.
 *
 * <p>Just like the already verified C4/C8 rules, only these frozen canonical goal ids, fixed public
 * sites and the frozen world are accepted. No arbitrary goal, arbitrary site, arbitrary weight, or
 * cross-chapter/cross-target event UUID reuse can pass. All values mirror the pinned canonical
 * chapter archives (C11/C13/C15/C16) and are re-checked against the frozen ledger goal content at
 * engine time, so a drifted frozen archive fails closed instead of silently weakening safety.
 */
public final class LaterCombatPolicy {
    private LaterCombatPolicy() {}

    public static final String LEASE_SERVICE_REF = "io.wasteland.progression.api.RegionSpawnBudget";
    public static final String ELITE_MOB_TAG_PDC = "wastelandprogression:event_mob";
    public static final String DEFENSE_MOB_TAG_PDC = "wastelandprogression:defense_event";
    public static final String WORLD = "wasteland";

    public static final int MAX_PARTICIPANTS = SeasonDefensePolicy.MAX_PARTICIPANTS;
    public static final int MIN_ELITE_PHASES = 1;
    public static final int MAX_ELITE_PHASES = 3;
    /** Bounded single elite event duration (join window excluded; combat start -> completion). */
    public static final long MAX_ELITE_DURATION_MS = 180_000L;

    /** Deterministic fixed-point units per real HP of effective damage (tenths of a HP). */
    public static final long DAMAGE_UNITS_PER_HP = 10L;
    public static final int MAX_ELITE_DAMAGE_UNITS = 100_000;
    /** Defense receipts carry at most waves*perWave <= 24 real tagged mob kills. */
    public static final int MAX_DEFENSE_WEIGHT = SeasonDefenseReceipt.MAX_CONTRIBUTION_WEIGHT;

    public static final String VARIANT_REGEX = "[A-Z0-9_]{1,32}";

    /** Frozen C13/C16 controlled defense target (siteRef == registered public region id). */
    public record DefenseTarget(int chapterId, String goalId, String siteRef, String world) {
        public DefenseTarget {
            if (chapterId < 1 || chapterId > 16) throw new IllegalArgumentException("chapterId");
            goalId = LaterChapterModels.trim(goalId);
            siteRef = LaterChapterModels.trim(siteRef);
            world = LaterChapterModels.trim(world);
            if (!SeasonDefensePolicy.isValidGoalToken(goalId)
                    || !SeasonDefensePolicy.isValidReceiptToken(siteRef)
                    || !SeasonDefensePolicy.isValidReceiptToken(world)) {
                throw new IllegalArgumentException("defense target token");
            }
        }

        public String eventKeyPrefix() {
            return "c" + chapterId + ":defense:" + goalId + ":";
        }

        public String eventDedupKey(UUID eventId) {
            if (eventId == null) throw new IllegalArgumentException("eventId");
            return eventKeyPrefix() + eventId;
        }
    }

    /** Frozen C11/C15/C16 controlled elite/miniboss target. */
    public record EliteTarget(int chapterId, String goalId, String siteRef, String world,
                              String leaseServiceRef, String mobTagPdc, List<String> variantPool,
                              String requiresCompletedGoalId) {
        public EliteTarget {
            if (chapterId < 1 || chapterId > 16) throw new IllegalArgumentException("chapterId");
            goalId = LaterChapterModels.trim(goalId);
            siteRef = LaterChapterModels.trim(siteRef);
            world = LaterChapterModels.trim(world);
            leaseServiceRef = LaterChapterModels.trim(leaseServiceRef);
            mobTagPdc = LaterChapterModels.trim(mobTagPdc);
            variantPool = variantPool == null ? List.of() : List.copyOf(variantPool);
            requiresCompletedGoalId = LaterChapterModels.trim(requiresCompletedGoalId);
            if (!SeasonDefensePolicy.isValidGoalToken(goalId)
                    || !SeasonDefensePolicy.isValidReceiptToken(siteRef)
                    || !SeasonDefensePolicy.isValidReceiptToken(world)
                    || !LEASE_SERVICE_REF.equals(leaseServiceRef)
                    || !ELITE_MOB_TAG_PDC.equals(mobTagPdc)
                    || variantPool.isEmpty()) {
                throw new IllegalArgumentException("elite target contract");
            }
            Set<String> seen = new HashSet<>();
            for (String v : variantPool) {
                if (v == null || !v.matches(VARIANT_REGEX) || !seen.add(v)) {
                    throw new IllegalArgumentException("elite target variant");
                }
            }
        }

        public String eventKeyPrefix() {
            return "c" + chapterId + ":elite:" + goalId + ":";
        }

        public String eventDedupKey(UUID eventId) {
            if (eventId == null) throw new IllegalArgumentException("eventId");
            return eventKeyPrefix() + eventId;
        }

        public boolean allowsVariant(String variant) {
            return variant != null && variantPool.contains(variant);
        }
    }

    public static final DefenseTarget C13_DEFENSE = new DefenseTarget(
            13, SeasonDefensePolicy.DEFENSE_GOAL_C13, "candidate_w1_west_hub", WORLD);
    public static final DefenseTarget C16_DEFENSE = new DefenseTarget(
            16, SeasonDefensePolicy.DEFENSE_GOAL_C16, "TBD_FIELD_SURVEY_C16_DAWN_MONUMENT", WORLD);
    public static final List<DefenseTarget> DEFENSE_TARGETS = List.of(C13_DEFENSE, C16_DEFENSE);

    public static final EliteTarget C11_ELITE = new EliteTarget(
            11, "c11_frost_elite_encounter", "TBD_FIELD_SURVEY_FROZEN_MINE_SITE", WORLD,
            LEASE_SERVICE_REF, ELITE_MOB_TAG_PDC, List.of("FROST", "MINER", "VETERAN"), "");
    public static final EliteTarget C15_ELITE = new EliteTarget(
            15, "c15_joint_elite_operation", "TBD_FIELD_SURVEY_C15_MINE_EXT", WORLD,
            LEASE_SERVICE_REF, ELITE_MOB_TAG_PDC, List.of("TANK", "FROST", "VETERAN"), "");
    public static final EliteTarget C16_ELITE = new EliteTarget(
            16, "c16_dawn_boss_phase", "TBD_FIELD_SURVEY_C16_DAWN_MONUMENT", WORLD,
            LEASE_SERVICE_REF, ELITE_MOB_TAG_PDC, List.of("VETERAN", "TANK", "FROST"),
            SeasonDefensePolicy.DEFENSE_GOAL_C16);
    public static final List<EliteTarget> ELITE_TARGETS = List.of(C11_ELITE, C15_ELITE, C16_ELITE);

    private static final String C4_EVENT_KEY_PREFIX = "c4:defense:c4_defense_hold:";
    private static final String C8_EVENT_KEY_PREFIX = "c8:defense:c8_signal_station_defense:";

    public static DefenseTarget defenseTarget(int chapterId, String goalId) {
        if (goalId == null) return null;
        for (DefenseTarget t : DEFENSE_TARGETS) {
            if (t.chapterId() == chapterId && t.goalId().equals(goalId)) return t;
        }
        return null;
    }

    public static DefenseTarget defenseTargetByGoal(String goalId) {
        if (goalId == null) return null;
        for (DefenseTarget t : DEFENSE_TARGETS) {
            if (t.goalId().equals(goalId)) return t;
        }
        return null;
    }

    public static EliteTarget eliteTarget(int chapterId, String goalId) {
        if (goalId == null) return null;
        for (EliteTarget t : ELITE_TARGETS) {
            if (t.chapterId() == chapterId && t.goalId().equals(goalId)) return t;
        }
        return null;
    }

    public static EliteTarget eliteTargetByGoal(String goalId) {
        if (goalId == null) return null;
        for (EliteTarget t : ELITE_TARGETS) {
            if (t.goalId().equals(goalId)) return t;
        }
        return null;
    }

    /**
     * All raw event dedup ids (without {@code e.} prefix) for the already verified C4/C8 defense
     * targets plus the later defense/elite targets. Used to reject the same event UUID across any
     * target/chapter and to cold-read validate that no UUID appears under two prefixes.
     */
    public static List<String> allSharedEventKeyPrefixes() {
        List<String> out = new ArrayList<>();
        out.add(C4_EVENT_KEY_PREFIX);
        out.add(C8_EVENT_KEY_PREFIX);
        for (DefenseTarget t : DEFENSE_TARGETS) out.add(t.eventKeyPrefix());
        for (EliteTarget t : ELITE_TARGETS) out.add(t.eventKeyPrefix());
        return List.copyOf(out);
    }

    public static List<String> allSharedEventDedupKeys(UUID eventId) {
        List<String> out = new ArrayList<>();
        for (String prefix : allSharedEventKeyPrefixes()) out.add(prefix + eventId);
        return List.copyOf(out);
    }

    public static int maxSharedWeight(int chapterId, String goalId) {
        if (defenseTarget(chapterId, goalId) != null) return MAX_DEFENSE_WEIGHT;
        if (eliteTarget(chapterId, goalId) != null) return MAX_ELITE_DAMAGE_UNITS;
        return 0;
    }

    /** Defense receipt target-level shape: frozen goal/site/world must equal the explicit allowlist. */
    public static boolean validDefenseTargetShape(int chapterId, SeasonDefenseReceipt receipt) {
        if (receipt == null) return false;
        DefenseTarget t = defenseTarget(chapterId, receipt.chapterGoalId());
        return t != null && t.siteRef().equals(receipt.siteId()) && t.world().equals(receipt.world());
    }

    /**
     * Full immutable elite receipt shape + allowlist validation. The ledger and engine both call
     * this independently; no caller-supplied bonus/amount exists anywhere in the receipt.
     */
    public static boolean validEliteReceiptShape(EliteContributionReceipt r, EliteTarget target) {
        if (r == null || target == null || r.eventId() == null) return false;
        if (!target.goalId().equals(r.chapterGoalId())) return false;
        if (!target.siteRef().equals(r.siteId())) return false;
        if (!target.world().equals(r.worldName())) return false;
        if (!target.leaseServiceRef().equals(r.leaseServiceRef())) return false;
        if (!target.mobTagPdc().equals(r.mobTagPdc())) return false;
        if (!SeasonDefensePolicy.isValidReceiptToken(r.leaseId())) return false;
        if (r.participants().isEmpty() || r.participants().size() > MAX_PARTICIPANTS) return false;
        for (UUID p : r.participants()) {
            if (p == null) return false;
        }
        if (r.mobs().isEmpty() || r.mobs().size() > MAX_ELITE_PHASES) return false;
        Set<UUID> mobIds = new HashSet<>();
        for (EliteMobEvidence m : r.mobs()) {
            if (m == null || m.mobUuid() == null || !mobIds.add(m.mobUuid())) return false;
            if (!m.dead()) return false;
            if (!target.allowsVariant(m.variant())) return false;
        }
        if (r.effectiveDamageUnits().isEmpty()) return false;
        long total = 0L;
        for (var e : r.effectiveDamageUnits().entrySet()) {
            UUID player = e.getKey();
            Integer units = e.getValue();
            if (player == null || units == null || units <= 0 || units > MAX_ELITE_DAMAGE_UNITS) return false;
            if (!r.participants().contains(player)) return false;
            total += units;
            if (total > MAX_ELITE_DAMAGE_UNITS) return false;
        }
        if (total <= 0L) return false;
        if (r.startedAtMs() <= 0L || r.completedAtMs() < r.startedAtMs()) return false;
        return r.completedAtMs() - r.startedAtMs() <= MAX_ELITE_DURATION_MS;
    }

    /** Converts a real post-mitigation effective HP contribution to deterministic integer units. */
    public static int effectiveDamageUnits(double effectiveHp) {
        if (!(effectiveHp > 0.0) || !Double.isFinite(effectiveHp)) return 0;
        long units = Math.round(effectiveHp * (double) DAMAGE_UNITS_PER_HP);
        if (units < 1L) units = 1L;
        if (units > MAX_ELITE_DAMAGE_UNITS) units = MAX_ELITE_DAMAGE_UNITS;
        return (int) units;
    }
}
