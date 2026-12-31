package io.wasteland.progression;

import com.google.gson.*;
import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import io.wasteland.progression.api.CouponCombatGate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Fixed disposable world only. No autonomous destructive tick; host lock request required. */
final class ResourceWorldService implements Listener,AutoCloseable {
 static final NamespacedKey KEY=new NamespacedKey("vmc","resource");
 static final String NAME="vmc_resource",RELATIVE="wasteland/dimensions/vmc/resource";
 static final Gson GSON=new GsonBuilder().setPrettyPrinting().create();
 final JavaPlugin plugin;final BooleanSupplier chapter;final Predicate<Player> actor;
 final String mainName;final Path root,manifest,marker,request,result,combatLogouts;
 final NamespacedKey playerEpoch,returnKey;
 final Path peacefulLogouts;
 final Map<UUID,Location> permit=new HashMap<>();
 record Pending(Location start,BukkitTask task){}
 final Map<UUID,Pending> pending=new HashMap<>();
 private final Map<UUID,Long> combatLogoutEpoch=new ConcurrentHashMap<>();
 private final Map<UUID,Long> peacefulLogoutEpoch=new ConcurrentHashMap<>();
 private final Map<UUID,Long> rejoinUntil=new HashMap<>();
 final boolean enabled;final int radius,days;
 private volatile State state=State.initial();
 private volatile Location camp,entry;
 private volatile boolean eligible,rebuild;
 private boolean closed,guardsHealthy=true;private BukkitTask heartbeat;
 record State(int schema,String world_key,long epoch,long seed,String state,String world_uid,String world_path,long next_reset_at,
              boolean eligible,boolean auto_reset,boolean warned_day,boolean warned_ten,String detail){
  static State initial(){return new State(1,KEY.toString(),0,0,"DISABLED","",RELATIVE,0,false,false,false,false,"");}
  State set(String st,boolean e,boolean a,boolean d,boolean t,String msg){
   return new State(schema,world_key,epoch,seed,st,world_uid,world_path,next_reset_at,e,a,d,t,msg);
  }
 }
 ResourceWorldService(JavaPlugin p,String mainName,BooleanSupplier chapter,Predicate<Player> actor)throws IOException{
  plugin=p;this.mainName=mainName;this.chapter=chapter;this.actor=actor;
  root=p.getDataFolder().toPath().toAbsolutePath().normalize().getParent().getParent();
  manifest=p.getDataFolder().toPath().resolve("resource-state.json");
  marker=root.resolve(".vmc-offsite.json");request=root.resolve(".maintenance/resource-world-maintenance.request.json");
  result=root.resolve(".maintenance/resource-world-maintenance-result.json");playerEpoch=new NamespacedKey(p,"resource_world_epoch");
  combatLogouts=p.getDataFolder().toPath().resolve("resource-combat-reconnect.json");
  peacefulLogouts=p.getDataFolder().toPath().resolve("resource-peaceful-reconnect.json");
  returnKey=new NamespacedKey(p,"resource_return_v1");
  enabled=p.getConfig().getBoolean("resource-world.enabled",false);
  radius=p.getConfig().getInt("resource-world.radius",1500);days=p.getConfig().getInt("resource-world.reset-days",14);
  if(radius<256||radius>3000||days<7||days>90)throw new IllegalArgumentException("resource radius/days out of range");
  Bukkit.getPluginManager().registerEvents(this,p); CouponCombatGate.install(p);
  try{
   if(Files.exists(manifest))state=read(manifest);
   if(Files.isRegularFile(combatLogouts)){
    var saved=JsonParser.parseString(Files.readString(combatLogouts)).getAsJsonObject();
    for(var e:saved.entrySet())if(e.getValue().getAsLong()==state.epoch())combatLogoutEpoch.put(UUID.fromString(e.getKey()),e.getValue().getAsLong());
   }
   if(Files.isRegularFile(peacefulLogouts)){
    try{
     var saved=JsonParser.parseString(Files.readString(peacefulLogouts)).getAsJsonObject();
     for(var e:saved.entrySet())if(e.getValue().getAsLong()==state.epoch())peacefulLogoutEpoch.put(UUID.fromString(e.getKey()),e.getValue().getAsLong());
    }catch(RuntimeException|IOException e){plugin.getLogger().warning("RESOURCE_PEACEFUL_RECONNECT_READ_FAILED");}
   }
   if(Files.exists(marker)){
    JsonObject m=JsonParser.parseString(Files.readString(marker)).getAsJsonObject();
    rebuild=m.has("profile")&&"persistent-plus-resource-rebuild-v1".equals(m.get("profile").getAsString())
       &&m.has("rebuild_required")&&m.get("rebuild_required").getAsBoolean();
    if(rebuild){
     var q=m.getAsJsonObject("resource");
     if(q==null||!KEY.toString().equals(q.get("world_key").getAsString())||!RELATIVE.equals(q.get("world_path").getAsString())
        ||q.get("epoch").getAsLong()!=state.epoch()||q.get("seed").getAsLong()!=state.seed()||!q.get("world_uid").getAsString().equals(state.world_uid()))
      throw new IOException("offsite marker/epoch identity mismatch");
    }
   }
   if("RESETTING".equals(state.state())) fail("上次重置未确认完成");
   else if(rebuild)fail("异地恢复待重建资源地图");
   else if(state.epoch()>0&&enabled&&!state.state().equals("FAILED")){
    World w=world();if(!matches(w,state)||!verifyRules(w)||!nativePolicies(w))fail("世界或规则身份不一致");
    else {entry=safeNear(w.getSpawnLocation(),true);if(entry==null)fail("资源世界出生点不安全");}
   }
   if(enabled||state.epoch()>0||rebuild){refreshCamp();refresh();}
  }catch(Exception|LinkageError e){fail("启动检查失败："+e.getClass().getSimpleName());}
  heartbeat=Bukkit.getScheduler().runTaskTimer(p,this::tick,20,1200);
 }
 static State read(Path f)throws IOException{
  if(!Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS))throw new IOException("not regular");
  State s=GSON.fromJson(Files.readString(f),State.class);
  if(s==null||s.schema()!=1||!KEY.toString().equals(s.world_key())||!RELATIVE.equals(s.world_path())
     ||s.epoch()<0||s.next_reset_at()<0||!Set.of("DISABLED","LOCKED","OPEN","CLOSING","RESETTING","FAILED").contains(s.state()))
   throw new IOException("invalid resource state");
  if(s.epoch()>0)UUID.fromString(s.world_uid());return s;
 }
 static void atomic(Path dst,Object v)throws IOException{
  Files.createDirectories(dst.getParent());
  Path tmp=Files.createTempFile(dst.getParent(),".resource-",".tmp");
  try{Files.writeString(tmp,GSON.toJson(v)+"\n");Files.move(tmp,dst,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
  finally{Files.deleteIfExists(tmp);}
 }
 private void persist(State s)throws IOException{atomic(manifest,s);state=s;}
 private void fail(String msg){entry=null;state=state.set("FAILED",false,false,true,true,msg);
  try{atomic(manifest,state);}catch(IOException e){plugin.getLogger().severe("RESOURCE_STATE_WRITE_FAILED");}
  plugin.getLogger().warning("RESOURCE_CLOSED "+msg);
 }
 private boolean auto(){return plugin.getConfig().getBoolean("resource-world.auto-reset",false);}
 void nativeGuardsUnavailable(){guardsHealthy=false;if(enabled||state.epoch()>0||rebuild)fail("原生保护监听器未注册，资源世界关闭");}
 private boolean chapterOpen(){try{return guardsHealthy&&enabled&&chapter.getAsBoolean();}catch(RuntimeException|LinkageError e){return false;}}
 private void refresh()throws IOException{
  eligible=chapterOpen();State s=state;if(Set.of("FAILED","RESETTING").contains(s.state()))return;
  String st=!enabled?"DISABLED":!eligible||s.epoch()==0?"LOCKED":"CLOSING".equals(s.state())?"CLOSING":"OPEN";
  if(!Objects.equals(st,s.state())||eligible!=s.eligible()||auto()!=s.auto_reset())
   persist(s.set(st,eligible,auto(),s.warned_day(),s.warned_ten(),st.equals("LOCKED")?"等待章节开放或初始化":"资源世界状态"));
 }
 private void tick(){
  if(closed||!enabled&&state.epoch()==0&&!rebuild)return;
  try{refresh();refreshCamp();State s=state;
   if(!eligible||!auto()||!s.state().equals("OPEN")||s.epoch()==0)return;
   long left=s.next_reset_at()-Instant.now().getEpochSecond();
   if(left<=0){persist(s.set("CLOSING",true,true,true,true,"等待全服空闲"));
    Bukkit.broadcast(Component.text("资源世界维护时间已到，停止进入；请 /wq resource return 返回主世界。"));}
   else if(left<=600&&!s.warned_ten()){persist(s.set("OPEN",true,true,true,true,"10分钟提醒"));
    Bukkit.broadcast(Component.text("资源世界约10分钟后停止进入，请取回物资。"));}
   else if(left<=86400&&!s.warned_day()){persist(s.set("OPEN",true,true,true,false,"24小时提醒"));
    Bukkit.broadcast(Component.text("资源世界将在24小时内更新，请及时取回物资。"));}
  }catch(IOException|RuntimeException e){fail("状态检查失败："+e.getClass().getSimpleName());}
 }
 private World world(){return Bukkit.getWorld(KEY);}
 static boolean isResource(World w){return w!=null&&KEY.equals(w.getKey());}
 static boolean isResourceName(String s){return NAME.equals(s)||KEY.toString().equals(s);}
 boolean isResourcePlayer(Player p){return p!=null&&isResource(p.getWorld());}
 private boolean identity(World w){
  if(!isResource(w)||!NAME.equals(w.getName())||w.getEnvironment()!=World.Environment.NORMAL)return false;
  Path expected=root.resolve(RELATIVE).normalize(),actual=w.getWorldFolder().toPath().toAbsolutePath().normalize();
  try{return expected.equals(actual)&&actual.toRealPath().equals(expected)&&!Files.isSymbolicLink(expected);}catch(IOException e){return false;}
 }
 private boolean matches(World w,State s){return identity(w)&&w.getUID().toString().equals(s.world_uid())&&w.getSeed()==s.seed();}
 private World main(){World w=Bukkit.getWorld(NamespacedKey.minecraft("overworld"));return w!=null&&mainName.equals(w.getName())?w:null;}
 private void refreshCamp(){
  World w=main();if(w==null){camp=null;return;}
  camp=safeNear(new Location(w,plugin.getConfig().getDouble("resource-world.camp-x",13.5),
      plugin.getConfig().getDouble("resource-world.camp-y",72),plugin.getConfig().getDouble("resource-world.camp-z",12.5)),true);
 }
 static boolean hazard(Material m){return Set.of(Material.LAVA,Material.WATER,Material.FIRE,Material.SOUL_FIRE,Material.CACTUS,
  Material.MAGMA_BLOCK,Material.CAMPFIRE,Material.SOUL_CAMPFIRE,Material.POWDER_SNOW,Material.SWEET_BERRY_BUSH,
  Material.WITHER_ROSE,Material.NETHER_PORTAL,Material.END_PORTAL,Material.END_GATEWAY).contains(m);}
 static boolean safeAt(Location l){
  World w=l==null?null:l.getWorld();if(w==null||!w.isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4)
     ||!w.getWorldBorder().isInside(l)||l.getBlockY()<=w.getMinHeight()||l.getBlockY()+1>=w.getMaxHeight())return false;
  Block floor=w.getBlockAt(l.getBlockX(),l.getBlockY()-1,l.getBlockZ()),feet=l.getBlock(),head=w.getBlockAt(l.getBlockX(),l.getBlockY()+1,l.getBlockZ());
  return floor.getType().isSolid()&&!hazard(floor.getType())&&feet.isPassable()&&head.isPassable()
   &&!feet.isLiquid()&&!head.isLiquid()&&!hazard(feet.getType())&&!hazard(head.getType());
 }
 static Location safeNear(Location c,boolean existingOnly){
  World w=c.getWorld();if(w==null)return null;int cx=c.getBlockX()>>4,cz=c.getBlockZ()>>4;
  if(!w.isChunkLoaded(cx,cz)){if(existingOnly&&!w.isChunkGenerated(cx,cz))return null;if(!w.loadChunk(cx,cz,false))return null;}
  for(int r=0;r<=3;r++)for(int dx=-r;dx<=r;dx++)for(int dz=-r;dz<=r;dz++){
   if(Math.max(Math.abs(dx),Math.abs(dz))!=r)continue;
   for(int dy:new int[]{0,1,-1,2,-2,3,-3}){
    Location l=new Location(w,c.getBlockX()+dx+.5,c.getBlockY()+dy,c.getBlockZ()+dz+.5,c.getYaw(),0);
    if(safeAt(l))return l;
   }
  }return null;
 }
 private boolean verifyRules(World w){World m=main();return m!=null&&w!=null&&Math.abs(w.getWorldBorder().getSize()-radius*2.0)<.1
   &&Math.abs(w.getWorldBorder().getCenter().getX())<.1&&Math.abs(w.getWorldBorder().getCenter().getZ())<.1
   &&w.getDifficulty()==m.getDifficulty()&&w.getPVP()==m.getPVP()
   &&Objects.equals(w.getGameRuleValue(GameRule.KEEP_INVENTORY),m.getGameRuleValue(GameRule.KEEP_INVENTORY))
   &&Objects.equals(w.getGameRuleValue(GameRule.DO_MOB_SPAWNING),m.getGameRuleValue(GameRule.DO_MOB_SPAWNING));}
 private boolean nativePolicies(World w){return w!=null&&NAME.equals(w.getName())&&nativePoliciesExpected();}
 private boolean nativePoliciesExpected(){
  var xa=Bukkit.getPluginManager().getPlugin("xApocalypse");var lc=Bukkit.getPluginManager().getPlugin("LandClaimPlugin");
  if(!(xa instanceof JavaPlugin xp)||!xa.isEnabled()||!(lc instanceof JavaPlugin lp)||!lc.isEnabled())return false;
  if(!xp.getConfig().getStringList("enabled-worlds").contains(NAME))return false;
  for(String k:lp.getConfig().getKeys(true))if(k.endsWith(".blockWorld")&&lp.getConfig().getStringList(k).contains(NAME))return true;
  return false;
 }
 private boolean available(){return !closed&&enabled&&eligible&&!rebuild&&"OPEN".equals(state.state())&&entry!=null&&camp!=null;}
 String menuStatus(){
  if(!enabled)return "功能未启用";if(!eligible)return "第"+plugin.getConfig().getInt("resource-world.min-chapter",4)+"章开放";if(!available())return "暂时关闭";if(!auto())return "开放，自动重置待监督启用";
  return "下次重置 "+Instant.ofEpochSecond(state.next_reset_at()).atZone(ZoneId.of("Asia/Shanghai")).toLocalDateTime().toString().replace('T',' ');
 }
 boolean command(CommandSender s,String[] a){
  String op=a.length<2?"status":a[1].toLowerCase(Locale.ROOT);
  if("maintain".equals(op)){if(s instanceof ConsoleCommandSender&&a.length==3)maintain(a[2]);else s.sendMessage("仅宿主维护脚本可调用。");return true;}
  if(!(s instanceof Player p)||!p.isOnline()){s.sendMessage("资源世界："+menuStatus());return true;}
  if("status".equals(op)&&a.length<=2)status(p);else if("enter".equals(op)&&a.length==2)enter(p);else if("return".equals(op)&&a.length==2)returnCamp(p,false);else if("return-contact".equals(op)&&a.length==2)returnCamp(p,true);else if("navigate".equals(op)&&a.length==2)navigate(p);
  else p.sendMessage("用法：/wq resource [enter|return|return-contact|navigate]");return true;
 }
 private Component button(String text,String cmd){return Component.text("["+text+"]",net.kyori.adventure.text.format.NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(cmd));}
 private String campCoords(){Location c=camp;return c==null?"联络员附近":String.format(Locale.ROOT,"联络员附近（%d, %d, %d）",c.getBlockX(),c.getBlockY(),c.getBlockZ());}
 private boolean nearCamp(Player p){Location c=camp;return c!=null&&p.getWorld()==c.getWorld()&&p.getLocation().distanceSquared(c)<=32*32;}
 // Use the existing registered camp, not an arbitrary coordinate or other player's claim.
 private boolean owned(Player p,Location l){
  try{var api=org.ayosynk.landClaimPlugin.api.LandClaimAPI.getInstance();if(api==null||l==null)return false;
   var claim=api.getClaimAt(l);
   return claim!=null&&api.isOwner(claim,p.getUniqueId())&&!claim.isBanned(p.getUniqueId());
  }catch(RuntimeException|LinkageError e){return false;}
 }
 private boolean nearPersonalCamp(Player p){
  try{
   if(p.getWorld()!=main()||!p.hasPermission("wasteland.camp"))return false;
   var guard=Bukkit.getPluginManager().getPlugin("WastelandTPGuard");
   if(guard==null||!guard.isEnabled())return false;
   var raw=p.getPersistentDataContainer().get(new NamespacedKey(guard,"camp_v1"),PersistentDataType.STRING);
   if(raw==null)return false;String[] a=raw.split("\\|",-1);
   if(a.length!=9||!"v1".equals(a[0])||!p.getWorld().getUID().equals(UUID.fromString(a[1])))return false;
   double x=Double.parseDouble(a[2]),y=Double.parseDouble(a[3]),z=Double.parseDouble(a[4]);
   if(!Double.isFinite(x)||!Double.isFinite(y)||!Double.isFinite(z))return false;
   Location home=new Location(p.getWorld(),x,y,z);
   return home.distanceSquared(p.getLocation())<=32*32&&owned(p,home)&&owned(p,p.getLocation());
  }catch(RuntimeException|LinkageError e){return false;}
 }
 private boolean entryOrigin(Player p){return nearCamp(p)||nearPersonalCamp(p);}
 record ReturnPoint(long epoch,String world,double x,double y,double z,float yaw,boolean own){}
 private void recordOrigin(Player p,Location origin){
  Location l=origin.clone();l.setX(l.getBlockX()+.5);l.setZ(l.getBlockZ()+.5);
  if(!safeAt(l)){p.getPersistentDataContainer().remove(returnKey);return;}
  ReturnPoint r=new ReturnPoint(state.epoch(),l.getWorld().getUID().toString(),l.getX(),l.getY(),l.getZ(),l.getYaw(),!nearCamp(p)||owned(p,l));
  p.getPersistentDataContainer().set(returnKey,PersistentDataType.STRING,GSON.toJson(r));
 }
 private ReturnPoint savedOrigin(Player p){
  try{String raw=p.getPersistentDataContainer().get(returnKey,PersistentDataType.STRING);
   if(raw==null)return null;ReturnPoint r=GSON.fromJson(raw,ReturnPoint.class);
   World m=main();if(r==null||m==null||r.epoch()!=state.epoch()||!m.getUID().toString().equals(r.world())
    ||!Double.isFinite(r.x())||!Double.isFinite(r.y())||!Double.isFinite(r.z())||!Float.isFinite(r.yaw()))return null;
   return r;
  }catch(RuntimeException e){return null;}
 }
 private Location originLocation(Player p){
  ReturnPoint r=savedOrigin(p);if(r==null)return null;
  Location l=new Location(main(),r.x(),r.y(),r.z(),r.yaw(),0);
  try{
   var api=org.ayosynk.landClaimPlugin.api.LandClaimAPI.getInstance();if(api==null||!l.getWorld().getWorldBorder().isInside(l))return null;
   var claim=api.getClaimAt(l);
   if(r.own()? !owned(p,l): claim!=null&&!owned(p,l))return null;
   return l;
  }catch(RuntimeException|LinkageError e){return null;}
 }
 private boolean tpaIdle(Player p){
  try{var raw=Bukkit.getPluginManager().getPlugin("TPHandler");
   if(raw==null||!raw.isEnabled())return true;
   if(!(raw instanceof pt.henrique.tphandler.TPHandler tp))return false;
   return !tp.getTpaManager().hasActiveSession(p.getUniqueId())&&!tp.getTeleportManager().hasActiveWarmup(p.getUniqueId());
  }catch(RuntimeException|LinkageError e){return false;}
 }
 private long combatRemaining(Player p){long external=CouponCombatGate.remainingSeconds(p.getUniqueId());if(external<0)return -1;
  Long until=rejoinUntil.get(p.getUniqueId());long own=until==null?0:Math.max(0,(until-System.nanoTime()+TimeUnit.SECONDS.toNanos(1)-1)/TimeUnit.SECONDS.toNanos(1));
  if(own==0)rejoinUntil.remove(p.getUniqueId());return Math.max(external,own);}
 void status(Player p){
  p.sendMessage(Component.text("资源世界 · "+menuStatus()));
  p.sendMessage("采矿与探索；有僵尸，地图定期重置，不能建立永久领地或科技设施。");
  if(isResourcePlayer(p)){
   p.sendMessage(button("返回出发地点","/wq resource return").append(Component.space()).append(button("返回联络员","/wq resource return-contact")).append(Component.text(" · 免费，等待5秒")));
   p.sendMessage(button("世界进度","/menu world").append(Component.space()).append(button("个人任务","/menu tasks")).append(Component.space()).append(button("今日委托","/menu today")).append(Component.space()).append(button("活动","/menu events")));
   p.sendMessage(button("科技指南","/menu tech").append(Component.space()).append(button("反馈与帮助","/menu info")).append(Component.text("；日常委托的普通采集与战斗目标可累计，交接与领奖请返回主世界。")));
  }else if(available()){
   p.sendMessage("入口："+campCoords()+"，或本人已登记营地附近且位于自己领地内，可免费进入。");
   if(entryOrigin(p))p.sendMessage(button("进入资源世界","/wq resource enter"));else p.sendMessage(button("指南针指向联络员","/wq resource navigate"));
  }
 }
 private void navigate(Player p){Location c=camp;if(c==null||p.getWorld()!=c.getWorld()){p.sendMessage("请先返回主世界；入口在"+campCoords()+"。");return;}p.setCompassTarget(c.clone());p.sendMessage("指南针已指向"+campCoords()+"；到达32格内即可进入。");}
 private boolean ready(Player p){return p.isOnline()&&!p.isDead()&&p.getGameMode()==GameMode.SURVIVAL&&!p.isInsideVehicle()
   &&p.getPassengers().isEmpty()&&!p.isGliding()&&combatRemaining(p)==0&&tpaIdle(p);}
 private void explainReady(Player p){long left=combatRemaining(p);if(left>0)p.sendMessage("战斗冷却还剩 "+left+" 秒。");else if(left<0)p.sendMessage("传送安全检查暂不可用，请稍后重试。");else p.sendMessage("请使用生存模式，离开载具、滑翔状态并结束其他传送后重试。");}
 private void enter(Player p){
  if(!available()||!actor.test(p)){p.sendMessage("资源世界尚不可进入。");return;}
  if(!entryOrigin(p)){p.sendMessage("请到"+campCoords()+"的32格范围内，或本人已登记营地附近的自有领地。");if(p.getWorld()==main())p.sendMessage(button("指南针导航","/wq resource navigate"));return;}
  if(!ready(p)){explainReady(p);return;}warp(p,true,false);
 }
 private void returnCamp(Player p,boolean contact){
  if(!isResourcePlayer(p)){p.sendMessage("你不在资源世界。");return;}
  if(!ready(p)){explainReady(p);return;}warp(p,false,contact);
 }
 private void cancelPending(Player p,String why){Pending t=pending.remove(p.getUniqueId());if(t!=null){t.task().cancel();if(p.isOnline())p.sendMessage("传送已取消："+why+"。");}}
 private static boolean withinWarmup(Location a,Location b){return a!=null&&b!=null&&a.getWorld()!=null&&a.getWorld()==b.getWorld()&&a.distanceSquared(b)<=.09;}
 private void warp(Player p,boolean enter,boolean contact){
  UUID id=p.getUniqueId();if(pending.containsKey(id)){p.sendMessage("已有传送等待。");return;}
  Location origin=p.getLocation().clone();p.sendMessage("5秒后传送，可转动视角；请保持原地并脱离战斗。");
  BukkitTask task=Bukkit.getScheduler().runTaskLater(plugin,()->{
   Pending q=pending.get(id);
   if(q==null)return;
   if(!validWarp(p,q,enter)){cancelPending(p,"条件已变化");return;}
   Location target=enter?entry:contact?camp:originLocation(p);
   if(target==null)target=enter?null:camp;
   if(target==null||target.getWorld()==null){cancelPending(p,"目标暂不可用");return;}
   final Location requested=target;
   if(!requested.getWorld().isChunkLoaded(requested.getBlockX()>>4,requested.getBlockZ()>>4)){
    try{requested.getWorld().getChunkAtAsync(requested,false).whenComplete((chunk,error)->Bukkit.getScheduler().runTask(plugin,()->{
     if(pending.get(id)!=q)return;
     finishWarp(p,q,enter,contact,error==null&&chunk!=null?requested:null);
    }));}catch(RuntimeException ex){finishWarp(p,q,enter,contact,null);}
   }else finishWarp(p,q,enter,contact,requested);
  },100);pending.put(id,new Pending(origin,task));
 }
 private boolean validWarp(Player p,Pending q,boolean enter){
  return ready(p)&&withinWarmup(q.start(),p.getLocation())&&(enter?available()&&actor.test(p)&&entryOrigin(p):isResourcePlayer(p));
 }
 private void finishWarp(Player p,Pending q,boolean enter,boolean contact,Location requested){
  UUID id=p.getUniqueId();if(pending.get(id)!=q)return;
  if(!validWarp(p,q,enter)){cancelPending(p,"条件已变化");return;}
  Location dest;
  if(enter){dest=entry;if(!safeAt(dest)&&dest!=null)dest=safeNear(dest,true);}
  else{
   Location current=contact?null:originLocation(p);
   dest=current!=null&&requested!=null&&current.equals(requested)&&safeAt(current)?current:camp;
   if(!safeAt(dest)&&dest!=null)dest=safeNear(dest,true);
  }
  if(!safeAt(dest)){cancelPending(p,"目标暂不可用");return;}
  pending.remove(id,q);
  String old=p.getPersistentDataContainer().get(returnKey,PersistentDataType.STRING);
  if(enter)recordOrigin(p,q.start());
  permit.put(id,dest.clone());
  try{
   boolean ok=p.teleport(dest,PlayerTeleportEvent.TeleportCause.PLUGIN);
   if(ok){
    if(enter)p.getPersistentDataContainer().set(playerEpoch,PersistentDataType.LONG,state.epoch());
    else {p.getPersistentDataContainer().remove(playerEpoch);p.getPersistentDataContainer().remove(returnKey);}
    try{p.saveData();}catch(RuntimeException ex){plugin.getLogger().warning("RESOURCE_PLAYER_SAVE_FAILED");}
    p.sendMessage(enter?"已进入资源世界。打开手册即可返回出发地点或联络员。":dest.equals(camp)?"已返回联络员附近。":"已返回出发地点。");
   }else{
    if(enter){if(old==null)p.getPersistentDataContainer().remove(returnKey);else p.getPersistentDataContainer().set(returnKey,PersistentDataType.STRING,old);}
    p.sendMessage("传送未完成。");
   }
  }finally{permit.remove(id);}
 }
 @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
 public void move(PlayerMoveEvent e){Pending q=pending.get(e.getPlayer().getUniqueId());Location to=e.getTo();if(q!=null&&!withinWarmup(q.start(),to))cancelPending(e.getPlayer(),"移动");}
 @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
 public void damage(EntityDamageEvent e){if(e.getEntity() instanceof Player p&&e.getFinalDamage()>0)cancelPending(p,"受到伤害");}
 static Entity attacker(Entity e){return e instanceof Projectile q&&q.getShooter() instanceof Entity shooter?shooter:e;}
 @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
 public void attack(EntityDamageByEntityEvent e){if(attacker(e.getDamager()) instanceof Player p&&e.getFinalDamage()>0)cancelPending(p,"攻击");}
 private boolean allowed(PlayerTeleportEvent e){
  Location to=e.getTo();if(to==null)return true;
  if(isResource(e.getFrom().getWorld())==isResource(to.getWorld()))return true;
  Location p=permit.get(e.getPlayer().getUniqueId());
  return p!=null&&p.getWorld()==to.getWorld()&&p.distanceSquared(to)<.01;
 }
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void teleport(PlayerTeleportEvent e){if(!allowed(e)){e.setCancelled(true);e.getPlayer().sendMessage("跨越资源世界只能使用规定入口及返回指令。");}}
 @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
 public void externalTeleport(PlayerTeleportEvent e){if(!permit.containsKey(e.getPlayer().getUniqueId()))cancelPending(e.getPlayer(),"其他传送");}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void portal(PlayerPortalEvent e){if(isResource(e.getFrom().getWorld())||e.getTo()!=null&&isResource(e.getTo().getWorld()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void entityPortal(EntityPortalEvent e){if(isResource(e.getFrom().getWorld())||e.getTo()!=null&&isResource(e.getTo().getWorld()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void entityTeleport(EntityTeleportEvent e){if(!(e.getEntity() instanceof Player)&&e.getTo()!=null&&isResource(e.getFrom().getWorld())!=isResource(e.getTo().getWorld()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void portalCreate(PortalCreateEvent e){if(isResource(e.getWorld()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void bed(PlayerBedEnterEvent e){if(isResourcePlayer(e.getPlayer())){e.setCancelled(true);e.getPlayer().sendMessage("资源世界不能设置永久出生点。");}}
 @EventHandler(priority=EventPriority.HIGHEST)
 public void respawn(PlayerRespawnEvent e){
  if(isResourcePlayer(e.getPlayer())||isResource(e.getRespawnLocation().getWorld())){
   e.getPlayer().getPersistentDataContainer().remove(returnKey);e.getPlayer().getPersistentDataContainer().remove(playerEpoch);
   Location c=camp;if(c!=null)e.setRespawnLocation(c.clone());
  }
 }
 static boolean resumeCombat(Long savedEpoch,long liveEpoch,String liveState,boolean safeWorld){return savedEpoch!=null&&savedEpoch==liveEpoch&&safeWorld&&Set.of("OPEN","CLOSING").contains(liveState);}
 @EventHandler(priority=EventPriority.HIGHEST)
 public void spawn(AsyncPlayerSpawnLocationEvent e){
  if(!isResource(e.getSpawnLocation().getWorld()))return;
  State snapshot=state;UUID id=e.getConnection().getProfile().getId();
  if(id!=null&&resumeCombat(combatLogoutEpoch.get(id),snapshot.epoch(),snapshot.state(),entry!=null&&enabled&&!rebuild))return;
  if(id!=null&&resumePeaceful(peacefulLogoutEpoch.get(id),snapshot.epoch(),snapshot.state(),entry!=null&&enabled&&!rebuild))return;
  Location c=camp;if(c!=null)e.setSpawnLocation(c.clone());
  else e.getConnection().disconnect(Component.text("资源世界关闭，联络员附近的安全点待检查，请稍后再试。"));
 }
 static boolean resumePeaceful(Long savedEpoch,long liveEpoch,String liveState,boolean safeWorld){return savedEpoch!=null&&savedEpoch==liveEpoch&&safeWorld&&"OPEN".equals(liveState);}
 private void persistPeacefulLogouts(){try{atomic(peacefulLogouts,peacefulLogoutEpoch);}catch(IOException e){plugin.getLogger().warning("RESOURCE_PEACEFUL_RECONNECT_WRITE_FAILED");}}
 private void persistCombatLogouts(){try{atomic(combatLogouts,combatLogoutEpoch);}catch(IOException e){plugin.getLogger().warning("RESOURCE_COMBAT_RECONNECT_WRITE_FAILED");}}
 @EventHandler(priority=EventPriority.MONITOR)
 public void join(PlayerJoinEvent e){Player p=e.getPlayer();Long peaceful=peacefulLogoutEpoch.remove(p.getUniqueId());
  if(peaceful!=null){persistPeacefulLogouts();if(isResourcePlayer(p))p.sendMessage("资源世界未重置，已继续上次探索。");}
  if(!isResourcePlayer(p)){
   Long visited=p.getPersistentDataContainer().get(playerEpoch,PersistentDataType.LONG);
   if(visited!=null&&safeAt(camp))p.teleport(camp,PlayerTeleportEvent.TeleportCause.PLUGIN);
   p.getPersistentDataContainer().remove(returnKey);p.getPersistentDataContainer().remove(playerEpoch);
  }
  Long old=combatLogoutEpoch.remove(p.getUniqueId());if(old!=null){
   if(isResourcePlayer(p)&&old==state.epoch()){rejoinUntil.put(p.getUniqueId(),System.nanoTime()+TimeUnit.SECONDS.toNanos(10));p.sendMessage("战斗中断线，已回到原位置；10秒后可尝试返回联络员附近。");}
   persistCombatLogouts();
  }}
 @EventHandler(priority=EventPriority.MONITOR)
 public void quit(PlayerQuitEvent e){Player p=e.getPlayer();UUID id=p.getUniqueId();Pending t=pending.remove(id);if(t!=null)t.task().cancel();
  if(isResourcePlayer(p)){
   if(combatRemaining(p)!=0){if(peacefulLogoutEpoch.remove(id)!=null)persistPeacefulLogouts();combatLogoutEpoch.put(id,state.epoch());persistCombatLogouts();}
   else {peacefulLogoutEpoch.put(id,state.epoch());persistPeacefulLogouts();}
  }
  rejoinUntil.remove(id);
 }
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void guard(PlayerCommandPreprocessEvent e){
  if(!isResourcePlayer(e.getPlayer()))return;
  String r=e.getMessage().substring(1).trim().toLowerCase(Locale.ROOT).split("\\s+",2)[0];
  if(r.contains(":"))r=r.substring(r.indexOf(':')+1);
  if(Set.of("sethome","delhome","camp","claim","landclaim","setwarp","warp","home","mv","mvtp","ns","noblesteeds","pets").contains(r)){
   e.setCancelled(true);e.getPlayer().sendMessage("资源世界不支持该操作，请使用 /wq resource return 返回联络员附近。");
  }
 }
 private boolean safeZone(Location l){Location s=entry;return l!=null&&s!=null&&isResource(l.getWorld())&&Math.abs(l.getX()-s.getX())<=8&&Math.abs(l.getZ()-s.getZ())<=8&&Math.abs(l.getY()-s.getY())<=8;}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void noHostileSpawn(CreatureSpawnEvent e){if(e.getEntity() instanceof Enemy&&safeZone(e.getLocation()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void noHostileTarget(EntityTargetLivingEntityEvent e){if(e.getEntity() instanceof Enemy&&e.getTarget() instanceof Player p&&safeZone(p.getLocation()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void noPadCombat(EntityDamageByEntityEvent e){Entity a=attacker(e.getDamager()),v=e.getEntity();if(a instanceof Player p&&safeZone(p.getLocation())&&(v instanceof Enemy||v instanceof Player)||v instanceof Player p2&&safeZone(p2.getLocation())&&(a instanceof Enemy||a instanceof Player))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void protectExplosion(EntityExplodeEvent e){if(isResource(e.getLocation().getWorld()))e.blockList().removeIf(this::landing);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void protectBlockExplosion(BlockExplodeEvent e){if(isResource(e.getBlock().getWorld()))e.blockList().removeIf(this::landing);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void protectFluid(BlockFromToEvent e){if(landing(e.getToBlock()))e.setCancelled(true);}
 private boolean landing(Block b){
  Location s=entry;return isResource(b.getWorld())&&s!=null&&Math.abs(b.getX()-s.getBlockX())<=4&&Math.abs(b.getZ()-s.getBlockZ())<=4&&Math.abs(b.getY()-s.getBlockY())<=4;
 }
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void breakLanding(BlockBreakEvent e){if(landing(e.getBlock()))e.setCancelled(true);}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
 public void placeLanding(BlockPlaceEvent e){if(landing(e.getBlock()))e.setCancelled(true);}
 private void maintain(String token){
  String outcome="REJECTED",detail="维护请求无效";
  try{
   if(!token.matches("[0-9a-f]{32}")||!Files.isRegularFile(request,LinkOption.NOFOLLOW_LINKS))return;
   JsonObject req=JsonParser.parseString(Files.readString(request)).getAsJsonObject();
   if(!token.equals(req.get("token").getAsString())||!KEY.toString().equals(req.get("world_key").getAsString())
      ||Math.abs(Instant.now().getEpochSecond()-req.get("issued_at").getAsLong())>120)return;
   String action=req.get("action").getAsString();Files.delete(request);
   if(!enabled||!chapterOpen()||!Bukkit.getOnlinePlayers().isEmpty()||Bukkit.isTickingWorlds()){
    detail="服务器非空闲、章节或功能未开放";return;}
   if(camp==null){refreshCamp();if(camp==null){detail="联络员附近安全点未验证";return;}}
   State old=state;boolean create=old.epoch()==0&&"LOCKED".equals(old.state())&&"provision".equals(action);
   boolean reset=old.epoch()>0&&"CLOSING".equals(old.state())&&auto()&&"reset".equals(action);
   boolean rebuildNow=rebuild&&"FAILED".equals(old.state())&&"rebuild".equals(action);
   // Manual supervised reset runs only on exact stable resource world, even before auto-reset is enabled.
   boolean supervised=old.epoch()>0&&"OPEN".equals(old.state())&&"supervised-reset".equals(action);
   if(!create&&!reset&&!rebuildNow&&!supervised){detail="状态不允许本次操作";return;}
   if(!Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core")||!nativePoliciesExpected()){detail="Multiverse-Core 或末世/领地规则未加载";return;}
   World w=world();
   if(create&&(w!=null||Files.exists(root.resolve(RELATIVE),LinkOption.NOFOLLOW_LINKS))){detail="存在既有世界，拒绝覆盖";return;}
   if(!create&&(!matches(w,old)||!w.getPlayers().isEmpty())){detail="原世界身份或空闲状态未验证";return;}
   if(!create&&!rebuildNow&&(!verifyRules(w)||!nativePolicies(w))){detail="重置前保护规则不一致，拒绝删除；请管理员检查";return;}
   if(Files.getFileStore(root).getUsableSpace()<10L*1024*1024*1024){detail="磁盘余量不足";return;}
   persist(old.set("RESETTING",eligible,auto(),true,true,"维护中"));entry=null;
   long seed;do{seed=ThreadLocalRandom.current().nextLong();}while(seed==old.seed());
   try{
    World fresh=MultiverseResourceAdapter.regenerate(create,w,seed);
    if(!identity(fresh)||fresh.getSeed()!=seed||!fresh.getPlayers().isEmpty())throw new IllegalStateException("world identity mismatch");
    World m=main();if(m==null)throw new IllegalStateException("main world missing");
    fresh.getWorldBorder().setCenter(0,0);fresh.getWorldBorder().setSize(radius*2.0);
    fresh.setDifficulty(m.getDifficulty());fresh.setPVP(m.getPVP());
    fresh.setGameRule(GameRule.KEEP_INVENTORY,m.getGameRuleValue(GameRule.KEEP_INVENTORY));
    fresh.setGameRule(GameRule.DO_MOB_SPAWNING,m.getGameRuleValue(GameRule.DO_MOB_SPAWNING));
    if(!verifyRules(fresh)||!nativePolicies(fresh))throw new IllegalStateException("world policy mismatch");
    entry=safeNear(fresh.getSpawnLocation(),false);if(entry==null)throw new IllegalStateException("unsafe spawn");
    fresh.save();
    long next=Instant.now().plus(Duration.ofDays(days)).getEpochSecond();
    persist(new State(1,KEY.toString(),Math.addExact(old.epoch(),1),seed,"OPEN",fresh.getUID().toString(),RELATIVE,next,true,auto(),false,false,"生成并核对"));
    if(rebuildNow){Files.move(marker,marker.resolveSibling(".vmc-offsite.rebuilt-"+token+".json"),StandardCopyOption.ATOMIC_MOVE);rebuild=false;}
    outcome="SUCCESS";detail="epoch "+state.epoch()+" ready";
   }catch(IOException|RuntimeException|LinkageError ex){fail("维护失败："+ex.getClass().getSimpleName()+" "+ex.getMessage());outcome="FAILED";detail="资源世界入口关闭";}
  }catch(Exception|LinkageError e){fail("维护请求失败："+e.getClass().getSimpleName());outcome="FAILED";detail="维护请求失败";}
  finally{if(token.matches("[0-9a-f]{32}"))try{atomic(result,Map.of("token",token,"status",outcome,"detail",detail,"epoch",state.epoch(),"at",Instant.now().getEpochSecond()));}
   catch(IOException e){plugin.getLogger().severe("RESOURCE_RESULT_WRITE_FAILED "+token);}}
 }
 @Override public void close(){closed=true;if(heartbeat!=null)heartbeat.cancel();pending.values().forEach(t->t.task().cancel());pending.clear();permit.clear();rejoinUntil.clear();}
}
