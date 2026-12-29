package io.wasteland.progression;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic, pure settlement of one COMPLETED chapter. No rewards are granted, nothing is stored.
 * The returned {@link Settlement} is an immutable snapshot that a future receipt can embed as-is.
 *
 * <p>Score = sum(weight_pct * personalQty / target) over the chapter goals, computed as an exact rational
 * (common denominator = lcm of the targets, BigInteger). Thresholds and pool shares are evaluated on the
 * exact fraction, never on floating point. Each pool material is distributed by the largest-remainder
 * method: floor(exact share), then the leftover units go by remainder descending, ties by canonical
 * lower-case UUID string ascending. The sum over players is exactly the pool quantity.
 *
 * <p>No wallet, no transferable currency, no duplicated device, no first-come-first-served: every
 * player's result depends only on the multiset of (player, goal, quantity) facts.
 */
public final class P2AAllocation {

    public static final int FALLBACK_MAX_PLAYERS = P2APlan.FALLBACK_MAX_PLAYERS;
    public static final String FALLBACK_MATERIAL = P2APlan.FALLBACK_MATERIAL;
    public static final int FALLBACK_QUANTITY = P2APlan.FALLBACK_QUANTITY;
    public static final int SCORE_SCALE = 10;
    public static final String SNAPSHOT_VERSION = "p2a-settlement-v1";

    private static final UUID NIL_UUID = new UUID(0L, 0L);
    private static final BigInteger HUNDRED = BigInteger.valueOf(P2APlan.WEIGHT_TOTAL);

    private P2AAllocation() {
    }

    // ------------------------------------------------------------------ result types

    /**
     * Per-player snapshot. {@code score} is the exact fraction rounded HALF_EVEN to 10 decimals
     * (display only); use numerator/denominator (reduced) for exact comparisons.
     *
     * @param poolMaterials  units taken from the chapter pools (pool order, only positive entries)
     * @param fallbackBread  0 or 1: extra BREAD, NOT taken from the pools
     * @param materials      poolMaterials plus the fallback BREAD; this is what a receipt grants
     * @param choiceOptions  candidate theme options for the tier (empty for NONE); the player may pick
     *                       at most one - enforcing "once" is the future ledger's job
     */
    public record PlayerResult(UUID player, BigInteger scoreNumerator, BigInteger scoreDenominator,
                               BigDecimal score, ChoiceTier tier, Map<String, Integer> poolMaterials,
                               int fallbackBread, Map<String, Integer> materials,
                               List<P2APlan.ChoiceOption> choiceOptions) {
        public PlayerResult {
            poolMaterials = immutableMap(poolMaterials);
            materials = immutableMap(materials);
            choiceOptions = List.copyOf(choiceOptions);
        }
    }

    /**
     * @param poolTotals    exact pool quantity per material; the sum of every player's poolMaterials equals it
     * @param players       sorted by canonical UUID string ascending
     * @param fallbackCount number of players who received the fallback BREAD (&lt;= 100)
     */
    public record Settlement(int chapter, String rulesHash, String inputHash, Map<String, Integer> poolTotals,
                             List<PlayerResult> players, int fallbackCount) {
        public Settlement {
            poolTotals = immutableMap(poolTotals);
            players = List.copyOf(players);
        }

        /** The player's result or null if the player did not contribute. */
        public PlayerResult player(UUID id) {
            for (PlayerResult r : players) {
                if (r.player().equals(id)) {
                    return r;
                }
            }
            return null;
        }

        /** Upper bound of units issued on top of the pools (fallback BREAD): fallbackCount * 1 (&lt;= 100). */
        public int extraFallbackBread() {
            return fallbackCount * FALLBACK_QUANTITY;
        }

        /** Deterministic text form of the whole snapshot (stable ordering; independent of map layout). */
        public String toCanonicalText() {
            StringBuilder sb = new StringBuilder();
            sb.append(SNAPSHOT_VERSION).append('\n');
            sb.append("chapter=").append(chapter).append('\n');
            sb.append("rulesHash=").append(rulesHash).append('\n');
            sb.append("inputHash=").append(inputHash).append('\n');
            sb.append("fallbackCount=").append(fallbackCount).append('\n');
            for (Map.Entry<String, Integer> e : poolTotals.entrySet()) {
                sb.append("pool|").append(e.getKey()).append('|').append(e.getValue()).append('\n');
            }
            for (PlayerResult r : players) {
                sb.append("player|").append(r.player()).append('|')
                        .append(r.scoreNumerator()).append('/').append(r.scoreDenominator()).append('|')
                        .append(r.score().toPlainString()).append('|').append(r.tier()).append('|')
                        .append(r.fallbackBread()).append('|').append(mapText(r.materials())).append('\n');
                for (P2APlan.ChoiceOption o : r.choiceOptions()) {
                    sb.append("option|").append(r.player()).append('|').append(o.tier()).append('|')
                            .append(o.choice()).append('|').append(o.name()).append('|')
                            .append(P2APlan.itemsText(o.items())).append('\n');
                }
            }
            return sb.toString();
        }

        /** Lower-case hex SHA-256 of {@link #toCanonicalText()}. */
        public String snapshotSha256() {
            return P2APlan.sha256Hex(toCanonicalText().getBytes(StandardCharsets.UTF_8));
        }
    }

    // ------------------------------------------------------------------ settle

    /**
     * @param contributions goalId -&gt; (player -&gt; counted quantity) for EVERY goal of the chapter. Each
     *                      quantity must be 1..target; per goal the quantities must sum to exactly the target.
     * @throws NullPointerException     plan or contributions is null
     * @throws IllegalArgumentException unknown chapter, goal of another chapter, null/nil UUID, null/zero/
     *                                  negative quantity, quantity above target, duplicate entry, sum above
     *                                  target, incomplete chapter (any goal short of target or missing)
     */
    public static Settlement settle(P2APlan plan, int chapter, Map<String, Map<UUID, Integer>> contributions) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(contributions, "contributions");
        if (chapter < 1 || chapter > P2APlan.CHAPTER_COUNT) {
            throw new IllegalArgumentException("unknown chapter: " + chapter);
        }
        P2APlan.Chapter ch = plan.chapter(chapter);
        Map<String, Map<UUID, Integer>> clean = validate(ch, contributions);

        // common denominator D = lcm(targets); player numerator N_p = sum(w * q * D / target); score = N_p / D
        BigInteger d = BigInteger.ONE;
        for (P2APlan.Goal g : ch.goals()) {
            BigInteger t = BigInteger.valueOf(g.target());
            d = d.divide(d.gcd(t)).multiply(t);
        }
        Map<UUID, BigInteger> num = new HashMap<>();
        for (P2APlan.Goal g : ch.goals()) {
            BigInteger factor = BigInteger.valueOf(g.weightPct())
                    .multiply(d.divide(BigInteger.valueOf(g.target())));
            for (Map.Entry<UUID, Integer> e : clean.get(g.id()).entrySet()) {
                num.merge(e.getKey(), factor.multiply(BigInteger.valueOf(e.getValue())), BigInteger::add);
            }
        }
        BigInteger denominator100 = d.multiply(HUNDRED);
        BigInteger total = BigInteger.ZERO;
        for (BigInteger v : num.values()) {
            total = total.add(v);
        }
        if (!total.equals(denominator100)) {
            throw new IllegalStateException("scores do not add up to " + P2APlan.WEIGHT_TOTAL);
        }

        List<UUID> order = new ArrayList<>(num.keySet());
        order.sort(Comparator.comparing(UUID::toString));
        int n = order.size();
        BigInteger[] numerators = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            numerators[i] = num.get(order.get(i));
        }

        // largest-remainder distribution of every pool material
        List<Map<String, Integer>> pool = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            pool.add(new LinkedHashMap<>());
        }
        Map<String, Integer> poolTotals = new LinkedHashMap<>();
        for (P2APlan.ItemAmount item : ch.pool()) {
            poolTotals.put(item.material(), item.quantity());
            BigInteger q = BigInteger.valueOf(item.quantity());
            int[] share = new int[n];
            BigInteger[] rem = new BigInteger[n];
            long assigned = 0;
            for (int i = 0; i < n; i++) {
                BigInteger[] qr = q.multiply(numerators[i]).divideAndRemainder(denominator100);
                share[i] = qr[0].intValueExact();
                rem[i] = qr[1];
                assigned += share[i];
            }
            long left = item.quantity() - assigned;
            if (left < 0 || left > n) {
                throw new IllegalStateException("remainder out of range for " + item.material());
            }
            Integer[] idx = new Integer[n];
            for (int i = 0; i < n; i++) {
                idx[i] = i;
            }
            // index order == UUID-string order, so Integer.compare is the ascending-UUID tie-break
            Arrays.sort(idx, (a, b) -> {
                int c = rem[b].compareTo(rem[a]);
                return c != 0 ? c : Integer.compare(a, b);
            });
            for (int k = 0; k < left; k++) {
                share[idx[k]]++;
            }
            for (int i = 0; i < n; i++) {
                if (share[i] > 0) {
                    pool.get(i).put(item.material(), share[i]);
                }
            }
        }

        // fallback: score >= 1 and nothing from the pools; at most FALLBACK_MAX_PLAYERS per chapter
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (numerators[i].compareTo(d) >= 0 && pool.get(i).isEmpty()) {
                candidates.add(i);
            }
        }
        candidates.sort((a, b) -> {
            int c = numerators[b].compareTo(numerators[a]);
            return c != 0 ? c : Integer.compare(a, b);
        });
        Set<Integer> fallback = new HashSet<>();
        for (int k = 0; k < candidates.size() && k < FALLBACK_MAX_PLAYERS; k++) {
            fallback.add(candidates.get(k));
        }

        List<PlayerResult> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            BigInteger g = numerators[i].gcd(d);
            BigInteger sn = numerators[i].divide(g);
            BigInteger sd = d.divide(g);
            BigDecimal score = new BigDecimal(sn).divide(new BigDecimal(sd), SCORE_SCALE, RoundingMode.HALF_EVEN);
            ChoiceTier tier = ChoiceTier.classify(sn, sd);
            Map<String, Integer> materials = new LinkedHashMap<>(pool.get(i));
            int bread = fallback.contains(i) ? FALLBACK_QUANTITY : 0;
            if (bread > 0) {
                materials.merge(FALLBACK_MATERIAL, bread, Integer::sum);
            }
            results.add(new PlayerResult(order.get(i), sn, sd, score, tier, pool.get(i), bread, materials,
                    tier == ChoiceTier.NONE ? List.<P2APlan.ChoiceOption>of() : ch.choicesFor(tier)));
        }
        return new Settlement(chapter, plan.rulesHash(), plan.inputHash(), poolTotals, results, fallback.size());
    }

    // ------------------------------------------------------------------ validation

    private static Map<String, Map<UUID, Integer>> validate(P2APlan.Chapter ch,
                                                            Map<String, Map<UUID, Integer>> contributions) {
        int chapter = ch.number();
        Map<String, Map<UUID, Integer>> copy = new HashMap<>();
        for (Map.Entry<String, Map<UUID, Integer>> e : contributions.entrySet()) {
            String goalId = e.getKey();
            if (goalId == null) {
                throw bad(chapter, "null goal id");
            }
            P2APlan.Goal goal = ch.goal(goalId);
            if (goal == null) {
                throw bad(chapter, "goal '" + goalId + "' does not belong to chapter " + chapter);
            }
            if (copy.containsKey(goalId)) {
                throw bad(chapter, "duplicate goal entry " + goalId);
            }
            Map<UUID, Integer> src = e.getValue();
            if (src == null) {
                throw bad(chapter, "null contribution map for goal " + goalId);
            }
            Map<UUID, Integer> dst = new HashMap<>();
            long sum = 0;
            for (Map.Entry<UUID, Integer> pe : src.entrySet()) {
                UUID player = pe.getKey();
                Integer qty = pe.getValue();
                if (player == null) {
                    throw bad(chapter, "null player UUID in goal " + goalId);
                }
                if (NIL_UUID.equals(player)) {
                    throw bad(chapter, "nil UUID not allowed in goal " + goalId);
                }
                if (qty == null) {
                    throw bad(chapter, "null quantity for " + player + " in goal " + goalId);
                }
                int q = qty;
                if (q <= 0) {
                    throw bad(chapter, "non-positive quantity " + q + " for " + player + " in goal " + goalId);
                }
                if (q > goal.target()) {
                    throw bad(chapter, "quantity " + q + " of " + player + " exceeds target "
                            + goal.target() + " of goal " + goalId);
                }
                if (dst.put(player, q) != null) {
                    throw bad(chapter, "duplicate player " + player + " in goal " + goalId);
                }
                try {
                    sum = Math.addExact(sum, (long) q);
                } catch (ArithmeticException ex) {
                    throw bad(chapter, "quantity sum overflow in goal " + goalId);
                }
                if (sum > goal.target()) {
                    throw bad(chapter, "quantities of goal " + goalId + " exceed target " + goal.target());
                }
            }
            if (sum != goal.target()) {
                throw bad(chapter, "chapter not completed: goal " + goalId + " has " + sum + " of "
                        + goal.target());
            }
            copy.put(goalId, dst);
        }
        for (P2APlan.Goal g : ch.goals()) {
            if (!copy.containsKey(g.id())) {
                throw bad(chapter, "chapter not completed: no contributions for goal " + g.id());
            }
        }
        return copy;
    }

    private static IllegalArgumentException bad(int chapter, String message) {
        return new IllegalArgumentException("chapter " + chapter + ": " + message);
    }

    // ------------------------------------------------------------------ helpers

    private static <K, V> Map<K, V> immutableMap(Map<K, V> m) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(m));
    }

    private static String mapText(Map<String, Integer> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : m.entrySet()) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }
}
