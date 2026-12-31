package io.wasteland.progression;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import me.pikamug.quests.enums.ObjectiveType;
import org.bukkit.NamespacedKey;
public final class ResourceExperienceCheck {
 static int n;
 static void check(boolean value,String name){if(!value)throw new AssertionError(name);n++;}
 public static void main(String[] args)throws Exception{
  for(var kind:List.of(ObjectiveType.BREAK_BLOCK,ObjectiveType.CRAFT_ITEM,ObjectiveType.SMELT_ITEM,ObjectiveType.CATCH_FISH,ObjectiveType.KILL_MOB,ObjectiveType.CUT_BLOCK)){
   check(ResourceWorldNativeGuards.resourceDailyObjective("daily_3_coal",kind,false,false),"ordinary "+kind);
   check(!ResourceWorldNativeGuards.resourceDailyObjective("daily_3_coal",kind,true,false),"final "+kind);
   check(!ResourceWorldNativeGuards.resourceDailyObjective("daily_3_coal",kind,false,true),"bound "+kind);
   check(!ResourceWorldNativeGuards.resourceDailyObjective("vol_3",kind,false,false),"story "+kind);
  }
  for(var kind:List.of(ObjectiveType.REACH_LOCATION,ObjectiveType.TALK_TO_NPC,ObjectiveType.DELIVER_ITEM,ObjectiveType.KILL_PLAYER,ObjectiveType.CUSTOM))
   check(!ResourceWorldNativeGuards.resourceDailyObjective("daily_3_coal",kind,false,false),"forbidden "+kind);
  check(ResourceWorldService.resumePeaceful(1L,1,"OPEN",true),"same epoch");
  check(!ResourceWorldService.resumePeaceful(1L,2,"OPEN",true),"old epoch");
  check(!ResourceWorldService.resumePeaceful(1L,1,"CLOSING",true),"closing");
  check(!ResourceWorldService.resumePeaceful(1L,1,"FAILED",true),"failed");
  check(!ResourceWorldService.resumePeaceful(1L,1,"OPEN",false),"invalid world");
  check(!ResourceWorldService.resumePeaceful(null,1,"OPEN",true),"unknown session");
  check(ResourceWorldService.resumeCombat(1L,1,"CLOSING",true),"combat reconnect remains");
  Method m=ActionDashboard.class.getDeclaredMethod("resourceReadAction",ActionDashboard.Action.class);m.setAccessible(true);
  for(String cmd:List.of("wq resource return","wq resource return-contact","menu world","sf guide"))check((Boolean)m.invoke(null,new ActionDashboard.Action(ActionDashboard.Kind.NAV,cmd,0)),"nav "+cmd);
  for(String cmd:List.of("wq activities claim","menu travel","menu rewards"))check(!(Boolean)m.invoke(null,new ActionDashboard.Action(ActionDashboard.Kind.NAV,cmd,0)),"blocked "+cmd);
  check(ActionDashboard.resourceReadPage(ActionDashboard.Page.HOME),"resource home");
  check(!ActionDashboard.resourceReadPage(ActionDashboard.Page.AIRDROP),"airdrop blocked");
  check(CombatLootService.ordinaryWorldIdentity("wasteland","wasteland",NamespacedKey.minecraft("overworld")),"main");
  check(CombatLootService.ordinaryWorldIdentity("wasteland","vmc_resource",ResourceWorldService.KEY),"resource");
  check(!CombatLootService.ordinaryWorldIdentity("wasteland","vmc_resource",NamespacedKey.minecraft("the_end")),"mismatched identity");
  Path f=Path.of(args[0],"combat-loot.properties");UUID u=UUID.randomUUID();CombatLootLedger l=new CombatLootLedger(f);
  for(int i=1;i<=40;i++){var step=l.recordOrdinary(u,"SWARMER","2026-12-31",40);check(step.dailyUsed()==i&&step.killCount()==i,"shared counter "+i);}
  check(l.recordOrdinary(u,"SWARMER","2026-12-31",40)==null,"shared cap");
  l=new CombatLootLedger(f);check(l.recordOrdinary(u,"SWARMER","2026-12-31",40)==null,"cap survives restart");
  var next=l.recordOrdinary(u,"SWARMER","2027-01-01",40);check(next.dailyUsed()==1&&next.killCount()==41,"day rollover and pity");
  System.out.println("RESOURCE_EXPERIENCE_POLICY_PASS "+n);
 }
}
