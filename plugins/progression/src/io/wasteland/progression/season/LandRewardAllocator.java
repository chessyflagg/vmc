package io.wasteland.progression.season;

import io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
import java.math.BigInteger;
import java.util.*;

/** Pure arithmetic preview; its public output is NOT an authorization or a grantable receipt. */
public final class LandRewardAllocator {
    public static final int BASE = 9;
    public static final int CAP = 25;
    public enum EmptyBucketMode { KEEP_UNALLOCATED, DRAFT_ROUND_ROBIN }
    public record Candidate(UUID player, RationalScore score, int priorActiveChapters,
                            int nativeTotal, long unreflectedUnits) {
        public Candidate {
            Objects.requireNonNull(player);
            Objects.requireNonNull(score);
            if (score.num().signum() < 0 || score.num().bitLength() > 4096 || score.den().bitLength() > 4096
                    || score.compareTo(integer(100)) > 0
                    || priorActiveChapters < 0 || priorActiveChapters > 15
                    || nativeTotal < 0 || unreflectedUnits < 0) {
                throw new IllegalArgumentException("invalid allocation input");
            }
        }
        public int headroom() {
            int room = Math.max(0, CAP - nativeTotal);
            return unreflectedUnits >= room ? 0 : room - (int) unreflectedUnits;
        }
    }
    public record Preview(Map<UUID, Integer> units, int unallocated) {
        public Preview { units = Collections.unmodifiableMap(new LinkedHashMap<>(units)); }
        public int total() { return units.values().stream().mapToInt(Integer::intValue).sum(); }
    }
    private LandRewardAllocator() {}
    static RationalScore integer(int n) { return new RationalScore(BigInteger.valueOf(n), BigInteger.ONE); }
    public static boolean eligible(RationalScore score) { return score.compareTo(integer(10)) >= 0; }
    public static List<Integer> buckets(int era) {
        return switch (era) {
            case 0 -> List.of(1, 1, 1, 1, 1);
            case 1 -> List.of(2, 1, 1, 1, 1);
            case 2 -> List.of(3, 1, 1, 1, 1);
            case 3 -> List.of(3, 2, 1, 1, 1);
            default -> throw new IllegalArgumentException("era must be 0..3");
        };
    }
    public static Preview compute(int era, List<Candidate> input) {
        return compute(era, input, EmptyBucketMode.KEEP_UNALLOCATED);
    }
    public static Preview compute(int era, List<Candidate> input, EmptyBucketMode mode) {
        Objects.requireNonNull(mode);
        List<Integer> buckets = buckets(era);
        if (input.size() > 100_000) throw new IllegalArgumentException("too many participants");
        Set<UUID> seen = new HashSet<>();
        RationalScore total = integer(0);
        for (Candidate c : input) {
            if (!seen.add(c.player())) throw new IllegalArgumentException("duplicate player");
            total = total.add(c.score());
            if (total.num().bitLength() > 4096 || total.den().bitLength() > 4096)
                throw new IllegalArgumentException("aggregate score precision exceeds bound");
            if (total.compareTo(integer(100)) > 0) throw new IllegalArgumentException("score sum exceeds 100");
        }
        List<Candidate> ranked = input.stream().filter(c -> eligible(c.score()) && c.headroom() > 0)
                .sorted(Comparator.comparing(Candidate::score).reversed()
                        .thenComparing(Comparator.comparingInt(Candidate::priorActiveChapters).reversed())
                        .thenComparing(c -> c.player().toString())).toList();
        Map<UUID, Integer> units = new LinkedHashMap<>();
        int overflow = 0, unused = 0;
        int[] capped = new int[buckets.size()];
        for (int i = 0; i < buckets.size(); i++) {
            int bucket = buckets.get(i);
            if (i >= ranked.size()) {
                if (mode == EmptyBucketMode.DRAFT_ROUND_ROBIN) overflow += bucket;
                else unused += bucket;
            } else {
                Candidate c = ranked.get(i);
                int amount = Math.min(bucket, c.headroom());
                units.put(c.player(), amount);
                capped[i] = bucket - amount;
            }
        }
        // 41 default: original rank buckets first; capped surplus goes forward, never wraps.
        for (int i = 0; i < capped.length; i++) {
            int remaining = capped[i];
            for (int j = i + 1; remaining > 0 && j < ranked.size(); j++) {
                Candidate c = ranked.get(j);
                int assigned = units.getOrDefault(c.player(), 0);
                int forwarded = Math.min(remaining, c.headroom() - assigned);
                if (forwarded > 0) units.put(c.player(), assigned + forwarded);
                remaining -= forwarded;
            }
            unused += remaining;
        }
        while (overflow > 0) {
            boolean moved = false;
            for (Candidate c : ranked) {
                int assigned = units.getOrDefault(c.player(), 0);
                if (assigned >= c.headroom()) continue;
                units.put(c.player(), assigned + 1);
                moved = true;
                if (--overflow == 0) break;
            }
            if (!moved) break;
        }
        return new Preview(units, unused + overflow);
    }
}
