package io.wasteland.tpguard;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;
import pt.henrique.tphandler.TPHandler;
import pt.henrique.tphandler.tpa.TpaState;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
public final class Guard extends JavaPlugin implements Listener {
  private TPHandler handler;
  private Camp camp;
  @Override public void onEnable() {
    handler=(TPHandler)Bukkit.getPluginManager().getPlugin("TPHandler");
    if(handler==null || !handler.isEnabled()) throw new IllegalStateException("TPHandler unavailable");
    Bukkit.getPluginManager().registerEvents(this,this);
    try{
      camp=new Camp(this,handler);
      Bukkit.getPluginManager().registerEvents(camp,this);
      getLogger().info("CAMP_READY free=5 reset-xp=55 cooldown-seconds=300 warmup-seconds=10 world=wasteland native-home=false");
    }catch(RuntimeException|LinkageError e){if(camp!=null){camp.close();camp=null;}getLogger().severe("CAMP_DISABLED: "+e.getClass().getSimpleName());}

  }
  @Override public void onDisable(){if(camp!=null)camp.close();}
  @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
  public void onTeleport(PlayerTeleportEvent e) {
    if(e.getCause()!=PlayerTeleportEvent.TeleportCause.PLUGIN || e.getTo()==null) return;
    var session=handler.getTpaManager().getSessionByRequester(e.getPlayer().getUniqueId());
    if(session==null || session.getState()!=TpaState.TELEPORTING) return;
    if(!e.getFrom().getWorld().equals(e.getTo().getWorld())) {
      deny(e,"队友传送只能在同一维度使用。请先通过正常传送门进入队友所在维度。");
      return;
    }
    try {
      var api=LandClaimAPI.getInstance();
      if(api==null){ deny(e,"领地保护暂不可用，稍后再试。"); return; }
      var claim=api.getClaimAt(e.getTo());
      if(claim!=null && claim.isBanned(e.getPlayer().getUniqueId())) deny(e,"你已被目标领地禁止进入，无法传送。");
    } catch(RuntimeException | LinkageError error) {
      deny(e,"领地保护检查失败，稍后再试。");
      getLogger().warning("LandClaim protection check failed: "+error.getClass().getSimpleName());
    }
  }
  private static void deny(PlayerTeleportEvent e,String reason){e.setCancelled(true);e.getPlayer().sendMessage("§c"+reason);}
}
