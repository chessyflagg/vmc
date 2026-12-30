package io.wasteland.progression;
import org.bukkit.*;
import org.mvplugins.multiverse.core.MultiverseCoreApi;
import org.mvplugins.multiverse.core.world.options.*;
import java.util.List;
/** Lazy-linked optional provider; official pinned core 5.9.0 API. */
final class MultiverseResourceAdapter {
 static World regenerate(boolean create,World old,long seed){
  if(!Bukkit.isPrimaryThread()||Bukkit.isTickingWorlds()||!Bukkit.getOnlinePlayers().isEmpty())throw new IllegalStateException("unsafe tick");
  var wm=MultiverseCoreApi.get().getWorldManager();
  if(create){
   if(old!=null||wm.getWorld(ResourceWorldService.KEY.toString()).isDefined())throw new IllegalStateException("already registered");
   var r=wm.createWorld(CreateWorldOptions.worldKey(ResourceWorldService.KEY).environment(World.Environment.NORMAL)
    .worldType(WorldType.NORMAL).generateStructures(true).seed(seed).useSpawnAdjust(true));
   if(!r.isSuccess()||r.getOrNull()==null)throw new IllegalStateException("MV create failed");
   return r.getOrNull().getBukkitWorld().getOrNull();
  }
  if(old==null||!ResourceWorldService.isResource(old)||!old.getPlayers().isEmpty())throw new IllegalStateException("wrong world");
  var ref=wm.getLoadedWorld(old).getOrNull();
  if(ref==null||ref.getBukkitWorld().getOrNull()!=old)throw new IllegalStateException("MV registry mismatch");
  var r=wm.regenWorld(RegenWorldOptions.world(ref).seed(seed).keepWorldConfig(true).keepGameRule(true).keepWorldBorder(true).keepFiles(List.of("paper-world.yml")));
  if(!r.isSuccess()||r.getOrNull()==null)throw new IllegalStateException("MV regen failed");
  return r.getOrNull().getBukkitWorld().getOrNull();
 }
}
