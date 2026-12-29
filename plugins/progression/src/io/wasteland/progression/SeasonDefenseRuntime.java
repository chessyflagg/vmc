package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSpawnBudget;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.era2.Era2C8Models;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonActivationContext;
import io.wasteland.progression.later.LaterChapterModels.LaterSite;
import io.wasteland.progression.later.LaterCombatPolicy;
import io.wasteland.progression.season.SeasonDefensePolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonDefenseReceiptDispatcher;
import io.wasteland.progression.season.SeasonDefenseReceiptPort;
import io.wasteland.progression.season.SeasonPluginGate;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * Isolated small adapter layer for the P3 new-season native controlled defense.
 *
 * <p>It reuses the existing DefenseEvent one-second tick/spawn/lease/PDC mechanics and the
 * caller-owned, single real SpawnBalance instance (registered as RegionSpawnBudget). It never
 * constructs a second SpawnBalance, never opens ExpansionLedger/CampaignLedger/P2A, never calls
 * Expansion.completeDefense or writes an old daily reward pool. A success is only possible via
 * one SeasonDefenseReceipt handed to the pure season-3 port and explicitly acknowledged.</p>
 *
 * <p>Construction is blocked unless all QA gates pass: qa-season-defense-enabled AND
 * qa-season-active AND qa-season-mutations AND regular .P3-QA-ONLY marker AND port 25579 AND
 * loopback bind. Only non-OP whitelist identities (QA_P3_Warp1/2) may start/join or be counted
 * as participants.</p>
 */
final class SeasonDefenseRuntime {
    private final JavaPlugin plugin;
    private final DefenseEvent event;
    private final SpawnBalance budget;
    private final RegionQueryService regions;
    private final SeasonDefenseReceiptPort receiptPort;
    private final SeasonDefenseReceiptDispatcher dispatcher;
    private final String worldName;
    private final int chapterId;
    private final String chapterGoalId;
    private final String authorizedSiteId;
    private final String physicalRegionId;
    private final IntSupplier currentDifficulty;
    private final BooleanSupplier objectiveOpen;
    private final BooleanSupplier environmentSafe;
    private final boolean enabled;
    private final String disabledReason;
    private final boolean productionMode;
    private final SeasonActorPolicy actorPolicy;
    private boolean closed;
    private SeasonDefenseReceipt inFlightNativeReceipt;

    private SeasonDefenseRuntime(JavaPlugin plugin, String disabledReason) {
        this.plugin = plugin;
        this.event = null;
        this.budget = null;
        this.regions = null;
        this.receiptPort = null;
        this.dispatcher = null;
        this.worldName = null;
        this.chapterId = -1;
        this.chapterGoalId = null;
        this.authorizedSiteId = null;
        this.physicalRegionId = null;
        this.currentDifficulty = null;
        this.objectiveOpen = null;
        this.environmentSafe = null;
        this.enabled = false;
        this.disabledReason = disabledReason;
        this.productionMode = false;
        this.actorPolicy = null;
    }

    private SeasonDefenseRuntime(JavaPlugin plugin, xApocalypse xa, SpawnBalance budget, RegionQueryService regions,
                                 SeasonDefenseReceiptPort receiptPort, String worldName, int chapterId,
                                 String chapterGoalId, String authorizedSiteId, IntSupplier currentDifficulty,
                                 BooleanSupplier objectiveOpen, BooleanSupplier environmentSafe,
                                 boolean productionMode, SeasonActorPolicy actorPolicy) {
        this(plugin,xa,budget,regions,receiptPort,worldName,chapterId,chapterGoalId,authorizedSiteId,
                authorizedSiteId,currentDifficulty,objectiveOpen,environmentSafe,productionMode,actorPolicy);
    }
    private SeasonDefenseRuntime(JavaPlugin plugin, xApocalypse xa, SpawnBalance budget, RegionQueryService regions,
                                 SeasonDefenseReceiptPort receiptPort, String worldName, int chapterId,
                                 String chapterGoalId, String authorizedSiteId, String physicalRegionId,
                                 IntSupplier currentDifficulty, BooleanSupplier objectiveOpen,
                                 BooleanSupplier environmentSafe, boolean productionMode, SeasonActorPolicy actorPolicy) {
        this.plugin = plugin;
        this.budget = budget;
        this.regions = regions;
        this.receiptPort = receiptPort;
        this.dispatcher = new SeasonDefenseReceiptDispatcher(receiptPort);
        this.worldName = worldName;
        this.chapterId = chapterId;
        this.chapterGoalId = chapterGoalId;
        this.authorizedSiteId = authorizedSiteId;
        this.physicalRegionId = physicalRegionId;
        this.currentDifficulty = currentDifficulty;
        this.objectiveOpen = objectiveOpen;
        this.environmentSafe = environmentSafe;
        this.enabled = true;
        this.disabledReason = null;
        this.productionMode = productionMode;
        this.actorPolicy = actorPolicy;
        if (!siteAuthorized()) {
            plugin.getLogger().warning("SEASON_DEFENSE_SITE_UNAVAILABLE site=" + authorizedSiteId
                    + " reason=UNREGISTERED_NOT_READY_OR_NO_PROTECTED_PUBLIC_CORE; failing closed");
        }
        this.event = new DefenseEvent(
                plugin,
                xa,
                regions,
                budget,
                () -> safeBool(environmentSafe),
                this::available,
                this::siteAllowed,
                r -> this.chapterGoalId,
                this::eligiblePlayer,
                true,
                this::confirmCompletion,
                reason -> "§e新赛季主线防守结束：" + reason + "。本次不结算；15分钟后可重试。",
                key -> "§a主线据点防守成功，回执已确认。",
                "SEASON_DEFENSE_COMPLETE",
                "主线防守回执未确认"
        );
        plugin.getLogger().info("SEASON_DEFENSE_READY site=" + authorizedSiteId + " goal=" + chapterGoalId
                + " chapter=" + chapterId + " budget=" + budget.getClass().getSimpleName());
    }

    private static SeasonDefenseRuntime blocked(JavaPlugin plugin, String reason) {
        plugin.getLogger().info("SEASON_DEFENSE_BLOCKED reason=" + reason);
        return new SeasonDefenseRuntime(plugin, reason);
    }

    /**
     * Starts the isolated season defense adapter only when all explicit QA opt-in conditions hold.
     * The caller must pass the same SpawnBalance instance registered as RegionSpawnBudget and a
     * real RegionQueryService backed by an actually registered, authorized public-core site.
     */
    static SeasonDefenseRuntime tryStart(JavaPlugin plugin, xApocalypse xa, SpawnBalance budget,
                                         RegionQueryService regions, SeasonDefenseReceiptPort receiptPort,
                                         String worldName, int chapterId, String chapterGoalId,
                                         String authorizedSiteId, IntSupplier currentDifficulty,
                                         BooleanSupplier objectiveOpen, BooleanSupplier environmentSafe,
                                         boolean qaSeasonActive, boolean qaSeasonMutations,
                                         boolean qaSeasonDefense) {
        Objects.requireNonNull(plugin, "plugin");
        boolean authorized;
        try {
            authorized = SeasonPluginGate.isQaSeasonDefenseAuthorized(
                    plugin.getServer().getWorldContainer().toPath(),
                    plugin.getServer().getPort(),
                    plugin.getServer().getIp(),
                    qaSeasonActive,
                    qaSeasonMutations,
                    qaSeasonDefense);
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "QA_GATE_ERROR");
        }
        if (!authorized) return blocked(plugin, "QA_GATE_CLOSED");

        String goal = chapterGoalId == null ? "" : chapterGoalId.trim();
        if (!SeasonDefensePolicy.isDefenseGoalId(goal)) return blocked(plugin, "GOAL_ID_NOT_AUTHORIZED_DEFENSE");
        if (chapterId != 4) return blocked(plugin, "GOAL_CHAPTER_MISMATCH");
        String site = authorizedSiteId == null ? "" : authorizedSiteId.trim();
        if (site.isEmpty()) return blocked(plugin, "SITE_ID_MISSING");
        if (worldName == null || worldName.isBlank()) return blocked(plugin, "WORLD_MISSING");
        if (chapterId < 1 || chapterId > 16) return blocked(plugin, "CHAPTER_INVALID");
        if (xa == null || budget == null || regions == null || receiptPort == null) {
            return blocked(plugin, "NATIVE_SERVICE_UNAVAILABLE");
        }
        if (currentDifficulty == null || objectiveOpen == null || environmentSafe == null) {
            return blocked(plugin, "GATE_SUPPLIER_MISSING");
        }
        try {
            // Enforce the same singleton instances registered with Bukkit ServicesManager:
            // no proxy, no second budget, no detached region query snapshot.
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != budget || registeredRegions != regions) {
                return blocked(plugin, "SERVICES_NOT_SINGLETON_REGISTERED");
            }
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "SERVICE_LOOKUP_FAILED");
        }
        try {
            return new SeasonDefenseRuntime(plugin, xa, budget, regions, receiptPort, worldName, chapterId,
                    goal, site, currentDifficulty, objectiveOpen, environmentSafe, false, null);
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "START_FAILED_" + ex.getClass().getSimpleName());
        }
    }

    /**
     * P3-103 production factory. Same shared Singletons/fields/lease/receipt pipeline as the QA factory,
     * but authorized by an already-open production activation context (never by QA flags) and using the
     * production real-player policy. Callers must only invoke this once the real frozen C4 defense goal is open.
     */
    static SeasonDefenseRuntime tryStartProduction(JavaPlugin plugin, xApocalypse xa, SpawnBalance budget,
                                                   RegionQueryService regions, SeasonDefenseReceiptPort receiptPort,
                                                   String worldName, int chapterId, String chapterGoalId,
                                                   String authorizedSiteId, IntSupplier currentDifficulty,
                                                   BooleanSupplier objectiveOpen, BooleanSupplier environmentSafe,
                                                   SeasonActorPolicy actorPolicy) {
        Objects.requireNonNull(plugin, "plugin");
        if (actorPolicy == null) return blocked(plugin, "ACTOR_POLICY_MISSING");
        String goal = chapterGoalId == null ? "" : chapterGoalId.trim();
        if (!SeasonDefensePolicy.isDefenseGoalId(goal)) return blocked(plugin, "GOAL_ID_NOT_AUTHORIZED_DEFENSE");
        if (chapterId != 4) return blocked(plugin, "GOAL_CHAPTER_MISMATCH");
        String site = authorizedSiteId == null ? "" : authorizedSiteId.trim();
        if (site.isEmpty()) return blocked(plugin, "SITE_ID_MISSING");
        if (worldName == null || worldName.isBlank()) return blocked(plugin, "WORLD_MISSING");
        if (xa == null || budget == null || regions == null || receiptPort == null) {
            return blocked(plugin, "NATIVE_SERVICE_UNAVAILABLE");
        }
        if (currentDifficulty == null || objectiveOpen == null || environmentSafe == null) {
            return blocked(plugin, "GATE_SUPPLIER_MISSING");
        }
        try {
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != budget || registeredRegions != regions) {
                return blocked(plugin, "SERVICES_NOT_SINGLETON_REGISTERED");
            }
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "SERVICE_LOOKUP_FAILED");
        }
        try {
            return new SeasonDefenseRuntime(plugin, xa, budget, regions, receiptPort, worldName, chapterId,
                    goal, site, currentDifficulty, objectiveOpen, environmentSafe, true, actorPolicy);
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "START_FAILED_" + ex.getClass().getSimpleName());
        }
    }

    /**
     * Explicit, additive C8 factory. It reuses the exact same SeasonDefenseRuntime/DefenseEvent/
     * RegionSpawnBudget lease implementation as C4; it does not add a second listener or a second
     * region/spawn service. Root must first close C4's own defense runtime and preserve the shared
     * regions/spawn/difficulty objects. C4's existing tryStart behaviour is untouched.
     */
    static boolean c8StartContract(int chapterId, String chapterGoalId, String authorizedSiteId,
                                   String worldName) {
        return chapterId == Era2C8Models.CHAPTER_ID
                && Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE.equals(chapterGoalId)
                && Era2C8Models.P1_REGION_ID.equals(authorizedSiteId)
                && Era2C8Models.REQUIRED_WORLD.equals(worldName);
    }

    /** P3-109 production C8 factory: same shared lease/receipt runtime, authorized by production context + actor policy. */
    static SeasonDefenseRuntime tryStartC8Production(JavaPlugin plugin, xApocalypse xa, SpawnBalance budget,
                                                     RegionQueryService regions, SeasonDefenseReceiptPort receiptPort,
                                                     String worldName, IntSupplier currentDifficulty,
                                                     BooleanSupplier objectiveOpen, BooleanSupplier environmentSafe,
                                                     SeasonActorPolicy actorPolicy) {
        Objects.requireNonNull(plugin, "plugin");
        if (actorPolicy == null) return blocked(plugin, "ACTOR_POLICY_MISSING");
        if (!c8StartContract(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                Era2C8Models.P1_REGION_ID, worldName)) {
            return blocked(plugin, "C8_GOAL_CHAPTER_SITE_CONTRACT_MISMATCH");
        }
        if (xa == null || budget == null || regions == null || receiptPort == null) {
            return blocked(plugin, "NATIVE_SERVICE_UNAVAILABLE");
        }
        if (currentDifficulty == null || objectiveOpen == null || environmentSafe == null) {
            return blocked(plugin, "GATE_SUPPLIER_MISSING");
        }
        try {
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != budget || registeredRegions != regions) {
                return blocked(plugin, "SERVICES_NOT_SINGLETON_REGISTERED");
            }
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "SERVICE_LOOKUP_FAILED");
        }
        try {
            return new SeasonDefenseRuntime(plugin, xa, budget, regions, receiptPort, worldName,
                    Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                    Era2C8Models.P1_REGION_ID, currentDifficulty, objectiveOpen, environmentSafe, true, actorPolicy);
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "START_FAILED_" + ex.getClass().getSimpleName());
        }
    }

    static SeasonDefenseRuntime tryStartC8(JavaPlugin plugin, xApocalypse xa, SpawnBalance budget,
                                           RegionQueryService regions, SeasonDefenseReceiptPort receiptPort,
                                           String worldName, IntSupplier currentDifficulty,
                                           BooleanSupplier objectiveOpen, BooleanSupplier environmentSafe,
                                           boolean qaSeasonActive, boolean qaSeasonMutations,
                                           boolean qaSeasonDefense) {
        Objects.requireNonNull(plugin, "plugin");
        boolean authorized;
        try {
            authorized = SeasonPluginGate.isQaSeasonDefenseAuthorized(
                    plugin.getServer().getWorldContainer().toPath(),
                    plugin.getServer().getPort(),
                    plugin.getServer().getIp(),
                    qaSeasonActive,
                    qaSeasonMutations,
                    qaSeasonDefense);
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "QA_GATE_ERROR");
        }
        if (!authorized) return blocked(plugin, "QA_GATE_CLOSED");
        if (!c8StartContract(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                Era2C8Models.P1_REGION_ID, worldName)) {
            return blocked(plugin, "C8_GOAL_CHAPTER_SITE_CONTRACT_MISMATCH");
        }
        if (xa == null || budget == null || regions == null || receiptPort == null) {
            return blocked(plugin, "NATIVE_SERVICE_UNAVAILABLE");
        }
        if (currentDifficulty == null || objectiveOpen == null || environmentSafe == null) {
            return blocked(plugin, "GATE_SUPPLIER_MISSING");
        }
        try {
            // Same singleton services as C4; never accept a proxy/second budget/second region query.
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != budget || registeredRegions != regions) {
                return blocked(plugin, "SERVICES_NOT_SINGLETON_REGISTERED");
            }
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "SERVICE_LOOKUP_FAILED");
        }
        try {
            return new SeasonDefenseRuntime(plugin, xa, budget, regions, receiptPort, worldName,
                    Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE,
                    Era2C8Models.P1_REGION_ID, currentDifficulty, objectiveOpen, environmentSafe, false, null);
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "START_FAILED_" + ex.getClass().getSimpleName());
        }
    }

    /**
     * Narrow contract for the frozen C13/C16 later-chapter controlled defense targets. The site id
     * is the frozen canonical siteRef (which must also be the registered public region id) and the
     * only accepted chapter/goal/site/world combinations come from {@link LaterCombatPolicy}.
     */
    static boolean laterStartContract(int chapterId, String chapterGoalId, String authorizedSiteId,
                                      String worldName) {
        LaterCombatPolicy.DefenseTarget target = LaterCombatPolicy.defenseTarget(chapterId, chapterGoalId);
        return target != null
                && target.siteRef().equals(authorizedSiteId)
                && target.world().equals(worldName);
    }

    /**
     * Explicit additive C13/C16 factory. It reuses the exact same SeasonDefenseRuntime/DefenseEvent/
     * RegionSpawnBudget lease implementation, the same QA gate and the same single registered
     * SpawnBalance/RegionQueryService singleton services as C4/C8; it never creates a second
     * listener framework, budget or region service. C4 tryStart and C8 tryStartC8 are untouched.
     */
    static SeasonDefenseRuntime tryStartLater(JavaPlugin plugin, xApocalypse xa, SpawnBalance budget,
                                              RegionQueryService regions, SeasonDefenseReceiptPort receiptPort,
                                              String worldName, int chapterId, String chapterGoalId,
                                              String authorizedSiteId, IntSupplier currentDifficulty,
                                              BooleanSupplier objectiveOpen, BooleanSupplier environmentSafe,
                                              boolean qaSeasonActive, boolean qaSeasonMutations,
                                              boolean qaSeasonDefense) {
        Objects.requireNonNull(plugin, "plugin");
        boolean authorized;
        try {
            authorized = SeasonPluginGate.isQaSeasonDefenseAuthorized(
                    plugin.getServer().getWorldContainer().toPath(),
                    plugin.getServer().getPort(),
                    plugin.getServer().getIp(),
                    qaSeasonActive,
                    qaSeasonMutations,
                    qaSeasonDefense);
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "QA_GATE_ERROR");
        }
        if (!authorized) return blocked(plugin, "QA_GATE_CLOSED");
        if (!laterStartContract(chapterId, chapterGoalId, authorizedSiteId, worldName)) {
            return blocked(plugin, "LATER_DEFENSE_GOAL_CHAPTER_SITE_CONTRACT_MISMATCH");
        }
        if (xa == null || budget == null || regions == null || receiptPort == null) {
            return blocked(plugin, "NATIVE_SERVICE_UNAVAILABLE");
        }
        if (currentDifficulty == null || objectiveOpen == null || environmentSafe == null) {
            return blocked(plugin, "GATE_SUPPLIER_MISSING");
        }
        try {
            // Same singleton services as C4/C8; never accept a proxy/second budget/second region query.
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != budget || registeredRegions != regions) {
                return blocked(plugin, "SERVICES_NOT_SINGLETON_REGISTERED");
            }
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "SERVICE_LOOKUP_FAILED");
        }
        try {
            return new SeasonDefenseRuntime(plugin, xa, budget, regions, receiptPort, worldName,
                    chapterId, chapterGoalId, authorizedSiteId, currentDifficulty, objectiveOpen, environmentSafe, false, null);
        } catch (RuntimeException | LinkageError ex) {
            return blocked(plugin, "START_FAILED_" + ex.getClass().getSimpleName());
        }
    }

    /** Actual public region may have a distinct lowercase id; immutable ledger receipt retains logical siteRef. */
    static SeasonDefenseRuntime tryStartLaterProduction(JavaPlugin plugin,xApocalypse xa,SpawnBalance budget,
            RegionQueryService regions,SeasonDefenseReceiptPort receiptPort,String worldName,int chapterId,
            String chapterGoalId,LaterSite frozenSite,String physicalRegionId,IntSupplier currentDifficulty,
            BooleanSupplier objectiveOpen,BooleanSupplier environmentSafe,SeasonActivationContext activation) {
        if(activation==null||!activation.isOpen()||!activation.isProduction()
                ||!plugin.getConfig().getBoolean("season-production-later-native",false)||!plugin.getConfig().getBoolean("season-production-later-combat-native",false)
                || !SeasonPluginGate.isProductionEnvironment(plugin.getServer().getWorldContainer().toPath(),
                     plugin.getDataFolder().toPath(),plugin.getServer().getPort()))
            return blocked(plugin,"PRODUCTION_GATE_CLOSED");
        if(frozenSite==null||physicalRegionId==null||!physicalRegionId.matches("[a-z0-9_]{1,48}")
                || !laterStartContract(chapterId,chapterGoalId,frozenSite.refId(),worldName)
                || !worldName.equals(frozenSite.worldName())||receiptPort==null||xa==null||budget==null||regions==null
                ||currentDifficulty==null||objectiveOpen==null||environmentSafe==null)
            return blocked(plugin,"PRODUCTION_LOGICAL_PHYSICAL_CONTRACT_MISMATCH");
        try{
            var manager=plugin.getServer().getServicesManager();
            if(manager.load(RegionSpawnBudget.class)!=budget||manager.load(RegionQueryService.class)!=regions)
                return blocked(plugin,"SERVICES_NOT_SINGLETON_REGISTERED");
            RegionSnapshot r=regions.getRegion(physicalRegionId).orElse(null);
            if(r==null||Math.abs(r.centerX()-Math.floor(frozenSite.x()))>1
                    ||Math.abs(r.centerY()-frozenSite.y())>2||Math.abs(r.centerZ()-Math.floor(frozenSite.z()))>1
                    || !worldName.equals(r.world())||!regions.isProtectedCoreChunk(worldName,r.centerX()>>4,r.centerZ()>>4)
                    || !r.publicVisible())return blocked(plugin,"PRODUCTION_PUBLIC_SITE_MISMATCH");
            return new SeasonDefenseRuntime(plugin,xa,budget,regions,receiptPort,worldName,chapterId,chapterGoalId,
                    frozenSite.refId(),physicalRegionId,currentDifficulty,objectiveOpen,environmentSafe,true,activation.actorPolicy());
        }catch(RuntimeException|LinkageError ex){return blocked(plugin,"START_FAILED_"+ex.getClass().getSimpleName());}
    }

    /** QA-only alias adapter: exact original gate and native services, with distinct validated physical region. */
    static SeasonDefenseRuntime tryStartLaterMappedQa(JavaPlugin plugin,xApocalypse xa,SpawnBalance budget,
            RegionQueryService regions,SeasonDefenseReceiptPort receiptPort,String worldName,int chapterId,
            String chapterGoalId,LaterSite frozenSite,String physicalRegionId,IntSupplier currentDifficulty,
            BooleanSupplier objectiveOpen,BooleanSupplier environmentSafe,boolean qaSeason,boolean qaMutation,boolean qaDefense){
        if(!SeasonPluginGate.isQaSeasonDefenseAuthorized(plugin.getServer().getWorldContainer().toPath(),
                plugin.getServer().getPort(),plugin.getServer().getIp(),qaSeason,qaMutation,qaDefense))
            return blocked(plugin,"QA_GATE_CLOSED");
        if(frozenSite==null||physicalRegionId==null||!physicalRegionId.matches("[a-z0-9_]{1,48}")
                || !laterStartContract(chapterId,chapterGoalId,frozenSite.refId(),worldName)
                || !worldName.equals(frozenSite.worldName())||receiptPort==null||xa==null||budget==null||regions==null
                ||currentDifficulty==null||objectiveOpen==null||environmentSafe==null)
            return blocked(plugin,"QA_LOGICAL_PHYSICAL_CONTRACT_MISMATCH");
        try{
            var manager=plugin.getServer().getServicesManager();
            if(manager.load(RegionSpawnBudget.class)!=budget||manager.load(RegionQueryService.class)!=regions)
                return blocked(plugin,"SERVICES_NOT_SINGLETON_REGISTERED");
            RegionSnapshot r=regions.getRegion(physicalRegionId).orElse(null);
            if(r==null||Math.abs(r.centerX()-Math.floor(frozenSite.x()))>1
                    ||Math.abs(r.centerY()-frozenSite.y())>2||Math.abs(r.centerZ()-Math.floor(frozenSite.z()))>1
                    || !worldName.equals(r.world())||!regions.isProtectedCoreChunk(worldName,r.centerX()>>4,r.centerZ()>>4)
                    || !r.publicVisible())return blocked(plugin,"QA_PUBLIC_SITE_MISMATCH");
            return new SeasonDefenseRuntime(plugin,xa,budget,regions,receiptPort,worldName,chapterId,chapterGoalId,
                    frozenSite.refId(),physicalRegionId,currentDifficulty,objectiveOpen,environmentSafe,false,null);
        }catch(RuntimeException|LinkageError ex){return blocked(plugin,"START_FAILED_"+ex.getClass().getSimpleName());}
    }
    boolean enabled() {
        return enabled;
    }

    String disabledReason() {
        return disabledReason;
    }

    boolean running() {
        return !closed && enabled && event != null && event.running();
    }

    boolean command(CommandSender sender, String[] args) {
        if (closed) {
            sender.sendMessage("§e新赛季主线防守已关闭。");
            return true;
        }
        if (!enabled || event == null) {
            sender.sendMessage(productionMode
                    ? "§e新赛季主线防守当前未启用（需真正目标开启、已配置公共核心与正式激活上下文）。"
                    : "§e新赛季主线防守未启用（需隔离QA显式opt-in、非OP白名单与已授权公共核心）。");
            return true;
        }
        if (!Bukkit.isPrimaryThread()) {
            sender.sendMessage("§e防守仅可在主线程执行。");
            return true;
        }
        try {
            if(args!=null&&args.length==3&&"start".equalsIgnoreCase(args[1])&&authorizedSiteId.equals(args[2])&&!authorizedSiteId.equals(physicalRegionId)){args=args.clone();args[2]=physicalRegionId;}
            return event.command(sender, args);
        } catch (RuntimeException | LinkageError ex) {
            closed = true;
            try {
                event.close(); // clear mobs + release the single regional lease without relying on messaging
            } catch (RuntimeException ignored) {
                // Fail closed below.
            }
            sender.sendMessage("§e防守暂不可用。");
            return true;
        }
    }

    List<String> complete(CommandSender sender, String[] args) {
        if (closed || !enabled || event == null || !Bukkit.isPrimaryThread()) return List.of();
        if (sender instanceof Player p && !eligiblePlayer(p)) return List.of();
        try {
            List<String> completions = event.complete(sender, args);
            if (completions == null || completions.isEmpty()) return List.of();
            if (args != null && args.length == 3 && "start".equalsIgnoreCase(args[1])) {
                return completions.stream().filter(physicalRegionId::equals).toList();
            }
            return completions;
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        if (event == null) return;
        try {
            event.close();
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("Season defense close failed: " + ex.getClass().getSimpleName());
        }
    }

    boolean isClosed() {
        return closed;
    }

    private boolean available() {
        if (closed || !enabled) return false;
        try {
            int difficulty = SeasonDefensePolicy.cappedDifficulty(currentDifficulty.getAsInt());
            boolean regionBusinessAvailable = regions != null && regions.isBusinessAvailable();
            boolean siteAuthorized = siteAuthorized();
            boolean budgetMatchesDifficulty = budget != null
                    && budget.era() == difficulty
                    && budget.runtimeMatches(difficulty);
            boolean objective = safeBool(objectiveOpen);
            boolean eventHealthy = event == null || (!event.isFailed() && !event.isClosed());
            return eventHealthy && SeasonDefensePolicy.admitted(
                    true,
                    regionBusinessAvailable,
                    siteAuthorized,
                    budgetMatchesDifficulty,
                    objective,
                    receiptPort != null,
                    Bukkit.isPrimaryThread());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean siteAuthorized() {
        try {
            if (regions == null) return false;
            java.util.Optional<RegionSnapshot> found = regions.getRegion(physicalRegionId);
            RegionSnapshot region = found == null ? null : found.orElse(null);
            if (region == null) return false;
            boolean protectedCore = regions.isProtectedCoreChunk(
                    region.world(), region.centerX() >> 4, region.centerZ() >> 4);
            return SeasonDefensePolicy.isAuthorizedSite(region, physicalRegionId, worldName, protectedCore);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean siteAllowed(RegionSnapshot region) {
        return enabled && region != null && physicalRegionId.equals(region.id()) && siteAuthorized();
    }

    private boolean eligiblePlayer(Player player) {
        if (player == null) return false;
        if (!productionMode) {
            return SeasonPluginGate.isQaSeasonDefensePlayerAllowed(player.getUniqueId(), player.isOp());
        }
        return actorPolicy != null
                && player.isOnline() && !player.isDead()
                && player.getGameMode() == GameMode.SURVIVAL
                && worldName != null && player.getWorld() != null && worldName.equals(player.getWorld().getName())
                && (chapterId<13||player.hasPermission("wasteland.later"))
                && actorPolicy.allowsPlayerAction(player.getUniqueId(), player.isOp());
    }

    private boolean confirmCompletion(DefenseEvent.Completion completion) {
        if (closed || !enabled || completion == null || completion.round() == null || completion.site() == null) return false;
        try {
            if (!physicalRegionId.equals(completion.site().id())) return false;
            if (!worldName.equals(completion.site().world())) return false;
            if (!siteAuthorized()) return false;
            if (!safeBool(objectiveOpen)) return false;
            if (!completion.round().complete()) return false;
            SeasonDefenseReceipt receipt = SeasonDefenseCompletions.build(
                    completion.eventId(),
                    chapterGoalId,
                    authorizedSiteId,
                    worldName,
                    completion.leaseId(),
                    completion.startedAtMs(),
                    completion.completedAtMs(),
                    completion.round(),
                    completion.coreBreached());
            // Receipt-token/time/participant/wave bounds are re-validated here against the strict
            // SeasonDefensePolicy contract before handing to the pure port (eventDedupKey retained).
            if (!SeasonDefensePolicy.isValidGoalToken(receipt.chapterGoalId())
                    || !SeasonDefensePolicy.isValidReceiptToken(receipt.siteId())
                    || !SeasonDefensePolicy.isValidReceiptToken(receipt.world())
                    || !SeasonDefensePolicy.isValidReceiptToken(receipt.leaseId())
                    || !SeasonDefensePolicy.isValidReceiptShape(receipt.participants().size(), receipt.waves(),
                            receipt.perWave(), receipt.startedAtMs(), receipt.completedAtMs())
                    || receipt.mobKills().size() > SeasonDefensePolicy.MAX_MOBS) {
                plugin.getLogger().warning("SEASON_DEFENSE_RECEIPT_REJECTED reason=CONTRACT_VIOLATION event=" + receipt.eventId());
                return false;
            }
            SeasonDefenseReceiptDispatcher.Outcome outcome;
            if (!Bukkit.isPrimaryThread() || inFlightNativeReceipt != null || budget.activeLease().isPresent()) return false;
            inFlightNativeReceipt = receipt;
            try { outcome = dispatcher.deliver(receipt); } finally { inFlightNativeReceipt = null; }
            plugin.getLogger().info("SEASON_DEFENSE_RECEIPT outcome=" + outcome
                    + " site=" + authorizedSiteId
                    + " event=" + completion.eventId()
                    + " total=" + receipt.mobKills().size());
            return outcome == SeasonDefenseReceiptDispatcher.Outcome.CONFIRMED;
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("SEASON_DEFENSE_RECEIPT_REJECTED reason=" + ex.getClass().getSimpleName());
            return false;
        }
    }

    /** Same-instance receipt only during the single synchronous callback after verified lease release. */
    boolean isAuthenticInFlightReceipt(SeasonDefenseReceipt receipt) {
        return enabled && !closed && Bukkit.isPrimaryThread() && receipt != null && receipt == inFlightNativeReceipt;
    }

    private static boolean safeBool(BooleanSupplier supplier) {
        if (supplier == null) return false;
        try {
            return supplier.getAsBoolean();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }
}

