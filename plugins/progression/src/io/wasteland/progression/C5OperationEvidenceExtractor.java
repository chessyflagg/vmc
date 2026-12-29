package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.implementation.operations.CraftingOperation;
import io.wasteland.progression.era2.Era2C5Models;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.bukkit.inventory.ItemStack;

/**
 * Injectable, async-safe extractor of immutable recipe-input evidence for C5 machine production.
 *
 * <p>The deployed Slimefun {@code CraftingOperation} API for input ingredients was NOT statically
 * verified by javap inside this task's permitted directory. Therefore:
 * <ul>
 *   <li>the bridge NEVER fabricates inputs and NEVER credits an output-only observation;</li>
 *   <li>Root may bind a javap-verified extractor through {@code SeasonC5RuntimeSupport};</li>
 *   <li>the default reflective implementation attempts only read-only accessors on the already finished
 *       {@code CraftingOperation} object and returns empty on any absence/error (fail-closed). It copies
 *       only material name + amount, never an ItemStack, player, world block or ledger reference.</li>
 * </ul>
 * This file performs no Bukkit world access and no ledger write.
 */
@FunctionalInterface
interface C5OperationEvidenceExtractor {
    Optional<List<RecipeItem>> extract(CraftingOperation operation);

    /** Default fail-closed extractor with no verified input API assumption. */
    C5OperationEvidenceExtractor UNVERIFIED = op -> Optional.empty();

    /** Read-only utility copying ItemStack type/count into immutable recipe items. */
    final class ItemEvidence {
        private ItemEvidence() {}

        static Optional<List<RecipeItem>> copyStacks(ItemStack[] stacks) {
            if (stacks == null) return Optional.empty();
            List<RecipeItem> out = new ArrayList<>();
            try {
                for (ItemStack s : stacks) {
                    if (s == null || s.getType() == null || s.getType().isAir()) continue;
                    int amount = s.getAmount();
                    if (amount <= 0) continue;
                    if (amount > Era2C5Models.MAX_ITEM_AMOUNT) return Optional.empty();
                    // Deployed SlimefunItemStack.clone preserves the immutable custom item ID.
                    String id;
                    if (s instanceof io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack sf) id = "SF:" + sf.getItemId();
                    else if (s.hasItemMeta()) return Optional.empty(); // never collapse unknown custom metadata to vanilla material
                    else id = s.getType().name();
                    if (!Era2C5Models.validItemToken(id)) return Optional.empty();
                    out.add(new RecipeItem(id, amount));
                    if (out.size() > Era2C5Models.MAX_RECIPE_ITEMS) return Optional.empty();
                }
            } catch (RuntimeException | LinkageError ex) {
                return Optional.empty();
            }
            return out.isEmpty() ? Optional.empty() : Optional.of(List.copyOf(out));
        }

        static Optional<List<RecipeItem>> copyObject(Object value) {
            if (value instanceof ItemStack[] arr) return copyStacks(arr);
            if (value instanceof Iterable<?> it) {
                List<ItemStack> list = new ArrayList<>();
                try {
                    for (Object o : it) {
                        if (o instanceof ItemStack s) list.add(s);
                        else return Optional.empty();
                        if (list.size() > Era2C5Models.MAX_RECIPE_ITEMS) return Optional.empty();
                    }
                } catch (RuntimeException | LinkageError ex) {
                    return Optional.empty();
                }
                return copyStacks(list.toArray(new ItemStack[0]));
            }
            return Optional.empty();
        }
    }

    /**
     * Optional reflective adapter for Root to verify with {@code javap} against the exact deployed Slimefun JAR.
     * Tries only public, side-effect-free read accessors on the finished operation; any failure returns empty.
     */
    final class ReflectiveExtractor implements C5OperationEvidenceExtractor {
        public static final ReflectiveExtractor INSTANCE = new ReflectiveExtractor();

        @Override
        public Optional<List<RecipeItem>> extract(CraftingOperation operation) {
            if (operation == null) return Optional.empty();
            Object direct = invokePublic(operation, "getIngredients");
            Optional<List<RecipeItem>> copied = ItemEvidence.copyObject(direct);
            if (copied.isPresent()) return copied;
            Object recipe = invokePublic(operation, "getRecipe");
            if (recipe != null) {
                Object input = invokePublic(recipe, "getInput");
                copied = ItemEvidence.copyObject(input);
                if (copied.isPresent()) return copied;
            }
            return Optional.empty();
        }

        private static Object invokePublic(Object target, String methodName) {
            if (target == null) return null;
            try {
                Method m = target.getClass().getMethod(methodName);
                if (m.getParameterCount() != 0) return null;
                return m.invoke(target);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
                return null;
            }
        }
    }
}
