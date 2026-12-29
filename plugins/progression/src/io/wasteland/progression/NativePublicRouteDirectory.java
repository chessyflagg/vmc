package io.wasteland.progression;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionQueryService.ChunkCoord;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.api.RegionVerificationState;
import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.travel.ChunkLoadCoordinator;
import io.wasteland.progression.travel.ChunkLoadCoordinator.ChunkKey;
import io.wasteland.progression.travel.PublicRouteDirectory;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Same account store: one visited flag/person/station/season. No new scheduler, region, claim, or
 * currency. Rev4 adds bounded async loading of EXISTING GENERATED destination/verification chunks
 * through the shared {@link ChunkLoadCoordinator}; nothing is generated and verification is never
 * bypassed (normal RegionManager reconcile must reach VERIFIED after chunks load).
 */
final class NativePublicRouteDirectory implements PublicRouteDirectory {
    private static final int MAX_VERIFY_CHUNKS = 12;
    private static final int MAX_CANDIDATE_CHUNKS = 12;

    record Site(String id, String region, String label, UUID npcId, double x, double y, double z) {
    }

    private final JavaPlugin plugin;
    private final AccountEntitlementLedger account;
    private final SeasonActorPolicy actors;
    private final String season;
    private final String world;
    private final Map<String, Site> sites;

    NativePublicRouteDirectory(JavaPlugin plugin, AccountEntitlementLedger account, SeasonActorPolicy actors, String season, String world) {
        this.plugin = Objects.requireNonNull(plugin);
        this.account = Objects.requireNonNull(account);
        this.actors = Objects.requireNonNull(actors);
        this.season = season;
        this.world = world;
        Map<String, Site> out = new LinkedHashMap<>();
        for (String raw : plugin.getConfig().getStringList("season-production-public-route-sites")) {
            String[] s = raw.split("\\|", -1);
            if (s.length != 7 || !s[0].matches("[a-z0-9_]{1,48}") || !s[1].matches("[a-z0-9_]{1,48}"))
                throw new IllegalArgumentException("bad route site");
            Site v = new Site(s[0], s[1], s[2], s[3].equals("-")?null:UUID.fromString(s[3]), Double.parseDouble(s[4]), Double.parseDouble(s[5]), Double.parseDouble(s[6]));
            if (!Double.isFinite(v.x()) || !Double.isFinite(v.y()) || !Double.isFinite(v.z()) || out.put(v.id(), v) != null || out.size() > 8)
                throw new IllegalArgumentException("bad/duplicate route site");
        }
        sites = Collections.unmodifiableMap(out);
    }

    void observe(Player p, boolean registered, UUID npcId, Location npcLoc) {
        if (!Bukkit.isPrimaryThread() || !registered || npcId == null || p == null || !p.isOnline() || p.getGameMode() != GameMode.SURVIVAL ||
                !actors.allowsPlayerAction(p.getUniqueId(), p.isOp()) || npcLoc == null || npcLoc.getWorld() == null ||
                !world.equals(npcLoc.getWorld().getName()) || p.getWorld() != npcLoc.getWorld() || p.getLocation().distanceSquared(npcLoc) > 36.0)
            return;
        RegionQueryService q = Bukkit.getServicesManager().load(RegionQueryService.class);
        if (q == null || !q.isBusinessAvailable()) return;
        for (Site site : sites.values()) {
            if (site.npcId()==null||!site.npcId().equals(npcId) || Math.abs(npcLoc.getX() - site.x()) > .25 || Math.abs(npcLoc.getY() - site.y()) > .25 || Math.abs(npcLoc.getZ() - site.z()) > .25)
                continue;
            var r = q.getRegion(site.region()).orElse(null);
            if (r == null || !r.publicVisible() || !world.equals(r.world()) || r.state() == RegionState.UNDISCOVERED || r.isPaused() || !r.verifiedReady() || !"NONE".equals(r.transitionState()))
                continue;
            try {
                if (!account.personallyVisitedPublicRoute(season, site.id(), p.getUniqueId()) && account.recordVerifiedPublicRouteVisit(season, site.id(), p.getUniqueId()))
                    p.sendMessage("§a已登记航线站点：" + site.label() + "。区域恢复后可使用公共航线券。");
            } catch (RuntimeException ex) {
                plugin.getLogger().warning("Public route visit persistence unavailable");
            }
        }
    }

    private static String genericHiddenDetail() {
        return "站点不存在、未开放或你尚未亲自到访；未亲访站点不显示名称与位置。";
    }

    private static boolean hiddenRegion(RegionSnapshot r) {
        return r == null || !r.publicVisible() || (r.state() == RegionState.UNDISCOVERED && r.hideUntilDiscovered());
    }

    private RegionQueryService regionService() {
        try {
            RegionQueryService q = Bukkit.getServicesManager().load(RegionQueryService.class);
            if (q == null || !q.isEnabled() || !q.isBusinessAvailable()) return null;
            return q;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /** Public non-NPC landmark routes are bound to the exact registered region center, not arbitrary coordinates. */
    private static boolean landmarkBound(RegionSnapshot r,Site s){
        return s.npcId()==null&&r!=null&&r.publicVisible()&&r.id().equals(s.region())
            &&s.x()==r.centerX()&&s.y()==r.centerY()&&s.z()==r.centerZ();
    }
    private void observeLandmarkVisits(UUID playerId){
        if(!Bukkit.isPrimaryThread()||playerId==null||account.fault().isPresent())return;
        Player p=Bukkit.getPlayer(playerId);if(p==null||!p.isOnline()||p.isDead()||p.getGameMode()!=GameMode.SURVIVAL
                ||!actors.allowsPlayerAction(playerId,p.isOp())||!world.equals(p.getWorld().getName()))return;
        var q=regionService();if(q==null)return;
        var loc=p.getLocation();var region=q.getRegionAt(loc).orElse(null);
        if(region==null||!region.isRestoredFeaturesActive())return;
        for(Site site:sites.values()){
            if(!landmarkBound(region,site)||!world.equals(region.world())||loc.distanceSquared(new Location(p.getWorld(),site.x()+.5,site.y(),site.z()+.5))>64.0)continue;
            try{
                if(!account.personallyVisitedPublicRoute(season,site.id(),playerId)&&account.recordVerifiedPublicRouteVisit(season,site.id(),playerId))
                    p.sendMessage("§a已登记公共据点："+site.label()+"，现在可使用航线券返回。");
            }catch(RuntimeException ex){plugin.getLogger().warning("Landmark travel visit persistence unavailable");}
        }
    }
    private boolean npcValid(World w, Site s) {
        try {
            var api = de.oliver.fancynpcs.api.FancyNpcsPlugin.get();
            if (api == null || api.getNpcManager() == null) return false;
            var npc = api.getNpcManager().getNpcById(s.npcId().toString());
            if (npc == null || npc.getData() == null) return false;
            var nl = npc.getData().getLocation();
            if (nl == null || nl.getWorld() != w || Math.abs(nl.getX() - s.x()) > .25 || Math.abs(nl.getY() - s.y()) > .25 || Math.abs(nl.getZ() - s.z()) > .25)
                return false;
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private static boolean existingGenerated(World w, int cx, int cz) {
        if (w == null) return false;
        try {
            return w.isChunkGenerated(cx, cz) && w.getChunkGenerationState(cx, cz) == ChunkGenerationState.GENERATED;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    @Override
    public RouteStatus inspect(UUID player, String routeId) {
        if (!Bukkit.isPrimaryThread()) {
            return new RouteStatus(String.valueOf(routeId), "", Availability.UNAVAILABLE, "站点查询必须在服务器主线程执行。");
        }
        if (player == null || routeId == null || account.fault().isPresent()) {
            return new RouteStatus(String.valueOf(routeId), "", Availability.UNAVAILABLE, genericHiddenDetail());
        }
        Site s = sites.get(routeId);
        if (s == null) return new RouteStatus(routeId, "", Availability.FIRST_VISIT_REQUIRED, genericHiddenDetail());
        boolean visited;
        try {
            visited = account.personallyVisitedPublicRoute(season, routeId, player);
        } catch (RuntimeException ex) {
            return new RouteStatus(routeId, "", Availability.UNAVAILABLE, genericHiddenDetail());
        }
        if (!visited) return new RouteStatus(routeId, "", Availability.FIRST_VISIT_REQUIRED, genericHiddenDetail());

        String label = s.label();
        World w = Bukkit.getWorld(world);
        RegionQueryService q = regionService();
        if (w == null || q == null) {
            return new RouteStatus(routeId, label, Availability.LOCKED, "区域或世界服务暂不可用，无法确认站点开放状态。");
        }
        RegionSnapshot r = q.getRegion(s.region()).orElse(null);
        if (hiddenRegion(r)) return new RouteStatus(routeId, "", Availability.HIDDEN, "站点尚未探明或未公开。");
        if (!world.equals(r.world()) || !s.region().equals(r.id())) {
            return new RouteStatus(routeId, label, Availability.LOCKED, "站点区域配置不可用。");
        }
        if (r.state() != RegionState.RESTORED) {
            return new RouteStatus(routeId, label, Availability.LOCKED, "站点区域尚未恢复（当前：" + r.state().displayName() + "）。");
        }
        if (r.isPaused()) {
            return new RouteStatus(routeId, label, Availability.LOCKED, r.isFaulted() ? "站点区域因异常暂停开放。" : "站点区域暂停开放。");
        }
        if (!"NONE".equals(r.transitionState())) {
            return new RouteStatus(routeId, label, Availability.LOCKED, "站点区域正在状态切换，暂不可传送。");
        }
        if (s.npcId()==null ? !landmarkBound(r,s) : !npcValid(w,s)) {
            return new RouteStatus(routeId, label, Availability.LOCKED, "站点实体或公共据点绑定未就绪。");
        }
        String vs = r.verificationState();
        if (RegionVerificationState.FAULT_MISMATCH.name().equals(vs)) {
            return new RouteStatus(routeId, label, Availability.LOCKED, "站点区域核实一致性异常，暂不可传送。");
        }
        if (RegionVerificationState.WAITING_UNLOADED.name().equals(vs)
                || (RegionVerificationState.VERIFIED.name().equals(vs) && !r.verifiedReady())) {
            return new RouteStatus(routeId, label, Availability.REGION_WAITING,
                    "站点区域等待区块加载核实；使用传送时将按需异步加载已生成的核实区块后重新核实（不生成新区块）。");
        }
        if (!r.isRestoredFeaturesActive()) {
            return new RouteStatus(routeId, label, Availability.LOCKED, "站点区域仍在核实或核实未就绪，请稍后再试。");
        }
        CandidateSearch search = searchLoadedCandidates(w, r, s, q);
        if (search.stop != null) {
            return new RouteStatus(routeId, label, Availability.READY, "可传送（点击预览确认）。");
        }
        if (search.unloadedExisting) {
            return new RouteStatus(routeId, label, Availability.NEEDS_CHUNK_LOAD,
                    "目标站点落点区块未加载；使用传送时将按需异步加载已生成区块后重新校验安全落点（不生成新区块）。");
        }
        if (search.ungenerated) {
            return new RouteStatus(routeId, label, Availability.LOCKED,
                    "目标站点落点区块尚未生成，无法在不生成新区块的前提下传送。");
        }
        return new RouteStatus(routeId, label, Availability.LOCKED, "当前未找到安全公共落点（可能被占用、受保护或存在危险）。");
    }

    @Override
    public List<RouteStatus> inspectVisible(UUID player) {
        observeLandmarkVisits(player);
        List<RouteStatus> out = new ArrayList<>();
        for (String id : sites.keySet()) {
            RouteStatus status = inspect(player, id);
            if (status.visible()) out.add(status);
        }
        return List.copyOf(out);
    }

    @Override
    public Optional<RouteStop> resolveForTravel(UUID player, String routeId) {
        RouteStatus status = inspect(player, routeId);
        if (status.availability() != Availability.READY) return Optional.empty();
        Site s = sites.get(routeId);
        World w = Bukkit.getWorld(world);
        RegionQueryService q = regionService();
        if (s == null || w == null || q == null) return Optional.empty();
        RegionSnapshot r = q.getRegion(s.region()).orElse(null);
        if (hiddenRegion(r)) return Optional.empty();
        CandidateSearch search = searchLoadedCandidates(w, r, s, q);
        return Optional.ofNullable(search.stop);
    }

    @Override
    public Set<String> visibleRoutes(UUID player) {
        Set<String> result = new TreeSet<>();
        for (RouteStatus status : inspectVisible(player)) result.add(status.routeId());
        return result;
    }

    private static final class CandidateSearch {
        RouteStop stop;
        boolean unloadedExisting;
        boolean ungenerated;
    }

    private CandidateSearch searchLoadedCandidates(World w, RegionSnapshot r, Site s, RegionQueryService q) {
        CandidateSearch out = new CandidateSearch();
        int max = Math.min(20, r.activeRadius() - 2);
        if (max < 4) return out;
        for (int radius = 4; radius <= max; radius += 4) {
            for (int dx = -radius; dx <= radius; dx += 4) {
                for (int dz = -radius; dz <= radius; dz += 4) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius || dx * dx + dz * dz > max * max) continue;
                    int x = r.centerX() + dx, z = r.centerZ() + dz;
                    int cx = x >> 4, cz = z >> 4;
                    if (q.isProtectedCoreChunk(world, cx, cz)) continue;
                    if (!existingGenerated(w, cx, cz)) {
                        out.ungenerated = true;
                        continue;
                    }
                    if (!w.isChunkLoaded(cx, cz)) {
                        out.unloadedExisting = true;
                        continue;
                    }
                    int[] y = safeArrivalY(w, r, q, x, z);
                    if (y != null) {
                        out.stop = new RouteStop(s.id(), s.label(), world, x, y[0], z, true, true);
                        return out;
                    }
                }
            }
        }
        return out;
    }

    private int[] safeArrivalY(World w, RegionSnapshot r, RegionQueryService q, int x, int z) {
        int y = w.getHighestBlockYAt(x, z) + 1;
        if (y <= w.getMinHeight() || y + 1 >= w.getMaxHeight() || Math.abs(y - r.centerY()) > 8) return null;
        Location loc = new Location(w, x + .5, y, z + .5);
        if (q.isProtectedAnchor(loc) || !q.getRegionAt(loc).map(v -> v.id().equals(r.id())).orElse(false)) return null;
        Block feet = w.getBlockAt(x, y, z), head = w.getBlockAt(x, y + 1, z), base = w.getBlockAt(x, y - 1, z);
        if (!feet.getType().isAir() || !head.getType().isAir() || !base.getType().isSolid() || base.isLiquid()) return null;
        try {
            var lc = org.ayosynk.landClaimPlugin.api.LandClaimAPI.getInstance();
            if (lc == null || lc.isChunkClaimed(world, x >> 4, z >> 4)) return null; // public land only
        } catch (RuntimeException | LinkageError ex) {
            return null; // claim API unavailable fails closed
        }
        return new int[]{y};
    }

    private List<ChunkKey> unloadedCandidateChunks(World w, RegionSnapshot r, RegionQueryService q) {
        LinkedHashSet<ChunkKey> out = new LinkedHashSet<>();
        int max = Math.min(20, r.activeRadius() - 2);
        if (max < 4) return List.of();
        for (int radius = 4; radius <= max; radius += 4) {
            for (int dx = -radius; dx <= radius; dx += 4) {
                for (int dz = -radius; dz <= radius; dz += 4) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius || dx * dx + dz * dz > max * max) continue;
                    int x = r.centerX() + dx, z = r.centerZ() + dz;
                    int cx = x >> 4, cz = z >> 4;
                    if (q.isProtectedCoreChunk(world, cx, cz)) continue;
                    if (!existingGenerated(w, cx, cz) || w.isChunkLoaded(cx, cz)) continue;
                    out.add(new ChunkKey(world, cx, cz));
                    if (out.size() >= MAX_CANDIDATE_CHUNKS) return new ArrayList<>(out);
                }
            }
        }
        return new ArrayList<>(out);
    }

    private static boolean baseRegionUsable(RegionSnapshot r, Site s, World w, String world) {
        return r != null && w != null && world.equals(w.getName()) && world.equals(r.world())
                && s.region().equals(r.id()) && !hiddenRegion(r)
                && r.state() == RegionState.RESTORED && !r.isPaused() && "NONE".equals(r.transitionState());
    }

    private static String mapLoadFailure(ChunkLoadCoordinator.Result result, String subject) {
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

    private static String reasonCodeFor(Availability a) {
        return switch (a) {
            case READY -> "OK";
            case NEEDS_CHUNK_LOAD -> "NEEDS_CHUNK_LOAD";
            case REGION_WAITING -> "REGION_WAITING";
            case LOCKED -> "LOCKED";
            case FIRST_VISIT_REQUIRED -> "FIRST_VISIT_REQUIRED";
            case HIDDEN -> "HIDDEN";
            case UNAVAILABLE -> "UNAVAILABLE";
        };
    }

    @Override
    public Cancel resolveForTravelAsync(UUID player, String routeId, ChunkLoadCoordinator loader, Consumer<AsyncResult> callback) {
        Objects.requireNonNull(callback, "callback");
        if (loader == null || !Bukkit.isPrimaryThread()) {
            callback.accept(AsyncResult.failure("UNAVAILABLE", "传送服务暂不可用，未执行传送。"));
            return Cancel.NONE;
        }
        AsyncJob job = new AsyncJob(player, routeId, loader, callback);
        job.advance();
        return job;
    }

    private final class AsyncJob implements Cancel {
        private final UUID player;
        private final String routeId;
        private final ChunkLoadCoordinator loader;
        private final Consumer<AsyncResult> callback;
        private boolean cancelled;
        private boolean done;
        private boolean regionLoadTried;
        private ChunkLoadCoordinator.Task activeChunkTask;
        private List<ChunkKey> candidateChunks;
        private int candidateIndex;
        private int candidateLoads;

        AsyncJob(UUID player, String routeId, ChunkLoadCoordinator loader, Consumer<AsyncResult> callback) {
            this.player = player;
            this.routeId = routeId;
            this.loader = loader;
            this.callback = callback;
        }

        @Override
        public void cancel() {
            if (done || cancelled) return;
            cancelled = true;
            done = true;
            ChunkLoadCoordinator.Task task = activeChunkTask;
            activeChunkTask = null;
            if (task != null) {
                try {
                    task.cancel();
                } catch (RuntimeException ignored) {
                }
            }
        }

        private void finish(AsyncResult result) {
            if (done || cancelled) return;
            done = true;
            ChunkLoadCoordinator.Task task = activeChunkTask;
            activeChunkTask = null;
            if (task != null && !task.isDone()) {
                try {
                    task.cancel();
                } catch (RuntimeException ignored) {
                }
            }
            try {
                callback.accept(result);
            } catch (RuntimeException ex) {
                plugin.getLogger().warning("Public route async callback failed: " + ex.getClass().getSimpleName());
            }
        }

        private void fail(String code, String detail) {
            finish(AsyncResult.failure(code, detail == null || detail.isBlank() ? "站点暂不可传送。" : detail));
        }

        void advance() {
            if (cancelled || done) return;
            if (!Bukkit.isPrimaryThread()) {
                // All callbacks are delivered on the primary thread by the service backend.
                fail("THREAD", "站点查询必须在服务器主线程执行。");
                return;
            }
            RouteStatus st = inspect(player, routeId);
            if (st.availability() == Availability.READY) {
                Optional<RouteStop> stop = resolveForTravel(player, routeId);
                if (stop.isPresent()) finish(AsyncResult.success(stop.get()));
                else fail("RECHECK_FAILED", "站点状态已变化，请重试。");
                return;
            }
            if (st.availability() == Availability.REGION_WAITING) {
                if (regionLoadTried) {
                    fail("REGION_NOT_READY", "站点区域核实尚未完成（可能需要加载的区块不可用），暂不可传送。");
                    return;
                }
                regionLoadTried = true;
                Site s = sites.get(routeId);
                if (s == null || st.labelZh().isBlank()) {
                    fail("HIDDEN", genericHiddenDetail());
                    return;
                }
                World w = Bukkit.getWorld(world);
                RegionQueryService q = regionService();
                RegionSnapshot r = q == null ? null : q.getRegion(s.region()).orElse(null);
                if (w == null || q == null || !baseRegionUsable(r, s, w, world)) {
                    fail("REGION_LOCKED", st.detailZh());
                    return;
                }
                Set<ChunkCoord> coords;
                try {
                    coords = q.requiredVerificationChunks(s.region());
                } catch (RuntimeException | LinkageError ex) {
                    coords = null;
                }
                if (coords == null || coords.isEmpty()) {
                    fail("VERIFY_CHUNKS_UNAVAILABLE", "站点区域正在等待区块核实，但核实区块清单不可用，暂不可传送。");
                    return;
                }
                if (coords.size() > MAX_VERIFY_CHUNKS) {
                    fail("LIMIT_EXCEEDED", "站点区域核实所需区块数量超出上限，已拒绝加载。");
                    return;
                }
                final RegionQueryService query = q;
                List<ChunkKey> keys = new ArrayList<>();
                for (ChunkCoord c : coords) keys.add(new ChunkKey(world, c.x(), c.z()));
                ChunkLoadCoordinator.Task task = loader.request(keys, result -> {
                    activeChunkTask = null;
                    if (cancelled || done) return;
                    if (!result.ok()) {
                        fail(mapLoadFailure(result, "站点区域核实"), mapLoadFailure(result, "站点区域核实"));
                        return;
                    }
                    try {
                        query.recheckVerification(s.region());
                    } catch (RuntimeException | LinkageError ignored) {
                    }
                    advance();
                });
                if (cancelled || done) {
                    if (task != null) {
                        try {
                            task.cancel();
                        } catch (RuntimeException ignored) {
                        }
                    }
                } else if (activeChunkTask == null) {
                    activeChunkTask = task;
                }
                return;
            }
            if (st.availability() == Availability.NEEDS_CHUNK_LOAD) {
                if (candidateChunks == null) {
                    Site s = sites.get(routeId);
                    if (s == null || st.labelZh().isBlank()) {
                        fail("HIDDEN", genericHiddenDetail());
                        return;
                    }
                    World w = Bukkit.getWorld(world);
                    RegionQueryService q = regionService();
                    RegionSnapshot r = q == null ? null : q.getRegion(s.region()).orElse(null);
                    if (w == null || q == null || !baseRegionUsable(r, s, w, world) || !r.isRestoredFeaturesActive()) {
                        fail("REGION_NOT_READY", "站点区域核实状态已变化，暂不可传送，请重试。");
                        return;
                    }
                    candidateChunks = unloadedCandidateChunks(w, r, q);
                    candidateIndex = 0;
                    if (candidateChunks.isEmpty()) {
                        fail("NO_SAFE_ARRIVAL", st.detailZh());
                        return;
                    }
                }
                advanceCandidateLoad();
                return;
            }
            fail(reasonCodeFor(st.availability()), st.detailZh().isBlank() ? genericHiddenDetail() : st.detailZh());
        }

        private void advanceCandidateLoad() {
            if (cancelled || done || activeChunkTask != null) return;
            RouteStatus st = inspect(player, routeId);
            if (st.availability() == Availability.READY) {
                Optional<RouteStop> stop = resolveForTravel(player, routeId);
                if (stop.isPresent()) finish(AsyncResult.success(stop.get()));
                else fail("RECHECK_FAILED", "站点状态已变化，请重试。");
                return;
            }
            if (st.availability() != Availability.NEEDS_CHUNK_LOAD) {
                fail(reasonCodeFor(st.availability()), st.detailZh());
                return;
            }
            Site s = sites.get(routeId);
            if (s == null || st.labelZh().isBlank()) {
                fail("HIDDEN", genericHiddenDetail());
                return;
            }
            World w = Bukkit.getWorld(world);
            RegionQueryService q = regionService();
            RegionSnapshot r = q == null ? null : q.getRegion(s.region()).orElse(null);
            if (w == null || q == null || !baseRegionUsable(r, s, w, world) || !r.isRestoredFeaturesActive()) {
                fail("REGION_NOT_READY", "站点区域核实状态已变化，暂不可传送，请重试。");
                return;
            }
            while (candidateChunks != null && candidateIndex < candidateChunks.size()) {
                ChunkKey key = candidateChunks.get(candidateIndex++);
                World kw = Bukkit.getWorld(key.world());
                if (kw == null || !existingGenerated(kw, key.x(), key.z()) || kw.isChunkLoaded(key.x(), key.z())) continue;
                if (candidateLoads >= MAX_CANDIDATE_CHUNKS) {
                    fail("LIMIT_EXCEEDED", "目标站点安全落点区块加载数量超出上限，已拒绝进一步加载。");
                    return;
                }
                candidateLoads++;
                ChunkLoadCoordinator.Task task = loader.request(List.of(key), result -> {
                    activeChunkTask = null;
                    if (cancelled || done) return;
                    if (!result.ok()) {
                        fail(mapLoadFailure(result, "目标站点落点"), mapLoadFailure(result, "目标站点落点"));
                        return;
                    }
                    advanceCandidateLoad();
                });
                if (cancelled || done) {
                    if (task != null) {
                        try {
                            task.cancel();
                        } catch (RuntimeException ignored) {
                        }
                    }
                } else if (activeChunkTask == null) {
                    activeChunkTask = task;
                }
                return;
            }
            RouteStatus after = inspect(player, routeId);
            if (after.availability() == Availability.READY) {
                Optional<RouteStop> stop = resolveForTravel(player, routeId);
                if (stop.isPresent()) finish(AsyncResult.success(stop.get()));
                else fail("RECHECK_FAILED", "站点状态已变化，请重试。");
            } else {
                fail(reasonCodeFor(after.availability()), after.detailZh().isBlank() ? "当前未找到安全公共落点。" : after.detailZh());
            }
        }
    }
}
