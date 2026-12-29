package io.wasteland.progression;

import me.pikamug.quests.quests.components.Objective;
import me.pikamug.quests.util.stack.BlockItemStack;
import me.pikamug.quests.entity.BukkitCountableMob;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

/** Presentation only: retain native goal identity and numeric progress. */
final class QuestObjectiveDisplay {
    private QuestObjectiveDisplay(){}
    static Component render(Objective o){
        String nativeText=org.bukkit.ChatColor.stripColor(o.getMessage());
        if(nativeText==null)nativeText="";
        String progress=o.getProgress()+"/"+o.getGoal();
        String verb=switch(o.getType()){
            case BREAK_BLOCK -> "破坏";
            case DAMAGE_BLOCK -> "损坏";
            case PLACE_BLOCK -> "放置";
            case USE_BLOCK -> "使用";
            case CUT_BLOCK -> "砍伐";
            case CRAFT_ITEM -> "合成";
            case SMELT_ITEM -> "熔炼";
            default -> "";
        };
        Material type=null;
        if(o.getGoalObject() instanceof BlockItemStack b)type=b.getType();
        else if(o.getGoalObject() instanceof ItemStack i&&!i.hasItemMeta())type=i.getType();
        if(!verb.isEmpty()&&type!=null)
            return Component.text(verb+" ").append(Component.translatable(type.translationKey())).append(Component.text(" "+progress));
        // Current mob goals are unqualified; preserve native text for location-restricted goals.
        if(o.getType()==me.pikamug.quests.enums.ObjectiveType.KILL_MOB&&o.getGoalObject() instanceof BukkitCountableMob m&&!nativeText.startsWith("在"))
            return Component.text("击杀 ").append(Component.translatable(m.getEntityType().translationKey())).append(Component.text(" "+progress));
        // The native API already substitutes names and counts. Append only if the template has no count.
        if(nativeText.isBlank()||nativeText.matches(".*<[a-zA-Z_]+>.*"))nativeText="查看完整原生目标";
        if(!nativeText.matches(".*[0-9]+\\s*/\\s*[0-9]+.*"))nativeText+=" "+progress;
        return Component.text(nativeText);
    }
}
