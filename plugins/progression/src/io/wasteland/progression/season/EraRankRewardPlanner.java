package io.wasteland.progression.season;

import io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
import java.math.BigInteger;
import java.util.*;

/**
 * Deterministic Era Top-3 Coordinate Coupon Planner (P3-120 final rules).
 *
 * Rules:
 * - Source: ONLY persisted exact chapter scores (`settled.c<ch>.score.<uuid>`) from a real SeasonLedger.
 * - Era I-III (indices 0..2): all 4 era chapters COMPLETED AND the safe-dawn era transition was
 *   verified/confirmed (`ledger.currentEra() > era`).
 * - Era IV (index 3): chapters 13..16 COMPLETED. A fifth era/difficulty is NOT required.
 * - Eligibility gate: at least one chapter in this era has effective contribution score >= 10
 *   (exact rational comparison). Players below the gate are never ranked or awarded.
 * - Allocation: Rank 1 -> 3, Rank 2 -> 1, Rank 3 -> 1 ERA_COORD_COUPON (max total 5).
 * - NEVER fills empty ranks (0/1/2/3 qualified winners -> []/[3]/[3,1]/[3,1,1]).
 * - Ordering: exact rational era total DESC, effective contribution chapter count (score > 0) DESC,
 *   then canonical UUID string ascending (100% deterministic across JVM restarts).
 * - This class exposes NO public grant method accepting an arbitrary entry. Grants are performed
 *   only by {@link EraRankRewardRuntime}, which recomputes the plan from the real ledger and uses
 *   the existing durable idempotent {@link AccountEntitlementLedger#grantFromVerifiedReceipt}.
 */
public final class EraRankRewardPlanner {
    public static final int[] RANK_COUPONS = {3, 1, 1};
    public static final BigInteger MIN_QUALIFYING_CHAPTER_SCORE = BigInteger.TEN;
    public static final String TIE_BREAK_CRITERIA =
            "1) exact rational era total score DESC; 2) effective contribution chapters (score>0) DESC; "
            + "3) canonical UUID lexicographical ASC; eligibility: >=1 era chapter score>=10";

    private EraRankRewardPlanner() {}

    public enum Eligibility {
        ELIGIBLE,
        INVALID_ERA,
        CHAPTERS_INCOMPLETE,
        ERA_NOT_CONFIRMED,
        LEDGER_FAULT
    }

    public record EraRankEntry(
            int rank,
            UUID player,
            RationalScore totalScore,
            int activeChapters,
            int qualifiedChapters,
            long coordCoupons,
            String sourceReceiptId) {}

    public record EraRewardPlan(
            String seasonId,
            int era,
            String tieBreakCriteria,
            List<EraRankEntry> winners) {
        public long totalCouponsPlanned() {
            return winners.stream().mapToLong(EraRankEntry::coordCoupons).sum();
        }
    }

    /** Read-only eligibility check; never throws and never mutates either ledger. */
    public static Eligibility eligibility(SeasonLedger ledger, int era) {
        if (ledger == null || era < 0 || era > 3) return Eligibility.INVALID_ERA;
        if (ledger.fault().isPresent()) return Eligibility.LEDGER_FAULT;
        int startCh = era * 4 + 1;
        for (int ch = startCh; ch < startCh + 4; ch++) {
            if (!ledger.isChapterCompleted(ch)) return Eligibility.CHAPTERS_INCOMPLETE;
        }
        if (era < 3) {
            // Era I-III require verified safe-dawn confirmation, which atomically advances currentEra().
            if (ledger.currentEra() <= era) return Eligibility.ERA_NOT_CONFIRMED;
            return Eligibility.ELIGIBLE;
        }
        // Era IV: real C16 completion is enough; no fifth era/difficulty is ever required.
        if (ledger.currentEra() < 3) return Eligibility.ERA_NOT_CONFIRMED;
        return Eligibility.ELIGIBLE;
    }

    /**
     * Computes the immutable top-3 era coordinate coupon reward plan for an eligible era (0..3).
     * Refuses faulted/incomplete/unconfirmed eras or era out of 0..3.
     */
    public static EraRewardPlan computeImmutableEraPlan(SeasonLedger ledger, int era) {
        Objects.requireNonNull(ledger, "ledger");
        if (era < 0 || era > 3) {
            throw new IllegalArgumentException("era must be 0..3 (no 5th era), got " + era);
        }
        Eligibility el = eligibility(ledger, era);
        switch (el) {
            case INVALID_ERA -> throw new IllegalArgumentException("era must be 0..3 (no 5th era), got " + era);
            case LEDGER_FAULT -> throw new IllegalStateException("LEDGER_FAULT: season ledger is in fault state");
            case CHAPTERS_INCOMPLETE -> throw new IllegalStateException(
                    "ERA_CHAPTER_NOT_COMPLETED: era " + era + " chapters " + (era * 4 + 1) + ".." + (era * 4 + 4)
                            + " are not all COMPLETED");
            case ERA_NOT_CONFIRMED -> throw new IllegalStateException(
                    "ERA_NOT_CONFIRMED: era " + era + " safe-dawn transition not confirmed (currentEra="
                            + ledger.currentEra() + ")");
            case ELIGIBLE -> { /* proceed */ }
        }

        int startCh = era * 4 + 1;
        Map<UUID, RationalScore> totalScores = new HashMap<>();
        Map<UUID, Integer> activeChapters = new HashMap<>();
        Map<UUID, Integer> qualifiedChapters = new HashMap<>();

        for (int ch = startCh; ch < startCh + 4; ch++) {
            Map<UUID, RationalScore> chScores = ledger.settledScoresForChapter(ch);
            for (var e : chScores.entrySet()) {
                UUID u = e.getKey();
                RationalScore s = e.getValue();
                if (s == null || s.num().signum() <= 0) continue;
                totalScores.merge(u, s, RationalScore::add);
                activeChapters.merge(u, 1, Integer::sum);
                if (isQualifyingChapterScore(s)) {
                    qualifiedChapters.merge(u, 1, Integer::sum);
                }
            }
        }

        // Final rule: at least one chapter with effective contribution >= 10 is required to be ranked.
        List<UUID> eligiblePlayers = new ArrayList<>();
        for (UUID u : totalScores.keySet()) {
            if (qualifiedChapters.getOrDefault(u, 0) >= 1) eligiblePlayers.add(u);
        }

        eligiblePlayers.sort((a, b) -> {
            int c = totalScores.get(b).compareTo(totalScores.get(a));
            if (c != 0) return c;
            c = Integer.compare(activeChapters.getOrDefault(b, 0), activeChapters.getOrDefault(a, 0));
            if (c != 0) return c;
            return a.toString().compareTo(b.toString());
        });

        String seasonId = ledger.activeSeasonId();
        List<EraRankEntry> winners = new ArrayList<>();
        int awardCount = Math.min(RANK_COUPONS.length, eligiblePlayers.size());
        for (int i = 0; i < awardCount; i++) {
            UUID u = eligiblePlayers.get(i);
            int rank = i + 1;
            long coupons = RANK_COUPONS[i];
            String receiptId = seasonId + ":era" + (era + 1) + ":" + u + ":coord_rank" + rank;
            winners.add(new EraRankEntry(
                    rank, u, totalScores.get(u),
                    activeChapters.getOrDefault(u, 0),
                    qualifiedChapters.getOrDefault(u, 0),
                    coupons, receiptId));
        }
        return new EraRewardPlan(seasonId, era, TIE_BREAK_CRITERIA, List.copyOf(winners));
    }

    public static boolean isQualifyingChapterScore(RationalScore score) {
        if (score == null) return false;
        return score.num().compareTo(MIN_QUALIFYING_CHAPTER_SCORE.multiply(score.den())) >= 0;
    }
}
