package io.wasteland.progression;

import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.api.events.AsyncMachineOperationFinishEvent;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.core.attributes.EnergyNetComponent;
import io.github.thebusybiscuit.slimefun4.core.networks.energy.EnergyNet;
import io.github.thebusybiscuit.slimefun4.implementation.operations.CraftingOperation;
import io.wasteland.progression.later.LaterEvidence.EnergyGridLoadAuthority;
import io.wasteland.progression.later.LaterEvidence.EnergyGridLoadProof;
import io.wasteland.progression.later.LaterEvidence.NativeProofVerdict;
import io.wasteland.progression.later.LaterNativeProofPolicy;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeComponent;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeKind;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeRegistration;
import io.wasteland.progression.later.LaterNativeProofRegistry;
import io.wasteland.progression.later.LaterNativeProofRegistry.CompletedSlot;
import io.wasteland.progression.season.SeasonActorPolicy;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * ROOT-owned C13 ENERGY_GRID_LOAD_PROOF native window adapter.
 *
 * <p>It reuses only the read-only points already observed in the real 73 probe and the passed C5/C6 async
 * bridge pattern: StorageCacheUtils.getBlock/isDataLoaded/isPendingRemove/getSfId, SlimefunItem.getById,
 * EnergyNetComponent.getChargeLong(location, data), EnergyNet.getNetworkFromLocation/getGenerators/
 * getRegulator/getConsumers/getCapacitors, and AsyncMachineOperationFinishEvent with a finished
 * CraftingOperation for the registered ELECTRIC_FURNACE consumer. It never calls ...OrCreate, setCharge,
 * addCharge, removeCharge or getGeneratedOutputLong and never modifies an item, block or charge.
 *
 * <p>Hard async boundary: the finish listener only copies immutable coordinates/token/time into a bounded
 * queue; all world/energy/ledger work happens on the primary thread. One bounded window starts only when all
 * registered energy charges are zero (no precharge) and the registered regulator's loaded EnergyNet contains
 * exactly the registered coal+solar generators (no external power), the one consumer and the registered
 * capacitors. Six consecutive real consumer completions with a readable negative registered charge delta are
 * required. Warm-up completions before the first negative-delta segment are ignored (never credited); any
 * non-qualifying completion after the load phase, interference, unloaded cache, block/network change or
 * timeout voids the whole window. Daylight/rated output/inventory are never production and no solar-only
 * output claim is made.
 */
public final class LaterNativeEnergyGridProofAdapter implements EnergyGridLoadAuthority, Listener, AutoCloseable {
    private static final int MAX_PENDING_FINISHES = 32;
    private static final long MAX_FINISH_AGE_MS = 5_000L;

    private record EnergyProbe(Location location, String slimefunId) {}
    private record ConsumerFinish(String windowToken, String operationToken, long observedEpochMs) {}

    private final JavaPlugin plugin;
    private final LaterNativeProofRegistry registry;
    private final NativeRegistration registration;
    private final World world;
    private final String worldName, goalId, siteRefId;
    private UUID ownerRep; // immutable while active or awaiting submission
    private final java.util.function.Predicate<UUID> ownerGuard;
    private final SeasonActorPolicy actorPolicy;
    private final Location coalLoc, solarLoc, regulatorLoc, consumerLoc;
    private final List<Location> capacitorLocs;
    private final List<Location> allBlocks;
    private final List<EnergyProbe> energyProbes;
    private final int consumerX, consumerY, consumerZ;
    private final ArrayBlockingQueue<ConsumerFinish> finishes = new ArrayBlockingQueue<>(MAX_PENDING_FINISHES);
    private final SeasonC6MachineBridge.OperationIdentityTokens operationTokens =
            new SeasonC6MachineBridge.OperationIdentityTokens();
    private final BukkitTask ticker;
    private volatile String activeToken;
    private volatile boolean closed;

    // Main-thread window state only.
    private long startMs, lastPeriodicScanMs, lastChargesAtMs;
    private int segments;
    private EnergyNet baseNet;
    private String baseGridId;
    private long[] lastCharges;
    private volatile boolean interfered;
    private EnergyGridLoadProof lastCompletedProof;

    public LaterNativeEnergyGridProofAdapter(JavaPlugin plugin, LaterNativeProofRegistry registry,
                                             NativeRegistration registration) {
        this(plugin, registry, registration, SeasonActorPolicy.qaOnly());
    }

    public LaterNativeEnergyGridProofAdapter(JavaPlugin plugin, LaterNativeProofRegistry registry,
                                             NativeRegistration registration, SeasonActorPolicy actorPolicy) {
        this(plugin, registry, registration, actorPolicy, id -> {
            var p = Bukkit.getPlayer(id);
            return p != null && io.wasteland.progression.later.LaterSeasonPolicy.windowOwnerEligible(actorPolicy,
                    id, p.isOp(), p.isOnline(), p.isDead(), p.getGameMode() == org.bukkit.GameMode.SURVIVAL,
                    p.getWorld().getName());
        });
    }

    public LaterNativeEnergyGridProofAdapter(JavaPlugin plugin, LaterNativeProofRegistry registry,
            NativeRegistration registration, SeasonActorPolicy actorPolicy,
            java.util.function.Predicate<UUID> ownerGuard) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.ownerGuard = Objects.requireNonNull(ownerGuard, "ownerGuard");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.registration = Objects.requireNonNull(registration, "registration");
        this.actorPolicy = Objects.requireNonNull(actorPolicy, "actorPolicy");
        LaterNativeProofPolicy.Decision shape = LaterNativeProofPolicy.validateTemplate(registration);
        if (!shape.allowed() || registration.kind() != NativeKind.ENERGY_GRID_LOAD) {
            throw new IllegalStateException("C13 native registration refused: " + shape.code() + " " + shape.message());
        }
        if (registration.ownerRep() != null && !actorPolicy.allowsSharedContributionIdentity(registration.ownerRep())) {
            throw new IllegalStateException("C13 owner representative is not allowed by the instance actor policy");
        }
        World w = Bukkit.getWorld(registration.worldName());
        if (w == null) throw new IllegalStateException("C13 registered world not loaded: " + registration.worldName());
        this.world = w;
        this.worldName = registration.worldName();
        this.goalId = registration.goalId();
        this.siteRefId = registration.siteRefId();
        this.ownerRep = registration.ownerRep();
        this.coalLoc = at(registration.component(LaterNativeProofPolicy.ROLE_COAL_GENERATOR));
        this.solarLoc = at(registration.component(LaterNativeProofPolicy.ROLE_SOLAR_GENERATOR));
        this.regulatorLoc = at(registration.component(LaterNativeProofPolicy.ROLE_ENERGY_REGULATOR));
        this.consumerLoc = at(registration.component(LaterNativeProofPolicy.ROLE_CONSUMER));
        this.capacitorLocs = new ArrayList<>();
        for (NativeComponent c : registration.components()) {
            if (LaterNativeProofPolicy.ROLE_CAPACITOR.equals(c.role())) capacitorLocs.add(at(c));
        }
        if (capacitorLocs.isEmpty()) throw new IllegalStateException("C13 requires at least one capacitor registration");
        List<Location> blocks = new ArrayList<>();
        blocks.add(coalLoc);
        blocks.add(solarLoc);
        blocks.add(regulatorLoc);
        blocks.add(consumerLoc);
        blocks.addAll(capacitorLocs);
        this.allBlocks = List.copyOf(blocks);
        List<EnergyProbe> probes = new ArrayList<>();
        probes.add(new EnergyProbe(coalLoc, LaterNativeProofPolicy.ITEM_COAL_GENERATOR));
        probes.add(new EnergyProbe(solarLoc, LaterNativeProofPolicy.ITEM_SOLAR_GENERATOR));
        probes.add(new EnergyProbe(consumerLoc, LaterNativeProofPolicy.C13_CONSUMER_ID));
        for (Location cap : capacitorLocs) probes.add(new EnergyProbe(cap, LaterNativeProofPolicy.ITEM_CAPACITOR));
        this.energyProbes = List.copyOf(probes);
        this.consumerX = consumerLoc.getBlockX();
        this.consumerY = consumerLoc.getBlockY();
        this.consumerZ = consumerLoc.getBlockZ();
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        this.ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    private Location at(NativeComponent c) {
        return new Location(world, c.x(), c.y(), c.z());
    }

    // ------------------------------------------------------------------ explicit ROOT window control

    /** Opens the single fixed window on the main thread; returns its opaque token or null when refused. */
    public String beginWindow() { return beginWindow(registration.ownerRep()); }

    public String beginWindow(UUID initiator) {
        if (closed || !Bukkit.isPrimaryThread() || !io.wasteland.progression.later.LaterSeasonPolicy.mayStartWindow(
                registration.ownerRep(), initiator, activeToken != null || lastCompletedProof != null,
                initiator != null && actorPolicy.allowsSharedContributionIdentity(initiator) && ownerGuard.test(initiator))) return null;
        ownerRep = initiator;
        try {
            long now = System.currentTimeMillis();
            String token = registry.open(NativeKind.ENERGY_GRID_LOAD, goalId, worldName, siteRefId, ownerRep, now);
            if (token == null) return null;
            activeToken = token;
            startMs = now;
            lastPeriodicScanMs = now;
            lastChargesAtMs = now;
            segments = 0;
            interfered = false;
            finishes.clear();
            baseNet = null;
            baseGridId = null;
            lastCharges = null;
            EnergyNet net = verifyGridAndNetwork();
            if (net == null) {
                abortWindow("INITIAL_GRID_UNVERIFIED");
                return null;
            }
            long[] initial = readCharges();
            if (initial == null || !allZero(initial)) {
                abortWindow("INITIAL_PRECHARGE_OR_UNREADABLE");
                return null;
            }
            baseNet = net;
            baseGridId = "grid-" + Integer.toHexString(System.identityHashCode(net));
            lastCharges = initial;
            return token;
        } catch (RuntimeException | LinkageError ex) {
            abortWindow("INITIAL_GRID_UNAVAILABLE");
            return null;
        }
    }

    /** Proof built from the last completed window, or null after an abort/no window. */
    public EnergyGridLoadProof completedProof() {
        return lastCompletedProof;
    }

    public String activeToken() { return activeToken; }
    public UUID windowOwner() { return ownerRep; }

    public void invalidateWindow() {
        if (!Bukkit.isPrimaryThread()) return;
        abortWindow("OWNER_OR_TARGET_INVALID");
        discardCompleted();
    }

    public void discardCompleted() {
        if (!Bukkit.isPrimaryThread()) return;
        if (lastCompletedProof != null) registry.claim(NativeKind.ENERGY_GRID_LOAD, lastCompletedProof.eventToken());
        lastCompletedProof = null;
    }

    // ------------------------------------------------------------------ main-thread queue/scan tick

    private void tick() {
        if (closed || !Bukkit.isPrimaryThread()) return;
        try {
            if ((activeToken != null || lastCompletedProof != null) && !ownerGuard.test(ownerRep)) {
                invalidateWindow();
                return;
            }
        } catch (RuntimeException | LinkageError ex) {
            invalidateWindow();
            return;
        }
        String token = activeToken;
        if (token == null) {
            finishes.clear();
            return;
        }
        try {
            long now = System.currentTimeMillis();
            if (!LaterNativeProofPolicy.withinWindow(startMs, now, LaterNativeProofPolicy.GRID_WINDOW_TTL_MS)) {
                abortWindow("WINDOW_TIMEOUT");
                return;
            }
            if (interfered) {
                abortWindow("INTERFERENCE_OBSERVED");
                return;
            }
            ConsumerFinish finish = finishes.poll();
            if (finish != null) {
                if (!finishes.isEmpty()) {
                    abortWindow("MULTIPLE_FINISHES_IN_TICK");
                    return;
                }
                if (!token.equals(finish.windowToken()) || finish.operationToken().isEmpty()) {
                    abortWindow("STALE_FINISH_TOKEN");
                    return;
                }
                handleFinish(finish, now);
                return;
            }
            if (now - lastPeriodicScanMs >= LaterNativeProofPolicy.SCAN_PERIOD_MS) {
                if (!registry.recordScan(NativeKind.ENERGY_GRID_LOAD, token, now)) {
                    abortWindow("SCAN_WINDOW_OR_BUDGET_EXCEEDED");
                    return;
                }
                if (verifyGridAndNetwork() == null) {
                    abortWindow("GRID_CHANGED_OR_CACHE_UNLOADED");
                    return;
                }
                long[] charges = readCharges();
                if (charges == null) {
                    abortWindow("ENERGY_UNREADABLE");
                    return;
                }
                lastCharges = charges;
                lastChargesAtMs = now;
                lastPeriodicScanMs = now;
            }
        } catch (RuntimeException | LinkageError ex) {
            abortWindow("NATIVE_PROBE_UNAVAILABLE");
        }
    }

    private void handleFinish(ConsumerFinish finish, long now) {
        if (now - finish.observedEpochMs() < -LaterNativeProofPolicy.MAX_CLOCK_SKEW_MS
                || now - finish.observedEpochMs() > MAX_FINISH_AGE_MS) {
            abortWindow("FINISH_AGE_OUT_OF_BOUNDS");
            return;
        }
        if (lastCharges == null || now - lastChargesAtMs > 3_000L) {
            abortWindow("ENERGY_BASELINE_STALE");
            return;
        }
        if (verifyGridAndNetwork() == null) {
            abortWindow("GRID_CHANGED_AT_FINISH");
            return;
        }
        long[] after = readCharges();
        if (after == null) {
            abortWindow("ENERGY_UNREADABLE_AT_FINISH");
            return;
        }
        long beforeTotal = sum(lastCharges);
        long afterTotal = sum(after);
        boolean anyDecrease = false;
        for (int i = 0; i < after.length; i++) {
            if (after[i] < lastCharges[i]) anyDecrease = true;
        }
        boolean consumed = beforeTotal > 0L && afterTotal < beforeTotal && anyDecrease;
        lastCharges = after;
        lastChargesAtMs = now;
        lastPeriodicScanMs = now;
        if (!consumed) {
            if (segments == 0) return; // warm-up completion before the consecutive load phase; never credited
            abortWindow("LOAD_CONTINUITY_BROKEN");
            return;
        }
        segments++;
        if (segments >= LaterNativeProofPolicy.C13_REQUIRED_SEGMENTS) completeWindow(now);
    }

    private void completeWindow(long now) {
        String token = activeToken;
        if (token == null || segments != LaterNativeProofPolicy.C13_REQUIRED_SEGMENTS || baseGridId == null) {
            abortWindow("COMPLETE_INVALID");
            return;
        }
        int ticks = (int) Math.max(1L, Math.min((long) LaterNativeProofPolicy.C13_MAX_LOAD_TICKS,
                (now - startMs) / 50L));
        List<String> machines = LaterNativeProofPolicy.gridMachines();
        CompletedSlot slot = new CompletedSlot(NativeKind.ENERGY_GRID_LOAD, token, goalId, worldName, siteRefId,
                ownerRep, segments, List.of(), List.of(), machines, ticks, now, now, baseGridId);
        if (!registry.complete(slot)) {
            abortWindow("WINDOW_COMPLETE_REFUSED");
            return;
        }
        activeToken = null;
        finishes.clear();
        lastCompletedProof = new EnergyGridLoadProof(token, goalId, worldName, siteRefId, baseGridId, now,
                ticks, machines);
    }

    private void abortWindow(String reason) {
        String token = activeToken;
        activeToken = null;
        if (token != null) registry.abort(NativeKind.ENERGY_GRID_LOAD, token);
        finishes.clear();
        segments = 0;
        baseNet = null;
        baseGridId = null;
        lastCharges = null;
        lastChargesAtMs = 0L;
        lastPeriodicScanMs = 0L;
    }

    // ------------------------------------------------------------------ read-only native grid probes (73-equivalent)

    private boolean liveBlock(Location loc, String expectedId) {
        if (world == null || loc == null || loc.getWorld() != world) return false;
        if (!world.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) return false;
        var data = StorageCacheUtils.getBlock(loc);
        if (data == null || !data.isDataLoaded() || data.isPendingRemove()
                || !expectedId.equals(data.getSfId())) return false;
        SlimefunItem item = SlimefunItem.getById(expectedId);
        if (item == null || item.isDisabled()) return false;
        Material expected = item.getItem().getType();
        Material actual = loc.getBlock().getType();
        return actual == (expected.isBlock() ? expected : Material.FURNACE);
    }

    /** Read-only membership/external-source validation on the same loaded EnergyNet; never ...OrCreate. */
    private EnergyNet verifyGridAndNetwork() {
        if (world == null) return null;
        if (!liveBlock(coalLoc, LaterNativeProofPolicy.ITEM_COAL_GENERATOR)
                || !liveBlock(solarLoc, LaterNativeProofPolicy.ITEM_SOLAR_GENERATOR)
                || !liveBlock(regulatorLoc, LaterNativeProofPolicy.ITEM_ENERGY_REGULATOR)
                || !liveBlock(consumerLoc, LaterNativeProofPolicy.C13_CONSUMER_ID)) return null;
        for (Location cap : capacitorLocs) {
            if (!liveBlock(cap, LaterNativeProofPolicy.ITEM_CAPACITOR)) return null;
        }
        for (Location loc : allBlocks) {
            if (!world.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) return null;
        }
        try {
            EnergyNet net = EnergyNet.getNetworkFromLocation(regulatorLoc);
            if (net == null || (baseNet != null && net != baseNet)) return null;
            for (Location loc : allBlocks) if (EnergyNet.getNetworkFromLocation(loc) != net) return null;
            var generators = net.getGenerators();
            if (generators == null || generators.size() != 2
                    || !generators.containsKey(coalLoc) || !generators.containsKey(solarLoc)) return null;
            if (!sameBlock(net.getRegulator(), regulatorLoc)) return null;
            var consumers = net.getConsumers();
            if (consumers == null || consumers.size() != 1 || !consumers.containsKey(consumerLoc)) return null;
            var capacitors = net.getCapacitors();
            if (capacitors == null || capacitors.size() != capacitorLocs.size()) return null;
            for (Location cap : capacitorLocs) if (!capacitors.containsKey(cap)) return null;
            return net;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private long[] readCharges() {
        long[] out = new long[energyProbes.size()];
        for (int i = 0; i < out.length; i++) {
            EnergyProbe probe = energyProbes.get(i);
            try {
                var data = StorageCacheUtils.getBlock(probe.location());
                if (data == null || !data.isDataLoaded() || data.isPendingRemove()
                        || !probe.slimefunId().equals(data.getSfId())) return null;
                SlimefunItem item = SlimefunItem.getById(probe.slimefunId());
                if (item == null || item.isDisabled() || !(item instanceof EnergyNetComponent comp)) return null;
                long charge = comp.getChargeLong(probe.location(), data);
                if (charge < 0L) return null;
                out[i] = charge;
            } catch (RuntimeException | LinkageError ex) {
                return null;
            }
        }
        return out;
    }

    private static long sum(long[] values) {
        long total = 0L;
        for (long v : values) total += v;
        return total;
    }

    private static boolean allZero(long[] values) {
        for (long v : values) if (v != 0L) return false;
        return true;
    }

    private static boolean sameBlock(Location a, Location b) {
        if (a == null || b == null || a.getWorld() == null || b.getWorld() == null) return false;
        return a.getWorld().getName().equals(b.getWorld().getName())
                && a.getBlockX() == b.getBlockX() && a.getBlockY() == b.getBlockY()
                && a.getBlockZ() == b.getBlockZ();
    }

    // ------------------------------------------------------------------ async bridge (immutable copy only)

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRealFinish(AsyncMachineOperationFinishEvent event) {
        String token = activeToken;
        if (closed || token == null || event == null) return;
        try {
            // Async-safe: copies only immutable IDs/coordinates; never touches Bukkit world/inventory/ledger.
            if (!(event.getProcessor().getOwner() instanceof SlimefunItem sf)) return;
            if (!LaterNativeProofPolicy.C13_CONSUMER_ID.equals(sf.getId())) return;
            if (!(event.getOperation() instanceof CraftingOperation op) || !op.isFinished()) return;
            var pos = event.getPosition();
            if (pos == null || pos.getWorld() == null || !worldName.equals(pos.getWorld().getName())) return;
            if (pos.getX() != consumerX || pos.getY() != consumerY || pos.getZ() != consumerZ) return;
            String opToken = operationTokens.claimToken(op);
            if (opToken == null) return; // duplicate event for the same completed operation
            if (!finishes.offer(new ConsumerFinish(token, opToken, System.currentTimeMillis()))) {
                interfered = true; // bounded queue overflow: abort on main thread (fail-closed)
            }
        } catch (RuntimeException | LinkageError ignored) {
            // Fail closed: a broken/hostile event never falls back to a synthetic grant.
        }
    }

    // ------------------------------------------------------------------ interference detection (fail-closed)

    private void touched() {
        if (activeToken != null) interfered = true;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryOpen(InventoryOpenEvent event) { touched(); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClick(InventoryClickEvent event) { touched(); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryDrag(InventoryDragEvent event) { touched(); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockPlace(BlockPlaceEvent event) { touched(); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockBreak(BlockBreakEvent event) { touched(); }

    // ------------------------------------------------------------------ trusted one-shot in-flight authority

    @Override
    public NativeProofVerdict verifyEnergyGridLoad(EnergyGridLoadProof proof, String expectedGoalId,
                                                   String expectedWorld, String expectedSiteRef) {
        if (proof == null) return NativeProofVerdict.denied("INVALID_ARGUMENT", "缺少电网持续负载证据。");
        if (closed || !Bukkit.isPrimaryThread() || ownerRep == null || !ownerGuard.test(ownerRep))
            return NativeProofVerdict.denied("OWNER_INVALID", "窗口代表/现场条件已失效。");
        CompletedSlot slot = registry.claim(NativeKind.ENERGY_GRID_LOAD, proof.eventToken());
        if (slot == null) {
            return NativeProofVerdict.denied("NATIVE_WINDOW_NOT_IN_FLIGHT", "窗口令牌未登记为已完成原生窗口或已重复使用。");
        }
        if (!ownerRep.equals(slot.creditedPlayer()) || !slot.goalId().equals(expectedGoalId) || !slot.worldName().equals(expectedWorld)
                || !slot.siteRefId().equals(expectedSiteRef) || !goalId.equals(proof.goalId())
                || !worldName.equals(proof.worldName()) || !siteRefId.equals(proof.siteRefId())) {
            return NativeProofVerdict.denied("NATIVE_REGISTRATION_MISMATCH", "窗口令牌与冻结目标/世界/站点注册不一致。");
        }
        if (slot.units() != LaterNativeProofPolicy.C13_REQUIRED_SEGMENTS
                || !slot.gridId().equals(proof.gridId())
                || proof.observedEpochMs() != slot.observedEpochMs()
                || proof.sustainedLoadTicks() != slot.sustainedTicks()
                || !proof.machines().equals(slot.machines())
                || !LaterNativeProofPolicy.matchesGridMachines(proof.machines())
                || !LaterNativeProofPolicy.validLoadTicks(proof.sustainedLoadTicks())) {
            return NativeProofVerdict.denied("NATIVE_PROOF_MISMATCH", "电网负载证据与受信 in-flight 窗口记录不一致。");
        }
        return NativeProofVerdict.accepted(slot.units(), slot.creditedPlayer(), slot.machines(), slot.sustainedTicks(),
                "真实原生电网连续负载窗口已核验（连续耗能完成段=" + slot.units() + "，无预充/无外来电源）。");
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try { ticker.cancel(); } catch (RuntimeException ignored) { }
        HandlerList.unregisterAll(this);
        abortWindow("ADAPTER_CLOSED");
        discardCompleted();
        operationTokens.clear();
    }
}
