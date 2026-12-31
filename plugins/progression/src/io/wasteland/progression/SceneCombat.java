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
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.IOException;
import java.util.*;
import java.util.function.*;
/** One bounded shared scene combat runtime. Phase adapters own exact ledger receipts; uses Expansion tick. */
final class SceneCombat implements Listener {
    @FunctionalInterface interface BossCompletion{boolean complete(String key,long opened,long ended,UUID event,String lease,BossCombatRound round);}
    @FunctionalInterface interface WorkshopCompletion{boolean complete(String key,long opened,long ended,UUID event,String lease,B1SceneAdapter defense);}

    static boolean owned(Entity e){for(var k:SceneKind.values())if(e.getPersistentDataContainer().has(k.tag,PersistentDataType.STRING))return true;return false;}
    private final JavaPlugin plugin;private final xApocalypse xa;private final String world;
    private final RegionQueryService regions;private final RegionSpawnBudget budget;private final ExpansionLedger db;
    private final IntSupplier era;private final BooleanSupplier allowed,safe;private final WorkshopCompletion workshopCompletion;
    private BossCompletion bossCompletion=(key,opened,ended,event,lease,round)->false;
    void bossCompletion(BossCompletion c){bossCompletion=Objects.requireNonNull(c);}
    private BossPhase bossPhase;private boolean bossRecovery;
    private final Set<UUID> joined=new LinkedHashSet<>();private final Map<UUID,Zombie> mobs=new LinkedHashMap<>();
    private RegionSnapshot site;private ExpansionLedger.Cycle cycle;private UUID eventId;private SceneKind kind;private String activeKey;private long openedAt;private int reservationCount;private B1SceneAdapter b1;
    private final Map<UUID,SceneKind.Role> roles=new LinkedHashMap<>();private RescueMedicPulse medicPulse;
    private RegionSpawnBudget.ActivityLease lease;private long starts,deadline;
    private SceneCombatRound round;private boolean closed,failed;
    private BooleanSupplier frostChapter=()->false;
    void frostGate(BooleanSupplier gate){frostChapter=Objects.requireNonNull(gate);}
    private PreparedScenePulse pulse;
    private record Calibration(ExpansionLedger.Cycle cycle,UUID owner,Location origin,long due){}
    private Calibration calibration;
    boolean calibrating(ExpansionLedger.Cycle c){return calibration!=null&&calibration.cycle().equals(c);}
    boolean startCalibration(ExpansionLedger.Cycle c,Player p,long now,boolean technology){
        if(calibration!=null||!healthy()||currentSite(SceneKind.GRID)==null||!localAt(SceneKind.GRID,p,PreparedScenePolicy.GRID.last)||!db.preparedCanRecover(c,p.getUniqueId(),now,era.getAsInt()))return false;
        long duration=PreparedScenePulse.calibrationMs(technology);if(c.end()-now<=duration)return false;
        calibration=new Calibration(c,p.getUniqueId(),p.getLocation().clone(),now+duration);
        p.sendMessage("§a开始校准："+(duration/1000)+"秒内保持站位、不受伤、不离场。");return true;
    }
    private void cancelCalibration(UUID owner){if(calibration!=null&&calibration.owner().equals(owner)){calibration=null;Player p=plugin.getServer().getPlayer(owner);if(p!=null)p.sendMessage("§e校准中断，请重新开始。");}}
    private void tickCalibration(long now,Function<UUID,Player> lookup)throws IOException{
        var a=calibration;if(a==null)return;var p=lookup.apply(a.owner());
        if(!healthy()||currentSite(SceneKind.GRID)==null||!localAt(SceneKind.GRID,p,PreparedScenePolicy.GRID.last)||!PreparedScenePulse.stationary(a.origin(),p.getLocation())||!db.preparedCanRecover(a.cycle(),a.owner(),now,era.getAsInt())){cancelCalibration(a.owner());return;}
        if(now>=a.due()){calibration=null;if(db.preparedRecover(a.cycle(),a.owner(),now,era.getAsInt())){
            p.sendMessage("§a电网校准恢复完成。返回联络员附近领取奖励。");
            plugin.getServer().broadcastMessage("§6【废土联络】§a"+a.cycle().title()+" 已完成！符合条件者可用 /wq activities claim "+a.cycle().key()+" 领奖。");
        }}
    }
    boolean localAt(SceneKind k,Player p,String pos){return local(k,p,k.arenaRadius)&&ActivityTracking.inRange(Expansion.position(pos),p.getLocation().getX(),p.getLocation().getY(),p.getLocation().getZ());}
    private boolean standable(Location l){
        if(!publicChunk(l)||regions.isProtectedAnchor(l)||regions.isProtectedAnchor(l.clone().add(0,-1,0))||regions.isProtectedAnchor(l.clone().add(0,1,0)))return false;
        var feet=l.getBlock();var head=l.clone().add(0,1,0).getBlock();var floor=l.clone().add(0,-1,0).getBlock();return floor.getType().isSolid()&&feet.isPassable()&&head.isPassable()&&!feet.isLiquid()&&!head.isLiquid();
    }
    private boolean frostSite(World w){return plugin.getConfig().getBoolean("special-frost-site-verified",false)&&frostChapter.getAsBoolean()&&standable(new Location(w,-168+.5,107,-172+.5))&&standable(new Location(w,-174+.5,107,-176+.5));}

    SceneCombat(JavaPlugin plugin,xApocalypse xa,String world,RegionQueryService regions,RegionSpawnBudget budget,ExpansionLedger db,
                        IntSupplier era,BooleanSupplier allowed,BooleanSupplier safe,WorkshopCompletion workshopCompletion)throws IOException{
        this.plugin=plugin;this.xa=xa;this.world=world;this.regions=regions;this.budget=budget;this.db=db;this.era=era;this.allowed=allowed;this.safe=safe;this.workshopCompletion=Objects.requireNonNull(workshopCompletion);
        // Old common defense ownership remains on our entities solely for global natural-kill exclusion.
        // Remove only our secondary tag; never touch the independent mainline/ordinary defense.
        for(World w:plugin.getServer().getWorlds())for(Zombie z:w.getEntitiesByClass(Zombie.class))if(owned(z))z.remove();
        for(var c:db.cycles()){var k=SceneKind.of(c);if(k!=null&&k.state(db,c).equals("STARTED"))k.abort(db,c,k.event(db,c),false,null,System.currentTimeMillis());}
        var stale=db.workshopAttempt().filter(x->x.phase().equals("STARTED")).orElse(null);if(stale!=null)db.workshopAbort(stale.key(),stale.eventId(),System.currentTimeMillis());
        var staleBoss=db.bossAttempt().filter(a->a.phase().equals("STARTED")).orElse(null);if(staleBoss!=null)db.bossAbort(staleBoss.key(),staleBoss.eventId(),System.currentTimeMillis());
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        plugin.getLogger().info("SCENE_COMBAT_READY supply+wireless shared-budget existing-expansion-tick");
    }
    boolean running(){return kind!=null;}
    boolean enabled(SceneKind k){return !closed&&!failed&&k.enabled(plugin);}
    boolean healthy(){return !closed&&!failed&&allowed.getAsBoolean()&&safe.getAsBoolean();}
    private RegionSnapshot relayRegion(String id){return regions.getRegion(id).orElse(null);}
    boolean relayPublic(){
        if(!regions.isBusinessAvailable()||era.getAsInt()<1||!regions.isChapterDone(5)||!plugin.getConfig().getBoolean("special-relay-site-verified",false))return false;
        var start=relayRegion(B1SceneAdapter.SITE);var end=relayRegion(SceneKind.RELAY.site);
        return (ActivityTracking.publicReady(start,world)||ActivityTracking.publicWaiting(start,world))&&(ActivityTracking.publicReady(end,world)||ActivityTracking.publicWaiting(end,world))
            &&start.centerX()==B1SceneAdapter.X&&start.centerY()==B1SceneAdapter.Y&&start.centerZ()==B1SceneAdapter.Z
            &&end.centerX()==190&&end.centerY()==64&&end.centerZ()==158;
    }
    boolean relayStartLocal(Player p){
        if(!relayPublic())return false;
        var r=relayRegion(B1SceneAdapter.SITE);return DefenseEvent.ready(r)&&local(SceneKind.GRID,p,8);
    }
    boolean canOfferRelay(){return enabled(SceneKind.RELAY)&&healthy()&&relayPublic();}
    private boolean bossPublic(){var k=SceneKind.BOSS;if(!enabled(k)||!regions.isBusinessAvailable()||!regions.isChapterDone(3))return false;
        var r=regions.getRegion(k.site).orElse(null);return (ActivityTracking.publicReady(r,world)||ActivityTracking.publicWaiting(r,world))&&r.centerX()==k.x&&r.centerY()==k.y&&r.centerZ()==k.z&&r.safeRadius()==0;}
    RegionSnapshot currentSite(SceneKind k){
        if(!regions.isBusinessAvailable()||k.prepared()!=null&&!k.eraAllowed(era.getAsInt())||k==SceneKind.RELAY&&!relayPublic()||k==SceneKind.BOSS&&!regions.isChapterDone(3))return null;var r=regions.getRegion(k.site).orElse(null);
        if(!DefenseEvent.ready(r)||!world.equals(r.world())||r.centerX()!=k.x||r.centerY()!=k.y||r.centerZ()!=k.z||(k==SceneKind.WORKSHOP||k==SceneKind.BOSS)&&!B1SceneAdapter.siteMatches(r,world)||k.prepared()!=null&&r.safeRadius()!=0)return null;
        var w=plugin.getServer().getWorld(world);if(w==null||!publicChunk(new Location(w,k.x+.5,k.y,k.z+.5))||k==SceneKind.FROST&&!frostSite(w))return null;
        return r;
    }
    boolean canOffer(SceneKind k){return enabled(k)&&healthy()&&!running()&&budget.activeLease().isEmpty()&&currentSite(k)!=null;}
    private boolean publicChunk(Location l){
        if(l==null||l.getWorld()==null||!world.equals(l.getWorld().getName())||!l.getWorld().isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4)||!regions.isProtectedCoreChunk(world,l.getBlockX()>>4,l.getBlockZ()>>4))return false;
        if(!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin"))return false;
        try{var api=LandClaimAPI.getInstance();if(api==null)return false;var claim=api.getClaimAt(world,l.getBlockX()>>4,l.getBlockZ()>>4);return claim==null||claim.isAdminClaim();}catch(RuntimeException|LinkageError ex){return false;}
    }
    private boolean inside(SceneKind k,Location l,int radius){
        return k!=null&&publicChunk(l)&&ActivityTracking.inRange(new int[]{k.x,k.y,k.z,radius},l.getX(),l.getY(),l.getZ());
    }
    private boolean inside(Location l,int radius){return inside(kind,l,radius);}
    boolean local(SceneKind k,Player p,int radius){
        return p!=null&&p.isOnline()&&!p.isDead()&&!p.isOp()&&p.getGameMode()==GameMode.SURVIVAL&&inside(k,p.getLocation(),radius);
    }
    private boolean member(Player p){return running()&&p!=null&&joined.contains(p.getUniqueId())&&local(kind,p,kind.arenaRadius);}
    private List<Player> present(){return joined.stream().map(plugin.getServer()::getPlayer).filter(p->local(kind,p,kind.arenaRadius)).toList();}
    private void notifyMembers(String msg){for(var id:joined){Player p=plugin.getServer().getPlayer(id);if(p!=null)p.sendMessage(msg);}}
    String status(ExpansionLedger.Cycle c){
        SceneKind k=SceneKind.of(c);if(k==null)return "";String state=k.state(db,c);
        if(calibrating(c))return "现场校准中 · 保持站位";
        if(state.equals("ABORTED"))return "本次现场行动已中止，不会重复生成敌人";
        if(state.equals("STARTED")&&!Objects.equals(c,cycle))return "本次现场行动已中止，不会重复生成敌人";
        if(Objects.equals(c,cycle)){
            if(round==null)return "现场报名中，最多四人；"+Math.max(0,(starts-System.currentTimeMillis()+999)/1000)+"秒后开始";
            return "拦截感染者："+mobs.size()+"只待击退；"+Math.max(0,(deadline-System.currentTimeMillis()+999)/1000)+"秒";
        }if(k==SceneKind.RELAY&&db.relayRetry(c)>System.currentTimeMillis())return "远征战斗冷却中 · 15分钟后可重试；已提交物资保留";return "";
    }
    void startOrJoin(SceneKind k,Player p,ExpansionLedger.Cycle c,long now)throws IOException{
        if(!k.matches(c)||!db.open(c,now,era.getAsInt())||db.pending().isPresent()||!healthy()||!enabled(k)){
            p.sendMessage("§e现场行动暂不可用或已暂停新开。");return;}
        var r=currentSite(k);if(r==null||!local(k,p,k.arenaRadius)){p.sendMessage("§e请到已核验开放的公共行动地点。");return;}
        if(running()){
            if(cycle==null||!cycle.equals(c)||kind!=k||round!=null||now>=starts||joined.size()>=4&&!joined.contains(p.getUniqueId())||!site.equals(r)){p.sendMessage("§e行动已开始或报名已结束。");return;}
            joined.add(p.getUniqueId());p.sendMessage("§a已报名，留在站点；"+Math.max(1,(starts-now+999)/1000)+"秒后开始。");return;
        }
        if(k==SceneKind.RELAY&&!db.relayMayBattle(c,now)){p.sendMessage("§e本周战斗次数已用完或仍在15分钟冷却。");return;}
        if(k.prepared()!=null&&!k.prepared().prepared(g->db.count(c,g))){p.sendMessage("§e请先调查并交齐所需物资。");return;}
        if(db.count(c,c.goals().get(0))!=1){p.sendMessage(k==SceneKind.SUPPLY?"§e先在现场调查线索。":"§e先在现场接通求救广播。");return;}
        if(!k.state(db,c).equals("NONE")){p.sendMessage("§e本次战斗已结束或中止。");return;}
        if(c.end()-now<k.startMinMs){p.sendMessage("§e本次事件剩余时间不足，请等待下次机会。");return;}
        if(budget.activeLease().isPresent()||!capacity(k.count())){p.sendMessage("§e其他战斗正在进行或怪物预算不足，请稍后重试。");return;}
        UUID id=UUID.randomUUID();
        var reservation=budget.tryAcquireActivityLease(r.id(),id.toString(),k.count(),k.joinMs+k.battleMs+30000L).orElse(null);
        if(reservation==null){p.sendMessage("§e暂时无法取得活动预算。");return;}
        lease=reservation;
        boolean persisted=false;
        try{persisted=reservation.reservedBudget()==k.count()&&k.start(db,c,id,now,era.getAsInt());}
        finally{if(!persisted)release();}
        if(!persisted){p.sendMessage("§e本次无法开始战斗。");return;}
        kind=k;site=r;cycle=c;activeKey=c.key();eventId=id;openedAt=now;reservationCount=k.count();joined.add(p.getUniqueId());starts=now+k.joinMs;deadline=starts+k.battleMs;
        plugin.getServer().broadcastMessage("§6【"+k.title+"】§f"+k.locationName()+"现场报名20秒；到站后 /menu events 点击当前战斗目标加入（最多4人）。");
        plugin.getLogger().info(k.logPrefix()+"_START cycle="+c.key()+" event="+id);
    }
    private boolean workshopPublic(){
        if(!enabled(SceneKind.WORKSHOP)||era.getAsInt()!=0||!regions.isBusinessAvailable())return false;
        var r=regions.getRegion(SceneKind.WORKSHOP.site).orElse(null);
        return r!=null&&r.publicVisible()&&r.state()!=RegionState.UNDISCOVERED&&!r.isPaused()&&world.equals(r.world())
                &&r.centerX()==SceneKind.WORKSHOP.x&&r.centerY()==SceneKind.WORKSHOP.y&&r.centerZ()==SceneKind.WORKSHOP.z&&r.safeRadius()==0;
    }
    int workshopMembers(){return kind==SceneKind.WORKSHOP?(b1==null?joined.size():b1.state().members().size()):0;}
    WorkshopDefensePolicy.View workshopView(Player p,String reward){
        String title=WorkshopDefensePolicy.TITLE;long now=System.currentTimeMillis();
        if(!workshopPublic())return new WorkshopDefensePolicy.View(false,title,"","","",reward,false,false,false,false);
        String key=WorkshopDefensePolicy.key(now),loc="西部复兴工坊 (-53,76,34)";
        boolean same=kind==SceneKind.WORKSHOP,local=local(SceneKind.WORKSHOP,p,SceneKind.WORKSHOP.arenaRadius);
        String state,objective;boolean start=false,join=false,repair=false,leave=false;
        if(same){
            leave=p!=null&&joined.contains(p.getUniqueId());
            if(b1==null){state="报名中 · "+joined.size()+"/4人";objective=Math.max(0,(starts-now+999)/1000)+" 秒后开始";join=local&&now<starts&&joined.size()<4&&!leave;}
            else{
                var core=b1.state();state="核心 "+core.integrity()+"/3 · 第 "+core.wave()+"/2 波";
                objective=core.phase()==B1DefenseState.Phase.INTERMISSION?"波间准备，"+Math.max(0,(core.nextWaveAt()-now+999)/1000)+" 秒后下一波":"剩余敌人 "+mobs.size()+" · "+Math.max(0,(deadline-now+999)/1000)+" 秒";
                repair=leave&&member(p)&&core.integrity()<3&&core.repair().isEmpty()&&core.repairing().isEmpty()&&B1SceneAdapter.insideCore(p.getLocation(),this::workshopGuard);
                if(core.repairing().isPresent())objective+=" · 紧急维修中";
            }
        }else if(db.cycle(key).isPresent()){state="今日已完成";objective="通过活动奖励列表领取；次日可再参加。";}
        else if(running()||budget.activeLease().isPresent()){state="其他行动进行中";objective="请稍后刷新，防止叠加刷怪。";}
        else{
            long retry=db.workshopAttempt().map(ExpansionLedger.WorkshopAttempt::retryAt).orElse(0L);
            if(retry>now){state="失败冷却中";objective="约 "+((retry-now+59999)/60000)+" 分钟后可再报名。";}
            else if(!healthy()){state="等待安全条件";objective="血月、空投、主线防守、负载或账本异常时暂停。";}
            else if(currentSite(SceneKind.WORKSHOP)==null){state="前往工坊现场";objective="到已公开核验的工坊后可报名。";}
            else if(!capacity(2)||!db.workshopMayStart(key,now)){state="等待可用预算";objective="请稍后刷新。";}
            else{state="可报名";objective="20秒报名，最多4人；两波、总时限4分钟；核心耐久不能归零。";start=local;}
        }
        return new WorkshopDefensePolicy.View(true,title,state,loc,objective,reward,start,join,repair,leave);
    }
    boolean workshopGuard(Location l){return kind==SceneKind.WORKSHOP&&inside(l,SceneKind.WORKSHOP.arenaRadius);}
    void workshopAction(Player p,String action,long now)throws IOException{
        var k=SceneKind.WORKSHOP;
        if(!workshopPublic()||p==null||!p.isOnline()||p.isDead()||p.isOp()||p.getGameMode()!=GameMode.SURVIVAL||!p.getWorld().getName().equals(world)){
            if(p!=null)p.sendMessage("§e工坊守备暂未开放。");return;}
        if(action.equals("leave")){
            if(kind==k&&joined.remove(p.getUniqueId())){if(b1!=null)b1.interruptRepair(p.getUniqueId());p.sendMessage("§7已退出工坊守备。");}else p.sendMessage("§7你没有报名本次守备。");return;
        }
        if(action.equals("repair")){
            if(kind==k&&b1!=null&&healthy()&&leaseMatches()&&Objects.equals(currentSite(k),site)&&b1.beginRepair(now,p,this::member,this::workshopGuard))p.sendMessage("§a开始紧急维修：请在核心内停留3秒，不要受伤。");
            else p.sendMessage("§e维修仅限本场已报名者、核心受损且尚未完成一次维修时，在核心范围操作。");return;
        }
        var r=currentSite(k);if(!healthy()||r==null||!local(k,p,k.arenaRadius)){p.sendMessage("§e请到已公开核验的西部复兴工坊现场，等待安全条件。");return;}
        if(action.equals("join")){
            if(kind!=k||round!=null||now>=starts||joined.size()>=4&&!joined.contains(p.getUniqueId())||!Objects.equals(r,site)){p.sendMessage("§e当前没有开放报名或报名已结束。");return;}
            joined.add(p.getUniqueId());p.sendMessage("§a已加入工坊守备，请留在现场。");return;
        }
        if(!action.equals("start")){p.sendMessage("§e用法：/wq activities defense status|start|join|repair|leave");return;}
        String key=WorkshopDefensePolicy.key(now);
        if(running()||budget.activeLease().isPresent()||!capacity(2)||!db.workshopMayStart(key,now)){p.sendMessage("§e守备正在进行、已达每日成功上限、冷却或预算不足。");return;}
        UUID id=UUID.randomUUID();var reservation=budget.tryAcquireActivityLease(k.site,id.toString(),2,DefensePlan.TTL_MS+30000L).orElse(null);
        if(reservation==null){p.sendMessage("§e暂时无法取得守备预算。");return;}
        lease=reservation;boolean persisted=false;
        try{persisted=reservation.reservedBudget()==2&&db.workshopBegin(key,id,now);}finally{if(!persisted)release();}
        if(!persisted){p.sendMessage("§e本次守备暂不可开始。");return;}
        kind=k;site=r;cycle=null;activeKey=key;eventId=id;openedAt=now;reservationCount=2;starts=now+k.joinMs;deadline=now+DefensePlan.TTL_MS;joined.add(p.getUniqueId());
        plugin.getServer().broadcastMessage("§6【工坊守备】§f西部复兴工坊 (-53,76,34) 报名20秒，最多4人。到站 /wq activities defense join 或手册活动入口加入。");
        plugin.getLogger().info("WORKSHOP_DEFENSE_START cycle="+activeKey+" event="+id);
    }
    WorkshopDefensePolicy.View bossView(Player p,String reward){
        var k=SceneKind.BOSS;String title=k.title;long now=System.currentTimeMillis();String key=BossPolicy.key(now);
        if(!bossPublic())return new WorkshopDefensePolicy.View(false,title,"","","",reward,false,false,false,false);
        boolean same=kind==k,local=local(k,p,k.arenaRadius);
        String state,objective;boolean start=false,join=false,leave=false,recover=false;
        if(same){leave=p!=null&&joined.contains(p.getUniqueId());
            if(round==null){state="报名中 · "+joined.size()+"/4人";objective=Math.max(0,(starts-now+999)/1000)+"秒后开始";join=local&&now<starts&&joined.size()<4&&!leave;}
            else {var br=(BossCombatRound)round;var z=mobs.get(br.bossId());if(bossRecovery){state="已清场 · 待回收";objective="实际贡献者60秒内现场确认回收；"+Math.max(0,(deadline-now+999)/1000)+"秒";recover=leave&&member(p)&&br.points().getOrDefault(p.getUniqueId(),0)>0;}else{state="第"+bossPhase.phase()+"/3阶段";objective=(z==null?"监工已击退":"监工生命 "+Math.ceil(z.getHealth()))+" · 剩余护卫"+br.guardsAlive()+" · "+Math.max(0,(deadline-now+999)/1000)+"秒";}}
        }else if(db.cycle(key).isPresent()){state="本窗口已成功";objective="在联络员附近领取，下一窗口再次参与";}
        else if(running()||budget.activeLease().isPresent()){state="其他战斗进行中";objective="请稍后重试";}
        else if(!healthy()||!capacity(3)){state="等待安全及怪物预算";objective="不与其他战斗同时刷怪";}
        else if(currentSite(k)==null){state="工坊现场待验证";objective="到场后重新检查";}
        else if(BossPolicy.windowEnd(now)-now<k.joinMs+k.battleMs){state="本窗口剩余时间不足";objective="下一窗口再参与";}
        else if(!db.bossMayStart(key,now)){state="失败冷却中（15分钟）";objective="稍后可重新报名";}
        else{state="可报名";objective="20秒报名，最多4人；战斗最长6分钟；每窗口仅一次成功";start=local;}
        return new WorkshopDefensePolicy.View(true,title,state,k.locationName()+" (-53,76,34)",objective,reward,start,join,recover,leave);
    }
    void bossAction(Player p,String action,long now)throws IOException{
        var k=SceneKind.BOSS;
        if(action.equals("leave")){if(p!=null&&kind==k&&joined.remove(p.getUniqueId()))p.sendMessage("§7已退出本场挑战。");return;}
        if(!bossPublic()||!local(k,p,k.arenaRadius)){if(p!=null)p.sendMessage("§e请到已核验开放的西部复兴工坊现场。");return;}
        var r=currentSite(k);if(!healthy()||r==null){p.sendMessage("§e等待安全条件。");return;}
        if(action.equals("recover")){
            if(kind!=k||!bossRecovery||now>=deadline||!leaseMatches()||!r.equals(site)||!(round instanceof BossCombatRound br)||!br.complete()||!member(p)||br.points().getOrDefault(p.getUniqueId(),0)<=0){p.sendMessage("§e须击退监工与全部护卫，并由真实战斗贡献者在现场回收。");return;}
            String key=lease.leaseId();if(!release()){abort(false,"预算清理失败");return;}
            if(bossCompletion.complete(activeKey,openedAt,now,eventId,key,br)){notifyMembers("§a监工挑战成功！返回联络员附近领取奖励。");clear();}else abort(false,"挑战回执不可用");return;
        }
        if(action.equals("join")){
            if(kind!=k||round!=null||now>=starts||joined.size()>=4&&!joined.contains(p.getUniqueId())||!r.equals(site)){p.sendMessage("§e当前没有开放报名或报名已结束。");return;}
            joined.add(p.getUniqueId());p.sendMessage("§a已报名，留在工坊现场。");return;
        }
        if(!action.equals("start")){p.sendMessage("§e用法：/wq activities boss status|start|join|recover|leave");return;}
        String key=BossPolicy.key(now);
        if(running()||budget.activeLease().isPresent()||!capacity(3)||!db.bossMayStart(key,now)||BossPolicy.windowEnd(now)-now<k.joinMs+k.battleMs){p.sendMessage("§e其他战斗进行中、本窗口已成功、冷却或时间/预算不足。");return;}
        UUID id=UUID.randomUUID();var reservation=budget.tryAcquireActivityLease(k.site,id.toString(),3,k.joinMs+k.battleMs+90000L).orElse(null);
        if(reservation==null){p.sendMessage("§e暂时无法取得活动预算。");return;}
        lease=reservation;boolean persisted=false;try{persisted=reservation.reservedBudget()==3&&db.bossBegin(key,id,now);}finally{if(!persisted)release();}
        if(!persisted){p.sendMessage("§e本次挑战暂不可开始。");return;}
        kind=k;site=r;cycle=null;activeKey=key;eventId=id;openedAt=now;reservationCount=3;starts=now+k.joinMs;deadline=starts+k.battleMs;joined.add(p.getUniqueId());
        plugin.getServer().broadcastMessage("§6【工坊监工挑战】§f西部复兴工坊报名20秒，最多4人。到站 /wq activities boss join；本窗口仅一次成功。");
    }
    private void tickBoss(long now,List<Player> present)throws IOException{
        if(now>=BossPolicy.windowEnd(openedAt)){abort(true,"挑战窗口结束");return;}
        if(round==null){
            if(now<starts)return;joined.retainAll(present.stream().map(Player::getUniqueId).toList());
            round=new BossCombatRound(joined);bossPhase=new BossPhase();pulse=new PreparedScenePulse(now,2);
            if(spawn(present,List.of(SceneKind.Role.BOSS)).size()!=1){abort(false,"没有合法首领出生位置");return;}
            notifyMembers("§6工坊监工挑战开始；留意防守阶段与破绽预警。");
        }
        for(Zombie z:mobs.values())if(!z.isValid()||!belongs(z)||!inside(z.getLocation(),kind.arenaRadius)){abort(false,"挑战敌人离开保护范围");return;}
        var br=(BossCombatRound)round;
        if(br.complete()){
            if(!bossRecovery){bossRecovery=true;deadline=Math.min(BossPolicy.windowEnd(openedAt),now+60000L);notifyMembers("§a监工和两名护卫已击退！有实际战斗贡献的玩家请在60秒内现场点击回收战利品。");}
            return;
        }
        var boss=mobs.get(br.bossId());
        if(boss!=null){
            double max=boss.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue();
            var step=bossPhase.observe(now,boss.getHealth(),max,br.guardsAlive());
            if(step.spawnGuards()){
                if(spawn(present,List.of(SceneKind.Role.GUARD,SceneKind.Role.GUARD)).size()!=2){abort(false,"没有合法护卫出生位置");return;}
                notifyMembers("§e监工进入防守！击退两名护卫可提前解除，最长15秒减伤50%。");
            }
            if(step.shieldEnded())notifyMembers("§a监工防守结束。");
            if(step.breakOpened())notifyMembers("§a监工出现5秒破绽，抓住机会！");
            if(step.breakEnded())notifyMembers("§7监工破绽结束。");
            if(bossPhase.phase()==1)hazardPulse(now,present);
        }
    }
    private boolean resizeWorkshopLease(int requested,long now){
        if(requested==reservationCount)return leaseMatches();
        if(!leaseMatches()||!release())return false;
        lease=budget.tryAcquireActivityLease(SceneKind.WORKSHOP.site,eventId.toString(),requested,Math.max(1000,deadline-now+30000L)).orElse(null);
        if(lease==null)return false;reservationCount=lease.reservedBudget();return reservationCount==requested&&leaseMatches();
    }
    private void tickWorkshop(long now,List<Player> present)throws IOException{
        if(b1==null){
            if(now<starts)return;
            joined.retainAll(present.stream().map(Player::getUniqueId).toList());
            b1=new B1SceneAdapter(joined,openedAt);round=b1.evidence();
            if(!capacity(b1.maxLive())||!resizeWorkshopLease(b1.maxLive(),now)){abort(false,"工坊守备预算不足");return;}
        }
        for(Zombie z:mobs.values())if(!z.isValid()||!belongs(z)||!workshopGuard(z.getLocation())){abort(false,"守备敌人离开保护范围");return;}
        if(b1.waveReady(now)){
            if(!mobs.isEmpty()||!capacity(b1.maxLive())){abort(false,"下一波守备预算或状态不满足");return;}
            List<SceneKind.Role> wave=new ArrayList<>();wave.add(SceneKind.Role.BREACHER);while(wave.size()<b1.maxLive())wave.add(SceneKind.Role.NORMAL);
            var ids=spawn(present,wave);if(ids.size()!=b1.maxLive()||!b1.bindWave(now,ids)){abort(false,"工坊守备无合法刷怪位置或波次异常");return;}
            notifyMembers("§c第 "+b1.state().wave()+"/2 波：拦截工坊破坏者，保护核心（"+b1.state().integrity()+"/3）。");
        }
        b1.observe(now,plugin.getServer().getWorld(world),mobs,plugin.getServer()::getPlayer,this::member,this::workshopGuard,this::notifyMembers);
        if(b1.failed()){abort(false,"核心失守或现场核验不满足");return;}
        if(b1.complete()){
            if(!leaseMatches()){abort(false,"预算租约已改变");return;}
            String leaseId=lease.leaseId();if(!release()){abort(false,"预算清理失败");return;}
            if(workshopCompletion.complete(activeKey,openedAt,now,eventId,leaseId,b1)){
                notifyMembers("§a守备成功！请返回联络员附近，从活动奖励列表领取。");
                plugin.getLogger().info("WORKSHOP_DEFENSE_COMPLETE cycle="+activeKey);clear();
            }else abort(false,"守备奖励回执不可用");
        }
    }
    private void interruptRepairOnMove(Player p,Location to){
        if(calibration!=null&&calibration.owner().equals(p.getUniqueId())&&!PreparedScenePulse.stationary(calibration.origin(),to))cancelCalibration(p.getUniqueId());
        if(kind==SceneKind.WORKSHOP&&b1!=null&&b1.state().repairing().filter(p.getUniqueId()::equals).isPresent()&&!B1SceneAdapter.insideCore(to,this::workshopGuard))b1.interruptRepair(p.getUniqueId());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void repairMove(PlayerMoveEvent e){interruptRepairOnMove(e.getPlayer(),e.getTo());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void repairTeleport(PlayerTeleportEvent e){cancelCalibration(e.getPlayer().getUniqueId());interruptRepairOnMove(e.getPlayer(),e.getTo());}
    @EventHandler public void repairQuit(PlayerQuitEvent e){cancelCalibration(e.getPlayer().getUniqueId());if(kind==SceneKind.WORKSHOP&&b1!=null)b1.interruptRepair(e.getPlayer().getUniqueId());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void repairDamage(EntityDamageEvent e){if(e.getEntity() instanceof Player q&&e.getFinalDamage()>0)cancelCalibration(q.getUniqueId());if(kind==SceneKind.WORKSHOP&&b1!=null&&e.getEntity() instanceof Player p&&e.getFinalDamage()>0)b1.interruptRepair(p.getUniqueId());}
    private boolean capacity(int count){World w=plugin.getServer().getWorld(world);return count>0&&w!=null&&xa.getUtils().countManagedZombies(w)+mobs.size()+count<=budget.currentGlobalCap();}
    private boolean leaseMatches(){return lease!=null&&eventId!=null&&budget.activeLease().filter(l->l.equals(lease)&&kind!=null&&l.regionId().equals(kind.site)&&l.activityId().equals(eventId.toString())&&l.reservedBudget()==reservationCount).isPresent();}
    void tick(long now){
        try{tickCalibration(now,plugin.getServer()::getPlayer);}catch(Exception|LinkageError e){if(calibration!=null)cancelCalibration(calibration.owner());plugin.getLogger().warning("SCENE_CALIBRATION_ISOLATED "+e.getClass().getSimpleName());}
        if(!running())return;
        try{
            if(!enabled(kind)||!healthy()||!Objects.equals(currentSite(kind),site)||!leaseMatches()||db.pending().isPresent()){abort(false,"现场条件改变");return;}
            if(now>=deadline||cycle!=null&&now>=cycle.end()){abort(true,"现场行动超时");return;}
            var present=present();
            if((round==null||!round.complete())&&present.isEmpty()){abort(true,"参与者已离场");return;}
            if(kind==SceneKind.WORKSHOP){tickWorkshop(now,present);return;}if(kind==SceneKind.BOSS){tickBoss(now,present);return;}
            if(round==null){
                if(now<starts)return;
                if(!capacity(kind.count())){abort(false,"怪物预算不足");return;}
                joined.retainAll(present.stream().map(Player::getUniqueId).toList());
                round=new SceneCombatRound(joined,kind.count());
                if(spawn(present,kind.roles).size()!=kind.count()){abort(false,"没有合适的公共战斗位置");return;}
                if(kind==SceneKind.RESCUE)medicPulse=new RescueMedicPulse(now);if(kind==SceneKind.GRID||kind==SceneKind.FROST)pulse=new PreparedScenePulse(now);
                notifyMembers(kind.startText());
            }
            for(Zombie z:mobs.values())if(!z.isValid()||!belongs(z)||!inside(z.getLocation(),kind.arenaRadius)){abort(false,"目标离开安全范围");return;}
            if(round.complete()){
                if(!leaseMatches()){abort(false,"预算租约已改变");return;}
                String leaseId=lease.leaseId();
                if(!release()){abort(false,"预算清理失败");return;}
                if(kind.complete(db,cycle,eventId,leaseId,round,now,era.getAsInt())){
                    notifyMembers(kind.clearText());
                    plugin.getLogger().info(kind.logPrefix()+"_COMBAT_CLEARED cycle="+cycle.key());
                    clear();
                }else abort(false,"战斗回执不可用");
            }else if(kind==SceneKind.RESCUE)healPulse(now);else if(kind==SceneKind.GRID||kind==SceneKind.FROST)hazardPulse(now,present());
        }catch(Exception|LinkageError ex){failed=true;plugin.getLogger().warning("SUPPLY_INVESTIGATION_ISOLATED "+ex.getClass().getSimpleName());abort(false,"内部校验异常");}
    }
    private void abort(boolean natural,String why){
        if(!running()){release();clear();return;}
        try{if(kind==SceneKind.WORKSHOP)db.workshopAbort(activeKey,eventId,System.currentTimeMillis());else if(kind==SceneKind.BOSS)db.bossAbort(activeKey,eventId,System.currentTimeMillis());else kind.abort(db,cycle,eventId,natural,round,System.currentTimeMillis());notifyMembers("§e"+kind.title+"中止："+why+(kind==SceneKind.WORKSHOP||kind==SceneKind.BOSS||kind==SceneKind.RELAY?"。可在活动范围与冷却规则允许时重试。":"。本次不重复生成敌人。"));plugin.getLogger().info(kind.logPrefix()+"_ABORT cycle="+activeKey+" "+why);}
        catch(Exception|LinkageError ex){failed=true;plugin.getLogger().warning("SUPPLY_INVESTIGATION_ABORT_UNCERTAIN "+ex.getClass().getSimpleName());}
        finally{release();clear();}
    }
    private boolean release(){
        if(lease==null)return true;String id=lease.leaseId();lease=null;
        boolean ok=DefenseLeaseRelease.release(budget,id,x->plugin.getLogger().warning("SUPPLY_INVESTIGATION_LEASE "+x));if(!ok)failed=true;return ok;
    }
    private void clear(){
        for(Zombie z:mobs.values())try{if(z.isValid()&&belongs(z))z.remove();}catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("SUPPLY_INVESTIGATION_CLEANUP "+ex.getClass().getSimpleName());}
        mobs.clear();roles.clear();medicPulse=null;pulse=null;b1=null;bossPhase=null;bossRecovery=false;joined.clear();cycle=null;site=null;eventId=null;kind=null;activeKey=null;reservationCount=0;round=null;openedAt=starts=deadline=0;
    }
    void close(){if(closed)return;closed=true;if(calibration!=null)cancelCalibration(calibration.owner());abort(false,"服务器维护");HandlerList.unregisterAll(this);}
    private boolean belongs(Entity e){
        if(eventId==null||kind==null||!eventId.toString().equals(e.getPersistentDataContainer().get(kind.tag,PersistentDataType.STRING)))return false;
        for(var k:SceneKind.values())if(k!=kind&&e.getPersistentDataContainer().has(k.tag,PersistentDataType.STRING))return false;
        return true;
    }
    private List<Location> positions(List<Player> members){return positions(members,kind==SceneKind.WORKSHOP?reservationCount:kind.count());}
    private List<Location> positions(List<Player> members,int count){
        World w=plugin.getServer().getWorld(world);if(w==null)return List.of();List<Location> list=new ArrayList<>(),choices=new ArrayList<>();
        for(int dx=-8;dx<=8;dx++)for(int dz=-8;dz<=8;dz++){
            int dd=dx*dx+dz*dz;if(dd<9||dd>90)continue;
            for(int dy=-2;dy<=2;dy++){
                Location l=new Location(w,kind.x+.5+dx,kind.y+dy,kind.z+.5+dz);
                if(!inside(l,kind.arenaRadius)||!publicChunk(l.clone().add(-1,0,-1))||!publicChunk(l.clone().add(1,0,1))||!publicChunk(l.clone().add(-1,0,1))||!publicChunk(l.clone().add(1,0,-1)))continue;
                if(regions.isProtectedAnchor(l)||regions.isProtectedAnchor(l.clone().add(0,-1,0))||regions.isProtectedAnchor(l.clone().add(0,1,0)))continue;
                Block floor=l.clone().add(0,-1,0).getBlock(),feet=l.getBlock(),head=l.clone().add(0,1,0).getBlock();
                if(!floor.getType().isSolid()||!feet.isPassable()||!head.isPassable()||feet.isLiquid()||head.isLiquid()||members.stream().anyMatch(p->p.getLocation().distanceSquared(l)<12.25)||mobs.values().stream().anyMatch(z->z.isValid()&&z.getLocation().distanceSquared(l)<4))continue;
                choices.add(l);break;
            }
        }
        choices.sort(Comparator.comparingDouble((Location l)->members.stream().mapToDouble(p->p.getLocation().distanceSquared(l)).min().orElse(1e10)).thenComparingInt(Location::getBlockX).thenComparingInt(Location::getBlockZ));
        for(Location l:choices){if(list.stream().anyMatch(x->x.distanceSquared(l)<4))continue;list.add(l);if(list.size()==count)return List.copyOf(list);}return List.of();
    }
    private List<UUID> spawn(List<Player> members,List<SceneKind.Role> waveRoles){
        var locs=positions(members,waveRoles.size());if(locs.size()!=waveRoles.size())return List.of();
        List<UUID> spawned=new ArrayList<>();
        for(var loc:locs){
            var role=waveRoles.get(spawned.size());boolean elite=role==SceneKind.Role.SENTINEL;
            Zombie z=loc.getWorld().spawn(loc,Zombie.class,CreatureSpawnEvent.SpawnReason.CUSTOM,false,mob->{
                mob.getPersistentDataContainer().set(kind.tag,PersistentDataType.STRING,eventId.toString());
                mob.getPersistentDataContainer().set(DefenseEvent.KEY,PersistentDataType.STRING,eventId.toString());
                mob.setPersistent(false);mob.setRemoveWhenFarAway(true);mob.setBaby(false);mob.setCanBreakDoors(false);mob.setCanPickupItems(false);mob.setShouldBurnInDay(false);
                if(mob.getEquipment()!=null)mob.getEquipment().clear();
                if(role==SceneKind.Role.BOSS){var hp=mob.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);if(hp!=null){hp.setBaseValue(BossPolicy.health(joined.size(),era.getAsInt()));mob.setHealth(hp.getValue());}var atk=mob.getAttribute(org.bukkit.attribute.Attribute.ATTACK_DAMAGE);if(atk!=null)atk.setBaseValue(Math.min(3,atk.getBaseValue()));if(mob.getEquipment()!=null){mob.getEquipment().setHelmet(new org.bukkit.inventory.ItemStack(Material.IRON_BLOCK));mob.getEquipment().setHelmetDropChance(0);}}
                if(elite){var hp=mob.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);if(hp!=null){hp.setBaseValue(Math.min(40,hp.getBaseValue()*1.5));mob.setHealth(hp.getValue());}ArmoredSentinel.decorate(mob);}
                if((role==SceneKind.Role.MEDIC||role==SceneKind.Role.BREACHER||role==SceneKind.Role.SURGE||role==SceneKind.Role.FROST_GUARD)&&mob.getEquipment()!=null){
                    mob.getEquipment().setHelmet(new org.bukkit.inventory.ItemStack(role==SceneKind.Role.MEDIC?Material.WHITE_BANNER:role==SceneKind.Role.SURGE?Material.REDSTONE_BLOCK:role==SceneKind.Role.FROST_GUARD?Material.LIGHT_BLUE_BANNER:Material.YELLOW_BANNER));mob.getEquipment().setHelmetDropChance(0);
                }
                mob.customName(Component.text(elite?"装甲巡卫":role==SceneKind.Role.MEDIC?"医护感染者":role==SceneKind.Role.BREACHER?"工坊破坏者":role==SceneKind.Role.SURGE?"电网畸变感染者":role==SceneKind.Role.FROST_GUARD?"寒霜守卫":role==SceneKind.Role.BOSS?"失控的工坊监工":role==SceneKind.Role.GUARD?"工坊护卫":kind.normalName(),NamedTextColor.RED));mob.setCustomNameVisible(true);
            });
            if(z==null||!z.isValid()||!belongs(z)||xa.getUtils().isManagedZombie(z)){if(z!=null&&owned(z))z.remove();return List.of();}
            mobs.put(z.getUniqueId(),z);roles.put(z.getUniqueId(),role);if(!round.add(z.getUniqueId(),z.getHealth()))return List.of();spawned.add(z.getUniqueId());
            if(role!=SceneKind.Role.BREACHER)z.setTarget(members.stream().min(Comparator.comparingDouble(p->p.getLocation().distanceSquared(loc))).orElseThrow());
        }return List.copyOf(spawned);
    }
    private void healPulse(long now){
        if(medicPulse==null||kind!=SceneKind.RESCUE)return;
        List<RescueMedicPulse.Sample> samples=new ArrayList<>();
        for(var entry:mobs.entrySet()){
            Zombie z=entry.getValue();var role=roles.get(entry.getKey());if((role!=SceneKind.Role.NORMAL&&role!=SceneKind.Role.MEDIC)||!z.isValid()||z.isDead()||!belongs(z)||!inside(z.getLocation(),kind.arenaRadius))continue;
            var l=z.getLocation();var attr=z.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);
            if(attr!=null)samples.add(new RescueMedicPulse.Sample(entry.getKey(),role==SceneKind.Role.MEDIC,l.getX(),l.getY(),l.getZ(),z.getHealth(),attr.getValue()));
        }
        boolean healed=false;
        for(UUID id:medicPulse.due(now,samples)){
            Zombie z=mobs.get(id);if(z==null||!z.isValid()||z.isDead()||!belongs(z)||roles.get(id)!=SceneKind.Role.NORMAL)continue;
            var hp=z.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH);if(hp==null)continue;
            double before=z.getHealth(),after=Math.min(hp.getValue(),before+RescueMedicPulse.AMOUNT);
            if(after>before){z.setHealth(after);healed=true;for(Player member:present())try{member.spawnParticle(Particle.HEART,z.getLocation().add(0,2,0),2,.2,.2,.2,0);}catch(RuntimeException|LinkageError ignored){}}
        }
        if(healed)notifyMembers("§e医护感染者为同场敌人恢复了少量生命。");
    }
    private void hazardPulse(long now,List<Player> members){
        if(pulse==null||!(kind==SceneKind.GRID||kind==SceneKind.FROST||kind==SceneKind.BOSS))return;
        var source=mobs.entrySet().stream().filter(e->roles.get(e.getKey())==SceneKind.Role.SURGE||roles.get(e.getKey())==SceneKind.Role.FROST_GUARD||roles.get(e.getKey())==SceneKind.Role.BOSS).map(Map.Entry::getValue).filter(z->z.isValid()&&!z.isDead()&&belongs(z)&&inside(z.getLocation(),kind.arenaRadius)).findFirst().orElse(null);
        var decision=pulse.advance(now,source==null?null:source.getLocation());
        if(decision==null)return;Location center=decision.center();
        if(!inside(center,kind.arenaRadius))return;
        if(decision.warning()){notifyMembers(kind==SceneKind.GRID?"§e电弧预警：3秒后触发，离开范围！":kind==SceneKind.BOSS?"§e监工烟尘预警：3秒后触发，离开范围！":"§b霜雾预警：3秒后触发，离开范围！");}
        for(Player p:members){
            if(!member(p))continue;
            try{p.spawnParticle(kind==SceneKind.GRID?Particle.ELECTRIC_SPARK:kind==SceneKind.BOSS?Particle.SMOKE:Particle.SNOWFLAKE,center.clone().add(0,1,0),20,2,0.5,2,0.02);
                if(decision.warning())p.playSound(center,Sound.BLOCK_NOTE_BLOCK_PLING,0.6f,0.8f);
            }catch(RuntimeException|LinkageError ignored){}
            if(decision.fire()&&(kind!=SceneKind.BOSS||pulse.firedCount()<=2)&&PreparedScenePulse.inRadius(center,p.getLocation())&&!p.hasPotionEffect(org.bukkit.potion.PotionEffectType.SLOWNESS))
                p.addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.SLOWNESS,40,0,false,true,true));
        }
    }
    private static Entity attacker(EntityDamageByEntityEvent e){var a=e.getDamager();return a instanceof Projectile p&&p.getShooter() instanceof Entity shooter?shooter:a;}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void target(EntityTargetLivingEntityEvent e){
        if(owned(e.getEntity())&&e.getTarget()!=null&&(!belongs(e.getEntity())||kind==SceneKind.WORKSHOP&&b1!=null&&b1.controlsBreacher(e.getEntity().getUniqueId())||!inside(e.getEntity().getLocation(),kind.arenaRadius)||!(e.getTarget() instanceof Player p)||!member(p)))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void damage(EntityDamageEvent e){
        if(owned(e.getEntity())&&(!(e instanceof EntityDamageByEntityEvent by)||!belongs(e.getEntity())||!inside(e.getEntity().getLocation(),kind.arenaRadius)||!(attacker(by) instanceof Player p)||!member(p)))e.setCancelled(true);
        if(e instanceof EntityDamageByEntityEvent by&&owned(attacker(by))&&(!belongs(attacker(by))||!inside(attacker(by).getLocation(),kind.arenaRadius)||!(e.getEntity() instanceof Player p)||!member(p)))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true) public void mitigateBoss(EntityDamageByEntityEvent e){
        if(kind!=SceneKind.BOSS||bossPhase==null||!(round instanceof BossCombatRound br)||!(e.getEntity() instanceof Zombie z)||!Objects.equals(br.bossId(),z.getUniqueId())||!belongs(z)||!(attacker(e) instanceof Player p)||!member(p))return;
        double finalDamage=e.getFinalDamage();if(finalDamage<=0)return;
        double max=z.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue();
        double limit=bossPhase.limitDamage(System.currentTimeMillis(),z.getHealth(),max,finalDamage);
        if(limit>=0&&Math.abs(limit-finalDamage)>0.00001)e.setDamage(Math.max(0,e.getDamage()*limit/finalDamage));
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void contribution(EntityDamageByEntityEvent e){
        if(round==null||!(e.getEntity() instanceof Zombie z)||!belongs(z)||!mobs.containsKey(z.getUniqueId())||!inside(z.getLocation(),kind.arenaRadius)||!(attacker(e) instanceof Player p)||!member(p))return;
        round.hit(z.getUniqueId(),p.getUniqueId(),Math.min(z.getHealth(),e.getFinalDamage()));
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void change(EntityChangeBlockEvent e){if(owned(e.getEntity()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void transform(EntityTransformEvent e){if(owned(e.getEntity()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST) public void death(EntityDeathEvent e){
        if(!owned(e.getEntity()))return;e.getDrops().clear();e.setDroppedExp(0);
        var z=e.getEntity();if(!belongs(z)||round==null)return;
        var killer=z.getKiller();var cause=z.getLastDamageCause();
        if(killer==null||!member(killer)||!inside(z.getLocation(),kind.arenaRadius)||!(cause instanceof EntityDamageByEntityEvent hit)||!(attacker(hit) instanceof Player p)||!p.getUniqueId().equals(killer.getUniqueId())||!round.kill(z.getUniqueId(),killer.getUniqueId())){abort(false,"无有效击杀证据");return;}
        long now=System.currentTimeMillis();if(kind==SceneKind.WORKSHOP&&(b1==null||!b1.verifiedKill(now,z.getUniqueId()))){abort(false,"防守波次证据无效");return;}
        mobs.remove(z.getUniqueId());roles.remove(z.getUniqueId());
        if(round.complete())tick(now);
    }
    @EventHandler public void loaded(EntitiesLoadEvent e){for(Entity entity:e.getEntities())if(owned(entity)&&!belongs(entity))entity.remove();}
}
