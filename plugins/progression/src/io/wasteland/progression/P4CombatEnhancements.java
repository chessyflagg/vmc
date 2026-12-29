package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Narrow, opt-in combat enhancements for two genuine Slimefun items, driven only by
 * {@link P4SupplementData}. It never modifies item meta/PDC, enchants, durability or recipes, and never
 * fires a second damage event: it only adjusts the damage value of the current legal event.
 *
 * <ul>
 *   <li>BLADE_OF_VAMPIRES: direct melee hostile-monster hit by a survival, non-OP attacker gets
 *       +30% base damage capped at +2 HP. PvP, sweep, projectile, magic, non-survival and OP are excluded.</li>
 *   <li>SLIME_STEEL_*: direct melee zombie hit on a survival, non-OP player in the overworld is reduced
 *       3% per matching genuine armor piece in its own slot, capped at 4 pieces / 12%. Other damage,
 *       environment, fall and native jump effects are untouched.</li>
 * </ul>
 */
final class P4CombatEnhancements implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final boolean vampireEnabled, slimeSteelEnabled;
    private volatile boolean closed;

    P4CombatEnhancements(JavaPlugin plugin, boolean vampireEnabled, boolean slimeSteelEnabled) {
        this.plugin = plugin;
        this.vampireEnabled = vampireEnabled;
        this.slimeSteelEnabled = slimeSteelEnabled;
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("P4 equipment listener must register on main thread");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (closed || event == null || event.isCancelled() || !Bukkit.isPrimaryThread()) return;
        if (!(plugin instanceof WastelandProgression progression) || !progression.p4SupplementRuntimeActive()) return;
        if (!(event.getFinalDamage() > 0.0) || !Double.isFinite(event.getFinalDamage())) return;
        if (!vampireEnabled && !slimeSteelEnabled) return;
        try {
            P4SupplementData.Spec data = P4SupplementData.data();
            if (data == null) return;
            if (vampireEnabled) applyVampireBlade(event, data);
            if (slimeSteelEnabled) applySlimeSteel(event, data);
        } catch (RuntimeException | LinkageError ignored) {
            // Fail closed: never alter damage when any check or native lookup fails.
        }
    }

    private static void applyVampireBlade(EntityDamageByEntityEvent event, P4SupplementData.Spec data) {
        if (!(event.getDamager() instanceof Player attacker)) return;
        if (!(event.getEntity() instanceof LivingEntity victim) || victim instanceof Player || !(victim instanceof Enemy)) return;
        if (victim.isDead() || event.getCause() != DamageCause.ENTITY_ATTACK) return;
        if (!eligibleAttacker(attacker)) return;
        ItemStack weapon = attacker.getInventory().getItemInMainHand();
        if (!isGenuineSlimefun(attacker, weapon, data.vampireBlade().itemId())) return;
        double base = event.getDamage();
        double modified = P4CombatPolicy.vampireBladeDamage(base, data.vampireBlade().damageBonus(),
                data.vampireBlade().maxFlatBonus());
        if (modified > base) event.setDamage(modified);
    }

    private static void applySlimeSteel(EntityDamageByEntityEvent event, P4SupplementData.Spec data) {
        if (!(event.getEntity() instanceof Player defender)) return;
        if (!(event.getDamager() instanceof Zombie)) return;
        if (event.getCause() != DamageCause.ENTITY_ATTACK) return;
        if (!eligibleDefender(defender)) return;
        int pieces = 0;
        for (P4SupplementData.CombatSlot slot : data.slimeSteel().slots()) {
            EquipmentSlot equipmentSlot = equipmentSlot(slot.slot());
            if (equipmentSlot == null) continue;
            ItemStack armor = defender.getInventory().getItem(equipmentSlot);
            if (isGenuineSlimefun(defender, armor, slot.itemId())) pieces++;
        }
        if (pieces <= 0) return;
        double base = event.getDamage();
        if (!(base > 0.0)) return;
        double multiplier = P4CombatPolicy.slimeSteelMultiplier(pieces, data.slimeSteel().perPiece(),
                data.slimeSteel().maxPieces());
        if (multiplier < 1.0) event.setDamage(base * multiplier);
    }

    private static boolean eligibleAttacker(Player attacker) {
        return attacker != null && attacker.isOnline() && !attacker.isDead()
                && attacker.getGameMode() == GameMode.SURVIVAL && !attacker.isOp();
    }

    private static boolean eligibleDefender(Player defender) {
        return defender != null && defender.isOnline() && !defender.isDead()
                && defender.getGameMode() == GameMode.SURVIVAL && !defender.isOp()
                && defender.getWorld() != null && defender.getWorld().getEnvironment() == World.Environment.NORMAL;
    }

    private static boolean isGenuineSlimefun(Player player, ItemStack stack, String expectedId) {
        if (stack == null || stack.getType() == null || stack.getType().isAir() || expectedId == null) return false;
        SlimefunItem item = SlimefunItem.getByItem(stack);
        return item != null && expectedId.equals(item.getId()) && !item.isDisabled()
                && item.getItem().getType() == stack.getType() && item.canUse(player, false);
    }

    private static EquipmentSlot equipmentSlot(String slot) {
        if (slot == null) return null;
        return switch (slot) {
            case "HEAD" -> EquipmentSlot.HEAD;
            case "CHEST" -> EquipmentSlot.CHEST;
            case "LEGS" -> EquipmentSlot.LEGS;
            case "FEET" -> EquipmentSlot.FEET;
            default -> null;
        };
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try { HandlerList.unregisterAll(this); } catch (RuntimeException ignored) {}
    }
}
