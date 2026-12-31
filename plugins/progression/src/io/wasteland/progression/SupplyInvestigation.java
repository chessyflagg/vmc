package io.wasteland.progression;
import com.deleted.xapocalypse.xApocalypse;
import io.wasteland.progression.api.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.IOException;
import java.util.*;
import java.util.function.*;
/** Single scene-bound action coordinator. Uses Expansion's tick; no extra scheduler or chunk tickets. */
final class SupplyInvestigation implements Listener {
    static final NamespacedKey KEY=NamespacedKey.fromString("wastelandprogression:supply_investigation");
    static boolean owned(Entity e){return e.getPersistentDataContainer().has(KEY,PersistentDataType.STRING);}
    private final JavaPlugin plugin;private final xApocalypse xa;private final String world;
    private final RegionQueryService regions;private final RegionSpawnBudget budget;private final ExpansionLedger db;
    private final IntSupplier era;private final BooleanSupplier allowed,safe;
    private final Set<UUID> joined=new LinkedHashSet<>();private final Map<UUID,Zombie> mobs=new LinkedHashMap<>();
    private RegionSnapshot site;private ExpansionLedger.Cycle cycle;private UUID eventId;
    private RegionSpawnBudget.ActivityLease lease;private long starts,deadline;
    private SupplyInvestigationRound round;private boolean closed,failed;
    SupplyInvestigation(JavaPlugin plugin,xApocalypse xa,String world,RegionQueryService regions,RegionSpawnBudget budget,ExpansionLedger db,
                        IntSupplier era,BooleanSupplier allowed,BooleanSupplier safe)throws IOException{
        this.plugin=plugin;this.xa=xa;this.world=world;this.regions=regions;this.budget=budget;this.db=db;this.era=era;this.allowed=allowed;this.safe=safe;
        // Old common defense ownership remains on our entities solely for global natural-kill exclusion.
        // Remove only our secondary tag; never touch the independent mainline/ordinary defense.
        for(World w:plugin.getServer().getWorlds())for(Zombie z:w.getEntitiesByClass(Zombie.class))if(owned(z))z.remove();
        for(var c:db.cycles())if(SupplyInvestigationPolicy.isCycle(c)&&db.supplyState(c).equals("STARTED"))db.supplyAbort(c,db.supplyEvent(c),false,null,System.currentTimeMillis());
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        plugin.getLogger().info("SUPPLY_INVESTIGATION_READY shared-budget existing-expansion-tick");
    }
    boolean running(){return cycle!=null;}
    private boolean enabled(){return !closed&&!failed&&plugin.getConfig().getBoolean("special-supply-investigation-enabled",false);}
    private boolean healthy(){return !closed&&!failed&&allowed.getAsBoolean()&&safe.getAsBoolean();}
    private RegionSnapshot currentSite(){
        if(!regions.isBusinessAvailable())return null;var r=regions.getRegion(SupplyInvestigationPolicy.SITE).orElse(null);
        if(!DefenseEvent.ready(r)||!world.equals(r.world())||r.centerX()!=36||r.centerY()!=72||r.centerZ()!=36)return null;
        var w=plugin.getServer().getWorld(world);if(w==null||!publicChunk(new Location(w,36.5,72,36.5)))return null;
        return r;
    }
    boolean canOffer(){return enabled()&&healthy()&&!running()&&budget.activeLease().isEmpty()&&currentSite()!=null;}
    private boolean publicChunk(Location l){
        if(l==null||l.getWorld()==null||!world.equals(l.getWorld().getName())||!l.getWorld().isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4)||!regions.isProtectedCoreChunk(world,l.getBlockX()>>4,l.getBlockZ()>>4))return false;
        if(!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin"))return false;
        try{var api=LandClaimAPI.getInstance();if(api==null)return false;var claim=api.getClaimAt(world,l.getBlockX()>>4,l.getBlockZ()>>4);return claim==null||claim.isAdminClaim();}catch(RuntimeException|LinkageError ex){return false;}
    }
    private boolean inside(Location l,int radius){
        return publicChunk(l)&&ActivityTracking.inRange(new int[]{36,72,36,radius},l.getX(),l.getY(),l.getZ());
    }
    private boolean local(Player p,int radius){
        return p!=null&&p.isOnline()&&!p.isDead()&&!p.isOp()&&p.getGameMode()==GameMode.SURVIVAL&&inside(p.getLocation(),radius);
    }
    private boolean member(Player p){return cycle!=null&&p!=null&&joined.contains(p.getUniqueId())&&local(p,12);}
    private List<Player> present(){return joined.stream().map(plugin.getServer()::getPlayer).filter(p->local(p,12)).toList();}
    private void notifyMembers(String msg){for(var id:joined){Player p=plugin.getServer().getPlayer(id);if(p!=null)p.sendMessage(msg);}}
    String status(ExpansionLedger.Cycle c){
        String state=db.supplyState(c);
        if(state.equals("ABORTED"))return "本次现场行动已中止，不会重复生成敌人";
        if(state.equals("STARTED")&&!Objects.equals(c,cycle))return "本次现场行动已中止，不会重复生成敌人";
        if(Objects.equals(c,cycle)){
            if(round==null)return "现场报名中，最多四人；"+Math.max(0,(starts-System.currentTimeMillis()+999)/1000)+"秒后开始";
            return "拦截感染者："+mobs.size()+"只待击退；"+Math.max(0,(deadline-System.currentTimeMillis()+999)/1000)+"秒";
        }return "";
    }
    void act(Player p,ExpansionLedger.Cycle c,ExpansionLedger.Goal g,long now)throws IOException{
        if(!SupplyInvestigationPolicy.isCycle(c)||!db.open(c,now,era.getAsInt())||db.pending().isPresent()||!healthy()){
            p.sendMessage("§e行动暂不可用：请等待服务器恢复安全条件。");return;}
        var r=currentSite();
        if(r==null||!local(p,g.id().equals(SupplyInvestigationPolicy.COMBAT)?12:8)){
            p.sendMessage("§e请在已核验开放的旧信号站 (36,72,36) 公共区域内操作。");return;}
        switch(g.id()){
            case SupplyInvestigationPolicy.CLUE -> {
                if(!enabled()){p.sendMessage("§7现场行动已暂停新开。");return;}
                if(db.supplyClue(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage("§a找到遗失运输记录。下一步：在信号站点击「拦截感染者」开始报名。");
                else p.sendMessage("§7线索已调查或当前不可操作。");
            }
            case SupplyInvestigationPolicy.COMBAT -> {
                if(!enabled()){p.sendMessage("§7现场行动已暂停新开。");return;}
                if(cycle!=null){
                    if(!cycle.equals(c)||round!=null||now>=starts||joined.size()>=4&&!joined.contains(p.getUniqueId())||!site.equals(r)){p.sendMessage("§e行动已开始或报名已结束。");return;}
                    joined.add(p.getUniqueId());p.sendMessage("§a已报名，留在站点；"+Math.max(1,(starts-now+999)/1000)+"秒后开始。");return;
                }
                if(db.count(c,c.goals().get(0))!=1){p.sendMessage("§e先在现场调查线索。");return;}
                if(!db.supplyState(c).equals("NONE")){p.sendMessage("§e本次拦截已结束或中止。");return;}
                if(c.end()-now<SupplyInvestigationPolicy.START_MIN_MS){p.sendMessage("§e本次事件剩余时间不足，请等待下次机会。");return;}
                if(budget.activeLease().isPresent()||!capacity()){p.sendMessage("§e其他战斗正在进行或怪物预算不足，请稍后重试。");return;}
                UUID id=UUID.randomUUID();
                // Lease includes local enrollment; competing air drops, defense, and mainline may not acquire.
                var reservation=budget.tryAcquireActivityLease(r.id(),id.toString(),SupplyInvestigationPolicy.MOB_COUNT,SupplyInvestigationPolicy.JOIN_MS+SupplyInvestigationPolicy.BATTLE_MS+30000L).orElse(null);
                if(reservation==null){p.sendMessage("§e暂时无法取得活动预算。");return;}
                lease=reservation;
                boolean persisted=false;
                try{persisted=reservation.reservedBudget()==SupplyInvestigationPolicy.MOB_COUNT&&db.supplyStart(c,id,now,era.getAsInt());}
                finally{if(!persisted)release();}
                if(!persisted){p.sendMessage("§e本次无法开始拦截。");return;}
                site=r;cycle=c;eventId=id;joined.add(p.getUniqueId());starts=now+SupplyInvestigationPolicy.JOIN_MS;deadline=starts+SupplyInvestigationPolicy.BATTLE_MS;
                plugin.getServer().broadcastMessage("§6【失联补给调查】§f旧信号站现场报名20秒；到站后 /menu events 点击「拦截感染者」加入（最多4人）。");
                plugin.getLogger().info("SUPPLY_INVESTIGATION_START cycle="+c.key()+" event="+id);
            }
            case SupplyInvestigationPolicy.RECOVER -> {
                if(db.supplyRecover(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage("§a遗失补给已回收，本次现场行动完成。返回联络员附近领取奖励。");
                else p.sendMessage("§e须完成本场拦截且有有效战斗贡献的玩家，才能在现场回收。");
            }
            default -> p.sendMessage("§e未知操作");
        }
    }
    private boolean capacity(){World w=plugin.getServer().getWorld(world);return w!=null&&xa.getUtils().countManagedZombies(w)+mobs.size()+SupplyInvestigationPolicy.MOB_COUNT<=budget.currentGlobalCap();}
    private boolean leaseMatches(){return lease!=null&&eventId!=null&&budget.activeLease().filter(l->l.equals(lease)&&l.regionId().equals(SupplyInvestigationPolicy.SITE)&&l.activityId().equals(eventId.toString())&&l.reservedBudget()==SupplyInvestigationPolicy.MOB_COUNT).isPresent();}
    void tick(long now){
        if(!running())return;
        try{
            if(!enabled()||!healthy()||!Objects.equals(currentSite(),site)||!leaseMatches()||db.pending().isPresent()){abort(false,"现场条件改变");return;}
            if(now>=deadline||now>=cycle.end()){abort(true,"现场行动超时");return;}
            var present=present();
            if((round==null||!round.complete())&&present.isEmpty()){abort(true,"参与者已离场");return;}
            if(round==null){
                if(now<starts)return;
                if(!capacity()){abort(false,"怪物预算不足");return;}
                joined.retainAll(present.stream().map(Player::getUniqueId).toList());
                round=new SupplyInvestigationRound(joined);
                if(!spawn(present)){abort(false,"没有合适的公共战斗位置");return;}
                notifyMembers("§6拦截开始：2只感染者和1只装甲巡卫。击退全部后，在现场点击「回收补给」。");
            }
            for(Zombie z:mobs.values())if(!z.isValid()||!belongs(z)||!inside(z.getLocation(),12)){abort(false,"目标离开安全范围");return;}
            if(round.complete()){
                if(!leaseMatches()){abort(false,"预算租约已改变");return;}
                String leaseId=lease.leaseId();
                if(!release()){abort(false,"预算清理失败");return;}
                if(db.supplyCombat(cycle,eventId,leaseId,round,now,era.getAsInt())){
                    notifyMembers("§a已击退拦截敌人！请在8格内点击「回收补给」，完成现场行动。");
                    plugin.getLogger().info("SUPPLY_INVESTIGATION_COMBAT_CLEARED cycle="+cycle.key());
                    clear();
                }else abort(false,"战斗回执不可用");
            }
        }catch(Exception|LinkageError ex){failed=true;plugin.getLogger().warning("SUPPLY_INVESTIGATION_ISOLATED "+ex.getClass().getSimpleName());abort(false,"内部校验异常");}
    }
    private void abort(boolean natural,String why){
        if(!running()){release();clear();return;}
        try{db.supplyAbort(cycle,eventId,natural,round,System.currentTimeMillis());notifyMembers("§e失联补给调查中止："+why+"。本次不重复生成敌人。");plugin.getLogger().info("SUPPLY_INVESTIGATION_ABORT cycle="+cycle.key()+" "+why);}
        catch(Exception|LinkageError ex){failed=true;plugin.getLogger().warning("SUPPLY_INVESTIGATION_ABORT_UNCERTAIN "+ex.getClass().getSimpleName());}
        finally{release();clear();}
    }
    private boolean release(){
        if(lease==null)return true;String id=lease.leaseId();lease=null;
        boolean ok=DefenseLeaseRelease.release(budget,id,x->plugin.getLogger().warning("SUPPLY_INVESTIGATION_LEASE "+x));if(!ok)failed=true;return ok;
    }
    private void clear(){
        for(Zombie z:mobs.values())try{if(z.isValid()&&belongs(z))z.remove();}catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("SUPPLY_INVESTIGATION_CLEANUP "+ex.getClass().getSimpleName());}
        mobs.clear();joined.clear();cycle=null;site=null;eventId=null;round=null;starts=deadline=0;
    }
    void close(){if(closed)return;closed=true;abort(false,"服务器维护");HandlerList.unregisterAll(this);}
    private boolean belongs(Entity e){return eventId!=null&&eventId.toString().equals(e.getPersistentDataContainer().get(KEY,PersistentDataType.STRING));}
    private List<Location> positions(List<Player> members){
        World w=plugin.getServer().getWorld(world);if(w==null)return List.of();List<Location> list=new ArrayList<>(),choices=new ArrayList<>();
        for(int dx=-8;dx<=8;dx++)for(int dz=-8;dz<=8;dz++){
            int dd=dx*dx+dz*dz;if(dd<9||dd>90)continue;
            for(int dy=-2;dy<=2;dy++){
                Location l=new Location(w,36.5+dx,72+dy,36.5+dz);
                if(!inside(l,12)||!publicChunk(l.clone().add(-1,0,-1))||!publicChunk(l.clone().add(1,0,1))||!publicChunk(l.clone().add(-1,0,1))||!publicChunk(l.clone().add(1,0,-1)))continue;
                if(regions.isProtectedAnchor(l)||regions.isProtectedAnchor(l.clone().add(0,-1,0))||regions.isProtectedAnchor(l.clone().add(0,1,0)))continue;
                Block floor=l.clone().add(0,-1,0).getBlock(),feet=l.getBlock(),head=l.clone().add(0,1,0).getBlock();
                if(!floor.getType().isSolid()||!feet.isPassable()||!head.isPassable()||feet.isLiquid()||head.isLiquid()||members.stream().anyMatch(p->p.getLocation().distanceSquared(l)<12.25))continue;
                choices.add(l);break;
            }
        }
        choices.sort(Comparator.comparingDouble((Location l)->members.stream().mapToDouble(p->p.getLocation().distanceSquared(l)).min().orElse(1e10)).thenComparingInt(Location::getBlockX).thenComparingInt(Location::getBlockZ));
        for(Location l:choices){if(list.stream().anyMatch(x->x.distanceSquared(l)<4))continue;list.add(l);if(list.size()==SupplyInvestigationPolicy.MOB_COUNT)return List.copyOf(list);}return List.of();
    }
    private boolean spawn(List<Player> members){
        var locs=positions(members);if(locs.size()!=SupplyInvestigationPolicy.MOB_COUNT)return false;
        for(var loc:locs){
            boolean elite=mobs.isEmpty();
            Zombie z=loc.getWorld().spawn(loc,Zombie.class,CreatureSpawnEvent.SpawnReason.CUSTOM,false,mob->{
                mob.getPersistentDataContainer().set(KEY,PersistentDataType.STRING,eventId.toString());
                mob.getPersistentDataContainer().set(DefenseEvent.KEY,PersistentDataType.STRING,eventId.toString());
                mob.setPersistent(false);mob.setRemoveWhenFarAway(true);mob.setBaby(false);mob.setCanBreakDoors(false);mob.setCanPickupItems(false);mob.setShouldBurnInDay(false);
                if(mob.getEquipment()!=null)mob.getEquipment().clear();
                if(elite){var hp=mob.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);if(hp!=null){hp.setBaseValue(Math.min(40,hp.getBaseValue()*1.5));mob.setHealth(hp.getValue());}ArmoredSentinel.decorate(mob);}
                mob.customName(Component.text(elite?"装甲巡卫":"补给拦截者",NamedTextColor.RED));mob.setCustomNameVisible(true);
            });
            if(z==null||!z.isValid()||!belongs(z)||xa.getUtils().isManagedZombie(z)){if(z!=null&&owned(z))z.remove();return false;}
            mobs.put(z.getUniqueId(),z);if(!round.add(z.getUniqueId(),z.getHealth()))return false;
            z.setTarget(members.stream().min(Comparator.comparingDouble(p->p.getLocation().distanceSquared(loc))).orElseThrow());
        }return true;
    }
    private static Entity attacker(EntityDamageByEntityEvent e){var a=e.getDamager();return a instanceof Projectile p&&p.getShooter() instanceof Entity shooter?shooter:a;}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void target(EntityTargetLivingEntityEvent e){
        if(owned(e.getEntity())&&e.getTarget()!=null&&(!belongs(e.getEntity())||!inside(e.getEntity().getLocation(),12)||!(e.getTarget() instanceof Player p)||!member(p)))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void damage(EntityDamageEvent e){
        if(owned(e.getEntity())&&(!(e instanceof EntityDamageByEntityEvent by)||!belongs(e.getEntity())||!inside(e.getEntity().getLocation(),12)||!(attacker(by) instanceof Player p)||!member(p)))e.setCancelled(true);
        if(e instanceof EntityDamageByEntityEvent by&&owned(attacker(by))&&(!belongs(attacker(by))||!inside(attacker(by).getLocation(),12)||!(e.getEntity() instanceof Player p)||!member(p)))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void contribution(EntityDamageByEntityEvent e){
        if(round==null||!(e.getEntity() instanceof Zombie z)||!belongs(z)||!mobs.containsKey(z.getUniqueId())||!inside(z.getLocation(),12)||!(attacker(e) instanceof Player p)||!member(p))return;
        round.hit(z.getUniqueId(),p.getUniqueId(),Math.min(z.getHealth(),e.getFinalDamage()));
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void change(EntityChangeBlockEvent e){if(owned(e.getEntity()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void transform(EntityTransformEvent e){if(owned(e.getEntity()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST) public void death(EntityDeathEvent e){
        if(!owned(e.getEntity()))return;e.getDrops().clear();e.setDroppedExp(0);
        var z=e.getEntity();if(!belongs(z)||round==null)return;
        var killer=z.getKiller();var cause=z.getLastDamageCause();
        if(killer==null||!member(killer)||!inside(z.getLocation(),12)||!(cause instanceof EntityDamageByEntityEvent hit)||!(attacker(hit) instanceof Player p)||!p.getUniqueId().equals(killer.getUniqueId())||!round.kill(z.getUniqueId(),killer.getUniqueId())){abort(false,"无有效击杀证据");return;}
        mobs.remove(z.getUniqueId());
        if(round.complete())tick(System.currentTimeMillis());
    }
    @EventHandler public void loaded(EntitiesLoadEvent e){for(Entity entity:e.getEntities())if(owned(entity)&&!belongs(entity))entity.remove();}
}
