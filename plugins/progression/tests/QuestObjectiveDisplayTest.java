package io.wasteland.progression;
import me.pikamug.quests.quests.components.BukkitObjective;
import me.pikamug.quests.enums.ObjectiveType;
import net.kyori.adventure.text.TextComponent;
public final class QuestObjectiveDisplayTest {
 static void check(ObjectiveType type,String message,int n,int goal,String expected){
    var c=QuestObjectiveDisplay.render(new BukkitObjective(type,message,n,goal));
    if(!(c instanceof TextComponent t)||!t.content().equals(expected))throw new AssertionError(c.toString());
 }
 public static void main(String[] args){
    check(ObjectiveType.CATCH_FISH,"捕鱼: 0/3",0,3,"捕鱼: 0/3");
    check(ObjectiveType.REACH_LOCATION,"前往信号站",0,1,"前往信号站 0/1");
    check(ObjectiveType.PASSWORD,"汇报安全屋 1/1",1,1,"汇报安全屋 1/1");
    check(ObjectiveType.CRAFT_ITEM,"合成<item>: 0/1",0,1,"查看完整原生目标 0/1");
    check(ObjectiveType.CUSTOM,"补给已提交",2,3,"补给已提交 2/3");
    System.out.println("QUEST_OBJECTIVE_DISPLAY_PASS 5");
 }
}