package io.wasteland.progression;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Zombie;
import org.bukkit.inventory.ItemStack;
/** A visual and movement variation of an existing standalone final-wave elite. */
final class ArmoredSentinel {
    private ArmoredSentinel(){}
    static void decorate(Zombie mob){
        var speed=mob.getAttribute(Attribute.MOVEMENT_SPEED);
        if(speed!=null)speed.setBaseValue(speed.getBaseValue()*0.82);
        var kb=mob.getAttribute(Attribute.KNOCKBACK_RESISTANCE);
        if(kb!=null)kb.setBaseValue(Math.max(kb.getBaseValue(),0.20));
        var armor=mob.getEquipment();
        if(armor!=null){
            // Visible bounded armor, no attack or health increase; normal defense drop cancellation also remains.
            armor.setHelmet(new ItemStack(Material.CHAINMAIL_HELMET));armor.setHelmetDropChance(0);
            armor.setChestplate(new ItemStack(Material.IRON_CHESTPLATE));armor.setChestplateDropChance(0);
            armor.setBoots(new ItemStack(Material.CHAINMAIL_BOOTS));armor.setBootsDropChance(0);
        }
    }
}
