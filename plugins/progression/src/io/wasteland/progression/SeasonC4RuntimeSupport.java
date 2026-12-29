package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import io.wasteland.progression.api.*;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.season.*;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.event.HandlerList;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.plugin.ServicePriority;
import java.io.IOException;
import java.util.*;

/** Explicit isolated C4 native composition. Does not open legacy campaign, Expansion, or P2A ledger. */
final class SeasonC4RuntimeSupport implements AutoCloseable, SeasonC8SharedRuntime {
    static final String LOGICAL="TEST_ONLY_C4_RELAY_FACILITY", REGION="test_only_c4_relay_facility", GOAL="c4_defense_hold";
    private final WastelandProgression plugin;
    private final NativeEra1C1Service service;
    private final SeasonLedger ledger;
    private final String world;
    private SeasonC4MachineBridge machine;
    private SpawnBalance spawn;
    private DifficultyProfiles difficulty;
    private RegionManager regions;
    private SeasonDefenseRuntime defense;
    private SeasonEraTransitionAdapter transition;
    private BukkitTask ticker;
    private boolean closed, runtimeFault, chapterPressureFault, defenseClosedForC8;
    private int ticks, regionTicks;
    SeasonC4RuntimeSupport(WastelandProgression plugin,NativeEra1C1Service service,SeasonLedger ledger,String world) {
        this.plugin=plugin;this.service=service;this.ledger=ledger;this.world=world;
        if(!Bukkit.isPrimaryThread()||!service.isC4NativeEnabled())throw new IllegalStateException("C4 QA not authorized");
        machine=new SeasonC4MachineBridge(plugin,service);
        if(!plugin.getConfig().getBoolean("qa-season-defense-enabled",false)&&!plugin.getConfig().getBoolean("qa-season-chapter-pressure-enabled",false))return;
        try {
            initSharedSpawn();
            ticker=plugin.getServer().getScheduler().runTaskTimer(plugin,this::tick,20,20);
            initializeDefenseIfReady();
        } catch(Exception|LinkageError e) {
            runtimeFault=true; plugin.getLogger().warning("SEASON_SHARED_SPAWN_RUNTIME_BLOCKED "+e.getClass().getSimpleName()+": "+e.getMessage());
            closeDefenseOnly();
        }
    }
    private void initSharedSpawn() throws Exception {
        boolean qaSeason=plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_ACTIVE,false);
        boolean qaMutation=plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_MUTATIONS,false);
        if(!SeasonPluginGate.isQaSeasonDefenseAuthorized(plugin.getServer().getWorldContainer().toPath(),
                plugin.getServer().getPort(),plugin.getServer().getIp(),qaSeason,qaMutation,true))
            throw new IllegalStateException("explicit season QA gate closed");
        if(!"wasteland".equals(world))throw new IllegalStateException("unexpected frozen world");
        var xa=plugin.getServer().getPluginManager().getPlugin("xApocalypse");
        if(!(xa instanceof xApocalypse x))throw new IllegalStateException("xApocalypse unavailable");
        if(plugin.getServer().getServicesManager().load(RegionSpawnBudget.class)!=null||
                plugin.getServer().getServicesManager().load(RegionQueryService.class)!=null)
            throw new IllegalStateException("existing region/spawn service conflict");
        spawn=new SpawnBalance(x,world,()->x.getConfig().getInt("performance.max-total-zombies",20));
        spawn.setFarmBalanceEnabled(plugin.getConfig().getBoolean("spawn-farm-balance-enabled",true));
        difficulty=new DifficultyProfiles(x,plugin.getDataFolder().toPath().resolve("difficulty-profiles.yml"),spawn);
        int diff=ledger.currentDifficulty();
        // Do not rewrite settings to disguise interrupted transition or drift.
        if(ledger.eraTransitionState()==EraTransitionState.APPLYING||ledger.eraTransitionState()==EraTransitionState.RECONCILIATION_REQUIRED)
            throw new IllegalStateException("pending era reconciliation");
        if(!difficulty.matchesDisk(diff)) {
            // Explicit setup for isolated fresh QA only; never on later era or pending request.
            if(!plugin.getConfig().getBoolean("qa-season-initialize-difficulty",false)||diff!=0||
                ledger.eraTransitionState()!=EraTransitionState.NONE||ledger.isChapterCompleted(4))
                throw new IllegalStateException("difficulty drift; initialization refused");
            difficulty.apply(diff);
            plugin.getLogger().info("SEASON_C4_QA_DIFFICULTY_INITIALIZED");
        }else spawn.apply(diff);
        if(!difficulty.matches(diff))throw new IllegalStateException("difficulty runtime mismatch");
        plugin.getServer().getPluginManager().registerEvents(spawn,plugin);
        plugin.getServer().getServicesManager().register(RegionSpawnBudget.class,spawn,plugin,ServicePriority.Normal);
        plugin.getLogger().info("SEASON_SHARED_SPAWN_READY era="+ledger.currentEra());
    }
    private void initializeDefenseIfReady(){
        if(defenseClosedForC8||runtimeFault||regions!=null||spawn==null||!plugin.getConfig().getBoolean("qa-season-defense-enabled",false))return;
        if(!ledger.isChapterOpen(4)&&!ledger.isChapterCompleted(4))return;
        try{initDefense();}catch(Exception|LinkageError ex){
            runtimeFault=true;plugin.getLogger().warning("SEASON_C4_NATIVE_RUNTIME_BLOCKED "+ex.getClass().getSimpleName()+": "+ex.getMessage());
            // Preserve the single already verified spawn service; refuse new C4 writes on partial binding.
            if(defense!=null)defense.close();
            if(regions!=null){HandlerList.unregisterAll(regions);plugin.getServer().getServicesManager().unregister(RegionQueryService.class,regions);try{regions.close();}catch(IOException ignored){}regions=null;}
            spawn.setRestoredSafeZoneCheck(null);
        }
    }
    private void initDefense() throws Exception {
        if(service.c4Engine().isEmpty()||!LOGICAL.equals(service.c4Engine().orElseThrow().expectedDefenseSiteId()))throw new IllegalStateException("C4 frozen engine/site not ready");
        var xa=plugin.getServer().getPluginManager().getPlugin("xApocalypse");
        if(!(xa instanceof xApocalypse x)||plugin.getServer().getServicesManager().load(RegionSpawnBudget.class)!=spawn||plugin.getServer().getServicesManager().load(RegionQueryService.class)!=null)throw new IllegalStateException("shared spawn/region service conflict");
        boolean qaSeason=plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_ACTIVE,false);
        boolean qaMutation=plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_MUTATIONS,false);
        regions=new RegionManager(plugin,x,world,ledger::currentEra,ledger::isChapterCompleted,this::safeDawn,difficulty::noBloodMoon);
        if(regions.isProtectionActive())spawn.setRestoredSafeZoneCheck(loc->{try{return regions.isInRestoredSafeZone(loc);}catch(RuntimeException ex){return false;}});

        plugin.getServer().getServicesManager().register(RegionQueryService.class,regions,plugin,ServicePriority.Normal);
        transition=new SeasonEraTransitionAdapter(ledger,new SeasonEraTransitionAdapter.DifficultyTarget(){
            public int readEffectiveDifficulty() throws IOException {try{for(int i=0;i<4;i++)if(difficulty.matches(i))return i;}catch(Exception e){throw new IOException(e);}throw new IOException("unknown difficulty");}
            public void applyDifficulty(int target) throws IOException {try{difficulty.apply(target);}catch(Exception e){throw new IOException(e);}}
            public boolean verifyDifficultyMatches(int expected) throws IOException {try{return difficulty.matches(expected);}catch(Exception e){throw new IOException(e);}}
        });
        if(transition.handleStartupRecoveryCheck().code()!=SeasonEraTransitionAdapter.TransitionOutcomeCode.HEALTHY_NO_TRANSITION)
            throw new IllegalStateException("startup transition needs reconciliation");
        service.injectC4EraTransitionAdapter(transition);
        Era1C4Engine.DefenseReceiptAuthority auth=new Era1C4Engine.DefenseReceiptAuthority(){
            public boolean verifySiteBinding(SeasonDefenseReceipt receipt,String expectedFrozenSiteId,String expectedWorld){
                if(!LOGICAL.equals(expectedFrozenSiteId)||!world.equals(expectedWorld)||!REGION.equals(receipt.siteId())||!world.equals(receipt.world()))return false;
                return verifyRegionBinding() && defense!=null && defense.isAuthenticInFlightReceipt(receipt);
            }
            public boolean verifyDefenseLease(SeasonDefenseReceipt receipt){return defense!=null&&defense.isAuthenticInFlightReceipt(receipt)&&verifyRegionBinding();}
            public boolean verifyZeroCoreDamage(SeasonDefenseReceipt receipt){return !receipt.coreBreached()&&verifyDefenseLease(receipt);}
        };
        service.bindC4DefenseAuthority(auth);
        defense=SeasonDefenseRuntime.tryStart(plugin,x,spawn,regions,r-> {
            if(defense==null||!defense.isAuthenticInFlightReceipt(r)||!verifyRegionBinding())return SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
            var result=service.handleNativeC4DefenseReceipt(r,auth);
            return result.main().credited()?SeasonDefenseReceiptPort.Acknowledgement.ACKNOWLEDGED:SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
        },world,4,GOAL,REGION,ledger::currentDifficulty,this::objectiveOpen,this::safeEnvironment,qaSeason,qaMutation,true);
        regionTicks=0;
        plugin.getLogger().info("SEASON_C4_NATIVE_SUPPORT_READY defense="+defense.enabled()+" region="+REGION+" era="+ledger.currentEra());
    }
    private boolean verifyRegionBinding(){
        if(regions==null||!regions.isBusinessAvailable()) return false;
        var r=regions.getRegion(REGION).orElse(null);
        return r!=null && r.id().equals(REGION)&&r.world().equals(world)&&r.centerX()==1050&&r.centerY()==70&&r.centerZ()==1050
                && r.publicVisible()&&r.verifiedReady()&&!r.isPaused()&&"NONE".equals(r.transitionState())
                && regions.isProtectedCoreChunk(world,1050>>4,1050>>4);
    }
    private boolean objectiveOpen(){return !closed&&!runtimeFault&&ledger.isChapterOpen(4)&&ledger.isGoalOpen(4,GOAL)
            && ledger.eraTransitionState()==EraTransitionState.NONE &&verifyRegionBinding();}
    private boolean safeEnvironment(){
        if(closed||runtimeFault||ledger.isPaused()||ledger.pendingDonationTx().isPresent()||ledger.pendingHybridMedicalTx().isPresent()||
                difficulty==null||!difficulty.noBloodMoon()||plugin.getServer().getTPS()[0]<18.5)return false;
        long[] a=plugin.getServer().getTickTimes().clone();if(a.length>0){Arrays.sort(a);if(a[Math.max(0,(int)Math.ceil(a.length*.95)-1)]>40_000_000L)return false;}
        return true;
    }
    private boolean safeDawn(){var w=plugin.getServer().getWorld(world);return w!=null&&w.getTime()<1000&&safeEnvironment();}
    /** Reuse the proven P2 ordinary-horde gate, bound to the actual P3 season ledger. */
    private void refreshChapterPressure(){
        if(spawn==null||difficulty==null||chapterPressureFault||spawn.chapterGateFault())return;
        if(!plugin.getConfig().getBoolean("qa-season-chapter-pressure-enabled",false))return;
        try{
            int era=ledger.currentEra();
            if(era<0||era>3||ledger.currentDifficulty()!=era||spawn.era()!=era)return;
            var candidate=ChapterPressure.desiredOpen(era,ledger::isChapterCompleted,ledger::isChapterOpen);
            if(candidate.isEmpty())return;
            var desired=candidate.get();
            int activeChapter=era*4+desired.step()+1;
            if(desired.equals(spawn.chapterStage()))return;
            var w=plugin.getServer().getWorld(world);
            boolean activeDefense=defense!=null&&defense.running();
            boolean healthy=safeEnvironment()&&spawn.runtimeMatches(era);
            boolean pending=ledger.pendingDonationTx().isPresent()||ledger.pendingHybridMedicalTx().isPresent();
            if(!ChapterPressure.safeToApply(true,ledger.isPaused(),ledger.eraTransitionState()==EraTransitionState.NONE,
                    pending,!difficulty.noBloodMoon(),spawn.activeLease().isPresent(),activeDefense,healthy,
                    w!=null&&w.getTime()<1000,plugin.getServer().getOnlinePlayers().isEmpty()))return;
            spawn.setChapterStage(desired);
            plugin.getLogger().info("SEASON_CHAPTER_PRESSURE_APPLIED chapter="+activeChapter+" managedHordeCap="+desired.ordinaryHordeCap()+" sameTick="+desired.sameTickHordeCap()+" activityCap="+desired.eventBudget());
        }catch(RuntimeException|LinkageError ex){chapterPressureFault=true;spawn.clearChapterStage();plugin.getLogger().warning("SEASON_CHAPTER_PRESSURE_FAULT "+ex.getClass().getSimpleName());}
    }
    private void tick(){
        if(closed||runtimeFault||spawn==null)return;
        try{
            if(++ticks%20==0)spawn.prune();
            refreshChapterPressure();
            initializeDefenseIfReady();
            if(regions==null||runtimeFault)return;
            if(++regionTicks==2)regions.validateRuntimeGoals(); regions.tick();if(regionTicks%5==0)regions.samplePlayers(null);
            if(plugin.getConfig().getBoolean("qa-season-era-apply-enabled",false)&&ledger.eraTransitionState()==EraTransitionState.REQUESTED
                    &&safeDawn()&&spawn.activeLease().isEmpty()&&(defense==null||!defense.running())){
                var r=transition.executeApplyAndConfirm(ledger.currentEra());
                plugin.getLogger().info("SEASON_C4_NATIVE_ERA_APPLY "+r.code()+" era="+r.currentEra());
                if(r.code()!=SeasonEraTransitionAdapter.TransitionOutcomeCode.APPLIED_AND_CONFIRMED)runtimeFault=true;
            }
        }catch(RuntimeException|LinkageError e){runtimeFault=true;plugin.getLogger().warning("SEASON_C4_RUNTIME_FAULT "+e.getClass().getSimpleName());if(defense!=null)defense.close();}
    }
    /**
     * Explicitly closes ONLY C4's own SeasonDefenseRuntime for the C8 takeover. The shared regions,
     * SpawnBalance, DifficultyProfiles, SeasonEraTransitionAdapter and the single C4 ticker (including
     * its shared safe-dawn era-apply) keep running on the exact same instances and are never recreated.
     * {@link #c4DefenseClosedForC8()} stays true and {@link #initializeDefenseIfReady()} never rebuilds
     * the C4 defense listener afterwards.
     */
    void closeDefenseForC8(){
        defenseClosedForC8=true;
        SeasonDefenseRuntime d=defense;
        defense=null;
        if(d!=null)try{d.close();}catch(RuntimeException|LinkageError ex){
            plugin.getLogger().warning("C4 defense close for C8 failed: "+ex.getClass().getSimpleName());
        }
    }
    @Override public RegionQueryService regionQuery(){return regions;}
    @Override public SpawnBalance spawnBudget(){return spawn;}
    @Override public DifficultyProfiles difficultyProfiles(){return difficulty;}
    @Override public SeasonEraTransitionAdapter eraTransitionAdapter(){return transition;}
    @Override public boolean c4DefenseClosedForC8(){
        return defenseClosedForC8&&(defense==null||defense.isClosed());
    }
    boolean command(CommandSender sender,String[] args){
        if(defense==null){sender.sendMessage("§e当前主线站防尚未接入真实区域服务。");return true;}
        return defense.command(sender,args);
    }
    List<String> complete(CommandSender sender,String[] args){return defense==null?List.of():defense.complete(sender,args);}
    /**
     * Read-only native difficulty proof used by the explicit C5 opening gate. It never mutates state:
     * only when era=1, ledger difficulty=1, no transition is active, the live DifficultyProfiles matches 1,
     * and the injected transition adapter's startup check reports HEALTHY_NO_TRANSITION.
     */
    @Override public boolean c5RuntimeHealthy(){
        return !closed && !runtimeFault && difficulty!=null && transition!=null && spawn!=null
                && ledger.currentEra()==1 && ledger.currentDifficulty()==1
                && ledger.eraTransitionState()==EraTransitionState.NONE && ledger.fault().isEmpty();
    }

    @Override public boolean verifyC5PrerequisiteDifficulty(){
        if(closed||runtimeFault||difficulty==null||transition==null)return false;
        try{
            if(ledger.currentEra()!=1||ledger.currentDifficulty()!=1)return false;
            if(ledger.eraTransitionState()!=EraTransitionState.NONE)return false;
            if(!difficulty.matches(1))return false;
            var check=transition.handleStartupRecoveryCheck();
            return check.code()==SeasonEraTransitionAdapter.TransitionOutcomeCode.HEALTHY_NO_TRANSITION
                    &&ledger.currentEra()==1&&ledger.currentDifficulty()==1
                    &&ledger.eraTransitionState()==EraTransitionState.NONE;
        }catch(Exception|LinkageError ex){return false;}
    }
    private void closeDefenseOnly(){
        if(ticker!=null){ticker.cancel();ticker=null;}
        if(defense!=null)defense.close();
        if(spawn!=null){HandlerList.unregisterAll(spawn);plugin.getServer().getServicesManager().unregister(RegionSpawnBudget.class,spawn);}
        if(regions!=null){HandlerList.unregisterAll(regions);plugin.getServer().getServicesManager().unregister(RegionQueryService.class,regions);try{regions.close();}catch(IOException e){plugin.getLogger().warning("QA region close failed");}finally{regions=null;}} spawn=null;
    }
    @Override public void close(){if(closed)return;closed=true;closeDefenseOnly();if(machine!=null)machine.close();}
}

