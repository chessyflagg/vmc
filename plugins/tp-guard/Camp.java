package io.wasteland.tpguard;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;
import java.util.*;
import pt.henrique.tphandler.TPHandler;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;

/** Native /home, /sethome command registrations are reused; TPHandler's standalone home feature stays disabled.
 * XP + location/count/cooldown are saved together in the existing player data file, no external database.
 */
final class Camp implements Listener,CommandExecutor {
    final Guard plugin;
    final TPHandler tp;
    final NamespacedKey key;
    final NamespacedKey couponMarker;
    private CampCouponBridge coupon; private boolean couponApiUnavailable;
    final PluginCommand home,sethome,camp;
    final CommandExecutor oldHome,oldSet;
    final Map<UUID,Pending> pending=new HashMap<>();
    static final String PERM="wasteland.camp";
    static final int WARMUP=200; // ten seconds without movement or damage
    static final String MAIN_WORLD="wasteland";
    static final Set<Material> HAZARDS=EnumSet.of(Material.LAVA,Material.WATER,Material.FIRE,Material.SOUL_FIRE,
            Material.CACTUS,Material.MAGMA_BLOCK,Material.CAMPFIRE,Material.SOUL_CAMPFIRE,Material.POWDER_SNOW,
            Material.SWEET_BERRY_BUSH,Material.NETHER_PORTAL,Material.END_PORTAL,Material.END_GATEWAY,
            Material.WITHER_ROSE,Material.POINTED_DRIPSTONE);
    static final class Pending {
        final Location from,target;final CampState state;BukkitTask task;boolean arriving;
        Pending(Location a,Location b,CampState s){from=a;target=b;state=s;}
    }
    Camp(Guard g,TPHandler handler) {
        plugin=g;tp=handler;key=new NamespacedKey(plugin,"camp_v1");couponMarker=new NamespacedKey(plugin,"camp_coupon_pending_v1");
        if(tp.getConfig().getBoolean("home.enabled",true))throw new IllegalStateException("native home must stay disabled");
        home=Objects.requireNonNull(tp.getCommand("home"));
        sethome=Objects.requireNonNull(tp.getCommand("sethome"));
        camp=Objects.requireNonNull(plugin.getCommand("camp"));
        oldHome=home.getExecutor();oldSet=sethome.getExecutor();
        home.setExecutor(this);sethome.setExecutor(this);camp.setExecutor(this);
    }
    void close(){
        home.setExecutor(oldHome);sethome.setExecutor(oldSet);
        for(Pending q:pending.values())if(q.task!=null)q.task.cancel();
        pending.clear();
    }
    private static void msg(Player p,String m){p.sendMessage("§8[§a营地§8] §r"+m);}
    private boolean available(Player p){
        if(!p.hasPermission(PERM)){msg(p,"§c没有营地使用权限。");return false;}
        if(tp.getConfig().getBoolean("home.enabled",true)){msg(p,"§c营地暂不可用，请联系服主。");return false;}
        return true;
    }
    private CampState read(Player p){return CampState.decode(p.getPersistentDataContainer().get(key,PersistentDataType.STRING));}
    String raw(Player p){return p.getPersistentDataContainer().get(key,PersistentDataType.STRING);}
    void raw(Player p,String value){if(value==null)p.getPersistentDataContainer().remove(key);else p.getPersistentDataContainer().set(key,PersistentDataType.STRING,value);}
    void save(Player p,CampState next){raw(p,next.encode());p.saveData();}
    private CampCouponBridge coupon(){
        if(coupon!=null)return coupon;
        if(couponApiUnavailable)return null;
        try{
            var wp=Bukkit.getPluginManager().getPlugin("WastelandProgression");
            if(wp==null||!wp.isEnabled())return null;
            Class.forName("io.wasteland.progression.api.AccountEntitlementService",false,wp.getClass().getClassLoader()).getMethod("ownConsumeTransaction",String.class,UUID.class);
            coupon=new CampCouponBridge(this);return coupon;
        }catch(ReflectiveOperationException|LinkageError|RuntimeException ex){couponApiUnavailable=true;return null;}
    }
    private boolean reconcileCoupon(Player p){
        try{var c=coupon();return c!=null?c.reconcile(p):p.getPersistentDataContainer().get(couponMarker,PersistentDataType.STRING)==null;}
        catch(RuntimeException|LinkageError ex){return false;}
    }
    private static boolean main(World w){return w!=null&&w.getEnvironment()==World.Environment.NORMAL&&MAIN_WORLD.equals(w.getName());}
    private static boolean owns(Player p,Location l){
        try {
            var api=LandClaimAPI.getInstance();if(api==null)return false;
            var claim=api.getClaimAt(l);
            return claim!=null&&api.isOwner(claim,p.getUniqueId())&&!claim.isBanned(p.getUniqueId());
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    private static boolean harmless(Block b){return !b.isLiquid()&&!HAZARDS.contains(b.getType());}
    private static boolean safe(Location l){
        if(l.getWorld()==null||!l.getWorld().isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4))return false;
        if(l.getBlockY()<=l.getWorld().getMinHeight()||l.getBlockY()+1>=l.getWorld().getMaxHeight())return false;
        Block feet=l.getBlock(),head=feet.getRelative(0,1,0),floor=feet.getRelative(0,-1,0);
        return feet.isPassable()&&head.isPassable()&&floor.getType().isSolid()&&harmless(feet)&&harmless(head)&&harmless(floor);
    }
    private boolean otherTeleport(Player p){
        UUID id=p.getUniqueId();
        return tp.getTpaManager().hasActiveSession(id)||tp.getTeleportManager().hasActiveWarmup(id);
    }
    private void status(Player p,CampState s){
        if(s==null){msg(p,"§f未设置营地。站在自己的主世界领地内输入 §a/sethome§f，前5次免费。");return;}
        long seconds=s.cooldownSeconds(System.currentTimeMillis());
        msg(p,"§f位置："+(int)Math.floor(s.x())+" "+(int)Math.floor(s.y())+" "+(int)Math.floor(s.z())+
                "；剩余免费设点 "+s.freeLeft()+" 次；"+(seconds>0?"回家冷却 "+seconds+" 秒。":"可使用 /home 回家。"));
        msg(p,"§7第6次起重设需55点经验，回家免费；同维度等待10秒，可转动视角；离开原位置、受伤或战斗取消。");
        var c=coupon();if(c!=null&&c.balance(p)>0)msg(p,"§a营地重设券："+c.balance(p)+" 张；/sethome 可选择用券或经验。");
    }
    @Override public boolean onCommand(CommandSender sender,Command cmd,String label,String[] args){
        if(!(sender instanceof Player p)){sender.sendMessage("营地命令仅玩家在游戏中使用。");return true;}
        if(!available(p))return true;
        String action=cmd==home?"go":cmd==sethome?"set":args.length==1?args[0].toLowerCase(Locale.ROOT):"status";
        String payment=cmd==sethome&&args.length==1?args[0].toLowerCase(Locale.ROOT):"";
        if((cmd==home&&args.length!=0)||(cmd==sethome&&(args.length>1||(!payment.isEmpty()&&!Set.of("xp","coupon").contains(payment))))){msg(p,"§e用法：/"+cmd.getName()+(cmd==sethome?" [xp|coupon]":""));return true;}
        try{
            boolean ready=reconcileCoupon(p);
            if(!ready&&!action.equals("status")){msg(p,"§c上一次营地券事务待核对，暂不可修改或返回营地。");return true;}
            CampState s=read(p);
            switch(action){
                case "set" -> {if(!p.hasPermission("tphandler.sethome"))msg(p,"§c没有设点权限。");else set(p,s,payment);}
                case "go" -> {if(!p.hasPermission("tphandler.home"))msg(p,"§c没有回家权限。");else go(p,s);}
                case "status" -> status(p,s);
                default -> msg(p,"§e用法：/camp status | /sethome | /home");
            }
        }catch(RuntimeException|LinkageError e){plugin.getLogger().warning("camp command failed: "+e.getClass().getSimpleName());msg(p,"§c营地数据或保护检查暂不可用，请联系服主。");}
        return true;
    }
    private void set(Player p,CampState old,String payment){
        if(pending.containsKey(p.getUniqueId())||otherTeleport(p)){msg(p,"§c传送过程中不能重设营地。");return;}
        Location l=p.getLocation();
        if(!main(l.getWorld())||!owns(p,l)){msg(p,"§c只能在本人主世界领地内设置营地。");return;}
        // Store the exact safe block center and current standing height, not an arbitrary target.
        l.setX(l.getBlockX()+0.5);l.setZ(l.getBlockZ()+0.5);
        if(!safe(l)){msg(p,"§c当前位置不安全，请站在坚实地面且头顶留空。");return;}
        if(old!=null&&old.sameBlock(l.getWorld().getUID(),l.getX(),l.getY(),l.getZ())){msg(p,"§e这里已经是营地，不计次数、不扣经验。");return;}
        int cost=old==null?0:old.resetCost();
        int xp=p.calculateTotalExperiencePoints();
        var c=coupon();long balance=c==null?0:c.balance(p);
        boolean useCoupon=cost>0&&"coupon".equals(payment);
        if(cost>0&&payment.isEmpty()&&balance>0){
            msg(p,"§e重设营地需55点经验或1张营地重设券（持有 "+balance+" 张）。");
            p.sendMessage(net.kyori.adventure.text.Component.text("【用券重设】").color(net.kyori.adventure.text.format.NamedTextColor.GREEN).clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/sethome coupon"))
                    .append(net.kyori.adventure.text.Component.text("  【用经验重设】").color(net.kyori.adventure.text.format.NamedTextColor.YELLOW).clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/sethome xp"))));return;
        }
        if(useCoupon&&(c==null||balance<1)){msg(p,"§c没有可用营地重设券；可用 /sethome xp 按原规则重设。");return;}
        if(!useCoupon&&xp<cost){msg(p,"§c重设需要55点经验，你目前只有 "+xp+" 点。");return;}
        int used=old==null?1:Math.addExact(old.used(),1);
        CampState next=new CampState(l.getWorld().getUID(),l.getX(),l.getY(),l.getZ(),l.getYaw(),l.getPitch(),used,old==null?0:old.ready());
        if(useCoupon){
            if(c.apply(p,next))msg(p,"§a营地已设置，消耗1张营地重设券，未扣经验。");
            else msg(p,"§e重设券事务未确认，请使用 /camp status 核对；不要重复操作。");
            return;
        }
        String original=raw(p);int total=p.getTotalExperience(),level=p.getLevel();float pct=p.getExp();
        try{
            if(cost>0){p.setExperienceLevelAndProgress(xp-cost);if(p.calculateTotalExperiencePoints()!=xp-cost)throw new IllegalStateException("XP charge mismatch");}
            save(p,next);
        }catch(RuntimeException|LinkageError ex){
            p.setLevel(level);p.setExp(pct);p.setTotalExperience(total);raw(p,original);
            try{p.saveData();}catch(RuntimeException saveEx){plugin.getLogger().warning("camp rollback save failed");}
            throw ex;
        }
        msg(p,"§a营地已设置。"+(cost>0?"已消耗55点经验。":"剩余免费设点 "+next.freeLeft()+" 次。"));
    }
    private void go(Player p,CampState s){
        UUID id=p.getUniqueId();
        if(s==null){msg(p,"§e请先在本人主世界领地使用 /sethome。");return;}
        if(pending.containsKey(id)||otherTeleport(p)){msg(p,"§e已有传送正在进行。");return;}
        long seconds=s.cooldownSeconds(System.currentTimeMillis());
        if(seconds>0){msg(p,"§c还需等待 "+seconds+" 秒才能回家。");return;}
        World w=Bukkit.getWorld(s.world());
        if(!main(w)||!w.equals(p.getWorld())){msg(p,"§c只能在营地所在的主世界维度回家。");return;}
        if(!combatClear(p)){msg(p,"§c战斗中暂不能回家，请脱离战斗后重试。");return;}
        Location l=new Location(w,s.x(),s.y(),s.z(),s.yaw(),s.pitch());
        // Claim index lookup is independent of chunk loading.
        if(!owns(p,l)){msg(p,"§c营地已不属于你，需在自己的领地重新设置。");return;}
        Pending q=new Pending(p.getLocation(),l,s);pending.put(id,q);
        msg(p,"§e10秒后返回营地，可转动视角；离开原位置、受伤、战斗或其他传送会取消。");
        q.task=Bukkit.getScheduler().runTaskLater(plugin,()->loadAndArrive(id,q),WARMUP);
    }
    private boolean valid(Player p,Pending q){
        return p!=null&&p.isOnline()&&!p.isDead()&&p.getWorld().equals(q.from.getWorld())&&withinWarmup(q.from,p.getLocation())&&combatClear(p)
                &&!otherTeleport(p)&&Objects.equals(q.state,read(p))&&owns(p,q.target);
    }
    private void loadAndArrive(UUID id,Pending q){
        if(pending.get(id)!=q)return;
        Player p=Bukkit.getPlayer(id);
        try{
            if(!valid(p,q)){cancel(id,"§c营地条件已变化，回家取消。");return;}
            World w=q.target.getWorld();
            // Async load existing chunk only; no new terrain generation or persistent force-load.
            w.getChunkAtAsync(q.target,false).whenComplete((chunk,error)->Bukkit.getScheduler().runTask(plugin,()->{
                if(pending.get(id)!=q)return;
                Player player=Bukkit.getPlayer(id);
                try{
                    if(error!=null||chunk==null||!valid(player,q)||!safe(q.target)){cancel(id,"§c营地不可用或落点不安全，未进入冷却。");return;}
                    String original=raw(player);q.arriving=true;
                    CampState cooled=q.state.cooldown(System.currentTimeMillis());
                    // Save cooldown before travel to prevent disconnect/restart bypass; revert on a rejected arrival.
                    try{save(player,cooled);if(!player.teleport(q.target,PlayerTeleportEvent.TeleportCause.PLUGIN)){
                            raw(player,original);player.saveData();msg(player,"§c传送未完成，未进入冷却。");
                        }else{msg(player,"§a已返回营地，冷却5分钟。");}
                    }catch(RuntimeException|LinkageError ex){raw(player,original);try{player.saveData();}catch(RuntimeException ignored){}msg(player,"§c回家失败，请稍后再试。");}
                    finally{pending.remove(id,q);}
                }catch(RuntimeException|LinkageError ex){cancel(id,"§c营地检查失败，回家取消。");}
            }));
        }catch(RuntimeException|LinkageError ex){cancel(id,"§c营地不可用，回家取消。");}
    }
    // Only warmup tolerates tiny position jitter; destination checks remain exact.
    private static boolean withinWarmup(Location a,Location b){
        if(a==null||b==null||a.getWorld()==null||a.getWorld()!=b.getWorld())return false;
        return a.distanceSquared(b)<=0.09;
    }
    private boolean combatClear(Player p){
        try{
            var api=LandClaimAPI.getInstance();
            if(api==null||api.isInCombat(p)||tp.getCombatLogHook().isInCombat(p))return false;
            var progression=Bukkit.getPluginManager().getPlugin("WastelandProgression");
            return progression==null||!progression.isEnabled()||io.wasteland.progression.api.CouponCombatGate.clear(p);
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    private static boolean samePosition(Location a,Location b){return a.getWorld().equals(b.getWorld())&&a.getX()==b.getX()&&a.getY()==b.getY()&&a.getZ()==b.getZ();}
    private void cancel(UUID id,String reason){
        Pending q=pending.remove(id);if(q==null)return;if(q.task!=null)q.task.cancel();
        Player p=Bukkit.getPlayer(id);if(p!=null&&p.isOnline()&&reason!=null)msg(p,reason);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void move(PlayerMoveEvent e){
        if(e instanceof PlayerTeleportEvent)return;
        Pending q=pending.get(e.getPlayer().getUniqueId());
        if(q!=null&&!q.arriving&&!withinWarmup(q.from,e.getTo()))cancel(e.getPlayer().getUniqueId(),"§c移动了，回家取消。");
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void damage(EntityDamageEvent e){if(e.getEntity() instanceof Player p)cancel(p.getUniqueId(),"§c受到伤害，回家取消。");}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void attack(EntityDamageByEntityEvent e){
        if(e.getFinalDamage()<=0)return;
        var attacker=e.getDamager();
        if(attacker instanceof Projectile shot&&shot.getShooter() instanceof org.bukkit.entity.Entity shooter)attacker=shooter;
        if(attacker instanceof Player p)cancel(p.getUniqueId(),"§c进入战斗，回家取消。");
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void other(PlayerTeleportEvent e){
        Pending q=pending.get(e.getPlayer().getUniqueId());
        if(q!=null&&!q.arriving)cancel(e.getPlayer().getUniqueId(),"§c发生其他传送，回家取消。");
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void validateArrival(PlayerTeleportEvent e){
        Pending q=pending.get(e.getPlayer().getUniqueId());
        if(q==null||!q.arriving)return;
        if(e.getCause()!=PlayerTeleportEvent.TeleportCause.PLUGIN||e.getTo()==null||!samePosition(q.target,e.getTo())||!owns(e.getPlayer(),e.getTo())||!safe(e.getTo()))e.setCancelled(true);
    }
    @EventHandler public void join(PlayerJoinEvent e){if(!reconcileCoupon(e.getPlayer()))msg(e.getPlayer(),"§e营地券事务待核对，可联系管理员。");}
    @EventHandler public void quit(PlayerQuitEvent e){cancel(e.getPlayer().getUniqueId(),null);}
    @EventHandler public void death(PlayerDeathEvent e){cancel(e.getEntity().getUniqueId(),null);}
}
