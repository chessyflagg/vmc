package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.deleted.xapocalypse.xApocalypseUtils.ZombieType;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import de.oliver.fancynpcs.api.FancyNpcsPlugin;
import de.oliver.fancynpcs.api.Npc;
import de.oliver.fancynpcs.api.events.NpcInteractEvent;
import de.oliver.fancynpcs.api.events.NpcsLoadedEvent;
import io.github.thebusybiscuit.slimefun4.api.events.SlimefunBlockBreakEvent;
import io.github.thebusybiscuit.slimefun4.api.events.SlimefunBlockPlaceEvent;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.wasteland.progression.RegionFacilityEngine.*;
import io.wasteland.progression.RegionPlan.*;
import io.wasteland.progression.api.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.logging.Level;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.ayosynk.landClaimPlugin.api.event.ClaimCreateEvent;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.banner.Pattern;
import org.bukkit.block.banner.PatternType;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Lightable;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.sign.Side;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BannerMeta;
import org.bukkit.plugin.Plugin;

/**
 * Runtime coordinator for the P1-A configurable Region Restoration framework.
 *
 * Strict 3-domain fault separation:
 * 1. Facility Protection Domain (`isProtectionActive()`): depends ONLY on validated `regions.yml`
 *    (`plan != null && plan.enabled`). Ledger startup errors or runtime storage faults NEVER disable
 *    managed anchor, readonly preserved block, or core-chunk claim protection!
 * 2. Region Business Domain (`isBusinessAvailable()` / `isEnabled()`): depends on `plan.enabled`
 *    AND healthy `RegionLedger`. Degrades cleanly when ledger is unavailable/faulted without
 *    dropping facility protection or pausing main campaign quests.
 * 3. Main Campaign Domain (`WastelandProgression`): completely isolated from region faults.
 */
final class RegionManager implements Listener, RegionQueryService, RegionContributionService, AutoCloseable {
    private static final MiniMessage MINI = MiniMessage.miniMessage();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private final WastelandProgression plugin;
    // Only this region listener may hand its genuine, previously uncancelled event to the main quest.
    private java.util.function.Predicate<NpcInteractEvent> nativeNpcHandoff = event -> false;
    void bindNativeNpcHandoff(java.util.function.Predicate<NpcInteractEvent> listener) {
        nativeNpcHandoff = java.util.Objects.requireNonNull(listener);
    }
    private final xApocalypse xa;
    private final String defaultWorld;
    private final IntSupplier eraSupplier;
    private final IntPredicate chapterDone;
    private final BooleanSupplier safeDawnSupplier;
    private final BooleanSupplier noBloodMoonSupplier;

    private final RegionPlan plan;
    private final RegionLedger ledger;
    private final String startupLedgerError;
    private final RegionFacilityEngine facilities;
    private final TechBlockAccess techAccess;
    private final BoatRouteTracker boatTracker = new BoatRouteTracker();
    private final List<RegionLedger.Credit> creditQueue = new ArrayList<>();
    private final Set<String> warnedHooks = new HashSet<>();
    private final RegionVerificationTracker verification;
    private static final long PUBLIC_EXPORT_HEARTBEAT_MS = 30_000L;
    private final Set<String> pendingConsistencyRegions = new LinkedHashSet<>();
    private final Path publicStatusPath;
    private String lastPublicPayloadSig = "";
    private long lastPublicExportMs = 0L;

    private boolean goalsVerified;
    private LocalDate lastPrunedSupplyDay;
    private BlueMapBridge blueMapBridge;

    RegionManager(
            WastelandProgression plugin,
            xApocalypse xa,
            String defaultWorld,
            IntSupplier eraSupplier,
            IntPredicate chapterDone,
            BooleanSupplier safeDawnSupplier,
            BooleanSupplier noBloodMoonSupplier) throws Exception {
        this.plugin = Objects.requireNonNull(plugin);
        this.xa = xa;
        this.defaultWorld = defaultWorld;
        this.eraSupplier = Objects.requireNonNull(eraSupplier);
        this.chapterDone = Objects.requireNonNull(chapterDone);
        this.safeDawnSupplier = Objects.requireNonNull(safeDawnSupplier);
        this.noBloodMoonSupplier = Objects.requireNonNull(noBloodMoonSupplier);
        this.verification = new RegionVerificationTracker(plugin.getLogger());
        this.publicStatusPath = plugin.getDataFolder().toPath().resolve("regions-public-status.json");

        Path cfgPath = plugin.getDataFolder().toPath().resolve("regions.yml");
        if (!Files.exists(cfgPath)) {
            plugin.saveResource("regions.yml", false);
        }
        var validation = RegionConfigValidator.validate(cfgPath);
        if (!validation.valid()) {
            throw new IllegalStateException("regions.yml validation failed: " + String.join("; ", validation.errors()));
        }
        for (String w : validation.warnings()) {
            plugin.getLogger().warning("[Regions] " + w);
        }
        this.plan = validation.plan();
        if (!plan.enabled) {
            this.ledger = null;
            this.startupLedgerError = null;
            this.facilities = null;
            this.techAccess = null;
            writePublicStatusSnapshot(true);
            plugin.getLogger().info("[Regions] Framework loaded in disabled mode (regions.yml enabled=false; world untouched).");
            return;
        }

        // Domain 1: Activate facility protection listeners FIRST so ledger faults NEVER disable protection!
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        registerClaimProtectionHook();

        // Domain 2: Attempt to open RegionLedger independently; failure suspends ONLY region business
        RegionLedger openedLedger = null;
        String ledgerErr = null;
        try {
            openedLedger = new RegionLedger(plugin.getDataFolder().toPath().resolve("regions-v1.properties"), plan);
        } catch (Exception ex) {
            ledgerErr = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            plugin.getLogger().log(Level.SEVERE,
                    "[Regions] Region ledger unavailable (region business suspended, but facility anchor & core-chunk protection remains ACTIVE; main campaign unaffected)", ex);
        }
        this.ledger = openedLedger;
        this.startupLedgerError = ledgerErr;
        this.techAccess = new SlimefunTechAccessImpl();
        Path snapDir = plugin.getDataFolder().toPath().resolve("region-snapshots");
        this.facilities = new RegionFacilityEngine(snapDir, new BukkitWorldAccess(), new LandClaimAccessImpl(), this.techAccess);

        if (this.ledger != null) {
            this.verification.seedInitial(
                    plan.regions.stream().map(RegionDef::id).toList(),
                    RegionVerificationState.UNVERIFIED_STARTUP,
                    "awaiting startup verification");
            for (RegionDef r : plan.regions) {
                this.pendingConsistencyRegions.add(r.id());
            }
            registerOptionalVisualHooks();
            plugin.getLogger().info("[Regions] Loaded " + plan.regions.size() + " configured region(s); ledger schema="
                    + RegionLedger.SCHEMA_VERSION + ", supplyRetentionDays=" + plan.dailySupplyRetentionDays);
        }
        writePublicStatusSnapshot(true);
    }

    private void registerClaimProtectionHook() {
        if (isPluginEnabled("LandClaimPlugin")) {
            try {
                plugin.getServer().getPluginManager().registerEvents(new LandClaimGuardListener(), plugin);
                plugin.getLogger().info("[Regions] LandClaimPlugin ClaimCreateEvent core-chunk guard active.");
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("LandClaimGuard", ex);
            }
        } else {
            plugin.getLogger().warning("[Regions] LandClaimPlugin not enabled; facility mutations will FAIL CLOSED.");
        }
    }

    private void registerOptionalVisualHooks() {
        if (isPluginEnabled("FancyNpcs")) {
            try {
                plugin.getServer().getPluginManager().registerEvents(new FancyNpcBridge(), plugin);
                plugin.getLogger().info("[Regions] FancyNpcs conservative interaction hook registered.");
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("FancyNpcs", ex);
            }
        }

        if (isPluginEnabled("BlueMap")) {
            try {
                blueMapBridge = new BlueMapBridge();
                blueMapBridge.register();
                plugin.getLogger().info("[Regions] BlueMap conservative public marker hook registered.");
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("BlueMap", ex);
                blueMapBridge = null;
            }
        }
    }

    private boolean isPluginEnabled(String name) {
        Plugin p = plugin.getServer().getPluginManager().getPlugin(name);
        return p != null && p.isEnabled();
    }

    private void warnOnce(String key, Throwable ex) {
        if (warnedHooks.add(key)) {
            plugin.getLogger().log(Level.WARNING, "[Regions] Soft hook degraded [" + key + "]: " + ex.getClass().getSimpleName() + " " + ex.getMessage());
        }
    }

    /** Called 40 ticks after startup once Slimefun items are loaded; isolated from CampaignLedger problem(). */
    void validateRuntimeGoals() {
        if (!isBusinessAvailable()) return;
        for (RegionDef r : plan.regions) {
            for (StageSpec stage : List.of(r.investigating(), r.repairing())) {
                for (RegionGoal g : stage.goals()) {
                    if (g.kind().equals("sf") || g.kind().equals("sfplace")) {
                        boolean anyEnabled = g.allowedMachineIds().stream().anyMatch(id -> {
                            SlimefunItem sf = SlimefunItem.getById(id);
                            return sf != null && !sf.isDisabled();
                        });
                        if (g.kind().equals("sf")) {
                            SlimefunItem sf = SlimefunItem.getById(g.arg());
                            anyEnabled = sf != null && !sf.isDisabled();
                        }
                        if (!anyEnabled) {
                            plugin.getLogger().warning("[Regions] Slimefun item/machine not enabled for "
                                    + r.id() + "." + g.key() + " (" + g.arg() + "); goal will reject submissions until item exists.");
                        }
                    }
                }
            }
        }
        goalsVerified = true;
        runStartupConsistencyChecks();
        syncAllOptionalVisuals();
        writePublicStatusSnapshot(true);
    }

    private void runStartupConsistencyChecks() {
        if (!isBusinessAvailable() || facilities == null) return;
        pendingConsistencyRegions.clear();
        for (RegionDef r : plan.regions) {
            reconcileRegionConsistency(r);
        }
    }

    private void reconcileRegionConsistency(RegionDef r) {
        if (!isBusinessAvailable() || facilities == null) return;
        RegionState st = ledger.state(r.id());
        String tr = ledger.transition(r.id());
        Optional<RegionState> tt = ledger.transitionTarget(r.id());
        ConsistencyReport rep = facilities.checkConsistency(r, st, tr, tt, ledger);
        switch (rep.status()) {
            case CONSISTENT -> {
                pendingConsistencyRegions.remove(r.id());
                if (verification.transition(r.id(), RegionVerificationState.VERIFIED, "consistent")) {
                    syncRegionVisuals(r, st);
                    writePublicStatusSnapshot(false);
                }
            }
            case DEFERRED_UNLOADED -> {
                pendingConsistencyRegions.add(r.id());
                if (verification.transition(r.id(), RegionVerificationState.WAITING_UNLOADED, rep.detail())) {
                    syncRegionVisuals(r, st);
                    writePublicStatusSnapshot(false);
                }
            }
            case WORLD_AHEAD_OF_LEDGER_APPLYING, WORLD_AHEAD_OF_LEDGER_SNAPSHOT, LEDGER_AHEAD_OF_WORLD,
                    INTERRUPTED_APPLYING_OLD_WORLD, INTERRUPTED_APPLYING_MIXED, WORLD_DRIFT_CONFLICT -> {
                pendingConsistencyRegions.remove(r.id());
                String reason = rep.status().name() + ":" + rep.detail();
                boolean vChanged = verification.transition(r.id(), RegionVerificationState.FAULT_MISMATCH, rep.status().name());
                if (vChanged) {
                    syncRegionVisuals(r, st);
                }
                if (ledger.operationalState(r.id()) != RegionOperationalState.FAULT_PAUSED
                        || !reason.equals(ledger.faultReason(r.id()))) {
                    try {
                        ledger.markFaultPaused(r.id(), reason);
                    } catch (IOException ex) {
                        plugin.getLogger().log(Level.SEVERE, "[Regions] Failed to persist consistency fault on " + r.id(), ex);
                    }
                }
                writePublicStatusSnapshot(false);
            }
        }
    }

    boolean isRegionVerifiedReady(String regionId) {
        return isBusinessAvailable()
                && goalsVerified
                && verification.isReady(regionId)
                && !pendingConsistencyRegions.contains(regionId);
    }

    RegionVerificationState verificationState(String regionId) {
        return verification.state(regionId);
    }

    String exportPublicJson(long checkedAtEpochSec) {
        return RegionPublicExporter.toJson(plan, ledger, eraSupplier.getAsInt(), checkedAtEpochSec, verification.snapshotStates());
    }

    private void writePublicStatusSnapshot(boolean force) {
        writePublicStatusSnapshot(force, false);
    }

    private void writePublicStatusSnapshot(boolean force, boolean shuttingDown) {
        try {
            long nowMs = System.currentTimeMillis();
            long nowSec = nowMs / 1000L;
            com.google.gson.JsonObject payload = shuttingDown
                    ? RegionPublicExporter.buildUnavailablePayload(nowSec)
                    : RegionPublicExporter.buildPublicPayload(plan, ledger, eraSupplier.getAsInt(), nowSec, verification.snapshotStates());
            com.google.gson.JsonObject sigObj = payload.deepCopy();
            sigObj.remove("checked_at");
            String sig = RegionPublicExporter.toJsonString(sigObj);
            if (!force && sig.equals(lastPublicPayloadSig) && (nowMs - lastPublicExportMs < PUBLIC_EXPORT_HEARTBEAT_MS)) {
                return;
            }
            RegionPublicExporter.writeAtomic(publicStatusPath, payload);
            lastPublicPayloadSig = sig;
            lastPublicExportMs = nowMs;
        } catch (IOException | RuntimeException ex) {
            warnOnce("PublicExport", ex);
        }
    }

    @Override
    public boolean isProtectionActive() {
        return plan != null && plan.enabled;
    }

    @Override
    public boolean isBusinessAvailable() {
        return plan != null && plan.enabled && ledger != null && !ledger.storageFault();
    }

    @Override
    public boolean isEnabled() {
        return isBusinessAvailable();
    }

    RegionPlan plan() { return plan; }
    RegionLedger ledger() { return ledger; }

    private boolean eligiblePlayer(Player p, RegionDef r) {
        return p != null && p.isOnline() && p.getGameMode() == GameMode.SURVIVAL
                && p.getWorld().getName().equals(r.bounds().world());
    }

    private boolean nearCoords(Player p, int x, int y, int z, int radius) {
        return p.getLocation().distanceSquared(new Location(p.getWorld(), x + 0.5, y, z + 0.5)) <= (double) radius * radius;
    }

    private boolean inDonationArea(Player p, RegionDef r) {
        if (nearCoords(p, 13, 72, 12, 12)) return true;
        return r.bounds().allowRegionDonation()
                && r.bounds().inActiveRadius(p.getWorld().getName(), p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ());
    }

    static boolean isHiddenFromPlayer(RegionDef r, RegionLedger ledger) {
        if (r == null) return true;
        if (!r.publicVisible()) return true;
        if (ledger == null || ledger.storageFault()) return true;
        return ledger.state(r.id()) == RegionState.UNDISCOVERED && r.hideUntilDiscovered();
    }

    // ==================== RegionQueryService ====================

    static RegionOperationalState effectiveOperational(RegionOperationalState op, boolean globalPaused) {
        return globalPaused && op == RegionOperationalState.ACTIVE ? RegionOperationalState.PAUSED : op;
    }
    private RegionSnapshot toSnapshot(RegionDef r) {
        RegionState st = ledger.state(r.id());
        RegionOperationalState op = effectiveOperational(ledger.operationalState(r.id()), ledger.globalPaused());
        String tr = ledger.transition(r.id());
        String tt = ledger.transitionTarget(r.id()).map(Enum::name).orElse("");
        RegionVerificationState vs = verification.state(r.id());
        boolean verifiedReady = isRegionVerifiedReady(r.id());
        return new RegionSnapshot(
                r.id(), r.title(), st, op, tr, tt, r.publicVisible(), r.hideUntilDiscovered(),
                r.bounds().world(), r.bounds().center().x(), r.bounds().center().y(), r.bounds().center().z(),
                r.bounds().discoverRadius(), r.bounds().activeRadius(), r.bounds().safeRadius(),
                r.restoredFeatures().safeZoneSuppressNormalSpawns(),
                verifiedReady, vs.name()
        );
    }

    @Override
    public Optional<RegionSnapshot> getRegion(String regionId) {
        if (!isBusinessAvailable() || regionId == null) return Optional.empty();
        return plan.region(regionId).map(this::toSnapshot);
    }

    @Override
    public Collection<RegionSnapshot> getAllRegions() {
        if (!isBusinessAvailable()) return List.of();
        List<RegionSnapshot> out = new ArrayList<>();
        for (RegionDef r : plan.regions) out.add(toSnapshot(r));
        return List.copyOf(out);
    }

    @Override
    public Optional<RegionSnapshot> getRegionAt(Location loc) {
        if (!isBusinessAvailable() || loc == null || loc.getWorld() == null) return Optional.empty();
        String w = loc.getWorld().getName();
        for (RegionDef r : plan.regions) {
            if (r.bounds().inActiveRadius(w, loc.getX(), loc.getY(), loc.getZ())) {
                return Optional.of(toSnapshot(r));
            }
        }
        return Optional.empty();
    }

    @Override
    public boolean isInRestoredSafeZone(Location loc) {
        if (!isBusinessAvailable() || ledger.globalPaused() || loc == null || loc.getWorld() == null) return false;
        String w = loc.getWorld().getName();
        for (RegionDef r : plan.regions) {
            if (r.restoredFeatures().safeZoneSuppressNormalSpawns()
                    && ledger.state(r.id()) == RegionState.RESTORED
                    && ledger.operationalState(r.id()) == RegionOperationalState.ACTIVE
                    && "NONE".equals(ledger.transition(r.id()))
                    && isRegionVerifiedReady(r.id())
                    && r.bounds().inSafeRadius(w, loc.getX(), loc.getY(), loc.getZ())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Facility Protection Domain — decoupled from ledger availability/fault state!
     */
    static boolean isProtectedCoreChunk(RegionPlan plan, String world, int chunkX, int chunkZ) {
        if (plan == null || !plan.enabled || world == null) return false;
        for (RegionDef r : plan.regions) {
            if (!r.bounds().world().equals(world)) continue;
            for (ChunkPos cp : r.bounds().protectedCoreChunks()) {
                if (cp.x() == chunkX && cp.z() == chunkZ) return true;
            }
        }
        return false;
    }

    /**
     * Facility Protection Domain — decoupled from ledger availability/fault state!
     */
    static boolean isProtectedAnchor(RegionPlan plan, String world, int bx, int by, int bz) {
        if (plan == null || !plan.enabled || world == null) return false;
        for (RegionDef r : plan.regions) {
            if (!r.bounds().world().equals(world)) continue;
            for (ManagedAnchor a : r.managedAnchors()) {
                if (a.pos().x() == bx && a.pos().y() == by && a.pos().z() == bz) return true;
            }
            for (BlockPos p : r.bounds().readonlyPreservedBlocks()) {
                if (p.x() == bx && p.y() == by && p.z() == bz) return true;
            }
        }
        return false;
    }

    static boolean isInstallSlotBlock(RegionPlan plan, String world, int bx, int by, int bz) {
        if (plan == null || !plan.enabled || world == null) return false;
        for (RegionDef r : plan.regions) {
            if (!r.bounds().world().equals(world)) continue;
            for (RegionGoal g : r.allGoals()) {
                if ("sfplace".equals(g.kind()) && g.matchesInstallSlot(bx, by, bz)) return true;
            }
        }
        return false;
    }

    private boolean isRestoredInstallSlot(Location loc) {
        if (!isProtectionActive() || loc == null || loc.getWorld() == null) return false;
        String w = loc.getWorld().getName();
        int bx = loc.getBlockX(), by = loc.getBlockY(), bz = loc.getBlockZ();
        for (RegionDef r : plan.regions) {
            if (!r.bounds().world().equals(w)) continue;
            for (RegionGoal g : r.allGoals()) {
                if ("sfplace".equals(g.kind()) && g.matchesInstallSlot(bx, by, bz)) {
                    // Protect installed slot permanently once RESTORED, or fail-safe protect if ledger faulted!
                    if (ledger == null || ledger.storageFault() || ledger.state(r.id()) == RegionState.RESTORED) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @Override
    public boolean isProtectedCoreChunk(String world, int chunkX, int chunkZ) {
        return isProtectedCoreChunk(plan, world, chunkX, chunkZ);
    }

    @Override
    public boolean isProtectedAnchor(Location blockLoc) {
        if (blockLoc == null || blockLoc.getWorld() == null) return false;
        return isProtectedAnchor(plan, blockLoc.getWorld().getName(),
                blockLoc.getBlockX(), blockLoc.getBlockY(), blockLoc.getBlockZ());
    }

    @Override
    public int getWorldEra() { return eraSupplier.getAsInt(); }

    @Override
    public boolean isChapterDone(int chapterId) { return chapterDone.test(chapterId); }

    /**
     * Read-only verification chunk list for travel's bounded non-generating async loader.
     * Hidden/undiscovered/non-public/unknown regions always return empty; never loads or generates.
     */
    @Override
    public Set<RegionQueryService.ChunkCoord> requiredVerificationChunks(String regionId) {
        if (!isBusinessAvailable() || !goalsVerified || regionId == null || ledger == null) return Set.of();
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null || !r.publicVisible() || isHiddenFromPlayer(r, ledger)) return Set.of();
        LinkedHashSet<RegionQueryService.ChunkCoord> out = new LinkedHashSet<>();
        for (ManagedAnchor a : r.managedAnchors()) {
            if (a.severity() == AnchorSeverity.CRITICAL && a.kind() != AnchorKind.MARKER_ONLY) {
                out.add(new RegionQueryService.ChunkCoord(a.pos().chunkX(), a.pos().chunkZ()));
            }
        }
        if (ledger.state(regionId) == RegionState.RESTORED) {
            for (RegionGoal g : r.allGoals()) {
                if (!"sfplace".equals(g.kind())) continue;
                for (String ck : ledger.activeMachineCoords(regionId, g.key())) {
                    BlockPos pos = RegionFacilityEngine.parseCoordKey(ck);
                    if (pos != null) out.add(new RegionQueryService.ChunkCoord(pos.chunkX(), pos.chunkZ()));
                }
            }
        }
        return Collections.unmodifiableSet(out);
    }

    /**
     * Re-runs only the existing read-only consistency reconciliation when this region is still in
     * the pending/unloaded verification set. Cannot force VERIFIED, clear faults, or bypass paused,
     * transition, or undiscovered guards.
     */
    @Override
    public void recheckVerification(String regionId) {
        if (!isBusinessAvailable() || !goalsVerified || regionId == null) return;
        RegionDef r = plan.region(regionId).orElse(null);
        if (r != null && pendingConsistencyRegions.contains(regionId)) {
            reconcileRegionConsistency(r);
        }
    }

    // ==================== RegionContributionService ====================

    @Override
    public int creditGoal(String regionId, String goalKey, UUID playerId, String playerName, String eventId, int amount) {
        if (!isBusinessAvailable() || !goalsVerified || regionId == null || goalKey == null || playerId == null || eventId == null || amount < 1) {
            return 0;
        }
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("RegionContributionService.creditGoal must run on primary thread");
        }
        try {
            int credited = ledger.credit(new RegionLedger.Credit(regionId, playerId.toString(), playerName, goalKey, eventId, amount),
                    eraSupplier.getAsInt(), chapterDone);
            if (credited > 0) evaluateStageCompletion(regionId);
            return credited;
        } catch (IOException ex) {
            isolateRegionFault(regionId, "CREDIT_IO_FAILURE:" + ex.getMessage(), ex);
            return 0;
        }
    }

    @Override
    public boolean tryDiscover(String regionId, UUID playerId, String playerName) {
        if (!isBusinessAvailable() || regionId == null || playerId == null) return false;
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("RegionContributionService.tryDiscover must run on primary thread");
        }
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null) return false;
        try {
            if (!ledger.canDiscover(regionId, eraSupplier.getAsInt(), chapterDone)) return false;
            boolean ok;
            if (r.transitionPolicy().toInvestigating() == TransitionMode.SAFE_DAWN || hasCriticalAnchorsFor(r, RegionState.INVESTIGATING)) {
                ok = ledger.requestTransition(regionId, RegionState.INVESTIGATING, eraSupplier.getAsInt(), chapterDone);
                if (ok && r.transitionPolicy().toInvestigating() == TransitionMode.IMMEDIATE) {
                    executeTransition(r, RegionState.INVESTIGATING, playerId);
                }
            } else {
                ok = ledger.discover(regionId, playerId.toString(), playerName, eraSupplier.getAsInt(), chapterDone);
                if (ok) {
                    applyDecorativeOnlyBestEffort(r, RegionState.UNDISCOVERED, RegionState.INVESTIGATING);
                    onStateCommitted(r, RegionState.UNDISCOVERED, RegionState.INVESTIGATING, playerId);
                }
            }
            return ok;
        } catch (IOException ex) {
            isolateRegionFault(regionId, "DISCOVER_IO_FAILURE:" + ex.getMessage(), ex);
            return false;
        }
    }

    @Override
    public double getPlayerStageScore(String regionId, RegionState stage, UUID playerId) {
        if (!isBusinessAvailable() || playerId == null) return 0.0;
        return ledger.stageScore(regionId, stage, playerId.toString());
    }

    @Override
    public double getPlayerTotalScore(String regionId, UUID playerId) {
        if (!isBusinessAvailable() || playerId == null) return 0.0;
        return ledger.totalScore(regionId, playerId.toString());
    }

    // ==================== Unified Tick Reuse (Zero Extra Timers!) ====================

    void flush() {
        if (!isBusinessAvailable() || creditQueue.isEmpty()) return;
        List<RegionLedger.Credit> batch = List.copyOf(creditQueue);
        creditQueue.clear();
        try {
            int credited = ledger.creditBatch(batch, eraSupplier.getAsInt(), chapterDone);
            if (credited > 0) {
                Set<String> touched = new LinkedHashSet<>();
                for (var c : batch) touched.add(c.regionId());
                for (String rid : touched) evaluateStageCompletion(rid);
            }
        } catch (IOException ex) {
            plugin.getLogger().log(Level.SEVERE, "[Regions] Batch credit flush IO error; region business suspended (protection active, campaign unaffected)", ex);
        }
    }

    void tick() {
        if (!isBusinessAvailable() || !goalsVerified) return;

        // 1. Prune historical SETTLED daily supply records once per Beijing day (never touches IN_FLIGHT/receipts/tx/contrib)
        LocalDate today = LocalDate.now(Expansion.ZONE);
        if (!today.equals(lastPrunedSupplyDay)) {
            try {
                int pruned = ledger.pruneSettledDailySupply(today, plan.dailySupplyRetentionDays);
                lastPrunedSupplyDay = today;
                if (pruned > 0) {
                    plugin.getLogger().info("[Regions] Pruned " + pruned + " settled daily supply record(s) older than "
                            + plan.dailySupplyRetentionDays + " days.");
                }
            } catch (IOException ex) {
                plugin.getLogger().log(Level.WARNING, "[Regions] Daily supply prune failed", ex);
            }
        }

        // 2. Retry deferred consistency checks once chunks become loaded (no force-loading)
        if (!pendingConsistencyRegions.isEmpty()) {
            for (String rid : List.copyOf(pendingConsistencyRegions)) {
                plan.region(rid).ifPresent(this::reconcileRegionConsistency);
            }
        }

        // Low-frequency heartbeat & change-driven public status snapshot (zero extra timers)
        writePublicStatusSnapshot(false);

        if (ledger.globalPaused()) return;
        int curEra = eraSupplier.getAsInt();
        boolean isSafeDawn = safeDawnSupplier.getAsBoolean();

        for (RegionDef r : plan.regions) {
            if (ledger.operationalState(r.id()).isBlocked() || ledger.pendingDonation(r.id()).isPresent()) continue;
            if (pendingConsistencyRegions.contains(r.id())) continue;
            RegionState st = ledger.state(r.id());
            String tr = ledger.transition(r.id());

            if ("NONE".equals(tr) && st == RegionState.INVESTIGATING
                    && ledger.readyToAdvanceTo(r.id(), RegionState.REPAIRING, curEra, chapterDone)) {
                try {
                    ledger.requestTransition(r.id(), RegionState.REPAIRING, curEra, chapterDone);
                    tr = "REQUESTED";
                } catch (IOException ex) {
                    isolateRegionFault(r.id(), "REQUEST_REPAIRING_IO:" + ex.getMessage(), ex);
                    continue;
                }
            }
            if ("NONE".equals(tr) && st == RegionState.REPAIRING
                    && ledger.readyToAdvanceTo(r.id(), RegionState.RESTORED, curEra, chapterDone)) {
                try {
                    ledger.requestTransition(r.id(), RegionState.RESTORED, curEra, chapterDone);
                    tr = "REQUESTED";
                } catch (IOException ex) {
                    isolateRegionFault(r.id(), "REQUEST_RESTORED_IO:" + ex.getMessage(), ex);
                    continue;
                }
            }

            if ("REQUESTED".equals(tr)) {
                RegionState target = ledger.transitionTarget(r.id()).orElse(null);
                if (target == null) continue;
                TransitionMode mode = transitionModeFor(r, target);
                if (mode == TransitionMode.SAFE_DAWN && !isSafeDawn) continue;
                executeTransition(r, target, null);
            }
        }
    }

    /** Called from WastelandProgression's existing 100-tick voyageTick() loop (only online survival players). */
    void samplePlayers(java.lang.reflect.Method shipLookup) {
        if (!isBusinessAvailable() || !goalsVerified || ledger.globalPaused()) return;
        int curEra = eraSupplier.getAsInt();
        long nowMs = System.currentTimeMillis();

        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (p.getGameMode() != GameMode.SURVIVAL) {
                boatTracker.clearPlayer(p.getUniqueId());
                continue;
            }
            Location loc = p.getLocation();
            String pw = loc.getWorld().getName();

            // 1. Passive discovery scan
            for (RegionDef r : plan.regions) {
                if (ledger.state(r.id()) == RegionState.UNDISCOVERED
                        && r.bounds().inDiscoverRadius(pw, loc.getX(), loc.getY(), loc.getZ())
                        && ledger.canDiscover(r.id(), curEra, chapterDone)) {
                    tryDiscover(r.id(), p.getUniqueId(), p.getName());
                }
            }

            // 2. Vessel sampling: prioritize real vanilla Boat; verify actual water (no blind BlockShips bypass!)
            Entity vehicle = p.getVehicle();
            boolean vanillaBoat = vehicle instanceof Boat;
            boolean blockShip = false;
            if (!vanillaBoat && vehicle != null && shipLookup != null) {
                try {
                    blockShip = shipLookup.invoke(null, vehicle) != null;
                } catch (ReflectiveOperationException ex) {
                    warnOnce("BlockShips", ex);
                }
            }
            boolean inWater = false;
            if (vanillaBoat) {
                Boat.Status bs = ((Boat) vehicle).getStatus();
                inWater = bs == Boat.Status.IN_WATER
                        || bs == Boat.Status.UNDER_WATER
                        || bs == Boat.Status.UNDER_FLOWING_WATER;
            } else if (blockShip) {
                inWater = isVehicleInRealWater(vehicle);
            }

            var sample = new BoatRouteTracker.Sample(
                    p.getUniqueId(), p.getName(), pw,
                    loc.getX(), loc.getY(), loc.getZ(),
                    true, vanillaBoat, blockShip,
                    vehicle == null ? null : vehicle.getUniqueId(), inWater, nowMs);

            for (RegionDef r : plan.regions) {
                if (ledger.isBlocked(r.id())) continue;
                RegionState st = ledger.state(r.id());
                StageSpec spec = r.stageSpec(st);
                if (spec == null) continue;
                for (RegionGoal g : spec.goals()) {
                    if (g.kind().equals("boat_route") && g.boatRoute() != null
                            && ledger.goalOpen(r.id(), g.key(), curEra, chapterDone)) {
                        var res = boatTracker.sample(r.id(), g.key(), r.bounds().world(), g.boatRoute(), sample);
                        if (res.outcome() == BoatRouteTracker.StepOutcome.STARTED) {
                            p.sendMessage("§b【" + r.title() + "】§f航线起点已确认（1/" + res.totalCheckpoints() + "），请保持乘船依序经过检查点。");
                        } else if (res.outcome() == BoatRouteTracker.StepOutcome.CHECKPOINT_ADVANCED) {
                            p.sendMessage("§b【" + r.title() + "】§f航线检查点已通过（" + (res.checkpointIndex() + 1) + "/" + res.totalCheckpoints() + "）。");
                        } else if (res.outcome() == BoatRouteTracker.StepOutcome.COMPLETED) {
                            enqueue(r.id(), p, g.key(), res.eventId(), 1);
                            p.sendMessage("§a【" + r.title() + "】§f航线抵达目标完成：" + g.title());
                        }
                    } else if (g.kind().equals("voyage") && g.voyageScope() != null
                            && ledger.goalOpen(r.id(), g.key(), curEra, chapterDone)) {
                        var res = boatTracker.sampleVoyage(r.id(), g.key(), r.bounds(), g.voyageScope(), sample);
                        if (res.outcome() == BoatRouteTracker.StepOutcome.COMPLETED) {
                            enqueue(r.id(), p, g.key(), stableUuid(res.eventId()), 1);
                        }
                    }
                }
            }
        }
    }

    private static boolean isVehicleInRealWater(Entity vehicle) {
        if (vehicle == null) return false;
        Location vloc = vehicle.getLocation();
        World w = vloc.getWorld();
        if (w == null || !w.isChunkLoaded(vloc.getBlockX() >> 4, vloc.getBlockZ() >> 4)) return false;
        for (int dy = 0; dy >= -1; dy--) {
            Block b = w.getBlockAt(vloc.getBlockX(), vloc.getBlockY() + dy, vloc.getBlockZ());
            if (b.getType() == Material.WATER) return true;
            if (b.getBlockData() instanceof Waterlogged wl && wl.isWaterlogged()) return true;
        }
        return false;
    }

    private void enqueue(String regionId, Player p, String goalKey, String eventId, int amount) {
        if (!isBusinessAvailable() || creditQueue.size() >= 256) flush();
        if (isBusinessAvailable()) {
            creditQueue.add(new RegionLedger.Credit(regionId, p.getUniqueId().toString(), p.getName(), goalKey, eventId, amount));
        }
    }

    private void evaluateStageCompletion(String regionId) {
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null || !isBusinessAvailable() || ledger.isBlocked(regionId)) return;
        RegionState st = ledger.state(regionId);
        int curEra = eraSupplier.getAsInt();
        if (st == RegionState.INVESTIGATING && ledger.stageComplete(regionId, RegionState.INVESTIGATING)) {
            plugin.getServer().broadcastMessage("§6【区域复兴】§a" + r.title() + " 调查阶段已完成！§f符合贡献分者可在 /menu regions 领取阶段奖励。");
            if (ledger.readyToAdvanceTo(regionId, RegionState.REPAIRING, curEra, chapterDone)) {
                try {
                    ledger.requestTransition(regionId, RegionState.REPAIRING, curEra, chapterDone);
                    if (r.transitionPolicy().toRepairing() == TransitionMode.IMMEDIATE) {
                        executeTransition(r, RegionState.REPAIRING, null);
                    }
                } catch (IOException ex) {
                    isolateRegionFault(regionId, "ADVANCE_REPAIRING_IO:" + ex.getMessage(), ex);
                }
            } else {
                plugin.getServer().broadcastMessage("§7【区域复兴】" + r.title() + " 抢修阶段将在时代 " + (r.repairing().prerequisites().minEra() + 1) + " 开放。");
            }
        } else if (st == RegionState.REPAIRING && ledger.stageComplete(regionId, RegionState.REPAIRING)) {
            plugin.getServer().broadcastMessage("§6【区域复兴】§a" + r.title() + " 抢修目标已全部达成！§f将在下一个安全黎明核验机器与设施后恢复。");
            try {
                ledger.requestTransition(regionId, RegionState.RESTORED, curEra, chapterDone);
                if (r.transitionPolicy().toRestored() == TransitionMode.IMMEDIATE) {
                    executeTransition(r, RegionState.RESTORED, null);
                }
            } catch (IOException ex) {
                isolateRegionFault(regionId, "ADVANCE_RESTORED_IO:" + ex.getMessage(), ex);
            }
        }
    }

    private void executeTransition(RegionDef r, RegionState target, UUID triggerPlayer) {
        RegionState from = ledger.state(r.id());
        try {
            // 1. Before entering RESTORED, live-verify every required sfplace machine STILL exists and is valid!
            boolean machinesVerified = true;
            if (target == RegionState.RESTORED) {
                MachineAuditReport mRep = facilities.verifyRequiredMachines(r, ledger);
                if (mRep.outcome() == MachineAuditOutcome.DEFERRED_UNLOADED) {
                    verification.logTransitionDeferred(r.id(), "machine-unloaded-" + target, mRep.message());
                    return;
                }
                if (mRep.outcome() == MachineAuditOutcome.API_UNAVAILABLE) {
                    ledger.markFaultPaused(r.id(), "MACHINE_VERIFY_API_UNAVAILABLE:" + mRep.message());
                    plugin.getLogger().severe("[Regions] Transition " + r.id() + " -> RESTORED FAULT_PAUSED: " + mRep.message());
                    return;
                }
                if (mRep.outcome() == MachineAuditOutcome.MACHINES_MISSING) {
                    for (MachineFailure mf : mRep.failures()) {
                        if (!mf.coordKey().isBlank()) {
                            ledger.markMachineBroken(r.id(), mf.goalKey(), mf.coordKey());
                        }
                    }
                    ledger.cancelRequestedTransition(r.id());
                    verification.clearTransitionDeferred(r.id());
                    plugin.getLogger().warning("[Regions] Aborted " + r.id() + " -> RESTORED: " + mRep.message());
                    plugin.getServer().broadcastMessage("§e【区域复兴】" + r.title() + " 所需科技机器缺失或已拆除，暂无法恢复，请重新安装到位。");
                    return;
                }
                machinesVerified = mRep.verified();
            }

            // 2. Pre-check CRITICAL anchors BEFORE beginApply so unloaded chunks defer cleanly
            AuditReport pre = facilities.audit(r, from);
            boolean hasRelevantCritical = hasCriticalAnchorsFor(r, target);
            if (hasRelevantCritical) {
                if (pre.anyCriticalHardFailure()) {
                    var first = pre.anchors().stream().filter(a -> a.severity() == AnchorSeverity.CRITICAL && !a.ok()).findFirst().orElseThrow();
                    ledger.markFaultPaused(r.id(), "CRITICAL_CONFLICT:" + first.anchorId() + ":" + first.code());
                    plugin.getLogger().severe("[Regions] Transition " + r.id() + " -> " + target + " FAULT_PAUSED: " + first.anchorId() + " " + first.code() + " (" + first.detail() + ")");
                    plugin.getServer().broadcastMessage("§c【区域复兴】" + r.title() + " 关键设施存在冲突，已暂停恢复，请联系管理员核查。");
                    return;
                }
                if (pre.anyCriticalChunkUnloaded()) {
                    verification.logTransitionDeferred(r.id(), "unloaded-" + target,
                            "critical anchor chunk not loaded (no force-load)");
                    return;
                }
            }

            if (!ledger.beginApply(r.id(), target)) return;
            ApplyResult res = facilities.applyState(r, from, target, false);
            if (res.outcome() == ApplyOutcome.SUCCESS && res.criticalVerified()) {
                if (target == RegionState.RESTORED) {
                    machinesVerified = facilities.verifyRequiredMachines(r, ledger).verified();
                }
                if (!machinesVerified || !ledger.confirmApply(r.id(), target, true, machinesVerified, res.degradedDecoratives())) {
                    throw new IllegalStateException("confirmApply failed (machinesVerified=" + machinesVerified + ")");
                }
                verification.clearTransitionDeferred(r.id());
                verification.transition(r.id(), RegionVerificationState.VERIFIED, "transition-committed-" + target);
                if (!res.degradedDecoratives().isEmpty()) {
                    plugin.getLogger().warning("[Regions] " + r.id() + " -> " + target + " succeeded with degraded decorative anchors: " + res.degradedDecoratives());
                }
                onStateCommitted(r, from, target, triggerPlayer);
            } else if (res.outcome() == ApplyOutcome.DEFERRED_UNLOADED) {
                ledger.recover(r.id(), false, true, true);
                ledger.requestTransition(r.id(), target, eraSupplier.getAsInt(), chapterDone);
            } else {
                ledger.markFaultPaused(r.id(), res.outcome().name() + ":" + res.message());
                plugin.getLogger().severe("[Regions] CRITICAL facility failure for " + r.id() + " -> " + target + ": " + res.message());
                plugin.getServer().broadcastMessage("§c【区域复兴】" + r.title() + " 关键设施恢复受阻，已进入异常暂停，等待管理员核查。");
            }
        } catch (Exception ex) {
            isolateRegionFault(r.id(), "TRANSITION_EXCEPTION:" + ex.getClass().getSimpleName(), ex);
        }
    }

    private void applyDecorativeOnlyBestEffort(RegionDef r, RegionState from, RegionState target) {
        try {
            boolean hasAny = r.managedAnchors().stream()
                    .anyMatch(a -> a.severity() == AnchorSeverity.DECORATIVE && a.kind() != AnchorKind.MARKER_ONLY && a.states().containsKey(target));
            if (hasAny) {
                ApplyResult res = facilities.applyState(r, from, target, false);
                if (!res.degradedDecoratives().isEmpty()) {
                    plugin.getLogger().warning("[Regions] Decorative anchor degraded on " + r.id() + " (" + target + "): " + res.degradedDecoratives());
                }
            }
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "[Regions] Decorative anchor error on " + r.id() + " degraded cleanly", ex);
        }
    }

    private void onStateCommitted(RegionDef r, RegionState from, RegionState to, UUID triggerPlayer) {
        syncRegionVisuals(r, to);
        writePublicStatusSnapshot(true);
        RegionSnapshot snap = toSnapshot(r);
        plugin.getServer().getPluginManager().callEvent(new RegionStateChangeEvent(snap, from, to, triggerPlayer));
        switch (to) {
            case INVESTIGATING -> plugin.getServer().broadcastMessage("§6【区域发现】§e" + r.title() + " §f已探明，进入调查阶段！输入 §e/menu regions §f查看进度。");
            case REPAIRING -> plugin.getServer().broadcastMessage("§6【区域复兴】§b" + r.title() + " §f正式开放抢修阶段！输入 §e/menu regions §f参与建设。");
            case RESTORED -> {
                String social = r.honors().distinguishedReward().socialAnnouncement();
                plugin.getServer().broadcastMessage("§6【区域复兴】§a" + r.title() + " 已在黎明正式恢复运行！§f"
                        + (social.isBlank() ? "输入 /menu regions 查看贡献榜与功能。" : social));
            }
            default -> {}
        }
    }

    private boolean hasCriticalAnchorsFor(RegionDef r, RegionState target) {
        return r.managedAnchors().stream()
                .anyMatch(a -> a.severity() == AnchorSeverity.CRITICAL && a.kind() != AnchorKind.MARKER_ONLY && a.states().containsKey(target));
    }

    private static TransitionMode transitionModeFor(RegionDef r, RegionState target) {
        return switch (target) {
            case INVESTIGATING -> r.transitionPolicy().toInvestigating();
            case REPAIRING -> r.transitionPolicy().toRepairing();
            case RESTORED -> r.transitionPolicy().toRestored();
            default -> TransitionMode.SAFE_DAWN;
        };
    }

    private void isolateRegionFault(String regionId, String reason, Exception ex) {
        plugin.getLogger().log(Level.SEVERE, "[Regions] Isolating single-region fault on " + regionId + ": " + reason, ex);
        try {
            if (ledger != null && !ledger.storageFault() && plan.region(regionId).isPresent()) {
                ledger.markFaultPaused(regionId, reason);
            }
        } catch (IOException ioEx) {
            plugin.getLogger().log(Level.SEVERE, "[Regions] Could not persist fault_paused for " + regionId, ioEx);
        }
    }

    // ==================== Player Actions (Shared by /wq region & /menu regions) ====================

    private boolean acceptsItem(ItemStack it, RegionGoal g) {
        if (it == null || it.getType().isAir()) return false;
        return switch (g.kind()) {
            case "donate" -> !it.hasItemMeta() && (g.arg().equals("_PLANKS")
                    ? it.getType().name().endsWith("_PLANKS")
                    : it.getType().name().equals(g.arg()));
            case "sf" -> {
                try {
                    SlimefunItem sf = SlimefunItem.getByItem(it);
                    yield sf != null && sf.getId().equals(g.arg());
                } catch (RuntimeException | LinkageError ex) {
                    warnOnce("SlimefunItem", ex);
                    yield false;
                }
            }
            default -> false;
        };
    }

    boolean donateFromPlayer(Player p, String regionId, String goalKey, int requested) {
        if (!isBusinessAvailable() || !goalsVerified) {
            p.sendMessage("§e区域复兴业务当前暂不可用（设施保护保持生效，不影响主线任务）。");
            return true;
        }
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null || isHiddenFromPlayer(r, ledger)) {
            p.sendMessage("§7未找到该公开区域或尚未发现。");
            return true;
        }
        if (!eligiblePlayer(p, r)) { p.sendMessage("§e请在主世界生存模式下参与区域建设。"); return true; }
        if (!inDonationArea(p, r)) { p.sendMessage("§e请前往营地补给站或该区域范围内提交物资。"); return true; }
        RegionGoal g = r.findGoal(goalKey).orElse(null);
        if (g == null || !g.isDonation() || requested <= 0) { p.sendMessage("§e该目标不支持物资提交，未扣除物品。"); return true; }

        int curEra = eraSupplier.getAsInt();
        if (!ledger.goalOpen(regionId, goalKey, curEra, chapterDone)) {
            p.sendMessage("§e该区域目标暂未开放、已满额或区域暂停；未扣除物品。");
            return true;
        }

        ItemStack[] inv = p.getInventory().getStorageContents();
        int have = 0;
        for (ItemStack it : inv) if (acceptsItem(it, g)) have += it.getAmount();
        int offered = Math.min(have, requested);
        if (offered < 1) {
            p.sendMessage("§e背包中缺少对应真实物品，未扣除物品。");
            return true;
        }

        try {
            int oldCount = ledger.count(regionId, goalKey);
            var opt = ledger.reserveDonation(regionId, UUID.randomUUID().toString(),
                    p.getUniqueId().toString(), p.getName(), goalKey, offered, curEra, chapterDone);
            if (opt.isEmpty()) {
                p.sendMessage("§e目标已满额或正在核对事务，未扣除物品。");
                return true;
            }
            var d = opt.get();
            int remaining = d.amount();
            for (int i = 0; i < inv.length && remaining > 0; i++) {
                if (!acceptsItem(inv[i], g)) continue;
                ItemStack it = inv[i];
                int take = Math.min(remaining, it.getAmount());
                remaining -= take;
                if (take == it.getAmount()) inv[i] = null;
                else { ItemStack clone = it.clone(); clone.setAmount(it.getAmount() - take); inv[i] = clone; }
            }
            if (remaining != 0) {
                ledger.resolveDonation(regionId, d.txId(), false);
                throw new IllegalStateException("inventory changed before debit");
            }
            p.getInventory().setStorageContents(inv);
            p.saveData();
            if (!ledger.resolveDonation(regionId, d.txId(), true)) {
                throw new IllegalStateException("region donation commit missing");
            }
            p.sendMessage("§a【" + r.title() + "】" + g.title() + "：本人 +" + d.amount()
                    + "，全服 " + oldCount + " → " + ledger.count(regionId, goalKey) + "/" + g.target());
            evaluateStageCompletion(regionId);
            return true;
        } catch (Exception ex) {
            isolateRegionFault(regionId, "DONATE_TX_FAILURE:" + ex.getClass().getSimpleName(), ex);
            p.sendMessage("§c该区域物资事务异常，已仅暂停本区域等待管理员核对（不影响世界主线）。");
            return false;
        }
    }

    boolean reportFromPlayer(Player p, String regionId, String goalKey) {
        if (!isBusinessAvailable() || !goalsVerified) {
            p.sendMessage("§e区域复兴业务当前暂不可用。");
            return true;
        }
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null || !r.publicVisible()) {
            p.sendMessage("§7未找到该公开区域或尚未发现。");
            return true;
        }
        if (!eligiblePlayer(p, r)) { p.sendMessage("§e请在主世界生存模式下登记调查。"); return true; }

        if (ledger.state(regionId) == RegionState.UNDISCOVERED) {
            if (r.bounds().inDiscoverRadius(p.getWorld().getName(), p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ())) {
                if (tryDiscover(regionId, p.getUniqueId(), p.getName())) return true;
            }
            p.sendMessage("§7未找到该公开区域或尚未发现。");
            return true;
        }

        int curEra = eraSupplier.getAsInt();
        StageSpec spec = r.stageSpec(ledger.state(regionId));
        if (spec == null) { p.sendMessage("§e当前阶段无需现场登记。"); return true; }

        boolean any = false;
        for (RegionGoal g : spec.goals()) {
            if (!g.kind().equals("visit")) continue;
            if (goalKey != null && !goalKey.isBlank() && !g.key().equals(goalKey)) continue;
            if (!ledger.goalOpen(regionId, g.key(), curEra, chapterDone)) continue;
            int[] a = Arrays.stream(g.arg().split(",")).map(String::trim).mapToInt(Integer::parseInt).toArray();
            if (nearCoords(p, a[0], a[1], a[2], a[3])) {
                String ev = g.target() == 1
                        ? stableUuid("rvisit-" + regionId + "-" + g.key())
                        : stableUuid("rvisit-" + regionId + "-" + g.key() + "-" + p.getUniqueId());
                if (creditGoal(regionId, g.key(), p.getUniqueId(), p.getName(), ev, 1) > 0) {
                    p.sendMessage("§a【" + r.title() + "】现场调查已登记：" + g.title());
                    any = true;
                }
            }
        }
        if (!any) p.sendMessage("§e请抵达目标指定坐标后再登记现场回执。");
        return true;
    }

    boolean claimRewardFromPlayer(Player p, String regionId, String receiptKey) {
        if (!isBusinessAvailable()) { p.sendMessage("§e区域复兴业务当前暂不可用。"); return true; }
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null || isHiddenFromPlayer(r, ledger)) {
            p.sendMessage("§7未找到该公开区域或尚未发现。");
            return true;
        }
        if (!eligiblePlayer(p, r)) { p.sendMessage("§e请在主世界生存模式下领取奖励。"); return true; }
        if (!isRegionVerifiedReady(regionId)) {
            if (goalsVerified && pendingConsistencyRegions.contains(regionId)) {
                reconcileRegionConsistency(r);
            }
            if (!isRegionVerifiedReady(regionId)) {
                p.sendMessage("§e该区域设施与区块尚未完成核实，阶段与个人奖励暂时挂起（设施保护保持生效）。");
                return true;
            }
        }

        RewardBundle bundle = rewardBundleFor(r, receiptKey);
        if (bundle == null || !bundle.hasDeliverableItems()) { p.sendMessage("§e无效的奖励编号。"); return true; }
        String uid = p.getUniqueId().toString();
        if (!"AVAILABLE".equals(ledger.receipt(regionId, receiptKey, uid))) {
            p.sendMessage("§e该奖励不可领取、已领取或正在核对。");
            return true;
        }
        List<ItemStack> items = buildRewardItems(bundle);
        int free = freeSlots(p);
        if (free < items.size()) {
            p.sendMessage("§e请留出至少 " + items.size() + " 个空背包格再领取。");
            return true;
        }

        try {
            if (!ledger.beginClaim(regionId, receiptKey, uid)) return true;
            if (!p.getInventory().addItem(items.toArray(ItemStack[]::new)).isEmpty()) {
                throw new IllegalStateException("region reward delivery uncertain");
            }
            p.saveData();
            if (!ledger.resolveClaim(regionId, receiptKey, uid, true)) {
                throw new IllegalStateException("region claim commit missing");
            }
            p.sendMessage("§a【" + r.title() + "】已领取 " + receiptDisplayName(receiptKey) + "。");
            return true;
        } catch (Exception ex) {
            isolateRegionFault(regionId, "CLAIM_TX_FAILURE:" + ex.getClass().getSimpleName(), ex);
            p.sendMessage("§c该区域领奖事务异常，收据已锁定等待管理员核对，不会重复发放。");
            return false;
        }
    }

    boolean claimDailySupplyFromPlayer(Player p, String regionId) {
        if (!isBusinessAvailable()) { p.sendMessage("§e区域复兴业务当前暂不可用。"); return true; }
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null || isHiddenFromPlayer(r, ledger)) {
            p.sendMessage("§7未找到该公开区域或尚未发现。");
            return true;
        }
        if (!eligiblePlayer(p, r)) { p.sendMessage("§e请在主世界生存模式下领取站点补给。"); return true; }
        if (ledger.state(regionId) != RegionState.RESTORED || !r.restoredFeatures().dailySupply().enabled()) {
            p.sendMessage("§e该区域尚未恢复或未启用每日公共补给。");
            return true;
        }
        if (!r.bounds().inActiveRadius(p.getWorld().getName(), p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ())) {
            p.sendMessage("§e请前往已恢复的 " + r.title() + " 站点现场领取今日补给。");
            return true;
        }
        if (!isRegionVerifiedReady(regionId)) {
            if (goalsVerified && pendingConsistencyRegions.contains(regionId)) {
                reconcileRegionConsistency(r);
            }
            if (!isRegionVerifiedReady(regionId)) {
                p.sendMessage("§e该区域设施与区块尚未完成核实，每日站点补给暂时挂起（设施保护保持生效）。");
                return true;
            }
        }

        String day = LocalDate.now(Expansion.ZONE).toString();
        String uid = p.getUniqueId().toString();
        if (!"NONE".equals(ledger.dailySupplyStatus(regionId, day, uid))) {
            p.sendMessage("§e你今天（北京时间 " + day + "）已领取过该站点补给，请明天再来。");
            return true;
        }
        List<ItemStack> items = new ArrayList<>();
        for (DeterministicItemReward ir : r.restoredFeatures().dailySupply().items()) {
            Material m = Material.matchMaterial(ir.material());
            if (m != null) items.add(new ItemStack(m, ir.amount()));
        }
        if (freeSlots(p) < items.size()) {
            p.sendMessage("§e请留出至少 " + items.size() + " 个空背包格。");
            return true;
        }
        try {
            if (!ledger.beginDailySupply(regionId, day, uid)) {
                p.sendMessage("§e今日补给暂不可领取。");
                return true;
            }
            if (!p.getInventory().addItem(items.toArray(ItemStack[]::new)).isEmpty()) {
                throw new IllegalStateException("daily supply delivery uncertain");
            }
            p.saveData();
            if (!ledger.resolveDailySupply(regionId, day, uid, true)) {
                throw new IllegalStateException("daily supply commit missing");
            }
            p.sendMessage("§a【" + r.title() + "】已领取今日站点公共补给（每日限 1 次）。");
            return true;
        } catch (Exception ex) {
            isolateRegionFault(regionId, "DAILY_SUPPLY_TX_FAILURE:" + ex.getClass().getSimpleName(), ex);
            p.sendMessage("§c站点补给事务异常，已锁定等待管理员核对，不会重复发放。");
            return false;
        }
    }

    boolean replayStoryFromPlayer(Player p, String regionId) {
        if (!isBusinessAvailable()) { p.sendMessage("§e区域复兴业务当前暂不可用。"); return true; }
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null || isHiddenFromPlayer(r, ledger)) {
            p.sendMessage("§7未找到该公开区域或尚未发现。");
            return true;
        }
        if (!r.storyReplay().enabled()) { p.sendMessage("§e该区域未配置故事档案复玩。"); return true; }
        if (ledger.state(regionId) == RegionState.UNDISCOVERED) { p.sendMessage("§e区域尚未发现，无法查阅故事档案。"); return true; }

        try {
            ledger.recordStoryReplay(regionId, p.getUniqueId().toString(), p.getName());
        } catch (IOException ex) {
            plugin.getLogger().log(Level.WARNING, "[Regions] Story replay record failed for " + regionId, ex);
        }
        p.sendMessage("§6══ 区域档案 · " + r.storyReplay().title() + " ══");
        for (String line : r.storyReplay().summaryLines()) {
            p.sendMessage("§f" + line);
        }
        if (!r.storyReplay().linkedPersonalQuests().isEmpty()) {
            p.sendMessage(Component.text("§7关联个人剧情任务（独立个人存档，不重复发放区域共享贡献奖励）：")
                    .append(Component.text(" [查看 /quests list]").clickEvent(ClickEvent.runCommand("/quests list"))));
        } else {
            p.sendMessage("§7（个人故事复玩仅用于回顾剧情，不会重复发放区域共享贡献奖励。）");
        }
        return true;
    }

    void showHonors(CommandSender sender, String regionId) {
        if (!isBusinessAvailable()) { sender.sendMessage("§e区域复兴业务当前暂不可用。"); return; }
        RegionDef r = plan.region(regionId).orElse(null);
        if (r == null) {
            sender.sendMessage("§7未找到该公开区域或尚未发现。");
            return;
        }
        if (!(sender instanceof ConsoleCommandSender) && isHiddenFromPlayer(r, ledger)) {
            sender.sendMessage("§7未找到该公开区域或尚未发现。");
            return;
        }
        RegionState st = ledger.state(regionId);
        sender.sendMessage("§6【区域贡献榜 · " + r.title() + "】§f状态：" + st.displayName());
        var ranks = ledger.rankings(regionId);
        if (ranks.isEmpty()) {
            sender.sendMessage("§7暂无贡献记录。");
            return;
        }
        int shown = 0;
        for (var rk : ranks) {
            if (shown++ >= 15) break;
            sender.sendMessage(String.format(Locale.ROOT, "§7%d. §f%s §e%.1f 分 §7(%d项) %s",
                    shown, plugin.friendlyStoredPlayer(rk.playerUuid(),rk.playerName()), rk.totalScore(), rk.contributedGoals(),
                    rk.distinguished() ? "§6★杰出贡献者" : ""));
        }
    }

    private static RewardBundle rewardBundleFor(RegionDef r, String receiptKey) {
        return switch (receiptKey) {
            case RegionLedger.RECEIPT_INVESTIGATING -> r.investigating().milestoneReward();
            case RegionLedger.RECEIPT_REPAIRING -> r.repairing().milestoneReward();
            case RegionLedger.RECEIPT_DISTINGUISHED -> r.honors().distinguishedReward();
            default -> null;
        };
    }

    List<net.kyori.adventure.text.Component> handbookReward(String regionId,String key){
        for(RegionDef r:plan.regions)if(r.id().equals(regionId)){
            var bundle=rewardBundleFor(r,key);if(bundle==null)return List.of();
            var result=new ArrayList<net.kyori.adventure.text.Component>();
            for(var i:bundle.deterministicItems())result.add(NativeSeasonRewardService.itemsComponent(Map.of(i.material(),i.amount())));
            for(var banner:bundle.displayBanners())result.add(net.kyori.adventure.text.Component.text(banner.name()));
            return List.copyOf(result);
        }return List.of();
    }
    static String receiptDisplayName(String receiptKey) {
        return switch (receiptKey) {
            case RegionLedger.RECEIPT_INVESTIGATING -> "调查阶段功勋奖励";
            case RegionLedger.RECEIPT_REPAIRING -> "抢修阶段功勋奖励";
            case RegionLedger.RECEIPT_DISTINGUISHED -> "区域杰出贡献奖励";
            default -> receiptKey;
        };
    }

    private static List<ItemStack> buildRewardItems(RewardBundle bundle) {
        List<ItemStack> out = new ArrayList<>();
        for (DeterministicItemReward ir : bundle.deterministicItems()) {
            Material m = Material.matchMaterial(ir.material());
            if (m == null) throw new IllegalStateException("unknown reward material " + ir.material());
            out.add(new ItemStack(m, ir.amount()));
        }
        for (DisplayBannerReward br : bundle.displayBanners()) {
            Material m = Material.matchMaterial(br.material());
            if (m == null) throw new IllegalStateException("unknown banner material " + br.material());
            ItemStack banner = new ItemStack(m, 1);
            if (banner.getItemMeta() instanceof BannerMeta meta) {
                meta.displayName(Component.text(br.name()));
                if (!br.lore().isEmpty()) {
                    meta.lore(br.lore().stream().map(Component::text).toList());
                }
                List<Pattern> patterns = new ArrayList<>();
                for (BannerPatternSpec ps : br.patterns()) {
                    PatternType pt = resolvePatternType(ps.patternType());
                    if (pt != null) patterns.add(new Pattern(DyeColor.valueOf(ps.dyeColor()), pt));
                }
                meta.setPatterns(patterns);
                banner.setItemMeta(meta);
            }
            out.add(banner);
        }
        return out;
    }

    private static PatternType resolvePatternType(String name) {
        if (name == null || name.isBlank()) return null;
        try {
            Object val = PatternType.class.getField(name.trim().toUpperCase(Locale.ROOT)).get(null);
            if (val instanceof PatternType pt) return pt;
        } catch (ReflectiveOperationException ignored) {}
        try {
            var reg = io.papermc.paper.registry.RegistryAccess.registryAccess()
                    .getRegistry(io.papermc.paper.registry.RegistryKey.BANNER_PATTERN);
            return reg.get(NamespacedKey.minecraft(name.trim().toLowerCase(Locale.ROOT)));
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    private static String patternTypeToName(PatternType pt) {
        if (pt == null) return "";
        for (var f : PatternType.class.getFields()) {
            if (f.getType() == PatternType.class) {
                try {
                    if (pt.equals(f.get(null))) return f.getName();
                } catch (IllegalAccessException ignored) {}
            }
        }
        try {
            var reg = io.papermc.paper.registry.RegistryAccess.registryAccess()
                    .getRegistry(io.papermc.paper.registry.RegistryKey.BANNER_PATTERN);
            NamespacedKey nk = reg.getKey(pt);
            if (nk != null) return nk.getKey().toUpperCase(Locale.ROOT);
        } catch (RuntimeException | LinkageError ignored) {}
        return pt.toString().toUpperCase(Locale.ROOT);
    }

    private static int freeSlots(Player p) {
        int free = 0;
        for (ItemStack it : p.getInventory().getStorageContents()) {
            if (it == null || it.getType().isAir()) free++;
        }
        return free;
    }

    // ==================== /menu Read-Only Projection ====================

    HandbookSnapshot.RegionMenuSummary buildMenuSummary(Player p) {
        if (!isBusinessAvailable()) return HandbookSnapshot.RegionMenuSummary.disabled();
        String uid = p.getUniqueId().toString();
        int curEra = eraSupplier.getAsInt();
        String today = LocalDate.now(Expansion.ZONE).toString();
        List<HandbookSnapshot.RegionCard> cards = new ArrayList<>();
        int totalClaimable = 0;
        int hiddenIdx = 0;

        for (RegionDef r : plan.regions) {
            if (!r.publicVisible()) continue;
            RegionState st = ledger.state(r.id());
            RegionOperationalState op = ledger.operationalState(r.id());
            RegionVerificationState vs = verification.state(r.id());
            boolean unverifiedPending = !isRegionVerifiedReady(r.id());
            boolean hidden = st == RegionState.UNDISCOVERED && r.hideUntilDiscovered();

            List<String> availReceipts = (unverifiedPending || ledger.globalPaused() || op.isBlocked()) ? List.of() : ledger.availableReceipts(r.id(), uid);
            totalClaimable += availReceipts.size();

            if (hidden) {
                hiddenIdx++;
                cards.add(new HandbookSnapshot.RegionCard(
                        "undiscovered_" + hiddenIdx, "未知失联区域", st.name(), st.displayName(),
                        op.isBlocked() || ledger.globalPaused() || unverifiedPending, true,
                        "", "尚未探明，等待幸存者深入探索发现。",
                        0.0, false, false, false, false, false,
                        List.of(), List.of(), List.of(), unverifiedPending, vs.displayName()
                ));
                continue;
            }

            List<HandbookSnapshot.RegionGoalCard> goalCards = new ArrayList<>();
            StageSpec activeStage = r.stageSpec(st);
            boolean waitingEra = false;
            if (activeStage != null) {
                if (st == RegionState.INVESTIGATING && ledger.stageComplete(r.id(), RegionState.INVESTIGATING)
                        && curEra < r.repairing().prerequisites().minEra()) {
                    waitingEra = true;
                }
                for (RegionGoal g : activeStage.goals()) {
                    int cnt = ledger.count(r.id(), g.key());
                    int ready = ledger.readyCount(r.id(), g.key());
                    int my = ledger.contribution(r.id(), g.key(), uid);
                    boolean done = ledger.isGoalComplete(r.id(), g.key());
                    boolean open = ledger.goalOpen(r.id(), g.key(), curEra, chapterDone);
                    goalCards.add(new HandbookSnapshot.RegionGoalCard(
                            g.key(), g.title(), g.kind(), cnt, ready, g.target(), my, done, open, g.isDonation()));
                }
            }

            List<String> topNames = ledger.rankings(r.id()).stream()
                    .limit(3)
                    .map(rk -> plugin.friendlyStoredPlayer(rk.playerUuid(),rk.playerName()) + " (" + String.format(Locale.ROOT, "%.0f", rk.totalScore()) + "分"
                            + (rk.distinguished() ? "★" : "") + ")")
                    .toList();

            boolean dailySupplyAvail = st == RegionState.RESTORED
                    && r.restoredFeatures().dailySupply().enabled()
                    && !ledger.isBlocked(r.id())
                    && !unverifiedPending
                    && "NONE".equals(ledger.dailySupplyStatus(r.id(), today, uid));
            boolean replayAvail = st != RegionState.UNDISCOVERED && r.storyReplay().enabled();
            String coordsText = st == RegionState.UNDISCOVERED ? ""
                    : r.bounds().center().x() + ", " + r.bounds().center().y() + ", " + r.bounds().center().z();

            cards.add(new HandbookSnapshot.RegionCard(
                    r.id(), r.title(), st.name(), st.displayName(),
                    op.isBlocked() || ledger.globalPaused() || unverifiedPending, false,
                    coordsText, r.summaryFor(st),
                    ledger.totalScore(r.id(), uid),
                    ledger.isDistinguished(r.id(), uid),
                    waitingEra,
                    r.restoredFeatures().dailySupply().enabled() && st == RegionState.RESTORED,
                    dailySupplyAvail,
                    replayAvail,
                    availReceipts,
                    goalCards,
                    topNames,
                    unverifiedPending,
                    vs.displayName()
            ));
        }

        return new HandbookSnapshot.RegionMenuSummary(true, totalClaimable, List.copyOf(cards));
    }

    // ==================== Event Listeners (Protection + Consistency + Gameplay) ====================

    private boolean chunkRelevantToRegionVerification(RegionDef r, String worldName, int cx, int cz) {
        if (r == null || !r.bounds().world().equals(worldName)) return false;
        boolean critAnchor = r.managedAnchors().stream()
                .anyMatch(a -> a.severity() == AnchorSeverity.CRITICAL && a.kind() != AnchorKind.MARKER_ONLY
                        && a.pos().chunkX() == cx && a.pos().chunkZ() == cz);
        if (critAnchor) return true;
        if (ledger != null && !ledger.storageFault() && ledger.state(r.id()) == RegionState.RESTORED) {
            for (RegionGoal g : r.allGoals()) {
                if (!"sfplace".equals(g.kind())) continue;
                for (String ck : ledger.activeMachineCoords(r.id(), g.key())) {
                    BlockPos pos = RegionFacilityEngine.parseCoordKey(ck);
                    if (pos != null && pos.chunkX() == cx && pos.chunkZ() == cz) return true;
                }
            }
        }
        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent e) {
        if (!isBusinessAvailable() || pendingConsistencyRegions.isEmpty()) return;
        String w = e.getWorld().getName();
        int cx = e.getChunk().getX();
        int cz = e.getChunk().getZ();
        for (String rid : List.copyOf(pendingConsistencyRegions)) {
            RegionDef r = plan.region(rid).orElse(null);
            if (chunkRelevantToRegionVerification(r, w, cx, cz)) {
                reconcileRegionConsistency(r);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent e) {
        if (!isBusinessAvailable()) return;
        String w = e.getWorld().getName();
        int cx = e.getChunk().getX();
        int cz = e.getChunk().getZ();
        for (RegionDef r : plan.regions) {
            if (!chunkRelevantToRegionVerification(r, w, cx, cz)) continue;
            pendingConsistencyRegions.add(r.id());
            boolean changed = verification.transition(r.id(), RegionVerificationState.WAITING_UNLOADED,
                    "required chunk (" + cx + "," + cz + ") unloaded");
            if (changed && plugin.isEnabled()) {
                syncRegionVisuals(r, ledger.state(r.id()));
                writePublicStatusSnapshot(false);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntityDeath(EntityDeathEvent e) {
        if (!isBusinessAvailable() || !goalsVerified || xa == null || DefenseEvent.owned(e.getEntity())) return;
        LivingEntity mob = e.getEntity();
        Player killer = mob.getKiller();
        if (killer == null || killer.getGameMode() != GameMode.SURVIVAL) return;
        boolean managed = mob instanceof Zombie z && xa.getUtils().isManagedZombie(z);
        boolean frost = mob.getType().name().equals("FROSTBITE")
                || (managed && xa.getUtils().getZombieType((Zombie) mob) == ZombieType.FROST);
        if (!managed && !frost) return;

        int curEra = eraSupplier.getAsInt();
        Location loc = mob.getLocation();
        String w = loc.getWorld().getName();
        String zType = managed ? xa.getUtils().getZombieType((Zombie) mob).name() : "FROSTBITE";

        for (RegionDef r : plan.regions) {
            if (!r.bounds().world().equals(w) || ledger.isBlocked(r.id())) continue;
            StageSpec spec = r.stageSpec(ledger.state(r.id()));
            if (spec == null) continue;
            for (RegionGoal g : spec.goals()) {
                if (!g.kind().equals("kill") || !ledger.goalOpen(r.id(), g.key(), curEra, chapterDone)) continue;
                if (g.inRegion() && !r.bounds().inActiveRadius(w, loc.getX(), loc.getY(), loc.getZ())) continue;
                boolean match = switch (g.arg()) {
                    case "managed" -> managed || frost;
                    case "frost" -> frost;
                    default -> zType.equalsIgnoreCase(g.arg());
                };
                if (match) {
                    enqueue(r.id(), killer, g.key(), "rkill-" + g.key() + "-" + mob.getUniqueId(), 1);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSlimefunPlaceGuard(SlimefunBlockPlaceEvent e) {
        if (isProtectedAnchor(e.getBlockPlaced().getLocation())) {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§e该位置为区域公共复兴设施锚点，禁止覆盖。");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSlimefunPlaceGoal(SlimefunBlockPlaceEvent e) {
        if (!isBusinessAvailable() || !goalsVerified) return;
        Player p = e.getPlayer();
        if (p == null || p.getGameMode() != GameMode.SURVIVAL) return;
        String sfId = e.getSlimefunItem().getId();
        Block block = e.getBlockPlaced();
        Location loc = block.getLocation();
        String w = loc.getWorld().getName();
        int bx = loc.getBlockX(), by = loc.getBlockY(), bz = loc.getBlockZ();
        int curEra = eraSupplier.getAsInt();

        for (RegionDef r : plan.regions) {
            if (!r.bounds().world().equals(w) || ledger.isBlocked(r.id())) continue;
            StageSpec spec = r.stageSpec(ledger.state(r.id()));
            if (spec == null) continue;
            for (RegionGoal g : spec.goals()) {
                if (!g.kind().equals("sfplace") || !ledger.goalOpen(r.id(), g.key(), curEra, chapterDone)) continue;
                if (!g.allowedMachineIds().contains(sfId)) continue;

                if (g.hasInstallSlots()) {
                    if (!g.matchesInstallSlot(bx, by, bz)) {
                        if (r.bounds().inActiveRadius(w, loc.getX(), loc.getY(), loc.getZ())) {
                            p.sendMessage("§e【" + r.title() + "】请将 " + g.title() + " 安装到指定安装槽位坐标。");
                        }
                        continue;
                    }
                } else if (g.inRegion() && !r.bounds().inActiveRadius(w, loc.getX(), loc.getY(), loc.getZ())) {
                    continue;
                }

                String rid = r.id(), gKey = g.key();
                String coordKey = bx + "_" + by + "_" + bz;
                List<String> allowedIds = g.allowedMachineIds();
                // 1-tick real Slimefun storage verification prevents cancelled/fake/disabled placements from counting
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (!isBusinessAvailable() || !p.isOnline()) return;
                    MachineVerifyResult vr = techAccess.verifyMachineAt(w, bx, by, bz, allowedIds);
                    if (vr.status() == MachineVerifyStatus.VALID && sfId.equals(vr.actualId())) {
                        try {
                            var res = ledger.recordMachinePlacementDetailed(
                                    rid, gKey, p.getUniqueId().toString(), p.getName(),
                                    coordKey, sfId, eraSupplier.getAsInt(), chapterDone);
                            if (res.activated()) {
                                if (res.historicalCredited() > 0) {
                                    p.sendMessage("§a【" + r.title() + "】已验证安装科技设施：" + g.title()
                                            + "（就绪 " + res.readyCount() + "/" + res.target() + "）");
                                } else {
                                    p.sendMessage("§a【" + r.title() + "】已重新安装到位：" + g.title()
                                            + "（就绪 " + res.readyCount() + "/" + res.target() + "，无额外重复贡献分）");
                                }
                                evaluateStageCompletion(rid);
                            }
                        } catch (IOException ex) {
                            isolateRegionFault(rid, "SFPLACE_IO:" + ex.getMessage(), ex);
                        }
                    }
                });
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSlimefunBreakGuard(SlimefunBlockBreakEvent e) {
        Location loc = e.getBlockBroken().getLocation();
        if (isProtectedAnchor(loc) || isRestoredInstallSlot(loc)) {
            e.setCancelled(true);
            if (e.getPlayer() != null) e.getPlayer().sendMessage("§e该位置为区域公共复兴设施，受营地统一保护。");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSlimefunBreakTrack(SlimefunBlockBreakEvent e) {
        if (!isBusinessAvailable()) return;
        Location loc = e.getBlockBroken().getLocation();
        String w = loc.getWorld().getName();
        String coordKey = loc.getBlockX() + "_" + loc.getBlockY() + "_" + loc.getBlockZ();
        for (RegionDef r : plan.regions) {
            if (!r.bounds().world().equals(w)) continue;
            try {
                if (ledger.markMachineBroken(r.id(), coordKey)) {
                    if (e.getPlayer() != null) {
                        e.getPlayer().sendMessage("§e【" + r.title() + "】指定科技机器已被拆除，该设施当前就绪状态已回落（历史贡献保留）。");
                    }
                }
            } catch (IOException ex) {
                isolateRegionFault(r.id(), "SFBREAK_IO:" + ex.getMessage(), ex);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnchorBreak(BlockBreakEvent e) {
        Location loc = e.getBlock().getLocation();
        if (isProtectedAnchor(loc) || isRestoredInstallSlot(loc)) {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§e该方块为区域公共复兴设施，由营地统一保护。");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnchorPlace(BlockPlaceEvent e) {
        if (isProtectedAnchor(e.getBlockPlaced().getLocation())) {
            e.setCancelled(true);
            e.getPlayer().sendMessage("§e该位置为区域公共复兴设施锚点，请勿遮挡。");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnchorSignChange(SignChangeEvent e) {
        if (isProtectedAnchor(e.getBlock().getLocation())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnchorEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(b -> isProtectedAnchor(b.getLocation())
                || isInstallSlotBlock(plan, b.getWorld().getName(), b.getX(), b.getY(), b.getZ()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnchorBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> isProtectedAnchor(b.getLocation())
                || isInstallSlotBlock(plan, b.getWorld().getName(), b.getX(), b.getY(), b.getZ()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnchorPistonExtend(BlockPistonExtendEvent e) {
        if (e.getBlocks().stream().anyMatch(b -> isProtectedAnchor(b.getLocation())
                || isInstallSlotBlock(plan, b.getWorld().getName(), b.getX(), b.getY(), b.getZ()))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAnchorPistonRetract(BlockPistonRetractEvent e) {
        if (e.getBlocks().stream().anyMatch(b -> isProtectedAnchor(b.getLocation())
                || isInstallSlotBlock(plan, b.getWorld().getName(), b.getX(), b.getY(), b.getZ()))) {
            e.setCancelled(true);
        }
    }

    void onPlayerQuit(UUID playerId) {
        boatTracker.clearPlayer(playerId);
    }

    // ==================== Commands (/wq regions & /wq region ...) ====================

    boolean handleCommand(CommandSender s, String[] a, Runnable openRegionsMenu, Consumer<String> openRegionDetailMenu) {
        boolean isConsole = s instanceof ConsoleCommandSender;
        if (a[0].equalsIgnoreCase("regions")) {
            if (s instanceof Player && isBusinessAvailable()) {
                openRegionsMenu.run();
            } else if (isConsole) {
                for (String line : formatConsoleStatusLines(plan, ledger, startupLedgerError, null)) s.sendMessage(line);
            } else {
                for (String line : formatPlayerStatusLines(plan, ledger, null)) s.sendMessage(line);
            }
            return true;
        }
        // /wq region ...
        if (!plan.enabled) {
            s.sendMessage("§e区域复兴框架当前为默认停用状态（regions.yml enabled: false）。");
            return true;
        }
        if (a.length < 2) {
            if (s instanceof Player && isBusinessAvailable()) openRegionsMenu.run();
            else if (isConsole) {
                for (String line : formatConsoleStatusLines(plan, ledger, startupLedgerError, null)) s.sendMessage(line);
            } else {
                for (String line : formatPlayerStatusLines(plan, ledger, null)) s.sendMessage(line);
            }
            return true;
        }

        String sub = a[1].toLowerCase(Locale.ROOT);
        if (Set.of("audit", "status", "pause", "resume", "reapply", "recover",
                "resolve-tx", "resolve-claim", "resolve-supply", "rollback", "prune-supply").contains(sub)) {
            if (!isConsole) {
                if (sub.equals("status")) {
                    // Player-safe status query: ZERO hidden regions, ZERO internal fault/tx/schema details!
                    for (String line : formatPlayerStatusLines(plan, ledger, a.length >= 3 ? a[2] : null)) {
                        s.sendMessage(line);
                    }
                    return true;
                }
                s.sendMessage("§c仅控制台可执行区域管理命令。");
                return true;
            }
            handleConsoleAdmin(s, sub, a);
            return true;
        }

        if (!isBusinessAvailable()) {
            s.sendMessage("§e区域复兴业务当前暂不可用（设施保护保持生效，不影响主线任务）。");
            return true;
        }

        if (sub.equals("honors") && a.length >= 3) {
            showHonors(s, a[2]);
            return true;
        }
        if (!(s instanceof Player p)) {
            for (String line : formatConsoleStatusLines(plan, ledger, startupLedgerError, a[1])) s.sendMessage(line);
            return true;
        }
        switch (sub) {
            case "donate" -> {
                if (a.length != 5) throw new IllegalArgumentException("/wq region donate <区域ID> <目标ID> <数量>");
                donateFromPlayer(p, a[2], a[3], Integer.parseInt(a[4]));
            }
            case "report" -> {
                if (a.length < 3) throw new IllegalArgumentException("/wq region report <区域ID> [目标ID]");
                reportFromPlayer(p, a[2], a.length >= 4 ? a[3] : "");
            }
            case "claim" -> {
                if (a.length != 4) throw new IllegalArgumentException("/wq region claim <区域ID> <奖励编号>");
                claimRewardFromPlayer(p, a[2], a[3]);
            }
            case "supply" -> {
                if (a.length != 3) throw new IllegalArgumentException("/wq region supply <区域ID>");
                claimDailySupplyFromPlayer(p, a[2]);
            }
            case "replay" -> {
                if (a.length != 3) throw new IllegalArgumentException("/wq region replay <区域ID>");
                replayStoryFromPlayer(p, a[2]);
            }
            default -> {
                RegionDef found = plan.region(sub).orElse(null);
                if (found != null && !isHiddenFromPlayer(found, ledger)) {
                    openRegionDetailMenu.accept(sub);
                } else {
                    s.sendMessage("§7未找到该公开区域或尚未发现。");
                }
            }
        }
        return true;
    }

    private void handleConsoleAdmin(CommandSender s, String sub, String[] a) {
        try {
            if (sub.equals("status")) {
                for (String line : formatConsoleStatusLines(plan, ledger, startupLedgerError, a.length >= 3 ? a[2] : null)) {
                    s.sendMessage(line);
                }
                return;
            }
            if (sub.equals("audit")) {
                List<RegionDef> targets = a.length >= 3
                        ? List.of(plan.region(a[2]).orElseThrow(() -> new IllegalArgumentException("未知区域: " + a[2])))
                        : plan.regions;
                for (RegionDef r : targets) {
                    RegionState cur = isBusinessAvailable() ? ledger.state(r.id()) : RegionState.UNDISCOVERED;
                    AuditReport rep = facilities.audit(r, cur);
                    ConsistencyReport con = isBusinessAvailable()
                            ? facilities.checkConsistency(r, cur, ledger.transition(r.id()), ledger.transitionTarget(r.id()), ledger)
                            : null;
                    MachineAuditReport mach = isBusinessAvailable() ? facilities.verifyRequiredMachines(r, ledger) : null;
                    boolean overallClean = rep.fullyClean()
                            && con != null && con.ok()
                            && (cur != RegionState.RESTORED || (mach != null && mach.verified()));
                    s.sendMessage("[RegionAudit] " + rep.summaryLine()
                            + " anchorClean=" + rep.fullyClean()
                            + " consistent=" + (con != null && con.ok())
                            + " clean=" + overallClean);
                    for (var ch : rep.chunks()) {
                        if (!ch.ok()) s.sendMessage("  CHUNK " + ch.chunk().key() + " -> " + ch.code() + ": " + ch.detail());
                    }
                    for (var an : rep.anchors()) {
                        s.sendMessage("  ANCHOR " + an.anchorId() + " [" + an.severity() + "] " + an.pos().key() + " -> " + an.code() + " (" + an.detail() + ")");
                    }
                    if (con != null) {
                        s.sendMessage("  CONSISTENCY -> " + con.status() + " (" + con.detail() + ")");
                    }
                    if (mach != null) {
                        s.sendMessage("  MACHINES -> " + mach.outcome() + " (" + mach.message() + ")");
                    }
                }
                return;
            }
            if (!isBusinessAvailable()) {
                throw new IllegalStateException("区域账本不可用（protectionActive=" + isProtectionActive()
                        + ", err=" + startupLedgerError + "）；请先修复账本再执行业务运维命令");
            }
            switch (sub) {
                case "pause" -> {
                    if (a.length != 3) throw new IllegalArgumentException("region pause <id|all>");
                    if (a[2].equalsIgnoreCase("all")) { ledger.pauseGlobal(true); s.sendMessage("已全局暂停区域系统。"); }
                    else s.sendMessage("paused=" + ledger.pauseRegion(a[2]));
                    for (RegionDef rr : plan.regions) syncRegionVisuals(rr, ledger.state(rr.id()));
                    writePublicStatusSnapshot(true);
                }
                case "resume" -> {
                    if (a.length != 3) throw new IllegalArgumentException("region resume <id|all>");
                    if (a[2].equalsIgnoreCase("all")) { ledger.pauseGlobal(false); s.sendMessage("已解除区域全局暂停。"); }
                    else if (!ledger.resumeRegion(a[2])) s.sendMessage("无法直接恢复（可能为 FAULT_PAUSED，请先 audit 与 recover/reapply）。");
                    else s.sendMessage("已恢复区域 " + a[2] + "。");
                    for (RegionDef rr : plan.regions) syncRegionVisuals(rr, ledger.state(rr.id()));
                    writePublicStatusSnapshot(true);
                }
                case "reapply" -> {
                    if (a.length != 3) throw new IllegalArgumentException("region reapply <id>");
                    requireMaintenanceWindow();
                    RegionDef r = plan.region(a[2]).orElseThrow(() -> new IllegalArgumentException("未知区域"));
                    RegionState cur = ledger.state(r.id());
                    ApplyResult res = facilities.applyState(r, cur, cur, true);
                    s.sendMessage("reapply " + r.id() + " state=" + cur + " outcome=" + res.outcome() + " msg=" + res.message());
                    if (res.outcome() == ApplyOutcome.SUCCESS && res.criticalVerified()) {
                        if (ledger.operationalState(r.id()) == RegionOperationalState.FAULT_PAUSED
                                && "NONE".equals(ledger.transition(r.id()))) {
                            boolean machinesOk = cur != RegionState.RESTORED || facilities.verifyRequiredMachines(r, ledger).verified();
                            if (machinesOk && facilities.verifyCriticalState(r, cur)) {
                                ledger.clearReconciledFault(r.id(), true);
                                s.sendMessage("reapply reconciled FAULT_PAUSED -> ACTIVE for " + r.id());
                            }
                        }
                        reconcileRegionConsistency(r);
                        syncRegionVisuals(r, cur);
                        writePublicStatusSnapshot(true);
                    }
                }
                case "recover" -> {
                    if (a.length != 4 || !Set.of("old", "new").contains(a[3])) throw new IllegalArgumentException("region recover <id> old|new");
                    requireMaintenanceWindow();
                    RegionDef r = plan.region(a[2]).orElseThrow(() -> new IllegalArgumentException("未知区域"));
                    boolean keepNew = a[3].equals("new");
                    boolean verified;
                    boolean machinesVerified = true;
                    if (keepNew) {
                        RegionState target = ledger.transitionTarget(r.id()).orElseThrow(() -> new IllegalArgumentException("无待恢复目标状态（如为账本领先世界请使用 reapply 或 rollback）"));
                        verified = facilities.verifyCriticalState(r, target);
                        if (!verified) throw new IllegalArgumentException("世界关键锚点与目标状态 " + target + " 不一致，拒绝确认 new");
                        if (target == RegionState.RESTORED) {
                            var mRep = facilities.verifyRequiredMachines(r, ledger);
                            machinesVerified = mRep.verified();
                            if (!machinesVerified) throw new IllegalArgumentException("必需科技机器核验未通过：" + mRep.message());
                        }
                    } else {
                        ApplyResult rb = facilities.rollbackForRecoverOld(r, ledger);
                        verified = rb.outcome() == ApplyOutcome.SUCCESS && rb.criticalVerified();
                        if (!verified) throw new IllegalArgumentException("锚点回滚未通过全部预检与回读校验：" + rb.message());
                        s.sendMessage("recover-old check: " + rb.message());
                    }
                    boolean ok = ledger.recover(r.id(), keepNew, verified, machinesVerified);
                    if (ok) {
                        verification.clearTransitionDeferred(r.id());
                        reconcileRegionConsistency(r);
                        syncRegionVisuals(r, ledger.state(r.id()));
                        writePublicStatusSnapshot(true);
                    }
                    s.sendMessage("recover " + r.id() + " keepNew=" + keepNew + " ok=" + ok + " state=" + ledger.state(r.id()));
                }
                case "resolve-tx" -> {
                    if (a.length != 5 || !Set.of("debited", "not-debited").contains(a[4]))
                        throw new IllegalArgumentException("region resolve-tx <id> <txId> debited|not-debited");
                    s.sendMessage("resolved=" + ledger.resolveDonation(a[2], a[3], a[4].equals("debited")));
                }
                case "resolve-claim" -> {
                    if (a.length != 6 || !Set.of("delivered", "not-delivered").contains(a[5]))
                        throw new IllegalArgumentException("region resolve-claim <id> <receiptKey> <uuid> delivered|not-delivered");
                    s.sendMessage("resolved=" + ledger.resolveClaim(a[2], a[3], a[4], a[5].equals("delivered")));
                }
                case "resolve-supply" -> {
                    if (a.length != 6 || !Set.of("delivered", "not-delivered").contains(a[5]))
                        throw new IllegalArgumentException("region resolve-supply <id> <YYYY-MM-DD> <uuid> delivered|not-delivered");
                    s.sendMessage("resolved=" + ledger.resolveDailySupply(a[2], a[3], a[4], a[5].equals("delivered")));
                }
                case "prune-supply" -> {
                    int days = a.length >= 3 ? Integer.parseInt(a[2]) : plan.dailySupplyRetentionDays;
                    int pruned = ledger.pruneSettledDailySupply(LocalDate.now(Expansion.ZONE), days);
                    s.sendMessage("pruned settled daily supply records: " + pruned + " (retentionDays=" + days + ")");
                }
                case "rollback" -> {
                    if (a.length != 4) throw new IllegalArgumentException("region rollback <id> <UNDISCOVERED|INVESTIGATING|REPAIRING>");
                    requireMaintenanceWindow();
                    RegionDef r = plan.region(a[2]).orElseThrow(() -> new IllegalArgumentException("未知区域"));
                    RegionState target = RegionState.valueOf(a[3].toUpperCase(Locale.ROOT));
                    ApplyResult rb = facilities.rollbackToState(r, ledger, target);
                    if (rb.outcome() != ApplyOutcome.SUCCESS || !rb.criticalVerified()) {
                        throw new IllegalArgumentException("回滚未通过账本预检/锚点全量校验/回读校验：" + rb.message());
                    }
                    boolean ok = ledger.rollbackState(r.id(), target, true);
                    if (ok) {
                        verification.clearTransitionDeferred(r.id());
                        reconcileRegionConsistency(r);
                        syncRegionVisuals(r, target);
                        writePublicStatusSnapshot(true);
                    }
                    s.sendMessage("rollback " + r.id() + " -> " + target + " ok=" + ok + " detail=" + rb.message());
                }
            }
        } catch (Exception ex) {
            s.sendMessage("§c区域管理命令失败：" + ex.getMessage());
        }
    }

    private void requireMaintenanceWindow() {
        if (!plugin.getServer().getOnlinePlayers().isEmpty() || !noBloodMoonSupplier.getAsBoolean()) {
            throw new IllegalArgumentException("必须在空服且非血月维护窗口执行该命令");
        }
    }

    /**
     * Player-safe status query formatter:
     * - NEVER exposes private (`public: false`) regions.
     * - NEVER exposes real ID, title, or coordinates of `UNDISCOVERED && hideUntilDiscovered` regions.
     * - NEVER exposes internal schema, storageFault, fault_reason, pendingTx, or APPLYING details.
     */
    static List<String> formatPlayerStatusLines(RegionPlan plan, RegionLedger ledger, String regionId) {
        if (plan == null || !plan.enabled) {
            return List.of("§e区域复兴框架当前暂未启用。");
        }
        if (ledger == null || ledger.storageFault()) {
            return List.of("§e区域复兴业务当前暂不可用（设施保护保持生效，不影响主线任务）。");
        }
        if (regionId != null && !regionId.isBlank()) {
            RegionDef r = plan.region(regionId).orElse(null);
            if (r == null || isHiddenFromPlayer(r, ledger)) {
                return List.of("§7未找到该公开区域或尚未发现。");
            }
            RegionState st = ledger.state(r.id());
            boolean paused = ledger.operationalState(r.id()).isBlocked() || ledger.globalPaused();
            return List.of("§6【区域复兴】§f" + r.title() + " · 状态：" + st.displayName() + (paused ? " §7（维护暂停中）" : ""));
        }

        List<String> out = new ArrayList<>();
        out.add("§6【区域复兴】§f输入 /menu regions 查看公开区域进度。");
        int shown = 0;
        for (RegionDef r : plan.regions) {
            if (!r.publicVisible()) continue;
            shown++;
            RegionState st = ledger.state(r.id());
            boolean paused = ledger.operationalState(r.id()).isBlocked() || ledger.globalPaused();
            if (st == RegionState.UNDISCOVERED && r.hideUntilDiscovered()) {
                out.add("§7- 未知失联区域 · 状态：未发现");
            } else {
                out.add("§f- " + r.title() + " · 状态：" + st.displayName() + (paused ? " §7（维护暂停中）" : ""));
            }
        }
        if (shown == 0) {
            out.add("§7当前暂无已公开区域。");
        }
        return List.copyOf(out);
    }

    /** Console-only detailed operator status formatter. */
    static List<String> formatConsoleStatusLines(RegionPlan plan, RegionLedger ledger, String startupErr, String regionId) {
        if (plan == null || !plan.enabled) {
            return List.of("§7[Regions] enabled=false (world untouched)");
        }
        List<String> out = new ArrayList<>();
        if (ledger == null) {
            out.add("§c[Regions] protectionActive=true businessAvailable=false startupLedgerError=" + startupErr
                    + " regions=" + plan.regions.size());
            return List.copyOf(out);
        }
        out.add("§6[Regions] §fschema=" + RegionLedger.SCHEMA_VERSION
                + " protectionActive=true businessAvailable=" + (!ledger.storageFault())
                + " globalPaused=" + ledger.globalPaused()
                + " storageFault=" + ledger.storageFault()
                + " count=" + plan.regions.size());
        List<RegionDef> list = (regionId == null || regionId.isBlank())
                ? plan.regions
                : plan.region(regionId).map(List::of).orElse(List.of());
        for (RegionDef r : list) {
            StringBuilder sb = new StringBuilder();
            sb.append(" - ").append(r.id()).append(" (").append(r.title()).append(") public=").append(r.publicVisible())
              .append(" state=").append(ledger.state(r.id()))
              .append(" op=").append(ledger.operationalState(r.id()))
              .append(" tr=").append(ledger.transition(r.id()));
            ledger.transitionTarget(r.id()).ifPresent(t -> sb.append("->").append(t));
            String fr = ledger.faultReason(r.id());
            if (!fr.isBlank()) sb.append(" fault=").append(fr);
            ledger.pendingDonation(r.id()).ifPresent(d -> sb.append(" pendingTx=").append(d.txId()));
            out.add(sb.toString());
        }
        return List.copyOf(out);
    }

    static List<String> playerVisibleRegionIds(RegionPlan plan, RegionLedger ledger) {
        if (plan == null || !plan.enabled || ledger == null || ledger.storageFault()) return List.of();
        List<String> out = new ArrayList<>();
        for (RegionDef r : plan.regions) {
            if (!isHiddenFromPlayer(r, ledger)) out.add(r.id());
        }
        return List.copyOf(out);
    }

    List<String> tabComplete(CommandSender s, String[] a) {
        boolean isConsole = s instanceof ConsoleCommandSender;
        if (!isConsole && !isBusinessAvailable()) return List.of();
        if (a.length == 2) {
            List<String> opts = new ArrayList<>(List.of("status", "donate", "report", "claim", "supply", "honors", "replay"));
            if (isConsole) {
                if (plan != null) for (RegionDef r : plan.regions) opts.add(r.id());
                opts.addAll(List.of("audit", "pause", "resume", "reapply", "recover",
                        "resolve-tx", "resolve-claim", "resolve-supply", "prune-supply", "rollback"));
            } else {
                opts.addAll(playerVisibleRegionIds(plan, ledger));
            }
            return opts.stream().filter(x -> x.startsWith(a[1])).toList();
        }
        if (a.length == 3) {
            List<String> ids = isConsole
                    ? (plan == null ? List.of() : plan.regions.stream().map(RegionDef::id).toList())
                    : playerVisibleRegionIds(plan, ledger);
            return ids.stream().filter(x -> x.startsWith(a[2])).toList();
        }
        return List.of();
    }

    // ==================== Soft Visual Hooks (NPC & BlueMap, Decorative = Graceful Degrade) ====================

    private void syncAllOptionalVisuals() {
        if (!isBusinessAvailable()) return;
        for (RegionDef r : plan.regions) syncRegionVisuals(r, ledger.state(r.id()));
    }

    private void syncRegionVisuals(RegionDef r, RegionState st) {
        boolean verifiedReady = isRegionVerifiedReady(r.id())
                && ledger != null && !ledger.storageFault()
                && ledger.operationalState(r.id()) == RegionOperationalState.ACTIVE
                && "NONE".equals(ledger.transition(r.id()))
                && !ledger.globalPaused();
        if (isPluginEnabled("FancyNpcs")) {
            try { FancyNpcBridge.syncDisplay(r, st, verifiedReady); }
            catch (RuntimeException | LinkageError ex) { warnOnce("FancyNpcsSync", ex); }
        }
        if (blueMapBridge != null) {
            try { blueMapBridge.syncRegion(r, st, verifiedReady); }
            catch (RuntimeException | LinkageError ex) { warnOnce("BlueMapSync", ex); }
        }
    }

    private static String stableUuid(String base) {
        return UUID.nameUUIDFromBytes(base.getBytes(StandardCharsets.UTF_8)).toString();
    }

    @Override
    public void close() throws IOException {
        try {
            if (blueMapBridge != null) {
                try { blueMapBridge.unregister(); } catch (RuntimeException | LinkageError ignored) {}
                blueMapBridge = null;
            }
            try { flush(); } finally { if (ledger != null) ledger.close(); }
        } finally {
            if (plan != null) writePublicStatusSnapshot(true, true);
        }
    }

    // ==================== Real Runtime Adapters for RegionFacilityEngine ====================

    private final class BukkitWorldAccess implements WorldAccess {
        @Override
        public boolean isChunkLoaded(String worldName, int chunkX, int chunkZ) {
            World w = plugin.getServer().getWorld(worldName);
            return w != null && w.isChunkLoaded(chunkX, chunkZ);
        }

        @Override
        public BlockSnapshot readBlock(String worldName, int x, int y, int z) {
            World w = plugin.getServer().getWorld(worldName);
            if (w == null || !w.isChunkLoaded(x >> 4, z >> 4)) return null;
            Block b = w.getBlockAt(x, y, z);
            String mat = b.getType().name();
            String bd = b.getBlockData().getAsString();
            BlockState bs = b.getState();

            if (bs instanceof Container || RegionPlan.isUnsupportedTileMaterial(mat)) {
                return BlockSnapshot.unsupportedTile(mat, bd);
            }
            if (bs instanceof Banner banner) {
                if (!banner.getPersistentDataContainer().isEmpty() || banner.customName() != null) {
                    return BlockSnapshot.unsupportedTile(mat, bd);
                }
                List<BannerPatternSpec> patterns = new ArrayList<>();
                for (Pattern pat : banner.getPatterns()) {
                    String ptName = patternTypeToName(pat.getPattern());
                    String colName = pat.getColor() == null ? "WHITE" : pat.getColor().name();
                    patterns.add(new BannerPatternSpec(ptName, colName));
                }
                return BlockSnapshot.banner(mat, bd, patterns);
            }
            if (bs instanceof Sign sign) {
                if (!sign.getPersistentDataContainer().isEmpty()) {
                    return BlockSnapshot.unsupportedTile(mat, bd);
                }
                var front = sign.getSide(Side.FRONT);
                var back = sign.getSide(Side.BACK);
                List<String> fLines = extractPlainLinesOrNull(front.lines());
                List<String> bLines = extractPlainLinesOrNull(back.lines());
                if (fLines == null || bLines == null) {
                    // Richly formatted / interactive component sign cannot be losslessly restored -> refuse auto-modify!
                    return BlockSnapshot.unsupportedTile(mat, bd);
                }
                SignStateSnapshot ss = new SignStateSnapshot(
                        fLines,
                        front.getColor() == null ? "" : front.getColor().name(),
                        front.isGlowingText(),
                        bLines,
                        back.getColor() == null ? "" : back.getColor().name(),
                        back.isGlowingText(),
                        sign.isWaxed()
                );
                return BlockSnapshot.sign(mat, bd, ss);
            }
            if (bs instanceof TileState) {
                // Any other TileState (Campfire, Beacon, Skull, Jukebox, Lectern, DecoratedPot, etc.) is unsupported!
                return BlockSnapshot.unsupportedTile(mat, bd);
            }
            return BlockSnapshot.simple(mat, bd);
        }

        private static List<String> extractPlainLinesOrNull(List<Component> lines) {
            List<String> out = new ArrayList<>(4);
            for (int i = 0; i < 4; i++) {
                if (lines == null || i >= lines.size() || lines.get(i) == null) {
                    out.add("");
                    continue;
                }
                Component c = lines.get(i);
                if (!c.children().isEmpty() || !c.style().isEmpty()) {
                    return null;
                }
                out.add(PLAIN.serialize(c));
            }
            return out;
        }

        @Override
        public boolean writeAnchor(String worldName, int x, int y, int z, AnchorKind kind, AnchorStateSpec target) {
            World w = plugin.getServer().getWorld(worldName);
            if (w == null || !w.isChunkLoaded(x >> 4, z >> 4)) return false;
            Block b = w.getBlockAt(x, y, z);
            Material mat = Material.matchMaterial(target.material());
            if (mat == null || RegionPlan.isUnsupportedTileMaterial(mat.name())) return false;

            if (!target.blockDataProperties().isEmpty()) {
                try {
                    BlockData data = plugin.getServer().createBlockData(target.toBlockDataString());
                    b.setBlockData(data, false);
                } catch (IllegalArgumentException ex) {
                    b.setType(mat, false);
                    BlockData bd = b.getBlockData();
                    if (bd instanceof Lightable l && target.blockDataProperties().containsKey("lit")) {
                        l.setLit(Boolean.parseBoolean(target.blockDataProperties().get("lit")));
                        b.setBlockData(bd, false);
                    } else {
                        return false;
                    }
                }
            } else {
                b.setType(mat, false);
            }

            if (kind == AnchorKind.BANNER && !mat.isAir()) {
                if (!(b.getState() instanceof Banner banner)) return false;
                List<Pattern> patterns = new ArrayList<>();
                for (BannerPatternSpec ps : target.bannerPatterns()) {
                    PatternType pt = resolvePatternType(ps.patternType());
                    if (pt == null) return false;
                    patterns.add(new Pattern(DyeColor.valueOf(ps.dyeColor()), pt));
                }
                banner.setPatterns(patterns);
                return banner.update(true, false);
            }
            if (kind == AnchorKind.SIGN && !mat.isAir()) {
                if (!(b.getState() instanceof Sign sign)) return false;
                var front = sign.getSide(Side.FRONT);
                var back = sign.getSide(Side.BACK);
                for (int i = 0; i < 4; i++) {
                    String line = i < target.signLines().size() ? target.signLines().get(i) : "";
                    front.line(i, Component.text(line));
                    back.line(i, Component.empty());
                }
                front.setGlowingText(false);
                back.setGlowingText(false);
                sign.setWaxed(true);
                return sign.update(true, false);
            }
            return true;
        }

        @Override
        public boolean restoreBlockSnapshot(String worldName, int x, int y, int z, BlockSnapshot baseline) {
            if (baseline == null || baseline.isUnsupportedTile()) return false;
            World w = plugin.getServer().getWorld(worldName);
            if (w == null || !w.isChunkLoaded(x >> 4, z >> 4)) return false;
            Block b = w.getBlockAt(x, y, z);

            if (baseline.blockDataString() != null && !baseline.blockDataString().isBlank()) {
                try {
                    b.setBlockData(plugin.getServer().createBlockData(baseline.blockDataString()), false);
                } catch (IllegalArgumentException ex) {
                    return false;
                }
            } else {
                Material mat = Material.matchMaterial(baseline.material());
                if (mat == null) return false;
                b.setType(mat, false);
            }

            if (baseline.tileKind() == TileKind.BANNER) {
                if (!(b.getState() instanceof Banner banner)) return false;
                List<Pattern> patterns = new ArrayList<>();
                for (BannerPatternSpec ps : baseline.bannerPatterns()) {
                    PatternType pt = resolvePatternType(ps.patternType());
                    if (pt == null) return false;
                    patterns.add(new Pattern(DyeColor.valueOf(ps.dyeColor()), pt));
                }
                banner.setPatterns(patterns);
                return banner.update(true, false);
            }
            if (baseline.tileKind() == TileKind.SIGN && baseline.signState() != null) {
                if (!(b.getState() instanceof Sign sign)) return false;
                SignStateSnapshot ss = baseline.signState();
                var front = sign.getSide(Side.FRONT);
                var back = sign.getSide(Side.BACK);
                for (int i = 0; i < 4; i++) {
                    front.line(i, Component.text(ss.frontLines().get(i)));
                    back.line(i, Component.text(ss.backLines().get(i)));
                }
                if (!ss.frontColor().isBlank()) front.setColor(DyeColor.valueOf(ss.frontColor()));
                if (!ss.backColor().isBlank()) back.setColor(DyeColor.valueOf(ss.backColor()));
                front.setGlowingText(ss.frontGlowing());
                back.setGlowingText(ss.backGlowing());
                sign.setWaxed(ss.waxed());
                return sign.update(true, false);
            }
            return true;
        }
    }

    private final class LandClaimAccessImpl implements ClaimAccess {
        @Override
        public ClaimStatus checkLocation(String worldName, int x, int z) {
            return checkChunk(worldName, x >> 4, z >> 4);
        }

        @Override
        public ClaimStatus checkChunk(String worldName, int chunkX, int chunkZ) {
            if (!isPluginEnabled("LandClaimPlugin")) return ClaimStatus.API_UNAVAILABLE;
            try {
                LandClaimAPI api = LandClaimAPI.getInstance();
                if (api == null) return ClaimStatus.API_UNAVAILABLE;
                var claim = api.getClaimAt(worldName, chunkX, chunkZ);
                if (claim == null || claim.isAdminClaim()) return ClaimStatus.ALLOWED;
                return ClaimStatus.PLAYER_CLAIMED;
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("LandClaimCheck", ex);
                return ClaimStatus.API_UNAVAILABLE;
            }
        }
    }

    private final class SlimefunTechAccessImpl implements TechBlockAccess {
        @Override
        public TechStatus checkBlock(String worldName, int x, int y, int z) {
            if (!isPluginEnabled("Slimefun")) return TechStatus.API_UNAVAILABLE;
            try {
                World w = plugin.getServer().getWorld(worldName);
                if (w == null) return TechStatus.API_UNAVAILABLE;
                Location loc = new Location(w, x, y, z);
                boolean occupied = StorageCacheUtils.hasBlock(loc)
                        || StorageCacheUtils.hasUniversalBlock(loc)
                        || BlockStorage.hasBlockInfo(loc);
                return occupied ? TechStatus.OCCUPIED_TECH_MACHINE : TechStatus.CLEAR;
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("SlimefunStorageCheck", ex);
                return TechStatus.API_UNAVAILABLE;
            }
        }

        @Override
        public MachineVerifyResult verifyMachineAt(String worldName, int x, int y, int z, Collection<String> allowedIds) {
            if (!isPluginEnabled("Slimefun")) {
                return new MachineVerifyResult(MachineVerifyStatus.API_UNAVAILABLE, "", "Slimefun plugin not enabled");
            }
            try {
                World w = plugin.getServer().getWorld(worldName);
                if (w == null) return new MachineVerifyResult(MachineVerifyStatus.API_UNAVAILABLE, "", "world missing");
                if (!w.isChunkLoaded(x >> 4, z >> 4)) {
                    return new MachineVerifyResult(MachineVerifyStatus.CHUNK_UNLOADED, "", "chunk unloaded");
                }
                Block block = w.getBlockAt(x, y, z);
                if (block.getType().isAir()) {
                    return new MachineVerifyResult(MachineVerifyStatus.MISSING_OR_WRONG_ID, "", "block is AIR");
                }
                if (StorageCacheUtils.isBlockPendingRemove(block)) {
                    return new MachineVerifyResult(MachineVerifyStatus.MISSING_OR_WRONG_ID, "", "block pending removal");
                }
                Location loc = block.getLocation();
                SlimefunItem sf = StorageCacheUtils.getSlimefunItem(loc);
                if (sf == null) {
                    sf = BlockStorage.check(block);
                }
                if (sf == null) {
                    String id = BlockStorage.checkID(block);
                    if (id != null && !id.isBlank()) sf = SlimefunItem.getById(id);
                }
                if (sf == null) {
                    return new MachineVerifyResult(MachineVerifyStatus.MISSING_OR_WRONG_ID, "", "no Slimefun block at coord");
                }
                if (sf.isDisabled()) {
                    return new MachineVerifyResult(MachineVerifyStatus.DISABLED_ITEM, sf.getId(), "Slimefun item disabled");
                }
                if (!allowedIds.contains(sf.getId())) {
                    return new MachineVerifyResult(MachineVerifyStatus.MISSING_OR_WRONG_ID, sf.getId(),
                            "unexpected machine id=" + sf.getId());
                }
                return new MachineVerifyResult(MachineVerifyStatus.VALID, sf.getId(), "verified");
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("SlimefunMachineVerify", ex);
                return new MachineVerifyResult(MachineVerifyStatus.API_UNAVAILABLE, "", ex.getClass().getSimpleName());
            }
        }
    }

    /** Isolated soft listener — checks isProtectionActive() so ledger faults NEVER disable claim protection! */
    private final class LandClaimGuardListener implements Listener {
        @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
        public void onClaimCreate(ClaimCreateEvent e) {
            if (!isProtectionActive()) return;
            if (e.getProfile() != null && e.getProfile().isAdminClaim()) return;
            if (isProtectedCoreChunk(e.getWorld(), e.getChunkX(), e.getChunkZ())) {
                e.setCancelled(true);
                Player creator = e.getCreatorId() == null ? null : plugin.getServer().getPlayer(e.getCreatorId());
                if (creator != null) {
                    creator.sendMessage("§e该区块为公共区域复兴核心设施区，不可被个人领地圈占。");
                }
            }
        }
    }

    private final class FancyNpcBridge implements Listener {
        @EventHandler(priority = EventPriority.MONITOR)
        public void onNpcsLoaded(NpcsLoadedEvent e) {
            syncAllOptionalVisuals();
        }

        @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
        public void onNpcInteract(NpcInteractEvent e) {
            if (!isBusinessAvailable() || e.getNpc() == null || e.getNpc().getData() == null) return;
            String npcName = e.getNpc().getData().getName();
            if (npcName == null) return;
            for (RegionDef r : plan.regions) {
                for (NpcBinding nb : r.npcs()) {
                    if (!nb.npcName().equals(npcName)) continue;
                    e.setCancelled(true);
                    Player p = e.getPlayer();
                    if (p == null) return;
                    RegionState st = ledger.state(r.id());
                    if (st == RegionState.UNDISCOVERED && eligiblePlayer(p, r)) {
                        tryDiscover(r.id(), p.getUniqueId(), p.getName());
                        st = ledger.state(r.id());
                    }
                    // The cancellation above suppresses FancyNpcs' stock actions, not our main quest.
                    // Give the active, exact main NPC goal first choice before opening the region UI.
                    if (nativeNpcHandoff.test(e)) return;
                    List<String> lines = nb.dialogues().getOrDefault(st, List.of());
                    for (String line : lines) {
                        p.sendMessage(MINI.deserialize(line));
                    }
                    if (nb.openMenuOnClick() && !isHiddenFromPlayer(r, ledger)) {
                        String rid = r.id();
                        plugin.getServer().getScheduler().runTask(plugin, () -> plugin.openRegionMenuFromBridge(p, rid));
                    }
                    return;
                }
            }
        }

        static void syncDisplay(RegionDef r, RegionState st, boolean verifiedReady) {
            var fn = FancyNpcsPlugin.get();
            if (fn == null || fn.getNpcManager() == null) return;
            for (NpcBinding nb : r.npcs()) {
                Npc npc = fn.getNpcManager().getNpc(nb.npcName());
                if (npc == null || npc.getData() == null) continue;
                String dn = nb.displayNames().get(st);
                if (dn != null && !dn.isBlank()) {
                    npc.getData().setDisplayName(verifiedReady ? dn : (dn + "（核实中）"));
                }
                npc.getData().setGlowing(verifiedReady && st == RegionState.RESTORED && nb.glowingOnRestored());
                npc.updateForAll();
            }
        }
    }

    private final class BlueMapBridge {
        private BlueMapAPI activeApi;
        private final Consumer<BlueMapAPI> enableHook = api -> {
            activeApi = api;
            if (isBusinessAvailable()) {
                for (RegionDef r : plan.regions) syncRegionVisuals(r, ledger.state(r.id()));
            }
        };
        private final Consumer<BlueMapAPI> disableHook = api -> {
            if (activeApi == api) activeApi = null;
        };

        void register() {
            BlueMapAPI.onEnable(enableHook);
            BlueMapAPI.onDisable(disableHook);
            BlueMapAPI.getInstance().ifPresent(enableHook);
        }

        void unregister() {
            BlueMapAPI.unregisterListener(enableHook);
            BlueMapAPI.unregisterListener(disableHook);
            activeApi = null;
        }

        void syncRegion(RegionDef r, RegionState st, boolean verifiedReady) {
            BlueMapAPI api = activeApi;
            if (api == null || !r.publicVisible() || !r.restoredFeatures().blueMapMarker().enabled()) return;
            World bukkitWorld = plugin.getServer().getWorld(r.bounds().world());
            if (bukkitWorld == null) return;
            var bmWorldOpt = api.getWorld(bukkitWorld);
            if (bmWorldOpt.isEmpty()) return;

            BlueMapMarkerSpec msSpec = r.restoredFeatures().blueMapMarker();
            for (BlueMapMap map : bmWorldOpt.get().getMaps()) {
                MarkerSet set = map.getMarkerSets().computeIfAbsent(msSpec.setId(),
                        k -> MarkerSet.builder().label(msSpec.setLabel()).toggleable(true).defaultHidden(false).build());
                if (st == RegionState.UNDISCOVERED) {
                    set.remove(r.id());
                    continue;
                }
                String label = verifiedReady
                        ? (r.title() + " · " + st.displayName())
                        : (r.title() + " · 核实中（恢复功能暂挂起）");
                String detail = verifiedReady
                        ? r.summaryFor(st)
                        : "区域区块或设施一致性正在核实，恢复功能与补给暂挂起，设施保护保持生效。";
                POIMarker marker = POIMarker.builder()
                        .label(label)
                        .position(r.bounds().center().x() + 0.5, r.bounds().center().y() + 1.0, r.bounds().center().z() + 0.5)
                        .detail(detail)
                        .build();
                set.put(r.id(), marker);
            }
        }
    }
}
