package io.wasteland.progression.api;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.bukkit.Bukkit;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.plugin.java.JavaPlugin;
/** Shared, lightweight PvE/PvP marker for coupon use only. No scheduled loop or external combat plugin. */
public final class CouponCombatGate implements Listener {
 private static final long LOCK=TimeUnit.SECONDS.toNanos(10);
 private static final Map<UUID,Long> until=new ConcurrentHashMap<>();
 private static volatile JavaPlugin owner;
 public static synchronized void install(JavaPlugin plugin){if(owner==plugin&&plugin.isEnabled())return;if(!Bukkit.isPrimaryThread())throw new IllegalStateException("not primary");if(owner!=null&&owner.isEnabled())return;until.clear();Bukkit.getPluginManager().registerEvents(new CouponCombatGate(),plugin);owner=plugin;}
 public static long remainingSeconds(UUID player){JavaPlugin p=owner;if(p==null||!p.isEnabled()||player==null)return -1;Long end=until.get(player);if(end==null)return 0;long left=end-System.nanoTime();if(left<=0){until.remove(player,end);return 0;}return (left+TimeUnit.SECONDS.toNanos(1)-1)/TimeUnit.SECONDS.toNanos(1);}
 public static boolean clear(Player p){return p!=null&&remainingSeconds(p.getUniqueId())==0;}
 private static void tag(Player p,long now){if(p.getGameMode()==org.bukkit.GameMode.SURVIVAL&&!p.isDead())until.put(p.getUniqueId(),now+LOCK);}
 @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void damage(EntityDamageByEntityEvent e){
  if(e.getFinalDamage()<=0)return;Entity attacker=e.getDamager();if(attacker instanceof Projectile projectile&&projectile.getShooter() instanceof Entity shooter)attacker=shooter;Entity victim=e.getEntity();if(attacker==victim)return;
  long now=System.nanoTime();
  if(attacker instanceof Player p&&(victim instanceof Enemy||victim instanceof Player))tag(p,now);
  if(victim instanceof Player p&&(attacker instanceof Enemy||attacker instanceof Player))tag(p,now);
  if(until.size()>64)until.entrySet().removeIf(x->x.getValue()-now<=0);
 }
}
