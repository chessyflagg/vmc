package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import io.wasteland.progression.api.*;
import io.wasteland.progression.season.SeasonDefensePolicy;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

/** Scene-bound opt-in defense. Never edits blocks, loads chunks, or spawns outside registered public cores. */
final class DefenseEvent implements Listener {
    static final NamespacedKey KEY=NamespacedKey.fromString("wastelandprogression:defense_event");
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    static boolean owned(Entity e){return e.getPersistentDataContainer().has(KEY,PersistentDataType.STRING);}
    private static boolean defenseOwned(Entity e){return owned(e)&&!SupplyInvestigation.owned(e);}
    /** Native completion port: old Expansion and the new season runtime both adapt to this seam. */
    interface CompletionPort{boolean confirm(Completion completion);}
    record Completion(UUID eventId,String cycleKey,RegionSnapshot site,DefensePlan.Round round,String leaseId,long startedAtMs,long completedAtMs,boolean coreBreached){}
    final JavaPlugin plugin; final xApocalypse xa; final RegionQueryService regions; final RegionSpawnBudget budget;
    final Expansion expansion; final BooleanSupplier safe;
    private final CompletionPort completion;
    private final BooleanSupplier availableGate;
    private final Predicate<RegionSnapshot> siteAllowed;
    private final Function<RegionSnapshot,String> siteKey;
    private final Predicate<Player> eligiblePlayer;
    private final Function<String,String> abortMessage;
    private final Function<String,String> successMessage;
    private final String completionLogPrefix;
    private final String completionFailureReason;
    private final boolean trackCore;
    private final boolean strictKillAttribution;
    private final Set<UUID> joined=new LinkedHashSet<>();
    private final Map<UUID,Zombie> mobs=new LinkedHashMap<>();
    private RegionSnapshot site; private String key,token; private UUID eventId; private long start,deadline,nextWave,retryAt;
    private DefensePlan.Round round; private RegionSpawnBudget.ActivityLease lease; private boolean failed;
    private boolean coreBreached,coreObservationLost;
    private BukkitTask tickTask; private boolean closed;
    /** Legacy/P2 path kept byte-for-byte behaviourally identical via the old Expansion adapter. */
    DefenseEvent(JavaPlugin plugin,xApocalypse xa,RegionQueryService regions,RegionSpawnBudget budget,Expansion expansion,BooleanSupplier safe){
        this(plugin,xa,regions,budget,expansion,safe,
                ()->regions.isBusinessAvailable()&&expansion.isAvailable(),
                r->expansion.defenseAvailable(cycle(r)),
                r->cycle(r),
                p->true,
                false,
                c->expansion.completeDefense(c.cycleKey(),c.site().title()+"·据点防守",c.startedAtMs(),c.completedAtMs(),c.round()),
                reason->"§e据点防守结束："+reason+"。本次不结算；15分钟后可重试。",
                claimKey->"§a防守成功！到补给站 /wq activities claim "+claimKey+" 领取贡献奖励。",
                "DEFENSE_COMPLETE",
                "奖励账本不可用");
    }
    /** New-season adapter constructor: no Expansion, no daily cycle, explicit pure receipt port. */
    DefenseEvent(JavaPlugin plugin,xApocalypse xa,RegionQueryService regions,RegionSpawnBudget budget,BooleanSupplier safe,
                 BooleanSupplier availableGate,Predicate<RegionSnapshot> siteAllowed,Function<RegionSnapshot,String> siteKey,
                 Predicate<Player> eligiblePlayer,boolean trackCore,CompletionPort completion,
                 Function<String,String> abortMessage,Function<String,String> successMessage,
                 String completionLogPrefix,String completionFailureReason){
        this(plugin,xa,regions,budget,null,safe,availableGate,siteAllowed,siteKey,eligiblePlayer,trackCore,completion,abortMessage,successMessage,completionLogPrefix,completionFailureReason);
    }
    private DefenseEvent(JavaPlugin plugin,xApocalypse xa,RegionQueryService regions,RegionSpawnBudget budget,Expansion expansion,BooleanSupplier safe,
                         BooleanSupplier availableGate,Predicate<RegionSnapshot> siteAllowed,Function<RegionSnapshot,String> siteKey,
                         Predicate<Player> eligiblePlayer,boolean trackCore,CompletionPort completion,
                         Function<String,String> abortMessage,Function<String,String> successMessage,
                         String completionLogPrefix,String completionFailureReason){
        this.plugin=plugin;this.xa=xa;this.regions=regions;this.budget=budget;this.expansion=expansion;this.safe=safe;
        this.completion=Objects.requireNonNull(completion);this.availableGate=Objects.requireNonNull(availableGate);
        this.siteAllowed=Objects.requireNonNull(siteAllowed);this.siteKey=Objects.requireNonNull(siteKey);
        this.eligiblePlayer=Objects.requireNonNull(eligiblePlayer);this.trackCore=trackCore;this.strictKillAttribution=trackCore;
        this.abortMessage=Objects.requireNonNull(abortMessage);this.successMessage=Objects.requireNonNull(successMessage);
        this.completionLogPrefix=Objects.requireNonNull(completionLogPrefix);this.completionFailureReason=Objects.requireNonNull(completionFailureReason);
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        // Loaded-only, remove only stale plugin-owned entities; non-persistent mobs normally do not survive.
        for(World w:plugin.getServer().getWorlds())for(Zombie z:w.getEntitiesByClass(Zombie.class))if(defenseOwned(z))z.remove();
        tickTask=plugin.getServer().getScheduler().runTaskTimer(plugin,this::tickSafely,20,20);
        plugin.getLogger().info("DEFENSE_READY public-core-only budget=1");
    }
    boolean running(){return !closed&&site!=null;}
    static boolean ready(RegionSnapshot r){return r!=null&&r.publicVisible()&&r.state()!=RegionState.UNDISCOVERED&&!r.isPaused()&&r.verifiedReady()&&"NONE".equals(r.transitionState());}
    boolean available(){return !closed&&!failed&&availableGate.getAsBoolean();}
    private boolean publicChunk(Location l){
        if(l==null||l.getWorld()==null||!regions.isProtectedCoreChunk(l.getWorld().getName(),l.getBlockX()>>4,l.getBlockZ()>>4)||!l.getWorld().isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4))return false;
        if(!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin"))return false;
        try{var api=LandClaimAPI.getInstance();if(api==null)return false;var claim=api.getClaimAt(l.getWorld().getName(),l.getBlockX()>>4,l.getBlockZ()>>4);return claim==null||claim.isAdminClaim();}
        catch(RuntimeException|LinkageError ex){return false;}
    }
    private boolean near(Player p,RegionSnapshot r){
        if(p==null||!eligiblePlayer.test(p)||!p.isOnline()||p.isDead()||p.getGameMode()!=GameMode.SURVIVAL||!p.getWorld().getName().equals(r.world()))return false;
        Location l=p.getLocation();double dx=l.getX()-r.centerX()-.5,dz=l.getZ()-r.centerZ()-.5;
        return dx*dx+dz*dz<=144&&Math.abs(l.getY()-r.centerY())<=5&&publicChunk(l);
    }
    private boolean participant(Player p){return site!=null&&p!=null&&joined.contains(p.getUniqueId())&&near(p,site);}
    private List<Player> present(){if(site==null)return List.of();return joined.stream().map(plugin.getServer()::getPlayer).filter(p->near(p,site)).toList();}
    private static String cycle(RegionSnapshot r){return DefensePlan.cycle(r.id(),LocalDate.now(ZONE));}
    boolean command(CommandSender s,String[] a){
        if(closed){s.sendMessage("§e防守模块已关闭。");return true;}
        if(!available()){s.sendMessage("§e防守任务暂不可用。");return true;}
        String sub=a.length<2?"status":a[1].toLowerCase(Locale.ROOT);
        if(s instanceof Player current&&!eligiblePlayer.test(current)){current.sendMessage("§e当前账号不在隔离QA防守白名单或为OP，已拒绝。");return true;}
        if(sub.equals("status")){
            if(site!=null){s.sendMessage("§6据点防守 · "+site.title()+" §f"+(round==null?"报名中，/wq defense join":("第"+round.wave+"/"+round.plan.waves()+"波，剩余 "+round.alive.size()+"只")));}
            else if(s instanceof Player p){
                var availableSites=regions.getAllRegions().stream().filter(DefenseEvent::ready).filter(siteAllowed).toList();
                if(availableSites.isEmpty())s.sendMessage("§7暂无可报名的公开据点防守。");
                else for(var r:availableSites)s.sendMessage("§f"+r.title()+" §7("+r.centerX()+","+r.centerY()+","+r.centerZ()+") 到站后 /wq defense start "+r.id());
            }else s.sendMessage("DEFENSE idle");
            return true;
        }
        if(!(s instanceof Player p)){s.sendMessage("§e此指令须由玩家在现场执行。");return true;}
        if(sub.equals("leave")){if(joined.remove(p.getUniqueId()))p.sendMessage("§7已退出防守。");return true;}
        if(sub.equals("join")){
            if(site==null||round!=null||System.currentTimeMillis()>=nextWave||joined.size()>=DefensePlan.JOIN_LIMIT||!near(p,site)){p.sendMessage("§e不在公开据点或报名已结束。");return true;}
            joined.add(p.getUniqueId());p.sendMessage("§a已加入防守，留在据点内。");return true;
        }
        if(!sub.equals("start")||a.length!=3){p.sendMessage("§e/wq defense status | start <据点ID> | join | leave");return true;}
        if(site!=null||System.currentTimeMillis()<retryAt){p.sendMessage("§e防守已在进行或冷却中。");return true;}
        var r=regions.getRegion(a[2]).orElse(null); if(!ready(r)||!near(p,r)||!safe.getAsBoolean()||budget.activeLease().isPresent()||!siteAllowed.test(r)){
            p.sendMessage("§e请到已开放的公共据点；血月、空投、负载过高或当日完成时不能报名。");return true;
        }
        site=r; key=siteKey.apply(r); token=UUID.randomUUID().toString(); eventId=UUID.randomUUID(); coreBreached=false; coreObservationLost=false; start=System.currentTimeMillis(); deadline=start+DefensePlan.TTL_MS; nextWave=start+DefensePlan.JOIN_MS;joined.add(p.getUniqueId());
        plugin.getServer().broadcastMessage("§6【据点防守】§f"+site.title()+" 开始报名，20秒内到站 /wq defense join。");
        return true;
    }
    List<String> complete(CommandSender s,String[] a){
        if(closed)return List.of();
        if(a.length==2)return List.of("status","start","join","leave").stream().filter(v->v.startsWith(a[1])).toList();
        if(a.length==3&&a[1].equals("start"))return regions.getAllRegions().stream().filter(DefenseEvent::ready).map(RegionSnapshot::id).filter(v->v.startsWith(a[2])).toList();
        return List.of();
    }
    private void notifyMembers(String text){for(UUID u:joined){Player p=plugin.getServer().getPlayer(u);if(p!=null)p.sendMessage(text);}}
    void abort(String reason){
        if(closed||site==null)return;
        try{notifyMembers(abortMessage.apply(reason));}
        catch(RuntimeException|LinkageError ex){failed=true;plugin.getLogger().warning("DEFENSE_NOTIFY_FAILED "+ex.getClass().getSimpleName());}
        plugin.getLogger().info("DEFENSE_ABORT "+reason);retryAt=System.currentTimeMillis()+DefensePlan.RETRY_MS;clear();
    }
    private boolean releaseLease(){
        if(lease==null)return true;
        String id=lease.leaseId();lease=null;
        boolean released=DefenseLeaseRelease.release(budget,id,reason->plugin.getLogger().warning("DEFENSE_LEASE_RELEASE_FAILED "+reason));
        if(!released)failed=true;
        return released;
    }
    private void cleanupMobsAndState(){
        // Mob removal must never abort the lease release or remaining state cleanup.
        try{
            for(Zombie z:mobs.values())if(z.isValid()&&token!=null&&token.equals(z.getPersistentDataContainer().get(KEY,PersistentDataType.STRING)))z.remove();
        }catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("DEFENSE_MOB_CLEANUP_FAILED "+ex.getClass().getSimpleName());}
        mobs.clear();site=null;round=null;joined.clear();key=null;token=null;eventId=null;coreBreached=false;coreObservationLost=false;
    }
    private boolean clear(){boolean released=releaseLease();cleanupMobsAndState();return released;}
    void close(){
        if(closed)return;
        closed=true;
        try{if(tickTask!=null)tickTask.cancel();}catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("DEFENSE_TASK_CANCEL_FAILED "+ex.getClass().getSimpleName());}
        tickTask=null;
        try{HandlerList.unregisterAll(this);}catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("DEFENSE_UNREGISTER_FAILED "+ex.getClass().getSimpleName());}
        boolean released=releaseLease();
        cleanupMobsAndState();
        if(!released)plugin.getLogger().warning("DEFENSE_CLOSE_LEASE_FAILED");
    }
    boolean isClosed(){return closed;}
    boolean isFailed(){return failed;}
    private void tickSafely(){if(closed)return;try{tick();}catch(RuntimeException|LinkageError ex){failed=true;plugin.getLogger().warning("DEFENSE_ISOLATED "+ex.getClass().getSimpleName());abort("内部校验失败");}}
    private boolean coreObservable(){
        if(site==null)return false;
        World w=plugin.getServer().getWorld(site.world());
        return w!=null&&regions.isProtectedCoreChunk(site.world(),site.centerX()>>4,site.centerZ()>>4)&&w.isChunkLoaded(site.centerX()>>4,site.centerZ()>>4);
    }
    private boolean inCore(Location l){
        if(site==null||l==null||l.getWorld()==null)return false;
        return SeasonDefensePolicy.insideCore(site.world(),site.centerX(),site.centerY(),site.centerZ(),l.getWorld().getName(),l.getX(),l.getY(),l.getZ());
    }
    private void tick(){
        if(closed||site==null)return;
        long now=System.currentTimeMillis();var r=regions.getRegion(site.id()).orElse(null);
        if(!available()||!safe.getAsBoolean()||!ready(r)||!r.equals(site)||now>=deadline||present().isEmpty()){
            abort("现场条件改变或超时");return;
        }
        if(trackCore&&!coreObservable())coreObservationLost=true;
        if(round==null){
            if(now<nextWave)return;
            var members=new LinkedHashSet<UUID>();for(Player p:present())members.add(p.getUniqueId());joined.retainAll(members);
            var p=DefensePlan.of(Math.min(3,Math.max(0,budget instanceof SpawnBalance sb?sb.era():regions.getWorldEra())),members.size());
            if(!remainingCapacity(p.perWave())){abort("普通怪物过多，暂不叠加");return;}
            lease=budget.tryAcquireActivityLease(site.id(),token,p.perWave(),Math.max(1000,deadline-now)).orElse(null);
            if(lease==null||lease.reservedBudget()!=p.perWave()){abort("刷怪预算不足");return;}
            round=new DefensePlan.Round(p,members);nextWave=now;
            if(trackCore&&!coreObservable())coreObservationLost=true;
        }
        if(lease==null||budget.activeLease().filter(l->l.leaseId().equals(lease.leaseId())).isEmpty()||round.aborted){abort("防守中断");return;}
        for(var z:mobs.values()){
            if(!z.isValid()||!token.equals(z.getPersistentDataContainer().get(KEY,PersistentDataType.STRING))||!publicChunk(z.getLocation())||!inside(z.getLocation())){abort("防守目标离开公共据点");return;}
            if(trackCore&&inCore(z.getLocation()))coreBreached=true;
        }
        if(round.complete()){
            // New-season completion must re-check the same still-active lease immediately before callback.
            if(trackCore&&budget.activeLease().filter(l->l.leaseId().equals(lease.leaseId())).isEmpty()){abort("防守中断");return;}
            // Legacy trackCore=false MUST short-circuit before invoking coreObservable (old behavior preserved).
            boolean breached=SeasonDefensePolicy.receiptCoreBreached(trackCore,coreBreached,coreObservationLost,this::coreObservable);
            if((trackCore||EventUpgradePolicy.createV2())&&round.damageUnits.isEmpty()){abort("缺少有效伤害证据");return;}
            Completion result=new Completion(eventId,key,site,round,lease.leaseId(),start,now,breached);
            if(trackCore){
                // New season: real lease release is part of completion itself; if it fails, fail closed
                // BEFORE any pure-core callback/success announcement is allowed.
                if(!releaseLease()){abort("租约清理失败");return;}
                if(completion.confirm(result)) announceSuccess(result);
                else abort(completionFailureReason);
                return;
            }
            // Legacy/P2 path keeps original ordering: callback first, then cleanup/release; release failure
            // still fails closed for success announcement (rev2 cleanup guard).
            if(completion.confirm(result)){
                if(releaseLease()) announceSuccess(result);
                else failClosedAfterCallback(result);
            }else abort(completionFailureReason);
            return;
        }
        if(!round.alive.isEmpty()||now<nextWave)return;
        if(!remainingCapacity(round.plan.perWave())||!spawnWave()){abort("据点空间或怪物预算不足");return;}
        notifyMembers("§c第 "+round.wave+"/"+round.plan.waves()+" 波，击退 "+round.alive.size()+" 只感染者。");
    }
    private void announceSuccess(Completion result){
        String successText=successMessage.apply(result.cycleKey());
        try{
            notifyMembers(successText);
            plugin.getLogger().info(completionLogPrefix+" "+result.site().id()+" total="+result.round().kills.size());
        }catch(RuntimeException|LinkageError ex){
            failed=true;
            plugin.getLogger().warning("DEFENSE_NOTIFY_FAILED "+ex.getClass().getSimpleName());
        }finally{
            cleanupMobsAndState();
        }
    }
    private void failClosedAfterCallback(Completion result){
        try{
            notifyMembers(abortMessage.apply("租约清理失败"));
            plugin.getLogger().warning("DEFENSE_CLEANUP_FAILED event="+result.eventId());
        }catch(RuntimeException|LinkageError ex){
            failed=true;
            plugin.getLogger().warning("DEFENSE_NOTIFY_FAILED "+ex.getClass().getSimpleName());
        }finally{
            cleanupMobsAndState();
        }
    }
    private boolean inside(Location l){
        if(site==null||l.getWorld()==null||!l.getWorld().getName().equals(site.world()))return false;
        double dx=l.getX()-site.centerX()-.5,dz=l.getZ()-site.centerZ()-.5;
        return dx*dx+dz*dz<=144&&Math.abs(l.getY()-site.centerY())<=7;
    }
    private boolean remainingCapacity(int n){World w=plugin.getServer().getWorld(site.world());return w!=null&&xa.getUtils().countManagedZombies(w)+mobs.size()+n<=budget.currentGlobalCap();}
    private List<Location> positions(int count){
        World w=plugin.getServer().getWorld(site.world());if(w==null)return List.of();
        List<Player> members=present();List<Location> pos=new ArrayList<>();
        List<Location> candidates=new ArrayList<>();
        // Season defenses use an interior public-core margin and prefer locally reachable approach
        // positions near enrolled players. Never force-load, spawn on a private chunk or relax the
        // existing boundary cancellation. Legacy/P2 selection is unchanged.
        for(int dx=-9;dx<=9;dx++)for(int dz=-9;dz<=9;dz++){
            int dd=dx*dx+dz*dz;if(dd<16||dd>100)continue;
            for(int dy=-2;dy<=2;dy++){
                Location l=new Location(w,site.centerX()+dx+.5,site.centerY()+dy,site.centerZ()+dz+.5);
                if(!publicChunk(l)||regions.isProtectedAnchor(l)||regions.isProtectedAnchor(l.clone().add(0,-1,0)))continue;
                if(trackCore && !interiorPublicSpawn(l))continue;
                Block floor=l.clone().add(0,-1,0).getBlock(),feet=l.getBlock(),head=l.clone().add(0,1,0).getBlock();
                if(!floor.getType().isSolid()||!feet.isPassable()||!head.isPassable()||feet.isLiquid()||head.isLiquid()||members.stream().anyMatch(p->p.getLocation().distanceSquared(l)<12.25))continue;
                if(trackCore){candidates.add(l);break;}
                if(pos.stream().anyMatch(x->x.distanceSquared(l)<4.0))continue;pos.add(l);break;
            }
            if(!trackCore&&pos.size()>=count)return List.copyOf(pos);
        }
        if(trackCore){
            candidates.sort(Comparator.comparingDouble((Location l)->members.stream().mapToDouble(p->p.getLocation().distanceSquared(l)).min().orElse(Double.MAX_VALUE))
                    .thenComparingInt(Location::getBlockX).thenComparingInt(Location::getBlockZ));
            for(Location l:candidates){
                if(pos.stream().anyMatch(x->x.distanceSquared(l)<4.0))continue;
                pos.add(l);if(pos.size()>=count)return List.copyOf(pos);
            }
        }
        return List.of();
    }
    private boolean interiorPublicSpawn(Location loc){
        for(int dx:new int[]{-2,0,2})for(int dz:new int[]{-2,0,2})
            if(!publicChunk(loc.clone().add(dx,0,dz)))return false;
        return true;
    }
    private boolean spawnWave(){
        var locations=positions(round.plan.perWave());if(locations.size()!=round.plan.perWave())return false;
        var target=present().getFirst();List<UUID> ids=new ArrayList<>();
        for(Location l:locations){
            Zombie z=l.getWorld().spawn(l,Zombie.class,CreatureSpawnEvent.SpawnReason.CUSTOM,false,mob->{
                mob.getPersistentDataContainer().set(KEY,PersistentDataType.STRING,token);
                mob.setPersistent(false);mob.setRemoveWhenFarAway(true);mob.setBaby(false);mob.setCanBreakDoors(false);mob.setCanPickupItems(false);mob.setShouldBurnInDay(false);
                // Standalone only: one final-wave elite replaces a normal zombie; never adds a spawn.
                boolean elite=EventUpgradePolicy.createV2()&&!trackCore&&round.wave+1==round.plan.waves()&&ids.isEmpty();
                if(elite){var hp=mob.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);if(hp!=null){double base=hp.getBaseValue();hp.setBaseValue(Math.min(40,base*1.5));mob.setHealth(Math.min(40,hp.getValue()));}}
                mob.customName(Component.text(elite?"装甲巡卫":"据点袭击者",NamedTextColor.RED));mob.setCustomNameVisible(true);
                if(mob.getEquipment()!=null)mob.getEquipment().clear();
                if(elite)ArmoredSentinel.decorate(mob);
            });
            if(z==null||!z.isValid()||!defenseOwned(z)||xa.getUtils().isManagedZombie(z)){if(z!=null&&defenseOwned(z))z.remove();return false;}
            mobs.put(z.getUniqueId(),z);ids.add(z.getUniqueId());z.setTarget(target);
        }
        boolean advanced=round.next(ids);
        if(advanced&&EventUpgradePolicy.createV2()&&!trackCore&&round.wave==round.plan.waves())notifyMembers("§6末波装甲巡卫已出现！重甲、行动较慢，请集中火力。");
        return advanced;
    }
    private boolean belongs(Entity entity){return token!=null&&token.equals(entity.getPersistentDataContainer().get(KEY,PersistentDataType.STRING));}
    private static UUID lastPlayerDamagerId(EntityDamageEvent event){
        if(!(event instanceof EntityDamageByEntityEvent by))return null;
        Entity damager=by.getDamager();
        if(damager instanceof Projectile p&&p.getShooter() instanceof Entity shooter)damager=shooter;
        return damager instanceof Player p?p.getUniqueId():null;
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void target(EntityTargetLivingEntityEvent e){
        if(closed)return;
        if(defenseOwned(e.getEntity())&&e.getTarget()!=null&&(!belongs(e.getEntity())||!(e.getTarget() instanceof Player p)||!participant(p)))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void damage(EntityDamageByEntityEvent e){
        if(closed)return;
        Entity attacker=e.getDamager();if(attacker instanceof Projectile q&&q.getShooter() instanceof Entity a)attacker=a;
        if(defenseOwned(attacker)&&(!belongs(attacker)||!(e.getEntity() instanceof Player p)||!participant(p)))e.setCancelled(true);
        if(defenseOwned(e.getEntity())&&(!belongs(e.getEntity())||!(attacker instanceof Player p)||!participant(p)))e.setCancelled(true);
    }
    // Record only real, uncancelled participant hits, capped by the victim's remaining health.
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void contributionDamage(EntityDamageByEntityEvent e){
        if(closed||(!trackCore&&!EventUpgradePolicy.createV2())||round==null||!(e.getEntity() instanceof Zombie z)||!belongs(z)||!mobs.containsKey(z.getUniqueId()))return;
        Entity attacker=e.getDamager(); if(attacker instanceof Projectile q&&q.getShooter() instanceof Entity a)attacker=a;
        if(!(attacker instanceof Player p)||!participant(p))return;
        round.recordDamage(z.getUniqueId(),p.getUniqueId(),Math.min(Math.max(0,e.getFinalDamage()),Math.max(0,z.getHealth())));
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void changed(EntityChangeBlockEvent e){if(closed)return;if(defenseOwned(e.getEntity()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void transform(EntityTransformEvent e){if(closed)return;if(defenseOwned(e.getEntity()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST) public void death(EntityDeathEvent e){
        if(closed)return;
        var z=e.getEntity();if(!defenseOwned(z))return;e.getDrops().clear();e.setDroppedExp(0);
        if(trackCore&&site!=null&&belongs(z)&&inCore(z.getLocation()))coreBreached=true;
        if(!belongs(z)||round==null)return;
        Player killer=z.getKiller();mobs.remove(z.getUniqueId());
        if(strictKillAttribution||(!trackCore&&EventUpgradePolicy.createV2())){
            UUID last=lastPlayerDamagerId(z.getLastDamageCause());
            if(!SeasonDefensePolicy.isValidPlayerKill(last,killer==null?null:killer.getUniqueId(),round.players)){round.aborted=true;return;}
        }
        if(!participant(killer)||!round.killed(z.getUniqueId(),killer.getUniqueId())){round.aborted=true;return;}
        if(round.alive.isEmpty())nextWave=System.currentTimeMillis()+DefensePlan.NEXT_WAVE_MS;
    }
    @EventHandler public void loaded(ChunkLoadEvent e){if(closed)return;if(!regions.isProtectedCoreChunk(e.getWorld().getName(),e.getChunk().getX(),e.getChunk().getZ()))return;for(Entity x:e.getChunk().getEntities())if(defenseOwned(x)&&!belongs(x))x.remove();}
}
