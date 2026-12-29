package com.deleted.xapocalypse;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Frostbite;
import org.bukkit.entity.Zombie;
import org.bukkit.inventory.ItemStack;

public final class VolcanoFrostHorde {
  public static EntityType choose(Location loc, xApocalypse plugin) {
    if (!plugin.isBloodMoonActive(loc.getWorld())) return EntityType.ZOMBIE;
    double temperature=loc.getBlock().getTemperature();
    double chance=temperature<0.15 ? 0.30 : 0.15;
    return ThreadLocalRandom.current().nextDouble()<chance ? EntityType.FROSTBITE : EntityType.ZOMBIE;
  }
  public static void assign(xApocalypseUtils utils, Zombie zombie) {
    if (!(zombie instanceof Frostbite)) { utils.assignZombieType(zombie); return; }
    utils.applyZombieType(zombie, xApocalypseUtils.ZombieType.NORMAL);
    zombie.setCustomName("§b冻尸");
    zombie.getEquipment().setItemInMainHand(new ItemStack(Material.ICE_BALL, 16));
    zombie.getEquipment().setItemInMainHandDropChance(0.0f);
  }
}
