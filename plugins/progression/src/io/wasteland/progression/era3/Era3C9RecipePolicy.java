package io.wasteland.progression.era3;

import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Explicit, Root-owned allow-list of concrete recipes for C9 industrial team orders.
 *
 * <p>This mirrors the verified C5 {@code C5RecipePolicy} contract for the two C9 native machines
 * ({@code ELECTRIC_DUST_WASHER}, {@code ELECTRIC_INGOT_FACTORY}) without touching C5. No recipe id or
 * input/output pair is invented in code: the default is {@link #denyAll()} and an unconfigured machine is
 * fail-closed with {@code RECIPE_NOT_VERIFIED}. Root must inject the actual verified Slimefun recipes only
 * after checking the deployed machine recipe registry.
 *
 * <p>A machine finish event counts at most one production batch, and only when BOTH its copied input
 * multiset and output multiset match one allowed recipe for that exact machine. Empty-input, empty-output,
 * low-cost, swapped or output-moved snapshots cannot score. Replayed evidence is independently blocked by
 * the ledger's global event-token deduplication (C9 namespace plus legacy C5/C6 receipt collision checks).
 */
public final class Era3C9RecipePolicy {
    public static final String FORMAT_NOTE = "item[+item...]>item[+item...]; ... (item := MATERIAL[*amount])";

    /** Immutable concrete recipe: exact input multiset -> exact output multiset for one machine. */
    public record Recipe(Map<String, Integer> inputs, Map<String, Integer> outputs) {
        public Recipe {
            inputs = Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(inputs, "inputs")));
            outputs = Collections.unmodifiableMap(new TreeMap<>(Objects.requireNonNull(outputs, "outputs")));
            if (inputs.isEmpty() || outputs.isEmpty()) {
                throw new IllegalArgumentException("recipe inputs/outputs must not be empty");
            }
            for (var e : inputs.entrySet()) validateEntry("input", e.getKey(), e.getValue());
            for (var e : outputs.entrySet()) validateEntry("output", e.getKey(), e.getValue());
        }

        private static void validateEntry(String side, String itemId, Integer amount) {
            if (!Era3C9Models.validItemToken(itemId)
                    || amount == null || amount <= 0 || amount > Era3C9Models.MAX_ITEM_AMOUNT) {
                throw new IllegalArgumentException("invalid recipe " + side + ": " + itemId + "*" + amount);
            }
        }

        public String canonicalKey() {
            return encode(inputs) + ">" + encode(outputs);
        }
    }

    private final Map<String, List<Recipe>> byMachine;

    private Era3C9RecipePolicy(Map<String, List<Recipe>> byMachine) {
        TreeMap<String, List<Recipe>> copy = new TreeMap<>();
        for (var e : byMachine.entrySet()) copy.put(e.getKey(), List.copyOf(e.getValue()));
        this.byMachine = Collections.unmodifiableMap(copy);
    }

    public static Era3C9RecipePolicy denyAll() {
        return new Era3C9RecipePolicy(Map.of());
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final Map<String, List<Recipe>> byMachine = new LinkedHashMap<>();

        public Builder allow(String machineId, Map<String, Integer> inputs, Map<String, Integer> outputs) {
            String machine = normalizeMachine(machineId);
            Recipe recipe = new Recipe(normalizeMap(inputs), normalizeMap(outputs));
            List<Recipe> list = byMachine.computeIfAbsent(machine, k -> new ArrayList<>());
            if (list.stream().anyMatch(r -> r.canonicalKey().equals(recipe.canonicalKey()))) {
                return this;
            }
            list.add(recipe);
            return this;
        }

        public Era3C9RecipePolicy build() {
            return new Era3C9RecipePolicy(byMachine);
        }
    }

    private static String normalizeMachine(String machineId) {
        if (machineId == null) throw new IllegalArgumentException("machineId required");
        String m = machineId.trim().toUpperCase(Locale.ROOT);
        if (!m.equals(Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER)
                && !m.equals(Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY)) {
            throw new IllegalArgumentException("unsupported C9 production machine: " + machineId);
        }
        return m;
    }

    private static Map<String, Integer> normalizeMap(Map<String, Integer> raw) {
        if (raw == null || raw.isEmpty()) throw new IllegalArgumentException("recipe items must not be empty");
        TreeMap<String, Integer> out = new TreeMap<>();
        for (var e : raw.entrySet()) {
            String id = e.getKey() == null ? "" : e.getKey().trim().toUpperCase(Locale.ROOT);
            Integer amount = e.getValue();
            if (!Era3C9Models.validItemToken(id) || amount == null || amount <= 0
                    || amount > Era3C9Models.MAX_ITEM_AMOUNT) {
                throw new IllegalArgumentException("invalid recipe item: " + e.getKey() + "*" + e.getValue());
            }
            out.merge(id, amount, Integer::sum);
        }
        return out;
    }

    /**
     * Parses Root-provided recipe allow-list text into a policy. Empty/blank machine text deliberately
     * yields zero allowed recipes for that machine (fail-closed), never a guessed default recipe.
     *
     * <p>Grammar: recipes separated by {@code ;}, each recipe {@code inputTerms>outputTerms}, terms
     * separated by {@code +}, each term {@code ITEM} or {@code ITEM*AMOUNT}.
     */
    public static Era3C9RecipePolicy parseConfig(String washerRecipes, String ingotFactoryRecipes) {
        Builder b = builder();
        parseInto(b, Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER, washerRecipes);
        parseInto(b, Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY, ingotFactoryRecipes);
        return b.build();
    }

    private static void parseInto(Builder b, String machineId, String spec) {
        if (spec == null || spec.isBlank()) return;
        for (String rawRecipe : spec.split(";", -1)) {
            String recipe = rawRecipe.trim();
            if (recipe.isEmpty()) continue;
            String[] sides = recipe.split(">", -1);
            if (sides.length != 2) throw new IllegalArgumentException("recipe needs one '>': " + recipe);
            b.allow(machineId, parseTerms(sides[0], recipe), parseTerms(sides[1], recipe));
        }
    }

    private static Map<String, Integer> parseTerms(String side, String recipe) {
        if (side == null || side.isBlank()) throw new IllegalArgumentException("empty recipe side: " + recipe);
        TreeMap<String, Integer> out = new TreeMap<>();
        for (String rawTerm : side.split("\\+", -1)) {
            String term = rawTerm.trim();
            if (term.isEmpty()) throw new IllegalArgumentException("empty recipe term: " + recipe);
            String[] pair = term.split("\\*", -1);
            if (pair.length > 2) throw new IllegalArgumentException("malformed recipe term: " + term);
            String id = pair[0].trim().toUpperCase(Locale.ROOT);
            int amount = 1;
            if (pair.length == 2) {
                try {
                    amount = Integer.parseInt(pair[1].trim());
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("malformed recipe amount: " + term);
                }
            }
            if (!Era3C9Models.validItemToken(id) || amount <= 0 || amount > Era3C9Models.MAX_ITEM_AMOUNT) {
                throw new IllegalArgumentException("invalid recipe term: " + term);
            }
            int sum = out.getOrDefault(id, 0) + amount;
            if (sum > Era3C9Models.MAX_ITEM_AMOUNT) throw new IllegalArgumentException("recipe term overflow: " + term);
            out.put(id, sum);
        }
        return out;
    }

    /** True when Root has explicitly configured at least one allowed recipe for this machine. */
    public boolean configured(String machineId) {
        if (machineId == null) return false;
        return byMachine.containsKey(machineId.trim().toUpperCase(Locale.ROOT));
    }

    public int recipeCount(String machineId) {
        if (machineId == null) return 0;
        return byMachine.getOrDefault(machineId.trim().toUpperCase(Locale.ROOT), List.of()).size();
    }

    /**
     * Matches snapshot input/output multisets against the exact allow-list. Any malformed item list
     * returns empty (fail-closed). A match always represents exactly one completed machine batch.
     */
    public Optional<Recipe> match(String machineId, List<RecipeItem> inputs, List<RecipeItem> outputs) {
        if (machineId == null) return Optional.empty();
        List<Recipe> allowed = byMachine.get(machineId.trim().toUpperCase(Locale.ROOT));
        if (allowed == null || allowed.isEmpty()) return Optional.empty();
        if (inputs == null || inputs.isEmpty() || outputs == null || outputs.isEmpty()) return Optional.empty();
        if (inputs.size() > Era3C9Models.MAX_RECIPE_ITEMS || outputs.size() > Era3C9Models.MAX_RECIPE_ITEMS) {
            return Optional.empty();
        }
        TreeMap<String, Integer> in = new TreeMap<>();
        TreeMap<String, Integer> out = new TreeMap<>();
        try {
            for (RecipeItem item : inputs) {
                if (item == null || !Era3C9Models.validItemToken(item.itemId())
                        || item.amount() <= 0 || item.amount() > Era3C9Models.MAX_ITEM_AMOUNT) return Optional.empty();
                String id = item.itemId().trim().toUpperCase(Locale.ROOT);
                long sum = (long) in.getOrDefault(id, 0) + item.amount();
                if (sum > Era3C9Models.MAX_ITEM_AMOUNT) return Optional.empty();
                in.put(id, (int) sum);
            }
            for (RecipeItem item : outputs) {
                if (item == null || !Era3C9Models.validItemToken(item.itemId())
                        || item.amount() <= 0 || item.amount() > Era3C9Models.MAX_ITEM_AMOUNT) return Optional.empty();
                String id = item.itemId().trim().toUpperCase(Locale.ROOT);
                long sum = (long) out.getOrDefault(id, 0) + item.amount();
                if (sum > Era3C9Models.MAX_ITEM_AMOUNT) return Optional.empty();
                out.put(id, (int) sum);
            }
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
        for (Recipe recipe : allowed) {
            if (recipe.inputs().equals(in) && recipe.outputs().equals(out)) return Optional.of(recipe);
        }
        return Optional.empty();
    }

    private static String encode(Map<String, Integer> items) {
        StringBuilder sb = new StringBuilder();
        for (var e : new TreeMap<>(items).entrySet()) {
            if (sb.length() > 0) sb.append('+');
            sb.append(e.getKey()).append('*').append(e.getValue());
        }
        return sb.toString();
    }
}
