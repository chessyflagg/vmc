package io.wasteland.progression;

import io.wasteland.progression.api.AccountEntitlementService;
import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.PlayerAccountView;
import io.wasteland.progression.season.AttachedBonusRewardCoordinator;
import io.wasteland.progression.season.EraRankRewardRuntime;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonLedger.PersistedChapterReceipt;
import io.wasteland.progression.season.SeasonLedger.SlimefunChoiceContext;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SeasonPluginGate;
import io.wasteland.progression.season.SeasonRuntimeFacade;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.DeliveryGateway;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.ClaimOutcome;
import io.wasteland.progression.season.P4WorldRewardPolicy;
import io.wasteland.progression.season.P4WorldRewardState;
import io.wasteland.progression.season.TechBoxClaimCoordinator;
import io.wasteland.progression.season.TechBoxRewardModels;
import io.wasteland.progression.season.TechBoxRewardModels.BoxLine;
import io.wasteland.progression.season.TypedChapterRewardModels;
import io.wasteland.progression.season.TypedChapterRewardModels.ClassifiedRewardPayload;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedChoiceReceipt;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedMementoReceipt;
import io.wasteland.progression.season.TypedChapterRewardModels.TierQualification;
import io.wasteland.progression.season.TypedMementoCatalog;
import io.wasteland.progression.season.TypedMementoCatalog.MementoSpec;
import io.wasteland.progression.season.TypedRewardCoordinator;
import io.wasteland.progression.season.TypedRewardCoordinator.ChoiceClaimOutcome;
import io.wasteland.progression.season.TypedRewardCoordinator.MaterialReconcileVerdict;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence.EvidenceLine;
import io.wasteland.progression.season.slimefun.SlimefunReadOnlyAdapter;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.DisplayState;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupVerdict;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.LineKind;
import io.wasteland.progression.travel.NativeTravelCouponService;
import io.wasteland.progression.travel.PublicRouteDirectory;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;
import java.util.logging.Level;

/**
 * P3-C3 QA-only native typed reward & account entitlement integration service.
 *
 * Security & correctness invariants:
 * - Opens single AccountEntitlementLedger ONLY when `qaTypedRewardsAuthorized == true` (zero file otherwise).
 * - Public Bukkit AccountEntitlementService is strictly read + consume-only (NO public grant!),
 *   guarded by main-thread, active opt-in gate, zero fault, and QA synthetic whitelist UUID.
 * - Only natively supported entitlements (`TPA_COOLDOWN_COUPON`) and validated vanilla Materials are
 *   claimable; `EXTRA_LAND_CHUNK`/`EXTRA_WARP_SLOT`/stubs are visibly pending and blocked from premature claim.
 * - Unified chapter grouping renders shared pool (`s-c<ch>`) + tier choice (`sc-c<ch>`) + guaranteed memento (`sm-c<ch>`)
 *   under a single chapter header with concise Chinese choice names and zero duplicate display.
 * - Enforces SURVIVAL + non-OP + online + whitelist + zero SeasonLedger/AccountLedger sticky fault on claims.
 * - Memento snapshot-change rollback checks return value & fault state; never tells player to retry on failed rollback.
 */
public final class NativeTypedRewardService implements AutoCloseable {
    private static final int MAX_ITEM_QUANTITY = 100_000;

    /** Entitlement kinds natively deliverable in P3-C3 (land/warp projection, pets, blindboxes remain visibly pending). */
    public static final Set<EntitlementKind> NATIVELY_SUPPORTED_ENTITLEMENTS = Set.of(
            EntitlementKind.TPA_COOLDOWN_COUPON, EntitlementKind.CAMP_RESET_COUPON, EntitlementKind.PUBLIC_ROUTE_COUPON, EntitlementKind.ERA_COORD_COUPON);
    static boolean p4NativeEntitlement(EntitlementKind kind){return NATIVELY_SUPPORTED_ENTITLEMENTS.contains(kind)||kind==EntitlementKind.MOUNT_RESCUE_COUPON;}

    private final JavaPlugin plugin;
    private final SeasonRuntimeFacade facade;
    private final AccountEntitlementLedger accountLedger; // null when !typedRewardsActive
    private final AccountEntitlementService entitlementService;
    private final boolean typedRewardsActive;
    private final boolean productionPlayers;
    private final SeasonActorPolicy actorPolicy;
    private final NamespacedKey mementoIdKey;
    private final NamespacedKey mementoReceiptKey;
    private final java.security.SecureRandom secureRandom = new java.security.SecureRandom();

    private NativeLandRewardService landRewards;
    private EraRankRewardRuntime eraRankRuntime;
    private NativeSeasonHonors honors;
    private NativeDailyCouponService dailyCoupons;
    private org.bukkit.scheduler.BukkitTask dailyCouponStartup;
    private Runnable eraRankCompletionListener;
    private NativeTravelCouponService travelCoupons;
    private NativeMountRewards mountRewards;
    private NativeMountRecovery mountRecovery;
    private final Path mountRecoveryFile;

    /** Same account ledger; never opens a second file/lock. Land faults stay in their own domain. */
    private boolean landModeAuthorized() {
        if (!productionPlayers) return NativeLandRewardService.authorized(plugin);
        return typedRewardsActive && facade.mode()==io.wasteland.progression.season.SeasonMode.SEASON_ACTIVE
                && facade.seasonLedger().isPresent()
                && plugin.getConfig().getBoolean("season-production-land-rewards",false)
                && plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_PRODUCTION_SEASON_ACTIVE,false)
                && !plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_ACTIVE,false)
                && SeasonPluginGate.isProductionEnvironment(plugin.getServer().getWorldContainer().toPath(),
                        plugin.getDataFolder().toPath(),plugin.getServer().getPort());
    }
    void startLandRewards() {
        if (!typedRewardsActive || accountLedger == null || landRewards != null
                || !landModeAuthorized()) return;
        try {
            landRewards = new NativeLandRewardService(plugin, facade.seasonLedger().orElseThrow(),
                    accountLedger, () -> fault == null && typedRewardsActive, this::landModeAuthorized, actorPolicy);
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Land] startup blocked: " + ex.getClass().getSimpleName());
        }
    }
    void landContribution(Player player) {
        try { if (landRewards != null) landRewards.contribution(player); }
        catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Land] contribution refresh pending; mainline unchanged: " + ex.getClass().getSimpleName());
        }
    }
    boolean isLandRuntimeAvailable() {
        return landRewards != null && fault == null && landModeAuthorized();
    }

    void landStatus(CommandSender sender, String[] args) {
        try {
            if (landRewards == null) sender.sendMessage("领地 QA 接线未启用或不可用（默认关闭）。");
            else landRewards.status(sender, args);
        } catch (RuntimeException | LinkageError ex) {
            sender.sendMessage("领地状态待核对，未确认原生有效额度；不会据此补发。");
        }
    }

    // ------------------------------------------------------------------ P3-120 era rank rewards / travel coupons (default OFF)

    private boolean eraRankModeAuthorized() {
        if (!typedRewardsActive || accountLedger == null || fault != null) return false;
        String key = productionPlayers ? "season-production-era-rank-rewards" : "qa-era-rank-rewards-enabled";
        return plugin.getConfig().getBoolean(key, false);
    }

    void startDailyCoupons(me.pikamug.quests.BukkitQuestsPlugin quests){
        if(!productionPlayers||!typedRewardsActive||accountLedger==null||dailyCoupons!=null||dailyCouponStartup!=null||!plugin.getConfig().getBoolean("season-production-daily-coupons-enabled",false))return;
        long start=plugin.getConfig().getLong("season-production-daily-coupons-start-ms",0L);
        if(start<=0){plugin.getLogger().warning("Daily coupons disabled: missing activation cutoff");return;}
        // Quests loads quest definitions after onEnable. Evaluate the authoritative catalog after it is ready, with bounded retry.
        final int[] attempts={0};
        dailyCouponStartup=Bukkit.getScheduler().runTaskTimer(plugin,()->{
            if(!plugin.isEnabled()||!typedRewardsActive||accountLedger.fault().isPresent()){cancelDailyCouponStartup();return;}
            if(quests.getLoadedQuests().stream().map(me.pikamug.quests.quests.Quest::getId).collect(java.util.stream.Collectors.toSet()).containsAll(NativeDailyCouponService.DAILY)){
                try{dailyCoupons=new NativeDailyCouponService(plugin,quests,accountLedger,actorPolicy,start);plugin.getLogger().info("P3 daily coupon native catalog ready (21 quests)");}catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("Native daily coupon unavailable: "+ex.getClass().getSimpleName());}
                cancelDailyCouponStartup();return;
            }
            if(++attempts[0]>=15){plugin.getLogger().warning("Native daily coupon catalog mismatch after 30s; disabled until next startup");cancelDailyCouponStartup();}
        },40L,40L);
    }
    boolean dailyCouponsReady(){return dailyCoupons!=null&&accountLedger!=null&&accountLedger.fault().isEmpty();}
    private void cancelDailyCouponStartup(){if(dailyCouponStartup!=null){dailyCouponStartup.cancel();dailyCouponStartup=null;}}

    public boolean isEraRankRewardsActive() {
        return eraRankRuntime != null && eraRankModeAuthorized();
    }

    /**
     * Default-off activation for era-rank coordinate coupon backfill. Call from plugin startup after
     * the typed service and account ledger exist. Recomputes from SeasonLedger; never accepts UUIDs.
     */
    public boolean startEraRankRewards() {
        if (eraRankRuntime != null) return true;
        if (!Bukkit.isPrimaryThread() || !eraRankModeAuthorized()) return false;
        Optional<SeasonLedger> sl = facade.seasonLedger();
        if (sl.isEmpty()) return false;
        try {
            eraRankRuntime = new EraRankRewardRuntime(sl.get(), accountLedger);
            eraRankCompletionListener = this::reconcileEraRankRewards;
            sl.get().addCompletionListener(eraRankCompletionListener);
            reconcileEraRankRewards();
            if(plugin.getConfig().getBoolean(productionPlayers?"season-production-honors-enabled":"qa-honors-enabled",false))try{honors=new NativeSeasonHonors(plugin,sl.get(),eraRankRuntime,actorPolicy,plugin.getDataFolder().toPath().resolve("campaign-v3.properties"));}catch(Exception|LinkageError ex){plugin.getLogger().warning("Native honors unavailable: "+ex.getClass().getSimpleName());}
            return true;
        } catch (RuntimeException | LinkageError ex) {
            if (eraRankRuntime != null && eraRankCompletionListener != null) {
                try { sl.get().removeCompletionListener(eraRankCompletionListener); } catch (RuntimeException ignored) {}
            }
            eraRankRuntime = null;
            eraRankCompletionListener = null;
            plugin.getLogger().warning("[P3-EraRank] startup blocked: " + ex.getClass().getSimpleName());
            return false;
        }
    }

    private void logEraRankReport(EraRankRewardRuntime.ReconcileReport report) {
        if (report == null) return;
        if (!report.applied().isEmpty()) {
            for(var award:report.applied()){Player p=Bukkit.getPlayer(award.player());if(p!=null){if(honors!=null)honors.refresh(p);refreshMountRewards(p);p.sendMessage("§a时代贡献奖励已到账。/wq history 查看纪念碑，/wq titles 选择称号，/menu travel 查看坐骑。");}}
            plugin.getLogger().info("[P3-EraRank] AUDIT ERA_RANK_APPLIED count=" + report.applied().size()
                    + " already=" + report.alreadyApplied().size());
        }
        if (!report.errors().isEmpty()) {
            plugin.getLogger().warning("[P3-EraRank] reconcile warnings: " + String.join("; ", report.errors()));
        }
    }

    /** Cold-start / post-confirm / post-completion idempotent reconcile. */
    public void reconcileEraRankRewards() {
        if (eraRankRuntime == null || !Bukkit.isPrimaryThread()) return;
        if (!typedRewardsActive || fault != null || accountLedger == null || !eraRankModeAuthorized()) return;
        try {
            logEraRankReport(eraRankRuntime.reconcile());
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-EraRank] reconcile isolated failure: " + ex.getClass().getSimpleName());
        }
    }

    /** Cheap tick hook (e.g. once per second): writes only when eligibility inputs changed. */
    public void tickEraRankRewards() {
        if (eraRankRuntime == null || !Bukkit.isPrimaryThread()) return;
        if (!typedRewardsActive || fault != null || accountLedger == null || !eraRankModeAuthorized()) return;
        try {
            logEraRankReport(eraRankRuntime.reconcileIfChanged());
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-EraRank] tick isolated failure: " + ex.getClass().getSimpleName());
        }
    }

    void handleHonors(Player p,String sub,String[] args){if(honors==null){p.sendMessage("§e当前荣誉入口未开放。");return;}String value=args.length>1?args[1]:"";switch(sub){case "titles"->honors.select(p,value);case "history"->honors.history(p,value);case "contributions"->{try{honors.contributions(p,Integer.parseInt(value));}catch(NumberFormatException e){p.sendMessage("§e用法：/wq contributions <1-16>");}}}}
    public boolean isHonorsAvailable(){return honors!=null;}
    void clearNicknameTitle(Player p){if(honors!=null)honors.clearTitle(p);}
    void refreshNicknameTitle(Player p){if(honors!=null)honors.refresh(p);}
    /** /wq era-rank: own-account query only; console aggregate is count-only with zero UUIDs. */
    public void handleEraRankCommand(CommandSender sender, String[] args) {
        if (eraRankRuntime == null) {
            sender.sendMessage("[P3-EraRank] 时代排名坐标券运行入口未启用（默认关闭）。");
            return;
        }
        if (!(sender instanceof Player player)) {
            if (args != null && args.length > 1) {
                sender.sendMessage("[P3-EraRank] 控制台仅支持脱敏汇总查看：wq era-rank（不查询个人明细）。");
                return;
            }
            for (String line : eraRankRuntime.consoleSummaryLines()) sender.sendMessage(line);
            return;
        }
        if (args != null && args.length > 1) {
            say(player, "仅允许查询本人时代排名奖励（/wq era-rank），禁止跨账号查询。", NamedTextColor.RED);
            return;
        }
        refreshMountRewards(player); if(mountRewards!=null)for(var a:eraRankRuntime.ownAwards(player.getUniqueId())){String label=mountRewards.rankDisplayName(a.eraNumber(),a.rank());if(!label.isEmpty())player.sendMessage(Component.text("时代 "+a.eraNumber()+" · 时代限定坐骑（排名额外发放，不占任选）："+label,NamedTextColor.GOLD).append(Component.text(" [马厩]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/ns storage"))));}
        for (String line : eraRankRuntime.ownStatusLines(player.getUniqueId())) {
            player.sendMessage(Component.text(line, NamedTextColor.WHITE));
        }
    }

    private boolean travelModeAuthorized() {
        if (!typedRewardsActive || accountLedger == null || fault != null) return false;
        String key = productionPlayers ? "season-production-travel-coupons" : "qa-travel-coupons-enabled";
        return plugin.getConfig().getBoolean(key, false);
    }

    public boolean isTravelCouponsAvailable() {
        return travelCoupons != null && travelCoupons.isActive();
    }

    /** Default-off travel coupon runtime with fail-closed empty public route directory. */
    boolean startVerifiedPublicTravel(NativeEra1C1Service nativeNpc){
        if(!travelModeAuthorized()||nativeNpc==null)return false;
        if(!productionPlayers)return startTravelCoupons();
        try{
            var sl=facade.seasonLedger().orElseThrow();
            var directory=new NativePublicRouteDirectory(plugin,accountLedger,actorPolicy,sl.activeSeasonId(),plugin.getConfig().getString("world","wasteland"));
            if(!startTravelCoupons(directory))return false;
            nativeNpc.bindPublicRouteDirectory(directory);
            return true;
        }catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("Public route initialization blocked: "+ex.getClass().getSimpleName());return false;}
    }
    public boolean startTravelCoupons() {
        return startTravelCoupons(PublicRouteDirectory.NONE);
    }

    /**
     * ROOT overload: pass an authoritative provider backed by opened public NPC stations +
     * per-player real first-visit evidence. Never pass a provider that trusts player-entered coords.
     */
    public boolean startTravelCoupons(PublicRouteDirectory routes) {
        if (travelCoupons != null) return true;
        if (!Bukkit.isPrimaryThread() || !travelModeAuthorized()) return false;
        try {
            String world = plugin.getConfig().getString("world", "wasteland");
            travelCoupons = new NativeTravelCouponService(
                    plugin,
                    entitlementService,
                    () -> plugin.isEnabled() && typedRewardsActive && fault == null
                            && accountLedger != null && accountLedger.fault().isEmpty() && travelModeAuthorized(),
                    world,
                    routes == null ? PublicRouteDirectory.NONE : routes);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            travelCoupons = null;
            plugin.getLogger().warning("[P3-Travel] startup blocked: " + ex.getClass().getSimpleName());
            return false;
        }
    }

    /** /wq travel coord|route ... delegate. */
    List<io.wasteland.progression.travel.PublicRouteDirectory.RouteStatus> handbookRoutes(UUID id){
        return travelCoupons==null?List.of():travelCoupons.handbookRoutes(id);
    }
    Map<AccountEntitlementLedger.EntitlementKind,Long> handbookBalances(UUID id){
        return accountLedger==null?Map.of():accountLedger.playerView(id).availableBalances();
    }
    record HandbookTitle(int id,String name,boolean owned,boolean selected){}
    List<HandbookTitle> handbookTitles(Player p){
        if(honors==null)return List.of();
        var own=honors.titles(p.getUniqueId());int selected=honors.selectedId(p);
        List<HandbookTitle> result=new ArrayList<>();
        for(int i=1;i<=4;i++)result.add(new HandbookTitle(i,honors.titleName(i),own.contains(i),selected==i));
        for(var h:honors.chapterHonors.values())result.add(new HandbookTitle(h.id(),h.title(),own.contains(h.id()),selected==h.id()));
        return List.copyOf(result);
    }
    public void handleTravelCommand(CommandSender sender, String[] args) {
        if (travelCoupons == null) {
            sender.sendMessage("[P3-Travel] 传送券使用入口未启用（默认关闭）。");
            return;
        }
        travelCoupons.handleCommand(sender, args);
    }

    private boolean claiming;
    private String fault;

    /** Existing QA-compatible constructor: exact qa-typed-rewards gate + synthetic whitelist. */
    public NativeTypedRewardService(
            JavaPlugin plugin,
            SeasonRuntimeFacade facade,
            Path dataDir,
            boolean qaTypedRewardsAuthorized) throws Exception {
        this(plugin, facade, dataDir, qaTypedRewardsAuthorized, false, SeasonActorPolicy.qaOnly());
    }

    /**
     * P3-103 explicit policy constructor. QA passes the old constructor; the production composition root
     * passes typedRewardsActive=true, productionPlayers=true and the production real-player actor policy.
     */
    public NativeTypedRewardService(
            JavaPlugin plugin,
            SeasonRuntimeFacade facade,
            Path dataDir,
            boolean typedRewardsActive,
            boolean productionPlayers,
            SeasonActorPolicy actorPolicy) throws Exception {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.mountRecoveryFile = dataDir.resolve("p3-mount-recovery.ledger");
        this.facade = Objects.requireNonNull(facade, "facade");
        this.typedRewardsActive = typedRewardsActive;
        this.productionPlayers = productionPlayers;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.mementoIdKey = new NamespacedKey(plugin, "memento_id");
        this.mementoReceiptKey = new NamespacedKey(plugin, "memento_receipt");
        this.accountLedger = typedRewardsActive
                ? AccountEntitlementLedger.openOrCreate(dataDir.resolve(AccountEntitlementLedger.DEFAULT_FILENAME))
                : null;
        this.entitlementService = AccountEntitlementService.backedBy(
                this.accountLedger,
                id -> {
                    if (!productionPlayers) return this.actorPolicy.allowsPlayerAction(id, false);
                    Player online = Bukkit.getPlayer(id);
                    return online != null && online.isOnline() && online.getGameMode() == GameMode.SURVIVAL
                            && this.actorPolicy.allowsPlayerAction(id, online.isOp());
                },
                () -> Bukkit.isPrimaryThread() && this.typedRewardsActive && this.fault == null);
    }

    /** Historical QA accessor: true only for the QA-authorized (non-production) instance. */
    public boolean isQaTypedRewardsAuthorized() { return typedRewardsActive && !productionPlayers; }
    public boolean isTypedRewardsActive() { return typedRewardsActive; }
    public AccountEntitlementService entitlementService() { return entitlementService; }
    /**
     * P3-E integration seam: the SAME account ledger instance owned by this service (never a second
     * file/lock, never a public grant API). Returns null whenever typed rewards are inactive.
     */
    AccountEntitlementLedger accountLedgerForLoopRewards() { return typedRewardsActive ? accountLedger : null; }
    public Optional<String> fault() { return Optional.ofNullable(fault); }

    /** Returns true if token targets a typed chapter choice (`sc-c<ch>`), memento (`sm-c<ch>`) or attached bonus (`sb-c<ch>`). */
    public static boolean isTypedClaimToken(String token) {
        if (token == null) return false;
        String lower = token.trim().toLowerCase(Locale.ROOT);
        return lower.matches("(sc|sm|sb|pa|pr|pt)-c([1-9]|1[0-6])");
    }

    /**
     * Pure-Java + native-injectable check whether a classified choice payload is genuinely deliverable
     * in P3-C3 (blocks unresolved stubs, unsupported land/warp/other entitlements, and invalid materials).
     */
    private boolean rewardEntitlementsLive(ClassifiedRewardPayload payload){
        if(payload==null)return false;
        for(var k:payload.accountEntitlements().keySet()){
            if((k==EntitlementKind.PUBLIC_ROUTE_COUPON||k==EntitlementKind.ERA_COORD_COUPON)&&!isTravelCouponsAvailable())return false;
            if(k==EntitlementKind.CAMP_RESET_COUPON){var g=Bukkit.getPluginManager().getPlugin("WastelandTPGuard");if(g==null||!g.isEnabled()||!g.getPluginMeta().getVersion().equals("1.2.0-p3-camp-coupon-candidate"))return false;}
            if(k==EntitlementKind.MOUNT_RESCUE_COUPON&&!isMountRecoveryAvailable())return false;
        }
        return true;
    }
    public static boolean isNativelyDeliverableChoice(
            ClassifiedRewardPayload payload, Predicate<String> materialValidator) {
        if (payload == null) return false;
        if (payload.hasUnresolvedStubs()) return false;
        if (!payload.hasVanillaMaterials() && !payload.hasAccountEntitlements()
                && !payload.hasDisplayMementos()) return false;
        for (EntitlementKind k : payload.accountEntitlements().keySet()) {
            if (!NATIVELY_SUPPORTED_ENTITLEMENTS.contains(k)) return false;
        }
        Predicate<String> matCheck = materialValidator != null
                ? materialValidator
                : NativeSeasonRewardService::isKnownNonLegacyNonAirMaterial;
        for (String mat : payload.vanillaMaterials().keySet()) {
            if (!matCheck.test(mat)) return false;
        }
        for (var e : payload.displayMementos().entrySet()) {
            if (!TypedMementoCatalog.isChoiceDisplayMementoId(e.getKey())
                    || e.getValue() == null || e.getValue() != 1) return false;
        }
        return true;
    }

    /** Generated from reward-draft-review.json theme labels; old IDs remain backward-compatible. */
    public static String choiceDisplayNameZh(String choiceId) {
        if (choiceId == null) return "";
        return switch (choiceId) {
            case "c1_10_light" -> "基地建设与研发";
            case "c1_10_patrol" -> "巡防套装";
            case "c1_10_survival" -> "开荒与驯马";
            case "c1_35_builder" -> "开拓者珍藏与筑营";
            case "c1_35_camp" -> "营地与废土战马备装";
            case "c1_35_patrol" -> "营地护卫战备";
            case "c1_35_tool" -> "已研究便携工具与采矿";
            case "c10_10_logistics" -> "物流构件";
            case "c10_10_store" -> "储仓建设";
            case "c10_10_support" -> "自动化收藏与研发";
            case "c10_35_box" -> "时代III科技抽选";
            case "c10_35_guard" -> "生产基地护卫";
            case "c10_35_network" -> "已研究网络能源组件";
            case "c10_35_stock" -> "物流设施与发展基金";
            case "c11_10_expedition" -> "矿井应急医疗";
            case "c11_10_supply" -> "深层矿井补给";
            case "c11_10_tool" -> "矿工钻石工具";
            case "c11_35_bow" -> "远征射手装备";
            case "c11_35_seeker" -> "深层精工探索";
            case "c11_35_stock" -> "远征保底与应急撤离";
            case "c11_35_trophy" -> "寒霜核心收藏与钻石储备";
            case "c12_10_fleet" -> "航行救援与船队收藏";
            case "c12_10_med" -> "船队前线医疗";
            case "c12_10_supply" -> "救援后勤";
            case "c12_35_med" -> "高值救援物资";
            case "c12_35_route" -> "船队远征与海洋收藏";
            case "c12_35_stock" -> "重建与运输驮兽";
            case "c12_35_tool" -> "船队钻石维修工具";
            case "c13_10_build" -> "维护建设与电网收藏";
            case "c13_10_grid" -> "电网备料";
            case "c13_10_study" -> "科研追赶";
            case "c13_35_capacitor" -> "已研究高阶储能";
            case "c13_35_crisis" -> "危机演练应急战备";
            case "c13_35_parts" -> "已研究能源连接与结构件";
            case "c13_35_stock" -> "电网重建大储备";
            case "c14_10_lab" -> "实验室资源与科研收藏";
            case "c14_10_recovery" -> "救援恢复";
            case "c14_10_study" -> "科研补给";
            case "c14_35_box" -> "时代IV科技抽选";
            case "c14_35_cooling" -> "已研究科研冷却组件";
            case "c14_35_med" -> "高级医疗大储备";
            case "c14_35_warp" -> "科研远征坐标与营地权益";
            case "c15_10_expedition" -> "远征安全";
            case "c15_10_supply" -> "远征后勤";
            case "c15_10_tool" -> "勘测工具与远征收藏";
            case "c15_35_bow" -> "远征重装骑射";
            case "c15_35_parts" -> "已研究稀有科技材料";
            case "c15_35_route" -> "联合远征撤离补给";
            case "c15_35_stock" -> "长期远征储备";
            case "c16_10_beacon" -> "黎明纪念建筑";
            case "c16_10_finale" -> "决战支援装备";
            case "c16_10_recovery" -> "晚入者追赶";
            case "c16_35_crown" -> "黎明冠冕收藏";
            case "c16_35_engineering" -> "已研究高阶工程";
            case "c16_35_stock" -> "重建发展与交通权益";
            case "c16_35_tool" -> "终局钻石套装";
            case "c2_10_compost" -> "基地仓储升级";
            case "c2_10_farm" -> "农业种植与育种";
            case "c2_10_food" -> "粮仓厨师珍藏与食品";
            case "c2_35_camp" -> "基地迁建与建设资源";
            case "c2_35_harvest" -> "农业与科研成长";
            case "c2_35_kitchen" -> "大型厨房与应急储备";
            case "c2_35_store" -> "驮运与仓储";
            case "c3_10_food" -> "救援与恢复";
            case "c3_10_med" -> "战地急救补给";
            case "c3_10_shelter" -> "救援宿营与医官收藏";
            case "c3_35_firstaid" -> "已研究急救与研发";
            case "c3_35_gear" -> "战场防护装备";
            case "c3_35_guard" -> "救援护卫与紧急交通";
            case "c3_35_medkit" -> "医疗大储备";
            case "c4_10_field" -> "野外救援与坐标交通";
            case "c4_10_light" -> "灯塔建设与无线电纪念";
            case "c4_10_repair" -> "中继工程原料";
            case "c4_35_camp" -> "长期便利与骑行装备";
            case "c4_35_patrol" -> "应急站防套装";
            case "c4_35_relay" -> "中继建设与工业准备";
            case "c4_35_tools" -> "现场精工工具箱";
            case "c5_10_furnace" -> "工坊燃料与效率";
            case "c5_10_parts" -> "初级工业原料";
            case "c5_10_supply" -> "矿工补给与工坊收藏";
            case "c5_35_camp" -> "工坊迁建与驮运";
            case "c5_35_miner" -> "精工开采装备";
            case "c5_35_parts" -> "已研究高实用科技备件";
            case "c5_35_storage" -> "已研究储能设备";
            case "c6_10_grid" -> "电网组件原料";
            case "c6_10_light" -> "工程灯光";
            case "c6_10_power" -> "应急能源原料";
            case "c6_35_box" -> "可审计科技抽选";
            case "c6_35_solar" -> "已解锁新能源设备";
            case "c6_35_stock" -> "工业工程大储备";
            case "c6_35_trophy" -> "电网结晶收藏与发展资源";
            case "c7_10_food" -> "医疗后勤与绷带柜收藏";
            case "c7_10_med" -> "医疗补给";
            case "c7_10_tool" -> "工匠工具升级";
            case "c7_35_gear" -> "防护骑士套装";
            case "c7_35_med" -> "救援药材大储备";
            case "c7_35_tool" -> "已研究便携工具与研发";
            case "c7_35_warp" -> "应急坐标与营地迁建";
            case "c8_10_repair" -> "中继维修储备";
            case "c8_10_route" -> "船队航行与罗盘收藏";
            case "c8_10_supply" -> "运输补给";
            case "c8_35_escort" -> "航线护卫装备";
            case "c8_35_parts" -> "已研究电气备件";
            case "c8_35_route" -> "航线开拓者装备";
            case "c8_35_stock" -> "远征驮运与资源";
            case "c9_10_fuel" -> "生产燃料与工坊珍藏";
            case "c9_10_industry" -> "工业原料";
            case "c9_10_study" -> "研发补给";
            case "c9_35_machine" -> "已研究生产设备";
            case "c9_35_parts" -> "已研究稀缺科技组件";
            case "c9_35_stock" -> "发展追赶储备";
            case "c9_35_tool" -> "钻石工匠工具";
            case "c1_t10_tpa" -> "TPA券档";
            case "c1_t10_light" -> "照明补给";
            case "c1_t10_food" -> "食物补给";
            case "c1_t35_tpa" -> "高档TPA券";
            case "c1_t35_patrol" -> "巡防装备";
            case "c1_t35_builder" -> "建设照明包";
            case "c2_t10_tpa" -> "TPA券档";
            case "c2_t10_farm" -> "农耕补给";
            case "c2_t10_food" -> "口粮补给";
            case "c2_t35_tpa" -> "高档TPA券";
            case "c2_t35_eng" -> "仓储工程包";
            case "c2_t35_harvest" -> "丰收补给包";
            case "c3_t10_tpa" -> "TPA券档";
            case "c3_t10_med" -> "医护备料";
            case "c3_t35_tpa" -> "高档TPA券";
            case "c3_t35_guard" -> "护卫补给";
            case "c3_t35_medkit" -> "战地药剂包";
            case "c4_t10_tpa" -> "TPA券档";
            case "c4_t10_light" -> "信号照明包";
            case "c4_t35_tpa" -> "高档TPA券";
            case "c4_t35_eng" -> "中继工程包";
            case "c4_t35_relay" -> "红石中继包";
            default -> choiceId;
        };
    }

    /** Human Chinese label for the selected frozen technology box ID. */
    public static String techBoxDisplayNameZh(String boxId) {
        if (boxId == null) return "";
        return switch (boxId) {
            case "TECH_BOX_ERA2" -> "时代II科技盲盒";
            case "TECH_BOX_ERA3" -> "时代III科技盲盒";
            case "TECH_BOX_ERA4" -> "时代IV科技盲盒";
            default -> boxId;
        };
    }

    // ------------------------------------------------------------------ Unified chapter grouping UI (pool + choice + memento)

    private void reconcileMountRewards(Player player, SeasonLedger sl) {
        if (!typedRewardsActive || fault != null || sl.fault().isPresent() || !Bukkit.isPrimaryThread()
                || !player.isOnline() || player.getGameMode()!=GameMode.SURVIVAL || player.isOp()
                || !actorPolicy.allowsPlayerAction(player.getUniqueId(), player.isOp())
                || !plugin.getConfig().getBoolean(productionPlayers?"season-production-mount-rewards":"qa-mount-rewards-enabled",false)
                || !Bukkit.getPluginManager().isPluginEnabled("NobleSteeds")) return;
        try {
            if(mountRewards==null)mountRewards=new NativeMountRewards(plugin);
            mountRewards.reconcile(player, sl, eraRankRuntime != null && eraRankModeAuthorized() ? eraRankRuntime : null);
            if(mountRecovery==null && mountRecoveryGate()){
                mountRecovery=new NativeMountRecovery(plugin,mountRecoveryFile,mountRewards,()->facade.seasonLedger().orElse(null),
                        ()->eraRankRuntime!=null&&eraRankModeAuthorized()?eraRankRuntime:null,accountLedger,actorPolicy,this::safeMountRecoveryLocation,true);
                mountRewards.attachRecovery(mountRecovery);
            }
            if(isMountRecoveryAvailable())for(int chapter:List.of(1,5,8,11,12,15))if(mountRecovery.issueChapterRescueVoucher(sl,player.getUniqueId(),chapter,true))player.sendMessage("§a第"+chapter+"章附赠坐骑救援券 ×1 已入账。");
        } catch(Exception|LinkageError e){plugin.getLogger().warning("[P3Mount] optional bridge unavailable: "+e.getClass().getSimpleName());}
    }
    private boolean mountRecoveryGate(){
        var perm=Bukkit.getPluginManager().getPermission("noblesteeds.revive");
        var nativePlugin=Bukkit.getPluginManager().getPlugin("NobleSteeds");
        if(!(nativePlugin instanceof JavaPlugin noble)||!nativePlugin.isEnabled()||!noble.getConfig().getBoolean("horse-management.revive.enabled",false)||noble.getConfig().getBoolean("horse-management.revive.cost.enabled",false))return false;
        return typedRewardsActive&&fault==null&&accountLedger!=null&&accountLedger.fault().isEmpty()
                &&plugin.getConfig().getBoolean(productionPlayers?"season-production-mount-recovery":"qa-mount-recovery-enabled",false)
                &&Bukkit.getPluginManager().isPluginEnabled("NobleSteeds")&&perm!=null&&perm.getDefault()==org.bukkit.permissions.PermissionDefault.FALSE;
    }
    boolean isMountRecoveryAvailable(){return mountRecovery!=null&&mountRecovery.isEnabled()&&mountRecoveryGate();}
    private boolean safeMountRecoveryLocation(Player p){
        if(p==null||!p.isOnline()||p.isDead()||p.getGameMode()!=GameMode.SURVIVAL||p.isOp()||!plugin.getConfig().getString("world","wasteland").equals(p.getWorld().getName()))return false;
        var l=p.getLocation();
        if(l.distanceSquared(new org.bukkit.Location(p.getWorld(),13,72,12))<=100.0)return true;
        try{var api=org.ayosynk.landClaimPlugin.api.LandClaimAPI.getInstance();if(api==null)return false;
            var profile=api.getClaimAt(p.getWorld().getName(),l.getBlockX()>>4,l.getBlockZ()>>4);
            return profile!=null&&!profile.isAdminClaim()&&p.getUniqueId().equals(profile.getOwnerId());
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    void handleMountCommand(CommandSender s,String[] a){
        if(s instanceof Player p)refreshMountRewards(p);
        if(isMountRecoveryAvailable())mountRecovery.handleMountCommand(s,a);
        else s.sendMessage("§e坐骑疗养暂不可用，请稍后再试。");
    }
    List<String> mountComplete(CommandSender s,String[] a){return isMountRecoveryAvailable()?mountRecovery.tabComplete(s,a):List.of();}
    /** Material receipt must be DONE; account ledger grant idempotence provides crash recovery. */
    void reconcileOptionalBountyCoupons(Player p){
        if(p==null||!p.isOnline()||p.isDead()||p.isOp()||p.getGameMode()!=GameMode.SURVIVAL||!typedRewardsActive||accountLedger==null||accountLedger.fault().isPresent()
                ||!actorPolicy.allowsPlayerAction(p.getUniqueId(),p.isOp())||!isTravelCouponsAvailable())return;
        var sl=facade.seasonLedger().orElse(null);if(sl==null||sl.fault().isPresent())return;
        try{
            for(var r:sl.allOptionalBounties()){
                if(!r.player().equals(p.getUniqueId())||r.status()!=ReceiptStatus.DONE||r.routeCoupons()<=0)continue;
                String source=sl.activeSeasonId()+":bounty-v1:c"+r.chapter()+":"+r.player();
                var grants=Map.of(EntitlementKind.PUBLIC_ROUTE_COUPON,r.routeCoupons());
                if(accountLedger.hasAppliedGrant(source,r.player(),grants))continue;
                accountLedger.grantFromVerifiedReceipt(source,r.player(),grants);
                if(accountLedger.hasAppliedGrant(source,r.player(),grants))p.sendMessage("§a额外悬赏附赠航线券 ×"+r.routeCoupons()+" 已入账。");
            }
        }catch(RuntimeException ex){plugin.getLogger().warning("[P3-Optional] coupon recovery pending: "+ex.getClass().getSimpleName());}
    }
    void refreshMountRewards(Player player) { facade.seasonLedger().ifPresent(sl -> reconcileMountRewards(player, sl)); }
    public void sendChapterTypedRewardsSection(Player player) {
        sendChapterTypedRewardsSection(player,false);
    }
    void sendChapterTypedRewardsSection(Player player,boolean pendingOnly){
        Objects.requireNonNull(player, "player");
        Optional<SeasonLedger> slOpt = facade.seasonLedger();
        if (slOpt.isEmpty()) return;
        SeasonLedger sl = slOpt.get();
        UUID uid = player.getUniqueId();

        if(honors!=null)honors.refresh(player);
        reconcileMountRewards(player, sl);
        Map<Integer, PersistedChapterReceipt> poolsByCh = new TreeMap<>();
        for (var r : sl.allPersistedReceipts()) {
            // Unreviewed future chapters (e.g. C5 native slice with an intentionally inactive shared pool) may
            // persist an EMPTY settlement receipt; never render it as a broken "暂不可发放" player reward.
            if (uid.equals(r.player()) && r.status() != ReceiptStatus.EMPTY && (!pendingOnly||r.status()==ReceiptStatus.AVAILABLE||r.status()==ReceiptStatus.IN_FLIGHT)) poolsByCh.put(r.chapterId(), r);
        }
        Map<Integer, PersistedChoiceReceipt> choicesByCh = new TreeMap<>();
        for (var c : sl.allChoiceReceipts()) {
            if (uid.equals(c.player()) && !sl.isP4FutureChapter(c.chapterId()) && c.status() != ReceiptStatus.EMPTY && (!pendingOnly||c.status()==ReceiptStatus.AVAILABLE||c.status()==ReceiptStatus.IN_FLIGHT)) choicesByCh.put(c.chapterId(), c);
        }
        Map<Integer, PersistedMementoReceipt> mementosByCh = new TreeMap<>();
        for (var m : sl.allMementoReceipts()) {
            if (uid.equals(m.player()) && m.status() != ReceiptStatus.EMPTY && (!pendingOnly||m.status()==ReceiptStatus.AVAILABLE||m.status()==ReceiptStatus.IN_FLIGHT)) mementosByCh.put(m.chapterId(), m);
        }
        Map<Integer, TypedChapterRewardModels.PersistedBonusReceipt> bonusesByCh = new TreeMap<>();
        for (var b : sl.allBonusReceipts()) {
            if (uid.equals(b.player()) && b.status() != ReceiptStatus.EMPTY && (!pendingOnly||b.status()==ReceiptStatus.AVAILABLE||b.status()==ReceiptStatus.IN_FLIGHT)) bonusesByCh.put(b.chapterId(), b);
        }

        Set<Integer> chapters = new TreeSet<>();
        chapters.addAll(poolsByCh.keySet());
        chapters.addAll(choicesByCh.keySet());
        chapters.addAll(mementosByCh.keySet());
        chapters.addAll(bonusesByCh.keySet());
        refreshP4Catchup(player,sl);
        var p4Claims=sl.p4WorldClaims(uid).stream().filter(c->!pendingOnly||c.status()==ReceiptStatus.AVAILABLE||c.status()==ReceiptStatus.IN_FLIGHT).toList();
        p4Claims.forEach(c->chapters.add(c.chapter()));
        if (chapters.isEmpty()){if(pendingOnly)player.sendMessage("§7当前没有待领或待核对的世界章节奖励。");return;}

        boolean eligiblePlayer = player.getGameMode() == GameMode.SURVIVAL
                && !player.isOp()
                && actorPolicy.allowsPlayerAction(uid, player.isOp());
        boolean canClaimTyped = typedRewardsActive
                && fault == null
                && sl.fault().isEmpty()
                && (accountLedger == null || accountLedger.fault().isEmpty())
                && eligiblePlayer;
        SlimefunChoiceDeliveryCoordinator slimefunChoices = new SlimefunChoiceDeliveryCoordinator(sl);

        player.sendMessage(Component.text(pendingOnly?"【待领与待核对章节奖励】":"【新赛季章节奖励（共享池 / 分档选奖 / 保底纪念 / 贡献额外赠券）】", NamedTextColor.GOLD));
        for (int ch : chapters) {
            player.sendMessage(Component.text("  ● 第 " + ch + " 章奖励组", NamedTextColor.YELLOW));
            if (poolsByCh.containsKey(ch)) {
                renderPoolChildEntry(player, poolsByCh.get(ch), canClaimTyped);
            }
            if (choicesByCh.containsKey(ch)) {
                renderChoiceEntry(player, choicesByCh.get(ch), canClaimTyped, slimefunChoices, sl);
            }
            if (mementosByCh.containsKey(ch)) {
                renderMementoEntry(player, mementosByCh.get(ch), canClaimTyped);
                if(honors!=null){String h=honors.chapterHonorText(ch);if(!h.isEmpty())player.sendMessage(Component.text("    纪念物领取后解锁："+h,NamedTextColor.LIGHT_PURPLE).append(Component.text(" [称号]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/wq titles"))));}
                if(mountRewards!=null){String n=mountRewards.displayName(ch);if(!n.isEmpty())player.sendMessage(Component.text("    章节专属坐骑（纪念物领取后额外发放，不占任选）："+n,NamedTextColor.LIGHT_PURPLE).append(Component.text(" [马厩]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/ns storage"))));}
            }
            if (bonusesByCh.containsKey(ch)) {
                renderBonusEntry(player, bonusesByCh.get(ch), canClaimTyped);
            }
            for(var p4:p4Claims)if(p4.chapter()==ch)renderP4WorldClaim(player,p4,canClaimTyped);
        }
    }

    private void renderBonusEntry(Player player, TypedChapterRewardModels.PersistedBonusReceipt b, boolean canClaim) {
        String token = "sb-c" + b.chapterId();
        Component statusComp = switch (b.status()) {
            case AVAILABLE -> Component.text(canClaim ? "可一键领取（不占选奖）" : "可领取（只读预览）", NamedTextColor.GREEN);
            case IN_FLIGHT -> Component.text("待核对（再次点击将按账本回读恢复）", NamedTextColor.YELLOW);
            case DONE -> Component.text("已入账", NamedTextColor.GRAY);
            case EMPTY -> Component.text("空", NamedTextColor.GRAY);
        };
        StringBuilder goods = new StringBuilder();
        for (var e : b.coupons().entrySet()) {
            if (goods.length() > 0) goods.append("、");
            goods.append(e.getKey().displayNameZh()).append("×").append(e.getValue());
        }
        Component line = Component.text("    [贡献额外赠券] ", NamedTextColor.GOLD)
                .append(Component.text(goods + " ", NamedTextColor.WHITE))
                .append(Component.text("(" + token + ") ", NamedTextColor.DARK_GRAY))
                .append(statusComp);
        if (canClaim && (b.status() == ReceiptStatus.AVAILABLE || b.status() == ReceiptStatus.IN_FLIGHT)) {
            String cmd = "/wq claim " + token;
            line = line.append(Component.text(" "))
                    .append(Component.text(b.status() == ReceiptStatus.AVAILABLE ? "[领取赠券]" : "[核对恢复]", NamedTextColor.GREEN)
                            .clickEvent(ClickEvent.runCommand(cmd))
                            .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
        }
        player.sendMessage(line);
    }

    private void renderPoolChildEntry(Player player, PersistedChapterReceipt r, boolean canClaim) {
        String token = "s-c" + r.chapterId();
        boolean itemsValid = !r.items().isEmpty()
                && r.items().keySet().stream().allMatch(NativeSeasonRewardService::isValidNativeMaterial);
        Component statusComp = switch (r.status()) {
            case AVAILABLE -> itemsValid
                    ? Component.text(canClaim ? "可领取" : "可领取（只读预览）", NamedTextColor.GREEN)
                    : Component.text("暂不可发放（未映射）", NamedTextColor.RED);
            case IN_FLIGHT -> Component.text("待管理员核对", NamedTextColor.YELLOW);
            case DONE -> Component.text("已领取", NamedTextColor.GRAY);
            case EMPTY -> Component.text("空", NamedTextColor.GRAY);
        };
        Component line = Component.text("    [共享池] ", NamedTextColor.GREEN)
                .append(NativeSeasonRewardService.itemsComponent(r.items()))
                .append(Component.text(" (" + token + ") ", NamedTextColor.DARK_GRAY))
                .append(statusComp);
        if (canClaim && r.status() == ReceiptStatus.AVAILABLE && itemsValid) {
            String cmd = "/wq claim " + token;
            line = line.append(Component.text(" "))
                    .append(Component.text("[领取]", NamedTextColor.GREEN)
                            .clickEvent(ClickEvent.runCommand(cmd))
                            .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
        }
        player.sendMessage(line);
    }

    private void renderChoiceEntry(Player player, PersistedChoiceReceipt c, boolean canClaim,
                                   SlimefunChoiceDeliveryCoordinator slimefunChoices,
                                   SeasonLedger sl) {
        String token = "sc-c" + c.chapterId();
        String tierZh = c.tier() == TierQualification.TIER_35 ? "35分高档选奖" : "10分常规档选奖";
        Component statusComp = switch (c.status()) {
            case AVAILABLE -> Component.text(canClaim ? "可选择领取" : "可领取（只读预览）", NamedTextColor.GREEN);
            case IN_FLIGHT -> Component.text("待管理员核对（物资=" + c.materialEffectStatus()
                    + " / 权益=" + c.entitlementEffectStatus() + "）", NamedTextColor.YELLOW);
            case DONE -> Component.text("已领取（" + choiceDisplayNameZh(c.lockedChoiceId()) + "）", NamedTextColor.GRAY);
            case EMPTY -> Component.text("空", NamedTextColor.GRAY);
        };
        player.sendMessage(Component.text("    [分档选奖] ", NamedTextColor.AQUA)
                .append(Component.text(tierZh + " ", NamedTextColor.WHITE))
                .append(Component.text("(" + token + ") ", NamedTextColor.DARK_GRAY))
                .append(statusComp));

        if (c.status() == ReceiptStatus.AVAILABLE) {
            TechBoxClaimCoordinator techBoxes = new TechBoxClaimCoordinator(sl);
            for (var opt : c.options().entrySet()) {
                String cid = opt.getKey();
                if (c.lockedChoiceId() != null && !c.lockedChoiceId().equals(cid)) continue;
                Optional<TechBoxClaimCoordinator.Preview> boxPreview =
                        techBoxes.previewBox(c.chapterId(), player.getUniqueId(), cid);
                if (boxPreview.isPresent()) {
                    renderBoxOption(player, c, cid, boxPreview.get(), canClaim, token);
                    continue;
                }
                ClassifiedRewardPayload p = TypedChapterRewardModels.classifyRewardMap(opt.getValue());
                Optional<SlimefunChoiceContext> sfCtxOpt = slimefunChoices.previewChoice(c.chapterId(), player.getUniqueId(), cid);
                if (sfCtxOpt.isPresent()) {
                    SlimefunChoiceContext sfCtx = sfCtxOpt.get();
                    Component line = Component.text("      - " + choiceDisplayNameZh(cid) + "：", NamedTextColor.GRAY)
                            .append(formatSlimefunEvidence(sfCtx.evidence()));
                    boolean liveEligible = false;
                    String liveText;
                    NamedTextColor liveColor;
                    try {
                        SlimefunReadOnlyAdapter adapter = new SlimefunReadOnlyAdapter(
                                plugin, sfCtx.catalog(), sfCtx.approval(), sfCtx.settlement());
                        GroupVerdict verdict = adapter.evaluateGroup(player, sfCtx.groupRequest());
                        liveEligible = sfCtx.evidence().acceptsGroupVerdict(verdict);
                        if (liveEligible) {
                            liveText = canClaim ? " [可领取]" : " [可领取·只读预览]";
                            liveColor = NamedTextColor.GREEN;
                        } else if (verdict != null && verdict.displayState() == DisplayState.PENDING_RECHECK) {
                            liveText = " [待核对·暂不可领]";
                            liveColor = NamedTextColor.YELLOW;
                        } else {
                            liveText = " [暂不可领]";
                            liveColor = NamedTextColor.RED;
                        }
                    } catch (RuntimeException | LinkageError ex) {
                        liveText = " [待核对·暂不可领]";
                        liveColor = NamedTextColor.YELLOW;
                    }
                    line = line.append(Component.text(liveText, liveColor));
                    if (liveEligible && canClaim) {
                        String cmd = "/wq claim " + token + " " + cid;
                        line = line.append(Component.text(" "))
                                .append(Component.text("[领取]", NamedTextColor.GREEN)
                                        .clickEvent(ClickEvent.runCommand(cmd))
                                        .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
                    }
                    player.sendMessage(line);
                    continue;
                }
                if (isSlimefunClaimCandidate(c, p)) {
                    player.sendMessage(Component.text("      - " + choiceDisplayNameZh(cid) + "：", NamedTextColor.GRAY)
                            .append(formatClassifiedPayload(p))
                            .append(Component.text(" [科技选奖待核对·暂不可领]", NamedTextColor.YELLOW)));
                    continue;
                }
                boolean deliverable = isNativelyDeliverableChoice(p, NativeSeasonRewardService::isValidNativeMaterial)&&rewardEntitlementsLive(p);
                Component line = Component.text("      - " + choiceDisplayNameZh(cid) + "：", NamedTextColor.GRAY)
                        .append(formatClassifiedPayload(p));
                if (!deliverable) {
                    line = line.append(Component.text(" [待实现·暂不可领]", NamedTextColor.RED));
                } else if (canClaim) {
                    String cmd = "/wq claim " + token + " " + cid;
                    line = line.append(Component.text(" "))
                            .append(Component.text("[领取]", NamedTextColor.GREEN)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
                }
                player.sendMessage(line);
            }
        }
    }

    private void renderBoxOption(Player player, PersistedChoiceReceipt c, String cid,
                                 TechBoxClaimCoordinator.Preview preview, boolean canClaim, String token) {
        String boxName = techBoxDisplayNameZh(preview.boxId());
        String state = preview.lockedResult().isPresent()
                ? "已锁定结果待补发（重试/重启不会重抽）"
                : "尚未开启（开启时由服务端一次性锁定结果）";
        player.sendMessage(Component.text("      - " + boxName + "：", NamedTextColor.LIGHT_PURPLE)
                .append(Component.text("已选盲盒 " + preview.boxId() + "（" + choiceDisplayNameZh(cid) + "）", NamedTextColor.WHITE))
                .append(Component.text(" [" + state + "]", NamedTextColor.GRAY)));
        int cur = preview.currentPity();
        int th = preview.pityThreshold();
        String pityText;
        if (cur >= th) {
            pityText = "连续组件保底 " + cur + "/" + th
                    + "：已达到保底阈值；下次若存在可用工具/装备或稀有机器进阶项，必出进阶；"
                    + "若当前无可用进阶项，则发放高价值原版保底并保留保底计数。";
        } else {
            pityText = "连续组件保底 " + cur + "/" + th
                    + "：连续 " + th + " 次仅出组件后，下次若存在可用进阶项，必出工具/装备或稀有机器；"
                    + "若无可用进阶项，则发放原版保底并保留保底计数。";
        }
        player.sendMessage(Component.text("        权重：组件60% / 工具装备30% / 稀有机器10%（空类按剩余权重归一）；", NamedTextColor.DARK_GRAY)
                .append(Component.text(pityText, NamedTextColor.YELLOW)));
        player.sendMessage(Component.text("        原版高价值保底（无可用科技项或保底无可抽进阶时）：", NamedTextColor.DARK_GRAY)
                .append(NativeSeasonRewardService.itemsComponent(preview.fallbackVanilla()))
                .append(Component.text("（其中经验瓶每瓶固定"+TaskExperienceBottle.Tier.REFINED.experience()+"点）",NamedTextColor.GRAY))
                .append(Component.text("；研究未解锁时不会锁定失败，也不会自动解锁研究。", NamedTextColor.DARK_GRAY)));
        if (preview.lockedResult().isPresent()) {
            player.sendMessage(Component.text("        已锁定盲盒结果：", NamedTextColor.DARK_GRAY)
                    .append(formatBoxResult(preview.lockedResult().get())));
        }
        Component line = Component.text("        使用既有领取入口 " + token + "：", NamedTextColor.GRAY);
        if (canClaim) {
            String cmd = "/wq claim " + token + " " + cid;
            line = line.append(Component.text(preview.lockedResult().isPresent() ? "[继续发放已锁定盲盒]" : "[开启盲盒]", NamedTextColor.GREEN)
                    .clickEvent(ClickEvent.runCommand(cmd))
                    .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd
                            + "（服务端一次性锁定结果，重试/重启不会重抽）", NamedTextColor.YELLOW))));
        } else {
            line = line.append(Component.text("[可查看·当前只读预览]", NamedTextColor.GRAY));
        }
        player.sendMessage(line);
    }

    static String boxItemZh(String id){return switch(id){
            case "ADVANCED_CIRCUIT_BOARD" -> "高级电路板";
            case "BASIC_CIRCUIT_BOARD" -> "基础电路板";
            case "BATTERY" -> "电池";
            case "COOLING_UNIT" -> "冷却装置";
            case "ELECTRIC_FURNACE" -> "电炉";
            case "ELECTRIC_INGOT_FACTORY" -> "电动铸锭机";
            case "LARGE_CAPACITOR" -> "巨型储能电容";
            case "MEDIUM_CAPACITOR" -> "中型储能电容";
            case "PORTABLE_CRAFTER" -> "便携工作台";
            case "REINFORCED_ALLOY_INGOT" -> "强化合金锭";
            case "REINFORCED_PLATE" -> "钢筋板";
            case "SMALL_CAPACITOR" -> "小型储能电容";
            case "STEEL_INGOT" -> "钢锭";
            default -> id;};}
    private static Component formatBoxResult(TechBoxRewardModels.TechBoxResult result) {
        Component out = Component.empty();
        boolean first = true;
        for (BoxLine line : result.lines()) {
            if (!first) out = out.append(Component.text("、", NamedTextColor.GRAY));
            first = false;
            if (line.kind() == LineKind.SLIMEFUN_ITEM) {
                out = out.append(Component.text("科技物品 ", NamedTextColor.GRAY))
                        .append(Component.text(boxItemZh(line.id()), NamedTextColor.LIGHT_PURPLE))
                        .append(Component.text("×" + line.qty(), NamedTextColor.GRAY));
            } else {
                out = out.append(NativeSeasonRewardService.itemsComponent(Map.of(line.id(), line.qty())));
            }
        }
        if (result.fallback()) out = out.append(Component.text("（原版高价值保底）", NamedTextColor.GOLD));
        if (result.guaranteed()) out = out.append(Component.text("（连续2次组件触发进阶保底）", NamedTextColor.GREEN));
        return out;
    }

    private void renderMementoEntry(Player player, PersistedMementoReceipt m, boolean canClaim) {
        String token = "sm-c" + m.chapterId();
        Optional<MementoSpec> spec = TypedMementoCatalog.lookup(m.mementoId(), m.chapterId());
        boolean matOk = spec.isPresent() && NativeSeasonRewardService.isValidNativeMaterial(spec.get().baseMaterialName());
        String display = !m.label().isBlank() && !m.label().startsWith("MEMENTO_") ? m.label() : spec.map(MementoSpec::defaultDisplayNameZh).orElse(m.mementoId());
        Component statusComp = switch (m.status()) {
            case AVAILABLE -> matOk
                    ? Component.text(canClaim ? "可领取" : "可领取（只读预览）", NamedTextColor.GREEN)
                    : Component.text("待实现（未映射纪念物）", NamedTextColor.RED);
            case IN_FLIGHT -> Component.text("待管理员核对", NamedTextColor.YELLOW);
            case DONE -> Component.text("已领取", NamedTextColor.GRAY);
            case EMPTY -> Component.text("空", NamedTextColor.GRAY);
        };
        Component line = Component.text("    [保底纪念] ", NamedTextColor.LIGHT_PURPLE)
                .append(Component.text(display + " ", NamedTextColor.WHITE))
                .append(Component.text("(" + token + ") ", NamedTextColor.DARK_GRAY))
                .append(statusComp);
        if (canClaim && m.status() == ReceiptStatus.AVAILABLE && matOk) {
            String cmd = "/wq claim " + token;
            line = line.append(Component.text(" "))
                    .append(Component.text("[领取纪念]", NamedTextColor.GREEN)
                            .clickEvent(ClickEvent.runCommand(cmd))
                            .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
        }
        player.sendMessage(line);
    }

    /**
     * Pure routing guard: a frozen-SF receipt/option or an unknown non-vanilla raw key must never
     * fall through to the legacy vanilla/entitlement coordinator. Unresolved typed stubs remain
     * on the legacy reject path (they can never be frozen SF evidence lines).
     */
    static boolean isSlimefunClaimCandidate(PersistedChoiceReceipt rec, ClassifiedRewardPayload payload) {
        if (rec != null && rec.slimefunEvidence().isPresent()) return true;
        if (payload == null || payload.hasUnresolvedStubs()) return false;
        for (String id : payload.vanillaMaterials().keySet()) {
            if (!NativeSeasonRewardService.isValidNativeMaterial(id)) return true;
        }
        return false;
    }

    static boolean shouldRouteChoiceToSlimefun(boolean previewPresent,
                                              PersistedChoiceReceipt rec,
                                              ClassifiedRewardPayload payload) {
        return previewPresent || isSlimefunClaimCandidate(rec, payload);
    }

    private static Component formatSlimefunEvidence(SlimefunFrozenChoiceEvidence evidence) {
        Component out = Component.empty();
        boolean first = true;
        for (EvidenceLine line : evidence.lines()) {
            if (!first) out = out.append(Component.text("、", NamedTextColor.GRAY));
            first = false;
            if (line.kind() == LineKind.SLIMEFUN_ITEM) {
                out = out.append(Component.text("科技物品 ", NamedTextColor.GRAY))
                        .append(Component.text(boxItemZh(line.id()), NamedTextColor.LIGHT_PURPLE))
                        .append(Component.text("×" + line.quantity(), NamedTextColor.GRAY));
            } else {
                out = out.append(NativeSeasonRewardService.itemsComponent(Map.of(line.id(), line.quantity())));
            }
        }
        return out;
    }

    static Component formatClassifiedPayload(ClassifiedRewardPayload p) {
        Component out = Component.empty();
        boolean first = true;
        if (p.hasVanillaMaterials()) {
            out = out.append(NativeSeasonRewardService.itemsComponent(p.vanillaMaterials()));
            if(p.vanillaMaterials().keySet().stream().anyMatch(k->Set.of("HORSE_SPAWN_EGG","DONKEY_SPAWN_EGG","MULE_SPAWN_EGG").contains(k)))
                out=out.append(Component.text("（普通刷怪蛋：原版驯服，非专属奖励坐骑／无专属恢复）",NamedTextColor.GRAY));
            first = false;
        }
        if (p.hasAccountEntitlements()) {
            for (var e : p.accountEntitlements().entrySet()) {
                if (!first) out = out.append(Component.text("、", NamedTextColor.GRAY));
                first = false;
                boolean supported = NATIVELY_SUPPORTED_ENTITLEMENTS.contains(e.getKey());
                out = out.append(Component.text(e.getKey().displayNameZh(), supported ? NamedTextColor.GOLD : NamedTextColor.RED)
                        .append(Component.text("×" + e.getValue(), NamedTextColor.GRAY)));
            }
        }
        if (p.hasDisplayMementos()) {
            for (var e : p.displayMementos().entrySet()) {
                if (!first) out = out.append(Component.text("、", NamedTextColor.GRAY));
                first = false;
                MementoSpec spec = TypedMementoCatalog.KNOWN_MEMENTOS.get(e.getKey());
                String name = spec == null ? e.getKey() : spec.defaultDisplayNameZh();
                out = out.append(Component.text(name + "×" + e.getValue(), NamedTextColor.LIGHT_PURPLE));
            }
        }
        if (p.hasUnresolvedStubs()) {
            for (var e : p.unresolvedTypedStubs().entrySet()) {
                if (!first) out = out.append(Component.text("、", NamedTextColor.GRAY));
                first = false;
                out = out.append(Component.text(e.getKey() + "×" + e.getValue(), NamedTextColor.DARK_RED));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ Owner-only /wq coupons balance view

    public void handleCouponsCommand(CommandSender sender, String[] args) {
        if(sender instanceof Player p&&(args==null||args.length<=1))reconcileOptionalBountyCoupons(p);
        if (sender instanceof ConsoleCommandSender) {
            if (args != null && args.length > 1) {
                sender.sendMessage("[P3-Coupons] 控制台仅支持脱敏汇总查看：wq coupons（不查询个人明细）。");
                return;
            }
            if (accountLedger == null) {
                sender.sendMessage("[P3-Coupons] accountLedger=INACTIVE (read-only / qa-typed-rewards-enabled=false; zero file created)");
                return;
            }
            sender.sendMessage("[P3-Coupons] accountLedger=ACTIVE bytes=" + accountLedger.currentCanonicalByteSize()
                    + " highWatermark=" + accountLedger.isHighWatermarkReached()
                    + " pendingConsumeTxs=" + accountLedger.listPendingConsumeTxs().size()
                    + " fault=" + accountLedger.fault().orElse("NONE"));
            return;
        }
        if (!(sender instanceof Player player)) {
            sender.sendMessage("§c该命令仅限玩家或控制台使用。");
            return;
        }
        if (args != null && args.length > 1) {
            say(player, "仅允许查看本人账户权益余额（/wq coupons），禁止跨账号查询。", NamedTextColor.RED);
            return;
        }
        if (accountLedger == null) {
            say(player, "当前处于隔离只读模式（未开启 qa-typed-rewards-enabled），账户权益账本未激活。", NamedTextColor.GRAY);
            return;
        }
        PlayerAccountView view = accountLedger.playerView(player.getUniqueId());
        player.sendMessage(Component.text("【本人账户权益余额】", NamedTextColor.GOLD)
                .append(Component.text("（账户绑定 · 无 NBT · TPA 免冷却券无持有上限）", NamedTextColor.GRAY)));
        if (view.totalBalances().isEmpty()) {
            player.sendMessage(Component.text("  当前尚无已入账的账户权益券或永久额度。", NamedTextColor.GRAY));
        } else {
            for (var e : view.totalBalances().entrySet()) {
                EntitlementKind kind = e.getKey();
                long total = e.getValue();
                long res = view.reservedBalances().getOrDefault(kind, 0L);
                long avail = view.availableBalances().getOrDefault(kind, total);
                player.sendMessage(Component.text("  • " + kind.displayNameZh() + "：", NamedTextColor.WHITE)
                        .append(Component.text("可用 " + avail, NamedTextColor.GREEN))
                        .append(Component.text("（总计 " + total + (res > 0 ? "，预留中 " + res : "") + "）", NamedTextColor.GRAY)));
            }
        }
        if (!view.pendingTransactions().isEmpty()) {
            player.sendMessage(Component.text("  待核对消费预留：" + view.pendingTransactions().size() + " 笔", NamedTextColor.YELLOW));
        }
    }

    // ------------------------------------------------------------------ QA-only native /wq claim sc-c<ch> / sm-c<ch>

    public void handleTypedClaimCommand(CommandSender sender, String[] args) {
        if (!Bukkit.isPrimaryThread()) {
            say(sender, "奖励领取必须在服务器主线程执行。", NamedTextColor.RED);
            return;
        }
        if (sender instanceof ConsoleCommandSender) {
            say(sender, "控制台不支持执行 /wq claim 发奖。", NamedTextColor.RED);
            return;
        }
        if (!(sender instanceof Player player)) {
            say(sender, "该命令仅限在线玩家本人执行。", NamedTextColor.RED);
            return;
        }
        if (!typedRewardsActive || accountLedger == null) {
            say(player, productionPlayers
                    ? "当前新赛季类型化奖励写入尚未开放，未执行任何写入。"
                    : "当前未开启隔离 QA 类型化奖励写入开关（qa-typed-rewards-enabled=false），未执行任何写入。", NamedTextColor.YELLOW);
            return;
        }
        if (player.isOp() || player.getGameMode() != GameMode.SURVIVAL) {
            say(player, productionPlayers
                    ? "新赛季受限发奖仅限非 OP 生存模式玩家执行。"
                    : "隔离 QA 受限发奖仅限非 OP 生存模式玩家执行。", NamedTextColor.RED);
            return;
        }
        if (!actorPolicy.allowsPlayerAction(player.getUniqueId(), player.isOp())) {
            say(player, productionPlayers
                    ? "当前账号不符合新赛季领取资格，已拒绝领取。"
                    : "当前账号不在隔离 QA 受限发奖白名单内，已拒绝领取。", NamedTextColor.RED);
            return;
        }
        Optional<SeasonLedger> slOpt = facade.seasonLedger();
        if (fault != null || accountLedger.fault().isPresent() || slOpt.isEmpty() || slOpt.get().fault().isPresent()) {
            say(player, "奖励或赛季账本处于故障保护状态，已暂停领取，请联系管理员核对。", NamedTextColor.RED);
            return;
        }
        if (claiming) {
            say(player, "正在处理领取请求，请勿重复点击。", NamedTextColor.YELLOW);
            return;
        }
        if (!player.isOnline() || player.isDead()) {
            say(player, "玩家当前状态不可领取奖励。", NamedTextColor.RED);
            return;
        }
        if (args == null || args.length < 2 || args.length > 3) {
            say(player, "用法：/wq claim <sc-c选奖|sm-c纪念|sb-c贡献赠券> [选项ID]", NamedTextColor.YELLOW);
            return;
        }

        String token = args[1].trim().toLowerCase(Locale.ROOT);
        String choiceArg = args.length == 3 ? args[2].trim() : null;
        int ch = Integer.parseInt(token.substring(4));

        claiming = true;
        try {
            if (token.startsWith("pa-c")||token.startsWith("pr-c")||token.startsWith("pt-c")) {
                executeP4WorldClaim(player,slOpt.get(),ch,token.startsWith("pa")?"auto":token.startsWith("pr")?"rank":"tier",choiceArg);
            } else if (token.startsWith("sc-c")) {
                if(slOpt.get().isP4FutureChapter(ch)){player.sendMessage("§e请在奖励中心领取新版分档选奖。");return;}
                executeTypedChoiceClaim(player, slOpt.get(), ch, choiceArg);
            } else if (token.startsWith("sb-c")) {
                executeBonusClaim(player, slOpt.get(), ch);
            } else if (token.startsWith("sm-c")) {
                executeMementoClaim(player, slOpt.get(), ch);
            }
        } finally {
            claiming = false;
        }
    }

    /**
     * One-click independent claim for the task-37 contribution bonus ("贡献额外赠券").
     * Never consumes or touches the tier choice / shared pool / memento receipts; coupons are
     * account-bound ledger entitlements (inventory space is irrelevant, no holding cap).
     */
    /** P4 only uses the existing production/QA reward activation gate. */
    void startP4WorldRewards(me.pikamug.quests.BukkitQuestsPlugin quests) {
        if(!typedRewardsActive || accountLedger==null) return;
        boolean enabled=plugin.getConfig().getBoolean(productionPlayers?"p4-world-rewards-enabled":"qa-p4-world-rewards-enabled",false);
        var sl=facade.seasonLedger().orElse(null);
        if(sl==null)return;
        if(!enabled&&!sl.isP4WorldRewardsActive())return;
        if(!enabled)throw new IllegalStateException("P4 world reward ledger active but configuration disabled");
        try{
            int first=sl.activateP4WorldRewards(P4WorldRewardPolicy.load(),()->p4OrdinaryEligible(quests));
            plugin.getLogger().info("[P4-World] reward policy active from chapter "+first);
            boolean rev=plugin.getConfig().getBoolean(productionPlayers?"p4-world-reward-v4-enabled":"qa-p4-world-reward-v4-enabled",false);
            boolean baseFuture=plugin.getConfig().getBoolean(productionPlayers?"p4-world-reward-v4-base-for-future":"qa-p4-world-reward-v4-base-for-future",false);
            if(rev&&baseFuture)throw new IllegalStateException("conflicting P4 revision release direction");
            boolean midgame=plugin.getConfig().getBoolean(productionPlayers?"p4-world-reward-midgame-enabled":"qa-p4-world-reward-midgame-enabled",false);
            if(midgame&&(!rev||baseFuture))throw new IllegalStateException("conflicting P4 midgame revision direction");
            boolean scarcity=plugin.getConfig().getBoolean(productionPlayers?"p4-world-reward-scarcity-enabled":"qa-p4-world-reward-scarcity-enabled",false);
            if(scarcity&&(!midgame||!rev||baseFuture))throw new IllegalStateException("conflicting P4 scarcity revision direction");
            if(rev){int next=sl.activateP4WorldRevision(scarcity?P4WorldRewardPolicy.loadScarcityRevision():midgame?P4WorldRewardPolicy.loadMidgameRevision():P4WorldRewardPolicy.loadRevision());plugin.getLogger().info("[P4-World] approved revision available from unopened chapter "+next);}
            else if(baseFuture){boolean changed=sl.p4BaseForFuture();if(changed)plugin.getLogger().info("[P4-World] base policy selected for future only; bound chapters unchanged");}
        }catch(Exception|LinkageError ex){
            throw new IllegalStateException("P4 world reward policy could not be bound safely",ex);
        }
    }
    private Set<UUID> p4OrdinaryEligible(me.pikamug.quests.BukkitQuestsPlugin quests){
        Set<UUID> eligible=new HashSet<>();
        if(quests==null)return eligible;
        var known=new ArrayList<me.pikamug.quests.player.Quester>(quests.getOfflineQuesters());
        known.addAll(quests.getOnlineQuesters());
        for(var q:known){
            try{
                if(q==null||q.getUUID()==null||q.getCompletedQuests().stream().noneMatch(x->"vol01".equals(x.getId())))continue;
                var p=Bukkit.getOfflinePlayer(q.getUUID());
                if(p.isOp()||!p.hasPlayedBefore()||!actorPolicy.allowsPlayerAction(q.getUUID(),p.isOp()))continue;
                if(p.getStatistic(org.bukkit.Statistic.PLAY_ONE_MINUTE)>=36000)eligible.add(q.getUUID());
            }catch(RuntimeException|LinkageError ignored){}
        }return eligible;
    }
    private void refreshP4Catchup(Player p,SeasonLedger sl){
        if(!sl.isP4WorldRewardsActive()||p.isOp()||!p.isOnline()||p.getGameMode()!=GameMode.SURVIVAL||!actorPolicy.allowsPlayerAction(p.getUniqueId(),p.isOp()))return;
        try{
            var q=(me.pikamug.quests.BukkitQuestsPlugin)Bukkit.getPluginManager().getPlugin("Quests");
            var u=q==null?null:q.getQuester(p.getUniqueId());
            if(u!=null&&p.getStatistic(org.bukkit.Statistic.PLAY_ONE_MINUTE)>=36000&&u.getCompletedQuests().stream().anyMatch(x->"vol01".equals(x.getId())))sl.ensureP4Catchup(p.getUniqueId());
        }catch(RuntimeException|LinkageError ignored){}
    }
    private static String p4Label(P4WorldRewardState.Claim c){
        if(c.receiptId().endsWith(":p4-catchup"))return "时代追赶补给";
        return switch(c.kind()){case "auto"->c.playerPlan().historic()?"历史补偿成长包":c.playerPlan().rank()==0?"普通推进及补给":"排名/分档成长与展示";case "rank"->"第"+c.playerPlan().rank()+"名实用任选";default->c.playerPlan().historic()?"历史升档任选":c.playerPlan().tier()+"档实用任选";};
    }
    private static String p4Token(P4WorldRewardState.Claim c){return (c.kind().equals("auto")?"pa-c":c.kind().equals("rank")?"pr-c":"pt-c")+c.chapter();}
    Component p4Items(int chapter,Map<String,Integer> items,Set<String> sf,Map<String,Integer> coupons){
        Component out=Component.empty();
        for(var e:items.entrySet()){
            String id=e.getKey();Component label;
            if(P4WorldRewardPolicy.XP21.equals(id))label=Component.text("研究经验瓶（21 XP）");
            else if(P4WorldRewardPolicy.XP42.equals(id))label=Component.text("精炼经验瓶（42 XP）");
            else if(id.startsWith("P4_GEAR_")){
                var spec=facade.seasonLedger().flatMap(sl->sl.p4ChapterGear(chapter,id));
                label=spec.map(g->NativeP4Gear.label(g,e.getValue())).orElse(Component.text("特色装备暂不可读",NamedTextColor.RED));
            }
            else if(sf.contains(id)){
                var item=io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getById(id);
                var meta=item==null?null:item.getItem().getItemMeta();
                label=meta!=null&&meta.hasDisplayName()?meta.displayName():Component.text(boxItemZh(id));
            }else label=formatClassifiedPayload(TypedChapterRewardModels.classifyRewardMap(Map.of(id,e.getValue())));
            if(id.equals(P4WorldRewardPolicy.XP21)||id.equals(P4WorldRewardPolicy.XP42)||sf.contains(id))
                label=label.append(Component.text("×"+e.getValue(),NamedTextColor.GRAY));
            out=out.append(Component.text(" · ",NamedTextColor.GRAY)).append(label);
        }
        for(var e:coupons.entrySet()){
            Component label=e.getKey().equals("MOUNT_RESCUE_COUPON")?Component.text(EntitlementKind.MOUNT_RESCUE_COUPON.displayNameZh()+"×"+e.getValue(),NamedTextColor.GOLD):formatClassifiedPayload(TypedChapterRewardModels.classifyRewardMap(Map.of(e.getKey(),e.getValue())));
            out=out.append(Component.text(" · ",NamedTextColor.GRAY)).append(label);
        }
        return out;
    }
    List<HandbookRewardView.Row> p4HandbookRows(Player p,SeasonLedger sl){
        List<HandbookRewardView.Row> rows=new ArrayList<>();
        refreshP4Catchup(p,sl);
        for(var c:sl.p4WorldClaims(p.getUniqueId())){
            List<Component> detail=new ArrayList<>();List<HandbookRewardView.Option> options=new ArrayList<>();
            String cmd="wq claim "+p4Token(c);
            if(c.kind().equals("auto")){
                detail.add(p4Items(c.chapter(),c.items(),Set.of(),c.coupons()));
                if(c.status()==ReceiptStatus.AVAILABLE)options.add(new HandbookRewardView.Option("领取成长、展示及附带权益",List.copyOf(detail),cmd));
            }else{
                detail.add(Component.text("本项任选一份；成长经验、展示已独立保留。"));
                for(var o:c.options()){
                    boolean eligible=p4ResearchEligible(p,o.sf());
                    var info=List.of(p4Items(c.chapter(),o.items(),o.sf(),Map.of()),Component.text(o.box()?"沿用原生研究资格与保底科技盲盒":eligible?"可按原生资格领取":"研究未解锁，其他选项仍可选择"));
                    if(c.status()==ReceiptStatus.AVAILABLE&&eligible&&(c.locked()==null||c.locked().equals(o.id())))options.add(new HandbookRewardView.Option(o.label(),info,cmd+" "+o.id()));
                    else detail.add(Component.text(o.label()+(eligible?"":"（待研究）")).append(info.get(0)));
                }
            }
            rows.add(new HandbookRewardView.Row(p4Token(c),"第"+c.chapter()+"章 · "+p4Label(c),"世界任务P4",c.status(),options.isEmpty()?0:1,List.copyOf(detail),List.copyOf(options)));
        }return List.copyOf(rows);
    }
    private void renderP4WorldClaim(Player p,P4WorldRewardState.Claim c,boolean canClaim){
        var status=c.status()==ReceiptStatus.DONE?"已领取":c.status()==ReceiptStatus.IN_FLIGHT?"待核对":"可领取";
        var title=Component.text("    "+p4Label(c)+"（"+status+"）",NamedTextColor.YELLOW);
        if(c.kind().equals("auto")){
            if(canClaim&&c.status()==ReceiptStatus.AVAILABLE)title=title.append(Component.text(" [领取]",NamedTextColor.GREEN).clickEvent(ClickEvent.runCommand("/wq claim "+p4Token(c))));
            p.sendMessage(title);p.sendMessage(Component.text("      ",NamedTextColor.GRAY).append(p4Items(c.chapter(),c.items(),Set.of(),c.coupons())));
        }else{
            p.sendMessage(title);
            for(var o:c.options()){
                boolean unlocked=p4ResearchEligible(p,o.sf());
                Component line=Component.text("      "+o.label()+(o.box()?"（原科技盲盒）":"")+(unlocked?"":"（研究未解锁）"),unlocked?NamedTextColor.AQUA:NamedTextColor.GRAY)
                    .append(p4Items(c.chapter(),o.items(),o.sf(),Map.of()));
                if(canClaim&&unlocked&&c.status()==ReceiptStatus.AVAILABLE&&(c.locked()==null||c.locked().equals(o.id())))
                    line=line.append(Component.text(" [选择]",NamedTextColor.GREEN).clickEvent(ClickEvent.runCommand("/wq claim "+p4Token(c)+" "+o.id())));
                p.sendMessage(line);
            }
        }
    }
    boolean p4ResearchEligible(Player p,Set<String> ids){
        try{for(String id:ids){
            var sf=io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getById(id);
            if(sf==null||sf.isDisabled()||!sf.canUse(p,false))return false;
        }return true;}catch(RuntimeException|LinkageError e){return false;}
    }
    private record P4Delivery(ItemStack[] before,ItemStack[] after,Map<EntitlementKind,Long> entitlements){}
    private P4Delivery prepareP4Delivery(Player p,P4WorldRewardState.Claim c,P4WorldRewardPolicy.Choice chosen){
        Map<String,Integer> items=c.kind().equals("auto")?c.playerPlan().automatic():chosen.items();
        Set<String> sf=chosen==null?Set.of():chosen.sf();
        if(!p4ResearchEligible(p,sf))throw new IllegalStateException("未满足原生研究或世界权限");
        List<ItemStack> stacks=new ArrayList<>();Map<EntitlementKind,Long> ent=new TreeMap<>();
        TreeMap<String,Integer> all=new TreeMap<>(items);c.coupons().forEach((k,v)->all.merge(k,v,Math::addExact));
        for(var e:all.entrySet()){
            String id=e.getKey();int count=e.getValue();
            if(count<=0||count>MAX_ITEM_QUANTITY)throw new IllegalStateException("奖励数量无效");
            if(P4WorldRewardPolicy.XP21.equals(id)||P4WorldRewardPolicy.XP42.equals(id)){
                while(count>0){int n=Math.min(64,count);stacks.add(TaskExperienceBottle.create(P4WorldRewardPolicy.XP42.equals(id)?TaskExperienceBottle.Tier.REFINED:TaskExperienceBottle.Tier.RESEARCH,n));count-=n;}continue;
            }
            if(sf.contains(id)){
                var item=io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getById(id);
                var template=item.getItem();
                if(!(template instanceof io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack ss)||!id.equals(ss.getItemId()))throw new IllegalStateException("原生科技身份无效");
                while(count>0){var stack=template.clone();int n=Math.min(count,Math.max(1,stack.getMaxStackSize()));stack.setAmount(n);
                    if(!id.equals(io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getByItem(stack).getId()))throw new IllegalStateException("科技堆叠身份校验失败");
                    stacks.add(stack);count-=n;}continue;
            }
            if(id.startsWith("P4_GEAR_")){
                var spec=facade.seasonLedger().flatMap(sl->sl.p4ChapterGear(c.chapter(),id)).orElseThrow(()->new IllegalStateException("未注册特色装备 "+id));
                if(chosen==null)throw new IllegalStateException("特色装备不可作自动奖励");stacks.add(NativeP4Gear.create(spec,count));continue;
            }
            var payload=TypedChapterRewardModels.classifyRewardMap(Map.of(id,count));
            if(payload.hasAccountEntitlements()){
                if(!rewardEntitlementsLive(payload)||!payload.accountEntitlements().keySet().stream().allMatch(NativeTypedRewardService::p4NativeEntitlement))throw new IllegalStateException("权益暂不可用");
                payload.accountEntitlements().forEach((k,v)->ent.merge(k,v,Math::addExact));continue;
            }
            if(TypedMementoCatalog.isChoiceDisplayMementoId(id)){
                var spec=TypedMementoCatalog.lookup(id,c.chapter()).orElseThrow();
                if(count!=1)throw new IllegalStateException("纪念品数量无效");stacks.add(buildChoiceDisplayMementoStack(id,c.receiptId(),spec));continue;
            }
            if(!NativeSeasonRewardService.isValidNativeMaterial(id))throw new IllegalStateException("未注册奖励 "+id);
            Material mat=Material.valueOf(id);
            while(count>0){int n=Math.min(count,Math.max(1,mat.getMaxStackSize()));stacks.add(new ItemStack(mat,n));count-=n;}
        }
        var before=cloneArray(p.getInventory().getStorageContents());var after=cloneArray(before);
        int cursor=0;for(var stack:stacks){while(cursor<after.length&&after[cursor]!=null&&!after[cursor].getType().isAir())cursor++;
            if(cursor>=after.length)throw new IllegalStateException("背包空位不足");after[cursor++]=stack;}
        return new P4Delivery(before,after,Map.copyOf(ent));
    }
    private void executeP4WorldClaim(Player p,SeasonLedger sl,int ch,String kind,String choiceId){
        UUID uid=p.getUniqueId();var c=sl.p4WorldClaim(ch,uid,kind).orElse(null);
        if(c==null||c.status()!=ReceiptStatus.AVAILABLE){p.sendMessage("§e当前奖励不存在、已领取或待核对。");return;}
        var chosen=kind.equals("auto")?null:c.options().stream().filter(o->o.id().equals(choiceId)&&(c.locked()==null||c.locked().equals(choiceId))).findFirst().orElse(null);
        if(!kind.equals("auto")&&chosen==null){p.sendMessage("§e请选择当前有效选项。");return;}
        if(c.coupons().containsKey("MOUNT_RESCUE_COUPON")||chosen!=null&&chosen.items().containsKey("MOUNT_RESCUE_COUPON"))reconcileMountRewards(p,sl);
        P4Delivery plan;
        try{plan=prepareP4Delivery(p,c,chosen);}catch(RuntimeException|LinkageError ex){p.sendMessage("§e未发放，"+ex.getMessage());return;}
        if(!sl.beginP4WorldClaim(ch,uid,kind,choiceId)){p.sendMessage("§e领取记录已变化，请重新查看。");return;}
        if(chosen!=null&&chosen.box()){
            var legacy=sl.choiceReceipt(ch,uid).orElseThrow();
            if(legacy.status()!=ReceiptStatus.DONE)executeTechBoxClaim(p,sl,ch,chosen.legacyId());
            var result=sl.choiceReceipt(ch,uid).orElse(null);
            if(result==null||result.status()!=ReceiptStatus.DONE){
                if(result!=null&&result.status()==ReceiptStatus.AVAILABLE&&result.lockedChoiceId()==null)sl.cancelUnopenedP4Box(ch,uid);
                else p.sendMessage("§e盲盒待核对，补充包不会重复发放。");
                return;
            }
            try{plan=prepareP4Delivery(p,c,chosen);}catch(RuntimeException|LinkageError ex){
                sl.finishP4WorldClaim(ch,uid,kind,false);p.sendMessage("§e盲盒已开，额外实用包已锁定。清理背包后再领取该项，不会重复开盒。");return;
            }
        }
        try{
            if(!plan.entitlements().isEmpty()){
                String receipt=c.receiptId()+":ent"; accountLedger.grantFromVerifiedReceipt(receipt,uid,plan.entitlements());
                if(accountLedger.fault().isPresent()||!accountLedger.hasAppliedGrant(receipt,uid,plan.entitlements()))throw new IllegalStateException("权益回执未确认");
            }
            if(!Arrays.equals(p.getInventory().getStorageContents(),plan.before()))throw new IllegalStateException("领取期间背包已变化");
            p.getInventory().setStorageContents(plan.after());p.saveData();
            if(!sl.finishP4WorldClaim(ch,uid,kind,true))throw new IllegalStateException("完成状态未确认");
            p.sendMessage("§a已领取："+p4Label(c)+"。");
        }catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("[P4-World] pending reconciliation "+c.receiptId()+" "+ex.getClass().getSimpleName());p.sendMessage("§e奖励未确认，已保留待核对状态，不能重复发放。");}
    }

    private void executeBonusClaim(Player player, SeasonLedger sl, int ch) {
        AttachedBonusRewardCoordinator coord = new AttachedBonusRewardCoordinator(sl, accountLedger);
        AttachedBonusRewardCoordinator.BonusClaimOutcome out = coord.claimBonus(ch, player.getUniqueId());
        switch (out.code()) {
            case COMPLETED -> {
                plugin.getLogger().info("[P3-TypedReward] AUDIT BONUS_COUPONS_DELIVERED: receiptId=" + out.receiptId()
                        + " grantedTpaCoupons=" + out.grantedCoupons() + " chapter=" + ch);
                long route=sl.bonusReceipt(ch,player.getUniqueId()).map(r->r.coupons().getOrDefault(AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON,0L)).orElse(0L);
                say(player, "已领取第 " + ch + " 章贡献额外赠券：TPA免冷却券×" + out.grantedCoupons() + (route>0?"、公共航线券×"+route:"")
                        + " 已直接入账（不占用分档选奖选择，无持有上限）。", NamedTextColor.GREEN);
                if(plugin instanceof WastelandProgression wp)wp.notifyFirstRewardCoupon(player);
            }
            case ALREADY_DONE -> say(player, "该章贡献额外赠券已入账，不会重复发放。", NamedTextColor.GRAY);
            case NOT_FOUND -> say(player, "未找到本人第 " + ch + " 章贡献额外赠券回执（个人贡献未达10分或该章无附赠授权）。", NamedTextColor.RED);
            case NOT_AVAILABLE -> say(player, "该章贡献额外赠券当前不可领取（" + out.detail() + "）。", NamedTextColor.YELLOW);
            case GRANT_FAILED_IN_FLIGHT, RECONCILED_WITHOUT_GRANT -> {
                enterFault("贡献额外赠券入账未确认: " + out.receiptId() + " (" + out.detail() + ")", null);
                say(player, "贡献额外赠券入账出现未完成项，已保留待核对（IN_FLIGHT），请勿重复领取。", NamedTextColor.RED);
            }
        }
    }

    static String slimefunPreflightMessage(String detail){
        String d=detail==null?"":detail;
        String reason=d.contains("NOT_RESEARCHED")?"你尚未解锁此奖励所需的科技研究。请先在科技指南中解锁研究。":d.contains("背包空位不足")?"背包空位不足，腾出空间后再领取。":d.contains("PROFILE_NOT_LOADED")?"科技资料正在加载，请稍后重试。":d.contains("WORLD_DISABLED")?"当前世界无法使用此科技物品，请在主世界重试。":"该科技选奖暂未通过资格核验，请稍后重试或联系管理员。";
        return reason+" 奖励尚未发放，也未锁定选项。";
    }
    private void executeSlimefunChoiceClaim(Player player, SeasonLedger sl, int ch, String choiceId) {
        // P3-109: reuse the SAME gateway with the explicit activation actor policy (QA keeps its strict whitelist).
        SlimefunNativePackageGateway gateway = SlimefunNativePackageGateway.forPlayer(
                plugin, player, typedRewardsActive,
                id -> actorPolicy.allowsPlayerAction(id, player.isOp()));
        SlimefunChoiceDeliveryCoordinator coord = new SlimefunChoiceDeliveryCoordinator(sl);
        ClaimOutcome out = coord.claimSlimefunChoice(ch, player.getUniqueId(), choiceId, gateway);
        switch (out.code()) {
            case COMPLETED -> {
                plugin.getLogger().info("[P3-TypedReward] AUDIT SLIMEFUN_CHOICE_DELIVERED: receiptId=" + out.receiptId()
                        + " choice=" + out.choiceId() + " mat=" + out.materialStatus() + " ent=" + out.entitlementStatus());
                say(player, "已领取第 " + ch + " 章科技分档奖励，整包已放入背包。", NamedTextColor.GREEN);
            }
            case NOT_FOUND -> say(player, "未找到本人第 " + ch + " 章分档选奖回执，未发放任何物品。", NamedTextColor.RED);
            case NOT_AVAILABLE -> say(player, "该章分档选奖当前不可领取（可能已领取或处于待人工核对状态），不会重复发放。", NamedTextColor.YELLOW);
            case INVALID_OR_LOCKED_CHOICE -> say(player, "无效选项或该章节选奖档位已锁定不可更改，未发放任何物品。", NamedTextColor.RED);
            case NOT_SLIMEFUN_OPTION -> say(player, "该选项不是已冻结的科技选奖或尚未开放，未发放任何物品。", NamedTextColor.RED);
            case PREFLIGHT_FAILED -> say(player, slimefunPreflightMessage(out.detail()), NamedTextColor.RED);
            case LEDGER_CHANGED -> say(player, "选奖记录在预检后发生变化，未发放任何物品，请重新查看奖励后再试。", NamedTextColor.YELLOW);
            case LEDGER_FAULT -> {
                enterFault("科技选奖账本故障: " + out.receiptId() + " (" + out.detail() + ")", null);
                say(player, "赛季账本处于故障保护状态，科技选奖未确认完成，已暂停领取，请联系管理员核对。", NamedTextColor.RED);
            }
            case BEGIN_FAILED -> say(player, "科技选奖预留失败，未执行背包写入，请稍后查看奖励状态，勿重复点击。", NamedTextColor.YELLOW);
            case IN_FLIGHT_READBACK_MISMATCH, NOT_WRITTEN_IN_FLIGHT, UNCERTAIN_IN_FLIGHT, CONFIRM_FAILED_IN_FLIGHT -> {
                enterFault("科技选奖待人工核对: " + out.receiptId() + " code=" + out.code() + " (" + out.detail() + ")", null);
                say(player, "科技选奖发放出现未完成或不确定项，已保留待人工核对（IN_FLIGHT），请勿重复领取；不会自动重试或按背包推断。", NamedTextColor.RED);
            }
            case REENTERED -> say(player, "正在处理领取请求，请勿重复点击。", NamedTextColor.YELLOW);
            case INTERNAL_ERROR -> {
                enterFault("科技选奖内部异常: " + out.detail(), null);
                say(player, "科技选奖处理异常，未确认完成；请勿重复领取，请联系管理员核对。", NamedTextColor.RED);
            }
        }
    }

    private void executeTechBoxClaim(Player player, SeasonLedger sl, int ch, String choiceId) {
        TechBoxNativeGateway gateway = TechBoxNativeGateway.forPlayer(
                plugin, player, typedRewardsActive,
                id -> actorPolicy.allowsPlayerAction(id, player.isOp()));
        TechBoxClaimCoordinator coord = new TechBoxClaimCoordinator(sl);
        TechBoxClaimCoordinator.ClaimOutcome out = coord.claimTechBox(
                ch, player.getUniqueId(), choiceId, gateway,
                bound -> {
                    if (bound <= 0) throw new IllegalArgumentException("invalid roll bound");
                    return secureRandom.nextLong(bound);
                });
        switch (out.code()) {
            case COMPLETED -> {
                String boxId = out.result() == null ? "" : out.result().boxId();
                plugin.getLogger().info("[P3-TypedReward] AUDIT TECH_BOX_OPENED: receiptId=" + out.receiptId()
                        + " box=" + boxId + " choice=" + out.choiceId()
                        + " category=" + (out.result() == null || out.result().category() == null
                            ? "FALLBACK" : out.result().category().token())
                        + " fallback=" + (out.result() != null && out.result().fallback())
                        + " guaranteed=" + (out.result() != null && out.result().guaranteed())
                        + " pity=" + (out.result() == null ? "" : out.result().pityBefore() + "->" + out.result().pityAfter()));
                Component goods = out.result() == null ? Component.empty() : formatBoxResult(out.result());
                say(player, "已开启第 " + ch + " 章「" + techBoxDisplayNameZh(boxId)
                        + "」：结果已一次性锁定并放入背包（重试/重启不会重抽）：", NamedTextColor.GREEN);
                player.sendMessage(Component.text("        ", NamedTextColor.GRAY).append(goods));
            }
            case NOT_FOUND -> say(player, "未找到本人第 " + ch + " 章分档选奖回执，未开启盲盒，未发放任何物品。", NamedTextColor.RED);
            case NOT_AVAILABLE -> say(player, "该章盲盒当前不可开启（可能已开启或处于待人工核对状态），不会重复抽取或发放。", NamedTextColor.YELLOW);
            case INVALID_OR_LOCKED_CHOICE -> say(player, "无效选项或该章节选奖档位已锁定不可更改，未开启盲盒，未发放任何物品。", NamedTextColor.RED);
            case NOT_TECH_BOX_OPTION -> say(player, "该选项不是已冻结的科技盲盒，未发放任何物品。", NamedTextColor.RED);
            case PREFLIGHT_FAILED -> {
                String d = out.detail() == null ? "" : out.detail();
                String reason = d.contains("背包空位不足")
                        ? "背包空位不足，腾出空间后再开启盲盒（未锁定结果、未发放物品）。"
                        : "盲盒开启资格/背包预检未通过，未锁定结果也未发放任何物品；如研究尚未解锁，不会自动解锁研究，也不会因此锁死选奖。";
                say(player, reason, NamedTextColor.RED);
            }
            case LEDGER_CHANGED -> say(player, "选奖记录在预检后发生变化，未开启盲盒、未发放任何物品，请重新查看奖励后再试。", NamedTextColor.YELLOW);
            case LEDGER_FAULT -> {
                enterFault("科技盲盒账本故障: " + out.receiptId() + " (" + out.detail() + ")", null);
                say(player, "赛季账本处于故障保护状态，科技盲盒未确认完成，已暂停领取，请联系管理员核对。", NamedTextColor.RED);
            }
            case BEGIN_FAILED -> say(player, "科技盲盒预留失败，未执行背包写入，请稍后查看奖励状态，勿重复点击。", NamedTextColor.YELLOW);
            case IN_FLIGHT_READBACK_MISMATCH, NOT_WRITTEN_IN_FLIGHT, UNCERTAIN_IN_FLIGHT, CONFIRM_FAILED_IN_FLIGHT -> {
                enterFault("科技盲盒待人工核对: " + out.receiptId() + " code=" + out.code()
                        + " box=" + (out.result() == null ? "" : out.result().boxId()) + " (" + out.detail() + ")", null);
                say(player, "科技盲盒出现未完成或不确定项，已保留待人工核对（IN_FLIGHT）；结果已锁定，重试/重启不会重抽，请勿重复领取。", NamedTextColor.RED);
            }
            case REENTERED -> say(player, "正在处理领取请求，请勿重复点击。", NamedTextColor.YELLOW);
            case INTERNAL_ERROR -> {
                enterFault("科技盲盒内部异常: " + out.detail(), null);
                say(player, "科技盲盒处理异常，未确认完成；请勿重复领取，请联系管理员核对。", NamedTextColor.RED);
            }
            default -> say(player, "科技盲盒当前状态无法直接开启：" + out.code() + "，未重复发放。", NamedTextColor.YELLOW);
        }
    }

    private void executeTypedChoiceClaim(Player player, SeasonLedger sl, int ch, String choiceId) {
        Optional<PersistedChoiceReceipt> recOpt = sl.choiceReceipt(ch, player.getUniqueId());
        PersistedChoiceReceipt rec = recOpt.orElse(null);
        String effChoice = (choiceId != null && !choiceId.isBlank())
                ? choiceId : (rec == null ? null : rec.lockedChoiceId());
        if (rec != null && effChoice != null && sl.isFrozenTechBoxOption(ch, rec.tier(), effChoice)) {
            executeTechBoxClaim(player, sl, ch, choiceId);
            return;
        }
        ClassifiedRewardPayload selectedPayload = null;
        if (rec != null && effChoice != null && rec.options().containsKey(effChoice)) {
            selectedPayload = TypedChapterRewardModels.classifyRewardMap(rec.options().get(effChoice));
        }
        boolean previewPresent = rec != null && effChoice != null
                && new SlimefunChoiceDeliveryCoordinator(sl)
                        .previewChoice(ch, player.getUniqueId(), effChoice).isPresent();
        if (shouldRouteChoiceToSlimefun(previewPresent, rec, selectedPayload)) {
            executeSlimefunChoiceClaim(player, sl, ch, choiceId);
            return;
        }

        // Legacy vanilla/entitlement path only: pre-validate natively deliverable options
        // (blocks land/warp/stubs/invalid materials; frozen SF never reaches this branch).
        if (selectedPayload != null
                && (!isNativelyDeliverableChoice(selectedPayload, NativeSeasonRewardService::isValidNativeMaterial)||!rewardEntitlementsLive(selectedPayload))) {
            say(player, "该选项包含尚未接入原生交付的类型（如领地额度投影/盲盒/宠物桩或无效物品），暂不可领取。", NamedTextColor.RED);
            return;
        }

        final String choiceReceiptId = rec == null ? "" : rec.receiptId();
        // Refined only when the persisted choice receipt itself proves the high (35-point) tier; all other bottles default to research.
        final TaskExperienceBottle.Tier bottleTier = TaskExperienceBottle.forHighTier(ch >= 5 && rec != null && rec.tier() == TierQualification.TIER_35);
        DeliveryGateway nativeGateway = new DeliveryGateway() {
            private ItemStack[] stagedSnapshot;
            private ItemStack[] stagedSlots;

            @Override
            public boolean hasInventorySpace(UUID u, Map<String, Integer> items) {
                if (!player.getUniqueId().equals(u) || !player.isOnline()) return false;
                TreeMap<String, Integer> clean = new TreeMap<>();
                for (var e : items.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null || e.getValue() <= 0) return false;
                    if (TypedMementoCatalog.isChoiceDisplayMementoId(e.getKey())) {
                        if (e.getValue() != 1) return false;
                        Optional<MementoSpec> specOpt = TypedMementoCatalog.lookup(e.getKey(), ch);
                        if (specOpt.isEmpty()
                                || !NativeSeasonRewardService.isValidNativeMaterial(specOpt.get().baseMaterialName())) {
                            return false;
                        }
                    } else if (!NativeSeasonRewardService.isValidNativeMaterial(e.getKey())
                            || e.getValue() > MAX_ITEM_QUANTITY) {
                        return false;
                    }
                    clean.put(e.getKey(), e.getValue());
                }
                ItemStack[] orig = player.getInventory().getStorageContents();
                if (orig == null || orig.length == 0) return false;
                int empty = 0;
                for (ItemStack slot : orig) if (slot == null || slot.getType().isAir()) empty++;
                long req = 0;
                for (var e : clean.entrySet()) {
                    if (TypedMementoCatalog.isChoiceDisplayMementoId(e.getKey())) {
                        req += 1;
                    } else {
                        Material mat = Material.valueOf(e.getKey());
                        int max = Math.max(1, mat.getMaxStackSize());
                        req += (e.getValue() + (long) max - 1L) / max;
                    }
                }
                if (req > orig.length || req > empty) return false;

                ItemStack[] snap = cloneArray(orig);
                ItemStack[] slots = cloneArray(orig);
                int idx = 0;
                for (var e : clean.entrySet()) {
                    if (TypedMementoCatalog.isChoiceDisplayMementoId(e.getKey())) {
                        while (idx < slots.length && slots[idx] != null && !slots[idx].getType().isAir()) idx++;
                        if (idx >= slots.length) return false;
                        MementoSpec spec = TypedMementoCatalog.lookup(e.getKey(), ch).orElseThrow();
                        slots[idx++] = buildChoiceDisplayMementoStack(e.getKey(), choiceReceiptId, spec);
                    } else {
                        Material mat = Material.valueOf(e.getKey());
                        int max = Math.max(1, mat.getMaxStackSize());
                        int rem = e.getValue();
                        while (rem > 0) {
                            int n = Math.min(rem, max);
                            while (idx < slots.length && slots[idx] != null && !slots[idx].getType().isAir()) idx++;
                            if (idx >= slots.length) return false;
                            slots[idx++] = "EXPERIENCE_BOTTLE".equals(e.getKey())
                                    ? TaskExperienceBottle.create(bottleTier, n)
                                    : new ItemStack(mat, n);
                            rem -= n;
                        }
                    }
                }
                this.stagedSnapshot = snap;
                this.stagedSlots = slots;
                return true;
            }

            @Override
            public boolean deliverItems(UUID u, Map<String, Integer> items) {
                if (!player.getUniqueId().equals(u) || !player.isOnline() || stagedSlots == null) return false;
                ItemStack[] cur = player.getInventory().getStorageContents();
                if (!Arrays.equals(cur, stagedSnapshot)) return false;
                player.getInventory().setStorageContents(stagedSlots);
                return true;
            }

            @Override
            public void savePlayerData(UUID u) {
                if (player.getUniqueId().equals(u)) player.saveData();
            }
        };

        TypedRewardCoordinator coord = new TypedRewardCoordinator(sl, accountLedger, nativeGateway);
        ChoiceClaimOutcome out = coord.claimChapterChoice(ch, player.getUniqueId(), choiceId);
        switch (out.code()) {
            case COMPLETED -> {
                plugin.getLogger().info("[P3-TypedReward] AUDIT CHOICE_DELIVERED: receiptId=" + out.receiptId()
                        + " choice=" + out.lockedChoiceId() + " mat=" + out.materialStatus() + " ent=" + out.entitlementStatus());
                say(player, "已领取第 " + ch + " 章分档选奖（「" + choiceDisplayNameZh(out.lockedChoiceId()) + "」）。", NamedTextColor.GREEN);
            }
            case PARTIAL_PENDING_IN_FLIGHT -> {
                enterFault("分档选奖处于待人工核对状态: " + out.receiptId() + " (" + out.detail() + ")", null);
                say(player, "选奖发放出现未完成项，已保留待人工核对（IN_FLIGHT），请勿重复领取。", NamedTextColor.RED);
            }
            case UNRESOLVED_TYPED_STUB -> say(player, "该选项包含尚未开放原生发放的藏品/盲盒/伙伴桩，暂不可领取。", NamedTextColor.RED);
            case INSUFFICIENT_SPACE -> say(player, "背包空位不足（不丢地、不部分发放），请整理背包后重试。", NamedTextColor.RED);
            case INVALID_OR_LOCKED_CHOICE -> say(player, "无效选项或该章节选奖档位已锁定不可更改。", NamedTextColor.RED);
            default -> say(player, "无法领取该章节分档选奖：" + out.detail(), NamedTextColor.YELLOW);
        }
    }

    private void executeMementoClaim(Player player, SeasonLedger sl, int ch) {
        UUID uid = player.getUniqueId();
        Optional<PersistedMementoReceipt> opt = sl.mementoReceipt(ch, uid);
        if (opt.isEmpty()) {
            say(player, "未找到第 " + ch + " 章本人保底纪念回执。", NamedTextColor.RED);
            return;
        }
        PersistedMementoReceipt m = opt.get();
        if (m.status() == ReceiptStatus.DONE) {
            if(honors!=null)honors.refresh(player);
        reconcileMountRewards(player, sl);
            say(player, "该章保底纪念品已领取，不可重复发放。", NamedTextColor.GRAY);
            return;
        }
        if (m.status() == ReceiptStatus.IN_FLIGHT) {
            say(player, "该章保底纪念品处于待人工核对状态(IN_FLIGHT)，请勿重复领取。", NamedTextColor.YELLOW);
            return;
        }
        Optional<MementoSpec> specOpt = TypedMementoCatalog.lookup(m.mementoId(), ch);
        if (specOpt.isEmpty()) {
            say(player, "该纪念物未在已知原生映射目录中（已拒绝猜测发放）：" + m.mementoId(), NamedTextColor.RED);
            return;
        }
        MementoSpec spec = specOpt.get();
        if (!NativeSeasonRewardService.isValidNativeMaterial(spec.baseMaterialName())) {
            say(player, "纪念物基底物品在当前服务端无效，已拒绝发放。", NamedTextColor.RED);
            return;
        }

        // Preflight the full memento + optional small vanilla decoration kit BEFORE durable reservation.
        ItemStack[] orig = player.getInventory().getStorageContents();
        if (orig == null || orig.length == 0) {
            say(player, "无法读取玩家背包，无法领取纪念品。", NamedTextColor.RED);
            return;
        }
        List<ItemStack> pack = new ArrayList<>();
        try {
            pack.add(buildAuthenticMementoStack(m, spec));
            pack.addAll(ChapterDecorKit.items(plugin,ch,sl.p4ChapterExtraDecorJson(ch)));
        } catch(RuntimeException ex) {
            plugin.getLogger().warning("[P3Decor] "+ex.getMessage());
            say(player, "装饰奖励目录暂不可用，未消耗领取资格。", NamedTextColor.YELLOW);
            return;
        }
        List<Integer> free = new ArrayList<>();
        for (int i=0;i<orig.length;i++) if(orig[i]==null||orig[i].getType().isAir())free.add(i);
        if(free.size()<pack.size()){
            say(player, "背包空位不足：需要至少 "+pack.size()+" 个空位领取纪念品与装饰（不丢地）。", NamedTextColor.RED);
            return;
        }
        ItemStack[] snap = cloneArray(orig);
        ItemStack[] staged = cloneArray(orig);
        for(int i=0;i<pack.size();i++)staged[free.get(i)]=pack.get(i);
        // Phase 1: Durable reservation (AVAILABLE -> IN_FLIGHT)
        try {
            if (!sl.beginMementoClaim(ch, uid)) {
                say(player, "纪念品回执状态已变化，未发放任何物品。", NamedTextColor.RED);
                return;
            }
        } catch (Exception ex) {
            enterFault("纪念品预留持久化异常(" + m.receiptId() + ")", ex);
            say(player, "纪念品记录持久化异常，已转入待人工核对，请勿重复领取。", NamedTextColor.RED);
            return;
        }

        // Phase 2: Snapshot compare before mutating — MUST check rollback outcome & never mislead on failed rollback!
        if (!Arrays.equals(player.getInventory().getStorageContents(), snap)) {
            boolean rolledBack = false;
            try {
                rolledBack = sl.reconcileMementoInFlight(ch, uid, false);
            } catch (Exception ex) {
                enterFault("纪念品未发放回滚异常(" + m.receiptId() + ")", ex);
                say(player, "背包发生变化且回执回滚异常，已转入待人工核对(IN_FLIGHT)，请勿重复领取。", NamedTextColor.RED);
                return;
            }
            if (!rolledBack || sl.fault().isPresent()) {
                enterFault("纪念品未发放回滚失败(" + m.receiptId() + ")", null);
                say(player, "背包发生变化且回执回滚失败，已转入待人工核对(IN_FLIGHT)，请勿重复领取。", NamedTextColor.RED);
                return;
            }
            say(player, "背包在领取过程中发生变化，未发放纪念品（回执已安全恢复可领），请重试。", NamedTextColor.RED);
            return;
        }

        // Phase 3: Write inventory + saveData
        try {
            player.getInventory().setStorageContents(staged);
            player.saveData();
        } catch (Exception ex) {
            enterFault("纪念品背包发放或 saveData 异常(" + m.receiptId() + ")", ex);
            say(player, "纪念品发放出现异常，已转入待人工核对(IN_FLIGHT)，请勿重复领取。", NamedTextColor.RED);
            return;
        }

        // Phase 4: Durable commit DONE + local readback verification
        try {
            if (!sl.reconcileMementoInFlight(ch, uid, true)) {
                enterFault("纪念品确认 DONE 被拒绝(" + m.receiptId() + ")", null);
                say(player, "纪念品已发放但账本确认失败，已转入待人工核对，请勿重复领取。", NamedTextColor.GOLD);
                return;
            }
        } catch (Exception ex) {
            enterFault("纪念品确认 DONE 异常(" + m.receiptId() + ")", ex);
            say(player, "纪念品已发放但账本确认异常，已转入待人工核对，请勿重复领取。", NamedTextColor.GOLD);
            return;
        }

        Optional<PersistedMementoReceipt> rb = sl.mementoReceipt(ch, uid);
        if (rb.isEmpty() || rb.get().status() != ReceiptStatus.DONE || sl.fault().isPresent()) {
            enterFault("纪念品回读未确认 DONE(" + m.receiptId() + ")", null);
            say(player, "纪念品已发放但回读校验异常，请联系管理员核对，请勿重复领取。", NamedTextColor.GOLD);
            return;
        }

        plugin.getLogger().info("[P3-TypedReward] AUDIT MEMENTO_DELIVERED: receiptId=" + m.receiptId()
                + " mementoId=" + m.mementoId());
        say(player, "已领取第 " + ch + " 章保底纪念品：「" + displayLabel(m, spec) + "」。", NamedTextColor.GREEN);
        if(honors!=null)honors.refresh(player);
        reconcileMountRewards(player, sl);
    }

    private ItemStack buildAuthenticMementoStack(PersistedMementoReceipt m, MementoSpec spec) {
        return buildMementoStack(spec, m.mementoId(), m.receiptId(), displayLabel(m, spec));
    }

    /**
     * P3-123: builds the PDC-tagged display collectible for the three extra high-tier choice
     * collectibles. It is delivered through the existing typed-choice atomic material sub-receipt
     * and binds the PDC receipt tag to that exact choice receipt (no second ledger/receipt).
     */
    private ItemStack buildChoiceDisplayMementoStack(String mementoId, String choiceReceiptId, MementoSpec spec) {
        return buildMementoStack(spec, mementoId, choiceReceiptId, spec.defaultDisplayNameZh());
    }

    private ItemStack buildMementoStack(MementoSpec spec, String mementoId, String receiptId, String title) {
        ItemStack stack = new ItemStack(Material.valueOf(spec.baseMaterialName()), 1);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.text(title, NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(
                    Component.text(spec.subtitleZh(), NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false),
                    Component.text("永久纪念藏品（无管理权限）", NamedTextColor.DARK_GRAY).decoration(TextDecoration.ITALIC, false)));
            if (meta instanceof org.bukkit.inventory.meta.BannerMeta banner) {
                int chapter=spec.expectedChapterId();
                var color=switch(chapter){
                    case 1,5,16 -> org.bukkit.DyeColor.YELLOW;
                    case 2,7,15 -> org.bukkit.DyeColor.GREEN;
                    case 3 -> org.bukkit.DyeColor.WHITE;
                    case 4,6,8,11,12 -> org.bukkit.DyeColor.LIGHT_BLUE;
                    default -> org.bukkit.DyeColor.ORANGE;
                };
                var dark=chapter==3?org.bukkit.DyeColor.RED:org.bukkit.DyeColor.GRAY;
                banner.addPattern(new org.bukkit.block.banner.Pattern(dark,org.bukkit.block.banner.PatternType.BORDER));
                banner.addPattern(new org.bukkit.block.banner.Pattern(color,chapter==3?org.bukkit.block.banner.PatternType.STRAIGHT_CROSS:org.bukkit.block.banner.PatternType.RHOMBUS));
                if(chapter!=3)banner.addPattern(new org.bukkit.block.banner.Pattern(dark,org.bukkit.block.banner.PatternType.STRIPE_BOTTOM));
            }
            meta.setEnchantmentGlintOverride(true);
            meta.getPersistentDataContainer().set(mementoIdKey, PersistentDataType.STRING, mementoId);
            meta.getPersistentDataContainer().set(mementoReceiptKey, PersistentDataType.STRING, receiptId);
            CollectibleVisuals.memento(stack.getType(),meta,mementoId);
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private static String displayLabel(PersistedMementoReceipt m, MementoSpec spec) {
        String cleaned = NativeSeasonRewardService.safeText(m.label(), 40);
        return cleaned.isBlank() || cleaned.startsWith("MEMENTO_") ? spec.defaultDisplayNameZh() : cleaned;
    }

    // ------------------------------------------------------------------ Console-only explicit 3-state reconciliation

    List<String> handleConsolePendingCoupons(){
        if(accountLedger==null||accountLedger.fault().isPresent())return List.of("[P3] 权益券账本不可用");
        var rows=new ArrayList<String>();for(var tx:accountLedger.listPendingConsumeTxs())rows.add("PENDING "+tx.txId()+" player="+tx.player()+" kind="+tx.kind()+" amount="+tx.amount()+" purpose="+tx.purpose());
        if(rows.isEmpty())rows.add("[P3] 未发现待核对权益券事务");return rows;
    }
    List<String> handleConsoleReconcileCoupon(String[] args){
        if(!typedRewardsActive||accountLedger==null||accountLedger.fault().isPresent()||args.length!=5)return List.of("用法：wq season reconcile-coupon <txId> <UUID> <delivered|not-delivered>");
        try{UUID id=UUID.fromString(args[3]);if(Bukkit.getPlayer(id)!=null)return List.of("玩家仍在线，请先让其退出并核对实际到账或使用结果。");
            var tx=accountLedger.consumeTx(args[2]).orElse(null);if(tx==null||!tx.player().equals(id)||tx.state()!=AccountEntitlementLedger.ConsumeTxState.PENDING||!actorPolicy.allowsPlayerAction(id,false))return List.of("没有对应本人待核对事务。");
            String verdict=args[4];boolean ok;if(verdict.equalsIgnoreCase("delivered"))ok=accountLedger.commitConsume(tx.txId(),true);else if(verdict.equalsIgnoreCase("not-delivered"))ok=accountLedger.releaseConsume(tx.txId(),"console_verified_not_used");else return List.of("仅允许 delivered 或 not-delivered。");
            plugin.getLogger().info("[P3] AUDIT console coupon reconcile txId="+tx.txId()+" player="+id+" verdict="+verdict+" success="+ok);return List.of("[P3] 权益券对账结果："+ok);
        }catch(RuntimeException ex){return List.of("[P3] 账本对账失败："+ex.getClass().getSimpleName());}
    }
    public List<String> handleConsolePendingTyped() {
        Optional<SeasonLedger> slOpt = facade.seasonLedger();
        if (slOpt.isEmpty()) return List.of("[P3-TypedReward] seasonLedger unavailable");
        SeasonLedger sl = slOpt.get();
        List<PersistedChoiceReceipt> inChoices = sl.allChoiceReceipts().stream()
                .filter(c -> c.status() == ReceiptStatus.IN_FLIGHT).toList();
        List<PersistedMementoReceipt> inMementos = sl.allMementoReceipts().stream()
                .filter(m -> m.status() == ReceiptStatus.IN_FLIGHT).toList();
        List<TypedChapterRewardModels.PersistedBonusReceipt> inBonuses = sl.allBonusReceipts().stream()
                .filter(b -> b.status() == ReceiptStatus.IN_FLIGHT).toList();
        List<String> out = new ArrayList<>();
        out.add("[P3-TypedReward] IN_FLIGHT choices=" + inChoices.size() + " mementos=" + inMementos.size()
                + " bonusCoupons=" + inBonuses.size()
                + " fault=" + (fault == null ? "NONE" : fault));
        for (var b : inBonuses) {
            out.add("  BONUS receiptId=" + b.receiptId() + " ch=" + b.chapterId() + " tier=" + b.tier()
                    + " coupons=" + AccountEntitlementLedger.encodeEntitlements(b.coupons()));
        }
        for (var c : inChoices) {
            out.add("  CHOICE receiptId=" + c.receiptId() + " ch=" + c.chapterId() + " locked=" + c.lockedChoiceId()
                    + " mat=" + c.materialEffectStatus() + " ent=" + c.entitlementEffectStatus());
        }
        for (var m : inMementos) {
            out.add("  MEMENTO receiptId=" + m.receiptId() + " ch=" + m.chapterId() + " mementoId=" + m.mementoId());
        }
        for(var p4:sl.allP4WorldClaims())if(p4.status()==ReceiptStatus.IN_FLIGHT)
            out.add("  P4 receiptId="+p4.receiptId()+" chapter="+p4.chapter()+" kind="+p4.kind()+" locked="+p4.locked());
        return List.copyOf(out);
    }

    public List<String> handleConsoleReconcileP4(String[] args){
        if(!Bukkit.isPrimaryThread()||!typedRewardsActive||accountLedger==null||accountLedger.fault().isPresent()||args.length!=6)return List.of("wq season reconcile-p4 <chapter> <uuid> <auto|rank|tier> <delivered|not-delivered>");
        try{
            SeasonLedger sl=facade.seasonLedger().orElseThrow();int ch=Integer.parseInt(args[2]);UUID u=UUID.fromString(args[3]);String k=args[4];String verdict=args[5];
            if(!Set.of("delivered","not-delivered").contains(verdict))return List.of("需要明确物品实际发放结果。");
            var rec=sl.p4WorldClaim(ch,u,k).orElseThrow();
            if(rec.status()!=ReceiptStatus.IN_FLIGHT)return List.of("该回执不在待核对状态。");
            if(rec.selected().map(P4WorldRewardPolicy.Choice::box).orElse(false)&&sl.choiceReceipt(ch,u).map(x->x.status()!=ReceiptStatus.DONE).orElse(true))
                return List.of("原生盲盒先通过既有 reconcile-choice 核对，不能跳过。");
            if("delivered".equals(verdict)){
                TreeMap<EntitlementKind,Long> ent=new TreeMap<>();
                rec.coupons().forEach((id,n)->ent.merge(EntitlementKind.valueOf(id),n.longValue(),Math::addExact));
                for(var e:rec.items().entrySet()){
                    var payload=TypedChapterRewardModels.classifyRewardMap(Map.of(e.getKey(),e.getValue()));
                    payload.accountEntitlements().forEach((id,n)->ent.merge(id,n,Math::addExact));}
                if(!ent.isEmpty()&&!accountLedger.hasAppliedGrant(rec.receiptId()+":ent",u,ent))return List.of("权益回执未确认，不能完成。");
            }
            return List.of(sl.finishP4WorldClaim(ch,u,k,"delivered".equals(verdict))?"P4回执核对完成。":"P4核对失败。");
        }catch(RuntimeException ex){return List.of("P4核对失败："+ex.getClass().getSimpleName());}
    }

    public List<String> handleConsoleReconcileChoice(String[] args) {
        if (!typedRewardsActive || accountLedger == null) {
            return List.of("[P3-TypedReward] 类型化奖励写入未开启，拒绝执行类型化对账。");
        }
        if (args == null || args.length != 5) {
            return List.of("[P3-TypedReward] 用法：wq season reconcile-choice <章1-16> <playerUuid> <DELIVERED|NOT_DELIVERED|UNKNOWN>");
        }
        int ch;
        UUID uid;
        MaterialReconcileVerdict verdict;
        try {
            ch = Integer.parseInt(args[2]);
            uid = UUID.fromString(args[3]);
            verdict = MaterialReconcileVerdict.valueOf(args[4].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return List.of("[P3-TypedReward] 参数无效：" + ex.getMessage());
        }
        if (!actorPolicy.allowsPlayerAction(uid, false)) {
            return List.of("[P3-TypedReward] 当前账号不符合对账身份策略，已拒绝对账。");
        }
        SeasonLedger sl = facade.seasonLedger().orElseThrow();
        if (sl.techBoxResult(ch, uid).isPresent()) {
            if (Bukkit.getPlayer(uid) != null) return List.of("玩家仍在线，请退出后核对真实背包。");
            var box = new TechBoxClaimCoordinator(sl).reconcileInFlight(ch, uid, verdict);
            plugin.getLogger().info("[P3-TypedReward] AUDIT CONSOLE_RECONCILE_BOX: receiptId="+box.receiptId()+" verdict="+verdict+" code="+box.code());
            return List.of("[P3-TypedReward] 盲盒对账："+box.code()+" ("+box.detail()+")");
        }
        TypedRewardCoordinator coord = new TypedRewardCoordinator(sl, accountLedger, new DeliveryGateway() {
            @Override public boolean hasInventorySpace(UUID player, Map<String, Integer> items) { return false; }
            @Override public boolean deliverItems(UUID player, Map<String, Integer> items) { return false; }
            @Override public void savePlayerData(UUID player) {}
        });
        ChoiceClaimOutcome out = coord.reconcileInFlightChoice(ch, uid, verdict);
        plugin.getLogger().info("[P3-TypedReward] AUDIT CONSOLE_RECONCILE_CHOICE: receiptId=" + out.receiptId()
                + " verdict=" + verdict + " code=" + out.code()
                + " mat=" + out.materialStatus() + " ent=" + out.entitlementStatus());
        return List.of("[P3-TypedReward] 对账结果：receiptId=" + out.receiptId() + " code=" + out.code()
                + " mat=" + out.materialStatus() + " ent=" + out.entitlementStatus() + " (" + out.detail() + ")");
    }

    public List<String> handleConsoleReconcileMemento(String[] args) {
        if (!typedRewardsActive) {
            return List.of("[P3-TypedReward] 类型化奖励写入未开启，拒绝执行纪念品对账。");
        }
        if (args == null || args.length != 5) {
            return List.of("[P3-TypedReward] 用法：wq season reconcile-memento <章1-16> <playerUuid> <DELIVERED|NOT_DELIVERED|UNKNOWN>");
        }
        int ch;
        UUID uid;
        MaterialReconcileVerdict verdict;
        try {
            ch = Integer.parseInt(args[2]);
            uid = UUID.fromString(args[3]);
            verdict = MaterialReconcileVerdict.valueOf(args[4].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return List.of("[P3-TypedReward] 参数无效：" + ex.getMessage());
        }
        if (!actorPolicy.allowsPlayerAction(uid, false)) {
            return List.of("[P3-TypedReward] 当前账号不符合对账身份策略，已拒绝对账。");
        }
        SeasonLedger sl = facade.seasonLedger().orElseThrow();
        Optional<PersistedMementoReceipt> opt = sl.mementoReceipt(ch, uid);
        if (opt.isEmpty() || opt.get().status() != ReceiptStatus.IN_FLIGHT) {
            return List.of("[P3-TypedReward] 未找到处于 IN_FLIGHT 状态的纪念品回执。");
        }
        if (verdict == MaterialReconcileVerdict.UNKNOWN) {
            return List.of("[P3-TypedReward] verdict=UNKNOWN，保持 IN_FLIGHT（未修改账本）：receiptId=" + opt.get().receiptId());
        }
        boolean delivered = verdict == MaterialReconcileVerdict.DELIVERED;
        boolean ok = sl.reconcileMementoInFlight(ch, uid, delivered);
        plugin.getLogger().info("[P3-TypedReward] AUDIT CONSOLE_RECONCILE_MEMENTO: receiptId=" + opt.get().receiptId()
                + " verdict=" + verdict + " ok=" + ok);
        return List.of("[P3-TypedReward] 纪念品对账完成：receiptId=" + opt.get().receiptId()
                + " newStatus=" + (delivered ? "DONE" : "AVAILABLE") + " ok=" + ok);
    }

    private static ItemStack[] cloneArray(ItemStack[] src) {
        ItemStack[] out = new ItemStack[src.length];
        for (int i = 0; i < src.length; i++) out[i] = src[i] == null ? null : src[i].clone();
        return out;
    }

    private void enterFault(String reason, Throwable t) {
        if (fault == null) {
            fault = reason;
            if (t != null) plugin.getLogger().log(Level.SEVERE, "[P3-TypedReward] " + reason, t);
            else plugin.getLogger().severe("[P3-TypedReward] " + reason);
        }
    }

    private static void say(CommandSender s, String text, NamedTextColor color) {
        s.sendMessage(Component.text("[荒原奖励] ", NamedTextColor.GOLD).append(Component.text(text, color)));
    }

    @Override
    public void close() {
        if(mountRecovery!=null){mountRecovery.close();mountRecovery=null;}
        if(mountRewards!=null){mountRewards.close();mountRewards=null;}
        cancelDailyCouponStartup();
        if(dailyCoupons!=null){dailyCoupons.close();dailyCoupons=null;}
        if(honors!=null){try{honors.close();}catch(RuntimeException ignored){}honors=null;}
        try {
            if (travelCoupons != null) {
                try { travelCoupons.close(); }
                catch (RuntimeException | LinkageError ignored) {}
                travelCoupons = null;
            }
        } finally {
            try {
                if (eraRankCompletionListener != null) {
                    Runnable listener = eraRankCompletionListener;
                    eraRankCompletionListener = null;
                    try {
                        if (facade != null) facade.seasonLedger().ifPresent(sl -> sl.removeCompletionListener(listener));
                    } catch (RuntimeException | LinkageError ignored) {}
                }
                eraRankRuntime = null;
            } finally {
                try { if (landRewards != null) landRewards.close(); }
                finally { if (accountLedger != null) accountLedger.close(); }
            }
        }
    }
}
