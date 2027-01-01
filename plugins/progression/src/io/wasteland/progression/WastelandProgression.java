package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.deleted.xapocalypse.xApocalypseUtils;
import com.deleted.xapocalypse.xApocalypseUtils.ZombieType;
import com.hydrazz.airdrop.model.DropChestHolder;
import io.wasteland.progression.era1.Era1C4Engine;
import io.github.thebusybiscuit.slimefun4.api.events.SlimefunBlockPlaceEvent;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import me.pikamug.quests.BukkitQuestsPlugin;
import me.pikamug.quests.events.quester.BukkitQuesterPostCompleteQuestEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.*;
import org.bukkit.block.data.Ageable;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.event.player.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.logging.Level;

public final class WastelandProgression extends JavaPlugin implements Listener,TabExecutor {
    static final String[] ERAS={"失联·火种","重建·工坊","工业·远征","反攻·黎明"};
    static final String[] TITLES={"废土先行者","火种守护者","钢铁奠基者","黎明开拓者"};
    static final Set<String> POWER=Set.of("solar_generators","coal_generator","energy_regulator");
    static final Map<String,String> NAMES=Map.of(); // legacy menu compiled for old tests, not registered
    static final NamespacedKey MEDICINE=Objects.requireNonNull(NamespacedKey.fromString("xapocalypse:medicine"));
    private CampaignLedger ledger;
    private NoticeFeed notices;
    private HandbookCollector collector;
    private HandbookController handbook;
    private CampaignPlan plan;
    private DifficultyProfiles difficulty; private SpawnBalance spawnBalance;
    private P2ARewardService p2aRewards;
    private boolean chapterPressureFault;
    private xApocalypse xa;
    private BukkitQuestsPlugin quests;
    private Expansion expansion;
    private NativeRoamingEncounter roamingEncounter;
    private CombatLootService combatLoot;
    private P4IndustryMilestones p4Industry;
    private P4CombatEnhancements p4Combat;
    private org.bukkit.scheduler.BukkitTask p4StartupTask;
    private P3PublicStatusWriter p3PublicStatus;
    private ResourceWorldService resourceWorld;
    private SupplyEvents supplies;
    private RegionManager regions;
    private DefenseEvent defense;
    private io.wasteland.progression.season.SeasonPluginGate.StartupDecision seasonGateDecision;
    private io.wasteland.progression.season.SeasonRuntimeFacade seasonFacade;
    private io.wasteland.progression.season.SeasonActivationContext seasonActivation;
    private io.wasteland.progression.season.SeasonCompletionSource completionSource;
    private org.bukkit.scheduler.BukkitTask productionTickTask;
    private SeasonDefenseRuntime productionDefense;
    private io.wasteland.progression.season.SeasonEraTransitionAdapter productionTransition;
    private ProductionSeasonSharedRuntime productionSharedRuntime;
    private SeasonC4MachineBridge productionC4Bridge;
    private boolean productionRuntimeFault,productionDefenseBlocked,productionC8Blocked;
    private long productionC8RetryAtMs;
    private int productionTicks,productionRegionTicks;
    private io.wasteland.progression.season.UnifiedRewardCatalog rewardCatalog;
    private NativeSeasonRewardService nativeSeasonRewards;
    private NativeTypedRewardService nativeTypedRewards;
    private NicknameService nicknames;
    private NativeEra1C1Service nativeEra1C1;
    private SeasonC4RuntimeSupport seasonC4Support;
    private SeasonC5RuntimeSupport seasonC5Support;
    private SeasonC6RuntimeSupport seasonC6Support;
    private SeasonC7RuntimeSupport seasonC7Support;
    private SeasonC8RuntimeSupport seasonC8Support;
    private LaterCombatRuntimeSupport laterCombatSupport;
    private LaterSeasonRuntimeSupport seasonLaterSupport;
    boolean tryOpenC7AfterC6(){
        if(seasonC7Support==null || completionSource==null || !completionSource.isChapterCompleted(6))return false;
        if(completionSource.isChapterOpen(7))return true;
        for(String line:seasonC7Support.handleConsoleOpenCommand())getLogger().info(line);
        return completionSource.isChapterOpen(7);
    }
    boolean tryOpenC6AfterC5(){
        if(seasonC6Support==null || completionSource==null || !completionSource.isChapterCompleted(5))return false;
        if(completionSource.isChapterOpen(6))return true;
        for(String line:seasonC6Support.handleConsoleOpenCommand())getLogger().info(line);
        return completionSource.isChapterOpen(6);
    }
    private SeasonEntryMenu seasonMenu;
    private ActionDashboard actionDashboard;
    private boolean qaDashboardAuthorized;
    private FirstEntryHint entryHints;
    private boolean armed,fault,supplyFault,verified,feedbackReady;
    private String worldName;
    private final List<CampaignLedger.Credit> queue=new ArrayList<>();
    private final Map<UUID,String> vesselChunks=new HashMap<>();
    private java.lang.reflect.Method shipLookup;
    private final Map<UUID,Component> priorListNames=new HashMap<>();
    private static final DateTimeFormatter CHINA=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of("Asia/Shanghai"));
    static String eraName(int era){return era>=4?"黎明计划完成":(era+1)+"/4 · "+ERAS[era];}
    static String receiptName(String id){
        int n=Integer.parseInt(id.substring(1));
        return switch(id.charAt(0)){case 'c'->"篇章 "+n+" 补给";case 'e'->"时代 "+n+" 贡献奖励";case 'p'->"时代 "+n+" 推动者奖励";case 'd'->"时代 "+n+" 杰出贡献奖励";default->id;};
    }
    static String machineNames(String ids){
        return Arrays.stream(ids.split(",")).map(id->switch(id){
            case "ELECTRIC_ORE_GRINDER"->"电力碎矿机";case "ELECTRIC_DUST_WASHER"->"电动洗矿机";case "ELECTRIC_FURNACE"->"电炉";
            case "ENERGY_REGULATOR"->"能源调节器";case "SOLAR_GENERATOR"->"太阳能发电机";case "COAL_GENERATOR"->"煤发电机";
            case "SMALL_CAPACITOR"->"小型储能电容";case "MEDIUM_CAPACITOR"->"中型储能电容";case "BIG_CAPACITOR"->"大型储能电容";case "LARGE_CAPACITOR"->"巨型储能电容";
            case "TINKERS_TABLE"->"匠魂工具台";case "NTW_AUTO_CRAFTER"->"网络自动合成机";case "NTW_AUTO_CRAFTER_WITHHOLDING"->"预留型网络合成机";
            case "AUTO_CRAFTING_TABLE"->"全自动工作台";case "AUTO_ENHANCED_CRAFTING_TABLE"->"自动增强工作台";
            case "SOLAR_GENERATOR_2"->"高级太阳能";case "SOLAR_GENERATOR_3"->"黑金刚石太阳能";case "SOLAR_GENERATOR_4"->"充能太阳能";
            case "COAL_GENERATOR_2"->"煤发电机II";case "ELECTRIC_ORE_GRINDER_2"->"碎矿机II";case "ELECTRIC_DUST_WASHER_2"->"洗矿机II";case "ELECTRIC_FURNACE_2"->"电炉II";case "CHARGING_BENCH"->"充电台";default->id;
        }).reduce((a,b)->a+" / "+b).orElse(ids);
    }
    static String goalHint(CampaignPlan.Goal g){
        return switch(g.kind()){
            case "donate"->"提交普通原版物品";case "sf"->"提交科技手册中的真实对应物品";
            case "medicine"->"提交xApocalypse真实药品";case "sfplace"->"开放后实际放置："+machineNames(g.arg());
            case "place"->"开放后在主世界实际放置";case "harvest"->"收获成熟小麦、胡萝卜、土豆或甜菜根";
            case "kill"->g.arg().equals("frost")?"亲手击败实际冻尸/寒霜变种":g.arg().equals("defense")?"亲手击败感染者；血月期间每只计2":"亲手击败感染者";
            case "voyage"->"驾驶BlockShips或原版船驶过不同区块，自动登记";
            case "visit"->"抵达 "+g.arg().substring(0,g.arg().lastIndexOf(','))+"，点击登记或 /wq report";
            case "airdrop"->"回收原生空投，或交32铁锭作为一次应急补给";
            default->"完成该目标";
        };
    }
    @Override public void onEnable(){
        saveDefaultConfig();armed=getConfig().getBoolean("armed",false);worldName=getConfig().getString("world","wasteland");
        try{
            Path dataDir=getDataFolder().toPath();
            boolean qaSeasonFlag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_QA_SEASON_ACTIVE,false);
            boolean productionSeasonFlag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_PRODUCTION_SEASON_ACTIVE,false);
            var boot=io.wasteland.progression.season.SeasonPluginGate.evaluateStartup(
                    getServer().getWorldContainer().toPath(),getServer().getPort(),qaSeasonFlag,productionSeasonFlag,
                    dataDir,dataDir.resolve("campaign-v3.properties"),dataDir.resolve("p2a-rewards.ledger"));
            seasonGateDecision=boot.decision();
            if(seasonGateDecision.isSeasonActive()){ TaskExperienceBottle.register(this);
                seasonFacade=boot.activeFacade();
                if(seasonGateDecision.isProductionSeasonActive()){
                    seasonActivation=io.wasteland.progression.season.SeasonActivationContext.production(seasonFacade);
                    try{startProductionSeason(dataDir);}catch(Exception|LinkageError ex){
                        getLogger().log(Level.SEVERE,"[P3-Season] production season composition failed; context reset (fail-closed)",ex);
                        resetSeasonActivation();
                        getServer().getPluginManager().disablePlugin(this);
                    }
                    return;
                }
                seasonActivation=io.wasteland.progression.season.SeasonActivationContext.qa(seasonFacade);
                completionSource=seasonFacade.completionSource().orElseThrow();
                boolean qaMutationsFlag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_QA_SEASON_MUTATIONS,false);
                boolean qaTypedOptInFlag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_QA_TYPED_REWARDS_OPTIN,false);
                boolean qaMutationsAuthorized=io.wasteland.progression.season.SeasonPluginGate.isQaMutationsAuthorized(
                        getServer().getWorldContainer().toPath(),getServer().getPort(),getServer().getIp(),qaSeasonFlag,qaMutationsFlag);
                boolean qaTypedAuthorized=io.wasteland.progression.season.SeasonPluginGate.isQaTypedRewardsAuthorized(
                        getServer().getWorldContainer().toPath(),getServer().getPort(),getServer().getIp(),qaSeasonFlag,qaMutationsFlag,qaTypedOptInFlag);
                rewardCatalog=io.wasteland.progression.season.UnifiedRewardCatalog.openReadOnly(
                        seasonFacade,dataDir,dataDir.resolve("campaign-v3.properties"),dataDir.resolve("p2a-rewards.ledger"),
                        NativeSeasonRewardService::isValidNativeMaterial);
                nativeSeasonRewards=new NativeSeasonRewardService(this,seasonFacade,rewardCatalog,qaMutationsAuthorized);
                nativeTypedRewards=new NativeTypedRewardService(this,seasonFacade,dataDir,qaTypedAuthorized);
                nativeTypedRewards.startP4WorldRewards((BukkitQuestsPlugin)getServer().getPluginManager().getPlugin("Quests"));
                nativeTypedRewards.startLandRewards();
                if(getConfig().getBoolean("qa-nicknames-enabled",false)&&qaMutationsAuthorized)startNicknames(false);
                nativeTypedRewards.startEraRankRewards();
                nativeTypedRewards.startTravelCoupons();
                getServer().getServicesManager().register(io.wasteland.progression.api.AccountEntitlementService.class,
                        nativeTypedRewards.entitlementService(),this,org.bukkit.plugin.ServicePriority.Normal);
                boolean qaEra1C1Flag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_QA_ERA1_C1_NATIVE,false);
                boolean qaEra1C1Authorized=io.wasteland.progression.season.SeasonPluginGate.isQaEra1C1NativeAuthorized(
                        getServer().getWorldContainer().toPath(),getServer().getPort(),getServer().getIp(),qaSeasonFlag,qaMutationsFlag,qaEra1C1Flag);
                if(qaEra1C1Authorized){
                    nativeEra1C1=new NativeEra1C1Service(this,seasonFacade);
                    if(nativeEra1C1.isC4NativeEnabled()){try{seasonC4Support=new SeasonC4RuntimeSupport(this,nativeEra1C1,seasonFacade.seasonLedger().orElseThrow(),worldName);}catch(RuntimeException|LinkageError ex){getLogger().warning("C4 runtime support blocked: "+ex.getClass().getSimpleName());}}
                    boolean qaEra2C5Flag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_QA_ERA2_C5_NATIVE,false);
                    boolean qaEra2C5Authorized=io.wasteland.progression.season.SeasonPluginGate.isQaEra2C5NativeAuthorized(
                            getServer().getWorldContainer().toPath(),getServer().getPort(),getServer().getIp(),qaSeasonFlag,qaMutationsFlag,qaEra2C5Flag);
                    if(qaEra2C5Authorized){try{seasonC5Support=new SeasonC5RuntimeSupport(this,nativeEra1C1,seasonFacade.seasonLedger().orElseThrow(),worldName,seasonC4Support,true);nativeEra1C1.bindC5RuntimeSupport(seasonC5Support);}catch(RuntimeException|LinkageError ex){seasonC5Support=null;getLogger().warning("C5 runtime support blocked: "+ex.getClass().getSimpleName()+" "+ex.getMessage());}}
                }
                if(nativeEra1C1!=null&&seasonC4Support!=null){
                    boolean qaEra2C6Flag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_QA_ERA2_C6_NATIVE,false);
                    boolean qaEra2C6Authorized=io.wasteland.progression.season.SeasonPluginGate.isQaEra2C6NativeAuthorized(getServer().getWorldContainer().toPath(),getServer().getPort(),getServer().getIp(),qaSeasonFlag,qaMutationsFlag,qaEra2C6Flag);
                    if(qaEra2C6Authorized){try{seasonC6Support=new SeasonC6RuntimeSupport(this,nativeEra1C1,seasonFacade.seasonLedger().orElseThrow(),worldName,seasonC4Support,true);nativeEra1C1.bindC6RuntimeSupport(seasonC6Support);}catch(RuntimeException|LinkageError ex){seasonC6Support=null;getLogger().warning("C6 runtime support blocked: "+ex.getClass().getSimpleName()+" "+ex.getMessage());}}
                }
                if(nativeEra1C1!=null&&seasonC4Support!=null){
                    boolean qaEra2C7Flag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_QA_ERA2_C7_NATIVE,false);
                    boolean qaEra2C7Authorized=io.wasteland.progression.season.SeasonPluginGate.isQaEra2C7NativeAuthorized(getServer().getWorldContainer().toPath(),getServer().getPort(),getServer().getIp(),qaSeasonFlag,qaMutationsFlag,qaEra2C7Flag);
                    if(qaEra2C7Authorized){try{seasonC7Support=new SeasonC7RuntimeSupport(this,nativeEra1C1,seasonFacade.seasonLedger().orElseThrow(),worldName,seasonC4Support,true);nativeEra1C1.bindC7RuntimeSupport(seasonC7Support);}catch(RuntimeException|LinkageError ex){seasonC7Support=null;getLogger().warning("C7 runtime support blocked: "+ex.getClass().getSimpleName()+" "+ex.getMessage());}}
                }
                if(nativeEra1C1!=null&&seasonC4Support!=null){
                    boolean qaEra2C8Flag=getConfig().getBoolean(io.wasteland.progression.season.SeasonPluginGate.CONFIG_QA_ERA2_C8_NATIVE,false);
                    boolean qaEra2C8Authorized=io.wasteland.progression.season.SeasonPluginGate.isQaEra2C8NativeAuthorized(getServer().getWorldContainer().toPath(),getServer().getPort(),getServer().getIp(),qaSeasonFlag,qaMutationsFlag,qaEra2C8Flag);
                    if(qaEra2C8Authorized){
                        SeasonC8RuntimeSupport built=null;
                        try{
                            seasonC4Support.closeDefenseForC8();
                            built=new SeasonC8RuntimeSupport(this,nativeEra1C1,seasonFacade.seasonLedger().orElseThrow(),worldName,seasonC4Support,true);
                            nativeEra1C1.bindC8RuntimeSupport(built);
                            seasonC8Support=built;
                        }catch(RuntimeException|LinkageError ex){
                            if(built!=null)try{built.close();}catch(RuntimeException ignored){}
                            seasonC8Support=null;
                            getLogger().warning("C8 runtime support blocked: "+ex.getClass().getSimpleName()+" "+ex.getMessage());
                        }
                    }
                }
                startQaLaterRuntime(qaSeasonFlag,qaMutationsFlag);
                // Same UI code, only in the already hard-gated localhost QA environment with synthetic actors.
                qaDashboardAuthorized=qaMutationsAuthorized&&getConfig().getBoolean("qa-experience-dashboard-enabled",false);
                if(qaDashboardAuthorized){
                    quests=(BukkitQuestsPlugin)getServer().getPluginManager().getPlugin("Quests");
                    if(p4QaAuthorized())startP4Supplement(dataDir);
                    actionDashboard=new ActionDashboard(this);
                    getServer().getPluginManager().registerEvents(actionDashboard,this);
                    try{p3PublicStatus=new P3PublicStatusWriter(this,seasonFacade.seasonLedger().orElseThrow(),dataDir);}
                    catch(Exception|LinkageError ex){getLogger().warning("QA dashboard public-plan read unavailable: "+ex.getClass().getSimpleName());}
                }
                seasonMenu=createSeasonEntryMenu(qaMutationsAuthorized);
                getServer().getPluginManager().registerEvents(new PersonalEntryListener(),this);
                Objects.requireNonNull(getCommand("worldquest")).setExecutor(this);
                getCommand("worldquest").setTabCompleter(this);
                var menuCmd=getCommand("menu");
                if(menuCmd!=null){menuCmd.setExecutor(this);menuCmd.setTabCompleter(this);}
                getServer().getPluginManager().registerEvents(NonOpCommandTreeFilter.conservativeDefault(),this);
                getLogger().info("[P3-Season] SEASON_ACTIVE (isolated QA "+(qaEra1C1Authorized?"era1-c1-native":qaMutationsAuthorized?"restricted-mutations":"read-only")+"): season="+completionSource.activeSeasonId()+" era="+completionSource.currentEra()+"; unified rewards ready (qaMutations="+qaMutationsAuthorized+", qaEra1C1="+qaEra1C1Authorized+", qaTyped="+qaTypedAuthorized+"); legacy CampaignLedger/P2A/Expansion/listeners NOT opened.");
                return;
            }
            if(!seasonGateDecision.allowLegacyBoot()){
                boot.close();
                getLogger().severe("[P3-Season] Startup gate FAIL-CLOSED ("+seasonGateDecision.mode()+"): "+seasonGateDecision.detail()+"; legacy campaign/rewards blocked.");
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
            xa=(xApocalypse)getServer().getPluginManager().getPlugin("xApocalypse");
            quests=(BukkitQuestsPlugin)getServer().getPluginManager().getPlugin("Quests");
            if(xa==null||quests==null)throw new IllegalStateException("required hooks unavailable");
            Path file=getDataFolder().toPath().resolve("campaign.tsv");if(!Files.exists(file))saveResource("campaign.tsv",false);
            try(var in=Files.newInputStream(file)){plan=CampaignPlan.read(in);}
            ledger=new CampaignLedger(getDataFolder().toPath().resolve("campaign-v3.properties"),plan);
            completionSource=new LegacyCampaignCompletionAdapter(ledger);
            try{
                p2aRewards=new P2ARewardService(this,ledger,worldName,()->active()&&!ledger.paused());
                p2aRewards.start();
                getServer().getScheduler().runTaskTimer(this,()->{
                    try{if(p2aRewards!=null)p2aRewards.tick();}
                    catch(RuntimeException ex){getLogger().warning("P2A reward tick unavailable: "+ex.getClass().getSimpleName());}
                },400,400);
            }catch(RuntimeException ex){getLogger().warning("P2A reward module unavailable: "+ex.getClass().getSimpleName());}
            spawnBalance=new SpawnBalance(xa,worldName,()->xa.getConfig().getInt("performance.max-total-zombies",20));
            spawnBalance.setFarmBalanceEnabled(getConfig().getBoolean("spawn-farm-balance-enabled",false));
            spawnBalance.apply(0);
            difficulty=new DifficultyProfiles(xa,getDataFolder().toPath().resolve("difficulty-profiles.yml"),spawnBalance);
            if(armed&&ledger.transition().equals("APPLYING")){fault=true;getLogger().severe("Interrupted era change; use console recover");}
            if(armed&&!fault&&!difficulty.matchesDisk(ledger.difficulty())){fault=true;getLogger().severe("Difficulty mismatch; console recovery required");}
            if(armed&&!fault)spawnBalance.apply(ledger.difficulty());
            getServer().getPluginManager().registerEvents(spawnBalance,this);
            getServer().getScheduler().runTaskTimer(this,spawnBalance::prune,400,400);
            getLogger().info(spawnBalance.status());
            Objects.requireNonNull(getCommand("worldquest")).setExecutor(this);
            getCommand("worldquest").setTabCompleter(this);
            var menuCmd=getCommand("menu");
            if(menuCmd!=null){menuCmd.setExecutor(this);menuCmd.setTabCompleter(this);}
            collector=new HandbookCollector(this);
            try{notices=new NoticeFeed(this);}catch(Exception ex){getLogger().warning("Notice feed unavailable: "+ex.getClass().getSimpleName());}
            try{new FeedbackCommands(this).init();feedbackReady=true;}catch(Exception ex){getLogger().warning("Feedback command unavailable: "+ex.getClass().getSimpleName());}
            try{
                regions=new RegionManager(this,xa,worldName,()->completionSource.currentEra(),completionSource::isChapterCompleted,this::dawn,difficulty::noBloodMoon);
                if(regions.isProtectionActive())spawnBalance.setRestoredSafeZoneCheck(loc->{try{return regions.isInRestoredSafeZone(loc);}catch(RuntimeException ex){return false;}});
                getServer().getServicesManager().register(io.wasteland.progression.api.RegionQueryService.class,regions,this,org.bukkit.plugin.ServicePriority.Normal);
                getServer().getServicesManager().register(io.wasteland.progression.api.RegionContributionService.class,regions,this,org.bukkit.plugin.ServicePriority.Normal);
            }catch(Exception ex){getLogger().log(Level.SEVERE,"Region framework unavailable; campaign/quests/expansion independent",ex);regions=null;}
            getServer().getServicesManager().register(io.wasteland.progression.api.RegionSpawnBudget.class,spawnBalance,this,org.bukkit.plugin.ServicePriority.Normal);
            handbook=new HandbookController(ledger,getLogger(),new HandbookController.Gateway(){
                @Override public String displayPlayer(String uuid,String raw){return friendlyStoredPlayer(uuid,raw);}
                @Override public HandbookSnapshot collect(Player p,boolean forceRefresh){return collector.collect(p,ledger,xa,quests,expansion,supplies,notices,regions,worldName,active(),feedbackReady,p2aRewards!=null&&p2aRewards.isReady(),forceRefresh);}
                @Override public boolean campaignDonate(Player p,String goalKey,int amount){return runCampaignTx(p,()->donate(p,goalKey,amount),WastelandProgression.this::problem);}
                @Override public boolean campaignReport(Player p,String goalKey){
                    try{report(p,goalKey);if(fault){p.closeInventory();p.sendMessage("§c世界任务暂停，等待管理员核对。");return false;}return true;}
                    catch(IllegalArgumentException ex){p.sendMessage("§c"+ex.getMessage());return true;}
                    catch(RuntimeException ex){getLogger().log(Level.WARNING,"Campaign report failed",ex);p.sendMessage("§e登记暂时不可用。");return true;}
                }
                @Override public boolean campaignClaim(Player p,String receiptId){return runCampaignTx(p,()->claim(p,receiptId),WastelandProgression.this::problem);}
                @Override public boolean campaignAdvance(Player p){return runCampaignTx(p,()->advance(p),WastelandProgression.this::problem);}
                @Override public void campaignHistoryText(Player p,int eraZeroBased){
                    try{history(p,eraZeroBased);}
                    catch(IllegalArgumentException ex){p.sendMessage("§c"+ex.getMessage());}
                    catch(RuntimeException ex){getLogger().log(Level.WARNING,"Campaign history view failed",ex);p.sendMessage("§e荣誉册暂不可查看。");}
                }
                @Override public void activityDonate(Player p,String cycleKey,String goalId,int amount){if(expansion!=null)expansion.donateFromMenu(p,cycleKey,goalId,amount);}
                @Override public void activityReport(Player p,String cycleKey,String goalId){if(expansion!=null)expansion.reportFromMenu(p,cycleKey,goalId);}
                @Override public void activityClaim(Player p,String cycleKey){if(expansion!=null)expansion.claimFromMenu(p,cycleKey);}
                @Override public boolean regionDonate(Player p,String regionId,String goalKey,int amount){return runRegionIsolated("regionDonate",()->regions==null||regions.donateFromPlayer(p,regionId,goalKey,amount),false);}
                @Override public boolean regionReport(Player p,String regionId,String goalKey){return runRegionIsolated("regionReport",()->regions==null||regions.reportFromPlayer(p,regionId,goalKey),true);}
                @Override public boolean regionClaim(Player p,String regionId,String receiptKey){return runRegionIsolated("regionClaim",()->regions==null||regions.claimRewardFromPlayer(p,regionId,receiptKey),false);}
                @Override public boolean regionDailySupply(Player p,String regionId){return runRegionIsolated("regionDailySupply",()->regions==null||regions.claimDailySupplyFromPlayer(p,regionId),false);}
                @Override public boolean regionReplay(Player p,String regionId){return runRegionIsolated("regionReplay",()->regions==null||regions.replayStoryFromPlayer(p,regionId),true);}
                @Override public void regionHonorsText(Player p,String regionId){if(regions!=null)runRegionIsolated("regionHonors",()->{regions.showHonors(p,regionId);return true;},false);}
                @Override public boolean openOwnedTechBook(Player p){return collector.tryOpenOwnedGuideBook(p);}
                @Override public boolean isQuestsEnabled(){return quests!=null&&quests.isEnabled();}
                @Override public Optional<String> lookupLoadedQuestName(String questId){
                    if(quests==null||!quests.isEnabled())return Optional.empty();
                    return quests.getLoadedQuests().stream().filter(q->q!=null&&questId.equals(q.getId())).map(me.pikamug.quests.quests.Quest::getName).findFirst();
                }
                @Override public boolean showQuestObjectives(Player p,String questId){
                    if(quests==null||!quests.isEnabled()||!p.hasPermission("quests.quest"))return false;
                    var quester=quests.getQuester(p.getUniqueId());
                    if(quester==null)return false;
                    for(var q:quester.getCurrentQuests().keySet()){
                        if(q!=null&&questId.equals(q.getId())){
                            quester.showCurrentObjectives(q,quester,false);
                            return true;
                        }
                    }
                    return false;
                }
                @Override public boolean hasCommandPermission(Player p,MenuPolicy.AllowedCommand cmd){
                    if(cmd==MenuPolicy.AllowedCommand.CLAIM_MENU||cmd==MenuPolicy.AllowedCommand.CLAIM_INFO)return collector.hasLandClaimCommandPermission(p,cmd.permission());
                    return cmd.permission()==null||p.hasPermission(cmd.permission());
                }
                @Override public void scheduleNextTick(Runnable task){getServer().getScheduler().runTask(WastelandProgression.this,task);}
            });
            getServer().getPluginManager().registerEvents(this,this);
            getServer().getPluginManager().registerEvents(NonOpCommandTreeFilter.conservativeDefault(),this);
            getServer().getScheduler().runTaskLater(this,()->{try{validateGoals();verified=true;getLogger().info("V3 validated "+plan.chapters.size()+" chapters, "+plan.goals.size()+" goals; era="+ledger.era()+", armed="+armed+", fault="+fault);}catch(Exception ex){problem(ex);}if(regions!=null)runRegionIsolated("validateRuntimeGoals",()->{regions.validateRuntimeGoals();return true;},false);},40);
            getServer().getScheduler().runTaskTimer(this,this::flush,20,20);
            getServer().getScheduler().runTaskTimer(this,this::tick,100,100);
            getServer().getScheduler().runTaskTimer(this,this::voyageTick,100,100);
            if(getConfig().getBoolean("supply.enabled",true)){
                var ap=getServer().getPluginManager().getPlugin("AirdropPro");
                if(ap!=null&&ap.isEnabled())try{supplies=new SupplyEvents((com.hydrazz.airdrop.AirdropProPlugin)ap,getDataFolder().toPath().resolve("supply.last"));getServer().getScheduler().runTaskTimer(this,this::supplyTick,1200,1200);}catch(Exception ex){supplyFault=true;getLogger().log(Level.WARNING,"Supply coordinator unavailable",ex);}
            }
            try{if(getConfig().getBoolean("expansion.enabled",true))expansion=new Expansion(this,xa,worldName,()->completionSource.currentDifficulty(),()->active()&&!ledger.paused()&&ledger.transition().equals("NONE"),()->safeExpansionEvent());}
            catch(Exception ex){getLogger().log(Level.SEVERE,"Expansion unavailable; campaign independent",ex);}
            if(getConfig().getBoolean("defense-events-enabled",false)&&regions!=null&&expansion!=null)try{defense=new DefenseEvent(this,xa,regions,spawnBalance,expansion,this::safeDefenseEvent);}catch(RuntimeException|LinkageError ex){getLogger().warning("Defense events unavailable; other gameplay unchanged");}
        }catch(Exception ex){getLogger().log(Level.SEVERE,"Could not load campaign; existing gameplay unchanged",ex);getServer().getPluginManager().disablePlugin(this);}
    }
    // ---------------------------------------------------------------------------------------------
    // P3-103 production new-season composition root (default OFF; only entered through the explicit
    // production gate + approved release). Never opens legacy CampaignLedger/P2A/Expansion old ledger.
    // ---------------------------------------------------------------------------------------------
    private void startProductionSeason(Path dataDir) throws Exception {
        io.wasteland.progression.season.SeasonLedger sl=seasonFacade.seasonLedger().orElseThrow(()->new IllegalStateException("missing season ledger"));
        completionSource=sl;
        if(getConfig().getBoolean("season-optional-bounties-v1-enabled",false)){
            int start=sl.enableOptionalBounties();getLogger().info("[P3-Optional] v1 enabled from chapter "+start);
        }
        rewardCatalog=io.wasteland.progression.season.UnifiedRewardCatalog.openReadOnly(
                seasonFacade,dataDir,dataDir.resolve("campaign-v3.properties"),dataDir.resolve("p2a-rewards.ledger"),
                NativeSeasonRewardService::isValidNativeMaterial);
        nativeSeasonRewards=new NativeSeasonRewardService(this,seasonFacade,rewardCatalog,true,seasonActivation.actorPolicy(),true);
        nativeTypedRewards=new NativeTypedRewardService(this,seasonFacade,dataDir,true,true,seasonActivation.actorPolicy());
        nativeTypedRewards.startLandRewards();
        if(getConfig().getBoolean("player-nickname-enabled",true))startNicknames(true);
        nativeTypedRewards.startEraRankRewards();

        getServer().getServicesManager().register(io.wasteland.progression.api.AccountEntitlementService.class,
                nativeTypedRewards.entitlementService(),this,org.bukkit.plugin.ServicePriority.Normal);
        xa=(xApocalypse)getServer().getPluginManager().getPlugin("xApocalypse");
        quests=(BukkitQuestsPlugin)getServer().getPluginManager().getPlugin("Quests");
        if(xa==null||quests==null||!getServer().getPluginManager().isPluginEnabled("xApocalypse")||!getServer().getPluginManager().isPluginEnabled("Quests"))
            throw new IllegalStateException("required hooks unavailable");
        nativeTypedRewards.startP4WorldRewards(quests);
        var ship=getServer().getPluginManager().getPlugin("BlockShips");
        if(ship!=null)try{shipLookup=Class.forName("anon.def9a2a4.blockships.ShipRegistry",false,ship.getClass().getClassLoader()).getMethod("byVehicle",Entity.class);}catch(ReflectiveOperationException ex){getLogger().warning("BlockShips lookup unavailable; vanilla vessels remain valid");}
        int diff=sl.currentDifficulty();
        if(sl.eraTransitionState()==io.wasteland.progression.season.SeasonModels.EraTransitionState.APPLYING
                ||sl.eraTransitionState()==io.wasteland.progression.season.SeasonModels.EraTransitionState.RECONCILIATION_REQUIRED)
            throw new IllegalStateException("unreconciled era transition at production activation");
        spawnBalance=new SpawnBalance(xa,worldName,()->xa.getConfig().getInt("performance.max-total-zombies",20));
        spawnBalance.setFarmBalanceEnabled(getConfig().getBoolean("spawn-farm-balance-enabled",false));
        difficulty=new DifficultyProfiles(xa,dataDir.resolve("difficulty-profiles.yml"),spawnBalance);
        if(!difficulty.matchesDisk(diff))throw new IllegalStateException("difficulty profile drift at production activation; refuse auto-overwrite");
        spawnBalance.apply(diff);
        if(!difficulty.matches(diff))throw new IllegalStateException("difficulty runtime mismatch");
        getServer().getPluginManager().registerEvents(spawnBalance,this);
        getServer().getServicesManager().register(io.wasteland.progression.api.RegionSpawnBudget.class,spawnBalance,this,org.bukkit.plugin.ServicePriority.Normal);
        productionTransition=new io.wasteland.progression.season.SeasonEraTransitionAdapter(sl,new io.wasteland.progression.season.SeasonEraTransitionAdapter.DifficultyTarget(){
            public int readEffectiveDifficulty()throws IOException{try{for(int i=0;i<4;i++)if(difficulty.matches(i))return i;}catch(Exception e){throw new IOException(e);}throw new IOException("unknown difficulty");}
            public void applyDifficulty(int target)throws IOException{try{difficulty.apply(target);}catch(Exception e){throw new IOException(e);}}
            public boolean verifyDifficultyMatches(int expected)throws IOException{try{return difficulty.matches(expected);}catch(Exception e){throw new IOException(e);}}
        });
        if(productionTransition.handleStartupRecoveryCheck().code()!=io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionOutcomeCode.HEALTHY_NO_TRANSITION)
            throw new IllegalStateException("startup transition needs reconciliation");
        try{notices=new NoticeFeed(this);}catch(Exception ex){getLogger().warning("Notice feed unavailable: "+ex.getClass().getSimpleName());}
        try{new FeedbackCommands(this).init();feedbackReady=true;}catch(Exception ex){getLogger().warning("Feedback command unavailable: "+ex.getClass().getSimpleName());}
        nativeTypedRewards.startDailyCoupons(quests);
        regions=new RegionManager(this,xa,worldName,sl::currentEra,sl::isChapterCompleted,this::productionSafeDawn,difficulty::noBloodMoon);
        if(regions.isProtectionActive())spawnBalance.setRestoredSafeZoneCheck(loc->{try{return regions.isInRestoredSafeZone(loc);}catch(RuntimeException ex){return false;}});
        getServer().getServicesManager().register(io.wasteland.progression.api.RegionQueryService.class,regions,this,org.bukkit.plugin.ServicePriority.Normal);
        getServer().getServicesManager().register(io.wasteland.progression.api.RegionContributionService.class,regions,this,org.bukkit.plugin.ServicePriority.Normal);
        if(getConfig().getBoolean("expansion.enabled",true))
            expansion=new Expansion(this,xa,worldName,sl::currentDifficulty,this::productionExpansionAllowed,this::productionSafeExpansionEvent,()->nativeTypedRewards==null?null:nativeTypedRewards.accountLedgerForLoopRewards()).mountRescueGate(()->nativeTypedRewards==null?null:nativeTypedRewards.accountLedgerForLoopRewards(),()->nativeTypedRewards!=null&&nativeTypedRewards.isMountRecoveryAvailable()).routeRewardGate(()->nativeTypedRewards!=null&&nativeTypedRewards.isTravelCouponsAvailable()).catchupGrant(sl::restoreMissedMementoFromActivity).loopBoxSpec(sl::approvedLoopBoxSpec);
        // P3 has its own composition root; the legacy CampaignLedger is intentionally not opened.
        // One SupplyEvents coordinator, scheduled by the existing productionTick (no second timer).
        if(getConfig().getBoolean("supply.enabled",true)){
            var ap=getServer().getPluginManager().getPlugin("AirdropPro");
            if(ap instanceof com.hydrazz.airdrop.AirdropProPlugin nativeAir&&nativeAir.isEnabled())try{
                supplies=new SupplyEvents(nativeAir,dataDir.resolve("supply.last"));
                getLogger().info("[P3-Supply] coordinator enabled from current era "+(sl.currentEra()+1));
            }catch(Exception|LinkageError ex){supplyFault=true;getLogger().warning("[P3-Supply] coordinator unavailable: "+ex.getClass().getSimpleName());}
        }
        if(expansion!=null&&regions!=null&&spawnBalance!=null){expansion.initializeSupplyInvestigation(regions,spawnBalance,this::productionSupplyInvestigationSafe);expansion.frostChapterGate(()->completionSource!=null&&completionSource.isChapterCompleted(10));}
        combatLoot=CombatLootService.startIfConfigured(this,xa,worldName,this::productionActive);
        if(expansion!=null&&getConfig().getBoolean("season-production-roaming-enabled",false))roamingEncounter=new NativeRoamingEncounter(this,expansion,worldName,sl::currentEra,this::productionSafeExpansionEvent);
        // P3-109: bind the verified C1-C8 real task cores to the single production activation context
        // and the exact shared production services created above. Missing/invalid production config
        // fails closed here (startup aborts/reset) with a readable Chinese reason.
        io.wasteland.progression.era1.Era1Models.Era1Manifest era1Manifest=loadProductionEra1Manifest(dataDir);
        nativeEra1C1=new NativeEra1C1Service(this,seasonFacade,seasonActivation.actorPolicy(),era1Manifest);
        nativeTypedRewards.startVerifiedPublicTravel(nativeEra1C1);
        nativeEra1C1.injectC4EraTransitionAdapter(productionTransition);
        productionC4Bridge=new SeasonC4MachineBridge(this,nativeEra1C1);
        productionSharedRuntime=new ProductionSeasonSharedRuntime(sl,spawnBalance,regions,difficulty,productionTransition,this::productionSharedRuntimeHealthy);
        seasonC5Support=new SeasonC5RuntimeSupport(this,nativeEra1C1,sl,worldName,productionSharedRuntime,true,seasonActivation.actorPolicy(),true);
        nativeEra1C1.bindC5RuntimeSupport(seasonC5Support);
        seasonC6Support=new SeasonC6RuntimeSupport(this,nativeEra1C1,sl,worldName,productionSharedRuntime,true,seasonActivation.actorPolicy(),true);
        nativeEra1C1.bindC6RuntimeSupport(seasonC6Support);
        seasonC7Support=new SeasonC7RuntimeSupport(this,nativeEra1C1,sl,worldName,productionSharedRuntime,true,seasonActivation.actorPolicy(),true);
        nativeEra1C1.bindC7RuntimeSupport(seasonC7Support);
        startProductionLaterRuntime(sl);
        startP4Supplement(dataDir);
        try{
            int gate=getConfig().getInt("resource-world.min-chapter",4);
            if(gate<1||gate>16)throw new IllegalArgumentException("invalid resource-world.min-chapter");
            resourceWorld=new ResourceWorldService(this,worldName,
                    ()->productionActive()&&(sl.isChapterOpen(gate)||sl.isChapterCompleted(gate)),
                    p->productionMenuPlayerEligible(p.getUniqueId()));
            new ResourceWorldNativeGuards(this,resourceWorld);
        }catch(Exception|LinkageError ex){if(resourceWorld!=null)resourceWorld.nativeGuardsUnavailable();getLogger().warning("资源世界模块关闭："+ex.getClass().getSimpleName());}
        actionDashboard=new ActionDashboard(this);getServer().getPluginManager().registerEvents(actionDashboard,this);
        seasonMenu=createProductionSeasonEntryMenu();
        getServer().getPluginManager().registerEvents(new PersonalEntryListener(),this);
        getServer().getPluginManager().registerEvents(new ProductionSeasonListener(),this);
        Objects.requireNonNull(getCommand("worldquest")).setExecutor(this);
        getCommand("worldquest").setTabCompleter(this);
        var menuCmd=getCommand("menu");
        if(menuCmd!=null){menuCmd.setExecutor(this);menuCmd.setTabCompleter(this);}
        getServer().getPluginManager().registerEvents(NonOpCommandTreeFilter.conservativeDefault(),this);
        getServer().getScheduler().runTaskLater(this,()->{if(regions!=null)runRegionIsolated("validateRuntimeGoals",()->{regions.validateRuntimeGoals();return true;},false);},40);
        try{p3PublicStatus=new P3PublicStatusWriter(this,sl,dataDir);p3PublicStatus.tick();}catch(Exception ex){getLogger().warning("P3 public projection unavailable: "+ex.getClass().getSimpleName());}
        productionTickTask=getServer().getScheduler().runTaskTimer(this,this::productionTick,20,20);
        getLogger().info("[P3-Season] SEASON_ACTIVE (production approved release): season="+sl.activeSeasonId()+" era="+sl.currentEra()
                +" difficulty="+diff+"; single RegionManager/SpawnBalance/DifficultyProfiles/Expansion reused; legacy CampaignLedger/P2A NOT opened; C1-C8 production task runtime bound.");
    }
    private void startNicknames(boolean production) {
        try{
            nicknames=new NicknameService(this,production,this::refreshNicknameProjection);
            getLogger().info("NICKNAME_DIRECTORY_READY mode="+(production?"production":"qa"));
        }catch(Exception|LinkageError ex){
            getLogger().warning("Nickname directory inactive: "+ex.getClass().getSimpleName());
            var c=getCommand("nick");if(c!=null)c.setExecutor((sender,command,label,args)->{sender.sendMessage("§c昵称服务暂不可用，原登录名不受影响。");return true;});
        }
    }
    void nicknameOnboarding(Player p){
        if(!p.isOp()&&p.hasPermission("wasteland.nick")&&entryHints().claimOnce(p.getUniqueId(),FirstEntryHint.Kind.NICKNAME,System.currentTimeMillis(),true))p.sendMessage(Component.text("想让朋友更容易认出你？ [设置昵称 /nick]",NamedTextColor.AQUA).clickEvent(ClickEvent.suggestCommand("/nick ")));
    }
    private void refreshNicknameProjection(Player p){
        if(nativeTypedRewards!=null)nativeTypedRewards.clearNicknameTitle(p);
        if(nicknames!=null)nicknames.applyBase(p);
        if(nativeTypedRewards!=null)nativeTypedRewards.refreshNicknameTitle(p);
    }
    public UUID resolvePlayerNickname(String input){return nicknames==null?null:nicknames.resolveAlias(input);}
    public String playerNickname(UUID id){return nicknames==null?"":nicknames.alias(id);}
    public String friendlyPlayerName(UUID id,String raw){return nicknames==null?raw:nicknames.friendly(id,raw);}
    public String friendlyPlayerLogin(String raw){return nicknames==null?raw:nicknames.friendlyLogin(raw);}
    String friendlyStoredPlayer(String uuid,String raw){
        try{return friendlyPlayerName(UUID.fromString(uuid),raw);}
        catch(IllegalArgumentException|NullPointerException ex){return raw;}
    }
    String leaderboardName(UUID id,String fallback){String nickname=nicknames==null?"":nicknames.alias(id);return nickname.isBlank()?fallback:nickname;}
    Component nicknameChatName(Player p){return nicknames==null?Component.text(p.getName(),NamedTextColor.WHITE):nicknames.chatName(p);}
    Component nicknameTabName(Player p){return nicknames==null?Component.text(p.getName(),NamedTextColor.WHITE):nicknames.tabName(p);}
    private io.wasteland.progression.era1.Era1Models.Era1Manifest loadProductionEra1Manifest(Path dataDir) throws Exception {
        String raw=getConfig().getString(NativeEra1C1Service.CONFIG_PRODUCTION_ERA1_CONTENT_JSON,"");
        if(raw==null||raw.isBlank())
            throw new IllegalStateException("缺少正式 C1-C4 canonical 配置键 "+NativeEra1C1Service.CONFIG_PRODUCTION_ERA1_CONTENT_JSON+"，已 fail-closed");
        Path path=Path.of(raw.trim());
        if(!path.isAbsolute())path=dataDir.resolve(path);
        path=path.normalize();
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
            throw new IllegalStateException("正式 C1-C4 canonical 文件不存在或为符号链接: "+path);
        io.wasteland.progression.era1.Era1Models.Era1Manifest manifest=io.wasteland.progression.era1.Era1Catalog.loadProductionCandidateManifest(path);
        var compiled=io.wasteland.progression.era1.Era1Compiler.compile(manifest);
        if(!compiled.report().activationAllowed()){
            var blockers=compiled.report().blockers();
            String first=blockers.isEmpty()?"unknown blocker":blockers.get(0).code()+" "+blockers.get(0).message();
            throw new IllegalStateException("正式 C1-C4 canonical 未通过生产冻结核验（不得使用 TEST_ONLY/未授权/TBD 站点）: "+first);
        }
        for(int ch=1;ch<=4;ch++){
            if(!compiled.chapters().containsKey(ch)||!compiled.frozenRulesFor(ch).hasContentBinding())
                throw new IllegalStateException("正式 C1-C4 canonical 缺少第 "+ch+" 章冻结绑定，已 fail-closed");
        }
        if(!completionSource.isChapterOpen(1)&&!completionSource.isChapterCompleted(1))
            throw new IllegalStateException("正式 C1 必须已在批准迁移中冻结并开启（C1-C4 既有前置），已 fail-closed");
        return manifest;
    }
    private boolean productionSharedRuntimeHealthy(){
        return productionActive()&&productionTransition!=null&&spawnBalance!=null&&difficulty!=null&&regions!=null;
    }
    private void resetSeasonActivation(){
        closeProductionSeasonRuntime();
        productionTransition=null;
        if(productionDefense!=null){try{productionDefense.close();}catch(RuntimeException ignored){}productionDefense=null;}
        closeLaterNative();
        if(nativeTypedRewards!=null){try{nativeTypedRewards.close();}catch(Exception ignored){}nativeTypedRewards=null;}
        if(seasonC8Support!=null){try{seasonC8Support.close();}catch(RuntimeException ignored){}seasonC8Support=null;}
        if(seasonC7Support!=null){try{seasonC7Support.close();}catch(RuntimeException ignored){}seasonC7Support=null;}
        if(seasonC6Support!=null){try{seasonC6Support.close();}catch(RuntimeException ignored){}seasonC6Support=null;}
        if(seasonC5Support!=null){try{seasonC5Support.close();}catch(RuntimeException ignored){}seasonC5Support=null;}
        if(seasonC4Support!=null){try{seasonC4Support.close();}catch(RuntimeException ignored){}seasonC4Support=null;}
        if(productionC4Bridge!=null){try{productionC4Bridge.close();}catch(RuntimeException ignored){}productionC4Bridge=null;}
        if(nativeEra1C1!=null){try{org.bukkit.event.HandlerList.unregisterAll(nativeEra1C1);}catch(RuntimeException ignored){}nativeEra1C1=null;}
        productionSharedRuntime=null;productionC8Blocked=false;productionC8RetryAtMs=0L;
        if(nativeSeasonRewards!=null)nativeSeasonRewards=null;
        if(seasonActivation!=null){try{seasonActivation.close();}catch(Exception ignored){}seasonActivation=null;}
        if(seasonFacade!=null){try{seasonFacade.close();}catch(Exception ignored){}seasonFacade=null;}
        if(regions!=null){try{regions.close();}catch(Exception ignored){}regions=null;}
        if(spawnBalance!=null){try{org.bukkit.event.HandlerList.unregisterAll(spawnBalance);}catch(RuntimeException ignored){}spawnBalance=null;}
        completionSource=null;seasonGateDecision=null;
    }
    private void startProductionLaterRuntime(io.wasteland.progression.season.SeasonLedger sl){
        if(!getConfig().getBoolean("season-production-later-native",false)||!getConfig().getBoolean("season-production-later-combat-native",false))return;
        try{
            laterCombatSupport=new LaterCombatRuntimeSupport(this,seasonActivation,sl,worldName,productionSharedRuntime);
            seasonLaterSupport=new LaterSeasonRuntimeSupport(this,seasonActivation,sl,worldName,productionSharedRuntime,laterCombatSupport);
            nativeEra1C1.bindLaterRuntimeSupport(seasonLaterSupport);
        }catch(RuntimeException|LinkageError ex){closeLaterNative();throw new IllegalStateException("production later runtime configuration unavailable",ex);}
    }
    private void startQaLaterRuntime(boolean qaSeasonFlag,boolean qaMutationsFlag){
        if(nativeEra1C1==null||seasonC4Support==null||seasonC8Support==null||seasonActivation==null||!seasonActivation.isQa())return;
        var root=getServer().getWorldContainer().toPath();int port=getServer().getPort();String ip=getServer().getIp();
        boolean combat=io.wasteland.progression.season.SeasonPluginGate.isQaLaterCombatNativeAuthorized(root,port,ip,qaSeasonFlag,qaMutationsFlag,getConfig().getBoolean("qa-era3-later-combat-native",false));
        boolean later=io.wasteland.progression.season.SeasonPluginGate.isQaLaterSeasonNativeAuthorized(root,port,ip,qaSeasonFlag,qaMutationsFlag,getConfig().getBoolean("qa-era3-later-native",false));
        if(!combat||!later)return;
        try{
            var sl=seasonFacade.seasonLedger().orElseThrow();
            laterCombatSupport=new LaterCombatRuntimeSupport(this,sl,worldName,seasonC4Support,true,seasonActivation.actorPolicy());
            seasonLaterSupport=new LaterSeasonRuntimeSupport(this,seasonActivation,sl,worldName,seasonC4Support,laterCombatSupport,true);
            nativeEra1C1.bindLaterRuntimeSupport(seasonLaterSupport);
        }catch(RuntimeException|LinkageError ex){closeLaterNative();getLogger().warning("Later isolated native support blocked: "+ex.getMessage());}
    }
    private void closeLaterNative(){
        if(seasonLaterSupport!=null){try{seasonLaterSupport.close();}catch(RuntimeException ignored){}seasonLaterSupport=null;}
        if(laterCombatSupport!=null){try{laterCombatSupport.close();}catch(RuntimeException ignored){}laterCombatSupport=null;}
    }
    private void closeProductionSeasonRuntime(){
        if(expansion!=null)try{expansion.closeSupplyInvestigation();}catch(RuntimeException ex){getLogger().warning("Supply investigation close failed");}
        closeP4Supplement();
        p3PublicStatus=null;supplies=null;
        if(combatLoot!=null){combatLoot.close();combatLoot=null;}
        if(roamingEncounter!=null){roamingEncounter.close();roamingEncounter=null;}
        closeLaterNative();
        if(productionTickTask!=null){try{productionTickTask.cancel();}catch(RuntimeException ignored){}productionTickTask=null;}
        if(productionDefense!=null){try{productionDefense.close();}catch(RuntimeException ignored){}productionDefense=null;}
        productionDefenseBlocked=false;productionRuntimeFault=false;
    }
    // P4 is isolated from world chapter state; fail closed without disabling the established campaign.
    private boolean p4QaAuthorized(){
        return qaDashboardAuthorized&&seasonActivation!=null&&seasonActivation.isQa()&&seasonActivation.isOpen()
                &&!productionRuntimeFault&&getConfig().getBoolean("qa-p4-supplement-enabled",false)
                &&getServer().getPort()==25579&&"127.0.0.1".equals(getServer().getIp())&&getServer().hasWhitelist()
                &&getServer().getOperators().isEmpty()
                &&java.nio.file.Files.isRegularFile(getServer().getWorldContainer().toPath().resolve("QA_P4_SUPPLEMENT_ONLY.txt"))
                &&java.nio.file.Files.isRegularFile(getServer().getWorldContainer().toPath().resolve(".P3-QA-ONLY"));
    }
    boolean p4SupplementRuntimeActive(){
        return (productionActive()||p4QaAuthorized())&&getConfig().getBoolean("p4-supplement.enabled",true)&&P4LandClaimProtectionBridge.isInstalled();
    }
    boolean p4SupplementPlayerAllowed(Player p){
        return p!=null&&p4SupplementRuntimeActive()&&(!seasonActivation.isQa()||seasonActivation.actorPolicy().allowsPlayerAction(p.getUniqueId(),p.isOp()));
    }
    java.util.Optional<TaskPlaces.Place> nextC8Checkpoint(Player p){
        return seasonC8Support==null||inResourceWorld(p)?java.util.Optional.empty():seasonC8Support.nextRouteCheckpoint(p);
    }
    boolean publicIndustryProofAllowed(org.bukkit.Location loc,UUID id){
        return nativeEra1C1!=null&&productionActive()&&nativeEra1C1.publicIndustryProofAllowed(loc,id);
    }
    P4IndustryMilestones industryMilestones(){
        return p4SupplementRuntimeActive()&&p4Industry!=null&&p4Industry.enabled()?p4Industry:null;
    }
    private void startP4Supplement(Path dataDir){
        if(!productionActive()&&!p4QaAuthorized())return;
        // Slimefun initializes its native protection manager after plugin enable.
        // Schedule exactly one bounded post-start activation, not a recurring poll.
        p4StartupTask=getServer().getScheduler().runTaskLater(this,()->{
            p4StartupTask=null;
            if(productionActive()||p4QaAuthorized())activateP4Supplement(dataDir);
        },60L);
    }
    private void activateP4Supplement(Path dataDir){
        if(!productionActive()&&!p4QaAuthorized())return;
        boolean bridge=getConfig().getBoolean("p4-supplement.landclaim-bridge",true)&&P4LandClaimProtectionBridge.install(this);
        getLogger().info("[P4] LandClaim block permission bridge="+bridge);
        if(!bridge){getLogger().warning("[P4] supplement inactive: native claim bridge unavailable");return;}
        if(!p4SupplementRuntimeActive())return;
        if(P4SupplementData.data()==null){getLogger().warning("[P4] invalid supplement data; features inactive");return;}
        try{p4Industry=P4IndustryMilestones.start(this,worldName,getConfig().getBoolean("p4-supplement.industry",true),dataDir);}
        catch(Exception|LinkageError ex){getLogger().log(Level.WARNING,"[P4] industry inactive",ex);}
        try{p4Combat=new P4CombatEnhancements(this,getConfig().getBoolean("p4-supplement.vampire-blade",true),getConfig().getBoolean("p4-supplement.slime-steel",true));}
        catch(RuntimeException|LinkageError ex){getLogger().log(Level.WARNING,"[P4] equipment inactive",ex);}
        getLogger().info("[P4] supplement runtime industry="+(p4Industry!=null)+" combat="+(p4Combat!=null));
    }
    private void closeP4Supplement(){
        if(p4StartupTask!=null){p4StartupTask.cancel();p4StartupTask=null;}
        if(p4Industry!=null){try{p4Industry.close();}catch(RuntimeException ex){getLogger().warning("[P4] industry close failed");}p4Industry=null;}
        if(p4Combat!=null){try{p4Combat.close();}catch(RuntimeException ex){getLogger().warning("[P4] combat close failed");}p4Combat=null;}
    }
    public boolean isProductionCouponBridgeAllowed(){return productionActive()&&getConfig().getBoolean("season-production-tpa-coupon-enabled",false)&&nativeTypedRewards!=null&&nativeTypedRewards.isTypedRewardsActive();}
    private boolean productionActive(){
        return seasonActivation!=null&&seasonActivation.isOpen()&&seasonActivation.isProduction()&&!productionRuntimeFault
                &&seasonFacade!=null&&seasonFacade.seasonLedger().isPresent();
    }
    private boolean productionExpansionAllowed(){
        if(!productionActive())return false;
        var sl=seasonFacade.seasonLedger().orElse(null);
        return sl!=null&&!sl.isPaused()&&sl.pendingDonationTx().isEmpty()&&sl.pendingHybridMedicalTx().isEmpty()
                &&sl.eraTransitionState()==io.wasteland.progression.season.SeasonModels.EraTransitionState.NONE;
    }
    private boolean productionSafeExpansionEvent(){
        if(!productionActive()||difficulty==null)return false;
        if(!difficulty.noBloodMoon()||getServer().getTPS()[0]<18.5)return false;
        long[] timings=getServer().getTickTimes().clone();
        if(timings.length>0){Arrays.sort(timings);if(timings[Math.max(0,(int)Math.ceil(timings.length*.95)-1)]>40000000L)return false;}
        return true;
    }
    private boolean productionSupplyInvestigationSafe(){
        return productionExpansionAllowed()&&productionDefenseEnvironmentSafe()
                &&(productionDefense==null||!productionDefense.running())
                &&(defense==null||!defense.running());
    }
    private boolean productionSafeDawn(){
        World w=getServer().getWorld(worldName);
        return w!=null&&w.getTime()<1000&&productionSafeExpansionEvent();
    }
    private boolean productionDefenseReady(){return productionDefense!=null&&productionDefense.enabled()&&productionDefense.running();}
    private boolean productionRegionSiteReady(){
        String site=getConfig().getString("season-production-c4-defense-site","");
        if(site==null||site.isBlank()||regions==null||!regions.isBusinessAvailable())return false;
        var r=regions.getRegion(site).orElse(null);
        return r!=null&&site.equals(r.id())&&worldName.equals(r.world())&&r.publicVisible()&&r.verifiedReady()&&!r.isPaused()
                &&"NONE".equals(r.transitionState())&&regions.isProtectedCoreChunk(worldName,r.centerX()>>4,r.centerZ()>>4);
    }
    private boolean productionC4ObjectiveOpen(){
        if(!productionActive()||productionDefense==null)return false;
        var sl=seasonFacade.seasonLedger().orElse(null);
        return sl!=null&&sl.isChapterOpen(4)&&sl.isGoalOpen(4,io.wasteland.progression.season.SeasonLedger.C4_SHARED_DEFENSE_GOAL_ID)
                &&sl.eraTransitionState()==io.wasteland.progression.season.SeasonModels.EraTransitionState.NONE&&productionRegionSiteReady();
    }
    private boolean productionDefenseEnvironmentSafe(){
        if(!productionActive()||difficulty==null)return false;
        try{if(supplies!=null&&supplies.hasActiveDrop())return false;}catch(RuntimeException|LinkageError ex){return false;}
        var sl=seasonFacade.seasonLedger().orElse(null);
        if(sl==null||sl.isPaused()||sl.pendingDonationTx().isPresent()||sl.pendingHybridMedicalTx().isPresent())return false;
        if(!difficulty.noBloodMoon()||getServer().getTPS()[0]<18.5)return false;
        long[] a=getServer().getTickTimes().clone();
        if(a.length>0){Arrays.sort(a);if(a[Math.max(0,(int)Math.ceil(a.length*.95)-1)]>40_000_000L)return false;}
        return true;
    }
    private void initializeProductionDefenseIfReady(){
        if(productionRuntimeFault||productionDefense!=null||productionDefenseBlocked||spawnBalance==null||regions==null||difficulty==null||productionTransition==null||nativeEra1C1==null)return;
        var sl=seasonFacade==null?null:seasonFacade.seasonLedger().orElse(null);if(sl==null)return;
        String site=getConfig().getString("season-production-c4-defense-site","");
        if(site==null||site.isBlank())return;
        if(!sl.isChapterOpen(4)||!sl.isGoalOpen(4,io.wasteland.progression.season.SeasonLedger.C4_SHARED_DEFENSE_GOAL_ID))return;
        try{
            if(!nativeEra1C1.isC4EngineReady())
                throw new IllegalStateException("C4 正式引擎未就绪（冻结内容/站点/厂区/terminal NPC 配置缺失或核验失败）");
            var c4Engine=nativeEra1C1.productionC4Engine().orElseThrow(()->new IllegalStateException("C4 正式引擎不可用"));
            String frozenDefenseSite=c4Engine.expectedDefenseSiteId();
            String frozenDefenseWorld=c4Engine.expectedDefenseSiteWorld();
            if(!site.equals(frozenDefenseSite)||!worldName.equals(frozenDefenseWorld)){
                productionDefenseBlocked=true;
                getLogger().warning("[P3-Season] production C4 defense blocked: configured site="+site
                        +" world="+worldName+" differs from frozen "+frozenDefenseSite+"/"+frozenDefenseWorld+" (fail-closed)");
                return;
            }
            Era1C4Engine.DefenseReceiptAuthority auth=new Era1C4Engine.DefenseReceiptAuthority(){
                public boolean verifySiteBinding(io.wasteland.progression.season.SeasonDefenseReceipt receipt,String expectedFrozenSiteId,String expectedWorld){
                    return receipt!=null&&site.equals(expectedFrozenSiteId)&&worldName.equals(expectedWorld)
                            &&site.equals(receipt.siteId())&&worldName.equals(receipt.world())
                            &&productionDefense!=null&&productionDefense.isAuthenticInFlightReceipt(receipt);
                }
                public boolean verifyDefenseLease(io.wasteland.progression.season.SeasonDefenseReceipt receipt){
                    return receipt!=null&&site.equals(receipt.siteId())&&worldName.equals(receipt.world())
                            &&productionDefense!=null&&productionDefense.isAuthenticInFlightReceipt(receipt);
                }
                public boolean verifyZeroCoreDamage(io.wasteland.progression.season.SeasonDefenseReceipt receipt){
                    return receipt!=null&&!receipt.coreBreached()&&verifyDefenseLease(receipt);
                }
            };
            nativeEra1C1.bindC4DefenseAuthority(auth);
            io.wasteland.progression.season.SeasonDefenseReceiptPort port=r->{
                if(productionDefense==null||!productionDefense.isAuthenticInFlightReceipt(r))return io.wasteland.progression.season.SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
                if(r==null||!site.equals(r.siteId())||!worldName.equals(r.world()))return io.wasteland.progression.season.SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
                var outcome=nativeEra1C1.handleNativeC4DefenseReceipt(r,auth);
                return outcome!=null&&outcome.main()!=null&&outcome.main().credited()
                        ?io.wasteland.progression.season.SeasonDefenseReceiptPort.Acknowledgement.ACKNOWLEDGED
                        :io.wasteland.progression.season.SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
            };
            SeasonDefenseRuntime built=SeasonDefenseRuntime.tryStartProduction(this,xa,spawnBalance,regions,port,worldName,
                    io.wasteland.progression.season.SeasonLedger.C4_SHARED_DEFENSE_CHAPTER_ID,
                    io.wasteland.progression.season.SeasonLedger.C4_SHARED_DEFENSE_GOAL_ID,site,sl::currentDifficulty,
                    this::productionC4ObjectiveOpen,this::productionDefenseEnvironmentSafe,seasonActivation.actorPolicy());
            if(!built.enabled()){productionDefenseBlocked=true;getLogger().warning("[P3-Season] production C4 defense blocked: "+built.disabledReason());return;}
            productionDefense=built;
            if(completionSource!=null)seasonMenu=createProductionSeasonEntryMenu();
            getLogger().info("[P3-Season] production C4 defense ready site="+site+" (real c4_defense_hold goal open; C4 engine receipt path)");
        }catch(RuntimeException|LinkageError ex){productionDefenseBlocked=true;getLogger().warning("[P3-Season] production C4 defense start failed: "+ex.getClass().getSimpleName()+" "+ex.getMessage());}
    }
    private void advanceProductionMainline(){
        if(!productionActive()||seasonFacade==null||nativeEra1C1==null)return;
        var sl=seasonFacade.seasonLedger().orElse(null);if(sl==null)return;
        if(sl.eraTransitionState()!=io.wasteland.progression.season.SeasonModels.EraTransitionState.NONE)return;
        try{
            if(seasonC5Support!=null&&sl.isChapterCompleted(4)&&!sl.isChapterOpen(5)&&!sl.isChapterCompleted(5)
                    &&sl.currentEra()==1&&sl.currentDifficulty()==1&&sl.frozenRules(5).isEmpty()){
                seasonC5Support.tryOpenC5Chapter();
            }
            if(seasonC6Support!=null&&sl.isChapterCompleted(5)&&!sl.isChapterOpen(6)&&!sl.isChapterCompleted(6)
                    &&sl.currentEra()==1&&sl.currentDifficulty()==1&&sl.frozenRules(6).isEmpty()){
                seasonC6Support.tryOpenC6Chapter();
            }
            if(seasonC7Support!=null&&sl.isChapterCompleted(6)&&!sl.isChapterOpen(7)&&!sl.isChapterCompleted(7)
                    &&sl.currentEra()==1&&sl.currentDifficulty()==1&&sl.frozenRules(7).isEmpty()){
                seasonC7Support.tryOpenC7Chapter();
            }
            if(sl.isChapterCompleted(7)&&seasonC8Support==null){
                if(productionC8Blocked&&System.currentTimeMillis()>=productionC8RetryAtMs)productionC8Blocked=false;
                if(!productionC8Blocked)prepareProductionC8Support();
            }
            if(seasonC8Support!=null&&sl.isChapterCompleted(7)&&!sl.isChapterOpen(8)&&!sl.isChapterCompleted(8)
                    &&sl.currentEra()==1&&sl.currentDifficulty()==1&&sl.frozenRules(8).isEmpty()){
                seasonC8Support.tryOpenC8Chapter();
            }
        }catch(RuntimeException|LinkageError ex){
            getLogger().warning("[P3-Season] production mainline chapter auto-open isolated: "+ex.getClass().getSimpleName()+" "+ex.getMessage());
        }
    }
    private boolean prepareProductionC8Support(){
        if(seasonC8Support!=null)return true;
        if(productionC8Blocked||seasonActivation==null||!seasonActivation.isProduction()||productionSharedRuntime==null||nativeEra1C1==null||seasonFacade==null)return false;
        var sl=seasonFacade.seasonLedger().orElse(null);if(sl==null)return false;
        try{
            if(!sl.isChapterCompleted(7)||!sl.hasFrozenContentBinding(7))return false;
            if(productionDefense!=null){productionDefense.close();productionDefense=null;}
            productionSharedRuntime.markC4DefenseClosedForC8(true);
            SeasonC8RuntimeSupport built=new SeasonC8RuntimeSupport(this,nativeEra1C1,sl,worldName,
                    productionSharedRuntime,true,seasonActivation.actorPolicy(),true);
            nativeEra1C1.bindC8RuntimeSupport(built);
            seasonC8Support=built;
            getLogger().info("[P3-Season] production C8 shared runtime bound (C4 defense closed; exact shared services reused).");
            return true;
        }catch(RuntimeException|LinkageError ex){
            productionC8Blocked=true;
            productionC8RetryAtMs=System.currentTimeMillis()+5000L;
            getLogger().warning("[P3-Season] production C8 runtime blocked (fail-closed; retry in 5s for delayed terminal NPC): "+ex.getClass().getSimpleName()+" "+ex.getMessage());
            return false;
        }
    }
    boolean tryOpenC8AfterC7(){
        if(seasonActivation==null||!seasonActivation.isProduction())return false;
        if(completionSource==null||!completionSource.isChapterCompleted(7))return false;
        if(completionSource.isChapterOpen(8))return true;
        if(seasonC8Support==null&&!prepareProductionC8Support())return false;
        if(seasonC8Support==null)return false;
        for(String line:seasonC8Support.handleConsoleOpenCommand())getLogger().info(line);
        return completionSource.isChapterOpen(8);
    }
    private void refreshProductionChapterPressure(){
        if(spawnBalance==null||difficulty==null||productionRuntimeFault||spawnBalance.chapterGateFault())return;
        if(!getConfig().getBoolean("chapter-pressure-enabled",false)){if(spawnBalance.chapterStage()!=null)spawnBalance.clearChapterStage();return;}
        try{
            var sl=seasonFacade==null?null:seasonFacade.seasonLedger().orElse(null);if(sl==null)return;
            int era=sl.currentEra();
            if(era<0||era>3||sl.currentDifficulty()!=era||spawnBalance.era()!=era)return;
            var candidate=ChapterPressure.desiredOpen(era,sl::isChapterCompleted,sl::isChapterOpen);
            if(candidate.isEmpty())return;
            var desired=candidate.get();
            if(desired.equals(spawnBalance.chapterStage()))return;
            var w=getServer().getWorld(worldName);
            boolean activeDefense=productionDefense!=null&&productionDefense.running();
            boolean healthy=productionSafeExpansionEvent()&&spawnBalance.runtimeMatches(era);
            boolean pending=sl.pendingDonationTx().isPresent()||sl.pendingHybridMedicalTx().isPresent();
            if(!ChapterPressure.safeToApply(productionActive(),sl.isPaused(),sl.eraTransitionState()==io.wasteland.progression.season.SeasonModels.EraTransitionState.NONE,
                    pending,!difficulty.noBloodMoon(),spawnBalance.activeLease().isPresent(),activeDefense,healthy,
                    w!=null&&w.getTime()<1000,getServer().getOnlinePlayers().isEmpty()))return;
            spawnBalance.setChapterStage(desired);
            getLogger().info("[P3-Season] production chapter pressure applied era="+(desired.era()+1)+" step="+(desired.step()+1));
        }catch(RuntimeException|LinkageError ex){getLogger().warning("[P3-Season] production chapter pressure isolated: "+ex.getClass().getSimpleName());if(spawnBalance!=null)spawnBalance.clearChapterStage();}
    }
    private void productionSupplyTick(io.wasteland.progression.season.SeasonLedger sl){
        try{
            if(supplies==null||supplyFault||!productionExpansionAllowed()||!productionSafeExpansionEvent())return;
            if(productionDefense!=null&&productionDefense.running()||spawnBalance!=null&&spawnBalance.activeLease().isPresent())return;
            if(supplies.run(sl.currentDifficulty(),getServer().getWorld(worldName),!difficulty.noBloodMoon(),1))
                getLogger().info("[P3-Supply] campaign supply opportunity fired; era="+(sl.currentEra()+1));
        }catch(Exception|LinkageError e){supplyFault=true;getLogger().warning("[P3-Supply] paused; season unaffected: "+e.getClass().getSimpleName());}
    }
    String dashboardSupplyStatus(){
        if(supplies==null||supplyFault||seasonFacade==null)return "自动投放状态暂不可读取";
        try{
            var sl=seasonFacade.seasonLedger().orElse(null);
            if(sl==null)return "自动投放状态暂不可读取";
            long seconds=supplies.secondsUntil(sl.currentDifficulty());
            return seconds>0?"下次投放机会约 "+((seconds+59)/60)+" 分钟后":"等待满足投放条件";
        }catch(RuntimeException|LinkageError ex){return "自动投放状态暂不可读取";}
    }
    private void productionTick(){
        if(!productionActive()||seasonFacade==null)return;
        var sl=seasonFacade.seasonLedger().orElse(null);if(sl==null)return;
        try{
            if(++productionTicks%20==0&&spawnBalance!=null)spawnBalance.prune();
            advanceProductionMainline();
            if(nativeTypedRewards!=null)nativeTypedRewards.tickEraRankRewards();
            if(roamingEncounter!=null)roamingEncounter.tick();
            if(p3PublicStatus!=null)p3PublicStatus.tick();
            if(actionDashboard!=null&&productionTicks%5==0)actionDashboard.refreshPinnedWorld();
            if(productionTicks%60==0)productionSupplyTick(sl);
            if(seasonC8Support!=null&&!productionC8Blocked&&productionTicks%5==0)seasonC8Support.refreshRuntimeFlags();
            refreshProductionChapterPressure();
            if(regions!=null)runRegionIsolated("tick",()->{regions.tick();return true;},false);
            if(regions!=null&&++productionRegionTicks%5==0)runRegionIsolated("samplePlayers",()->{regions.samplePlayers(shipLookup);return true;},false);
            initializeProductionDefenseIfReady();
            if(productionTransition!=null&&sl.eraTransitionState()==io.wasteland.progression.season.SeasonModels.EraTransitionState.REQUESTED
                    &&productionSafeDawn()&&spawnBalance!=null&&spawnBalance.activeLease().isEmpty()
                    &&(productionDefense==null||!productionDefense.running())){
                var r=productionTransition.executeApplyAndConfirm(sl.currentEra());
                getLogger().info("[P3-Season] production era apply "+r.code()+" era="+r.currentEra());
                if(r.code()!=io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionOutcomeCode.APPLIED_AND_CONFIRMED)productionRuntimeFault=true;
            }
        }catch(RuntimeException|LinkageError ex){
            productionRuntimeFault=true;getLogger().warning("[P3-Season] production runtime fault isolated: "+ex.getClass().getSimpleName());
            if(productionDefense!=null)productionDefense.close();
        }
    }
    private boolean productionMenuPlayerEligible(UUID id){
        if(seasonActivation==null||!seasonActivation.isOpen()||id==null)return false;
        Player online=getServer().getPlayer(id);
        return online!=null&&online.isOnline()&&!online.isDead()&&online.getGameMode()==GameMode.SURVIVAL
                &&online.getWorld()!=null&&worldName.equals(online.getWorld().getName())
                &&seasonActivation.actorPolicy().allowsPlayerAction(id,online.isOp());
    }
    private SeasonEntryMenu createProductionSeasonEntryMenu(){
        java.util.function.Predicate<UUID> allowed=this::productionMenuPlayerEligible;
        return new SeasonEntryMenu(completionSource,nativeSeasonRewards!=null,nativeTypedRewards!=null,
                productionDefenseReady()||nativeEra1C1!=null,nativeEra1C1!=null,true,allowed,true,nativeEra1C1!=null)
                .actionProviders(this::sendProductionNextView,this::productionPendingActionRewards,landReady()?this::showOwnLand:null,this::showPersonalGuide)
                .productionViews(p->{if(expansion!=null)expansion.command(p,new String[]{"activities","status"});else daily(p);},this::showProductionRewards,nativeTypedRewards!=null&&nativeTypedRewards.isTravelCouponsAvailable()?this::showProductionTravel:null).regionView(regions==null?null:p->p.performCommand("wq regions")).dashboardProvider(actionDashboard==null?null:(p,page)->actionDashboard.open(p,page,0)).detailProviders(this::showPersonalContribution,this::showCurrentChapterRewards,this::showCollection).trackingProvider(actionDashboard==null?null:actionDashboard::track);
    }
    P3PublicStatusWriter chapterDashboardData(){return p3PublicStatus;}
    boolean dashboardAvailable(){return actionDashboard!=null&&(productionActive()||qaDashboardAuthorized&&seasonActivation!=null&&seasonActivation.isQa()&&seasonActivation.isOpen());}
    boolean dashboardPlayerAllowed(Player p){return dashboardAvailable()&&p!=null&&(!qaDashboardAuthorized||
        seasonActivation.actorPolicy().allowsPlayerAction(p.getUniqueId(),p.isOp()));}
    ActionDashboard.Snapshot dashboardSnapshot(Player p){
        NativeQuestViews.View view=personalQuestView(p);
        var current=p3PublicStatus==null?new ActionDashboard.WorldSummary("当前进度","查看世界总览",false):p3PublicStatus.currentSummary();
        List<Expansion.ActivityView> events=List.of();
        try{if(expansion!=null)events=expansion.visibleActivities(p.getUniqueId());}catch(RuntimeException|LinkageError ignored){}
        return new ActionDashboard.Snapshot(view,events,current,dashboardRewards(p).stream().mapToInt(HandbookRewardView.Row::available).sum(),
            productionMenuPlayerEligible(p.getUniqueId()),landReady(),regions!=null,
            nativeTypedRewards!=null&&nativeTypedRewards.isTravelCouponsAvailable());
    }
    Optional<WorkshopDefensePolicy.View> dashboardBoss(Player p){if(expansion==null)return Optional.empty();try{return Optional.of(expansion.bossView(p)).filter(WorkshopDefensePolicy.View::visible);}catch(RuntimeException|LinkageError ex){return Optional.empty();}}
    Optional<WorkshopDefensePolicy.View> dashboardWorkshopDefense(Player p){
        if(expansion==null)return Optional.empty();
        try{return Optional.of(expansion.workshopView(p)).filter(WorkshopDefensePolicy.View::visible);}
        catch(RuntimeException|LinkageError ex){return Optional.empty();}
    }
    Expansion.DispatchView dashboardIncidentDispatch(Player p){
        if(expansion==null||inResourceWorld(p))return null;
        try{return expansion.incidentDispatch(p,System.currentTimeMillis());}catch(RuntimeException|LinkageError ex){return null;}
    }
    void dashboardStartIncident(Player p){
        if(expansion!=null&&dashboardPlayerAllowed(p)&&p.hasPermission(MenuPolicy.PERM_MENU)&&!inResourceWorld(p))expansion.startIncident(p);
    }
    Optional<Expansion.ActivityView> dashboardActivity(Player p,String id){
        if(expansion==null||!MenuPolicy.isValidToken(id))return Optional.empty();
        try{return expansion.visibleActivities(p.getUniqueId()).stream().filter(a->a.key().equals(id)).findFirst();}
        catch(RuntimeException|LinkageError e){return Optional.empty();}
    }
    Optional<org.bukkit.Location> dashboardQuestNavigation(Player p,String questId){
        if(quests==null||!quests.isEnabled()||!p.hasPermission("quests.quest")||regions==null)return Optional.empty();
        var quester=quests.getQuester(p.getUniqueId());if(quester==null)return Optional.empty();
        for(var q:quester.getCurrentQuests().keySet())if(q!=null&&questId.equals(q.getId())){
            var stage=quester.getCurrentStage(q);
            if(stage!=null&&stage.getLocationsToReach()!=null)for(Object raw:stage.getLocationsToReach()){
                if(!(raw instanceof org.bukkit.Location target)||!p.getWorld().equals(target.getWorld()))continue;
                var known=regions.getRegionAt(target).orElse(null);
                if(known!=null&&known.publicVisible()&&known.state()!=io.wasteland.progression.api.RegionState.UNDISCOVERED)return Optional.of(target.clone());
            }
        }return Optional.empty();
    }
    void dashboardQuestObjectives(Player p,String questId){
        if(quests==null||!quests.isEnabled()||!p.hasPermission("quests.quest"))return;
        var quester=quests.getQuester(p.getUniqueId());if(quester==null)return;
        for(var q:quester.getCurrentQuests().keySet())if(q!=null&&questId.equals(q.getId())){
            quester.showCurrentObjectives(q,quester,false);
            var stage=quester.getCurrentStage(q);
            if(stage!=null&&regions!=null&&stage.getLocationsToReach()!=null)for(Object raw:stage.getLocationsToReach()){
                if(!(raw instanceof org.bukkit.Location target)||target.getWorld()==null)continue;
                var known=regions.getRegionAt(target).orElse(null);
                if(known==null||!known.publicVisible()||known.state()==io.wasteland.progression.api.RegionState.UNDISCOVERED)continue;
                String distance=p.getWorld().equals(target.getWorld())?" · 约"+Math.round(Math.hypot(target.getX()-p.getLocation().getX(),target.getZ()-p.getLocation().getZ()))+"格":"";
                p.sendMessage("§7当前公开目标："+known.title()+"（"+target.getBlockX()+","+target.getBlockY()+","+target.getBlockZ()+"）"+distance);
            }
            return;
        }
    }
    private void showPersonalContribution(Player p){
        if(qaDashboardAuthorized&&!dashboardPlayerAllowed(p))return;
        try{if(p3PublicStatus!=null)p3PublicStatus.showPersonalContribution(p);else p.sendMessage("§e贡献视图暂不可用。");}
        catch(RuntimeException|LinkageError ex){p.sendMessage("§e无法读取贡献视图，正式进度不受影响。");}
    }
    private void showCurrentChapterRewards(Player p){
        if(qaDashboardAuthorized&&!dashboardPlayerAllowed(p))return;
        try{if(p3PublicStatus!=null)p3PublicStatus.showChapterRewards(p);else p.sendMessage("§e本章奖励暂不可用。");}
        catch(RuntimeException|LinkageError ex){p.sendMessage("§e无法读取本章奖励，正式领奖不受影响。");}
    }
    private void showCollection(Player p){
        if(qaDashboardAuthorized&&!dashboardPlayerAllowed(p))return;
        p.sendMessage("§6【我的收藏与权益】");
        p.sendMessage(nav("本人奖励回执","/menu rewards"));p.sendMessage(nav("时代荣誉与纪念历史","/wq history"));p.sendMessage(nav("称号与外观","/wq titles"));
        if(p.hasPermission("noblesteeds.storage")&&Bukkit.getPluginManager().isPluginEnabled("NobleSteeds"))p.sendMessage(nav("坐骑厩","/ns storage"));
        var pets=getServer().getCommandMap().getCommand("pets");
        if(pets!=null&&(pets.getPermission()==null||pets.getPermission().isBlank()||p.hasPermission(pets.getPermission())))p.sendMessage(nav("宠物","/pets"));
        if(nativeTypedRewards!=null&&nativeTypedRewards.isMountRecoveryAvailable())p.sendMessage(nav("坐骑疗养与权益","/menu travel"));
    }
    private void showProductionRewards(Player p){
        if(!productionMenuPlayerEligible(p.getUniqueId())||nativeSeasonRewards==null)return;
        nativeSeasonRewards.sendPlayerRewardsView(p,nativeTypedRewards!=null,true);
        if(nativeTypedRewards!=null){nativeTypedRewards.reconcileOptionalBountyCoupons(p);nativeTypedRewards.sendChapterTypedRewardsSection(p,true);}
        if(combatLoot!=null)combatLoot.showPersonal(p); if(expansion!=null)expansion.showLoopBoxes(p);
        p.sendMessage(nav("查看完整历史与已领取记录","/wq rewards"));
        p.sendMessage(nav("活动奖励与截止时间","/menu events"));
        p.sendMessage(nav("我的收藏","/menu collection"));
    }
    private void showProductionTravel(Player p){
        if(!productionMenuPlayerEligible(p.getUniqueId())||nativeTypedRewards==null)return;
        nativeTypedRewards.handleCouponsCommand(p,new String[]{"coupons"});
        nativeTypedRewards.handleTravelCommand(p,new String[]{"travel","route"});
        if(getConfig().getBoolean("season-production-mount-rewards",false)&&Bukkit.getPluginManager().isPluginEnabled("NobleSteeds")&&p.hasPermission("noblesteeds.storage")){
            p.sendMessage(Component.text("【坐骑】",NamedTextColor.GOLD).append(Component.text(" [马厩]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/ns storage"))).append(Component.text(" [管理]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/ns manage"))).append(Component.text(" [召回]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/ns call"))));if(nativeTypedRewards.isMountRecoveryAvailable())p.sendMessage(Component.text(" [坐骑疗养]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/wq mount")));
        }
    }
    List<io.wasteland.progression.travel.PublicRouteDirectory.RouteStatus> dashboardRoutes(Player p){return nativeTypedRewards==null?List.of():nativeTypedRewards.handbookRoutes(p.getUniqueId());}
    Map<io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind,Long> dashboardBalances(Player p){return nativeTypedRewards==null?Map.of():nativeTypedRewards.handbookBalances(p.getUniqueId());}
    List<NativeTypedRewardService.HandbookTitle> dashboardTitles(Player p){return nativeTypedRewards==null?List.of():nativeTypedRewards.handbookTitles(p);}
    HandbookSnapshot.RegionMenuSummary dashboardRegions(Player p){return regions==null?HandbookSnapshot.RegionMenuSummary.disabled():regions.buildMenuSummary(p);}
    List<String> dashboardLand(Player p){
        if(!landReady())return List.of("领地服务暂不可用");
        try{var api=org.ayosynk.landClaimPlugin.api.LandClaimAPI.getInstance();if(api==null)return List.of("领地服务暂不可用");
            int quota=api.getClaimLimit(p),used=api.getTotalChunksByOwner(p.getUniqueId());return List.of("已用 "+used+" / "+quota+" 区块","剩余 "+Math.max(0,quota-used)+" 区块","本人领地 "+api.getClaimsByOwner(p.getUniqueId()).size()+" 处");
        }catch(RuntimeException|LinkageError ex){return List.of("暂不可读取领地额度");}
    }
    Optional<String> dashboardP4Chapter(int ch){
        return seasonFacade==null?Optional.empty():seasonFacade.seasonLedger().flatMap(sl->sl.p4ChapterPolicyJson(ch));
    }
    Optional<io.wasteland.progression.season.P4WorldRewardPolicy.Threshold> dashboardP4Threshold(int ch){
        return seasonFacade==null?Optional.empty():seasonFacade.seasonLedger().flatMap(sl->sl.p4Thresholds(ch));
    }
    Component dashboardP4Goods(int chapter,Map<String,Integer> items,Set<String> sf,Map<String,Integer> coupons){
        return nativeTypedRewards==null?Component.text("奖励详情暂不可读"):nativeTypedRewards.p4Items(chapter,items,sf,coupons);
    }
    List<String> dashboardP4Display(int ch){
        var sl=seasonFacade==null?null:seasonFacade.seasonLedger().orElse(null);if(sl==null)return List.of();
        var out=new ArrayList<String>();sl.p4ChapterExtraHonorJson(ch).ifPresent(raw->{var o=com.google.gson.JsonParser.parseString(raw).getAsJsonObject();out.add("称号："+o.get("title").getAsString()+" · 可选粒子");if(o.has("petName"))out.add("宠物："+o.get("petName").getAsString());});
        sl.p4ChapterExtraDecorJson(ch).ifPresent(raw->{var o=com.google.gson.JsonParser.parseString(raw).getAsJsonObject();out.add("纪念陈列："+o.get("name").getAsString());});return List.copyOf(out);
    }
    List<HandbookRewardView.Row> dashboardRewards(Player p){
        if(!productionMenuPlayerEligible(p.getUniqueId())||nativeSeasonRewards==null||!nativeSeasonRewards.isClaimActive())return List.of();
        var sl=seasonFacade==null?null:seasonFacade.seasonLedger().orElse(null);
        return HandbookRewardView.collect(p,rewardCatalog,sl,nativeTypedRewards,expansion,combatLoot,regions);
    }
    List<Component> dashboardQuestProgress(Player p,String id){
        if(quests==null||!quests.isEnabled()||!p.hasPermission("quests.quest"))return List.of();
        var u=quests.getQuester(p.getUniqueId());if(u==null)return List.of();
        for(var q:u.getCurrentQuests().keySet())if(q!=null&&id.equals(q.getId())){
            return u.getCurrentObjectives(q,false,true).stream().map(QuestObjectiveDisplay::render).toList();
        }
        return List.of();
    }
    private int productionPendingActionRewards(UUID id){
        if(seasonActivation==null||!seasonActivation.isOpen()||nativeSeasonRewards==null||!nativeSeasonRewards.isClaimActive()
                ||!productionMenuPlayerEligible(id))return -1;
        int n=rewardCatalog==null?0:(int)rewardCatalog.entriesForPlayer(id).stream()
                .filter(e->e.payable()&&e.effectiveStatus()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE).count();
        if(nativeTypedRewards!=null&&nativeTypedRewards.isTypedRewardsActive()&&seasonFacade!=null){
            var l=seasonFacade.seasonLedger().orElse(null);
            if(l!=null){
                n+=(int)l.p4WorldClaims(id).stream().filter(e->e.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE).count();
                n+=(int)l.allChoiceReceipts().stream().filter(e->!l.isP4FutureChapter(e.chapterId())&&e.player().equals(id)&&e.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE
                        &&e.options().values().stream().anyMatch(o->NativeTypedRewardService.isNativelyDeliverableChoice(
                        io.wasteland.progression.season.TypedChapterRewardModels.classifyRewardMap(o),NativeSeasonRewardService::isValidNativeMaterial))).count();
                n+=(int)l.allMementoReceipts().stream().filter(e->e.player().equals(id)&&e.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE).count();
                n+=(int)l.allBonusReceipts().stream().filter(e->e.player().equals(id)&&e.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE).count();
            }
        }
        return n;
    }
    private void sendProductionNextView(Player p){
        sendProductionNextViewCore(p);
        if(p!=null&&nativeTypedRewards!=null&&nativeTypedRewards.isTravelCouponsAvailable()&&productionMenuPlayerEligible(p.getUniqueId())){
            p.sendMessage(Component.text("【交通权益券】",NamedTextColor.GOLD)
                    .append(Component.text(" [打开 /menu travel]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/menu travel")))
                    .append(Component.text(" 查看余额、已亲访站点状态与坐标券用法；航线直接确认：/wq travel route <站点ID> confirm",NamedTextColor.GRAY)));
        }
    }
    private void sendProductionNextViewCore(Player p){
        if(completionSource==null||p==null)return;
        if(seasonLaterSupport!=null&&seasonLaterSupport.sendNextViewIfCurrent(p))return;
        if(seasonC8Support!=null&&seasonC8Support.sendNextViewIfCurrent(p))return;
        if(completionSource.isChapterOpen(8)||completionSource.isChapterCompleted(8)){
            if(seasonC8Support==null)p.sendMessage("§c第 8 章正式原生接线尚未就绪（配置缺失或等待已登记终端），当前 fail-closed。");
            return;
        }
        if(nativeEra1C1!=null){nativeEra1C1.sendPlayerNextView(p);if(nativeEra1C1.hasProductionTeamGoal())p.sendMessage(Component.text("靠近本章登记的真实设备后，点击 [登记生产订单]").clickEvent(ClickEvent.runCommand("/wq team")));return;}
        for(String line:io.wasteland.progression.season.SeasonPluginGate.formatPublicReadOnlyStatus(completionSource))p.sendMessage(line);
    }
    String resourceWorldStatus(){return resourceWorld==null?"暂不可用":resourceWorld.menuStatus();}
    boolean inResourceWorld(Player p){return resourceWorld!=null&&resourceWorld.isResourcePlayer(p);}
    boolean resourceWorldMenu(Player p){
        if(resourceWorld==null||!resourceWorld.isResourcePlayer(p))return false;
        resourceWorld.status(p);return true;
    }
    private boolean handleProductionCommand(CommandSender s,Command cmd,String[] a){
        if(s instanceof Player p&&inResourceWorld(p)){
            String sub=a==null||a.length==0?"":a[0].toLowerCase(Locale.ROOT);
            if(cmd.getName().equalsIgnoreCase("menu")){
                if(a==null||a.length<=1){
                    ActionDashboard.Page page=switch(sub){case "tasks"->ActionDashboard.Page.TASKS;case "today"->ActionDashboard.Page.DAILY;case "events"->ActionDashboard.Page.EVENTS;case "tech"->ActionDashboard.Page.TECH;case "info"->ActionDashboard.Page.INFO;default->null;};
                    if(page!=null&&actionDashboard!=null){actionDashboard.open(p,page,0);return true;}
                    if(Set.of("world","contribution","chapterrewards").contains(sub)&&p.hasPermission(MenuPolicy.PERM_MENU)){
                        if(sub.equals("contribution"))showPersonalContribution(p);else if(sub.equals("chapterrewards"))showCurrentChapterRewards(p);else{for(String line:p3PublicStatus==null?io.wasteland.progression.season.SeasonPluginGate.formatPublicReadOnlyStatus(completionSource):p3PublicStatus.worldOverview())p.sendMessage(line);showCurrentChapterRewards(p);}
                        return true;
                    }
                }
                if(actionDashboard!=null&&(a==null||a.length==0)){actionDashboard.open(p,ActionDashboard.Page.HOME,0);return true;}
                resourceWorld.status(p);return true;
            }
            if(a==null||a.length==0||!sub.equals("resource")){
                if(a!=null&&a.length==1&&Set.of("status","world","next").contains(sub)){
                    for(String line:p3PublicStatus==null?io.wasteland.progression.season.SeasonPluginGate.formatPublicReadOnlyStatus(completionSource):p3PublicStatus.worldOverview())p.sendMessage(line);return true;
                }
                s.sendMessage("资源世界可查询任务与科技；提交、领奖请返回主世界。/wq resource return");return true;
            }
        }
        if(cmd.getName().equalsIgnoreCase("menu")){
            if(seasonMenu==null)seasonMenu=createProductionSeasonEntryMenu();
            if(s instanceof Player p&&actionDashboard!=null&&a.length==1&&actionDashboard.handleMenuShortcut(p,a[0]))return true;
            return seasonMenu.handle(s,a);
        }
        String op=(a==null||a.length==0)?"status":a[0].toLowerCase(Locale.ROOT);
        switch(op){
            case "resource"->{if(resourceWorld==null){s.sendMessage("资源世界暂不可用。");return true;}return resourceWorld.command(s,a);}
            case "industry"->{
                var industry=industryMilestones();
                if(industry==null){s.sendMessage("§e工业里程碑暂不可用。");return true;}
                if(!(s instanceof Player)&&!console(s)){s.sendMessage("§c仅玩家或服务端控制台可使用。");return true;}
                industry.handleCommand(s,a);
                return true;
            }
            case "status","world"->{for(String line:p3PublicStatus==null?io.wasteland.progression.season.SeasonPluginGate.formatPublicReadOnlyStatus(completionSource):p3PublicStatus.worldOverview())s.sendMessage(line);if(s instanceof Player p)sendProductionNextView(p);return true;}
            case "next"->{if(s instanceof Player p)sendProductionNextView(p);else for(String line:io.wasteland.progression.season.SeasonPluginGate.formatPublicReadOnlyStatus(completionSource))s.sendMessage(line);return true;}
            case "rewards"->{
                if(s instanceof Player p){
                    if(a!=null&&a.length==2&&"balance".equalsIgnoreCase(a[1])&&nativeTypedRewards!=null){nativeTypedRewards.handleCouponsCommand(p,new String[]{"coupons"});return true;}
                    if(a!=null&&a.length>1){s.sendMessage("§c仅允许查看本人待领回执（/wq rewards），禁止跨账号查询。");return true;}
                    if(nativeSeasonRewards!=null){nativeSeasonRewards.sendPlayerRewardsView(p,nativeTypedRewards!=null);if(nativeTypedRewards!=null)nativeTypedRewards.sendChapterTypedRewardsSection(p);}
                    else s.sendMessage("§e奖励记录入口暂未接入。");
                    return true;
                }
                if(console(s)&&rewardCatalog!=null){
                    if(a!=null&&a.length>1){s.sendMessage("[P3-Rewards] 控制台仅支持脱敏汇总只读查看：wq rewards。");return true;}
                    for(String line:rewardCatalog.formatConsoleAggregateView(false))s.sendMessage(line);return true;
                }
                s.sendMessage("§e仅玩家本人或控制台可查看奖励记录。");return true;
            }
            case "claim"->{
                if(!productionActive()){s.sendMessage("§c新赛季运行上下文当前不可用（故障关闭），已拒绝领取，未执行任何写入。");return true;}
                if(nativeSeasonRewards==null){s.sendMessage("§e奖励领取入口暂未接入。");return true;}
                if(a!=null&&a.length>=2&&NativeTypedRewardService.isTypedClaimToken(a[1])&&nativeTypedRewards!=null)nativeTypedRewards.handleTypedClaimCommand(s,a);
                else {nativeSeasonRewards.handlePlayerClaimCommand(s,a);if(s instanceof Player p&&nativeTypedRewards!=null)nativeTypedRewards.reconcileOptionalBountyCoupons(p);}
                return true;
            }
            case "team"->{
                if(a.length>1&&a[1].equalsIgnoreCase("release")){
                    if(s instanceof Player p&&nativeEra1C1!=null&&productionActive()&&nativeEra1C1.releaseProductionTeam(p))
                        s.sendMessage("已释放生产代表。请等待5秒，下一位可在同一工坊登记。");
                    else s.sendMessage("未释放：仅第5/6章当前代表可操作；靠近真实设备、取走原料及产物，等待机器和订单完全空闲后重试。");
                }else if(s instanceof Player p&&nativeEra1C1!=null&&productionActive()&&nativeEra1C1.registerProductionTeam(p))
                    s.sendMessage("已登记为生产订单代表。请亲自完成实际生产；第5/6章可在设备空闲时释放代表。");
                else s.sendMessage("未登记：请靠近当前章节合法设备；第5/6章交接前须清空材料、产物并等待停机，上一位在线时请其先释放代表；若刚释放，请等待5秒。");
                return true;
            }
            case "landstatus"->{if(nativeTypedRewards!=null && nativeTypedRewards.isLandRuntimeAvailable())nativeTypedRewards.landStatus(s,a);else s.sendMessage("领地奖励暂不可用。");return true;}
            case "era-rank"->{if(nativeTypedRewards!=null)nativeTypedRewards.handleEraRankCommand(s,a);return true;}
            case "history","titles","contributions"->{if(s instanceof Player p&&nativeTypedRewards!=null)nativeTypedRewards.handleHonors(p,op,a);return true;}
            case "travel"->{if(nativeTypedRewards!=null)nativeTypedRewards.handleTravelCommand(s,a);return true;}
            case "coupons"->{if(nativeTypedRewards!=null)nativeTypedRewards.handleCouponsCommand(s,a);else s.sendMessage("§e账户权益券入口暂未接入。");return true;}
            case "mount"->{if(nativeTypedRewards!=null)nativeTypedRewards.handleMountCommand(s,a);else s.sendMessage("§e坐骑疗养暂未接入。");return true;}
            case "box"->{if(expansion!=null)return expansion.loopBoxCommand(s,a);s.sendMessage("活动科技箱未开放。");return true;} case "loot"->{if(combatLoot==null){s.sendMessage("个人战利品暂不可用。");return true;}
                if(s instanceof Player p&&a.length==1){combatLoot.claimPersonal(p);return true;}
                if(s instanceof org.bukkit.command.ConsoleCommandSender)combatLoot.reconcilePersonal(s,a);return true;}
            case "later"->{if(seasonLaterSupport!=null)seasonLaterSupport.handleLaterCommand(s,a);else s.sendMessage("后续区域任务暂未开放。");return true;}
            case "later-elite"->{if(laterCombatSupport!=null&&laterCombatSupport.hasOpenEliteGoal())return laterCombatSupport.eliteCommand(s,a);s.sendMessage("当前没有开放的精英任务。");return true;}
            case "donate","deliver"->{
                if(!(s instanceof Player p)){s.sendMessage("§c仅限在线玩家本人提交物资；控制台禁止伪造记分。");return true;}
                if(nativeEra1C1==null){s.sendMessage("§e正式任务接线尚未就绪。");return true;}
                if(seasonLaterSupport!=null&&seasonLaterSupport.hasOpenLaterDeliverGoal()){seasonLaterSupport.handleDonateCommand(p,a);return true;}
                if(seasonC8Support!=null&&seasonC8Support.hasOpenDonateGoal())seasonC8Support.handleDonateCommand(p,a);
                else nativeEra1C1.handleDonateCommand(p,a);
                return true;
            }
            case "verify","report"->{
                if(!(s instanceof Player p)){s.sendMessage("§c仅限在线玩家本人现场核验/登记；控制台禁止执行。");return true;}
                if(nativeEra1C1==null){s.sendMessage("§e正式任务接线尚未就绪。");return true;}
                if(seasonLaterSupport!=null&&seasonLaterSupport.hasOpenLaterVerifyOrVisitGoal()){seasonLaterSupport.handleVerifyOrReportCommand(p,a);return true;}
                if(seasonC8Support!=null&&completionSource!=null&&completionSource.isChapterOpen(8))
                    seasonC8Support.handleVerifyOrReportCommand(p,a);
                else nativeEra1C1.handleVerifyOrReportCommand(p,a);
                return true;
            }
            case "activities"->{if(expansion!=null)expansion.command(s,a);else s.sendMessage("§e活动暂不可用。");return true;}
            case "regions","region"->{
                if(regions==null){s.sendMessage("§e区域复兴系统暂不可用。");return true;}
                return runRegionCommandIsolated(s,()->regions.handleCommand(s,a,()->{},rid->{}),getLogger());
            }
            case "daily"->{if(s instanceof Player p)daily(p);else s.sendMessage("§e仅玩家可查看今日委托。");return true;}
            case "defense"->{
                if(laterCombatSupport!=null&&laterCombatSupport.hasOpenLaterDefenseGoal())return laterCombatSupport.defenseCommand(s,a);
                if(seasonC8Support!=null&&completionSource!=null&&completionSource.isChapterOpen(8))
                    return seasonC8Support.defenseCommand(s,a);
                if(productionDefense!=null)return productionDefense.command(s,a);
                s.sendMessage("§e当前主线站防尚未开放或未接入。");
                return true;
            }
            case "season"->{
                if(console(s)&&a!=null&&a.length>=2){String action=a[1];
                    if("pending".equals(action)){if(nativeSeasonRewards!=null)nativeSeasonRewards.handleConsolePending().forEach(s::sendMessage);if(nativeTypedRewards!=null){nativeTypedRewards.handleConsolePendingTyped().forEach(s::sendMessage);nativeTypedRewards.handleConsolePendingCoupons().forEach(s::sendMessage);}return true;}
                    if(productionActive()&&"reconcile".equals(action)&&nativeSeasonRewards!=null){nativeSeasonRewards.handleConsoleReconcile(a).forEach(s::sendMessage);return true;}
                    if(productionActive()&&nativeTypedRewards!=null){switch(action){case "reconcile-choice"-> {nativeTypedRewards.handleConsoleReconcileChoice(a).forEach(s::sendMessage);return true;}case "reconcile-p4"->{nativeTypedRewards.handleConsoleReconcileP4(a).forEach(s::sendMessage);return true;}case "reconcile-memento"->{nativeTypedRewards.handleConsoleReconcileMemento(a).forEach(s::sendMessage);return true;}case "reconcile-coupon"->{nativeTypedRewards.handleConsoleReconcileCoupon(a).forEach(s::sendMessage);return true;}}}
                }
                var out=io.wasteland.progression.season.SeasonPluginGate.handleConsoleCommand(console(s),getServer().getWorldContainer().toPath(),getServer().getPort(),getDataFolder().toPath(),seasonGateDecision,a);
                for(String line:out.messages())s.sendMessage(line);return true;
            }
            case "credit"->{s.sendMessage("§c禁止通过控制台或伪造指令直接记分，仅接受真实游戏行为事件。");return true;}
            default->{s.sendMessage("§e该指令在当前新赛季模式未开放，未执行任何操作。可用：/wq status、/wq next、/wq donate|deliver、/wq verify|report、/wq defense、/wq rewards、/wq claim、/wq coupons、/wq activities、/wq regions、/menu。");return true;}
        }
    }
    private List<String> completeProductionCommand(CommandSender s,Command c,String[] a){
        if(c.getName().equalsIgnoreCase("menu")){
            if(seasonMenu==null)seasonMenu=createProductionSeasonEntryMenu();
            return seasonMenu.tab(s,a==null?new String[0]:a);
        }
        if(a==null||a.length==0)return List.of();
        String p=a[a.length-1]==null?"":a[a.length-1].toLowerCase(Locale.ROOT);
        if(a.length==1){
            var opts=new ArrayList<>(List.of("status","next","rewards","coupons","claim","activities","regions","region","daily"));
            if(resourceWorld!=null)opts.add("resource");
            if(s instanceof Player && nativeTypedRewards!=null && nativeTypedRewards.isLandRuntimeAvailable())opts.add("landstatus");
            if(s instanceof Player pl&&productionMenuPlayerEligible(pl.getUniqueId())&&nativeTypedRewards!=null){if(nativeTypedRewards.isEraRankRewardsActive())opts.add("era-rank");if(nativeTypedRewards.isHonorsAvailable())opts.addAll(List.of("history","titles","contributions"));if(nativeTypedRewards.isTravelCouponsAvailable())opts.add("travel");if(nativeTypedRewards.isMountRecoveryAvailable())opts.add("mount");}
            if(s instanceof Player pl&&productionMenuPlayerEligible(pl.getUniqueId())){if(expansion!=null&&expansion.isAvailable())opts.add("box");if(combatLoot!=null)opts.add("loot");}
            if(productionDefense!=null||(seasonC8Support!=null&&completionSource!=null&&completionSource.isChapterOpen(8))||(laterCombatSupport!=null&&laterCombatSupport.hasOpenLaterDefenseGoal()))opts.add("defense");
            if(seasonLaterSupport!=null&&seasonLaterSupport.isLaterChapterViewActive())opts.add("later");
            if(laterCombatSupport!=null&&laterCombatSupport.hasOpenEliteGoal())opts.add("later-elite");
            if(console(s))opts.add("season");
            if(industryMilestones()!=null&&(console(s)||s instanceof Player pl&&productionMenuPlayerEligible(pl.getUniqueId())))opts.add("industry");
            if(nativeEra1C1!=null&&s instanceof Player pl&&productionMenuPlayerEligible(pl.getUniqueId())){
                opts.addAll(List.of("donate","deliver","verify","report"));if(nativeEra1C1.hasProductionTeamGoal())opts.add("team");
            }
            return opts.stream().filter(x->x.startsWith(p)).toList();
        }
        String sub=a[0].toLowerCase(Locale.ROOT);
        if(sub.equals("resource")&&a.length==2&&resourceWorld!=null)return List.of("enter","return","return-contact","status","navigate").stream().filter(x->x.startsWith(p)).toList();
        boolean playerTaskEligible=s instanceof Player pl&&productionMenuPlayerEligible(pl.getUniqueId());
        if(sub.equals("team")&&a.length==2&&playerTaskEligible)return List.of("release").stream().filter(x->x.startsWith(p)).toList();
        if(sub.equals("industry")&&industryMilestones()!=null&&(console(s)||playerTaskEligible))return industryMilestones().tabComplete(s,a);
        if(sub.equals("mount")&&nativeTypedRewards!=null&&(playerTaskEligible||console(s)))return nativeTypedRewards.mountComplete(s,a);
        if(sub.equals("activities")&&expansion!=null)try{return expansion.complete(s,a);}catch(RuntimeException ex){return List.of();}
        if((sub.equals("regions")||sub.equals("region"))&&regions!=null)return runRegionIsolated("tabComplete",()->regions.tabComplete(s,a),List.of());
        if(sub.equals("season")&&console(s)&&a.length==2)return List.of("status").stream().filter(x->x.startsWith(p)).toList();
        if(a.length==2&&playerTaskEligible&&nativeEra1C1!=null){
            if(sub.equals("donate")||sub.equals("deliver")){
                if(seasonC8Support!=null&&seasonC8Support.hasOpenDonateGoal())
                    return seasonC8Support.tabCompleteDonateGoals(a[1]);
                return nativeEra1C1.tabCompleteDonateGoals(a[1]);
            }
            if(sub.equals("report")){
                if(seasonC8Support!=null&&completionSource!=null&&completionSource.isChapterOpen(8))
                    return seasonC8Support.tabCompleteVerifyNodes().stream().filter(x->x.startsWith(p)).toList();
                return nativeEra1C1.tabCompleteReportNodes().stream().filter(x->x.startsWith(p)).toList();
            }
            if(sub.equals("verify")){
                if(seasonC8Support!=null&&completionSource!=null&&completionSource.isChapterOpen(8))
                    return seasonC8Support.tabCompleteVerifyNodes().stream().filter(x->x.startsWith(p)).toList();
                return nativeEra1C1.tabCompleteVerifyNodes().stream().filter(x->x.startsWith(p)).toList();
            }
        }
        if(a.length>=2&&sub.equals("defense")&&playerTaskEligible){
            if(seasonC8Support!=null&&completionSource!=null&&completionSource.isChapterOpen(8))
                return seasonC8Support.defenseComplete(s,a);
            if(productionDefense!=null)return productionDefense.complete(s,a);
        }
        if(a.length==2&&sub.equals("claim")&&playerTaskEligible&&rewardCatalog!=null&&s instanceof Player pl){
            return rewardCatalog.entriesForPlayer(pl.getUniqueId()).stream()
                    .filter(e->e.payable()&&e.effectiveStatus()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE)
                    .map(io.wasteland.progression.season.UnifiedRewardCatalog.UnifiedRewardEntry::shortToken)
                    .filter(t->t.toLowerCase(Locale.ROOT).startsWith(p)).toList();
        }
        return List.of();
    }
    private void validateGoals(){
        var ship=getServer().getPluginManager().getPlugin("BlockShips");
        if(ship!=null)try{shipLookup=Class.forName("anon.def9a2a4.blockships.ShipRegistry",false,ship.getClass().getClassLoader()).getMethod("byVehicle",Entity.class);getLogger().info("BlockShips vehicle lookup verified");}catch(ReflectiveOperationException ex){getLogger().warning("BlockShips lookup unavailable; vanilla vessels remain valid");}
        for(var g:plan.goals.values()){
            switch(g.kind()){
                case "donate","place"->{if(!g.arg().equals("_PLANKS")&&Material.matchMaterial(g.arg())==null)throw new IllegalStateException("unknown material "+g.key()+" "+g.arg());}
                case "sf","sfplace"->{if(Arrays.stream(g.arg().split(",")).noneMatch(id->{var sf=SlimefunItem.getById(id);return sf!=null&&!sf.isDisabled();}))throw new IllegalStateException("no enabled Slimefun item for "+g.key()+" "+g.arg());}
                case "medicine"->{if(!Set.of("bandage","antibiotics","z_antidote").contains(g.arg()))throw new IllegalStateException("medicine "+g.arg());}
                case "visit"->{String[] a=g.arg().split(",");if(a.length!=4||Integer.parseInt(a[3])<1)throw new IllegalStateException("visit");for(String i:a)Integer.parseInt(i);}
                case "kill"->{if(!Set.of("managed","frost","defense").contains(g.arg()))throw new IllegalStateException("kill");}
            }
        }
    }
    private SeasonEntryMenu createSeasonEntryMenu(boolean mayMutate){
        return new SeasonEntryMenu(completionSource,nativeSeasonRewards!=null,nativeTypedRewards!=null,seasonC4Support!=null,nativeEra1C1!=null,mayMutate,io.wasteland.progression.season.SeasonPluginGate::isQaMutationWhitelistedPlayer)
                .actionProviders(nativeEra1C1==null?null:this::sendNextView,this::pendingActionRewards,landReady()?this::showOwnLand:null,this::showPersonalGuide)
                .dashboardProvider(qaDashboardAuthorized?(p,page)->actionDashboard.open(p,page,0):null)
                .detailProviders(qaDashboardAuthorized?this::showPersonalContribution:null,qaDashboardAuthorized?this::showCurrentChapterRewards:null,qaDashboardAuthorized?this::showCollection:null)
                .trackingProvider(qaDashboardAuthorized?actionDashboard::track:null);
    }
    /** /wq next/status and the season menu: C8 owns the view while open or completed. */
    private void sendNextView(Player p){
        if(seasonLaterSupport!=null&&seasonLaterSupport.sendNextViewIfCurrent(p))return;
        if(seasonC8Support!=null&&seasonC8Support.sendNextViewIfCurrent(p))return;
        if(completionSource!=null&&completionSource.isChapterOpen(8)){p.sendMessage("§c第 8 章原生接线尚未就绪。");return;}
        if(nativeEra1C1!=null)nativeEra1C1.sendPlayerNextView(p);
    }
    private int pendingActionRewards(UUID id){
        if(nativeSeasonRewards==null||!nativeSeasonRewards.isQaMutationsAuthorized()||!io.wasteland.progression.season.SeasonPluginGate.isQaMutationWhitelistedPlayer(id))return -1;
        int n=rewardCatalog==null?0:(int)rewardCatalog.entriesForPlayer(id).stream().filter(e->e.payable()&&e.effectiveStatus()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE).count();
        if(nativeTypedRewards!=null&&nativeTypedRewards.isQaTypedRewardsAuthorized()&&seasonFacade!=null){var l=seasonFacade.seasonLedger().orElse(null);if(l!=null){
            n+=(int)l.p4WorldClaims(id).stream().filter(e->e.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE).count();
                n+=(int)l.allChoiceReceipts().stream().filter(e->!l.isP4FutureChapter(e.chapterId())&&e.player().equals(id)&&e.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE&&e.options().values().stream().anyMatch(o->NativeTypedRewardService.isNativelyDeliverableChoice(io.wasteland.progression.season.TypedChapterRewardModels.classifyRewardMap(o),NativeSeasonRewardService::isValidNativeMaterial))).count();
            n+=(int)l.allMementoReceipts().stream().filter(e->e.player().equals(id)&&e.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE).count();
            n+=(int)l.allBonusReceipts().stream().filter(e->e.player().equals(id)&&e.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE).count();
        }}return n;
    }
    private boolean landReady(){return getServer().getPluginManager().isPluginEnabled("LandClaimPlugin");}
    private boolean ownsLand(Player p){try{var api=org.ayosynk.landClaimPlugin.api.LandClaimAPI.getInstance();return api!=null&&!api.getClaimsByOwner(p.getUniqueId()).isEmpty();}catch(RuntimeException|LinkageError e){return false;}}
    private static Component nav(String label,String cmd){return Component.text("["+label+"] ",net.kyori.adventure.text.format.NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(cmd));}
    private static Component fill(String label,String cmd){return Component.text("["+label+"] ",net.kyori.adventure.text.format.NamedTextColor.YELLOW).clickEvent(ClickEvent.suggestCommand(cmd));}
    private void showOwnLand(Player p){
        if(!landReady()){p.sendMessage("§e领地服务暂不可用。");return;}try{var api=org.ayosynk.landClaimPlugin.api.LandClaimAPI.getInstance();if(api==null){p.sendMessage("§e领地服务暂不可用。");return;}
        int quota=api.getClaimLimit(p),used=api.getTotalChunksByOwner(p.getUniqueId());int profiles=api.getClaimsByOwner(p.getUniqueId()).size();
        p.sendMessage("§6【我的领地】§f "+used+" / "+quota+" 区块 · 剩余 "+Math.max(0,quota-used)+" · "+profiles+" 领地");
        p.sendMessage(nav("原生领地管理","/claim menu").append(nav("脚下领地信息","/claim info")).append(nav("传送点","/claim warps")));
        p.sendMessage(fill("认领位置","/claim").append(fill("设置营地","/sethome")).append(nav("返回","/menu")));
        p.sendMessage("§7成员权限、删除、更名与传送点由领地原生界面处理。");
        }catch(RuntimeException|LinkageError e){p.sendMessage("§e无法读取领地额度，请打开原生领地菜单。");p.sendMessage(nav("领地菜单","/claim menu"));}
    }
    private void showPersonalGuide(Player p){
        UUID id=p.getUniqueId();p.sendMessage("§6【个人行动引导】§7个人教学与全服时代独立");
        if(dashboardAvailable()){
            var v=personalQuestView(p);var a=NativeQuestViews.suggestedQuest(v);
            if(a!=null){
                boolean daily=NativeDailyCouponService.isDaily(a.quest().getId());
                p.sendMessage(Component.text("1. "+a.quest().getName()+" · "+a.status()+" ").append(nav(daily?"今日委托":"个人任务",daily?"/menu today":"/menu tasks")));
                if(a.state()==NativeQuestViews.State.ACTIVE)dashboardQuestProgress(p,a.quest().getId()).stream().limit(3).forEach(p::sendMessage);
            }
            else p.sendMessage(Component.text("1. 查看个人任务与今日可接委托。 ").append(nav("今日委托","/menu today")));
        }else if(!entryHints().seen(id,FirstEntryHint.Kind.QUEST_COMPLETE))p.sendMessage(Component.text("1. 找联络员或查看个人任务，完成第一次委托。 ").append(nav("任务列表","/quests list")));
        if(landReady()&&!ownsLand(p))p.sendMessage(Component.text("2. 找一处安全地点，建立自己的避难所并认领领地。 ").append(nav("领地菜单","/menu land")));
        else if(landReady())p.sendMessage(Component.text("2. 已有领地；在本人主世界营地设置回家点。 ").append(fill("设置营地","/sethome")));
        if(completionSource!=null&&completionSource.trackedChapters().stream().anyMatch(completionSource::isChapterOpen)) p.sendMessage(Component.text("3. 查看全服当前目标，选择一项你能完成的贡献。 ").append(nav("当前目标","/wq next"))); else p.sendMessage(Component.text("3. 关注全服当前时代进度。 ").append(nav("世界进度","/wq status")));
        if(!entryHints().seen(id,FirstEntryHint.Kind.REWARD_COUPON))p.sendMessage(Component.text("4. 章节结算后领取奖励；达到贡献门槛会有额外传送券。 ").append(nav("本人奖励","/wq rewards")));
        p.sendMessage(nav("返回行动面板","/menu"));
    }
    void notifyFirstRewardCoupon(Player p){if(p!=null&&entryHints().claimOnce(p.getUniqueId(),FirstEntryHint.Kind.REWARD_COUPON,System.currentTimeMillis(),true))p.sendMessage(Component.text("传送券已到账，冷却期间发起 /tpa 时可选择使用。 ").append(nav("查看余额","/wq coupons")));}
    /** Personal navigation listener only. Never registers legacy campaign progression handlers on new seasons. */
    private final class PersonalEntryListener implements Listener {
        @EventHandler(priority=EventPriority.MONITOR) public void onJoin(PlayerJoinEvent e){Player p=e.getPlayer();if(!p.isOp()&&p.hasPermission(MenuPolicy.PERM_MENU)&&entryHints().claimOnce(p.getUniqueId(),FirstEntryHint.Kind.FIRST_JOIN,System.currentTimeMillis(),true))p.sendMessage(Component.text("联络员：看看废土中你现在能做什么。 ").append(nav("开始行动","/menu")));}
        @EventHandler(priority=EventPriority.MONITOR) public void onPersonalComplete(BukkitQuesterPostCompleteQuestEvent e){
            if(e.getQuester()==null||e.getQuest()==null)return;UUID u=e.getQuester().getUUID();String id=e.getQuest().getId();
            getServer().getScheduler().runTask(WastelandProgression.this,()->{
                Player p=getServer().getPlayer(u);if(p==null||p.isOp()||!p.hasPermission(MenuPolicy.PERM_MENU))return;
                if(NativeQuestViews.isPersonal(id)&&entryHints().claimOnce(u,FirstEntryHint.Kind.QUEST_COMPLETE,System.currentTimeMillis(),true))p.sendMessage(Component.text("首次个人任务完成。 ").append(nav("查看下一步","/menu")));
                if(id.equals("vol04"))contextHint(p,FirstEntryHint.Kind.TECH_GUIDE,"科技与机械指南","/menu tech");
                if(id.equals("vol17"))contextHint(p,FirstEntryHint.Kind.MEDICAL,"继续战地医疗任务","/menu tasks");
                if(id.startsWith("daily_"))contextHint(p,FirstEntryHint.Kind.FIRST_DAILY,"今日委托与轮换","/menu today");
            });
        }
        @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void onTechnologyGuide(io.github.thebusybiscuit.slimefun4.api.events.SlimefunGuideOpenEvent e){
            contextHint(e.getPlayer(),FirstEntryHint.Kind.TECH_GUIDE,"科技与机械指南","/menu tech");
        }
        private void contextHint(Player p,FirstEntryHint.Kind kind,String label,String route){
            if(p==null||p.isOp()||!p.hasPermission(MenuPolicy.PERM_MENU)||!dashboardAvailable())return;
            if(entryHints().claimOnce(p.getUniqueId(),kind,System.currentTimeMillis(),true))
                p.sendMessage(Component.text(FirstEntryHint.textOf(kind)+" ").append(nav(label,route)));
        }
        @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void onLand(org.ayosynk.landClaimPlugin.api.event.ClaimCreateEvent e){UUID id=e.getCreatorId();String world=e.getWorld();int x=e.getChunkX(),z=e.getChunkZ();if(id==null||e.getProfile()==null||e.getProfile().isAdminClaim())return;getServer().getScheduler().runTaskLater(WastelandProgression.this,()->{Player p=getServer().getPlayer(id);if(p==null||p.isOp()||!landReady())return;try{var api=org.ayosynk.landClaimPlugin.api.LandClaimAPI.getInstance();var profile=api==null?null:api.getClaimAt(world,x,z);if(profile!=null&&!profile.isAdminClaim()&&id.equals(profile.getOwnerId())&&entryHints().claimOnce(id,FirstEntryHint.Kind.LAND_CLAIM,System.currentTimeMillis(),true))p.sendMessage(Component.text("避难所领地已认领，可管理成员、传送点或设置个人营地。 ").append(nav("我的领地","/menu land")));}catch(RuntimeException|LinkageError ignored){}},2L);}
    }
    /** Production new-season listener: reuses existing daily window/personal completion handlers only (never legacy campaign handlers). */
    private final class ProductionSeasonListener implements Listener {
        @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void dailyWindow(me.pikamug.quests.events.quester.BukkitQuesterPreStartQuestEvent e){WastelandProgression.this.dailyWindow(e);}
        // PersonalEntryListener owns the once-only quest prompts in production; legacy repeated hint is not registered.
        @EventHandler(priority=EventPriority.MONITOR) public void join(PlayerJoinEvent e){if(notices!=null)notices.send(e.getPlayer());if(nativeTypedRewards!=null){nativeTypedRewards.refreshMountRewards(e.getPlayer());nativeTypedRewards.reconcileOptionalBountyCoupons(e.getPlayer());}}
    }
    private FirstEntryHint entryHints(){
        if(entryHints==null)entryHints=new FirstEntryHint(getDataFolder().toPath().resolve("entry-hints.tsv"));
        return entryHints;
    }
    @Override public void onDisable(){
        if(resourceWorld!=null)try{resourceWorld.close();}catch(RuntimeException e){getLogger().warning("Resource world close failed");}
        try{closeProductionSeasonRuntime();}catch(RuntimeException e){getLogger().warning("Production season runtime close failed");}
        if(seasonC8Support!=null)try{seasonC8Support.close();}catch(RuntimeException e){getLogger().warning("C8 native support close failed");}
        if(seasonC7Support!=null)try{seasonC7Support.close();}catch(RuntimeException e){getLogger().warning("C7 native support close failed");}
        if(seasonC6Support!=null)try{seasonC6Support.close();}catch(RuntimeException e){getLogger().warning("C6 native support close failed");}
        if(seasonC5Support!=null)try{seasonC5Support.close();}catch(RuntimeException e){getLogger().warning("C5 native support close failed");}
        if(seasonC4Support!=null)try{seasonC4Support.close();}catch(RuntimeException e){getLogger().warning("C4 native support close failed");}
        if(productionC4Bridge!=null)try{productionC4Bridge.close();}catch(RuntimeException e){getLogger().warning("Production C4 machine bridge close failed");}
        productionSharedRuntime=null;
        if(nativeTypedRewards!=null)try{nativeTypedRewards.close();}catch(Exception ex){getLogger().warning("Typed reward service close failed");}
        if(nicknames!=null)try{nicknames.close();}catch(RuntimeException ex){getLogger().warning("Nickname close failed");}
        if(seasonFacade!=null)try{seasonFacade.close();}catch(Exception ex){getLogger().warning("Season facade close failed");}
        if(defense!=null)try{defense.close();}catch(RuntimeException ex){getLogger().warning("Defense close failed");}
        if(p2aRewards!=null)try{p2aRewards.close();}catch(Exception ex){getLogger().warning("P2A receipt close failed");}
        if(regions!=null)try{regions.close();}catch(Exception e){getLogger().log(Level.SEVERE,"Close region state lock",e);}
        if(ledger!=null)try{flush();ledger.close();}catch(Exception e){getLogger().log(Level.SEVERE,"Close state lock",e);}
        if(seasonActivation!=null){try{seasonActivation.close();}catch(Exception ex){getLogger().warning("Season activation context close failed");}seasonActivation=null;}
    }
    void refreshLandAfterContribution(Player player) {
        if (nativeTypedRewards != null) nativeTypedRewards.landContribution(player);
    }
    boolean active(){return armed&&verified&&!fault&&ledger!=null;}
    boolean eligible(Player p){return p!=null&&p.getWorld().getName().equals(worldName)&&p.getGameMode()==GameMode.SURVIVAL;}
    private boolean safeDefenseEvent(){return active()&&!ledger.paused()&&ledger.transition().equals("NONE")&&ledger.pending().isEmpty()&&safeExpansionEvent();}
    private boolean safeExpansionEvent(){if(!difficulty.noBloodMoon()||getServer().getTPS()[0]<18.5)return false;long[] timings=getServer().getTickTimes().clone();if(timings.length>0){Arrays.sort(timings);if(timings[Math.max(0,(int)Math.ceil(timings.length*.95)-1)]>40000000L)return false;}return supplies==null||supplies.eligible(getServer().getWorld(worldName),false,1);}
    private void problem(Exception e){fault=true;queue.clear();getLogger().log(Level.SEVERE,"Campaign paused for reconciliation; no further mutations",e);}
    private boolean dawn(){World w=getServer().getWorld(worldName);return w!=null&&w.getTime()<1000&&difficulty.noBloodMoon();}
    private void refreshChapterPressure(){
        if(spawnBalance==null||ledger==null)return;
        if(!getConfig().getBoolean("chapter-pressure-enabled",false)){if(spawnBalance.chapterStage()!=null)spawnBalance.clearChapterStage();return;}
        if(chapterPressureFault||spawnBalance.chapterGateFault())return;
        try{
            if(!active())return;
            var desired=ChapterPressure.desired(completionSource.currentEra(),completionSource::isChapterCompleted);var before=spawnBalance.chapterStage();
            if(desired.equals(before))return;
            if(desired.era()!=spawnBalance.era())return;
            boolean healthy=getServer().getTPS()[0]>=18.5;
            long[] times=getServer().getTickTimes().clone();if(times.length>0){Arrays.sort(times);healthy &=times[Math.max(0,(int)Math.ceil(times.length*.95)-1)]<=40_000_000L;}
            boolean empty=getServer().getOnlinePlayers().isEmpty();
            if(!ChapterPressure.safeToApply(active(),ledger.paused(),ledger.transition().equals("NONE"),ledger.pending().isPresent(),!difficulty.noBloodMoon(),spawnBalance.activeLease().isPresent(),supplies!=null&&supplies.hasActiveDrop(),healthy,dawn(),empty))return;
            spawnBalance.setChapterStage(desired);
            getLogger().info("Chapter pressure applied era="+(desired.era()+1)+" stage="+(desired.step()+1)+" hordeCap="+desired.ordinaryHordeCap()+" waveCap="+desired.sameTickHordeCap());
            if(!empty)getServer().broadcastMessage("§6【荒原警戒】§e 当前时代警戒阶段 "+(desired.step()+1)+"/4 已生效。§f /wq status 查看。");
        }catch(RuntimeException ex){chapterPressureFault=true;spawnBalance.clearChapterStage();getLogger().warning("Chapter pressure isolated; existing spawning rules unchanged: "+ex.getClass().getSimpleName());}
    }
    private void chapterPressureStatus(CommandSender s){
        if(!getConfig().getBoolean("chapter-pressure-enabled",false)||ledger==null||spawnBalance==null)return;
        if(chapterPressureFault||spawnBalance.chapterGateFault()){s.sendMessage("§7章内警戒暂不可用，沿用时代规则。");return;}
        try{var desired=ChapterPressure.desired(completionSource.currentEra(),completionSource::isChapterCompleted);var now=spawnBalance.chapterStage();
            s.sendMessage("§6章内警戒：§f "+(now==null?"等待生效":((now.step()+1)+"/4"))+(desired.equals(now)?"":" · 目标 "+(desired.step()+1)+"/4，等待安全窗口"));
        }catch(RuntimeException ex){s.sendMessage("§7章内警戒暂不可用。");}
    }
    private void tick(){
        if(defense!=null&&defense.running()&&!ledger.transition().equals("NONE"))defense.abort("世界篇章推进");
        if(regions!=null)runRegionIsolated("tick",()->{regions.tick();return true;},false);
        refreshChapterPressure();
        if(!active()||!ledger.transition().equals("REQUESTED")||!dawn()||ledger.paused())return;
        try{
            int e=ledger.era(),old=ledger.difficulty(),next=CampaignPlan.difficulty(e+1);
            if(!difficulty.matches(old))throw new IllegalStateException("current profile drift");
            if(ledger.beginApply()){
                try{if(old!=next)difficulty.apply(next);
                    if(!ledger.confirm(e,difficulty.matches(next)))throw new IllegalStateException("phase commit failed");
                    getServer().broadcastMessage("§6【世界复兴】§f "+eraName(ledger.era())+"！"+friendlyStoredPlayer(ledger.pioneer(e),ledger.pioneerName(e))+" 获得「"+TITLES[e]+"」。/wq history 查看纪念册。");
                }catch(Exception ex){try{if(difficulty.matches(old))ledger.abort(true);}catch(Exception rollback){ex.addSuppressed(rollback);}throw ex;}
            }
        }catch(Exception e){problem(e);}
    }
    private void voyageTick(){
        if(regions!=null)runRegionIsolated("samplePlayers",()->{regions.samplePlayers(shipLookup);return true;},false);
        var goals=ledger.openGoals("voyage");if(!active()||goals.isEmpty()){vesselChunks.clear();return;}
        var g=goals.getFirst();Set<UUID> seen=new HashSet<>();
        for(Player p:getServer().getOnlinePlayers()){
            if(!eligible(p)||p.getVehicle()==null)continue;
            Entity vehicle=p.getVehicle();boolean vessel=vehicle instanceof org.bukkit.entity.Boat;
            if(!vessel&&shipLookup!=null)try{vessel=shipLookup.invoke(null,vehicle)!=null;}catch(ReflectiveOperationException ex){shipLookup=null;getLogger().warning("BlockShips runtime lookup disabled; vanilla vessels valid");}
            if(!vessel)continue;UUID u=p.getUniqueId();seen.add(u);Location loc=p.getLocation();
            String chunk=g.key()+"-"+(loc.getBlockX()>>4)+"-"+(loc.getBlockZ()>>4);
            String old=vesselChunks.put(u,chunk);if(old!=null&&!old.equals(chunk))enqueue(p,g,event("voyage-"+chunk),1);
        }
        vesselChunks.keySet().retainAll(seen);
    }
    private void supplyTick(){if(defense!=null&&defense.running())return;if(!active()||supplyFault||supplies==null||ledger.paused()||!ledger.transition().equals("NONE"))return;try{if(supplies.run(ledger.difficulty(),getServer().getWorld(worldName),!difficulty.noBloodMoon(),1))getLogger().info("Campaign supply opportunity fired");}catch(Exception e){supplyFault=true;getLogger().log(Level.SEVERE,"Supply events paused; world progression unaffected",e);}}
    private void announce(Set<Integer> before){for(var c:plan.chapters)if(!before.contains(c.id())&&ledger.done(c.id()))getServer().broadcastMessage("§6【复兴纪事】§a "+c.title()+" 完成！§f /wq 查看新篇章与补给。");if(ledger.ready())getServer().broadcastMessage("§6【世界复兴】§a 时代目标已达成，合格贡献者可 /wq advance。");}
    private Set<Integer> doneChapters(){Set<Integer> s=new HashSet<>();for(var c:plan.chapters)if(ledger.done(c.id()))s.add(c.id());return s;}
    private boolean accepts(ItemStack it,CampaignPlan.Goal g){
        if(it==null||it.getType().isAir())return false;
        return switch(g.kind()){
            case "donate"->!it.hasItemMeta()&&(g.arg().equals("_PLANKS")?it.getType().name().endsWith("_PLANKS"):it.getType().name().equals(g.arg()));
            case "sf"->{var sf=SlimefunItem.getByItem(it);yield sf!=null&&sf.getId().equals(g.arg());}
            case "airdrop"->!it.hasItemMeta()&&it.getType()==Material.IRON_INGOT;
            case "medicine"->{if(!it.hasItemMeta())yield false;var pdc=it.getItemMeta().getPersistentDataContainer();String id=pdc.get(MEDICINE,PersistentDataType.STRING);if(Byte.valueOf((byte)1).equals(pdc.get(xApocalypseUtils.ANTIDOTE_KEY,PersistentDataType.BYTE)))id="z_antidote";yield g.arg().equals(id);}
            default->false;
        };
    }
    private void donate(Player p,String key,int request)throws Exception{
        var g=plan.goals.get(key);
        if(!active()||!eligible(p)||g==null||!g.donation()||!ledger.open(g)||request<=0){p.sendMessage("§e该目标暂不可交付，未扣除物品。");return;}
        ItemStack[] inv=p.getInventory().getStorageContents();int have=0;
        for(ItemStack it:inv)if(accepts(it,g))have+=it.getAmount();
        int unit=g.kind().equals("airdrop")?32:1;
        int old=ledger.count(key);Set<Integer> before=doneChapters();
        var opt=ledger.reserve(UUID.randomUUID().toString(),p.getUniqueId().toString(),p.getName(),key,Math.min(have/unit,request));
        if(opt.isEmpty()){p.sendMessage("§e物资不足、任务已满或锁定；未扣除物品。");return;}
        var d=opt.get();int remaining=d.amount()*unit;
        for(int i=0;i<inv.length&&remaining>0;i++)if(accepts(inv[i],g)){var it=inv[i];int take=Math.min(remaining,it.getAmount());remaining-=take;if(take==it.getAmount())inv[i]=null;else{var clone=it.clone();clone.setAmount(it.getAmount()-take);inv[i]=clone;}}
        if(remaining!=0){ledger.resolveDonation(d.tx(),false);throw new IllegalStateException("inventory changed before debit");}
        p.getInventory().setStorageContents(inv);p.saveData();if(!ledger.resolveDonation(d.tx(),true))throw new IllegalStateException("donation commit missing");
        p.sendMessage("§a"+g.title()+"：本人 +"+d.amount()+"，全服 "+old+" → "+ledger.count(key)+"/"+g.target());announce(before);
    }
    private void enqueue(Player p,CampaignPlan.Goal g,String event,int n){
        if(!active()||!eligible(p)||!ledger.open(g))return;
        if(queue.size()>=256)flush();
        if(active())queue.add(new CampaignLedger.Credit(p.getUniqueId().toString(),p.getName(),g.key(),event,n));
    }
    private void flush(){
        if(regions!=null)runRegionIsolated("flush",()->{regions.flush();return true;},false);
        if(ledger==null||queue.isEmpty())return;
        var batch=List.copyOf(queue);queue.clear();if(!active()||ledger.blocked())return;
        try{Set<Integer> before=doneChapters();if(ledger.creditBatch(batch)>0)announce(before);}catch(Exception ex){problem(ex);}
    }
    private String event(String base){return UUID.nameUUIDFromBytes(base.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();}
    private boolean near(Player p,String arg){int[] a=Arrays.stream(arg.split(",")).mapToInt(Integer::parseInt).toArray();return p.getLocation().distanceSquared(new Location(p.getWorld(),a[0]+.5,a[1],a[2]+.5))<=a[3]*a[3];}
    private void report(Player p,String goal){
        if(!eligible(p)||!active())return;
        boolean found=false;
        for(var g:ledger.openGoals("visit"))if((goal.isBlank()||g.key().equals(goal))&&near(p,g.arg())){
            enqueue(p,g,event("visit-"+g.key()),1);found=true;
        }
        flush();p.sendMessage(found?"§a现场调查回执已登记。":"§e请抵达当前目标标明的地点，再登记回执。");
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void block(BlockPlaceEvent e){
        Player p=e.getPlayer();if(!active()||!eligible(p))return;
        String type=e.getBlockPlaced().getType().name(),loc=e.getBlockPlaced().getLocation().toString();
        for(var g:ledger.openGoals("place"))if(g.arg().equals(type)){enqueue(p,g,event(g.key()+"-"+loc),1);break;}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void sfBlock(SlimefunBlockPlaceEvent e){
        Player p=e.getPlayer();if(!eligible(p)||!active())return;String id=e.getSlimefunItem().getId();var b=e.getBlockPlaced();
        var matching=ledger.openGoals("sfplace").stream().filter(g->Arrays.asList(g.arg().split(",")).contains(id)).findFirst();
        if(matching.isEmpty())return;var g=matching.get();
        getServer().getScheduler().runTask(this,()->{if(p.isOnline()&&id.equals(BlockStorage.checkID(b)))enqueue(p,g,event(g.key()+"-"+b.getLocation()),1);});
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void harvest(BlockBreakEvent e){
        if(!active()||!eligible(e.getPlayer())||!(e.getBlock().getBlockData() instanceof Ageable age)||age.getAge()!=age.getMaximumAge()||!Set.of("WHEAT","CARROTS","POTATOES","BEETROOTS").contains(e.getBlock().getType().name()))return;
        ledger.openGoals("harvest").stream().findFirst().ifPresent(g->enqueue(e.getPlayer(),g,UUID.randomUUID().toString(),1));
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void kill(EntityDeathEvent e){
        if(!active()||DefenseEvent.owned(e.getEntity()))return;var mob=e.getEntity();Player p=mob.getKiller();if(p==null||!eligible(p)||!mob.getWorld().getName().equals(worldName))return;
        boolean managed=mob instanceof Zombie z&&xa.getUtils().isManagedZombie(z);
        boolean frost=mob.getType().name().equals("FROSTBITE")||(managed&&xa.getUtils().getZombieType((Zombie)mob)==ZombieType.FROST);
        var goal=ledger.openGoals("kill").stream().filter(g->g.arg().equals("frost")&&frost).findFirst();
        if(goal.isEmpty()&&(managed||frost))goal=ledger.openGoals("kill").stream().filter(g->Set.of("managed","defense").contains(g.arg())).findFirst();
        goal.ifPresent(g->enqueue(p,g,mob.getUniqueId().toString(),g.arg().equals("defense")&&!difficulty.noBloodMoon()?2:1));
    }
    private void crate(Player p,DropChestHolder h){
        if(!active()||!eligible(p))return;var drop=h.getActiveDrop();
        if(drop==null||!drop.isClaimed()||!p.getName().equals(drop.getClaimedBy()))return;
        ledger.openGoals("airdrop").stream().findFirst().ifPresent(g->enqueue(p,g,event("drop-"+drop.getId()),1));
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void crateOpen(InventoryOpenEvent e){if(e.getPlayer() instanceof Player p&&e.getInventory().getHolder() instanceof DropChestHolder h)getServer().getScheduler().runTask(this,()->crate(p,h));}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void crateClick(InventoryClickEvent e){if(e.getWhoClicked() instanceof Player p&&e.getView().getTopInventory().getHolder() instanceof DropChestHolder h)getServer().getScheduler().runTask(this,()->crate(p,h));}
    // Hybrid air drops can be satisfied with actual emergency iron contribution (32 iron per credit).
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void dailyWindow(me.pikamug.quests.events.quester.BukkitQuesterPreStartQuestEvent e){
        String id=e.getQuest().getId();if(!id.matches("daily_[1-7]_[a-z0-9_]+"))return;
        int weekday=id.charAt(6)-'0';Player p=e.getQuester().getPlayer();
        if(expansion==null||!expansion.dailyAllowed()||p==null||!eligible(p)||LocalDate.now(Expansion.ZONE).getDayOfWeek().getValue()!=weekday){e.setCancelled(true);if(p!=null)p.sendMessage("§e该委托暂不可接。/wq daily 查看今日委托。");return;}
        if(DailyChoicePolicy.family(id)==null){e.setCancelled(true);p.sendMessage("§e该委托未登记。");return;}
        if(DailyChoicePolicy.alternate(id)&&!DailyChoicePolicy.catalogReady(quests.getLoadedQuests().stream().map(me.pikamug.quests.quests.Quest::getId).toList())){e.setCancelled(true);p.sendMessage("§e备选委托暂未完整开放。");return;}
        try{String blocked=DailyChoicePolicy.block(e.getQuester(),id,System.currentTimeMillis());if(!blocked.isBlank()){e.setCancelled(true);p.sendMessage("§e"+blocked);}}
        catch(RuntimeException|LinkageError ex){e.setCancelled(true);p.sendMessage("§e委托记录暂无法核实，请稍后重试。");}
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void personalComplete(BukkitQuesterPostCompleteQuestEvent e){
        String id=e.getQuest().getId();if(!Set.of("vol01","vol16","vol17","vol04").contains(id)&&!id.startsWith("daily_"))return;
        UUID u=e.getQuester().getUUID();getServer().getScheduler().runTask(this,()->{
            Player p=getServer().getPlayer(u);if(p==null)return;
            if(entryHints().claimOnce(u,FirstEntryHint.Kind.QUEST_COMPLETE,System.currentTimeMillis(),true)){
                p.sendMessage(Component.text("联络员：下一步已更新。 ")
                        .append(Component.text("[快捷菜单 /menu]").clickEvent(ClickEvent.suggestCommand("/menu ")))
                        .append(Component.text(" "))
                        .append(Component.text("[指令查询 /cmd]").clickEvent(ClickEvent.suggestCommand("/cmd "))));
            }else p.sendMessage(Component.text("联络员：下一步已更新。 [打开幸存者手册]").clickEvent(ClickEvent.runCommand("/wq next")));
        });
    }
    @EventHandler public void join(PlayerJoinEvent e){
        Player p=e.getPlayer();p.sendMessage(Component.text("废土复兴 · "+eraName(ledger.era())+"  ").append(Component.text("[幸存者手册 /menu]").clickEvent(ClickEvent.runCommand("/menu"))).append(Component.text("  [公开反馈]").clickEvent(ClickEvent.suggestCommand("/feedback ")).hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(Component.text("反馈将匿名公示，请勿填写私人信息或链接。")))));
        if(notices!=null)notices.send(p);
        String selected=ledger.title(p.getUniqueId().toString());if(!selected.isBlank()){p.sendMessage("§6你的荣誉称号："+TITLES[Integer.parseInt(selected)]);showTitle(p);}
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void monument(PlayerInteractEvent e){
        if(e.getAction()!=org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK||e.getHand()!=EquipmentSlot.HAND||e.getClickedBlock()==null||!getConfig().getBoolean("monument.enabled",false))return;
        var b=e.getClickedBlock();if(!b.getWorld().getName().equals(worldName)||b.getX()!=getConfig().getInt("monument.x")||b.getY()!=getConfig().getInt("monument.y")||b.getZ()!=getConfig().getInt("monument.z"))return;
        if(seasonActivation!=null&&seasonActivation.isProduction()&&nativeTypedRewards!=null)getServer().getScheduler().runTask(this,()->nativeTypedRewards.handleHonors(e.getPlayer(),"history",new String[]{"history"}));else getServer().getScheduler().runTask(this,()->open(e.getPlayer(),"history",0));
    }
    private boolean protectedMonument(org.bukkit.block.Block b){
        return getConfig().getBoolean("monument.enabled",false)&&b.getWorld().getName().equals(worldName)&&b.getX()==getConfig().getInt("monument.x")&&b.getZ()==getConfig().getInt("monument.z")&&(b.getY()==getConfig().getInt("monument.y")||b.getY()==getConfig().getInt("monument.y")-1);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void monumentBreak(BlockBreakEvent e){if(protectedMonument(e.getBlock())){e.setCancelled(true);e.getPlayer().sendMessage("§e复兴纪念碑由营地统一维护。");}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void monumentSign(SignChangeEvent e){if(protectedMonument(e.getBlock()))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void monumentBlast(EntityExplodeEvent e){e.blockList().removeIf(this::protectedMonument);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void monumentBlockBlast(BlockExplodeEvent e){e.blockList().removeIf(this::protectedMonument);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void monumentPiston(BlockPistonExtendEvent e){if(e.getBlocks().stream().anyMatch(this::protectedMonument))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void monumentRetract(BlockPistonRetractEvent e){if(e.getBlocks().stream().anyMatch(this::protectedMonument))e.setCancelled(true);}
    private void monumentInstall(CommandSender s,String[] a)throws Exception{
        if(a.length!=5||!Set.of("check","install").contains(a[1]))throw new IllegalArgumentException("monument check|install <x> <y> <z> （y为碑座高度）");
        int x=Integer.parseInt(a[2]),y=Integer.parseInt(a[3]),z=Integer.parseInt(a[4]);World w=getServer().getWorld(worldName);
        if(w==null||Math.abs(x-13)>18||Math.abs(z-12)>18||!w.isChunkLoaded(x>>4,z>>4))throw new IllegalArgumentException("必须位于已加载的营地附近区块");
        var base=w.getBlockAt(x,y,z);var top=w.getBlockAt(x,y+1,z);var ground=w.getBlockAt(x,y-1,z);
        boolean safe=base.getType().isAir()&&top.getType().isAir()&&ground.getType().isSolid();
        s.sendMessage("纪念碑位置 "+x+","+y+","+z+" 地基="+ground.getType()+" 碑座="+base.getType()+" 上方="+top.getType()+" safe="+safe);
        if(a[1].equals("check"))return;
        if(!safe||getConfig().getBoolean("monument.enabled",false)||!getServer().getOnlinePlayers().isEmpty())throw new IllegalArgumentException("空服、未建立纪念碑且两格为空才可施工");
        base.setType(Material.CHISELED_STONE_BRICKS,false);top.setType(Material.OAK_SIGN,false);
        if(!(top.getState() instanceof Sign sign))throw new IllegalStateException("monument sign state");
        var front=sign.getSide(Side.FRONT);front.line(0,Component.text("废土复兴"));front.line(1,Component.text("纪 念 碑"));front.line(2,Component.text("右键查看"));front.line(3,Component.text("荣誉册"));
        sign.setWaxed(true);if(!sign.update(true,false))throw new IllegalStateException("sign update failed");
        getConfig().set("monument.enabled",true);getConfig().set("monument.x",x);getConfig().set("monument.y",y+1);getConfig().set("monument.z",z);saveConfig();
        s.sendMessage("复兴纪念碑已建立，右键碑牌打开荣誉册。");
    }
    void openRegionMenuFromBridge(Player p,String regionId){if(handbook!=null)handbook.openRegionDetail(p,regionId);}
    private void open(Player p,String page,int chapter){if(handbook!=null)handbook.openLegacyPage(p,page,chapter);}
    private void status(CommandSender s){
        s.sendMessage("§6【世界复兴】§f "+eraName(ledger.era()));
        for(var c:plan.chapters){if(c.era()!=ledger.difficulty()&&!ledger.done(c.id()))continue;
            long n=c.goals().stream().filter(g->ledger.count(g.key())>=g.target()).count();s.sendMessage((ledger.done(c.id())?"§a":ledger.chapterOpen(c.id())?"§e":"§7")+c.id()+". "+c.title()+" "+n+"/"+c.goals().size());}
        if(ledger.ready())s.sendMessage("§a全部篇章完成，合格贡献者 /wq advance。");
        if(!ledger.transition().equals("NONE"))s.sendMessage("§e等待安全黎明："+ledger.transition());
        if(ledger.pending().isPresent())s.sendMessage("§c存在待核对物资交付。");
        if(!active()||ledger.paused())s.sendMessage("§c世界任务尚未启用或暂停，个人任务不受影响。");
        chapterPressureStatus(s);
        s.sendMessage("§7/menu 幸存者手册 · /wq world 战役 · /wq history 荣誉");
    }
    private void history(CommandSender s,int e){
        if(e<0||e>3)throw new IllegalArgumentException("时代编号1–4");
        if(ledger.pioneer(e).isBlank()){s.sendMessage("§7该时代尚未完成。");return;}
        s.sendMessage("§6【时代 "+(e+1)+" · "+ERAS[e]+"】");s.sendMessage("§e推动者 "+friendlyStoredPlayer(ledger.pioneer(e),ledger.pioneerName(e))+" · "+TITLES[e]+" · "+CHINA.format(Instant.parse(ledger.completedAt(e))));
        for(var c:plan.era(e)){var top=ledger.chapterRanks(c.id());s.sendMessage("§f"+c.title()+"："+(top.isEmpty()?"无":friendlyStoredPlayer(top.getFirst().id(),top.getFirst().name())));}
        s.sendMessage("§e全服贡献积分：");for(var r:ledger.rankings(e))s.sendMessage(String.format(Locale.ROOT,"§7%s §f%.1f 分 %s",friendlyStoredPlayer(r.id(),r.name()),r.score(),ledger.distinguished(e,r.id())?"§6杰出贡献者":""));
    }
    private void contributions(CommandSender s,int chapter){
        var c=plan.chapter(chapter);s.sendMessage("§6"+chapter+". "+c.title());
        for(var g:c.goals())s.sendMessage("§f"+g.title()+" "+ledger.count(g.key())+"/"+g.target()+(s instanceof Player p?" · 本人 "+ledger.contribution(g.key(),p.getUniqueId().toString()):"")+" §7"+g.key());
        for(var r:ledger.chapterRanks(chapter))s.sendMessage(String.format(Locale.ROOT,"§7%s %.1f 分",friendlyStoredPlayer(r.id(),r.name()),r.score()));
    }
    NativeQuestViews.View personalQuestView(Player p){
        return NativeQuestViews.read(p,quests,(expansion!=null&&expansion.dailyAllowed()||qaDashboardAuthorized&&dashboardPlayerAllowed(p))&&(eligible(p)||inResourceWorld(p)),
            nativeTypedRewards!=null&&nativeTypedRewards.dailyCouponsReady());
    }
    void daily(Player p){
        NativeQuestViews.sendDaily(p,personalQuestView(p));
    }
    private void next(Player p){
        var quester=quests.getQuester(p.getUniqueId());if(quester==null){p.sendMessage("§e个人任务加载中，请稍后。");return;}
        Set<String> done=new HashSet<>(quester.getCompletedQuests().stream().map(q->q.getId()).toList());
        String[][] steps={{"vol01","找到联络员，领取第一夜补给。"},{"vol16","先建立安全屋，保护储物箱。"},{"vol17","学习处理感染。"}};
        for(String[] step:steps)if(!done.contains(step[0])){
            var q=quests.getLoadedQuests().stream().filter(x->x.getId().equals(step[0])).findFirst();
            p.sendMessage("§a联络员："+step[1]);
            if(p.hasPermission("quests.list"))p.sendMessage(Component.text("[全部个人任务]").clickEvent(ClickEvent.runCommand("/quests")));
            if(p.hasPermission("quests.take"))q.ifPresent(x->p.sendMessage(Component.text("[接取 "+x.getName()+"]").clickEvent(ClickEvent.suggestCommand("/quests take "+x.getName()))));
            return;
        }
        if(done.stream().noneMatch(id->id.startsWith("daily_")))p.sendMessage(Component.text("联络员：先看看今天的个人委托。每天有新的补给订单。 [今日委托]").clickEvent(ClickEvent.runCommand("/wq daily")));
        else p.sendMessage("§a你已经认识今日委托。下一步，和大家一起重建营地。");
        p.sendMessage(Component.text("你的贡献会改变所有人的时代进度。 [世界复兴]").clickEvent(ClickEvent.runCommand("/wq world")));
        var accessible=plan.goals.values().stream().filter(g->g.kind().equals("donate")&&ledger.open(g)).findFirst();
        if(accessible.isPresent()){var g=accessible.get();p.sendMessage("§7可尝试贡献 "+g.title()+"（"+ledger.count(g.key())+"/"+g.target()+"）。打开对应篇章，点击目标。");}
        else p.sendMessage("§7演练回执：如果共同目标为63/64，交1份即达到64/64；现在没有可演练的普通捐献，不消耗物品也不发奖励。");
        if(!done.contains("vol04")){if(p.hasPermission("quests.take"))quests.getLoadedQuests().stream().filter(q->q.getId().equals("vol04")).findFirst().ifPresent(q->p.sendMessage(Component.text("[科技入门 "+q.getName()+"]").clickEvent(ClickEvent.suggestCommand("/quests take "+q.getName()))));}
        else if(p.hasPermission(MenuPolicy.PERM_SF_GUIDE))p.sendMessage(Component.text("[科技工坊]").clickEvent(ClickEvent.runCommand("/sf guide")));
        if(p.hasPermission("quests.list"))p.sendMessage(Component.text("[全部个人任务]").clickEvent(ClickEvent.runCommand("/quests")));
    }
    private ItemStack banner(String name,String lore){var i=new ItemStack(Material.WHITE_BANNER);var m=i.getItemMeta();m.setDisplayName("§6"+name);m.setLore(List.of("§7"+lore,"§7废土复兴纪念"));i.setItemMeta(m);return i;}
    private List<ItemStack> rewards(String r){
        if(!r.matches("[cepd][0-9]{1,2}"))throw new IllegalArgumentException("奖励编号");
        int n=Integer.parseInt(r.substring(1));char t=r.charAt(0);
        if(t=='c'){if(n<1||n>16)throw new IllegalArgumentException("篇章1–16");return List.of(new ItemStack(Material.EXPERIENCE_BOTTLE,2+(n-1)/4*2),new ItemStack(Material.BAKED_POTATO,4+(n-1)/4*2));}
        if(n<1||n>4)throw new IllegalArgumentException("时代1–4");
        if(t=='p')return List.of(banner(TITLES[n-1],"时代推动者"),new ItemStack(Material.EXPERIENCE_BOTTLE,4*n));
        if(t=='d')return List.of(banner("卓越贡献 · "+ERAS[n-1],"杰出贡献者"),new ItemStack(Material.GOLDEN_CARROT,4*n));
        return List.of(new ItemStack(n==1?Material.IRON_INGOT:Material.DIAMOND,n==1?8:n==2?2:n==3?4:6),new ItemStack(Material.EXPERIENCE_BOTTLE,n==1?4:n==2?8:n==3?16:24),new ItemStack(n==1?Material.BREAD:Material.GOLDEN_CARROT,n==1?4:n==2?6:n==3?8:16));
    }
    private void claim(Player p,String r)throws Exception{
        if(!active()||!eligible(p))return;if(r.matches("[1-4]"))r="e"+r;
        List<ItemStack> rewards=rewards(r);
        if(!ledger.receipt(r,p.getUniqueId().toString()).equals("AVAILABLE")){p.sendMessage("§e该奖励不可领取，或已领取/待核对。");return;}
        int free=0;for(ItemStack i:p.getInventory().getStorageContents())if(i==null||i.getType().isAir())free++;
        if(free<rewards.size()){p.sendMessage("§e请留出 "+rewards.size()+" 个空背包格。");return;}
        if(!ledger.beginClaim(r,p.getUniqueId().toString()))return;
        if(!p.getInventory().addItem(rewards.toArray(ItemStack[]::new)).isEmpty())throw new IllegalStateException("reward delivery uncertain");
        p.saveData();if(!ledger.resolveClaim(r,p.getUniqueId().toString(),true))throw new IllegalStateException("claim commit missing");
        p.sendMessage("§a已领取 "+receiptName(r));
    }
    private void showTitle(Player p){
        UUID u=p.getUniqueId();String selected=ledger.title(u.toString());
        if(selected.isBlank()){if(priorListNames.containsKey(u))p.playerListName(priorListNames.remove(u));return;}
        priorListNames.putIfAbsent(u,p.playerListName());p.playerListName(Component.text("["+TITLES[Integer.parseInt(selected)]+"] ").append(nicknameTabName(p)));
    }
    @EventHandler public void quit(PlayerQuitEvent e){UUID u=e.getPlayer().getUniqueId();priorListNames.remove(u);vesselChunks.remove(u);if(handbook!=null)handbook.onPlayerQuit(u);if(regions!=null)runRegionIsolated("onPlayerQuit",()->{regions.onPlayerQuit(u);return true;},false);}
    private void titles(Player p,String value)throws Exception{
        if(value.isBlank()){p.sendMessage("§6永久荣誉（/wq titles <1–4|none> 选择展示）");for(int i=0;i<4;i++)p.sendMessage((ledger.pioneer(i).equals(p.getUniqueId().toString())?"§a":"§7")+(i+1)+" "+TITLES[i]);return;}
        int i=value.equals("none")?-1:Integer.parseInt(value)-1;
        if(ledger.selectTitle(p.getUniqueId().toString(),i)){showTitle(p);p.sendMessage("§a称号已选择。");}else p.sendMessage("§e尚未获得该称号。");
    }
    private void advance(Player p)throws Exception{
        flush();if(!active()||!eligible(p))return;
        if(ledger.request(p.getUniqueId().toString(),p.getName()))getServer().broadcastMessage("§6【世界复兴】§f "+friendlyPlayerName(p.getUniqueId(),p.getName())+" 申请时代推进，安全黎明时正式生效。");
        else p.sendMessage("§e目标尚未全部完成、已有推进申请，或没有足够有效贡献。");
    }
    private boolean console(CommandSender s){return s instanceof ConsoleCommandSender;}
    @Override public boolean onCommand(CommandSender s,Command cmd,String label,String[] a){
        if(seasonGateDecision!=null&&seasonGateDecision.isSeasonActive()&&completionSource!=null){
            if(seasonActivation!=null&&seasonActivation.isProduction())return handleProductionCommand(s,cmd,a);
            if(cmd.getName().equalsIgnoreCase("menu")){
                if(seasonMenu==null)seasonMenu=createSeasonEntryMenu(nativeSeasonRewards!=null&&nativeSeasonRewards.isQaMutationsAuthorized());
                if(qaDashboardAuthorized&&s instanceof Player p&&actionDashboard!=null&&a.length==1&&actionDashboard.handleMenuShortcut(p,a[0]))return true;
                return seasonMenu.handle(s,a);
            }
            String subOp=(a==null||a.length==0)?"status":a[0].toLowerCase(Locale.ROOT);
            if("industry".equals(subOp)&&p4QaAuthorized()){
                var industry=industryMilestones();
                if(industry==null||!(console(s)||s instanceof Player p&&p4SupplementPlayerAllowed(p)))return true;
                industry.handleCommand(s,a);
                return true;
            }
            if("later".equals(subOp)&&seasonLaterSupport!=null){seasonLaterSupport.handleLaterCommand(s,a);return true;}
            if("later-elite".equals(subOp)&&laterCombatSupport!=null)return laterCombatSupport.eliteCommand(s,a);
            if(("donate".equals(subOp)||"deliver".equals(subOp))&&s instanceof Player lp&&seasonLaterSupport!=null&&seasonLaterSupport.hasOpenLaterDeliverGoal()){seasonLaterSupport.handleDonateCommand(lp,a);return true;}
            if(("verify".equals(subOp)||"report".equals(subOp))&&s instanceof Player lp&&seasonLaterSupport!=null&&seasonLaterSupport.hasOpenLaterVerifyOrVisitGoal()){seasonLaterSupport.handleVerifyOrReportCommand(lp,a);return true;}
            if("defense".equals(subOp)){
                if(laterCombatSupport!=null&&laterCombatSupport.hasOpenLaterDefenseGoal())return laterCombatSupport.defenseCommand(s,a);
                if(seasonC8Support!=null)return seasonC8Support.defenseCommand(s,a);
                if(seasonC4Support!=null)return seasonC4Support.command(s,a);
            }
            if("rewards".equals(subOp)&&s instanceof Player p&&nativeSeasonRewards!=null){
                if(a.length==2&&"balance".equalsIgnoreCase(a[1])&&nativeTypedRewards!=null){
                    nativeTypedRewards.handleCouponsCommand(p,new String[]{"coupons"});
                    return true;
                }
                if(a.length>1){
                    s.sendMessage("§c仅允许查看本人待领回执（/wq rewards），禁止跨账号查询。");
                    return true;
                }
                nativeSeasonRewards.sendPlayerRewardsView(p, nativeTypedRewards != null);
                if(nativeTypedRewards!=null)nativeTypedRewards.sendChapterTypedRewardsSection(p);
        if(combatLoot!=null)combatLoot.showPersonal(p); if(expansion!=null)expansion.showLoopBoxes(p);
                return true;
            }
            if("landstatus".equals(subOp)&&nativeTypedRewards!=null){
                nativeTypedRewards.landStatus(s,a);
                return true;
            }
            if("era-rank".equals(subOp)&&nativeTypedRewards!=null){nativeTypedRewards.handleEraRankCommand(s,a);return true;}
            if("travel".equals(subOp)&&nativeTypedRewards!=null){nativeTypedRewards.handleTravelCommand(s,a);return true;}
            if("mount".equals(subOp)&&nativeTypedRewards!=null){nativeTypedRewards.handleMountCommand(s,a);return true;}
            if("coupons".equals(subOp)&&nativeTypedRewards!=null){
                nativeTypedRewards.handleCouponsCommand(s,a);
                return true;
            }
            if("rewards".equals(subOp)&&console(s)&&rewardCatalog!=null){
                if(a.length>1){
                    s.sendMessage("[P3-Rewards] 控制台仅支持脱敏汇总只读查看：wq rewards（不支持领取或查询个人明细）。");
                    return true;
                }
                for(String line:rewardCatalog.formatConsoleAggregateView(nativeSeasonRewards!=null&&nativeSeasonRewards.isQaMutationsAuthorized()))s.sendMessage(line);
                return true;
            }
            if("claim".equals(subOp)&&nativeSeasonRewards!=null){
                if(a!=null&&a.length>=2&&NativeTypedRewardService.isTypedClaimToken(a[1])&&nativeTypedRewards!=null){
                    nativeTypedRewards.handleTypedClaimCommand(s,a);
                    return true;
                }
                nativeSeasonRewards.handlePlayerClaimCommand(s,a);
                return true;
            }
            if("credit".equals(subOp)){
                s.sendMessage("§c禁止通过控制台或伪造指令直接记分，仅接受真实游戏行为事件。");
                return true;
            }
            if(nativeEra1C1!=null){
                if("next".equals(subOp)&&s instanceof Player p){
                    sendNextView(p);
                    return true;
                }
                if("status".equals(subOp)&&s instanceof Player p){
                    for(String line:io.wasteland.progression.season.SeasonPluginGate.formatPublicReadOnlyStatus(completionSource))p.sendMessage(line);
                    sendNextView(p);
                    return true;
                }
                if("donate".equals(subOp)||"deliver".equals(subOp)){
                    if(s instanceof Player p&&seasonC8Support!=null&&seasonC8Support.hasOpenDonateGoal())
                        seasonC8Support.handleDonateCommand(p,a);
                    else nativeEra1C1.handleDonateCommand(s,a);
                    return true;
                }
                if("verify".equals(subOp)||"report".equals(subOp)){
                    if(s instanceof Player p&&seasonC8Support!=null&&completionSource.isChapterOpen(8))
                        seasonC8Support.handleVerifyOrReportCommand(p,a);
                    else nativeEra1C1.handleVerifyOrReportCommand(s,a);
                    return true;
                }
            }
            if("season".equals(subOp)&&console(s)&&nativeSeasonRewards!=null&&a.length>=2){
                String sSub=a[1].toLowerCase(Locale.ROOT);
                if("c8-open".equals(sSub)){
                    if(seasonC8Support==null){s.sendMessage("第8章原生接线未启用或配置缺失，拒绝开启。");return true;}
                    for(String line:seasonC8Support.handleConsoleOpenCommand())s.sendMessage(line);
                    return true;
                }
                if("c7-open".equals(sSub)){
                    if(seasonC7Support==null){s.sendMessage("第7章原生接线未启用，拒绝开启。");return true;}
                    for(String line:seasonC7Support.handleConsoleOpenCommand())s.sendMessage(line);
                    return true;
                }
                if("c6-open".equals(sSub)){
                    if(seasonC6Support==null){s.sendMessage("第6章原生接线未启用，拒绝开启。");return true;}
                    for(String line:seasonC6Support.handleConsoleOpenCommand())s.sendMessage(line);
                    return true;
                }
                if("c5-open".equals(sSub)){
                    if(seasonC5Support==null){s.sendMessage("§e第 5 章原生接线未启用或配置缺失，拒绝开启。");return true;}
                    for(String line:seasonC5Support.handleConsoleOpenCommand())s.sendMessage(line);
                    return true;
                }
                if("pending".equals(sSub)){
                    for(String line:nativeSeasonRewards.handleConsolePending())s.sendMessage(line);
                    if(nativeTypedRewards!=null)for(String line:nativeTypedRewards.handleConsolePendingTyped())s.sendMessage(line);
                    return true;
                }
                if("pending-typed".equals(sSub)&&nativeTypedRewards!=null){
                    for(String line:nativeTypedRewards.handleConsolePendingTyped())s.sendMessage(line);
                    return true;
                }
                if("reconcile".equals(sSub)){
                    for(String line:nativeSeasonRewards.handleConsoleReconcile(a))s.sendMessage(line);
                    return true;
                }
                if("reconcile-p4".equals(sSub)&&nativeTypedRewards!=null){nativeTypedRewards.handleConsoleReconcileP4(a).forEach(s::sendMessage);return true;}
                if("reconcile-choice".equals(sSub)&&nativeTypedRewards!=null){
                    for(String line:nativeTypedRewards.handleConsoleReconcileChoice(a))s.sendMessage(line);
                    return true;
                }
                if("reconcile-memento".equals(sSub)&&nativeTypedRewards!=null){
                    for(String line:nativeTypedRewards.handleConsoleReconcileMemento(a))s.sendMessage(line);
                    return true;
                }
                if("resolve-donation".equals(sSub)&&nativeEra1C1!=null){
                    if(seasonC8Support!=null&&a.length==4&&seasonFacade!=null){
                        var led=seasonFacade.seasonLedger().orElse(null);
                        var pending=led==null?Optional.<io.wasteland.progression.season.SeasonModels.PendingDonationTx>empty():led.pendingDonationTx();
                        if(pending.isPresent()&&pending.get().chapterId()==8){
                            String mode=a[3].toLowerCase(Locale.ROOT);
                            if(!"debited".equals(mode)&&!"not-debited".equals(mode)){
                                s.sendMessage("[P3-Era2-C8] 用法：wq season resolve-donation <txId> debited|not-debited");
                                return true;
                            }
                            var result=seasonC8Support.reconcilePendingDonation(a[2],"debited".equals(mode));
                            s.sendMessage("第8章核销："+result.code()+" "+result.message());
                            return true;
                        }
                    }
                    for(String line:nativeEra1C1.handleConsoleResolveDonation(a))s.sendMessage(line);
                    return true;
                }
                if("resolve-medical".equals(sSub)&&nativeEra1C1!=null){
                    for(String line:nativeEra1C1.handleConsoleResolveMedical(a))s.sendMessage(line);
                    return true;
                }
            }
            UUID reqUuid=(s instanceof Player p)?p.getUniqueId():null;
            var out=io.wasteland.progression.season.SeasonPluginGate.handleSeasonActiveWorldQuestCommand(
                    console(s),reqUuid,getServer().getWorldContainer().toPath(),getServer().getPort(),getDataFolder().toPath(),
                    seasonGateDecision,completionSource,rewardCatalog,a);
            for(String line:out.messages())s.sendMessage(line);
            return true;
        }
        if(ledger==null)return true;
        if(cmd.getName().equalsIgnoreCase("menu"))return handbook!=null&&handbook.handleMenuCommand(s,a);
        String op=a.length==0?(s instanceof Player?"menu":"status"):a[0].toLowerCase(Locale.ROOT);
        try{
            if(op.equals("season")){
                var dec=seasonGateDecision!=null?seasonGateDecision:new io.wasteland.progression.season.SeasonPluginGate.StartupDecision(io.wasteland.progression.season.SeasonMode.LEGACY_DEFAULT,"legacy",List.of());
                var out=io.wasteland.progression.season.SeasonPluginGate.handleConsoleCommand(
                        console(s),getServer().getWorldContainer().toPath(),getServer().getPort(),getDataFolder().toPath(),dec,a);
                for(String line:out.messages())s.sendMessage(line);
                return true;
            }
            if(op.equals("rewards")){
                if(p2aRewards==null){s.sendMessage("§e贡献回馈暂不可用。");return true;}
                try{return p2aRewards.command(s,a);}catch(RuntimeException ex){getLogger().warning("P2A reward command failed: "+ex.getClass().getSimpleName());s.sendMessage("§c贡献回馈暂不可用；旧世界任务不受影响。");return true;}
            }
            if(op.equals("status")){status(s);return true;}
            if(op.equals("defense")){if(defense!=null)try{return defense.command(s,a);}catch(RuntimeException|LinkageError ex){defense.abort("内部校验失败");s.sendMessage("§e防守暂不可用。");return true;}else{s.sendMessage("§e防守暂不可用。");return true;}}
            if(op.equals("activities")){if(expansion!=null)expansion.command(s,a);else s.sendMessage("§e活动暂不可用。");return true;}
            if(op.equals("regions")||op.equals("region")){
                if(regions==null){s.sendMessage("§e区域复兴系统暂不可用。");return true;}
                return runRegionCommandIsolated(s,()->regions.handleCommand(s,a,
                        ()->{if(s instanceof Player p&&handbook!=null)handbook.openMenu(p,MenuPolicy.Page.REGIONS,0,"","",false);},
                        rid->{if(s instanceof Player p&&handbook!=null)handbook.openRegionDetail(p,rid);}),getLogger());
            }
            if(Set.of("setup","pause","resume","recover","reapply","resolve-donation","resolve-claim","admin-status","monument").contains(op)){
                if(!console(s)){s.sendMessage("仅控制台可执行。");return true;}
                switch(op){
                    case "setup"->{if(armed||!verified||ledger.era()!=0||!getServer().getOnlinePlayers().isEmpty()||!difficulty.noBloodMoon())throw new IllegalArgumentException("初始化需要未启用、已校验、第一时代、无人在线、非血月");difficulty.apply(0);if(!difficulty.matches(0))throw new IllegalStateException("profile mismatch");getConfig().set("armed",true);saveConfig();armed=true;fault=false;s.sendMessage("V3 第一时代已验证并启用。");}
                    case "pause"->{flush();ledger.pause(true);s.sendMessage("已暂停世界战役。");}
                    case "resume"->{if(!armed||!verified||fault||!difficulty.matches(ledger.difficulty()))throw new IllegalArgumentException("先恢复状态");ledger.pause(false);s.sendMessage("已恢复。");}
                    case "reapply"->{if(!armed||!verified||!getServer().getOnlinePlayers().isEmpty()||!difficulty.noBloodMoon()||!ledger.transition().equals("NONE"))throw new IllegalArgumentException("空服、非血月且无切换时才可重应用");difficulty.apply(ledger.difficulty());if(!difficulty.matches(ledger.difficulty()))throw new IllegalStateException("profile mismatch");fault=false;s.sendMessage("当前难度已核对。");}
                    case "recover"->{if(!armed||!verified||!getServer().getOnlinePlayers().isEmpty()||!difficulty.noBloodMoon())throw new IllegalArgumentException("空服且非血月时恢复");int e=ledger.era();if(ledger.transition().equals("APPLYING")){
                        if(a.length!=2||!Set.of("old","new").contains(a[1]))throw new IllegalArgumentException("recover old|new");
                        int target=CampaignPlan.difficulty(a[1].equals("old")?e:e+1);difficulty.apply(target);
                        if(!difficulty.matches(target))throw new IllegalStateException("profile mismatch");
                        if(a[1].equals("old"))ledger.abort(true);else ledger.confirm(e,true);
                    }else if(!difficulty.matches(ledger.difficulty()))throw new IllegalArgumentException("当前配置漂移，先核对并 reapply");fault=false;s.sendMessage("已恢复时代一致性。");}
                    case "monument"->monumentInstall(s,a);
                    case "admin-status"->{status(s);ledger.pending().ifPresent(d->s.sendMessage(d.toString()));s.sendMessage("verified="+verified+", armed="+armed+", fault="+fault+", era="+ledger.era());s.sendMessage(spawnBalance.status());}
                    case "resolve-donation"->{if(a.length!=3||!Set.of("debited","not-debited").contains(a[2]))throw new IllegalArgumentException("resolve-donation <tx> debited|not-debited");s.sendMessage("resolved="+ledger.resolveDonation(a[1],a[2].equals("debited")));}
                    case "resolve-claim"->{if(a.length!=4||!Set.of("delivered","not-delivered").contains(a[3]))throw new IllegalArgumentException("resolve-claim <receipt> <UUID> delivered|not-delivered");s.sendMessage("resolved="+ledger.resolveClaim(a[1],a[2],a[3].equals("delivered")));}
                }return true;
            }
            if(op.equals("contributions")){if(a.length!=2)throw new IllegalArgumentException("/wq contributions <篇章1–16>");contributions(s,Integer.parseInt(a[1]));return true;}
            if(op.equals("history")&&a.length==2){history(s,Integer.parseInt(a[1])-1);return true;}
            if(!(s instanceof Player p)){status(s);return true;}
            switch(op){
                case "menu"->open(p,"menu",0);case "world"->open(p,"world",0);case "chapter"->{if(a.length!=2)throw new IllegalArgumentException("/wq chapter <1–16>");open(p,"chapter",Integer.parseInt(a[1]));}
                case "daily"->daily(p);case "next"->next(p);case "history"->open(p,"history",0);
                case "donate"->{if(a.length!=3)throw new IllegalArgumentException("/wq donate <目标编号> <数量>");donate(p,a[1],Integer.parseInt(a[2]));}
                case "report"->report(p,a.length>=2?a[1]:"");case "advance"->advance(p);
                case "claim"->{if(a.length==1)open(p,"claim",0);else claim(p,a[1]);}
                case "titles"->titles(p,a.length>=2?a[1]:"");
                default->status(s);
            }
        }catch(IllegalArgumentException ex){s.sendMessage("§c"+ex.getMessage());}catch(Exception ex){problem(ex);s.sendMessage("§c世界任务暂停，等待管理员核对。");}
        return true;
    }
    @FunctionalInterface interface MenuRunnable{void run()throws Exception;}
    /** Business transaction fault isolator: restores original 0.6.2 problem() halt on donate/claim/advance failures. */
    static boolean runCampaignTx(Player p,MenuRunnable task,java.util.function.Consumer<Exception> onProblem){
        try{task.run();return true;}
        catch(IllegalArgumentException ex){p.sendMessage("§c"+ex.getMessage());return true;}
        catch(Exception ex){onProblem.accept(ex);p.closeInventory();p.sendMessage("§c世界任务暂停，等待管理员核对。");return false;}
    }
    /** Region fault domain isolator: region exceptions NEVER invoke CampaignLedger problem() or pause main world quests. */
    private <T> T runRegionIsolated(String op,java.util.function.Supplier<T> task,T fallback){
        try{return task.get();}
        catch(RuntimeException|LinkageError ex){getLogger().log(Level.WARNING,"Region subsystem error isolated in "+op+" (main campaign unaffected)",ex);return fallback;}
    }
    static boolean runRegionCommandIsolated(CommandSender sender,java.util.function.BooleanSupplier task,java.util.logging.Logger log){
        try{return task.getAsBoolean();}
        catch(IllegalArgumentException ex){sender.sendMessage("§c"+ex.getMessage());return true;}
        catch(RuntimeException|LinkageError ex){if(log!=null)log.log(Level.WARNING,"Region command error isolated (main campaign unaffected)",ex);sender.sendMessage("§e区域复兴功能暂时不可用（主线世界任务与设施保护不受影响）。");return true;}
    }
    @EventHandler(priority=EventPriority.HIGHEST)
    public void menuClick(InventoryClickEvent e){if(handbook!=null)handbook.onInventoryClick(e);}
    @EventHandler(priority=EventPriority.HIGHEST)
    public void menuDrag(InventoryDragEvent e){if(handbook!=null)handbook.onInventoryDrag(e);}
    static List<String> completeWqFirstArg(boolean isConsole,boolean canUseMenu,boolean activitiesReady,boolean regionsReady,boolean rewardsReady,boolean defenseReady,String prefix){
        String p=prefix==null?"":prefix.toLowerCase(Locale.ROOT);
        var opts=new ArrayList<String>();
        if(isConsole||canUseMenu)opts.add("menu");
        opts.addAll(List.of("world","chapter","status","next","daily","donate","report","advance","claim","history","contributions","titles"));
        if(isConsole||activitiesReady)opts.add("activities");
        if(isConsole||regionsReady){opts.add("regions");opts.add("region");}
        if(isConsole||rewardsReady)opts.add("rewards");
        if(defenseReady)opts.add("defense");
        if(isConsole)opts.addAll(List.of("setup","pause","resume","reapply","recover","admin-status","resolve-donation","resolve-claim","monument","season"));
        return opts.stream().filter(x->x.startsWith(p)).toList();
    }
    static List<String> completeWqSimpleArg(String sub,String prefix,List<String> availableClaims){
        String s=sub==null?"":sub.toLowerCase(Locale.ROOT);
        String p=prefix==null?"":prefix.toLowerCase(Locale.ROOT);
        return switch(s){
            case "claim"->(availableClaims==null?List.<String>of():availableClaims).stream().filter(x->x.toLowerCase(Locale.ROOT).startsWith(p)).toList();
            case "chapter","contributions"->java.util.stream.IntStream.rangeClosed(1,16).mapToObj(Integer::toString).filter(x->x.startsWith(p)).toList();
            case "titles"->List.of("1","2","3","4","none").stream().filter(x->x.startsWith(p)).toList();
            case "history"->List.of("1","2","3","4").stream().filter(x->x.startsWith(p)).toList();
            default->List.of();
        };
    }
    @Override public List<String> onTabComplete(CommandSender s,Command c,String alias,String[] a){
        if(seasonGateDecision!=null&&seasonGateDecision.isSeasonActive()){
            if(a!=null&&a.length>=2&&seasonLaterSupport!=null&&s instanceof Player lp&&seasonActivation.actorPolicy().allowsPlayerAction(lp.getUniqueId(),lp.isOp())){
                if("later".equalsIgnoreCase(a[0]))return seasonLaterSupport.laterComplete(s,a);
                if("later-elite".equalsIgnoreCase(a[0])&&laterCombatSupport!=null)return laterCombatSupport.eliteComplete(s,a);
                if("defense".equalsIgnoreCase(a[0])&&laterCombatSupport!=null&&laterCombatSupport.hasOpenLaterDefenseGoal())return laterCombatSupport.defenseComplete(s,a);
                if(a.length==2&&("donate".equalsIgnoreCase(a[0])||"deliver".equalsIgnoreCase(a[0]))&&seasonLaterSupport.hasOpenLaterDeliverGoal())return seasonLaterSupport.tabCompleteDonateGoals(a[1]);
                if(a.length==2&&("verify".equalsIgnoreCase(a[0])||"report".equalsIgnoreCase(a[0]))&&seasonLaterSupport.hasOpenLaterVerifyOrVisitGoal())return seasonLaterSupport.tabCompleteVerifyNodes().stream().filter(x->x.startsWith(a[1])).toList();
            }
            if(seasonActivation!=null&&seasonActivation.isProduction())return completeProductionCommand(s,c,a);
            if(c.getName().equalsIgnoreCase("menu")){
                if(seasonMenu==null)seasonMenu=createSeasonEntryMenu(nativeSeasonRewards!=null&&nativeSeasonRewards.isQaMutationsAuthorized());
                return seasonMenu.tab(s,a==null?new String[0]:a);
            }
            if(a==null)return List.of();
            boolean playerCanClaim=nativeSeasonRewards!=null&&nativeSeasonRewards.isQaMutationsAuthorized()
                    &&s instanceof Player p&&io.wasteland.progression.season.SeasonPluginGate.isQaMutationWhitelistedPlayer(p.getUniqueId());
            boolean playerCanC1=nativeEra1C1!=null&&playerCanClaim;
            if(a.length==1){
                var opts=new ArrayList<>(List.of("status","rewards","coupons"));
                if(playerCanClaim&&nativeTypedRewards!=null&&nativeTypedRewards.isLandRuntimeAvailable())opts.add("landstatus");
                if(playerCanClaim&&nativeTypedRewards!=null){if(nativeTypedRewards.isEraRankRewardsActive())opts.add("era-rank");if(nativeTypedRewards.isHonorsAvailable())opts.addAll(List.of("history","titles","contributions"));if(nativeTypedRewards.isTravelCouponsAvailable())opts.add("travel");if(nativeTypedRewards.isMountRecoveryAvailable())opts.add("mount");}
                if(playerCanClaim)opts.add("claim");
                if(playerCanC1)opts.addAll(List.of("next","donate","deliver","verify","report"));
                if(playerCanC1&&(seasonC8Support!=null||seasonC4Support!=null))opts.add("defense");
                if(playerCanC1&&seasonLaterSupport!=null&&seasonLaterSupport.isLaterChapterViewActive())opts.add("later");
                if(playerCanC1&&laterCombatSupport!=null&&laterCombatSupport.hasOpenEliteGoal())opts.add("later-elite");
                if(console(s))opts.add("season");
                return opts.stream().filter(x->x.startsWith(a[0].toLowerCase(Locale.ROOT))).toList();
            }
            if(a.length>=2&&a[0].equalsIgnoreCase("defense")&&playerCanC1){
                if(seasonC8Support!=null)return seasonC8Support.defenseComplete(s,a);
                return seasonC4Support!=null?seasonC4Support.complete(s,a):List.of();
            }
            if(a.length==2&&(a[0].equalsIgnoreCase("donate")||a[0].equalsIgnoreCase("deliver"))&&playerCanC1){
                if(seasonC8Support!=null&&seasonC8Support.hasOpenDonateGoal())
                    return seasonC8Support.tabCompleteDonateGoals(a[1]);
                return nativeEra1C1.tabCompleteDonateGoals(a[1]);
            }
            if(a.length==2&&a[0].equalsIgnoreCase("report")&&playerCanC1){
                if(seasonC8Support!=null&&completionSource.isChapterOpen(8))
                    return seasonC8Support.tabCompleteVerifyNodes().stream().filter(x->x.startsWith(a[1].toLowerCase(Locale.ROOT))).toList();
                return nativeEra1C1.tabCompleteReportNodes().stream().filter(x->x.startsWith(a[1].toLowerCase(Locale.ROOT))).toList();
            }
            if(a.length==2&&a[0].equalsIgnoreCase("verify")&&playerCanC1){
                if(seasonC8Support!=null&&completionSource.isChapterOpen(8))
                    return seasonC8Support.tabCompleteVerifyNodes().stream().filter(x->x.startsWith(a[1].toLowerCase(Locale.ROOT))).toList();
                return nativeEra1C1.tabCompleteVerifyNodes().stream().filter(x->x.startsWith(a[1].toLowerCase(Locale.ROOT))).toList();
            }
            if(a.length==2&&a[0].equalsIgnoreCase("claim")&&playerCanClaim&&rewardCatalog!=null&&s instanceof Player p){
                String pfx=a[1].toLowerCase(Locale.ROOT);
                return rewardCatalog.entriesForPlayer(p.getUniqueId()).stream()
                        .filter(e->e.payable()&&e.effectiveStatus()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE)
                        .map(io.wasteland.progression.season.UnifiedRewardCatalog.UnifiedRewardEntry::shortToken)
                        .filter(t->t.toLowerCase(Locale.ROOT).startsWith(pfx)).toList();
            }
            if(a.length==3&&a[0].equalsIgnoreCase("claim")&&playerCanClaim&&rewardCatalog!=null&&s instanceof Player p){
                var opt=rewardCatalog.findEntryByToken(a[1],p.getUniqueId());
                if(opt.isPresent()&&!opt.get().selectableChoices().isEmpty()){
                    String pfx=a[2].toLowerCase(Locale.ROOT);
                    return opt.get().selectableChoices().keySet().stream().filter(k->k.startsWith(pfx)).toList();
                }
                return List.of();
            }
            if(a.length==2&&a[0].equalsIgnoreCase("season")){
                if(console(s)){
                    var opts=new ArrayList<>(List.of("status","dry-run","pending"));
                    if(nativeSeasonRewards!=null&&nativeSeasonRewards.isQaMutationsAuthorized())opts.add("reconcile");
                    if(seasonC5Support!=null){opts.add("c5-open");opts.add("resolve-donation");} if(seasonC6Support!=null){opts.add("c6-open");opts.add("resolve-donation");} if(seasonC7Support!=null){opts.add("c7-open");opts.add("resolve-donation");opts.add("resolve-medical");} if(seasonC8Support!=null){opts.add("c8-open");opts.add("resolve-donation");}
                    return opts.stream().filter(x->x.startsWith(a[1].toLowerCase(Locale.ROOT))).toList();
                }
                return List.of("status").stream().filter(x->x.startsWith(a[1].toLowerCase(Locale.ROOT))).toList();
            }
            return List.of();
        }
        if(c.getName().equalsIgnoreCase("menu"))return handbook==null?List.of():handbook.tabCompleteMenu(s,a);
        if(a.length==1)return completeWqFirstArg(console(s),s.hasPermission(MenuPolicy.PERM_MENU),expansion!=null&&expansion.isAvailable(),regions!=null&&regions.isBusinessAvailable(),p2aRewards!=null&&p2aRewards.isReady(),defense!=null,a[0]);
        String sub=a[0].toLowerCase(Locale.ROOT);
        if(sub.equals("season"))return console(s)&&a.length==2?List.of("status","dry-run").stream().filter(x->x.startsWith(a[1].toLowerCase(Locale.ROOT))).toList():List.of();
        if(sub.equals("rewards")&&p2aRewards!=null){try{return p2aRewards.complete(s,a);}catch(RuntimeException ex){return List.of();}}
        if(sub.equals("defense")&&defense!=null)try{return defense.complete(s,a);}catch(RuntimeException ex){return List.of();}
        if(sub.equals("activities")&&expansion!=null)return expansion.complete(s,a);
        if(sub.equals("region")&&regions!=null)return runRegionIsolated("tabComplete",()->regions.tabComplete(s,a),List.of());
        if(a.length==2&&sub.equals("donate")){String p1=a[1].toLowerCase(Locale.ROOT);return plan.goals.values().stream().filter(g->g.donation()&&ledger.open(g)&&g.key().toLowerCase(Locale.ROOT).startsWith(p1)).map(CampaignPlan.Goal::key).toList();}
        if(a.length==3&&sub.equals("donate"))return List.of("16","64").stream().filter(x->x.startsWith(a[2])).toList();
        if(a.length==2&&Set.of("claim","chapter","contributions","titles","history").contains(sub))return completeWqSimpleArg(sub,a[1],s instanceof Player p?ledger.available(p.getUniqueId().toString()):List.of());
        return List.of();
    }
}
