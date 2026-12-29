package io.wasteland.progression;

import io.wasteland.progression.season.P4WorldRewardPolicy.GearSpec;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.Registry;
import org.bukkit.NamespacedKey;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import java.util.*;

/** Resolve a token only from the chapter-bound approved policy, not from arbitrary player names or config. */
final class NativeP4Gear {
    private NativeP4Gear(){}
    private static final Map<String,String> ZH=Map.ofEntries(Map.entry("efficiency","效率"),Map.entry("unbreaking","耐久"),Map.entry("protection","保护"),Map.entry("sharpness","锋利"),Map.entry("quick_charge","快速装填"),Map.entry("piercing","穿透"),Map.entry("feather_falling","摔落缓冲"),Map.entry("frost_walker","冰霜行者"),Map.entry("respiration","水下呼吸"),Map.entry("aqua_affinity","水下速掘"),Map.entry("projectile_protection","弹射物保护"),Map.entry("fortune","时运"));
    static String enchants(GearSpec spec){return new TreeMap<>(spec.enchants()).entrySet().stream().map(e->ZH.getOrDefault(e.getKey(),e.getKey())+" "+e.getValue()).collect(java.util.stream.Collectors.joining("、"));}
    static Component label(GearSpec spec,int count){return Component.text(spec.name()+"（"+enchants(spec)+"） ×"+count,NamedTextColor.AQUA);}
    static ItemStack create(GearSpec spec,int count){
        if(count!=1)throw new IllegalStateException("特色装备只能一次领取一件");
        Material mat=Material.valueOf(spec.material());if(!mat.isItem()||mat.isAir()||mat.isLegacy()||mat.getMaxStackSize()!=1)throw new IllegalStateException("特色装备基底无效");
        ItemStack stack=new ItemStack(mat,1);var meta=stack.getItemMeta();if(meta==null)throw new IllegalStateException("特色装备无元数据");
        var applied=new HashMap<Enchantment,Integer>();
        for(var e:new TreeMap<>(spec.enchants()).entrySet()){
            Enchantment ench=Registry.ENCHANTMENT.get(NamespacedKey.minecraft(e.getKey()));int level=e.getValue();
            if(ench==null||level<1||level>ench.getMaxLevel()||!ench.canEnchantItem(stack)||applied.keySet().stream().anyMatch(a->a.conflictsWith(ench)||ench.conflictsWith(a))||!meta.addEnchant(ench,level,false))throw new IllegalStateException("特色装备附魔无效："+e.getKey());
            applied.put(ench,level);
        }
        meta.displayName(Component.text(spec.name(),NamedTextColor.AQUA).decoration(TextDecoration.ITALIC,false));
        if(!stack.setItemMeta(meta)||stack.getAmount()!=1||!stack.getEnchantments().equals(applied))throw new IllegalStateException("特色装备校验失败");return stack;
    }
}
