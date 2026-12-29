package io.wasteland.tpacoupon;

import io.wasteland.progression.api.AccountEntitlementService;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import pt.henrique.tphandler.TPHandler;
import pt.henrique.tphandler.tpa.TpaManager;
import pt.henrique.tphandler.tpa.TpaRequest;
import pt.henrique.tphandler.tpa.TpaSession;
import pt.henrique.tphandler.tpa.TpaState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.UUID;

/**
 * P3-C4 QA-only durable bridge binding TPHandler 2.2.0 /tpa cooldown coupons
 * to 25's consume-only AccountEntitlementService via Bukkit ServicesManager.
 *
 * - ZERO in-memory grant, ZERO independent DB, ZERO public/console grant command.
 * - Normal /tpa remains completely untouched if AccountEntitlementService is unavailable.
 * - Preserves exact 23 rev1 hardened wrapper, session identity capture, bounded sweep, and short nonce.
 */
public final class TpaCouponDurablePlugin extends JavaPlugin implements Listener, TabExecutor {
    private static final String COOLDOWN_BYPASS_PERM = "tphandler.bypass.cooldown";
    private static final List<String> ALL_BYPASS_PERMS = List.of(
            "tphandler.bypass.cooldown",
            "tphandler.bypass.warmup",
            "tphandler.bypass.cost",
            "tphandler.bypass.combat"
    );

    private boolean productionMode;
    private io.wasteland.progression.WastelandProgression progression;
    private TPHandler tpHandler;
    private PluginCommand tpaCommand;
    private CommandExecutor originalExecutor;
    private TabCompleter originalTabCompleter;
    private TabCompleter installedTabCompleter;
    private CommandExecutor installedWrapper;
    private PluginCommand acceptCommand;
    private CommandExecutor originalAccept, installedAccept;
    private java.lang.reflect.Method nativeFastTeleport;
    private boolean fastEnabled;
    private NicknameLangBridge nicknameLang;
    private static final String NATIVE_SHA="0523446c54c71c554424a4bacd0659769829d4bbac7d63f16e1c31f8adc9f535";
    private static boolean combatClear(Player p){return io.wasteland.progression.api.CouponCombatGate.clear(p);}
    private DurableAccountEntitlementBridge bridge;
    private TpaCouponCore core;
    private BukkitTask activeSweepTask;
    private final List<UUID> trackedRequesters = new ArrayList<>();
    record IncomingPrompt(TpaRequest request, String token) {
        boolean matches(UUID actor,String supplied,TpaRequest live,boolean permitted){
            return permitted&&("wak-"+token).equals(supplied)&&live==request&&live!=null&&!live.isExpired()&&actor.equals(live.getTargetUuid());
        }
    }
    private final java.util.Map<UUID,IncomingPrompt> incomingPrompts = new java.util.HashMap<>();

    // Only add buttons after the original executor has actually created a request.
    private void notifyIncomingRequest(UUID senderId) {
        TpaManager mgr=tpHandler.getTpaManager();
        Player sender=Bukkit.getPlayer(senderId);
        if(sender==null)return;
        for(Player target:Bukkit.getOnlinePlayers()){
            UUID targetId=target.getUniqueId();
            TpaRequest request=mgr.getRequestForTarget(targetId);
            if(request==null||request.isExpired()||!senderId.equals(request.getSenderUuid())||!targetId.equals(request.getTargetUuid()))continue;
            IncomingPrompt old=incomingPrompts.get(targetId);
            if(old!=null&&old.request()==request)return;
            if(!target.hasPermission("tphandler.tpaccept")&&!target.hasPermission("tphandler.tpdeny"))return;
            String token=UUID.randomUUID().toString();
            incomingPrompts.put(targetId,new IncomingPrompt(request,token));
            String name=progression==null?sender.getName():progression.friendlyPlayerName(senderId,sender.getName());
            long seconds=Math.max(1,(request.getExpiresAt()-System.currentTimeMillis()+999)/1000);
            Component line=nicknameLang!=null?Component.empty():Component.text(name+" 请求传送到你身边（"+seconds+"秒内有效） ",NamedTextColor.GRAY);
            if(target.hasPermission("tphandler.tpaccept"))line=line.append(Component.text("[接受]",NamedTextColor.GREEN)
                .clickEvent(ClickEvent.runCommand("/tpaccept wak-"+token)).hoverEvent(HoverEvent.showText(Component.text("接受本次请求"))));
            if(target.hasPermission("tphandler.tpdeny"))line=line.append(Component.text(" [拒绝]",NamedTextColor.RED)
                .clickEvent(ClickEvent.runCommand("/tpdeny wak-"+token)).hoverEvent(HoverEvent.showText(Component.text("拒绝本次请求"))));
            target.sendMessage(line);
            return;
        }
    }

    // Validate the live native request object and target-bound nonce before routing to the original command.
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void onResponseButton(PlayerCommandPreprocessEvent event){
        String[] parts=event.getMessage().trim().split("\\s+",-1);
        if(parts.length!=2||!parts[1].startsWith("wak-"))return;
        String command=parts[0].toLowerCase(Locale.ROOT);
        if(!command.equals("/tpaccept")&&!command.equals("/tpdeny"))return;
        Player target=event.getPlayer();UUID id=target.getUniqueId();
        IncomingPrompt prompt=incomingPrompts.get(id);
        TpaRequest live=tpHandler.getTpaManager().getRequestForTarget(id);
        if(prompt==null||!prompt.matches(id,parts[1],live,target.hasPermission("tphandler."+command.substring(1)))){
            event.setCancelled(true);
            target.sendMessage(Component.text("此传送请求已失效或已处理。请等待新的请求。",NamedTextColor.YELLOW));
            return;
        }
        incomingPrompts.remove(id);
        event.setMessage(command); // preserves native executor, permission, coupon and deny monitor
    }

    @Override
    public void onEnable() {
        Path root;
        try {
            root = Bukkit.getWorldContainer().toPath().toRealPath();
        } catch (IOException e) {
            getLogger().severe("P3_TPA_DURABLE_REFUSED: realpath error: " + e.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        Path marker = root.resolve(TpaCouponCore.REQUIRED_MARKER_FILE);
        boolean isSymlink = Files.isSymbolicLink(marker);
        boolean isRegularNoFollow = Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS);
        String content = null;
        if (isRegularNoFollow && !isSymlink) {
            try {
                content = Files.readString(marker, StandardCharsets.UTF_8);
            } catch (IOException e) {
                isRegularNoFollow = false;
            }
        }
        Plugin rawTp = Bukkit.getPluginManager().getPlugin("TPHandler");
        String tpVer = rawTp != null ? rawTp.getPluginMeta().getVersion() : null;
        PluginCommand cmd = (rawTp instanceof TPHandler tph) ? tph.getCommand("tpa") : null;
        CommandExecutor origExec = cmd != null ? cmd.getExecutor() : null;
        String execClass = origExec != null ? origExec.getClass().getName() : null;

        Plugin rawWp = Bukkit.getPluginManager().getPlugin("WastelandProgression");
        if(rawWp instanceof io.wasteland.progression.WastelandProgression wp)progression=wp;
        productionMode=!Files.exists(marker,LinkOption.NOFOLLOW_LINKS)&&progression!=null&&progression.isEnabled()&&progression.isProductionCouponBridgeAllowed()
                &&TpaCouponCore.REQUIRED_TPHANDLER_VERSION.equals(tpVer)&&TpaCouponCore.EXPECTED_TPA_EXECUTOR_CLASS.equals(execClass);
        if (!(rawTp instanceof TPHandler tph) || !tph.isEnabled()
                || !(productionMode||TpaCouponCore.isEnvAllowed(isRegularNoFollow, isSymlink, content, Bukkit.getIp(), Bukkit.getPort(), tpVer, execClass))) {
            getLogger().severe("P3_TPA_DURABLE_REFUSED: requires active approved progression or isolated QA, TPHandler 2.2.0, exact TpaCommand");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        if (rawWp == null || !rawWp.isEnabled()) {
            getLogger().severe("P3_TPA_DURABLE_REFUSED: WastelandProgression unavailable/disabled");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        for (String node : ALL_BYPASS_PERMS) {
            Permission perm = Bukkit.getPluginManager().getPermission(node);
            if (perm != null && (perm.getDefault() == PermissionDefault.TRUE || perm.getDefault() == PermissionDefault.NOT_OP)) {
                getLogger().severe("P3_TPA_DURABLE_REFUSED: unsafe default on " + node + "=" + perm.getDefault());
                Bukkit.getPluginManager().disablePlugin(this);
                return;
            }
        }

        // Dynamic lookup from Bukkit ServicesManager (never caches stale classloader/service across reload)
        this.bridge = new DurableAccountEntitlementBridge(
                () -> Bukkit.getServicesManager().load(AccountEntitlementService.class),
                msg -> getLogger().warning(msg)
        );
        if (!this.bridge.isServiceAvailable()) {
            getLogger().warning("P3_TPA_DURABLE_NOTE: AccountEntitlementService currently unavailable; normal /tpa untouched and coupons fail closed.");
        }

        this.tpHandler = tph;
        // Version-bound display adapter: independent of the coupon bridge and native teleport execution.
        try {
            Path jar=root.resolve("plugins/TPHandler-2.2.0.jar");
            if(progression!=null&&Files.isRegularFile(jar)&&java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar))).equals(NATIVE_SHA)){
                nicknameLang=NicknameLangBridge.install(tph,progression::friendlyPlayerLogin);
                getLogger().info("TPA_NICKNAME_DISPLAY_READY");
            }
        }catch(Exception|LinkageError ex){getLogger().warning("TPA_NICKNAME_DISPLAY_UNAVAILABLE "+ex.getClass().getSimpleName());}
        this.tpaCommand = cmd;
        this.originalExecutor = origExec;
        this.originalTabCompleter = cmd.getTabCompleter();
        this.core = new TpaCouponCore(this.bridge);
        io.wasteland.progression.api.CouponCombatGate.install(progression);
        if(progression.getConfig().getBoolean("instant-tpa-coupon-enabled",false))try{
            Path jar=root.resolve("plugins/TPHandler-2.2.0.jar");
            if(!Files.isRegularFile(jar)||!java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar))).equals(NATIVE_SHA))throw new IllegalStateException("native jar fingerprint");
            if(tph.getConfig().getInt("tpa.accept-countdown-seconds",0)!=0)throw new IllegalStateException("native accept countdown");
            acceptCommand=tph.getCommand("tpaccept");originalAccept=acceptCommand==null?null:acceptCommand.getExecutor();
            if(originalAccept==null||!originalAccept.getClass().getName().equals("pt.henrique.tphandler.command.TpacceptCommand"))throw new IllegalStateException("native accept executor");
            nativeFastTeleport=TpaManager.class.getDeclaredMethod("executeTeleport",TpaSession.class);if(!nativeFastTeleport.trySetAccessible())throw new IllegalStateException("native teleport inaccessible");
            installedAccept=this::handleWrappedAccept;acceptCommand.setExecutor(installedAccept);fastEnabled=true;
            getLogger().info("TPA_COUPON_INSTANT_READY native=2.2.0 sha pinned");
        }catch(Exception|LinkageError ex){fastEnabled=false;getLogger().warning("TPA_COUPON_INSTANT_UNAVAILABLE existing cooldown-only mode retained: "+ex.getClass().getSimpleName());}

        this.installedWrapper = this::handleWrappedTpa;
        this.tpaCommand.setExecutor(this.installedWrapper);
        this.installedTabCompleter=this::completeWrappedTpa;
        this.tpaCommand.setTabCompleter(this.installedTabCompleter);

        Bukkit.getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("p3tpacoupon")).setExecutor(this);
        getLogger().info("P3_TPA_DURABLE_READY version=1.0.0-p3 mode="+(productionMode?"production":"qa")+" wp=" + rawWp.getPluginMeta().getVersion()
                + " svcAvailable=" + this.bridge.isServiceAvailable()
                + " bypassEnabled=" + tph.getConfig().getBoolean("bypass.enabled", true));
    }

    @Override
    public void onDisable() {
        stopSweep();
        if(nicknameLang!=null){try{nicknameLang.close();}catch(RuntimeException e){getLogger().warning("Nickname display restore: "+e.getClass().getSimpleName());}nicknameLang=null;}
        if(acceptCommand!=null&&acceptCommand.getExecutor()==installedAccept&&originalAccept!=null)acceptCommand.setExecutor(originalAccept);
        fastEnabled=false;
        if (this.tpaCommand != null && this.tpaCommand.getExecutor() == this.installedWrapper && this.originalExecutor != null) {
            this.tpaCommand.setExecutor(this.originalExecutor);
            if(this.tpaCommand.getTabCompleter()==this.installedTabCompleter)this.tpaCommand.setTabCompleter(this.originalTabCompleter);
        }
        if (this.core != null) {
            this.core.markAllActiveAmbiguousOnShutdown();
        }
        this.trackedRequesters.clear();
        incomingPrompts.clear();
    }

    private boolean eligibleCouponActor(Player player){
        if(player==null||!player.isOnline()||player.isOp()||player.getGameMode()!=org.bukkit.GameMode.SURVIVAL)return false;
        if(productionMode)return progression!=null&&progression.isProductionCouponBridgeAllowed()&&io.wasteland.progression.season.SeasonPluginGate.isProductionPlayerIdentity(player.getUniqueId());
        return TpaCouponCore.isAllowedQaIdentity(player.getName(),player.getUniqueId());
    }
    private boolean hasAnyPermanentBypass(Player player) {
        if (player.isOp()) return true;
        for (String node : ALL_BYPASS_PERMS) {
            if (player.hasPermission(node)) return true;
        }
        return false;
    }

    private boolean isInCombatBlocked(Player player) {
        return !combatClear(player)||tpHandler.getConfig().getBoolean("combatlog.deny-if-in-combat", true)
                && tpHandler.getCombatLogHook().isInCombat(player);
    }

    private boolean handleWrappedTpa(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            return originalExecutor.onCommand(sender, command, label, args);
        }
        if (TpaCouponCore.hasMalformedCouponArg(args)) {
            player.sendMessage(Component.text("无效的 TPA 免冷却券参数。", NamedTextColor.RED));
            return true;
        }
        // Alias resolution is only a lookup, before the original native request and coupon validation.
        if(args.length>0&&!args[0].equalsIgnoreCase("cancel")&&progression!=null&&progression.isEnabled()&&Bukkit.getPlayerExact(args[0])==null){
            UUID id=progression.resolvePlayerNickname(args[0]);
            if(id!=null){Player target=Bukkit.getPlayer(id);
                if(target==null||!target.isOnline()||!player.canSee(target)){player.sendMessage(Component.text("该昵称的玩家当前不在线。",NamedTextColor.RED));return true;}
                args=args.clone();args[0]=target.getName();
            }
        }
        String couponToken = TpaCouponCore.extractCouponToken(args);
        if (couponToken != null) {
            return handleCouponTpa(player, command, label, args[0], couponToken);
        }

        if(args.length==2&&args[1].equalsIgnoreCase("fast")){
            if(!fastEnabled){player.sendMessage(Component.text("即时TPA权益暂不可用，可以继续普通 /tpa。",NamedTextColor.YELLOW));return true;}
            Player target=Bukkit.getPlayerExact(args[0]);if(target==null||!eligibleCouponActor(player)||!eligibleCouponActor(target)||target.equals(player)||!player.canSee(target)||isInCombatBlocked(player)||isInCombatBlocked(target)){player.sendMessage(Component.text("目标无效、玩家交战中或暂不能使用权益券。",NamedTextColor.RED));return true;}
            var nonce=core.issueFastNonce(player.getUniqueId(),target.getUniqueId(),target.getName(),player.hasPermission("tphandler.tpa"),hasAnyPermanentBypass(player),tpHandler.getConfig().getBoolean("bypass.enabled",true),System.currentTimeMillis());
            if(nonce==null){player.sendMessage(Component.text("没有可用权益券或已有待处理请求，请稍后重试。",NamedTextColor.YELLOW));return true;}
            return handleCouponTpa(player,command,label,target.getName(),nonce.token());
        }
        UUID requesterUuid = player.getUniqueId();
        TpaManager mgr = tpHandler.getTpaManager();
        boolean wasCancel = args.length >= 1 && "cancel".equalsIgnoreCase(args[0]);
        boolean hadOutgoingBefore = mgr.hasOutgoingRequest(requesterUuid);
        boolean onCooldownBefore = mgr.isOnCooldown(requesterUuid);
        int remainingBefore = onCooldownBefore ? mgr.getRemainingCooldown(requesterUuid) : 0;

        boolean handled = originalExecutor.onCommand(sender, command, label, args);
        if(!wasCancel&&!hadOutgoingBefore)notifyIncomingRequest(requesterUuid);

        if (wasCancel) {
            if (!mgr.hasOutgoingRequest(requesterUuid) && !mgr.hasActiveSession(requesterUuid)) {
                var fin = core.releaseIfBeforeTeleport(requesterUuid, "requester_cancelled");
                if (fin != null) {
                    getLogger().info("TPA_COUPON_CANCEL tx=" + fin.txId() + " state=" + fin.state());
                    trackedRequesters.remove(requesterUuid);
                    maybeStopSweep();
                }
            }
            return handled;
        }

        if (args.length == 1
                && bridge.isServiceAvailable()
                && tpHandler.getConfig().getBoolean("tpa.enabled", true)
                && !hadOutgoingBefore
                && !mgr.hasOutgoingRequest(requesterUuid)
                && !mgr.hasActiveSession(requesterUuid)
                && onCooldownBefore
                && remainingBefore > 0
                && !hasAnyPermanentBypass(player)
                && eligibleCouponActor(player)) {
            Player target = Bukkit.getPlayerExact(args[0]);
            if (target != null && target.isOnline() && !target.equals(player)
                    && eligibleCouponActor(target)
                    && mgr.getRequestForTarget(target.getUniqueId()) == null
                    && !mgr.hasActiveSession(target.getUniqueId())
                    && !isInCombatBlocked(player)&&!isInCombatBlocked(target)
                    && !tpHandler.getTeleportManager().hasActiveWarmup(requesterUuid)) {
                boolean bypassEnabled = tpHandler.getConfig().getBoolean("bypass.enabled", true);
                var nonce = core.maybeIssuePromptNonce(
                        requesterUuid,
                        target.getUniqueId(),
                        target.getName(),
                        remainingBefore,
                        player.hasPermission("tphandler.tpa"),
                        false,
                        bypassEnabled,
                        System.currentTimeMillis()
                );
                if (nonce != null) {
                    long avail = bridge.getAvailableBalance(requesterUuid);
                    Component btn = Component.text("[点击使用 1 张 TPA 免冷却券 → " + (progression==null?target.getName():progression.friendlyPlayerName(target.getUniqueId(),target.getName())) + "]", NamedTextColor.GREEN)
                            .clickEvent(ClickEvent.runCommand("/tpa " + target.getName() + " " + TpaCouponCore.TOKEN_PREFIX + nonce.token()))
                            .hoverEvent(HoverEvent.showText(Component.text((fastEnabled?"免冷却与5秒前摇（可用: ":"仅免本次冷却（可用: ")+avail+"）；保留对方同意、安全检查与战斗限制",NamedTextColor.GRAY)));
                    player.sendMessage(btn);
                }
            }
        }
        return handled;
    }

    private List<String> completeWrappedTpa(CommandSender sender,Command cmd,String label,String[] args){
        if(args.length==2&&fastEnabled&&sender instanceof Player&&"fast".startsWith(args[1].toLowerCase(Locale.ROOT)))return List.of("fast");
        List<String> nativeList=originalTabCompleter!=null?originalTabCompleter.onTabComplete(sender,cmd,label,args)
                :originalExecutor instanceof TabCompleter tc?tc.onTabComplete(sender,cmd,label,args):null;
        if(!(sender instanceof Player player)||!sender.hasPermission("tphandler.tpa")||args.length!=1||progression==null||!progression.isEnabled())return nativeList;
        String prefix=args[0].toLowerCase(Locale.ROOT);
        Set<String> result=new LinkedHashSet<>();
        if(nativeList!=null)result.addAll(nativeList);
        else for(Player p:Bukkit.getOnlinePlayers())if(!p.equals(player)&&player.canSee(p)&&p.getName().toLowerCase(Locale.ROOT).startsWith(prefix))result.add(p.getName());
        for(Player p:Bukkit.getOnlinePlayers())if(!p.equals(player)&&player.canSee(p)){
            String n=progression.playerNickname(p.getUniqueId());
            if(!n.isEmpty()&&n.toLowerCase(Locale.ROOT).startsWith(prefix))result.add(n);
        }
        return new ArrayList<>(result);
    }

    private boolean handleCouponTpa(Player player, Command command, String label, String targetName, String rawToken) {
        UUID requesterUuid = player.getUniqueId();
        if (!eligibleCouponActor(player)) {
            player.sendMessage(Component.text("当前账号或玩家状态不允许使用免冷却券。", NamedTextColor.RED));
            return true;
        }
        if (!bridge.isServiceAvailable()) {
            player.sendMessage(Component.text("权益账本暂不可用，免冷却券未扣除。", NamedTextColor.RED));
            return true;
        }
        if (!tpHandler.getConfig().getBoolean("tpa.enabled", true)) {
            player.sendMessage(Component.text("TPA 当前未启用，免冷却券未扣除。", NamedTextColor.RED));
            return true;
        }
        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null || !target.isOnline() || target.equals(player)
                || !eligibleCouponActor(target)) {
            player.sendMessage(Component.text("目标无效或不在线，免冷却券未扣除。", NamedTextColor.RED));
            return true;
        }
        TpaManager mgr = tpHandler.getTpaManager();
        if (mgr.hasOutgoingRequest(requesterUuid)
                || mgr.getRequestForTarget(target.getUniqueId()) != null
                || mgr.hasActiveSession(requesterUuid)
                || mgr.hasActiveSession(target.getUniqueId())
                || tpHandler.getTeleportManager().hasActiveWarmup(requesterUuid)
                || isInCombatBlocked(player)||isInCombatBlocked(target)) {
            player.sendMessage(Component.text("当前状态不可发起 TPA（存在待处理请求/会话/前摇或战斗中），免冷却券未扣除。", NamedTextColor.RED));
            return true;
        }

        boolean bypassEnabled = tpHandler.getConfig().getBoolean("bypass.enabled", true);
        boolean isOnCooldown = mgr.isOnCooldown(requesterUuid);
        boolean hasTpaPerm = player.hasPermission("tphandler.tpa");
        boolean permanentBypass = hasAnyPermanentBypass(player);
        long now = System.currentTimeMillis();

        var decision = core.consumeAndReserve(
                rawToken, requesterUuid, target.getUniqueId(),
                hasTpaPerm, permanentBypass, bypassEnabled, isOnCooldown, now
        );
        if (decision.status() == TpaCouponCore.TokenConsumeStatus.USE_NORMAL_NO_CHARGE) {
            player.sendMessage(Component.text("冷却已结束，直接发起普通 /tpa（不消耗券）。", NamedTextColor.GRAY));
            boolean handled=originalExecutor.onCommand(player, command, label, new String[]{targetName});
            notifyIncomingRequest(requesterUuid);
            return handled;
        }
        if (decision.status() != TpaCouponCore.TokenConsumeStatus.PROCEED_USE_COUPON) {
            player.sendMessage(Component.text("无法使用免冷却券: " + decision.safeMessage(), NamedTextColor.RED));
            return true;
        }

        TpaRequest preExisting = mgr.getRequestForTarget(target.getUniqueId());
        String txId = decision.txId();
        PermissionAttachment scoped = null;
        boolean threw = false;
        long callStart = System.currentTimeMillis();
        try {
            scoped = player.addAttachment(this);
            scoped.setPermission(COOLDOWN_BYPASS_PERM, true);
            player.recalculatePermissions();
            originalExecutor.onCommand(player, command, label, new String[]{targetName});
        } catch (RuntimeException | LinkageError ex) {
            threw = true;
            getLogger().warning("TPA coupon dispatch exception tx=" + txId + " err=" + ex.getClass().getSimpleName());
        } finally {
            if (scoped != null) {
                try {
                    player.removeAttachment(scoped);
                } catch (IllegalArgumentException ignored) {}
                player.recalculatePermissions();
            }
        }

        TpaRequest observed = mgr.getRequestForTarget(target.getUniqueId());
        boolean hasOutOrSess = mgr.hasOutgoingRequest(requesterUuid) || mgr.hasActiveSession(requesterUuid);
        TpaCouponCore.RequestIdentity id = observed == null ? null : new TpaCouponCore.RequestIdentity(
                observed, observed.getSenderUuid(), observed.getTargetUuid(),
                observed.getCreatedAt(), observed.getExpiresAt(), observed.isExpired()
        );
        var outcome = core.afterNativeExecute(txId, requesterUuid, target.getUniqueId(), preExisting, callStart, threw, hasOutOrSess, id);
        if (outcome == TpaCouponCore.DispatchOutcome.REQUEST_VERIFIED_TRACKING) {
            if (!trackedRequesters.contains(requesterUuid)) {
                trackedRequesters.add(requesterUuid);
            }
            ensureSweepRunning();
            notifyIncomingRequest(requesterUuid);
        }
        getLogger().info("TPA_COUPON_DISPATCH tx=" + txId + " outcome=" + outcome);
        return true;
    }

    // Only intercept an acceptance of the exact durably reserved coupon request.
    private boolean handleWrappedAccept(CommandSender sender,Command command,String label,String[] args){
        if(!fastEnabled||!(sender instanceof Player target))return originalAccept.onCommand(sender,command,label,args);
        var track=core.findByTarget(target.getUniqueId());TpaManager mgr=tpHandler.getTpaManager();
        if(track==null||mgr.getRequestForTarget(target.getUniqueId())!=track.capturedRequestRef)return originalAccept.onCommand(sender,command,label,args);
        Player requester=Bukkit.getPlayer(track.requesterUuid);
        if(requester==null||!eligibleCouponActor(requester)||!eligibleCouponActor(target)||isInCombatBlocked(requester)||isInCombatBlocked(target)){
            mgr.cancelOutgoingRequest(track.requesterUuid);var fin=core.releaseIfBeforeTeleport(track.requesterUuid,"combat_before_accept");if(fin!=null){trackedRequesters.remove(track.requesterUuid);maybeStopSweep();}
            target.sendMessage(Component.text("一方处于战斗或不可传送状态，请脱离战斗后重试；未扣券。",NamedTextColor.RED));return true;
        }
        boolean result=originalAccept.onCommand(sender,command,label,args);
        TpaSession accepted=mgr.getSessionByRequester(track.requesterUuid);
        if(accepted!=null){
            if(accepted.getState()==TpaState.WARMUP)tryFinishFast(track.requesterUuid,track.targetUuid);
            else Bukkit.getScheduler().runTaskLater(this,()->{tryFinishFast(track.requesterUuid,track.targetUuid);TpaSession after=mgr.getSessionByRequester(track.requesterUuid);if(after==accepted&&after.getState()==TpaState.ACCEPT_COUNTDOWN)Bukkit.getScheduler().runTaskLater(this,()->{tryFinishFast(track.requesterUuid,track.targetUuid);TpaSession last=mgr.getSessionByRequester(track.requesterUuid);if(last==accepted&&last.getState()==TpaState.ACCEPT_COUNTDOWN)mgr.cancelSession(last,pt.henrique.tphandler.tpa.CancelReason.REQUESTER_CANCELLED);},1L);},1L);
        }
        return result;
    }
    private void tryFinishFast(UUID requesterId,UUID targetId){
        var track=core.getActiveTrack(requesterId);TpaManager mgr=tpHandler.getTpaManager();TpaSession session=mgr.getSessionByRequester(requesterId);
        if(track==null||!track.targetUuid.equals(targetId)||session==null||!session.getRequester().equals(requesterId)||!session.getTarget().equals(targetId)||session.getState()!=TpaState.WARMUP)return;
        core.sweepTrack(requesterId,null,session,session.getRequester(),session.getTarget(),toCoreState(session.getState()),System.currentTimeMillis());
        if(track.capturedSessionRef!=session)return;
        Player requester=Bukkit.getPlayer(requesterId),target=Bukkit.getPlayer(targetId);
        if(requester==null||target==null||!eligibleCouponActor(requester)||!eligibleCouponActor(target)||isInCombatBlocked(requester)||isInCombatBlocked(target)){
            mgr.cancelSession(session,pt.henrique.tphandler.tpa.CancelReason.REQUESTER_COMBAT);return;
        }
        try{
            if(session.getWarmupTask()!=null)session.getWarmupTask().cancel();if(session.getBossBarTask()!=null)session.getBossBarTask().cancel();
            nativeFastTeleport.invoke(mgr,session);
        }catch(Exception|LinkageError ex){getLogger().warning("TPA_COUPON_INSTANT_ERROR "+ex.getClass().getSimpleName());if(session.getState()==TpaState.WARMUP)mgr.cancelSession(session,pt.henrique.tphandler.tpa.CancelReason.REQUESTER_CANCELLED);}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void couponCombatBeforeTeleport(PlayerTeleportEvent event){
        if(event.getCause()!=PlayerTeleportEvent.TeleportCause.PLUGIN)return;var track=core.getActiveTrack(event.getPlayer().getUniqueId());if(track==null)return;
        var session=tpHandler.getTpaManager().getSessionByRequester(track.requesterUuid);if(session==null||session.getState()!=TpaState.TELEPORTING||!session.getTarget().equals(track.targetUuid))return;
        Player target=Bukkit.getPlayer(track.targetUuid);if(target==null||isInCombatBlocked(event.getPlayer())||isInCombatBlocked(target))event.setCancelled(true);
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        if (event.getTo() == null || event.getCause() != PlayerTeleportEvent.TeleportCause.PLUGIN) return;
        Player player = event.getPlayer();
        UUID requesterUuid = player.getUniqueId();
        TpaCouponCore.ActiveTrack track = core.getActiveTrack(requesterUuid);
        if (track == null) return;

        TpaSession session = tpHandler.getTpaManager().getSessionByRequester(requesterUuid);
        if (session == null || session.getState() != TpaState.TELEPORTING) return;

        Player target = Bukkit.getPlayer(track.targetUuid);
        if (target == null || !target.isOnline()) return;

        Location targetLoc = target.getLocation();
        Location to = event.getTo();
        boolean marked = core.markTeleportSeen(
                requesterUuid,
                session,
                session.getRequester(),
                session.getTarget(),
                true,
                true,
                event.getFrom().getWorld().getName(),
                to.getWorld().getName(),
                targetLoc.getWorld().getName(),
                targetLoc.getX(), targetLoc.getY(), targetLoc.getZ(),
                to.getX(), to.getY(), to.getZ()
        );
        if (!marked) return;

        String txId = track.txId;
        Bukkit.getScheduler().runTask(this, () -> {
            TpaCouponCore.NativeSessionState capState = toCoreState(session.getState());
            Player nowPlayer = Bukkit.getPlayer(requesterUuid);
            boolean online = nowPlayer != null && nowPlayer.isOnline();
            String world = online ? nowPlayer.getWorld().getName() : null;
            double x = online ? nowPlayer.getLocation().getX() : 0;
            double y = online ? nowPlayer.getLocation().getY() : 0;
            double z = online ? nowPlayer.getLocation().getZ() : 0;
            var fin = core.confirmArrivalNextTick(requesterUuid, capState, online, world, x, y, z);
            trackedRequesters.remove(requesterUuid);
            maybeStopSweep();
            getLogger().info("TPA_COUPON_ARRIVAL tx=" + txId + " fin=" + (fin == null ? "null" : fin.state() + ":" + fin.detail()));
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCommandPre(PlayerCommandPreprocessEvent event) {
        String raw = event.getMessage().toLowerCase(Locale.ROOT).trim();
        UUID actor = event.getPlayer().getUniqueId();
        if (raw.equals("/tpcancel") || raw.equals("/tphandler:tpcancel")) {
            Bukkit.getScheduler().runTask(this, () -> {
                if (!tpHandler.getTpaManager().hasOutgoingRequest(actor)
                        && !tpHandler.getTpaManager().hasActiveSession(actor)) {
                    var fin = core.releaseIfBeforeTeleport(actor, "tpcancel");
                    if (fin != null) {
                        getLogger().info("TPA_COUPON_CANCEL tx=" + fin.txId() + " state=" + fin.state());
                        trackedRequesters.remove(actor);
                        maybeStopSweep();
                    }
                }
            });
        } else if (raw.equals("/tpdeny") || raw.equals("/tphandler:tpdeny")) {
            var track = core.findByTarget(actor);
            if (track != null) {
                UUID reqId = track.requesterUuid;
                Bukkit.getScheduler().runTask(this, () -> {
                    if (!tpHandler.getTpaManager().hasOutgoingRequest(reqId)
                            && !tpHandler.getTpaManager().hasActiveSession(reqId)) {
                        var fin = core.releaseIfBeforeTeleport(reqId, "target_denied");
                        if (fin != null) {
                            getLogger().info("TPA_COUPON_DENY tx=" + fin.txId() + " state=" + fin.state());
                            trackedRequesters.remove(reqId);
                            maybeStopSweep();
                        }
                    }
                });
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        incomingPrompts.remove(id);
        incomingPrompts.values().removeIf(prompt->id.equals(prompt.request().getSenderUuid()));
        var fin = core.releaseIfBeforeTeleport(id, "requester_quit");
        if (fin != null) {
            trackedRequesters.remove(id);
            getLogger().info("TPA_COUPON_QUIT tx=" + fin.txId() + " state=" + fin.state());
        }
        var asTarget = core.findByTarget(id);
        if (asTarget != null) {
            var fin2 = core.releaseIfBeforeTeleport(asTarget.requesterUuid, "target_quit");
            if (fin2 != null) {
                trackedRequesters.remove(asTarget.requesterUuid);
                getLogger().info("TPA_COUPON_TARGET_QUIT tx=" + fin2.txId() + " state=" + fin2.state());
            }
        }
        core.cleanupPlayer(id);
        maybeStopSweep();
    }

    private void ensureSweepRunning() {
        if (activeSweepTask != null) return;
        activeSweepTask = Bukkit.getScheduler().runTaskTimer(this, this::runActiveSweep, 20L, 20L);
    }

    private void maybeStopSweep() {
        if (!core.hasActiveTracks()) stopSweep();
    }

    private void stopSweep() {
        if (activeSweepTask != null) {
            activeSweepTask.cancel();
            activeSweepTask = null;
        }
    }

    private void runActiveSweep() {
        if (!core.hasActiveTracks()) {
            stopSweep();
            return;
        }
        long now = System.currentTimeMillis();
        TpaManager mgr = tpHandler.getTpaManager();
        for (UUID reqId : new ArrayList<>(trackedRequesters)) {
            var track = core.getActiveTrack(reqId);
            if (track == null) {
                trackedRequesters.remove(reqId);
                continue;
            }
            TpaRequest curReq = mgr.getRequestForTarget(track.targetUuid);
            TpaSession curSess = mgr.getSessionByRequester(reqId);
            var fin = core.sweepTrack(
                    reqId, curReq, curSess,
                    curSess == null ? null : curSess.getRequester(),
                    curSess == null ? null : curSess.getTarget(),
                    curSess == null ? null : toCoreState(curSess.getState()),
                    now
            );
            if (fin != null) {
                trackedRequesters.remove(reqId);
                getLogger().info("TPA_COUPON_SWEEP tx=" + fin.txId() + " state=" + fin.state() + " detail=" + fin.detail());
            }
        }
        maybeStopSweep();
    }

    private static TpaCouponCore.NativeSessionState toCoreState(TpaState s) {
        if (s == null) return null;
        return switch (s) {
            case PENDING -> TpaCouponCore.NativeSessionState.PENDING;
            case ACCEPT_COUNTDOWN -> TpaCouponCore.NativeSessionState.ACCEPT_COUNTDOWN;
            case WARMUP -> TpaCouponCore.NativeSessionState.WARMUP;
            case TELEPORTING -> TpaCouponCore.NativeSessionState.TELEPORTING;
            case CANCELLED -> TpaCouponCore.NativeSessionState.CANCELLED;
            case COMPLETED -> TpaCouponCore.NativeSessionState.COMPLETED;
        };
    }

    // ---------- Console-only READ-ONLY QA diagnostics (NO grant!) ----------
    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof ConsoleCommandSender)) {
            sender.sendMessage("P3TpaCouponDurableBridge: console only.");
            return true;
        }
        if(productionMode){sender.sendMessage("P3 TPA coupon production bridge: "+(bridge!=null&&bridge.isServiceAvailable()?"ready":"inactive"));return true;}
        if (args.length != 2) {
            sender.sendMessage("Usage: p3tpacoupon <balance|status> <QA_P3_Warp1|QA_P3_Warp2>");
            return true;
        }
        String op = args[0].toLowerCase(Locale.ROOT);
        if (!"balance".equals(op) && !"status".equals(op)) {
            sender.sendMessage("REFUSED: read-only diagnostic only (no grant command exists).");
            return true;
        }
        String name = args[1];
        Player p = Bukkit.getPlayerExact(name);
        if (p == null) {
            sender.sendMessage("player offline");
            return true;
        }
        if (!TpaCouponCore.isAllowedQaIdentity(name, p.getUniqueId())) {
            sender.sendMessage("REFUSED: only fixed QA_P3_Warp1 / QA_P3_Warp2 offline UUID allowed.");
            return true;
        }
        UUID id = p.getUniqueId();
        sender.sendMessage("BALANCE p=" + name
                + " svcAvailable=" + bridge.isServiceAvailable()
                + " available=" + bridge.getAvailableBalance(id)
                + " reserved=" + bridge.getReservedBalance(id)
                + " activeTrack=" + (core.getActiveTrack(id) != null)
                + " nonces=" + core.nonceCount());
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        if (a.length == 1) return List.of("balance", "status");
        if (a.length == 2) return List.of("QA_P3_Warp1", "QA_P3_Warp2");
        return List.of();
    }
}
