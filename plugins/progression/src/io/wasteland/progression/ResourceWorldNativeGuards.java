package io.wasteland.progression;
import de.oliver.fancynpcs.api.FancyNpcsPlugin;
import de.oliver.fancynpcs.api.events.NpcInteractEvent;
import io.github.thebusybiscuit.slimefun4.api.events.*;
import me.pikamug.quests.events.quester.BukkitQuesterPreUpdateObjectiveEvent;
import me.pikamug.quests.events.quester.BukkitQuesterPreStartQuestEvent;
import me.pikamug.quests.events.quester.BukkitQuesterPreCompleteQuestEvent;
import org.ayosynk.landClaimPlugin.api.event.*;
import org.bukkit.Bukkit;
import org.bukkit.event.*;
import org.bukkit.plugin.java.JavaPlugin;
/** Native cancellable events enforce boundaries even when aliases/API bypass the UI. */
final class ResourceWorldNativeGuards implements Listener {
 private final JavaPlugin plugin;private final ResourceWorldService service;
 ResourceWorldNativeGuards(JavaPlugin p,ResourceWorldService s){plugin=p;service=s;Bukkit.getPluginManager().registerEvents(this,p);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void claim(ClaimCreateEvent e){if(ResourceWorldService.isResourceName(e.getWorld()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void warp(WarpCreateEvent e){if(e.getWarp()!=null&&ResourceWorldService.isResource(e.getWarp().getLocation().getWorld()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void machine(SlimefunBlockPlaceEvent e){if(ResourceWorldService.isResource(e.getBlockPlaced().getWorld())){e.setCancelled(true);e.getPlayer().sendMessage("资源世界不可放置科技机器或设备。");}}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void multiblock(MultiBlockCraftEvent e){if(service.isResourcePlayer(e.getPlayer()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void waypoint(WaypointCreateEvent e){if(ResourceWorldService.isResource(e.getLocation().getWorld()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void objective(BukkitQuesterPreUpdateObjectiveEvent e){if(Bukkit.isPrimaryThread()&&service.isResourcePlayer(e.getQuester().getPlayer()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void questStart(BukkitQuesterPreStartQuestEvent e){if(Bukkit.isPrimaryThread()&&service.isResourcePlayer(e.getQuester().getPlayer())){e.setCancelled(true);e.getQuester().getPlayer().sendMessage("请返回主世界联络员附近或指定任务地点接取任务。");}}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void questComplete(BukkitQuesterPreCompleteQuestEvent e){if(Bukkit.isPrimaryThread()&&service.isResourcePlayer(e.getQuester().getPlayer()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
 public void npc(NpcInteractEvent e){
  if(!Bukkit.isPrimaryThread()||!plugin.getConfig().getBoolean("resource-world.enabled",false)||e.getPlayer()==null||e.getNpc()==null)return;
  var npc=e.getNpc();String id=plugin.getConfig().getString("season-production-c1-npc-id","");
  if(npc.getData()!=null&&!id.isBlank()&&id.equals(npc.getData().getId())&&FancyNpcsPlugin.get().getNpcManager().getNpcById(id)==npc)service.status(e.getPlayer());
 }
}
