package io.wasteland.progression;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ExpBottleEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Task-only experience bottles built on the normal vanilla item.
 *
 * <p>Identity is a single stable PDC string ({@code wasteland:task_xp_bottle} = {@code research|refined}).
 * Every stack of a tier is created with identical metadata, so same-tier bottles stack like vanilla items
 * and never merge with untagged vanilla bottles. The XP amount is derived only from the whitelisted PDC id,
 * never read from stored numbers or display text.</p>
 *
 * <p>On impact Paper 26.4.1 exposes the thrown item through {@link org.bukkit.entity.ThrownExpBottle#getItem()}
 * (inherited from {@code ThrowableProjectile}). That item is the stack used to launch the projectile, so the
 * PDC set here travels with player throws and dispenser throws alike. No inventory hand inspection or
 * launch-time hand matching is used. On {@link ExpBottleEvent} we only replace the event's total XP via
 * {@code setExperience(fixed)} at HIGHEST priority; vanilla orb creation, pickup, Mending and untagged bottles
 * are untouched. The handler is stateless and set-only, so it is idempotent and never adds a second grant.</p>
 */
public final class TaskExperienceBottle implements Listener {
    /** Stable identity key; namespace is intentionally not tied to the JavaPlugin name. */
    public static final NamespacedKey TIER_KEY = Objects.requireNonNull(
            NamespacedKey.fromString("wasteland:task_xp_bottle"), "wasteland:task_xp_bottle");

    public enum Tier {
        RESEARCH("research", 21, "研究经验瓶", "任务奖励专属 · 开启后固定获得 21 点经验"),
        REFINED("refined", 42, "精炼经验瓶", "高阶任务奖励 · 开启后固定获得 42 点经验");

        private final String id;
        private final int experience;
        private final String displayName;
        private final String lore;

        Tier(String id, int experience, String displayName, String lore) {
            this.id = id;
            this.experience = experience;
            this.displayName = displayName;
            this.lore = lore;
        }

        public String id() { return id; }
        public int experience() { return experience; }

        private static Optional<Tier> fromId(String id) {
            if (id == null) return Optional.empty();
            for (Tier tier : values()) if (tier.id.equals(id)) return Optional.of(tier);
            return Optional.empty();
        }
    }

    private TaskExperienceBottle() {}

    /** Only a persisted high-tier choice receipt (35-point tier) is treated as refined; everything else defaults to research. */
    public static Tier forHighTier(boolean highTier) {
        return highTier ? Tier.REFINED : Tier.RESEARCH;
    }

    public static ItemStack create(Tier tier, int amount) {
        Objects.requireNonNull(tier, "tier");
        int max = Material.EXPERIENCE_BOTTLE.getMaxStackSize();
        if (amount < 1 || amount > max) throw new IllegalArgumentException("amount " + amount + " outside 1.." + max);
        ItemStack stack = new ItemStack(Material.EXPERIENCE_BOTTLE, amount);
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) throw new IllegalStateException("EXPERIENCE_BOTTLE has no ItemMeta");
        meta.displayName(Component.text(tier.displayName, tier == Tier.REFINED ? NamedTextColor.LIGHT_PURPLE : NamedTextColor.GOLD)
                .decoration(TextDecoration.ITALIC, false));
        meta.lore(List.of(
                Component.text(tier.lore, NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                Component.text("仅限任务奖励 · 同款可堆叠", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
        meta.getPersistentDataContainer().set(TIER_KEY, PersistentDataType.STRING, tier.id);
        stack.setItemMeta(meta);
        return stack;
    }

    public static ItemStack research(int amount) {
        return create(Tier.RESEARCH, amount);
    }

    public static ItemStack refined(int amount) {
        return create(Tier.REFINED, amount);
    }

    /** Returns the tier only when this is an EXPERIENCE_BOTTLE carrying a known PDC id; untagged/other items return empty. */
    public static Optional<Tier> tierOf(ItemStack stack) {
        if (stack == null || stack.getType() != Material.EXPERIENCE_BOTTLE || !stack.hasItemMeta()) return Optional.empty();
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) return Optional.empty();
        return Tier.fromId(meta.getPersistentDataContainer().get(TIER_KEY, PersistentDataType.STRING));
    }

    public static boolean isCustom(ItemStack stack) {
        return tierOf(stack).isPresent();
    }

    /** Registers the single stateless impact listener; call once during plugin enable. */
    public static TaskExperienceBottle register(JavaPlugin plugin) {
        Objects.requireNonNull(plugin, "plugin");
        TaskExperienceBottle listener = new TaskExperienceBottle();
        plugin.getServer().getPluginManager().registerEvents(listener, plugin);
        return listener;
    }

    /**
     * Replaces (does not add to) the impact XP for tagged bottles. Cancelled hit events are ignored; at HIGHEST
     * priority this is the final value before the server creates the vanilla orbs. Untagged bottles return untouched.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onExpBottleHit(ExpBottleEvent event) {
        if (event.isCancelled()) return;
        Optional<Tier> tier = tierOf(event.getEntity().getItem());
        if (tier.isEmpty()) return;
        event.setExperience(tier.get().experience());
    }
}
