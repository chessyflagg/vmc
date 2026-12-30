package io.wasteland.progression.travel;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import io.wasteland.progression.api.AccountEntitlementService;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.api.RegionVerificationState;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveOutcome;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveResult;
import io.wasteland.progression.travel.ChunkLoadCoordinator.ChunkKey;
import io.wasteland.progression.travel.PublicRouteDirectory.Availability;
import io.wasteland.progression.travel.PublicRouteDirectory.RouteStatus;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.ayosynk.landClaimPlugin.models.ClaimProfile;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Thin Bukkit runtime for ERA_COORD_COUPON / PUBLIC_ROUTE_COUPON travel transactions (P3-120, rev4).
 *
 * - Reuses the existing AccountEntitlementService durable two-phase consume tx only; no new
 *   persistent coupon ledger and no item/NBT coupon representation.
 * - /wq travel coord x y z [confirm] and /wq travel route [routeId] [confirm].
 * - 10-second warmup (200 ticks) AFTER bounded resolution. Unloaded, already generated target /
 *   verification chunks are loaded asynchronously through {@link ChunkLoadCoordinator} with global
 *   concurrency limits; generation is always disabled; no synchronous chunk load/generation and no
 *   permanent force-load ticket. Temporary plugin chunk tickets are held only during an active
 *   confirmed warmup and released on every completion/cancel/shutdown path.
 * - move/damage/combat/teleport/cross-world/quit/death/login cancels and releases the reservation.
 * - Real teleport success is verified BEFORE commit; false return releases; exception or
 *   unverifiable arrival leaves the account tx PENDING for explicit reconciliation (never double).
 * - Every target check (including world border, claims, region verification, safe blocks) is re-run
 *   right before the actual teleport.
 * - Does not wrap or modify LandClaim warps, native TPA or Camp/home commands.
 */
public final class NativeTravelCouponService implements Listener, AutoCloseable {
    private static final double MOVE_EPSILON_SQ = 0.09; // 0.3 block radial tolerance from warmup start
    private static final double ARRIVAL_EPSILON_SQ = 4.0;
    private static final int MAX_CONCURRENT_CHUNK_LOADS = 2;
    private static final int MAX_CHUNK_KEYS_PER_REQUEST = 12;
    private static final int MAX_PENDING_LOAD_JOBS = 32;
    private static final int MAX_VERIFICATION_CHUNKS_TO_PIN = 12;

    private final JavaPlugin plugin;
    private final AccountEntitlementService entitlements;
    private final BooleanSupplier activeGuard;
    private final String mainWorldName;
    private final PublicRouteDirectory routes;
    private final ChunkLoadCoordinator chunkLoads;
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Map<UUID, PreviewJob> previews = new HashMap<>();
    private final Map<ChunkKey, Integer> pinnedChunks = new HashMap<>();
    private long previewSeq;
    private boolean closed;

    private enum Phase { PREPARING, WARMING, TELEPORTING, DONE }

    private static final class Session {
        final UUID player;
        final String txId;
        final EntitlementKind kind;
        final Location start;
        final String routeId;
        TravelCouponPolicy.Target target;
        Location destination;
        String label;
        Phase phase = Phase.PREPARING;
        BukkitTask task;
        PublicRouteDirectory.Cancel pendingResolve;
        final Set<ChunkKey> pinned = new LinkedHashSet<>();
        boolean teleporting;

        Session(UUID player, String txId, EntitlementKind kind, Location start, String label, String routeId) {
            this.player = player;
            this.txId = txId;
            this.kind = kind;
            this.start = start;
            this.label = label;
            this.routeId = routeId;
        }
    }

    private static final class PreviewJob {
        final UUID player;
        final long id;
        PublicRouteDirectory.Cancel cancelHandle;
        boolean cancelled;

        PreviewJob(UUID player, long id) {
            this.player = player;
            this.id = id;
        }
    }

    private record CoordPrepResult(boolean ok, String reasonCode, String detailZh) {
    }

    private record RegionRecoveryPlan(String regionId, List<ChunkKey> chunks) {
    }

    public NativeTravelCouponService(JavaPlugin plugin, AccountEntitlementService entitlements,
                                     BooleanSupplier activeGuard, String mainWorldName,
                                     PublicRouteDirectory routes) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.entitlements = Objects.requireNonNull(entitlements, "entitlements");
        this.activeGuard = Objects.requireNonNull(activeGuard, "activeGuard");
        this.mainWorldName = Objects.requireNonNull(mainWorldName, "mainWorldName");
        this.routes = routes == null ? PublicRouteDirectory.NONE : routes;
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("travel coupon service must start on primary thread");
        this.chunkLoads = new ChunkLoadCoordinator(new BukkitChunkBackend(),
                MAX_CONCURRENT_CHUNK_LOADS, MAX_CHUNK_KEYS_PER_REQUEST, MAX_PENDING_LOAD_JOBS);
        Bukkit.getPluginManager().registerEvents(this, plugin);
        io.wasteland.progression.api.CouponCombatGate.install(plugin);
    }

    public boolean isActive() {
        return !closed && activeGuard.getAsBoolean();
    }

    private void say(Player p, String text, NamedTextColor color) {
        p.sendMessage(Component.text("[传送券] ", NamedTextColor.GOLD).append(Component.text(text, color)));
    }

    /** Entry point for /wq travel ...; args[0] must be "travel". */
    public boolean handleCommand(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("该指令仅限在线玩家本人使用，控制台不支持传送券消费。");
            return true;
        }
        if (closed || !activeGuard.getAsBoolean()) {
            say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.INACTIVE), NamedTextColor.RED);
            return true;
        }
        if (args == null || args.length < 2 || !"travel".equalsIgnoreCase(args[0])) {
            say(player, "用法：/wq travel coord <x> <y> <z> [confirm] 或 /wq travel route <站点ID> [confirm]", NamedTextColor.YELLOW);
            return true;
        }
        if (!playerEligible(player)) {
            say(player, "当前玩家状态不允许使用传送券。", NamedTextColor.RED);
            return true;
        }
        String mode = args[1].toLowerCase(Locale.ROOT);
        if ("coord".equals(mode)) return handleCoord(player, args);
        if ("route".equals(mode)) return handleRoute(player, args);
        say(player, "用法：/wq travel coord <x> <y> <z> [confirm] 或 /wq travel route <站点ID> [confirm]", NamedTextColor.YELLOW);
        return true;
    }

    /** Public-to-the-owner view only; no coordinates or unvisited names are returned. */
    public List<PublicRouteDirectory.RouteStatus> handbookRoutes(UUID player){
        return routes.inspectVisible(player).stream().filter(PublicRouteDirectory.RouteStatus::visible).toList();
    }

    // ------------------------------------------------------------------ coordinate coupon

    private boolean handleCoord(Player player, String[] a) {
        if (a.length != 5 && a.length != 6) {
            say(player, "用法：/wq travel coord <x> <y> <z> [confirm]", NamedTextColor.YELLOW);
            return true;
        }
        boolean confirm = false;
        if (a.length == 6) {
            if (!"confirm".equalsIgnoreCase(a[5])) {
                say(player, "若确认请使用 /wq travel coord <x> <y> <z> confirm。", NamedTextColor.YELLOW);
                return true;
            }
            confirm = true;
        }
        TravelCouponPolicy.Target target = TravelCouponPolicy.parseTarget(a[2], a[3], a[4]);
        if (target == null) {
            say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.BAD_COORDINATES), NamedTextColor.RED);
            return true;
        }
        String confirmCmd = "/wq travel coord " + target.x() + " " + target.y() + " " + target.z() + " confirm";
        String label = "主世界坐标 " + target.x() + ", " + target.y() + ", " + target.z();
        return handleCoordFlow(player, target, label, confirmCmd, confirm);
    }

    private boolean handleCoordFlow(Player player, TravelCouponPolicy.Target target, String label, String confirmCmd, boolean confirm) {
        UUID uid = player.getUniqueId();
        if (sessions.containsKey(uid)) {
            say(player, "你已有一笔传送前摇正在进行，请等待完成或先移动取消。", NamedTextColor.YELLOW);
            return true;
        }
        if (!playerEligible(player)) {
            say(player, "仅主世界在线的非 OP 生存模式玩家可使用传送券。", NamedTextColor.RED);
            return true;
        }
        World world = Bukkit.getWorld(mainWorldName);
        if (world == null) {
            say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.WORLD_UNAVAILABLE), NamedTextColor.RED);
            return true;
        }
        TravelCouponPolicy.Verdict verdict = validateTarget(player, world, target);
        if (verdict.ok()) {
            return handleTarget(player, EntitlementKind.ERA_COORD_COUPON, target, label, confirmCmd, confirm, null);
        }
        if (verdict.denial() == TravelCouponPolicy.Denial.CHUNK_NOT_LOADED
                || verdict.denial() == TravelCouponPolicy.Denial.REGION_WAITING_UNLOADED) {
            return handleCoordAsync(player, target, label, confirmCmd, confirm);
        }
        say(player, "无法传送：" + verdict.detailZh(), NamedTextColor.RED);
        return true;
    }

    private boolean handleCoordAsync(Player player, TravelCouponPolicy.Target target, String label, String confirmCmd, boolean confirm) {
        UUID uid = player.getUniqueId();
        EntitlementKind kind = EntitlementKind.ERA_COORD_COUPON;
        if (!confirm) {
            cancelPreview(uid);
            PreviewJob job = new PreviewJob(uid, ++previewSeq);
            previews.put(uid, job);
            say(player, "正在按需加载已生成的目标区块并校验安全落点（不生成新区块）...", NamedTextColor.YELLOW);
            CoordPrep prep = new CoordPrep(player, target, result -> {
                if (closed || job.cancelled || previews.get(uid) != job) return;
                previews.remove(uid);
                if (job.cancelled) return;
                Player online = Bukkit.getPlayer(uid);
                if (online == null || !online.isOnline() || !activeGuard.getAsBoolean() || !playerEligible(online)) return;
                if (!result.ok()) {
                    say(online, "无法传送：" + safeDetail(result.detailZh()), NamedTextColor.RED);
                    return;
                }
                sendPreview(online, kind, target, label, confirmCmd);
            });
            job.cancelHandle = prep;
            prep.start();
            if (job.cancelled) prep.cancel();
            return true;
        }
        String txId = tryReserve(player, kind, "travel_coord");
        if (txId == null) return true;
        Session session = new Session(uid, txId, kind, player.getLocation().clone(), label, null);
        sessions.put(uid, session);
        if (!schedulePreparationDeadline(session)) return true;
        say(player, "已预留 1 张" + kind.displayNameZh() + "，正在按需加载已生成的目标区块并复核安全落点（不生成新区块）...", NamedTextColor.GREEN);
        CoordPrep prep = new CoordPrep(player, target, result -> {
            if (closed || sessions.get(uid) != session || session.phase != Phase.PREPARING) return;
            session.pendingResolve = null;
            if (!result.ok()) {
                cancelSession(session, result.reasonCode(), safeDetail(result.detailZh()));
                return;
            }
            startWarmup(session, target, label, true);
        });
        session.pendingResolve = prep;
        prep.start();
        if (sessions.get(uid) != session && !prep.isDone()) prep.cancel();
        return true;
    }

    // ------------------------------------------------------------------ public route coupon

    private boolean handleRoute(Player player, String[] a) {
        if (a.length == 2) return renderRouteOverview(player);
        if (a.length != 3 && a.length != 4) {
            say(player, "用法：/wq travel route [站点ID] 或 /wq travel route <站点ID> [confirm]", NamedTextColor.YELLOW);
            return true;
        }
        boolean confirm = false;
        if (a.length == 4) {
            if (!"confirm".equalsIgnoreCase(a[3])) {
                say(player, "若确认请使用 /wq travel route <站点ID> confirm。", NamedTextColor.YELLOW);
                return true;
            }
            confirm = true;
        }
        if(confirm&&instantRoute()&&!io.wasteland.progression.api.CouponCombatGate.clear(player)){say(player,"战斗中或战斗检测暂不可用，请脱离战斗后再使用航线券。",NamedTextColor.RED);return true;}
        String routeId = a[2];
        if (routeId == null || !routeId.matches("[A-Za-z0-9_.:-]{1,64}")) {
            say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.ROUTE_INVALID), NamedTextColor.RED);
            return true;
        }
        UUID uid = player.getUniqueId();
        PublicRouteDirectory.RouteStop stop = null;
        try {
            stop = routes.resolveForTravel(uid, routeId).orElse(null);
        } catch (RuntimeException | LinkageError ex) {
            stop = null;
        }
        if (stop != null && routeId.equals(stop.id())) {
            if (!stop.siteOpened()) {
                say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.ROUTE_NOT_OPEN), NamedTextColor.RED);
                return true;
            }
            if (!stop.playerVisited()) {
                say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.ROUTE_NOT_VISITED), NamedTextColor.RED);
                return true;
            }
            if (!mainWorldName.equals(stop.worldName())) {
                say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.ROUTE_INVALID), NamedTextColor.RED);
                return true;
            }
            TravelCouponPolicy.Target target = new TravelCouponPolicy.Target(stop.x(), stop.y(), stop.z());
            String display = routeLabel(stop);
            String confirmCmd = "/wq travel route " + routeId + " confirm";
            return handleTarget(player, EntitlementKind.PUBLIC_ROUTE_COUPON, target,
                    "公共站点「" + display + "」", confirmCmd, confirm, routeId);
        }
        RouteStatus status;
        try {
            status = routes.inspect(uid, routeId);
        } catch (RuntimeException | LinkageError ex) {
            status = null;
        }
        if (status == null) {
            say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.ROUTE_UNKNOWN), NamedTextColor.RED);
            return true;
        }
        if (status.availability() == Availability.NEEDS_CHUNK_LOAD || status.availability() == Availability.REGION_WAITING) {
            String confirmCmd = "/wq travel route " + routeId + " confirm";
            return handleRouteAsync(player, routeId, status, confirm, confirmCmd);
        }
        String detail = status.detailZh().isBlank() ? TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.ROUTE_UNKNOWN) : status.detailZh();
        say(player, "无法传送：" + detail, NamedTextColor.RED);
        return true;
    }

    private boolean handleRouteAsync(Player player, String routeId, RouteStatus status, boolean confirm, String confirmCmd) {
        UUID uid = player.getUniqueId();
        if (sessions.containsKey(uid)) {
            say(player, "你已有一笔传送前摇正在进行，请等待完成或先移动取消。", NamedTextColor.YELLOW);
            return true;
        }
        if (!playerEligible(player)) {
            say(player, "仅主世界在线的非 OP 生存模式玩家可使用传送券。", NamedTextColor.RED);
            return true;
        }
        World world = Bukkit.getWorld(mainWorldName);
        if (world == null) {
            say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.WORLD_UNAVAILABLE), NamedTextColor.RED);
            return true;
        }
        EntitlementKind kind = EntitlementKind.PUBLIC_ROUTE_COUPON;
        if (!confirm) {
            cancelPreview(uid);
            PreviewJob job = new PreviewJob(uid, ++previewSeq);
            previews.put(uid, job);
            say(player, "正在检查公共站点并按需加载已生成的核实/落点区块（不生成新区块）...", NamedTextColor.YELLOW);
            PublicRouteDirectory.Cancel cancel;
            try {
                cancel = routes.resolveForTravelAsync(uid, routeId, chunkLoads, result -> {
                    if (closed || job.cancelled || previews.get(uid) != job) return;
                    previews.remove(uid);
                    if (job.cancelled) return;
                    Player online = Bukkit.getPlayer(uid);
                    if (online == null || !online.isOnline() || !activeGuard.getAsBoolean() || !playerEligible(online)) return;
                    if (result == null || !result.ok() || result.stop() == null) {
                        say(online, "无法传送：" + safeDetail(result == null ? "站点暂不可传送。" : result.detailZh()), NamedTextColor.RED);
                        return;
                    }
                    PublicRouteDirectory.RouteStop stop = result.stop();
                    if (!validStop(stop, routeId)) {
                        say(online, "无法传送：" + TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.ROUTE_UNKNOWN), NamedTextColor.RED);
                        return;
                    }
                    TravelCouponPolicy.Target target = new TravelCouponPolicy.Target(stop.x(), stop.y(), stop.z());
                    World w = Bukkit.getWorld(mainWorldName);
                    if (w == null || online.getWorld() != w) {
                        say(online, "无法传送：" + TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.WRONG_DIMENSION), NamedTextColor.RED);
                        return;
                    }
                    TravelCouponPolicy.Verdict verdict = validateTarget(online, w, target);
                    if (!verdict.ok()) {
                        say(online, "无法传送：" + verdict.detailZh(), NamedTextColor.RED);
                        return;
                    }
                    sendPreview(online, kind, target, "公共站点「" + routeLabel(stop) + "」", confirmCmd);
                });
            } catch (RuntimeException | LinkageError ex) {
                previews.remove(uid, job);
                say(player, "无法传送：站点服务暂不可用。", NamedTextColor.RED);
                return true;
            }
            job.cancelHandle = cancel;
            if (job.cancelled && cancel != null) cancel.cancel();
            return true;
        }
        String txId = tryReserve(player, kind, "travel_route");
        if (txId == null) return true;
        String initialLabel = status.labelZh().isBlank() ? routeId : status.labelZh();
        Session session = new Session(uid, txId, kind, player.getLocation().clone(), initialLabel, routeId);
        sessions.put(uid, session);
        if (!schedulePreparationDeadline(session)) return true;
        say(player, "已预留 1 张" + kind.displayNameZh() + "，正在检查公共站点并按需加载已生成的核实/落点区块（不生成新区块）...", NamedTextColor.GREEN);
        PublicRouteDirectory.Cancel cancel;
        try {
            cancel = routes.resolveForTravelAsync(uid, routeId, chunkLoads, result -> {
                if (closed || sessions.get(uid) != session || session.phase != Phase.PREPARING) return;
                session.pendingResolve = null;
                if (result == null || !result.ok() || result.stop() == null) {
                    cancelSession(session, "RESOLVE_FAILED", safeDetail(result == null ? "站点暂不可传送。" : result.detailZh()));
                    return;
                }
                PublicRouteDirectory.RouteStop stop = result.stop();
                if (!validStop(stop, routeId)) {
                    cancelSession(session, "RECHECK_FAILED", TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.ROUTE_UNKNOWN));
                    return;
                }
                Player online = Bukkit.getPlayer(uid);
                if (online == null || !online.isOnline() || !playerEligible(online) || !activeGuard.getAsBoolean()
                        || !samePosition(online.getLocation(), session.start)) {
                    cancelSession(session, "RECHECK_FAILED", "玩家状态或位置变化");
                    return;
                }
                World w = Bukkit.getWorld(mainWorldName);
                if (w == null || online.getWorld() != w) {
                    cancelSession(session, "RECHECK_FAILED", TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.WRONG_DIMENSION));
                    return;
                }
                TravelCouponPolicy.Target target = new TravelCouponPolicy.Target(stop.x(), stop.y(), stop.z());
                TravelCouponPolicy.Verdict verdict = validateTarget(online, w, target);
                if (!verdict.ok()) {
                    cancelSession(session, "RECHECK_FAILED", "终点重核失败：" + verdict.detailZh());
                    return;
                }
                startWarmup(session, target, "公共站点「" + routeLabel(stop) + "」", true);
            });
        } catch (RuntimeException | LinkageError ex) {
            cancelSession(session, "RESOLVE_FAILED", "站点服务暂不可用");
            return true;
        }
        session.pendingResolve = cancel;
        if (session.phase != Phase.PREPARING && cancel != null) {
            session.pendingResolve = null;
            try {
                cancel.cancel();
            } catch (RuntimeException ignored) {
            }
        }
        return true;
    }

    private boolean renderRouteOverview(Player player) {
        UUID uid = player.getUniqueId();
        long routeBal = -1L, coordBal = -1L;
        try {
            routeBal = entitlements.availableBalance(uid, EntitlementKind.PUBLIC_ROUTE_COUPON);
        } catch (RuntimeException | LinkageError ignored) {
        }
        try {
            coordBal = entitlements.availableBalance(uid, EntitlementKind.ERA_COORD_COUPON);
        } catch (RuntimeException | LinkageError ignored) {
        }
        player.sendMessage(Component.text("【公共航线与交通权益】", NamedTextColor.GOLD)
                .append(Component.text(" 仅显示本人已亲访的公开站点；未亲访或未探明站点不显示名称与位置。", NamedTextColor.GRAY)));
        player.sendMessage(Component.text("  • 公共航线券：", NamedTextColor.WHITE)
                .append(Component.text(routeBal >= 0 ? "可用 " + routeBal + " 张" : "余额暂不可用",
                        routeBal > 0 ? NamedTextColor.GREEN : NamedTextColor.GRAY))
                .append(Component.text("   时代坐标券：", NamedTextColor.WHITE))
                .append(Component.text(coordBal >= 0 ? "可用 " + coordBal + " 张" : "余额暂不可用",
                        coordBal > 0 ? NamedTextColor.GREEN : NamedTextColor.GRAY)));
        List<RouteStatus> statuses;
        try {
            statuses = routes.inspectVisible(uid);
        } catch (RuntimeException | LinkageError ex) {
            statuses = List.of();
        }
        if (statuses == null || statuses.isEmpty()) {
            player.sendMessage(Component.text("  尚未亲访任何已恢复开放的公共站点。请先在游戏内亲自到访开放站点NPC完成登记。", NamedTextColor.YELLOW));
        } else {
            for (RouteStatus st : statuses) {
                if (st == null || !st.visible()) continue;
                String label = st.labelZh();
                if (label.length() > 32) label = label.substring(0, 32);
                String detail = st.detailZh();
                NamedTextColor color = switch (st.availability()) {
                    case READY -> NamedTextColor.GREEN;
                    case NEEDS_CHUNK_LOAD, REGION_WAITING -> NamedTextColor.YELLOW;
                    case LOCKED -> NamedTextColor.RED;
                    default -> NamedTextColor.GRAY;
                };
                Component line = Component.text("  • " + label + "：", NamedTextColor.WHITE).append(Component.text(detail, color));
                if (st.availability() == Availability.READY || st.availability() == Availability.NEEDS_CHUNK_LOAD || st.availability() == Availability.REGION_WAITING) {
                    line = line.append(Component.text(" [预览]", NamedTextColor.AQUA)
                                    .clickEvent(ClickEvent.runCommand("/wq travel route " + st.routeId()))
                                    .hoverEvent(HoverEvent.showText(Component.text("先安全检查并显示确认指令"))))
                            .append(Component.text(" [直接确认]", NamedTextColor.YELLOW)
                                    .clickEvent(ClickEvent.suggestCommand("/wq travel route " + st.routeId() + " confirm"))
                                    .hoverEvent(HoverEvent.showText(Component.text("/wq travel route " + st.routeId() + " confirm"))));
                } else {
                    line = line.append(Component.text(" [重新检查]", NamedTextColor.GRAY)
                            .clickEvent(ClickEvent.suggestCommand("/wq travel route " + st.routeId())));
                }
                player.sendMessage(line);
            }
        }
        player.sendMessage(Component.text("  • 坐标券用法：", NamedTextColor.WHITE)
                .append(Component.text("[填入 /wq travel coord ]", NamedTextColor.AQUA)
                        .clickEvent(ClickEvent.suggestCommand("/wq travel coord "))
                        .hoverEvent(HoverEvent.showText(Component.text("先填入 /wq travel coord 后补全 X Y Z 预览"))))
                .append(Component.text(" 预览安全落点，再按提示输入 confirm 确认；航线券启用即时模式时通过安全检查后立即传送，坐标券保留10秒前摇；成功才扣券。", NamedTextColor.GRAY)));
        player.sendMessage(Component.text("  仅按需异步加载已生成的目标/核实区块，不生成新区块，不长期强制加载；/cmd common 或 /cmd full 可查指令索引。", NamedTextColor.GRAY));
        return true;
    }

    // ------------------------------------------------------------------ shared confirmation + warmup

    private boolean handleTarget(Player player, EntitlementKind kind, TravelCouponPolicy.Target target,
                                 String label, String confirmCommand, boolean confirm, String routeId) {
        UUID uid = player.getUniqueId();
        if (sessions.containsKey(uid)) {
            say(player, "你已有一笔传送前摇正在进行，请等待完成或先移动取消。", NamedTextColor.YELLOW);
            return true;
        }
        if (!playerEligible(player)) {
            say(player, "仅主世界在线的非 OP 生存模式玩家可使用传送券。", NamedTextColor.RED);
            return true;
        }
        World world = Bukkit.getWorld(mainWorldName);
        if (world == null) {
            say(player, TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.WORLD_UNAVAILABLE), NamedTextColor.RED);
            return true;
        }
        TravelCouponPolicy.Verdict verdict = validateTarget(player, world, target);
        if (!verdict.ok()) {
            say(player, "无法传送：" + verdict.detailZh(), NamedTextColor.RED);
            return true;
        }
        if (!confirm) {
            sendPreview(player, kind, target, label, confirmCommand);
            return true;
        }
        String txId = tryReserve(player, kind, kind == EntitlementKind.ERA_COORD_COUPON ? "travel_coord" : "travel_route");
        if (txId == null) return true;
        Session session = new Session(uid, txId, kind, player.getLocation().clone(), label, routeId);
        sessions.put(uid, session);
        startWarmup(session, target, label, false);
        return true;
    }

    private void sendPreview(Player player, EntitlementKind kind, TravelCouponPolicy.Target target, String label, String confirmCommand) {
        long available;
        try {
            available = entitlements.availableBalance(player.getUniqueId(), kind);
        } catch (RuntimeException | LinkageError ex) {
            say(player, "账户权益服务暂不可用，未执行任何操作。", NamedTextColor.RED);
            return;
        }
        String couponName = kind.displayNameZh();
        player.sendMessage(Component.text("[传送券] ", NamedTextColor.GOLD)
                .append(Component.text(label + " 安全校验通过；", NamedTextColor.WHITE))
                .append(Component.text("将消耗 1 张" + couponName + "（当前可用 " + available + " 张），"+(kind==EntitlementKind.PUBLIC_ROUTE_COUPON&&instantRoute()?"安全检查后立即传送；10秒战斗标记限制":"10秒前摇，可转动视角；离开原位置/受击/战斗/跨维度取消")+"，失败不扣；仅按需加载已生成区块，不生成新区块。", NamedTextColor.GRAY)));
        player.sendMessage(Component.text("  确认请点击填入并回车执行：", NamedTextColor.YELLOW)
                .append(Component.text("[填入确认指令]", NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.suggestCommand(confirmCommand))
                        .hoverEvent(HoverEvent.showText(Component.text(confirmCommand, NamedTextColor.YELLOW)))));
    }

    private String tryReserve(Player player, EntitlementKind kind, String purpose) {
        UUID uid = player.getUniqueId();
        long available;
        try {
            available = entitlements.availableBalance(uid, kind);
        } catch (RuntimeException | LinkageError ex) {
            say(player, "账户权益服务暂不可用，未执行任何操作。", NamedTextColor.RED);
            return null;
        }
        String couponName = kind.displayNameZh();
        if (available < 1L) {
            say(player, "你当前没有可用的" + couponName + "。", NamedTextColor.RED);
            return null;
        }
        String txId = "travel-" + UUID.randomUUID();
        ReserveResult reserve;
        try {
            reserve = entitlements.reserveConsumableCoupon(txId, uid, kind, 1L, purpose);
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Travel] reserve failed: " + ex.getClass().getSimpleName());
            say(player, "预留传送券失败，未执行传送。", NamedTextColor.RED);
            return null;
        }
        if (reserve == null || reserve.outcome() != ReserveOutcome.RESERVED) {
            String reason = reserve == null ? "SERVICE_UNAVAILABLE"
                    : switch (reserve.outcome()) {
                        case INSUFFICIENT_BALANCE -> "可用" + couponName + "不足。";
                        case NOT_CONSUMABLE -> "该权益不可消费。";
                        case DUPLICATE_TX -> "交易号重复，未重复扣券。";
                        case RESERVED -> "";
                    };
            say(player, "未能开始传送：" + reason, NamedTextColor.RED);
            return null;
        }
        return txId;
    }

    private boolean schedulePreparationDeadline(Session session) {
        try {
            session.task = Bukkit.getScheduler().runTaskLater(plugin,
                    () -> cancelSession(session, "LOAD_TIMEOUT", "目标区块加载超时，请稍后重试"), 400L);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            cancelSession(session, "SCHEDULE_FAILED", "无法开始加载检查");
            return false;
        }
    }

    private boolean instantRoute(){return plugin.getConfig().getBoolean("instant-route-coupon-enabled",false);}
    private boolean instant(Session s){return instantRoute()&&s.kind==EntitlementKind.PUBLIC_ROUTE_COUPON;}
    private void startWarmup(Session session, TravelCouponPolicy.Target target, String label, boolean asyncPrep) {
        if (closed || sessions.get(session.player) != session || session.phase != Phase.PREPARING) return;
        Player player = Bukkit.getPlayer(session.player);
        if (player == null || !player.isOnline() || !playerEligible(player) || !activeGuard.getAsBoolean()
                || !samePosition(player.getLocation(), session.start)) {
            cancelSession(session, "RECHECK_FAILED", "玩家状态或位置变化");
            return;
        }
        World world = Bukkit.getWorld(mainWorldName);
        if (world == null || player.getWorld() != world) {
            cancelSession(session, "RECHECK_FAILED", TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.WRONG_DIMENSION));
            return;
        }
        TravelCouponPolicy.Verdict finalCheck = validateTarget(player, world, target);
        if (!finalCheck.ok()) {
            cancelSession(session, "RECHECK_FAILED", "终点重核失败：" + finalCheck.detailZh());
            return;
        }
        session.target = target;
        session.destination = new Location(world, target.x() + 0.5, target.y(), target.z() + 0.5);
        session.label = label;
        Set<ChunkKey> pinKeys = pinKeysFor(world, target);
        if (!pinChunks(session, pinKeys)) {
            cancelSession(session, "PIN_FAILED", "目标区块无法保持加载，未执行传送");
            return;
        }
        if (session.task != null) {
            try {
                session.task.cancel();
            } catch (RuntimeException ignored) {
            }
            session.task = null;
        }
        session.phase = Phase.WARMING;
        if(instant(session)){
            if(!io.wasteland.progression.api.CouponCombatGate.clear(player)){cancelSession(session,"COMBAT","战斗或检测暂不可用");return;}
            finishTeleport(session.player,session);return;
        }
        try {
            session.task = Bukkit.getScheduler().runTaskLater(plugin,
                    () -> finishTeleport(session.player, session), TravelCouponPolicy.WARMUP_TICKS);
        } catch (RuntimeException | LinkageError ex) {
            cancelSession(session, "SCHEDULE_FAILED", "无法开始前摇");
            return;
        }
        say(player, "已预留 1 张" + session.kind.displayNameZh() + "，10 秒后传送至 " + label
                + "；可转动视角；期间离开原位置、受击、战斗或跨维度将取消并释放预留。", NamedTextColor.GREEN);
    }

    // ------------------------------------------------------------------ bounded existing-chunk support

    private static boolean existingGeneratedChunk(String worldName, int cx, int cz) {
        World w = Bukkit.getWorld(worldName);
        if (w == null) return false;
        try {
            return w.isChunkGenerated(cx, cz) && w.getChunkGenerationState(cx, cz) == ChunkGenerationState.GENERATED;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private final class BukkitChunkBackend implements ChunkLoadCoordinator.Backend {
        @Override
        public boolean isLoaded(ChunkKey key) {
            World w = Bukkit.getWorld(key.world());
            return w != null && w.isChunkLoaded(key.x(), key.z());
        }

        @Override
        public boolean isExistingGenerated(ChunkKey key) {
            return existingGeneratedChunk(key.world(), key.x(), key.z());
        }

        @Override
        public void loadExistingGenerated(ChunkKey key, Consumer<Boolean> onPrimaryThread) {
            World w = Bukkit.getWorld(key.world());
            if (w == null || !existingGeneratedChunk(key.world(), key.x(), key.z())) {
                deliver(onPrimaryThread, () -> false);
                return;
            }
            try {
                // Paper 26.4.1 exact API: gen=false, urgent=false, callback on primary thread.
                w.getChunkAtAsync(key.x(), key.z(), false, false, chunk -> deliver(onPrimaryThread, () ->
                        chunk != null && w.isChunkLoaded(key.x(), key.z())
                                && existingGeneratedChunk(key.world(), key.x(), key.z())));
            } catch (RuntimeException | LinkageError ex) {
                deliver(onPrimaryThread, () -> false);
            }
        }

        private void deliver(Consumer<Boolean> cb, java.util.function.BooleanSupplier okCheck) {
            Runnable r = () -> {
                boolean ok;
                try {
                    ok = okCheck.getAsBoolean();
                } catch (RuntimeException | LinkageError ex) {
                    ok = false;
                }
                try {
                    cb.accept(ok);
                } catch (RuntimeException ex) {
                    plugin.getLogger().warning("[P3-Travel] chunk callback failed: " + ex.getClass().getSimpleName());
                }
            };
            if (Bukkit.isPrimaryThread()) {
                r.run();
            } else {
                try {
                    Bukkit.getScheduler().runTask(plugin, r);
                } catch (RuntimeException ignored) {
                    // Plugin disabled / server stopping; coordinator is being closed by service.
                }
            }
        }
    }

    private static String mapChunkFailure(ChunkLoadCoordinator.Result result, String subject) {
        return switch (result.outcome()) {
            case NOT_GENERATED -> subject + "所需区块尚未生成，无法在不生成新区块的前提下传送。";
            case LOAD_FAILED -> subject + "区块加载失败，未执行传送。";
            case LIMIT_EXCEEDED -> subject + "所需区块数量超出上限，已拒绝加载。";
            case BUSY -> "区块加载队列繁忙，请稍后重试。";
            case CLOSED -> "传送服务正在关闭，未执行传送。";
            case CANCELLED -> "传送已取消。";
            case LOADED -> "";
        };
    }

    private static String safeDetail(String detail) {
        return detail == null || detail.isBlank() ? "站点暂不可传送。" : detail;
    }

    private RegionQueryService regionService() {
        try {
            RegionQueryService rq = Bukkit.getServicesManager().load(RegionQueryService.class);
            if (rq == null || !rq.isEnabled() || !rq.isBusinessAvailable()) return null;
            return rq;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private RegionRecoveryPlan regionRecoveryPlan(World world, TravelCouponPolicy.Target target) {
        RegionQueryService rq = regionService();
        if (rq == null) return null;
        Location loc = new Location(world, target.x(), target.y(), target.z());
        Optional<RegionSnapshot> reg = rq.getRegionAt(loc);
        if (reg.isEmpty()) return null;
        RegionSnapshot s = reg.get();
        boolean waiting = RegionVerificationState.WAITING_UNLOADED.name().equals(s.verificationState())
                || (RegionVerificationState.VERIFIED.name().equals(s.verificationState()) && !s.verifiedReady());
        if (!waiting) return null;
        Set<RegionQueryService.ChunkCoord> coords;
        try {
            coords = rq.requiredVerificationChunks(s.id());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
        if (coords == null || coords.isEmpty()) return new RegionRecoveryPlan(s.id(), List.of());
        List<ChunkKey> keys = new ArrayList<>();
        for (RegionQueryService.ChunkCoord c : coords) keys.add(new ChunkKey(mainWorldName, c.x(), c.z()));
        return new RegionRecoveryPlan(s.id(), keys);
    }

    private final class CoordPrep implements PublicRouteDirectory.Cancel {
        private final Player player;
        private final UUID uid;
        private final TravelCouponPolicy.Target target;
        private final Consumer<CoordPrepResult> callback;
        private ChunkLoadCoordinator.Task activeTask;
        private boolean cancelled;
        private boolean done;
        private boolean validationLoaded;
        private boolean regionTried;

        CoordPrep(Player player, TravelCouponPolicy.Target target, Consumer<CoordPrepResult> callback) {
            this.player = player;
            this.uid = player.getUniqueId();
            this.target = target;
            this.callback = callback;
        }

        boolean isDone() {
            return done || cancelled;
        }

        void start() {
            advance();
        }

        void advance() {
            if (cancelled || done) return;
            if (closed || !Bukkit.isPrimaryThread()) {
                finish(false, "UNAVAILABLE", "传送服务暂不可用，未执行传送。");
                return;
            }
            Player online = Bukkit.getPlayer(uid);
            if (online == null || !online.isOnline() || !playerEligible(online) || !activeGuard.getAsBoolean()) {
                finish(false, "PLAYER_INVALID", "玩家状态变化，传送已取消。");
                return;
            }
            World world = Bukkit.getWorld(mainWorldName);
            if (world == null || online.getWorld() != world) {
                finish(false, "WRONG_DIMENSION", TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.WRONG_DIMENSION));
                return;
            }
            TravelCouponPolicy.Verdict verdict = validateTarget(online, world, target);
            if (verdict.ok()) {
                finish(true, "OK", "安全校验通过。");
                return;
            }
            if (verdict.denial() == TravelCouponPolicy.Denial.CHUNK_NOT_LOADED && !validationLoaded) {
                validationLoaded = true;
                List<ChunkKey> chunks = TravelCouponPolicy.validationChunks(mainWorldName, target);
                requestChunks(chunks, this::advance, "目标区块");
                return;
            }
            if (verdict.denial() == TravelCouponPolicy.Denial.REGION_WAITING_UNLOADED && !regionTried) {
                regionTried = true;
                RegionRecoveryPlan plan = regionRecoveryPlan(world, target);
                if (plan == null || plan.chunks().isEmpty()) {
                    finish(false, "VERIFY_CHUNKS_UNAVAILABLE", "目标区域正在等待区块核实，但核实区块清单不可用，暂不可传送。");
                    return;
                }
                if (plan.chunks().size() > MAX_VERIFICATION_CHUNKS_TO_PIN) {
                    finish(false, "LIMIT_EXCEEDED", "目标区域核实所需区块数量超出上限，已拒绝加载。");
                    return;
                }
                final String regionId = plan.regionId();
                requestChunks(plan.chunks(), () -> {
                    RegionQueryService rq = regionService();
                    if (rq != null) {
                        try {
                            rq.recheckVerification(regionId);
                        } catch (RuntimeException | LinkageError ignored) {
                        }
                    }
                    advance();
                }, "目标区域核实");
                return;
            }
            if (verdict.denial() == TravelCouponPolicy.Denial.REGION_WAITING_UNLOADED) {
                finish(false, "REGION_NOT_READY", "目标区域核实尚未完成（可能需要加载的区块不可用），暂不可传送。");
                return;
            }
            finish(false, verdict.denial().name(), verdict.detailZh());
        }

        void requestChunks(List<ChunkKey> chunks, Runnable onLoaded, String subject) {
            if (cancelled || done) return;
            ChunkLoadCoordinator.Task task = chunkLoads.request(chunks, result -> {
                activeTask = null;
                if (cancelled || done) return;
                if (!result.ok()) {
                    finish(false, result.outcome().name(), mapChunkFailure(result, subject));
                    return;
                }
                onLoaded.run();
            });
            if (cancelled || done) {
                try {
                    task.cancel();
                } catch (RuntimeException ignored) {
                }
                activeTask = null;
            } else if (activeTask == null) {
                activeTask = task;
            }
        }

        void finish(boolean ok, String code, String detail) {
            if (done || cancelled) return;
            done = true;
            activeTask = null;
            try {
                callback.accept(new CoordPrepResult(ok, code, detail));
            } catch (RuntimeException ex) {
                plugin.getLogger().warning("[P3-Travel] coord prep callback failed: " + ex.getClass().getSimpleName());
            }
        }

        @Override
        public void cancel() {
            if (done || cancelled) return;
            cancelled = true;
            done = true;
            ChunkLoadCoordinator.Task task = activeTask;
            activeTask = null;
            if (task != null) {
                try {
                    task.cancel();
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    // ------------------------------------------------------------------ target validation

    private boolean playerEligible(Player player) {
        try {
            LandClaimAPI api = LandClaimAPI.getInstance();
            if (player == null || api == null || api.isInCombat(player)) return false;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
        return player != null && player.isOnline() && !player.isDead()
                && player.getGameMode() == GameMode.SURVIVAL && !player.isOp()
                && player.getWorld() != null && mainWorldName.equals(player.getWorld().getName());
    }

    private TravelCouponPolicy.Verdict validateTarget(Player player, World world, TravelCouponPolicy.Target target) {
        if (!playerEligible(player) || player.getWorld() != world) {
            return new TravelCouponPolicy.Verdict(TravelCouponPolicy.Denial.WRONG_DIMENSION,
                    TravelCouponPolicy.detailZh(TravelCouponPolicy.Denial.WRONG_DIMENSION));
        }
        TravelCouponPolicy.WorldProbe probe = new BukkitWorldProbe(world);
        TravelCouponPolicy.ClaimDecision claim = claimDecision(player, world.getName(), target.x(), target.z());
        TravelCouponPolicy.RegionDecision region = regionDecision(world, target.x(), target.y(), target.z());
        return TravelCouponPolicy.validate(target, probe, claim, region);
    }

    private TravelCouponPolicy.ClaimDecision claimDecision(Player player, String worldName, int x, int z) {
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin")) {
                return TravelCouponPolicy.ClaimDecision.API_UNAVAILABLE;
            }
            LandClaimAPI api = LandClaimAPI.getInstance();
            if (api == null) return TravelCouponPolicy.ClaimDecision.API_UNAVAILABLE;
            ClaimProfile claim = api.getClaimAt(worldName, x >> 4, z >> 4);
            if (claim == null) return api.isChunkClaimed(worldName, x >> 4, z >> 4) ? TravelCouponPolicy.ClaimDecision.API_UNAVAILABLE : TravelCouponPolicy.ClaimDecision.ALLOWED;
            if (claim.isAdminClaim() || claim.isBanned(player.getUniqueId())) return TravelCouponPolicy.ClaimDecision.PRIVATE_DENIED;
            if (api.isOwner(claim, player.getUniqueId()) || api.isMember(claim, player.getUniqueId()) || api.isTrusted(claim, player.getUniqueId())) {
                return TravelCouponPolicy.ClaimDecision.ALLOWED;
            }
            return TravelCouponPolicy.ClaimDecision.PRIVATE_DENIED;
        } catch (RuntimeException | LinkageError ex) {
            return TravelCouponPolicy.ClaimDecision.API_UNAVAILABLE;
        }
    }

    private TravelCouponPolicy.RegionDecision regionDecision(World world, int x, int y, int z) {
        try {
            RegionQueryService rq = Bukkit.getServicesManager().load(RegionQueryService.class);
            if (rq == null) return TravelCouponPolicy.RegionDecision.UNAVAILABLE;
            if (!rq.isEnabled()) return TravelCouponPolicy.RegionDecision.UNAVAILABLE;
            if (!rq.isBusinessAvailable()) return TravelCouponPolicy.RegionDecision.UNAVAILABLE;
            Location loc = new Location(world, x, y, z);
            if (rq.isProtectedAnchor(loc) || rq.isProtectedCoreChunk(world.getName(), x >> 4, z >> 4)) {
                return TravelCouponPolicy.RegionDecision.PROTECTED;
            }
            Optional<RegionSnapshot> region = rq.getRegionAt(loc);
            if (region.isPresent()) {
                RegionSnapshot s = region.get();
                if (!world.getName().equals(s.world())
                        || s.state() != RegionState.RESTORED
                        || !s.publicVisible()
                        || s.isPaused()
                        || !"NONE".equals(s.transitionState())
                        || !s.isRestoredFeaturesActive()) {
                    boolean waiting = world.getName().equals(s.world())
                            && s.state() == RegionState.RESTORED
                            && s.publicVisible()
                            && !s.isPaused()
                            && "NONE".equals(s.transitionState())
                            && (RegionVerificationState.WAITING_UNLOADED.name().equals(s.verificationState())
                            || (RegionVerificationState.VERIFIED.name().equals(s.verificationState()) && !s.verifiedReady()));
                    return waiting ? TravelCouponPolicy.RegionDecision.WAITING_UNLOADED : TravelCouponPolicy.RegionDecision.LOCKED;
                }
            }
            return TravelCouponPolicy.RegionDecision.ALLOWED;
        } catch (RuntimeException | LinkageError ex) {
            return TravelCouponPolicy.RegionDecision.UNAVAILABLE;
        }
    }

    private static final class BukkitWorldProbe implements TravelCouponPolicy.WorldProbe {
        private final World world;

        private BukkitWorldProbe(World world) {
            this.world = Objects.requireNonNull(world);
        }

        @Override public int minHeight() { return world.getMinHeight(); }
        @Override public int maxHeight() { return world.getMaxHeight(); }
        @Override public boolean chunkLoaded(int chunkX, int chunkZ) { return world.isChunkLoaded(chunkX, chunkZ); }
        @Override public boolean chunkGenerated(int chunkX, int chunkZ) { return world.isChunkGenerated(chunkX, chunkZ) && existingGeneratedChunk(world.getName(), chunkX, chunkZ); }

        @Override public boolean insideWorldBorder(int x, int y, int z) {
            return world.getWorldBorder().isInside(new Location(world, x + 0.5, y, z + 0.5));
        }

        @Override public TravelCouponPolicy.BlockClass blockAt(int x, int y, int z) {
            Block b = world.getBlockAt(x, y, z);
            Material m = b.getType();
            if ((b.getBlockData() instanceof org.bukkit.block.data.Waterlogged waterlogged && waterlogged.isWaterlogged()) || m == Material.WATER || m == Material.BUBBLE_COLUMN || m == Material.WATER_CAULDRON) {
                return TravelCouponPolicy.BlockClass.HAZARD_WATER;
            }
            if (m == Material.LAVA || m == Material.LAVA_CAULDRON) {
                return TravelCouponPolicy.BlockClass.HAZARD_LAVA;
            }
            if (m == Material.FIRE || m == Material.SOUL_FIRE) {
                return TravelCouponPolicy.BlockClass.HAZARD_FIRE;
            }
            if (m == Material.MAGMA_BLOCK || m == Material.CAMPFIRE || m == Material.SOUL_CAMPFIRE
                    || m == Material.CACTUS || m == Material.SWEET_BERRY_BUSH
                    || m == Material.POWDER_SNOW || m == Material.WITHER_ROSE) {
                return TravelCouponPolicy.BlockClass.HAZARD_OTHER;
            }
            if (m.isAir()) return TravelCouponPolicy.BlockClass.AIR_LIKE;
            if (m.isSolid()) {
                var box = b.getBoundingBox();
                return box.getHeight() >= .98 && box.getWidthX() >= .8 && box.getWidthZ() >= .8
                        ? TravelCouponPolicy.BlockClass.SAFE_SUPPORT : TravelCouponPolicy.BlockClass.SOLID_BLOCKED;
            }
            return TravelCouponPolicy.BlockClass.SOLID_BLOCKED;
        }
    }

    // ------------------------------------------------------------------ temporary chunk pins

    private Set<ChunkKey> pinKeysFor(World world, TravelCouponPolicy.Target target) {
        LinkedHashSet<ChunkKey> out = new LinkedHashSet<>(TravelCouponPolicy.validationChunks(mainWorldName, target));
        try {
            RegionQueryService rq = regionService();
            if (rq != null) {
                Optional<RegionSnapshot> reg = rq.getRegionAt(new Location(world, target.x(), target.y(), target.z()));
                if (reg.isPresent()) {
                    Set<RegionQueryService.ChunkCoord> chunks = rq.requiredVerificationChunks(reg.get().id());
                    if (chunks != null && chunks.size() <= MAX_VERIFICATION_CHUNKS_TO_PIN) {
                        for (RegionQueryService.ChunkCoord c : chunks) out.add(new ChunkKey(mainWorldName, c.x(), c.z()));
                    }
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return out;
    }

    private boolean pinChunks(Session session, Set<ChunkKey> keys) {
        if (keys == null || keys.isEmpty()) return false;
        for (ChunkKey key : keys) {
            World w = Bukkit.getWorld(key.world());
            if (w == null || !w.isChunkLoaded(key.x(), key.z()) || !existingGeneratedChunk(key.world(), key.x(), key.z())) {
                return false;
            }
        }
        try {
            for (ChunkKey key : keys) {
                if (session.pinned.contains(key)) continue;
                int count = pinnedChunks.getOrDefault(key, 0);
                if (count == 0) {
                    World w = Bukkit.getWorld(key.world());
                    if (w == null) throw new IllegalStateException("world unavailable");
                    w.addPluginChunkTicket(key.x(), key.z(), plugin);
                }
                pinnedChunks.put(key, count + 1);
                session.pinned.add(key);
            }
            return true;
        } catch (RuntimeException | LinkageError ex) {
            releasePinned(session);
            return false;
        }
    }

    private void unpinChunk(Session session, ChunkKey key) {
        if (!session.pinned.remove(key)) return;
        Integer count = pinnedChunks.get(key);
        if (count == null) return;
        if (count <= 1) {
            pinnedChunks.remove(key);
            World w = Bukkit.getWorld(key.world());
            if (w != null) {
                try {
                    w.removePluginChunkTicket(key.x(), key.z(), plugin);
                } catch (RuntimeException | LinkageError ignored) {
                }
            }
        } else {
            pinnedChunks.put(key, count - 1);
        }
    }

    private void releasePinned(Session session) {
        for (ChunkKey key : new ArrayList<>(session.pinned)) unpinChunk(session, key);
    }

    // ------------------------------------------------------------------ completion / cleanup

    private void finishTeleport(UUID uid, Session session) {
        if (closed || sessions.get(uid) != session || session.phase != Phase.WARMING) return;
        Player online = Bukkit.getPlayer(uid);
        if (online == null || !playerEligible(online) || !activeGuard.getAsBoolean()) {
            cancelSession(session, "RECHECK_FAILED", "状态变化");
            return;
        }
        if(instant(session)&&!io.wasteland.progression.api.CouponCombatGate.clear(online)){cancelSession(session,"COMBAT","战斗或检测暂不可用");return;}
        if (!samePosition(online.getLocation(), session.start)) {
            cancelSession(session, "MOVED", "移动");
            return;
        }
        World world = online.getWorld();
        if (world == null) {
            cancelSession(session, "RECHECK_FAILED", "世界不可用");
            return;
        }
        if (session.kind == EntitlementKind.PUBLIC_ROUTE_COUPON) {
            PublicRouteDirectory.RouteStop current = null;
            try {
                current = routes.resolveForTravel(uid, session.routeId).orElse(null);
            } catch (RuntimeException | LinkageError ex) {
            }
            if (current == null || !current.siteOpened() || !current.playerVisited()
                    || !world.getName().equals(current.worldName())
                    || current.x() != session.target.x() || current.y() != session.target.y() || current.z() != session.target.z()) {
                cancelSession(session, "RECHECK_FAILED", "公共站点或落点变化");
                return;
            }
        }
        TravelCouponPolicy.Verdict recheck = validateTarget(online, world, session.target);
        if (!recheck.ok()) {
            cancelSession(session, "RECHECK_FAILED", "终点重核失败：" + recheck.detailZh());
            return;
        }
        session.teleporting = true;
        session.phase = Phase.TELEPORTING;
        boolean ok;
        try {
            ok = online.teleport(session.destination, PlayerTeleportEvent.TeleportCause.PLUGIN);
        } catch (RuntimeException | LinkageError ex) {
            detachSession(uid, session);
            plugin.getLogger().warning("[P3-Travel] teleport exception; tx kept PENDING txId=" + session.txId
                    + " reason=" + ex.getClass().getSimpleName());
            say(online, "传送结果异常，预留保持待核对状态（不会重复扣券或补发），请联系管理员核对。", NamedTextColor.RED);
            return;
        }
        boolean arrived = ok && online.getWorld() == session.destination.getWorld()
                && online.getLocation().distanceSquared(session.destination) <= ARRIVAL_EPSILON_SQ;
        detachSession(uid, session);
        if (!ok) {
            boolean released = releaseQuietly(session, "TELEPORT_CANCELLED");
            say(online, released ? "传送被取消，本次未扣除" + session.kind.displayNameZh() + "。"
                    : "传送被取消，但释放预留待核对，请联系管理员。", NamedTextColor.YELLOW);
            return;
        }
        if (!arrived) {
            plugin.getLogger().warning("[P3-Travel] arrival unverifiable; tx kept PENDING txId=" + session.txId);
            say(online, "传送结果待核对，预留保持未扣状态，请勿重复操作并联系管理员核实。", NamedTextColor.RED);
            return;
        }
        boolean committed = false;
        try {
            committed = entitlements.commitConsumableCoupon(session.txId, uid, true);
        } catch (RuntimeException | LinkageError ex) {
            committed = false;
        }
        if (committed) {
            long remaining = 0L;
            try {
                remaining = entitlements.availableBalance(uid, session.kind);
            } catch (RuntimeException | LinkageError ignored) {
            }
            say(online, "已传送至 " + session.label + "，本次消耗 1 张" + session.kind.displayNameZh()
                    + "（剩余可用 " + remaining + " 张）。", NamedTextColor.GREEN);
            plugin.getLogger().info("[P3-Travel] AUDIT TRAVEL_COMMITTED txId=" + session.txId
                    + " kind=" + session.kind.name());
        } else {
            plugin.getLogger().warning("[P3-Travel] arrival verified but commit failed; tx kept PENDING txId=" + session.txId);
            say(online, "已抵达目标，但扣券确认暂未完成，预留保持待核对状态；不会重复扣券或补发，请联系管理员核对。", NamedTextColor.GOLD);
        }
    }

    private void detachSession(UUID uid, Session session) {
        if (sessions.get(uid) == session) sessions.remove(uid, session);
        cancelPending(session);
        if (session.task != null) {
            try {
                session.task.cancel();
            } catch (RuntimeException ignored) {
            }
            session.task = null;
        }
        session.phase = Phase.DONE;
        releasePinned(session);
    }

    private void cancelPending(Session session) {
        PublicRouteDirectory.Cancel pending = session.pendingResolve;
        session.pendingResolve = null;
        if (pending != null) {
            try {
                pending.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static boolean samePosition(Location a, Location b) {
        if (a == null || b == null) return false;
        if (a.getWorld() != b.getWorld()) return false;
        double dx = a.getX() - b.getX(), dy = a.getY() - b.getY(), dz = a.getZ() - b.getZ();
        return dx * dx + dy * dy + dz * dz <= MOVE_EPSILON_SQ;
    }

    private void cancelSession(Session session, String reasonToken, String reasonZh) {
        if (sessions.get(session.player) != session) return;
        sessions.remove(session.player);
        cancelPending(session);
        if (session.task != null) {
            try {
                session.task.cancel();
            } catch (RuntimeException ignored) {
            }
            session.task = null;
        }
        session.phase = Phase.DONE;
        releasePinned(session);
        boolean released = releaseQuietly(session, reasonToken);
        Player p = Bukkit.getPlayer(session.player);
        if (p != null && p.isOnline()) {
            say(p, "传送已取消（" + reasonZh + "），"
                    + (released ? "预留已释放，本次未扣除传送券。" : "释放预留待核对，请联系管理员。"), NamedTextColor.YELLOW);
        }
    }

    private boolean releaseQuietly(Session session, String reasonToken) {
        try {
            boolean ok = entitlements.releaseConsumableCoupon(session.txId, session.player, reasonToken);
            if (!ok) {
                plugin.getLogger().warning("[P3-Travel] release not confirmed; tx stays PENDING txId="
                        + session.txId + " reason=" + reasonToken);
            }
            return ok;
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P3-Travel] release exception; tx stays PENDING txId="
                    + session.txId + " reason=" + reasonToken + " ex=" + ex.getClass().getSimpleName());
            return false;
        }
    }

    private void cancelPreview(UUID uid) {
        PreviewJob job = previews.remove(uid);
        if (job == null) return;
        job.cancelled = true;
        PublicRouteDirectory.Cancel handle = job.cancelHandle;
        job.cancelHandle = null;
        if (handle != null) {
            try {
                handle.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private boolean validStop(PublicRouteDirectory.RouteStop stop, String routeId) {
        return stop != null && routeId != null && routeId.equals(stop.id())
                && stop.siteOpened() && stop.playerVisited() && mainWorldName.equals(stop.worldName());
    }

    private static String routeLabel(PublicRouteDirectory.RouteStop stop) {
        String display = stop.displayNameZh().isBlank() ? stop.id() : stop.displayNameZh();
        return display.length() > 32 ? display.substring(0, 32) : display;
    }

    // ------------------------------------------------------------------ cancellation listeners

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        UUID uid = e.getPlayer().getUniqueId();
        Session s = sessions.get(uid);
        if (s == null) {
            // A preview async check holds no reservation/ticket, but still cleans up its queued load on move.
            if (previews.containsKey(uid) && e.getTo() != null && !samePosition(e.getTo(), e.getFrom())) {
                cancelPreview(uid);
            }
            return;
        }
        if (s.teleporting) return;
        Location to = e.getTo();
        if (to == null || !samePosition(to, s.start)) {
            cancelSession(s, "MOVED", "移动");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        Session s = sessions.get(p.getUniqueId());
        if (s != null && !s.teleporting) cancelSession(s, "DAMAGED", "受击");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAttack(EntityDamageByEntityEvent e) {
        Player attacker = null;
        if (e.getDamager() instanceof Player p) attacker = p;
        else if (e.getDamager() instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) attacker = shooter;
        if (attacker == null) return;
        Session s = sessions.get(attacker.getUniqueId());
        if (s != null && !s.teleporting) cancelSession(s, "COMBAT", "战斗");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTeleport(PlayerTeleportEvent e) {
        Session s = sessions.get(e.getPlayer().getUniqueId());
        if (s == null || s.teleporting) return;
        cancelSession(s, "TELEPORT", "传送/跨维度");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent e) {
        Session s = sessions.get(e.getPlayer().getUniqueId());
        if (s != null && !s.teleporting) cancelSession(s, "WORLD_CHANGE", "跨维度");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        UUID uid = e.getPlayer().getUniqueId();
        cancelPreview(uid);
        Session s = sessions.get(uid);
        if (s != null && !s.teleporting) cancelSession(s, "QUIT", "离线");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        UUID uid = e.getPlayer().getUniqueId();
        cancelPreview(uid);
        Session s = sessions.get(uid);
        if (s != null && !s.teleporting) cancelSession(s, "LOGIN", "重新登录");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        UUID uid = e.getEntity().getUniqueId();
        cancelPreview(uid);
        Session s = sessions.get(uid);
        if (s != null && !s.teleporting) cancelSession(s, "DEATH", "死亡");
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        HandlerList.unregisterAll(this);
        for (PreviewJob job : new ArrayList<>(previews.values())) {
            job.cancelled = true;
            PublicRouteDirectory.Cancel handle = job.cancelHandle;
            job.cancelHandle = null;
            if (handle != null) {
                try {
                    handle.cancel();
                } catch (RuntimeException ignored) {
                }
            }
        }
        previews.clear();
        for (Session s : new ArrayList<>(sessions.values())) {
            sessions.remove(s.player);
            cancelPending(s);
            if (s.task != null) {
                try {
                    s.task.cancel();
                } catch (RuntimeException ignored) {
                }
                s.task = null;
            }
            s.phase = Phase.DONE;
            releasePinned(s);
            releaseQuietly(s, "SHUTDOWN");
        }
        sessions.clear();
        try {
            chunkLoads.close();
        } catch (RuntimeException ignored) {
        }
        for (ChunkKey key : new ArrayList<>(pinnedChunks.keySet())) {
            World w = Bukkit.getWorld(key.world());
            if (w != null) {
                try {
                    w.removePluginChunkTicket(key.x(), key.z(), plugin);
                } catch (RuntimeException | LinkageError ignored) {
                }
            }
        }
        pinnedChunks.clear();
    }
}
