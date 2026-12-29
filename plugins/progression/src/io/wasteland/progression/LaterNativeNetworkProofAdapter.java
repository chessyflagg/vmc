package io.wasteland.progression;

import com.balugaq.netex.api.data.ItemFlowRecord;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import com.ytdd9527.networksexpansion.core.items.machines.AutoCrafter;
import io.github.sefiraat.networks.NetworkStorage;
import io.github.sefiraat.networks.network.NetworkRoot;
import io.github.sefiraat.networks.slimefun.network.NetworkCell;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import io.wasteland.progression.later.LaterEvidence.NativeProofVerdict;
import io.wasteland.progression.later.LaterEvidence.NetworkIoBatchAuthority;
import io.wasteland.progression.later.LaterEvidence.NetworkIoBatchProof;
import io.wasteland.progression.later.LaterNativeProofPolicy;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeComponent;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeKind;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeRegistration;
import io.wasteland.progression.later.LaterNativeProofRegistry;
import io.wasteland.progression.later.LaterNativeProofRegistry.CompletedSlot;
import io.wasteland.progression.season.SeasonActorPolicy;
import java.util.List;
import java.util.Objects;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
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
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * ROOT-owned C10 NETWORK_IO_BATCH_PROOF native window adapter (read-only observer).
 *
 * <p>It reuses only the native read-only points already observed in the real 73 probe:
 * NetworkStorage.getTopologyNode/getRoot, NetworkRoot.isRecordFlow/getItemFlowRecord, ItemFlowRecord.getActions/
 * getActionsCount, TransportAction.accessor/amount, NetworkCell.SLOTS, AutoCrafter.BLUEPRINT_SLOT, StorageCacheUtils
 * getBlock/getMenu/isDataLoaded/isPendingRemove/getSfId. It never calls enableRecord/disableRecord, never opens a
 * menu, never calls AutoCrafter/Blueprint mutators and never inserts/removes an item.
 *
 * <p>One fixed bounded window observes a registered tiny same-ownership controller/crafter/cell/native-viewer
 * network. Only the native POSITIVE STICK output action at the exact crafter accessor is read; the native
 * negative OAK_PLANKS record is never consulted (it was always 0 in 73). A complete stable state must match
 * exact physical cell diffs (2 OAK_PLANKS consumed / 4 STICK produced per batch), exact record delta and an
 * unchanged blueprint; interference/root/record/cache/block changes or window timeout abort the whole window.
 */
public final class LaterNativeNetworkProofAdapter implements NetworkIoBatchAuthority, Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final LaterNativeProofRegistry registry;
    private final NativeRegistration registration;
    private final World world;
    private final String worldName, goalId, siteRefId;
    private java.util.UUID ownerRep; // immutable while active or awaiting submission
    private final java.util.function.Predicate<java.util.UUID> ownerGuard;
    private final SeasonActorPolicy actorPolicy;
    private final Location controllerLoc, crafterLoc, cellLoc, viewerLoc;
    private final BukkitTask ticker;
    private volatile boolean closed;

    // Main-thread window state only.
    private String activeToken;
    private long startMs, lastObservedMs;
    private int committedBatches;
    private long previousPlanks = -1L, previousSticks = -1L, previousRecordSum = -1L, previousRecordCount = -1L;
    private long basePlanks, baseSticks, baseRecordSum, baseRecordCount;
    private ItemFlowRecord baseRecord;
    private NetworkRoot baseRoot;
    private ItemStack baseBlueprint;
    private boolean interfered;
    private NetworkIoBatchProof lastCompletedProof;

    public LaterNativeNetworkProofAdapter(JavaPlugin plugin, LaterNativeProofRegistry registry,
                                          NativeRegistration registration) {
        this(plugin, registry, registration, SeasonActorPolicy.qaOnly());
    }

    public LaterNativeNetworkProofAdapter(JavaPlugin plugin, LaterNativeProofRegistry registry,
                                          NativeRegistration registration, SeasonActorPolicy actorPolicy) {
        this(plugin, registry, registration, actorPolicy, id -> {
            var p = Bukkit.getPlayer(id);
            return p != null && io.wasteland.progression.later.LaterSeasonPolicy.windowOwnerEligible(actorPolicy,
                    id, p.isOp(), p.isOnline(), p.isDead(), p.getGameMode() == org.bukkit.GameMode.SURVIVAL,
                    p.getWorld().getName());
        });
    }

    public LaterNativeNetworkProofAdapter(JavaPlugin plugin, LaterNativeProofRegistry registry,
            NativeRegistration registration, SeasonActorPolicy actorPolicy,
            java.util.function.Predicate<java.util.UUID> ownerGuard) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.ownerGuard = Objects.requireNonNull(ownerGuard, "ownerGuard");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.registration = Objects.requireNonNull(registration, "registration");
        this.actorPolicy = Objects.requireNonNull(actorPolicy, "actorPolicy");
        LaterNativeProofPolicy.Decision shape = LaterNativeProofPolicy.validateTemplate(registration);
        if (!shape.allowed() || registration.kind() != NativeKind.NETWORK_IO_BATCH) {
            throw new IllegalStateException("C10 native registration refused: " + shape.code() + " " + shape.message());
        }
        if (registration.ownerRep() != null && !actorPolicy.allowsSharedContributionIdentity(registration.ownerRep())) {
            throw new IllegalStateException("C10 owner representative is not allowed by the instance actor policy");
        }
        World w = Bukkit.getWorld(registration.worldName());
        if (w == null) throw new IllegalStateException("C10 registered world not loaded: " + registration.worldName());
        this.world = w;
        this.worldName = registration.worldName();
        this.goalId = registration.goalId();
        this.siteRefId = registration.siteRefId();
        this.ownerRep = registration.ownerRep();
        this.controllerLoc = at(registration.component(LaterNativeProofPolicy.ROLE_CONTROLLER));
        this.crafterLoc = at(registration.component(LaterNativeProofPolicy.ROLE_AUTO_CRAFTER));
        this.cellLoc = at(registration.component(LaterNativeProofPolicy.ROLE_CELL));
        this.viewerLoc = at(registration.component(LaterNativeProofPolicy.ROLE_VIEWER));
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        this.ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    private Location at(NativeComponent c) {
        return new Location(world, c.x(), c.y(), c.z());
    }

    // ------------------------------------------------------------------ explicit ROOT window control

    /** Opens the single fixed window on the main thread; returns its opaque token or null when refused. */
    public String beginWindow() { return beginWindow(registration.ownerRep()); }

    public String beginWindow(java.util.UUID initiator) {
        if (closed || !Bukkit.isPrimaryThread() || !io.wasteland.progression.later.LaterSeasonPolicy.mayStartWindow(
                registration.ownerRep(), initiator, activeToken != null || lastCompletedProof != null,
                initiator != null && actorPolicy.allowsSharedContributionIdentity(initiator) && ownerGuard.test(initiator))) return null;
        ownerRep = initiator;
        try {
            long now = System.currentTimeMillis();
            String token = registry.open(NativeKind.NETWORK_IO_BATCH, goalId, worldName, siteRefId, ownerRep, now);
            if (token == null) return null;
            activeToken = token;
            startMs = now;
            lastObservedMs = 0L;
            committedBatches = 0;
            previousPlanks = previousSticks = previousRecordSum = previousRecordCount = -1L;
            interfered = false;
            baseRecord = null;
            baseRoot = null;
            baseBlueprint = null;
            if (!loadBaseline()) {
                abortWindow("BASELINE_UNVERIFIED");
                return null;
            }
            return token;
        } catch (RuntimeException | LinkageError ex) {
            abortWindow("BASELINE_UNAVAILABLE");
            return null;
        }
    }

    /** Proof built from the last completed window, or null after an abort/no window. */
    public NetworkIoBatchProof completedProof() {
        return lastCompletedProof;
    }

    public String activeToken() { return activeToken; }
    public java.util.UUID windowOwner() { return ownerRep; }

    public void invalidateWindow() {
        if (!Bukkit.isPrimaryThread()) return;
        abortWindow("OWNER_OR_TARGET_INVALID");
        discardCompleted();
    }

    public void discardCompleted() {
        if (!Bukkit.isPrimaryThread()) return;
        if (lastCompletedProof != null) registry.claim(NativeKind.NETWORK_IO_BATCH, lastCompletedProof.eventToken());
        lastCompletedProof = null;
    }

    // ------------------------------------------------------------------ low-frequency narrow scan

    private void tick() {
        if (closed || !Bukkit.isPrimaryThread()) return;
        try {
            if ((activeToken != null || lastCompletedProof != null) && !ownerGuard.test(ownerRep)) {
                invalidateWindow();
                return;
            }
            if (activeToken == null) return;
            long now = System.currentTimeMillis();
            if (!LaterNativeProofPolicy.withinWindow(startMs, now, LaterNativeProofPolicy.NETWORK_WINDOW_TTL_MS)) {
                finalizeAtDeadline(now);
                return;
            }
            if (interfered) {
                abortWindow("INTERFERENCE_OBSERVED");
                return;
            }
            scan(now);
        } catch (RuntimeException | LinkageError ex) {
            invalidateWindow();
        }
    }

    private boolean loadBaseline() {
        if (!windowBlocksLive()) return false;
        NetworkRoot root = rootAt(crafterLoc);
        if (root == null || rootAt(controllerLoc) != root || rootAt(cellLoc) != root || rootAt(viewerLoc) != root) {
            return false;
        }
        if (!root.isRecordFlow()) return false;
        ItemFlowRecord rf = root.getItemFlowRecord();
        if (rf == null) return false;
        ItemStack bp = blueprint();
        if (bp == null) return false;
        long[] counts = cellCounts();
        if (counts == null) return false;
        long[] rec = recordStats(rf);
        if (rec == null) return false;
        baseRoot = root;
        baseRecord = rf;
        baseBlueprint = bp.clone();
        basePlanks = counts[0];
        baseSticks = counts[1];
        baseRecordSum = rec[0];
        baseRecordCount = rec[1];
        previousPlanks = basePlanks;
        previousSticks = baseSticks;
        previousRecordSum = baseRecordSum;
        previousRecordCount = baseRecordCount;
        lastObservedMs = System.currentTimeMillis();
        return true;
    }

    private void scan(long now) {
        if (!registry.recordScan(NativeKind.NETWORK_IO_BATCH, activeToken, now)) {
            abortWindow("SCAN_WINDOW_OR_BUDGET_EXCEEDED");
            return;
        }
        if (!windowBlocksLive()) {
            abortWindow("REGISTERED_BLOCK_OR_CACHE_CHANGED");
            return;
        }
        NetworkRoot root = rootAt(crafterLoc);
        if (root == null || root != baseRoot || rootAt(controllerLoc) != baseRoot
                || rootAt(cellLoc) != baseRoot || rootAt(viewerLoc) != baseRoot) {
            abortWindow("ROOT_CHANGED");
            return;
        }
        if (!root.isRecordFlow()) {
            abortWindow("RECORD_FLOW_DISABLED");
            return;
        }
        ItemFlowRecord rf = root.getItemFlowRecord();
        if (rf == null || rf != baseRecord) {
            abortWindow("RECORD_CHANGED");
            return;
        }
        ItemStack bp = blueprint();
        if (bp == null) {
            abortWindow("BLUEPRINT_CHANGED");
            return;
        }
        long[] counts = cellCounts();
        if (counts == null) {
            abortWindow("CELL_CACHE_UNLOADED");
            return;
        }
        long[] rec = recordStats(rf);
        if (rec == null) {
            abortWindow("RECORD_UNSTABLE");
            return;
        }
        long planks = counts[0], sticks = counts[1], recSum = rec[0], recCount = rec[1];
        if (planks > basePlanks || sticks < baseSticks || recSum < baseRecordSum || recCount < baseRecordCount) {
            abortWindow("ROLLBACK_OR_MANUAL_CHANGE");
            return;
        }
        boolean stable = planks == previousPlanks && sticks == previousSticks
                && recSum == previousRecordSum && recCount == previousRecordCount;
        previousPlanks = planks;
        previousSticks = sticks;
        previousRecordSum = recSum;
        previousRecordCount = recCount;
        if (!stable) return; // wait for a second identical complete scan; never score a single-frame diff

        long planksConsumed = basePlanks - planks;
        long sticksGained = sticks - baseSticks;
        long recSumDelta = recSum - baseRecordSum;
        long recCountDelta = recCount - baseRecordCount;
        if (recCountDelta == 0L) {
            if (committedBatches > 0 || planksConsumed != 0L || sticksGained != 0L || recSumDelta != 0L) {
                abortWindow("UNALIGNED_OR_RECORD_CLEARED");
                return;
            }
            lastObservedMs = now;
            return;
        }
        long batches = recCountDelta;
        if (batches > 4L || batches < committedBatches || planksConsumed != batches * 2L
                || sticksGained != batches * 4L || recSumDelta != batches * 4L) {
            abortWindow("UNALIGNED_OR_ROLLBACK_STATE");
            return;
        }
        lastObservedMs = now;
        if (batches >= 4L) {
            committedBatches = 4;
            finalizeNow(now, 4);
            return;
        }
        if (batches > committedBatches) committedBatches = (int) batches;
    }

    private void finalizeAtDeadline(long now) {
        if (interfered || activeToken == null || committedBatches <= 0 || lastObservedMs <= 0L
                || lastObservedMs - startMs > LaterNativeProofPolicy.NETWORK_WINDOW_TTL_MS) {
            abortWindow("DEADLINE_NO_COMPLETE_STABLE_BATCH");
            return;
        }
        try {
            if (!windowBlocksLive()) {
                abortWindow("FINAL_STATE_CHANGED");
                return;
            }
            NetworkRoot root = rootAt(crafterLoc);
            if (root == null || root != baseRoot || rootAt(controllerLoc) != baseRoot
                    || rootAt(cellLoc) != baseRoot || rootAt(viewerLoc) != baseRoot
                    || !root.isRecordFlow() || root.getItemFlowRecord() != baseRecord) {
                abortWindow("FINAL_ROOT_RECORD_CHANGED");
                return;
            }
            if (blueprint() == null) {
                abortWindow("FINAL_BLUEPRINT_CHANGED");
                return;
            }
            long[] counts = cellCounts();
            long[] rec = recordStats(baseRecord);
            if (counts == null || rec == null || counts[0] != previousPlanks || counts[1] != previousSticks
                    || rec[0] != previousRecordSum || rec[1] != previousRecordCount) {
                abortWindow("FINAL_STATE_UNSTABLE");
                return;
            }
            finalizeNow(now, committedBatches);
        } catch (RuntimeException | LinkageError ex) {
            abortWindow("FINAL_PROBE_UNAVAILABLE");
        }
    }

    private void finalizeNow(long now, int units) {
        String token = activeToken;
        if (token == null || units <= 0 || units > 4 || lastObservedMs <= 0L) {
            abortWindow("FINALIZE_REFUSED");
            return;
        }
        List<RecipeItem> consumed = LaterNativeProofPolicy.networkConsumed(units);
        List<RecipeItem> produced = LaterNativeProofPolicy.networkProduced(units);
        CompletedSlot slot = new CompletedSlot(NativeKind.NETWORK_IO_BATCH, token, goalId, worldName, siteRefId,
                ownerRep, units, consumed, produced, List.of(), 0, lastObservedMs, now, "");
        if (!registry.complete(slot)) {
            abortWindow("WINDOW_COMPLETE_REFUSED");
            return;
        }
        activeToken = null;
        lastCompletedProof = new NetworkIoBatchProof(token, goalId, worldName, siteRefId,
                LaterNativeProofPolicy.EVENT_SOURCE_NETWORK_IO, lastObservedMs, consumed, produced);
    }

    private void abortWindow(String reason) {
        String token = activeToken;
        activeToken = null;
        if (token != null) registry.abort(NativeKind.NETWORK_IO_BATCH, token);
        previousPlanks = previousSticks = previousRecordSum = previousRecordCount = -1L;
        committedBatches = 0;
        lastObservedMs = 0L;
        baseRoot = null;
        baseRecord = null;
        baseBlueprint = null;
    }

    // ------------------------------------------------------------------ read-only native probes (73-equivalent)

    private boolean windowBlocksLive() {
        if (world == null || controllerLoc == null || crafterLoc == null || cellLoc == null || viewerLoc == null) {
            return false;
        }
        if (!liveBlock(controllerLoc, LaterNativeProofPolicy.ITEM_CONTROLLER)
                || !liveBlock(crafterLoc, LaterNativeProofPolicy.ITEM_AUTO_CRAFTER)
                || !liveBlock(cellLoc, LaterNativeProofPolicy.ITEM_CELL)
                || !liveBlock(viewerLoc, LaterNativeProofPolicy.ITEM_VIEWER)) return false;
        return StorageCacheUtils.getMenu(crafterLoc) != null && StorageCacheUtils.getMenu(cellLoc) != null
                && StorageCacheUtils.getMenu(viewerLoc) != null;
    }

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

    private NetworkRoot rootAt(Location loc) {
        try {
            var d = NetworkStorage.getTopologyNode(loc);
            return d == null || d.getNode() == null ? null : d.getNode().getRoot();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private ItemStack blueprint() {
        BlockMenu menu = StorageCacheUtils.getMenu(crafterLoc);
        if (menu == null) return null;
        ItemStack bp = menu.getItemInSlot(AutoCrafter.BLUEPRINT_SLOT);
        if (bp == null || bp.getType().isAir() || bp.getAmount() <= 0) return null;
        if (baseBlueprint != null && (bp.getAmount() != baseBlueprint.getAmount() || !bp.isSimilar(baseBlueprint))) {
            return null;
        }
        return bp;
    }

    private long[] cellCounts() {
        BlockMenu menu = StorageCacheUtils.getMenu(cellLoc);
        if (menu == null) return null;
        long planks = 0L, sticks = 0L;
        for (int slot : NetworkCell.SLOTS) {
            ItemStack item = menu.getItemInSlot(slot);
            if (item == null || item.getType().isAir() || item.getAmount() <= 0) continue;
            if (item.getType() == Material.OAK_PLANKS) planks += item.getAmount();
            else if (item.getType() == Material.STICK) sticks += item.getAmount();
        }
        return new long[]{planks, sticks};
    }

    /** Only the real POSITIVE STICK output rows for the exact crafter accessor; negative planks record is ignored. */
    private long[] recordStats(ItemFlowRecord rf) {
        long before = rf.getActionsCount();
        var rows = rf.getActions().get(new ItemStack(Material.STICK));
        long sum = 0L;
        int count = 0;
        if (rows != null) {
            if (rows.size() > LaterNativeProofPolicy.MAX_RECORD_ROWS) return null;
            for (var row : List.copyOf(rows)) {
                if (row.accessor() == null || !row.accessor().equals(crafterLoc)) continue;
                long amount = row.amount();
                if (amount <= 0L) return null; // native positive output actions only
                sum += amount;
                count++;
            }
        }
        long after = rf.getActionsCount();
        if (before != after) return null; // record mutated during read: unstable frame
        return new long[]{sum, count};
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
    public NativeProofVerdict verifyNetworkIoBatch(NetworkIoBatchProof proof, String expectedGoalId,
                                                  String expectedWorld, String expectedSiteRef) {
        if (proof == null) return NativeProofVerdict.denied("INVALID_ARGUMENT", "缺少网络批次证据。");
        if (closed || !Bukkit.isPrimaryThread() || ownerRep == null || !ownerGuard.test(ownerRep))
            return NativeProofVerdict.denied("OWNER_INVALID", "窗口代表/现场条件已失效。");
        CompletedSlot slot = registry.claim(NativeKind.NETWORK_IO_BATCH, proof.eventToken());
        if (slot == null) {
            return NativeProofVerdict.denied("NATIVE_WINDOW_NOT_IN_FLIGHT", "窗口令牌未登记为已完成原生窗口或已重复使用。");
        }
        if (!ownerRep.equals(slot.creditedPlayer()) || !slot.goalId().equals(expectedGoalId) || !slot.worldName().equals(expectedWorld)
                || !slot.siteRefId().equals(expectedSiteRef) || !goalId.equals(proof.goalId())
                || !worldName.equals(proof.worldName()) || !siteRefId.equals(proof.siteRefId())) {
            return NativeProofVerdict.denied("NATIVE_REGISTRATION_MISMATCH", "窗口令牌与冻结目标/世界/站点注册不一致。");
        }
        if (!LaterNativeProofPolicy.EVENT_SOURCE_NETWORK_IO.equals(proof.eventSource())
                || proof.observedEpochMs() != slot.observedEpochMs()
                || !proof.consumed().equals(slot.consumed()) || !proof.produced().equals(slot.produced())
                || !LaterNativeProofPolicy.matchesNetworkItems(proof.consumed(), proof.produced(), slot.units())) {
            return NativeProofVerdict.denied("NATIVE_PROOF_MISMATCH", "网络批次证据与受信 in-flight 窗口记录不一致。");
        }
        return NativeProofVerdict.accepted(slot.units(), slot.creditedPlayer(), List.of(), 0,
                "真实原生 Networks 自动合成正向输出窗口已核验（完整稳定批次=" + slot.units() + "）。");
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try { ticker.cancel(); } catch (RuntimeException ignored) { }
        HandlerList.unregisterAll(this);
        abortWindow("ADAPTER_CLOSED");
        discardCompleted();
    }
}
