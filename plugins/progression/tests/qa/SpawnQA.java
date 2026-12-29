package qa;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.plugin.java.JavaPlugin;
import com.deleted.xapocalypse.xApocalypse;

public final class SpawnQA extends JavaPlugin implements Listener {
 xApocalypse xa;
 boolean measure=false;
 long attempts=0,accepted=0,lava=0,offInterval=0;
 boolean inCave(Location l){return l.getWorld().getName().equals("wasteland")&&l.getX()>=-20&&l.getX()<=20&&l.getZ()>=24&&l.getZ()<=56&&l.getY()>=-61&&l.getY()<=-54;}
 @EventHandler(priority=EventPriority.MONITOR)
 public void measuredSpawn(CreatureSpawnEvent e){
  if(!measure||e.getSpawnReason()!=SpawnReason.NATURAL||!(e.getEntity() instanceof Zombie z)||!inCave(e.getLocation()))return;
  attempts++;if(e.isCancelled())return;
  if(!xa.getUtils().isManagedZombie(z))return;
  accepted++;long period=z.getWorld().getTicksPerSpawns(SpawnCategory.MONSTER);if(period>0&&z.getWorld().getGameTime()%period!=0)offInterval++;
  z.addScoreboardTag("sbqa-native");
 }
 @EventHandler(priority=EventPriority.MONITOR)
 public void measuredDeath(EntityDeathEvent e){
  if(!measure||!e.getEntity().getScoreboardTags().contains("sbqa-native"))return;
  var damage=e.getEntity().getLastDamageCause();if(damage!=null&&java.util.Set.of(EntityDamageEvent.DamageCause.LAVA,EntityDamageEvent.DamageCause.FIRE,EntityDamageEvent.DamageCause.FIRE_TICK).contains(damage.getCause()))lava++;
 }
 public void onEnable(){xa=(xApocalypse)getServer().getPluginManager().getPlugin("xApocalypse");getCommand("sbqa").setExecutor(this::command);getServer().getPluginManager().registerEvents(this,this);getServer().getScheduler().runTaskTimer(this,()->{if(!measure)return;World w=Bukkit.getWorld("wasteland");for(Zombie z:w.getEntitiesByClass(Zombie.class))if(z.getScoreboardTags().contains("sbqa-native")&&inCave(z.getLocation())){z.setAI(false);z.teleport(new Location(w,.5,-60,40.5));}},200,200);}
 boolean command(CommandSender s,Command c,String label,String[] a){
 if(!(s instanceof ConsoleCommandSender))return true;
 World w=Bukkit.getWorld("wasteland");
 if(a[0].equals("measure")){
  if(a[1].equals("start")){attempts=accepted=lava=offInterval=0;measure=true;}
  if(a[1].equals("stop"))measure=false;
  s.sendMessage("QA_MEASURE attempts="+attempts+" accepted="+accepted+" lava="+lava+" offInterval="+offInterval+" enabled="+measure);
  return true;
 }
 if(a[0].equals("profile")){
  try{
    var p=getServer().getPluginManager().getPlugin("WastelandProgression");
    var f=p.getClass().getDeclaredField("difficulty");f.setAccessible(true);Object d=f.get(p);
    var m=d.getClass().getDeclaredMethod("apply",int.class);m.setAccessible(true);m.invoke(d,Integer.parseInt(a[1])-1);
    s.sendMessage("QA_PROFILE applied "+a[1]+" "+w.getSpawnLimit(SpawnCategory.MONSTER)+"/"+w.getTicksPerSpawns(SpawnCategory.MONSTER));
  }catch(Exception e){throw new RuntimeException(e);}
  return true;
 }
 if(a[0].equals("status")){for(World d:Bukkit.getWorlds())s.sendMessage("QA_WORLD "+d.getName()+" "+d.getSpawnLimit(SpawnCategory.MONSTER)+"/"+d.getTicksPerSpawns(SpawnCategory.MONSTER));s.sendMessage("QA_MANAGED "+xa.getUtils().countManagedZombies(w));return true;}
 if(a[0].equals("clear")){for(Zombie z:w.getEntitiesByClass(Zombie.class))if(z.getScoreboardTags().contains("sbqa"))z.remove();return true;}
 int x=Integer.parseInt(a[1]),y=Integer.parseInt(a[2]),z=Integer.parseInt(a[3]);
 Location l=new Location(w,x+.5,y,z+.5);
 if(a[0].equals("death")){
 int hit=0;for(Zombie mob:w.getEntitiesByClass(Zombie.class))if(mob.getScoreboardTags().contains("sbqa")&&mob.getLocation().distanceSquared(l)<16){mob.setHealth(0);hit++;}
 s.sendMessage("QA_KILLED "+hit);return true;
 }
 int n=Integer.parseInt(a[4]),ok=0;SpawnReason reason=SpawnReason.valueOf(a[0].equals("HORDE")?"CUSTOM":a[0]);
 for(int i=0;i<n;i++){
 boolean h=a[0].equals("HORDE");
 if(h)xa.getHordeManager().setPluginSpawning(true);
 Zombie mob;
 try{mob=w.spawn(l,Zombie.class,reason,false,m->{m.setAdult();m.setAI(false);m.setSilent(true);m.addScoreboardTag("sbqa");});}
 finally{if(h)xa.getHordeManager().setPluginSpawning(false);}
 if(mob.isValid()){ok++;if(h)xa.getUtils().assignZombieType(mob);}
 }
 s.sendMessage("QA_SPAWN "+a[0]+" requested="+n+" actual="+ok+" managed="+xa.getUtils().countManagedZombies(w));return true;
 }
}