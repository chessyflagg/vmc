package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import de.oliver.fancynpcs.api.FancyNpcsPlugin;
import de.oliver.fancynpcs.api.Npc;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSpawnBudget;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.api.RegionVerificationState;
import io.wasteland.progression.Era2C8RouteBridge.RouteSample;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.era2.Era2C8Catalog;
import io.wasteland.progression.era2.Era2C8Engine;
import io.wasteland.progression.era2.Era2C8Engine.C8Result;
import io.wasteland.progression.era2.Era2C8Engine.DefenseOutcome;
import io.wasteland.progression.era2.Era2C8Evidence.GeneratorSlotReader;
import io.wasteland.progression.era2.Era2C8Evidence.GeneratorSlotReading;
import io.wasteland.progression.era2.Era2C8Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C8Models;
import io.wasteland.progression.era2.Era2C8Models.C8Goal;
import io.wasteland.progression.era2.Era2C8Models.CompiledC8;
import io.wasteland.progression.era2.Era2C8Models.Era2C8Content;
import io.wasteland.progression.era2.Era2C8Models.GoalOperation;
import io.wasteland.progression.era2.Era2C8OpenGate;
import io.wasteland.progression.era2.Era2C8OpenGate.Decision;
import io.wasteland.progression.era2.Era2C8OpenGate.OpenProof;
import io.wasteland.progression.era2.Era2C8SiteFixture;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonDefensePolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonDefenseReceiptPort;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionOutcomeCode;
import io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionResult;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonPluginGate;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.Optional;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.ayosynk.landClaimPlugin.models.ClaimProfile;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Isolated Root-runtime support for Era II C8 ("第一条补给航线").
 *
 * <p>Owns only C8 composition. It never opens C8 automatically, never opens C9, never writes P1
 * RegionLedger state, never creates a second SeasonLedger/RegionManager/SpawnBalance, never
 * re-donates P1 materials or stacks daily supply rewards. Root must first close C4's own defense
 * runtime and provide the exact shared regions/spawn/difficulty/transition objects through
 * {@link SeasonC8SharedRuntime}.
 *
 * <p>The class contains no generic "grant" command. P1 state/facility checks and route/voyage
 * samples go through the frozen {@link Era2C8Engine}; the real native region is read through the
 * exact shared {@link RegionQueryService}, the single generator slot is probed read-only through
 * Slimefun StorageCacheUtils on an already loaded chunk, and boat/voyage sampling reuses the single
 * {@link Era2C8RouteBridge}/{@link BoatRouteTracker} implementation via the engine. The only
 * defense listener is the existing {@link SeasonDefenseRuntime}/{@link DefenseEvent}, created for
 * C8 only while the C8 stage-3 goal is open and after C4 defense has been closed.
 */
final class SeasonC8RuntimeSupport implements AutoCloseable {
    static final String LOG_PREFIX = "[P3-Era2-C8]";
    static final String CONFIG_SOURCE_JSON = "qa-era2-c8-source-json";
    static final String CONFIG_FULL_SEASON_JSON = "qa-era2-c8-full-season-json";
    // P3-109 explicit production keys (never reuse qa-* switches as production gates).
    static final String CONFIG_PRODUCTION_SOURCE_JSON = "season-production-c8-source-json";
    static final String CONFIG_PRODUCTION_FULL_SEASON_JSON = "season-production-c8-full-season-json";
    /** Low-frequency C8 boat sampling, only while route/voyage goals are open; never per tick. */
    static final long BOAT_SAMPLE_PERIOD_TICKS = 10L;
    private static final String UUID_REGEX =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    private final JavaPlugin plugin;
    private final NativeEra1C1Service service;
    private final SeasonLedger ledger;
    private final String world;
    private final SeasonC8SharedRuntime shared;
    private final boolean qaAuthorized;
    private final boolean authorized;
    private final boolean productionMode;
    private final SeasonActorPolicy actorPolicy;
    private final TerritoryPolicy territory;
    private final GeneratorSlotReader generatorReader;
    private final String configuredTerminalNpcId;
    private final Set<UUID> trackedBoatPlayers = new HashSet<>();
    private final Map<UUID, String> lastBoatProgress = new HashMap<>();

    private FrozenChapterRules pendingC8Rules;
    private UUID pendingTerminalNpcUuid;
    private volatile Era2C8Engine engine;
    private volatile boolean eventAccepting;
    private volatile boolean routeGoalOpen;
    private volatile boolean voyageGoalOpen;
    private volatile boolean defenseGoalOpen;
    private volatile boolean closed;
    private volatile boolean runtimeFault;
    private BukkitTask boatSampleTask;
    private SeasonDefenseRuntime defense;
    private Era1C4Engine.DefenseReceiptAuthority defenseAuthority;
    private boolean defenseAttempted;
    private String defenseBlockedReason = "";

    SeasonC8RuntimeSupport(
            JavaPlugin plugin,
            NativeEra1C1Service service,
            SeasonLedger ledger,
            String world,
            SeasonC8SharedRuntime shared,
            boolean qaC8Authorized) {
        this(plugin, service, ledger, world, shared, qaC8Authorized, SeasonActorPolicy.qaOnly(), false);
    }

    /** P3-109 production-capable constructor: explicit actor policy + exact shared production services. */
    SeasonC8RuntimeSupport(
            JavaPlugin plugin,
            NativeEra1C1Service service,
            SeasonLedger ledger,
            String world,
            SeasonC8SharedRuntime shared,
            boolean authorizedFlag,
            SeasonActorPolicy actorPolicy,
            boolean productionMode) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.service = Objects.requireNonNull(service, "service");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.world = world == null ? "" : world.trim();
        this.shared = shared;
        this.productionMode = productionMode;
        this.qaAuthorized = authorizedFlag && !productionMode;
        this.authorized = productionMode || authorizedFlag;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        if (!authorized) throw new IllegalStateException("C8 isolated QA / production authorization missing");
        if (!Era2C8Models.REQUIRED_WORLD.equals(this.world)) {
            throw new IllegalStateException("C8 runtime requires world=" + Era2C8Models.REQUIRED_WORLD);
        }
        if (this.shared == null || this.shared.regionQuery() == null || this.shared.spawnBudget() == null
                || this.shared.difficultyProfiles() == null || this.shared.eraTransitionAdapter() == null) {
            throw new IllegalStateException("C8 requires the Root-owned shared C4 regions/spawn/difficulty/transition view");
        }
        if (!this.shared.c4DefenseClosedForC8()) {
            throw new IllegalStateException("C4 defense runtime/listener must be explicitly closed before C8 support");
        }
        try {
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != this.shared.spawnBudget() || registeredRegions != this.shared.regionQuery()) {
                throw new IllegalStateException("shared C8 spawn/region objects are not the registered singleton services");
            }
        } catch (RuntimeException | LinkageError ex) {
            throw new IllegalStateException("C8 shared service identity check failed", ex);
        }
        String terminalKey = productionMode
                ? NativeEra1C1Service.CONFIG_PRODUCTION_C4_TERMINAL_NPC_ID
                : NativeEra1C1Service.CONFIG_QA_C4_TERMINAL_NPC_ID;
        String npcRaw = plugin.getConfig().getString(terminalKey, "");
        this.configuredTerminalNpcId = npcRaw == null ? "" : npcRaw.trim();
        if (this.configuredTerminalNpcId.isEmpty()) {
            throw new IllegalStateException("missing " + terminalKey
                    + " (C8 terminal must be the exact registered C4 signal terminal)");
        }
        if (!ledger.isChapterCompleted(7) || !ledger.hasFrozenContentBinding(7)) {
            throw new IllegalStateException("C8 requires genuine completed C7 with frozen content binding");
        }
        this.territory = new C8LandClaimTerritoryPolicy();
        this.generatorReader = this::readGeneratorSlot;

        FrozenChapterRules frozen = ledger.frozenRules(Era2C8Models.CHAPTER_ID).orElse(null);
        if (frozen != null) {
            // Cold start of an already frozen C8: decode ONLY from the existing ledger binding.
            try {
                Era2C8Engine existing = new Era2C8Engine(ledger, territory, actorPolicy);
                Era2C8Content content = existing.frozenC8();
                requireExpectedContentMode(content.mode());
                if (!configuredTerminalNpcId.equals(content.terminalNpcId())) {
                    throw new IllegalStateException("configured C4 terminal id differs from frozen C8 terminal id");
                }
                this.engine = existing;
                if (ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)) {
                    if (!nativeEraTwoHealthy()) {
                        throw new IllegalStateException("C8 cold native Era II difficulty/shared runtime unavailable");
                    }
                    UUID live = resolveLiveRegisteredTerminalUuid();
                    if (live == null) {
                        plugin.getLogger().info(LOG_PREFIX + " C8 waiting for delayed native terminal registration; all mutations stay closed");
                    } else if (!live.equals(content.terminalNpcUuid())) {
                        throw new IllegalStateException("live registered FancyNpcs terminal canonical UUID differs from frozen C8");
                    }
                    activateRuntime();
                    if (runtimeFault || engine == null) {
                        deactivateRuntime();
                        throw new IllegalStateException("C8 cold runtime activation failed; no mutation is active");
                    }
                } else {
                    // Already completed (possibly in a later era): read-only view only, no listeners/tasks.
                    syncRuntimeFlags();
                }
            } catch (RuntimeException ex) {
                throw new IllegalStateException("existing frozen C8 content refused: " + ex.getMessage(), ex);
            }
        } else {
            // Not opened yet: compile reviewable pending rules with explicit live terminal identity, NEVER open.
            String sourceKey = productionMode ? CONFIG_PRODUCTION_SOURCE_JSON : CONFIG_SOURCE_JSON;
            String fullKey = productionMode ? CONFIG_PRODUCTION_FULL_SEASON_JSON : CONFIG_FULL_SEASON_JSON;
            String sourceRaw = plugin.getConfig().getString(sourceKey, "");
            String fullRaw = plugin.getConfig().getString(fullKey, "");
            if (sourceRaw == null || sourceRaw.isBlank() || fullRaw == null || fullRaw.isBlank()) {
                throw new IllegalStateException("missing " + sourceKey + " or " + fullKey
                        + " for C8 pending compile");
            }
            UUID live = resolveLiveRegisteredTerminalUuid();
            if (live == null) {
                throw new IllegalStateException("C8 pending compile requires the live registered FancyNpcs C4 terminal "
                        + "with canonical NpcData.getId() UUID (creator/temp/entity id rejected)");
            }
            try {
                Path sourcePath = Path.of(sourceRaw.trim()).toAbsolutePath().normalize();
                Path fullPath = Path.of(fullRaw.trim()).toAbsolutePath().normalize();
                Era2C8SiteFixture fixture = new Era2C8SiteFixture(
                        world, true, configuredTerminalNpcId, live, Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                        Era2C8Models.TERMINAL_X, Era2C8Models.TERMINAL_Y, Era2C8Models.TERMINAL_Z,
                        Era2C8Models.ROUTE_CHECKPOINTS, Era2C8Models.ROUTE_VOYAGE_BOUNDS,
                        Era2C8Models.GENERATOR_X, Era2C8Models.GENERATOR_Y, Era2C8Models.GENERATOR_Z);
                CompiledC8 compiled = productionMode
                        ? Era2C8Catalog.compileProduction(sourcePath, fullPath, ledger.activeSeasonId(), fixture)
                        : Era2C8Catalog.compile(sourcePath, fullPath, ledger.activeSeasonId(), fixture);
                Era2C8Content content = compiled.content();
                if (!configuredTerminalNpcId.equals(content.terminalNpcId()) || !live.equals(content.terminalNpcUuid())) {
                    throw new IllegalStateException("compiled C8 terminal identity mismatch");
                }
                this.pendingC8Rules = compiled.frozenRules();
                this.pendingTerminalNpcUuid = live;
                plugin.getLogger().info(LOG_PREFIX + " C8 candidate compiled (NOT opened automatically): mode="
                        + content.mode() + " signature=" + compiled.contentSignature()
                        + " terminalNpc=" + configuredTerminalNpcId
                        + " terminalCanonicalUuid=" + live + " oldSignalStation=" + Era2C8Models.P1_REGION_ID);
            } catch (RuntimeException ex) {
                throw new IllegalStateException("C8 candidate/fixture refused (fail-closed): " + ex.getMessage(), ex);
            }
            syncRuntimeFlags();
        }
        plugin.getLogger().info(LOG_PREFIX + " runtime ready: engine=" + (this.engine != null)
                + " c8Open=" + ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)
                + " c8Done=" + ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID)
                + " pendingRules=" + (pendingC8Rules != null)
                + " eventAccepting=" + eventAccepting
                + " oldSignalStationRegion=" + Era2C8Models.P1_REGION_ID
                + " boatSamplePeriodTicks=" + BOAT_SAMPLE_PERIOD_TICKS);
    }

    // ------------------------------------------------------------------ pure policy helpers (also tested offline)

    /**
     * Canonical persistent FancyNpcs identity: the manager lookup and NpcData.getId() must describe
     * the same live registered object, and only the canonical UUID string (lowercase UUID.toString())
     * is accepted. Creator names, temporary entity ids and non-canonical strings are rejected.
     */
    static UUID registeredCanonicalNpcUuid(String requestedNpcId, String managerNpcId, String liveDataId,
                                           boolean sameLiveObject, boolean originalSync) {
        if (!originalSync || !sameLiveObject || requestedNpcId == null || requestedNpcId.isBlank()) return null;
        if (!requestedNpcId.equals(managerNpcId) || !requestedNpcId.equals(liveDataId)) return null;
        return Era1FancyNpcsBridgeListener.persistentUuid(liveDataId, true);
    }

    /** Read-only binding of the real native old_signal_station region snapshot. */
    static boolean oldSignalStationBinding(RegionSnapshot region, String expectedWorld, boolean protectedCoreChunk) {
        return region != null && expectedWorld != null
                && Era2C8Models.P1_REGION_ID.equals(region.id())
                && expectedWorld.equals(region.world())
                && region.publicVisible()
                && region.centerX() == Era2C8Models.P1_CENTER_X
                && region.centerY() == Era2C8Models.P1_CENTER_Y
                && region.centerZ() == Era2C8Models.P1_CENTER_Z
                && region.discoverRadius() == Era2C8Models.P1_DISCOVER_RADIUS
                && region.activeRadius() == Era2C8Models.P1_ACTIVE_RADIUS
                && region.safeRadius() == Era2C8Models.P1_SAFE_RADIUS
                && protectedCoreChunk
                && !region.isPaused()
                && "NONE".equals(region.transitionState())
                && region.verifiedReady()
                && RegionVerificationState.VERIFIED.name().equals(region.verificationState());
    }

    /** Read-only generator reading constructor; pending-remove or unloaded storage is never registered. */
    static GeneratorSlotReading generatorReading(String worldName, int x, int y, int z,
                                                  boolean chunkLoaded, boolean storageLoaded,
                                                  boolean pendingRemove, String sfId, long observedEpochMs) {
        boolean registered = chunkLoaded && storageLoaded && !pendingRemove
                && sfId != null && !sfId.isBlank();
        return new GeneratorSlotReading(worldName, x, y, z, chunkLoaded, registered,
                registered ? sfId : "", observedEpochMs);
    }

    /** Only the native swimming Boat.Status values count as real water. */
    static boolean boatWaterState(String statusName) {
        return "IN_WATER".equals(statusName)
                || "UNDER_WATER".equals(statusName)
                || "UNDER_FLOWING_WATER".equals(statusName);
    }

    /** Non-OP survival actor policy; never accepts OP, dead, offline or non-survival players. */
    static boolean c8ActorAllowed(boolean qaAuthorized, boolean whitelisted, boolean online, boolean dead,
                                  boolean survival, boolean op) {
        return qaAuthorized && whitelisted && online && !dead && survival && !op;
    }

    /** P3-109 explicit activation actor policy check (identity already resolved by the injected policy). */
    static boolean c8ActorAllowedForPolicy(boolean authorizedFlag, boolean identityAllowed, boolean online, boolean dead,
                                           boolean survival, boolean op) {
        return authorizedFlag && identityAllowed && online && !dead && survival && !op;
    }

    /** Low-frequency sampling is allowed only while at least one C8 boat/voyage target is open. */
    static boolean shouldSampleBoatGoals(boolean chapterOpen, boolean routeGoalOpen, boolean voyageGoalOpen,
                                         boolean eventAccepting) {
        return chapterOpen && eventAccepting && (routeGoalOpen || voyageGoalOpen);
    }

    /** C8 completion is the only local precondition for requesting Era III through the real adapter. */
    static boolean canRequestEraThree(int currentEra, boolean c8Completed, EraTransitionState state) {
        return currentEra == 1 && c8Completed && state == EraTransitionState.NONE;
    }

    // ------------------------------------------------------------------ shared runtime / proof

    private boolean nativeEraTwoHealthy() {
        if (closed || runtimeFault || shared == null || !shared.c4DefenseClosedForC8()) return false;
        try {
            if (ledger.fault().isPresent() || ledger.isPaused()
                    || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
                return false;
            }
            if (ledger.currentEra() != Era2C8Models.ERA || ledger.currentDifficulty() != Era2C8Models.ERA
                    || ledger.eraTransitionState() != EraTransitionState.NONE) {
                return false;
            }
            DifficultyProfiles difficulty = shared.difficultyProfiles();
            SeasonEraTransitionAdapter transition = shared.eraTransitionAdapter();
            if (difficulty == null || transition == null || !difficulty.matches(Era2C8Models.ERA)) return false;
            // State is already proven NONE, so this startup check is read-only (never marks reconciliation).
            var startup = transition.handleStartupRecoveryCheck();
            if (startup == null || startup.code() != TransitionOutcomeCode.HEALTHY_NO_TRANSITION) return false;
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != shared.spawnBudget() || registeredRegions != shared.regionQuery()) return false;
            if (!registeredRegions.isEnabled() || !registeredRegions.isBusinessAvailable()) return false;
            if (shared.spawnBudget().era() != Era2C8Models.ERA
                    || !shared.spawnBudget().runtimeMatches(Era2C8Models.ERA)) return false;
            return ledger.currentEra() == Era2C8Models.ERA
                    && ledger.currentDifficulty() == Era2C8Models.ERA
                    && ledger.eraTransitionState() == EraTransitionState.NONE;
        } catch (Exception | LinkageError ex) {
            return false;
        }
    }

    private OpenProof nativeProof() {
        boolean nativeVerified = false;
        int era = -1;
        int difficulty = -1;
        try {
            era = ledger.currentEra();
            difficulty = ledger.currentDifficulty();
            nativeVerified = !closed && !runtimeFault && nativeEraTwoHealthy();
        } catch (RuntimeException ex) {
            nativeVerified = false;
        }
        return new OpenProof(Bukkit.isPrimaryThread(), qaAuthorized, nativeVerified, era, difficulty,
                nativeVerified ? "shared native runtime verified era=1,effectiveDifficulty=1,transition=NONE"
                        : "native Era II difficulty/shared runtime unavailable or mismatched",
                productionMode && authorized);
    }

    private boolean c8PlayerAllowed(Player player) {
        return isReadyForChapterEight() && player != null
                && c8ActorAllowedForPolicy(authorized,
                actorPolicy.allowsPlayerAction(player.getUniqueId(), player.isOp()),
                player.isOnline(), player.isDead(), player.getGameMode() == GameMode.SURVIVAL, player.isOp())
                && (!productionMode || (player.getWorld() != null && world.equals(player.getWorld().getName())
                    && player.hasPermission("wasteland.era2.c8")));
    }

    boolean isReadyForChapterEight() {
        return !closed && !runtimeFault && authorized && engine != null
                && ledger.isChapterOpen(Era2C8Models.CHAPTER_ID) && eventAccepting && nativeEraTwoHealthy() && matchesLiveFrozenTerminal();
    }

    /**
     * True only while a real frozen C8 DELIVER goal is currently open and the C8 runtime is healthy.
     * Root uses this to route /wq donate|deliver to C8 without disturbing earlier chapter routing.
     */
    boolean hasOpenDonateGoal() {
        Era2C8Engine eng = engine;
        if (closed || runtimeFault || eng == null || !ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)
                || !isReadyForChapterEight()) {
            return false;
        }
        for (C8Goal g : eng.currentlyOpenC8Goals()) {
            if (g.operationKind() == GoalOperation.DELIVER) return true;
        }
        return false;
    }

    private UUID resolveLiveRegisteredTerminalUuid() {
        if (!Bukkit.isPrimaryThread() || service == null || !service.isFancyNpcsHooked()) return null;
        try {
            FancyNpcsPlugin api = FancyNpcsPlugin.get();
            if (api == null || api.getNpcManager() == null) return null;
            Npc live = api.getNpcManager().getNpcById(configuredTerminalNpcId);
            if (live == null || live.getData() == null) return null;
            String liveDataId = live.getData().getId();
            Npc managerAgain = api.getNpcManager().getNpcById(configuredTerminalNpcId);
            boolean sameLiveObject = managerAgain == live;
            return registeredCanonicalNpcUuid(configuredTerminalNpcId, configuredTerminalNpcId,
                    liveDataId, sameLiveObject, true);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private void requireExpectedContentMode(String actualMode) {
        String expected = productionMode ? Era2C8Models.MODE_PRODUCTION_CANONICAL : Era2C8Models.MODE_TEST_ONLY_SYNTHETIC;
        if (!expected.equals(actualMode)) {
            throw new IllegalStateException("C8 content mode mismatch: expected " + expected + " got " + actualMode);
        }
    }

    // ------------------------------------------------------------------ explicit C8 opening gate

    /** Explicit console/runtime action; never called from constructor, tick or player input. */
    boolean tryOpenC8Chapter() {
        return openChapterOnMainThread().opened();
    }

    List<String> handleConsoleOpenCommand() {
        Decision d = openChapterOnMainThread();
        return List.of(LOG_PREFIX + " " + d.code() + " " + d.message());
    }

    private Decision openChapterOnMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            return Decision.denied("NOT_MAIN_THREAD", "第 8 章开门仅允许在主线程执行。");
        }
        if (closed || runtimeFault) {
            return Decision.denied("RUNTIME_FAULT", "第 8 章原生支持当前不可用，拒绝开门。");
        }
        if (ledger.frozenRules(Era2C8Models.CHAPTER_ID).isPresent()) {
            return Decision.denied("ALREADY_OPEN", "第 8 章已冻结/开放，不重复开启。");
        }
        if (pendingC8Rules == null) {
            return Decision.denied("C8_NOT_CONFIGURED", "第 8 章冻结规则尚未编译，拒绝开门。");
        }
        UUID live = resolveLiveRegisteredTerminalUuid();
        if (live == null || pendingTerminalNpcUuid == null || !pendingTerminalNpcUuid.equals(live)) {
            return Decision.denied("C8_TERMINAL_IDENTITY_MISMATCH",
                    "无法用同一名已注册 live 终端的 canonical NpcData.getId() UUID 复核 C8 夹具，拒绝开门。");
        }
        boolean nativeDifficultyVerified = nativeEraTwoHealthy();
        OpenProof proof = new OpenProof(true, qaAuthorized, nativeDifficultyVerified,
                ledger.currentEra(), ledger.currentDifficulty(),
                nativeDifficultyVerified ? "shared native runtime verified era=1,effectiveDifficulty=1"
                        : "native Era II difficulty/shared runtime unavailable or mismatched",
                productionMode && authorized);
        Decision decision = Era2C8OpenGate.tryOpen(ledger, pendingC8Rules, proof);
        plugin.getLogger().info(LOG_PREFIX + " open decision " + decision.code() + ": " + decision.message());
        if (!decision.opened()) return decision;
        try {
            Era2C8Engine eng = new Era2C8Engine(ledger, territory, actorPolicy);
            requireExpectedContentMode(eng.frozenC8().mode());
            if (!configuredTerminalNpcId.equals(eng.terminalNpcId())
                    || live == null || !live.equals(eng.terminalNpcUuid())) {
                throw new IllegalStateException("frozen C8 terminal identity differs from live registered C4 terminal");
            }
            this.engine = eng;
            this.pendingC8Rules = null;
            this.pendingTerminalNpcUuid = null;
            if (!nativeEraTwoHealthy()) {
                runtimeFault = true;
                deactivateRuntime();
                return Decision.denied("NATIVE_DIFFICULTY_LOST",
                        "第 8 章已写入账本，但共享原生 Era II 难度复核失败，原生写入已拒绝。");
            }
            activateRuntime();
            if (runtimeFault || !eventAccepting) {
                deactivateRuntime();
                return Decision.denied("RUNTIME_INIT_FAILED",
                        "第 8 章已写入账本，但原生运行时激活失败，已拒绝写入。");
            }
        } catch (RuntimeException ex) {
            runtimeFault = true;
            deactivateRuntime();
            plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " C8 engine init failed after ledger open", ex);
            return Decision.denied("ENGINE_INIT_FAILED",
                    "第 8 章已写入账本但运行时引擎初始化失败，需人工核对。");
        }
        return decision;
    }

    // ------------------------------------------------------------------ runtime flags / sampling

    private void activateRuntime() {
        if (closed || runtimeFault) return;
        syncRuntimeFlags();
    }

    private void deactivateRuntime() {
        eventAccepting = false;
        routeGoalOpen = false;
        voyageGoalOpen = false;
        defenseGoalOpen = false;
        syncBoatSampler(false);
        closeDefenseRuntime();
    }

    /** Explicit Root refresh hook after an external ledger transition (unpause/reconciliation). */
    void refreshRuntimeFlags() {
        if (closed) return;
        if (defense == null) defenseAttempted = false;
        syncRuntimeFlags();
    }

    private boolean matchesLiveFrozenTerminal() {
        Era2C8Engine eng = engine;
        return eng != null && eng.terminalNpcUuid().equals(resolveLiveRegisteredTerminalUuid());
    }

    private void syncRuntimeFlags() {
        if (!Bukkit.isPrimaryThread()) return;
        if (closed || runtimeFault) {
            eventAccepting = false;
            routeGoalOpen = false;
            voyageGoalOpen = false;
            defenseGoalOpen = false;
            syncBoatSampler(false);
            closeDefenseRuntime();
            return;
        }
        boolean healthy = authorized && engine != null
                && ledger.isChapterOpen(Era2C8Models.CHAPTER_ID) && nativeEraTwoHealthy() && matchesLiveFrozenTerminal();
        eventAccepting = healthy;
        routeGoalOpen = healthy && ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_BOAT_ROUTE_RUN);
        voyageGoalOpen = healthy && ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS);
        defenseGoalOpen = healthy && ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE);
        syncBoatSampler(shouldSampleBoatGoals(ledger.isChapterOpen(Era2C8Models.CHAPTER_ID),
                routeGoalOpen, voyageGoalOpen, eventAccepting));
        syncDefenseRuntime(defenseGoalOpen && c8DefenseRegionReady());
    }

    private void syncBoatSampler(boolean need) {
        if (!need) {
            if (boatSampleTask != null) {
                try { boatSampleTask.cancel(); } catch (RuntimeException ignored) {}
                boatSampleTask = null;
            }
            clearTrackedBoatSessions();
            return;
        }
        if (boatSampleTask != null) return;
        try {
            boatSampleTask = Bukkit.getScheduler().runTaskTimer(plugin, this::boatSampleTick,
                    BOAT_SAMPLE_PERIOD_TICKS, BOAT_SAMPLE_PERIOD_TICKS);
        } catch (RuntimeException ex) {
            runtimeFault = true;
            eventAccepting = false;
            routeGoalOpen = false;
            voyageGoalOpen = false;
            defenseGoalOpen = false;
            syncBoatSampler(false);
            closeDefenseRuntime();
            plugin.getLogger().log(Level.WARNING,
                    LOG_PREFIX + " C8 low-frequency boat sampler unavailable; route/voyage blocked", ex);
        }
    }

    private void clearTrackedBoatSessions() {
        if (!trackedBoatPlayers.isEmpty()) {
            Era2C8Engine eng = engine;
            for (UUID player : new ArrayList<>(trackedBoatPlayers)) {
                if (eng != null) {
                    try { eng.onPlayerDisconnect(player); } catch (RuntimeException ignored) {}
                }
            }
            trackedBoatPlayers.clear();
        }
        lastBoatProgress.clear();
    }

    private void boatSampleTick() {
        if (closed || runtimeFault) {
            syncRuntimeFlags();
            return;
        }
        if (!Bukkit.isPrimaryThread()) {
            runtimeFault = true;
            deactivateRuntime();
            plugin.getLogger().warning(LOG_PREFIX + " C8 boat sampler ran off main thread; sampling blocked");
            return;
        }
        Era2C8Engine eng = engine;
        if (eng == null || (!routeGoalOpen && !voyageGoalOpen) || !eventAccepting) {
            syncRuntimeFlags();
            return;
        }
        if (!nativeEraTwoHealthy() || !matchesLiveFrozenTerminal()) {
            syncRuntimeFlags();
            return;
        }
        long now = System.currentTimeMillis();
        for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            sampleBoatFor(eng, p, now);
        }
    }

    Optional<TaskPlaces.Place> nextRouteCheckpoint(Player p){
        if(p==null||!c8PlayerAllowed(p)||engine==null||!routeGoalOpen||!world.equals(p.getWorld().getName()))return Optional.empty();
        return engine.nextRouteCheckpoint(p.getUniqueId()).map(c->new TaskPlaces.Place("东岸航线 · 下一检查点",world,c.x(),c.y(),c.z()));
    }
    private void sampleBoatFor(Era2C8Engine eng, Player p, long now) {
        if (p == null) return;
        UUID id = p.getUniqueId();
        if (!c8PlayerAllowed(p) || !world.equals(p.getWorld().getName())) {
            clearBoatSession(id);
            return;
        }
        Entity vehicle = p.getVehicle();
        if (!(vehicle instanceof Boat boat) || vehicle.getWorld() == null
                || !world.equals(vehicle.getWorld().getName())) {
            clearBoatSession(id);
            return;
        }
        Location loc = p.getLocation();
        if (loc.getWorld() == null || !world.equals(loc.getWorld().getName())) {
            clearBoatSession(id);
            return;
        }
        boolean inWater = boatWaterState(boat.getStatus() == null ? "" : boat.getStatus().name());
        RouteSample sample = new RouteSample(id, p.getName(), world,
                loc.getX(), loc.getY(), loc.getZ(),
                true, true, false, boat.getUniqueId(), inWater, now);
        trackedBoatPlayers.add(id);
        OpenProof proof = nativeProof();
        if (routeGoalOpen) {
            C8Result r = eng.onBoatRouteSample(id, sample, false, proof);
            notifyBoatResult(p, r, "ROUTE", id);
        }
        if (voyageGoalOpen) {
            C8Result r = eng.onVoyageSample(id, sample, proof);
            notifyBoatResult(p, r, "VOYAGE", id);
        }
    }

    private void notifyBoatResult(Player p, C8Result r, String lane, UUID id) {
        if (r == null) return;
        if (r.credited()) {
            lastBoatProgress.remove(id);
            notifyC8Progress(p, r);
            return;
        }
        String code = r.code() == null ? "" : r.code();
        boolean progress = code.equals("ROUTE_IN_PROGRESS") || code.equals("VOYAGE_IN_PROGRESS");
        if (progress) {
            String key = lane + "|" + r.message();
            if (!Objects.equals(lastBoatProgress.get(id), key)) {
                lastBoatProgress.put(id, key);
                if (p.isOnline()) {
                    p.sendMessage(Component.text("【第 8 章·补给航线】", NamedTextColor.AQUA)
                            .append(Component.text(playerFacingMessage(r), NamedTextColor.WHITE)));
                }
            }
            return;
        }
        if (code.equals("ROUTE_RESET") || code.equals("VOYAGE_RESET")) {
            lastBoatProgress.remove(id);
            if (p.isOnline()) {
                p.sendMessage(Component.text("【第 8 章·补给航线】", NamedTextColor.YELLOW)
                        .append(Component.text(playerFacingMessage(r), NamedTextColor.YELLOW)));
            }
            return;
        }
        if (code.equals("STAGE_NOT_OPEN") || code.equals("ALREADY_CREDITED") || code.equals("CHAPTER_NOT_OPEN")) {
            syncRuntimeFlags();
        }
    }

    private void clearBoatSession(UUID playerId) {
        if (playerId == null) return;
        Era2C8Engine eng = engine;
        if (eng != null) {
            try { eng.onPlayerDisconnect(playerId); } catch (RuntimeException ignored) {}
        }
        trackedBoatPlayers.remove(playerId);
        lastBoatProgress.remove(playerId);
    }

    // Root-owned central listener hooks: no C8 route listener is registered here.
    void handlePlayerTeleport(PlayerTeleportEvent event) {
        if (event != null && event.getPlayer() != null) clearBoatSession(event.getPlayer().getUniqueId());
    }

    void handlePlayerJoin(PlayerJoinEvent event) {
        if (!eventAccepting && Bukkit.isPrimaryThread()) refreshRuntimeFlags();
        if (event != null && event.getPlayer() != null) clearBoatSession(event.getPlayer().getUniqueId());
    }

    void handlePlayerQuit(PlayerQuitEvent event) {
        if (event != null && event.getPlayer() != null) clearBoatSession(event.getPlayer().getUniqueId());
    }

    void handlePlayerChangedWorld(PlayerChangedWorldEvent event) {
        if (event != null && event.getPlayer() != null) clearBoatSession(event.getPlayer().getUniqueId());
    }

    void handlePlayerLeaveVessel(Player player) {
        if (player != null) clearBoatSession(player.getUniqueId());
    }

    // ------------------------------------------------------------------ NPC / P1 / delivery / verify

    /** Root routes the single existing FancyNpcs dispatch here; only the exact frozen C4 terminal id is handled. */
    void handleNativeNpcInteract(Player player, boolean registeredInNpcManager, String npcName,
                                 String npcId, UUID actualNpcUuid, Location npcLoc) {
        if (player == null || npcLoc == null || npcLoc.getWorld() == null) return;
        if (npcId == null || !configuredTerminalNpcId.equals(npcId)) return;
        if (ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID) && !ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)) {
            player.sendMessage(Component.text("【第 8 章】第一条补给航线已完成；不自动开启第 9 章。",
                    NamedTextColor.GREEN));
            return;
        }
        if (!isReadyForChapterEight()) {
            if (ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)) {
                player.sendMessage(Component.text("第 8 章原生支持尚未就绪。", NamedTextColor.RED));
            }
            return;
        }
        if (!c8PlayerAllowed(player)) {
            player.sendMessage(Component.text("缺少第 8 章隔离 QA 操作权限，已拒绝。", NamedTextColor.RED));
            return;
        }
        Era2C8Engine eng = engine;
        if (eng == null) return;
        UUID liveCanonical = resolveLiveRegisteredTerminalUuid();
        if (liveCanonical == null || (actualNpcUuid != null && !liveCanonical.equals(actualNpcUuid))) {
            player.sendMessage(Component.text("【第 8 章】终端身份核验失败：仅接受同一名已注册 live NPC 的 canonical UUID。",
                    NamedTextColor.RED));
            return;
        }
        Location pLoc = player.getLocation();
        if (pLoc.getWorld() == null) return;
        NpcInteraction evidence = new NpcInteraction(
                registeredInNpcManager, npcName, npcId, liveCanonical, Era2C8Models.NPC_ROLE_SIGNAL_TERMINAL,
                npcLoc.getWorld().getName(),
                npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                pLoc.getX(), pLoc.getY(), pLoc.getZ());
        C8Result res;
        if (ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_NPC_START)) {
            res = eng.onNpcStart(player.getUniqueId(), evidence, nativeProof());
        } else if (ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE)) {
            res = eng.onConfirmSupplyRoute(player.getUniqueId(), evidence, shared.regionQuery(),
                    generatorReader, nativeProof());
        } else {
            player.sendMessage(Component.text("【第 8 章】当前阶段尚不能在终端确认；请先用 /wq next 查看开放目标。",
                    NamedTextColor.YELLOW));
            return;
        }
        notifyC8Progress(player, res);
    }

    void handleDonateCommand(Player player, String[] args) {
        if (!eventAccepting && Bukkit.isPrimaryThread()) refreshRuntimeFlags();
        if (player == null) return;
        if (!c8PlayerAllowed(player)) {
            player.sendMessage(Component.text("第 8 章原生支持尚未就绪或无权提交。", NamedTextColor.RED));
            return;
        }
        if (args == null || args.length < 2 || args.length > 3) {
            player.sendMessage(Component.text("用法：/wq donate oak_boat [数量]（先执行 /wq next 查看开放目标）。",
                    NamedTextColor.YELLOW));
            return;
        }
        Integer amount = null;
        if (args.length == 3) {
            try { amount = Integer.parseInt(args[2]); }
            catch (NumberFormatException ex) {
                player.sendMessage(Component.text("数量必须为正整数。", NamedTextColor.RED));
                return;
            }
        }
        Era2C8Engine eng = engine;
        if (eng == null) return;
        C8Result res = eng.onDonate(player.getUniqueId(), args[1], amount,
                new BukkitDonationGateway(player), nativeProof());
        notifyC8Progress(player, res);
    }

    C8Result reconcilePendingDonation(String txId, boolean debited) {
        Era2C8Engine eng = engine;
        if (eng == null) {
            return C8Result.denied("C8_NATIVE_NOT_READY", "第 8 章引擎不可用，拒绝核销捐献事务。");
        }
        C8Result res = eng.reconcilePendingDonation(txId, debited);
        if (res != null && res.credited() && !closed) syncRuntimeFlags();
        return res;
    }

    /** Root forwards /wq verify|report args (e.g. verify p1 / p1-repairing / generator). */
    void handleVerifyOrReportCommand(Player player, String[] args) {
        if (!eventAccepting && Bukkit.isPrimaryThread()) refreshRuntimeFlags();
        if (player == null) return;
        if (!c8PlayerAllowed(player)) {
            player.sendMessage(Component.text("第 8 章原生支持尚未就绪或无权核验。", NamedTextColor.RED));
            return;
        }
        String selector = args != null && args.length >= 2 ? args[1] : "";
        handleVerifySelector(player, selector);
    }

    void handleVerifySelector(Player player, String selector) {
        if (player == null) return;
        if (!c8PlayerAllowed(player)) {
            player.sendMessage(Component.text("第 8 章原生支持尚未就绪或无权核验。", NamedTextColor.RED));
            return;
        }
        Era2C8Engine eng = engine;
        if (eng == null) return;
        String sel = selector == null ? "" : selector.trim().toLowerCase(Locale.ROOT);
        C8Result res;
        if (sel.equals("investigated") || sel.equals("investigating") || sel.equals("p1-investigated")
                || sel.equals("p1_investigated") || sel.equals(Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED)) {
            res = eng.onVerifyP1State(player.getUniqueId(), Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED,
                    shared.regionQuery(), nativeProof());
        } else if (sel.equals("repairing") || sel.equals("repair") || sel.equals("p1-repairing")
                || sel.equals("p1_repairing") || sel.equals(Era2C8Models.GOAL_VERIFY_P1_REPAIRING)) {
            res = eng.onVerifyP1State(player.getUniqueId(), Era2C8Models.GOAL_VERIFY_P1_REPAIRING,
                    shared.regionQuery(), nativeProof());
        } else if (sel.equals("p1") || sel.equals("p1-state") || sel.equals("p1_state") || sel.equals("state")) {
            if (ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED)) {
                res = eng.onVerifyP1State(player.getUniqueId(), Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED,
                        shared.regionQuery(), nativeProof());
            } else if (ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_VERIFY_P1_REPAIRING)) {
                res = eng.onVerifyP1State(player.getUniqueId(), Era2C8Models.GOAL_VERIFY_P1_REPAIRING,
                        shared.regionQuery(), nativeProof());
            } else {
                player.sendMessage(Component.text("当前没有开放的旧信号站状态只读核验；请用 /wq next 查看目标。",
                        NamedTextColor.YELLOW));
                return;
            }
        } else if (sel.equals("generator") || sel.equals("power") || sel.equals("p1-generator")
                || sel.equals("p1_generator") || sel.equals("station")) {
            res = eng.onVerifySignalStation(player.getUniqueId(), shared.regionQuery(),
                    generatorReader, nativeProof());
        } else {
            player.sendMessage(Component.text("未知第 8 章核验目标：" + selector
                    + "（可用 /wq verify p1、p1-repairing、generator；旧信号站状态只读，不重复扣费）。",
                    NamedTextColor.YELLOW));
            return;
        }
        notifyC8Progress(player, res);
    }

    /** Read-only Slimefun StorageCacheUtils probe; never force-loads, never writes or rebuilds. */
    private GeneratorSlotReading readGeneratorSlot(String worldName, int x, int y, int z) {
        long now = System.currentTimeMillis();
        if (!Bukkit.isPrimaryThread() || !world.equals(worldName)) {
            return new GeneratorSlotReading(worldName, x, y, z, false, false, "", 0L);
        }
        World w = Bukkit.getWorld(worldName);
        if (w == null) return new GeneratorSlotReading(worldName, x, y, z, false, false, "", now);
        if (!w.isChunkLoaded(x >> 4, z >> 4)) {
            return new GeneratorSlotReading(worldName, x, y, z, false, false, "", now);
        }
        if (y < w.getMinHeight() || y >= w.getMaxHeight()) {
            return new GeneratorSlotReading(worldName, x, y, z, true, false, "", now);
        }
        Block block = w.getBlockAt(x, y, z);
        if (block.getType().isAir()) {
            return generatorReading(worldName, x, y, z, true, true, false, "", now);
        }
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) {
                return new GeneratorSlotReading(worldName, x, y, z, true, false, "", now);
            }
            var data = com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getBlock(block.getLocation());
            if (data == null) {
                return generatorReading(worldName, x, y, z, true, true, false, "", now);
            }
            GeneratorSlotReading reading = generatorReading(worldName, x, y, z,
                    true, data.isDataLoaded(), data.isPendingRemove(), data.getSfId(), now);
            if (!reading.slimefunRegistered()) return reading;
            SlimefunItem item = SlimefunItem.getById(reading.slimefunMachineId());
            if (item == null || item.isDisabled() || item.isDisabledIn(w)) {
                return new GeneratorSlotReading(worldName, x, y, z, true, false, "", now);
            }
            return reading;
        } catch (RuntimeException | LinkageError ex) {
            return new GeneratorSlotReading(worldName, x, y, z, true, false, "", now);
        }
    }

    // ------------------------------------------------------------------ C8 controlled defense

    private boolean c8DefenseRegionReady() {
        try {
            RegionQueryService regions = shared.regionQuery();
            if (regions == null || !regions.isEnabled() || !regions.isBusinessAvailable()) return false;
            RegionSnapshot region = regions.getRegion(Era2C8Models.P1_REGION_ID).orElse(null);
            boolean core = regions.isProtectedCoreChunk(world,
                    Era2C8Models.P1_PROTECTED_CORE_CX, Era2C8Models.P1_PROTECTED_CORE_CZ);
            return oldSignalStationBinding(region, world, core)
                    && (region.state() == RegionState.REPAIRING || region.state() == RegionState.RESTORED)
                    && region.operationalState() == RegionOperationalState.ACTIVE
                    && SeasonDefensePolicy.isAuthorizedSite(region, Era2C8Models.P1_REGION_ID, world, core);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean c8DefenseObjectiveOpen() {
        if (closed || runtimeFault || !authorized || engine == null
                || !ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)
                || !ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE)
                || ledger.eraTransitionState() != EraTransitionState.NONE
                || !shared.c4DefenseClosedForC8()) {
            return false;
        }
        return nativeEraTwoHealthy() && c8DefenseRegionReady();
    }

    private boolean safeEnvironment() {
        try {
            if (closed || runtimeFault || shared == null || !shared.c4DefenseClosedForC8()
                    || ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                    || ledger.pendingHybridMedicalTx().isPresent()) {
                return false;
            }
            DifficultyProfiles difficulty = shared.difficultyProfiles();
            if (difficulty == null || !difficulty.noBloodMoon() || plugin.getServer().getTPS()[0] < 18.5) return false;
            long[] ticks = plugin.getServer().getTickTimes().clone();
            if (ticks.length > 0) {
                Arrays.sort(ticks);
                if (ticks[Math.max(0, (int) Math.ceil(ticks.length * 0.95) - 1)] > 40_000_000L) return false;
            }
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private void syncDefenseRuntime(boolean need) {
        if (!need) {
            defenseAttempted = false;
            closeDefenseRuntime();
            return;
        }
        if (defense != null || defenseAttempted) return;
        defenseAttempted = true;
        try {
            var xa = plugin.getServer().getPluginManager().getPlugin("xApocalypse");
            if (!(xa instanceof xApocalypse x)) {
                defenseBlockedReason = "XAPOCALYPSE_UNAVAILABLE";
                plugin.getLogger().warning(LOG_PREFIX + " C8 defense blocked: xApocalypse unavailable");
                return;
            }
            boolean qaSeason = plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_ACTIVE, false);
            boolean qaMutation = plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_MUTATIONS, false);
            boolean qaDefense = plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_DEFENSE, false);
            this.defenseAuthority = new Era1C4Engine.DefenseReceiptAuthority() {
                @Override
                public boolean verifySiteBinding(SeasonDefenseReceipt receipt, String expectedFrozenSiteId,
                                                 String expectedWorld) {
                    if (!Bukkit.isPrimaryThread() || receipt == null
                            || !Era2C8Models.P1_REGION_ID.equals(expectedFrozenSiteId)
                            || !world.equals(expectedWorld)
                            || !Era2C8Models.P1_REGION_ID.equals(receipt.siteId())
                            || !world.equals(receipt.world())) {
                        return false;
                    }
                    SeasonDefenseRuntime d = defense;
                    return d != null && d.isAuthenticInFlightReceipt(receipt) && c8DefenseRegionReady();
                }

                @Override
                public boolean verifyDefenseLease(SeasonDefenseReceipt receipt) {
                    SeasonDefenseRuntime d = defense;
                    return receipt != null && d != null && d.isAuthenticInFlightReceipt(receipt)
                            && c8DefenseRegionReady();
                }

                @Override
                public boolean verifyZeroCoreDamage(SeasonDefenseReceipt receipt) {
                    return receipt != null && !receipt.coreBreached() && verifyDefenseLease(receipt);
                }
            };
            SeasonDefenseRuntime started = productionMode
                    ? SeasonDefenseRuntime.tryStartC8Production(
                            plugin, x, shared.spawnBudget(), shared.regionQuery(), this::handleNativeDefenseReceipt,
                            world, ledger::currentDifficulty, this::c8DefenseObjectiveOpen, this::safeEnvironment,
                            actorPolicy)
                    : SeasonDefenseRuntime.tryStartC8(
                            plugin, x, shared.spawnBudget(), shared.regionQuery(), this::handleNativeDefenseReceipt,
                            world, ledger::currentDifficulty, this::c8DefenseObjectiveOpen, this::safeEnvironment,
                            qaSeason, qaMutation, qaDefense);
            if (started == null || !started.enabled()) {
                defenseBlockedReason = started == null ? "START_NULL" : started.disabledReason();
                if (started != null) started.close();
                defenseAuthority = null;
                plugin.getLogger().warning(LOG_PREFIX + " C8 defense runtime blocked: " + defenseBlockedReason);
                return;
            }
            this.defense = started;
            defenseBlockedReason = "";
            plugin.getLogger().info(LOG_PREFIX + " C8 native defense ready: site=" + Era2C8Models.P1_REGION_ID
                    + " goal=" + Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE + " chapter=8"
                    + " sameRegisteredSpawn=true sameRegisteredRegion=true");
        } catch (RuntimeException | LinkageError ex) {
            defense = null;
            defenseAuthority = null;
            defenseBlockedReason = "START_EXCEPTION_" + ex.getClass().getSimpleName();
            plugin.getLogger().log(Level.WARNING, LOG_PREFIX + " C8 defense runtime unavailable", ex);
        }
    }

    private void closeDefenseRuntime() {
        SeasonDefenseRuntime d = defense;
        defense = null;
        defenseAuthority = null;
        if (d != null) {
            try { d.close(); } catch (RuntimeException | LinkageError ex) {
                plugin.getLogger().warning(LOG_PREFIX + " C8 defense close failed: " + ex.getClass().getSimpleName());
            }
        }
    }

    private SeasonDefenseReceiptPort.Acknowledgement handleNativeDefenseReceipt(SeasonDefenseReceipt receipt) {
        SeasonDefenseRuntime d = defense;
        Era2C8Engine eng = engine;
        if (closed || runtimeFault || d == null || eng == null || receipt == null
                || !d.isAuthenticInFlightReceipt(receipt)
                || !ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)
                || !ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE)
                || !nativeEraTwoHealthy()) {
            return SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
        }
        DefenseOutcome outcome = eng.onDefenseSuccess(shared.regionQuery(), receipt, defenseAuthority, nativeProof());
        outcome = SeasonC8DefenseBridge.propagateVerifiedEngineOutcome(outcome);
        boolean accepted = outcome != null && outcome.main() != null && outcome.main().credited();
        if (accepted) {
            notifyDefenseParticipants(receipt, outcome);
            schedulePostDefenseRefresh();
        }
        return accepted ? SeasonDefenseReceiptPort.Acknowledgement.ACKNOWLEDGED
                : SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
    }

    private void notifyDefenseParticipants(SeasonDefenseReceipt receipt, DefenseOutcome outcome) {
        if (receipt == null || outcome == null || outcome.main() == null) return;
        String text = outcome.main().message();
        for (UUID participant : receipt.participants()) {
            Player p = Bukkit.getPlayer(participant);
            if (p != null && p.isOnline()) {
                p.sendMessage(Component.text("【第 8 章·站防】", NamedTextColor.GOLD)
                        .append(Component.text(playerFacingMessage(outcome.main()), NamedTextColor.WHITE)));
            }
        }
    }

    /** Never close the defense listener inside its own synchronous receipt callback; do it next tick. */
    private void schedulePostDefenseRefresh() {
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!closed) syncRuntimeFlags();
            });
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING,
                    LOG_PREFIX + " post-defense refresh scheduling unavailable; Root must call refreshRuntimeFlags()", ex);
        }
    }

    boolean defenseCommand(CommandSender sender, String[] args) {
        if (!eventAccepting && Bukkit.isPrimaryThread()) refreshRuntimeFlags();
        if (sender == null) return true;
        if (!Bukkit.isPrimaryThread()) {
            sender.sendMessage("第 8 章站防仅可在主线程执行。");
            return true;
        }
        if (!ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)
                || !ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE)) {
            sender.sendMessage("§e第 8 章站防当前未开放；完成前面阶段后再来。");
            return true;
        }
        if (defense == null && !closed && !runtimeFault && c8DefenseObjectiveOpen()) {
            defenseAttempted = false;
            syncDefenseRuntime(true);
        }
        SeasonDefenseRuntime d = defense;
        if (d == null) {
            sender.sendMessage("§e第 8 章站防尚未接入共享原生租约/区域（需 QA 站防开关、相同注册服务及 C4 防御已关闭）。");
            return true;
        }
        return d.command(sender, args);
    }

    List<String> defenseComplete(CommandSender sender, String[] args) {
        SeasonDefenseRuntime d = defense;
        if (d == null || closed || !Bukkit.isPrimaryThread()) return List.of();
        return d.complete(sender, args);
    }

    // ------------------------------------------------------------------ C8 completion / Era III request adapter

    /**
     * Requests (never executes) the existing Era III safe-dawn transition after genuine C8
     * completion. Only the shared SeasonEraTransitionAdapter requestAdvance method is called; it
     * moves the ledger to REQUESTED and Root's existing safe-dawn tick performs apply/confirm.
     * No C9 opening and no direct era/difficulty write happens here.
     */
    TransitionResult requestEraThreeAdvanceIfEligible(UUID applicant) {
        int era = -1;
        int difficulty = -1;
        EraTransitionState state = EraTransitionState.NONE;
        try {
            era = ledger.currentEra();
            difficulty = ledger.currentDifficulty();
            state = ledger.eraTransitionState();
        } catch (RuntimeException ignored) {}
        if (applicant == null || closed || runtimeFault || !Bukkit.isPrimaryThread()) {
            return new TransitionResult(TransitionOutcomeCode.REJECTED_INVALID_STATE,
                    era, difficulty, state, "ERA3_REQUEST_BLOCKED: missing applicant/runtime/main-thread");
        }
        if (!canRequestEraThree(era, ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID), state)) {
            return new TransitionResult(TransitionOutcomeCode.REJECTED_NOT_READY,
                    era, difficulty, state, "ERA3_REQUEST_NOT_READY: requires era=1, C8 completed, transition=NONE");
        }
        if (!ledger.isEraReadyToAdvance()) {
            return new TransitionResult(TransitionOutcomeCode.REJECTED_NOT_READY,
                    era, difficulty, state, "ERA3_REQUEST_NOT_READY: era chapters 5..8 are not all completed");
        }
        try {
            TransitionResult result = shared.eraTransitionAdapter().requestAdvance(applicant);
            plugin.getLogger().info(LOG_PREFIX + " Era III transition request (no apply, no C9): "
                    + (result == null ? "null" : result.code()));
            return result;
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, LOG_PREFIX + " Era III transition request failed", ex);
            return new TransitionResult(TransitionOutcomeCode.REJECTED_INVALID_STATE,
                    era, difficulty, state, "ERA3_REQUEST_ERROR: " + ex.getClass().getSimpleName());
        }
    }

    /** Cold-start/manual recovery seam; same adapter, request only; never applies/opens C9. */
    TransitionResult recoverEraThreeAdvanceRequest(UUID applicant) {
        if (!Bukkit.isPrimaryThread()) {
            return new TransitionResult(TransitionOutcomeCode.REJECTED_PAUSED_OR_BLOCKED,
                    ledger.currentEra(), ledger.currentDifficulty(), ledger.eraTransitionState(),
                    "NOT_MAIN_THREAD");
        }
        return requestEraThreeAdvanceIfEligible(applicant);
    }

    // ------------------------------------------------------------------ UI / progress / commands

    /** Returns true when C8 owns the view (open or completed); false lets Root fall back to earlier chapters. */
    boolean sendNextViewIfCurrent(Player player) {
        if (!eventAccepting && Bukkit.isPrimaryThread()) refreshRuntimeFlags();
        if (player == null) return false;
        if (ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID)) {
            player.sendMessage(Component.text("【第 8 章·第一条补给航线】", NamedTextColor.GOLD)
                    .append(Component.text(" 已全部完成！不自动开启第 9 章，奖励保持未激活；"
                                    + "Era III 推进仅由既有安全黎明适配器执行。", NamedTextColor.GREEN)));
            return true;
        }
        Era2C8Engine eng = engine;
        if (eng == null || !ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)) return false;
        if (!isReadyForChapterEight()) {
            player.sendMessage(Component.text("第 8 章原生支持尚未就绪。", NamedTextColor.YELLOW));
            return true;
        }
        int stage = ledger.currentActiveStage(Era2C8Models.CHAPTER_ID);
        player.sendMessage(Component.text("【第 8 章·第一条补给航线】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + stage + "/4", NamedTextColor.WHITE)));
        for (C8Goal g : eng.currentlyOpenC8Goals()) {
            int cur = ledger.goalCount(Era2C8Models.CHAPTER_ID, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(Era2C8Engine.goalDisplayName(g.goalId()),
                            g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));
            switch (g.operationKind()) {
                case DELIVER -> {
                    String cmd = "/wq donate oak_boat";
                    line = line.append(Component.text("需 ", NamedTextColor.GRAY))
                            .append(Component.translatable(
                                    NativeEra1C1Service.vanillaTranslationKey(g.itemMaterial()), NamedTextColor.YELLOW))
                            .append(Component.text(" ", NamedTextColor.GRAY))
                            .append(Component.text("[提交]", NamedTextColor.GREEN)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd,
                                            NamedTextColor.YELLOW))));
                }
                case P1_REGION_STATE_CHECK -> {
                    boolean repairing = Era2C8Models.GOAL_VERIFY_P1_REPAIRING.equals(g.goalId());
                    String cmd = repairing ? "/wq verify p1-repairing" : "/wq verify p1-investigated";
                    line = line.append(Component.text("只读核验原生 old_signal_station（不重做/不重复扣费） ",
                                    NamedTextColor.GRAY))
                            .append(Component.text("[只读核验]", NamedTextColor.AQUA)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text(
                                            "只读现有 RegionQueryService 同实例；已有调查/抢修/恢复进度可核验，不强制重开",
                                            NamedTextColor.YELLOW))));
                }
                case BOAT_ROUTE_RUN -> line = line.append(Component.text(
                        "驾驶同一艘真实原版船、处于真实水面，依序通过既有 P1 五点检查点（自动低频采样，禁止 BlockShips/坐标券/换船/瞬移/重连）",
                        NamedTextColor.GRAY));
                case VOYAGE_WATER_CHUNKS -> line = line.append(Component.text(
                        "仍在受限航线水域 x88..168,z28..132,y55..72 内，乘同一艘真实原版船跨过 12 个不同区块（自动低频采样，去重）",
                        NamedTextColor.GRAY));
                case CONTROLLED_DEFENSE_EVENT -> {
                    String cmd = "/wq defense start " + Era2C8Models.P1_REGION_ID;
                    line = line.append(Component.text("在真实公共区域 old_signal_station 核心完成独立租约防守（不叠日常奖励/不受日常CD） ",
                                    NamedTextColor.GRAY))
                            .append(Component.text("[防守指令]", NamedTextColor.GOLD)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text("到公共核心后：" + cmd,
                                            NamedTextColor.YELLOW))));
                }
                case FACILITY_VERIFY -> {
                    String cmd = "/wq verify generator";
                    line = line.append(Component.text("只读核验 39/72/36 的真实 SOLAR_GENERATOR/COAL_GENERATOR（已加载区块，不强加载/不重建） ",
                                    NamedTextColor.GRAY))
                            .append(Component.text("[只读核验]", NamedTextColor.AQUA)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text(
                                            "真实 Slimefun StorageCacheUtils 检查 sfId/pendingRemove；已恢复原区域直接核验",
                                            NamedTextColor.YELLOW))));
                }
                case NPC_INTERACT -> {
                    boolean confirm = Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE.equals(g.goalId());
                    line = line.append(Component.text(confirm
                            ? "完成全部前置后，右键同一名已登记信号站终端确认（复核旧信号站已恢复+发电机仍在）"
                            : "右键已登记信号站终端报到（只接受同一 live NPC 的 canonical NpcData.getId() UUID）",
                            NamedTextColor.GRAY));
                }
                case DEFENSE_BONUS_CONDITION -> line = line.append(Component.text(
                        "【可选】独立站防零核心损伤（核心侵入或缺少真实证据则不计）", NamedTextColor.GRAY));
                default -> line = line.append(Component.text("按当前目标提示完成。", NamedTextColor.GRAY));
            }
            if(g.operationKind()==GoalOperation.BOAT_ROUTE_RUN){
                var point=nextRouteCheckpoint(player);
                if(point.isPresent())line=line.append(Component.text(" · 下一检查点 "+point.get().coords(),NamedTextColor.AQUA));
            }
            String guidance=MidgameGuide.hint(plugin,g.goalId(),"");
            if(!guidance.isBlank())line=line.append(Component.text(" · "+guidance,NamedTextColor.GRAY));
            player.sendMessage(line);
        }
        if (ledger.pendingDonationTx().isPresent()) {
            player.sendMessage(Component.text("  ⚠ 存在待核对捐献事务，等待管理员核对。", NamedTextColor.RED));
        }
        if (defenseGoalOpen && defense == null) {
            player.sendMessage(Component.text("  ⚠ 第 8 章站防共享运行时尚未就绪；请管理员核对 QA 站防开关与 C4 防御关闭状态。",
                    NamedTextColor.YELLOW));
        }
        return true;
    }

    List<String> tabCompleteDonateGoals(String prefix) {
        String pfx = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        Era2C8Engine eng = engine;
        if (eng == null || !isReadyForChapterEight()) return List.of();
        for (C8Goal g : eng.currentlyOpenC8Goals()) {
            if (g.operationKind() != GoalOperation.DELIVER) continue;
            if ("oak_boat".startsWith(pfx)) return List.of("oak_boat");
        }
        return List.of();
    }

    List<String> tabCompleteVerifyNodes() {
        Era2C8Engine eng = engine;
        if (eng == null || !isReadyForChapterEight()) return List.of();
        List<String> out = new ArrayList<>();
        if (ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED)) {
            out.add("p1"); out.add("p1-investigated");
        }
        if (ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_VERIFY_P1_REPAIRING)) {
            out.add("p1"); out.add("p1-repairing");
        }
        if (ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, Era2C8Models.GOAL_VERIFY_P1_SIGNAL_STATION)) {
            out.add("generator");
        }
        return List.copyOf(new java.util.LinkedHashSet<>(out));
    }

    void notifyC8Progress(Player player, C8Result res) {
        if (res == null) return;
        if (res.credited()) {
            if (!res.chapterCompleted()) syncRuntimeFlags();
            if (player != null && plugin instanceof WastelandProgression wp) wp.refreshLandAfterContribution(player);
            if (player != null && player.isOnline()) {
                String suffix = res.delta() > 0 ? " (" + res.newCount() + "/" + res.target() + ")" : "";
                player.sendMessage(Component.text("【第 8 章进度】", NamedTextColor.GREEN)
                        .append(Component.text(playerFacingMessage(res) + suffix, NamedTextColor.WHITE)));
            }
            if (res.chapterCompleted()) {
                TransitionResult tr = requestEraThreeAdvanceIfEligible(player == null ? null : player.getUniqueId());
                boolean requested = tr != null && tr.code() == TransitionOutcomeCode.REQUESTED;
                broadcastC8Completed(requested);
                if (player != null && player.isOnline()) {
                    player.sendMessage(Component.text(requested
                                    ? "【时代推进】已仅请求在下一次安全黎明推进到第三时代；未直接改时代，未开启第 9 章。"
                                    : "【时代推进】请求暂未发出（可能账本繁忙或适配器未接线）；管理员可稍后执行恢复请求。",
                            requested ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
                }
                syncRuntimeFlags();
            }
        } else if (player != null && player.isOnline()) {
            player.sendMessage(Component.text("【第 8 章】" + playerFacingMessage(res), NamedTextColor.YELLOW));
        }
    }

    private void broadcastC8Completed(boolean eraRequested) {
        Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                .append(Component.text("第 8 章「第一条补给航线」已完成！"
                        + (eraRequested
                        ? "已仅请求下一次安全黎明的第三时代推进；"
                        : "第三时代推进请求暂未发出，等待管理员恢复；")
                        + "不自动开启第 9 章，奖励保持未激活。", NamedTextColor.GREEN)));
    }

    // ------------------------------------------------------------------ player-facing text

    static String playerFacingMessage(C8Result res) {
        if (res == null) return "";
        String code = res.code() == null ? "" : res.code();
        if (code.equals("UNCERTAIN_PENDING") || code.equals("COMMIT_FAILED")
                || code.equals("LEDGER_FAULT") || code.equals("RESOLVE_FAILED")) {
            return "交付暂未确认，已保留待管理员核对，请勿重复提交。";
        }
        String msg = res.message() == null ? "" : res.message();
        msg = msg.replaceAll("c8-don-[A-Za-z0-9-]+", "待核对事务")
                .replaceAll("c8:[A-Za-z0-9_.:-]+", "待核对事务")
                .replaceAll(UUID_REGEX, "待核对事务")
                .replace("blockship_not_allowed", "禁止 BlockShips")
                .replace("dismounted_vessel", "已离船")
                .replace("not_in_vessel", "未乘船")
                .replace("not_in_water", "船只不在真实水面")
                .replace("vessel_not_in_water", "船只不在真实水面")
                .replace("boat_swapped", "检测到换船")
                .replace("teleport_or_impossible_jump", "检测到瞬移或异常跳距")
                .replace("left_route_corridor", "偏离航线走廊")
                .replace("route_timeout", "航线超时")
                .replace("outside_voyage_route_scope", "驶出受限航行范围")
                .replace("left_world_or_not_survival", "离开世界或非生存模式")
                .replace("must_leave_finish_zone", "请先离开终点区域")
                .replace("min_checkpoint_interval_not_elapsed", "检查点间隔不足")
                .replace("not_at_start_checkpoint", "尚未到达起点检查点")
                .replace("en_route_to_cp_", "前往下一检查点 ");
        return msg;
    }

    // ------------------------------------------------------------------ Bukkit adapters

    private final class BukkitDonationGateway implements DonationInventoryGateway {
        private final Player player;

        BukkitDonationGateway(Player player) {
            this.player = player;
        }

        @Override
        public int countPlainMaterial(UUID playerUuid, String materialName) {
            if (playerUuid == null || player == null || !playerUuid.equals(player.getUniqueId())) return 0;
            var mat = org.bukkit.Material.matchMaterial(materialName);
            if (mat == null) return 0;
            int total = 0;
            for (ItemStack it : player.getInventory().getStorageContents()) {
                if (it != null && it.getType() == mat && !it.hasItemMeta()) total += it.getAmount();
            }
            return total;
        }

        @Override
        public boolean debitAndSave(UUID playerUuid, String materialName, int amount) throws UncertainDebitException {
            if (playerUuid == null || player == null || !playerUuid.equals(player.getUniqueId())) return false;
            var mat = org.bukkit.Material.matchMaterial(materialName);
            if (mat == null || amount <= 0) return false;
            ItemStack[] inv = player.getInventory().getStorageContents();
            ItemStack[] next = new ItemStack[inv.length];
            int remaining = amount;
            for (int i = 0; i < inv.length; i++) {
                ItemStack it = inv[i];
                if (it == null) continue;
                if (remaining > 0 && it.getType() == mat && !it.hasItemMeta()) {
                    int take = Math.min(remaining, it.getAmount());
                    remaining -= take;
                    if (take < it.getAmount()) {
                        ItemStack clone = it.clone();
                        clone.setAmount(it.getAmount() - take);
                        next[i] = clone;
                    }
                } else {
                    next[i] = it;
                }
            }
            if (remaining != 0) return false;
            try {
                player.getInventory().setStorageContents(next);
                player.saveData();
                return true;
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " uncertain C8 donation debit/saveData failure", ex);
                throw new UncertainDebitException("inventory debit/saveData uncertain", ex);
            }
        }
    }

    private static final class C8LandClaimTerritoryPolicy implements TerritoryPolicy {
        @Override
        public FacilityScope claimScopeAt(String world, int x, int y, int z, UUID player) {
            LandClaimAPI api = LandClaimAPI.getInstance();
            if (api == null) throw new IllegalStateException("LandClaim API unavailable; fail closed");
            ClaimProfile claim = api.getClaimAt(world, x >> 4, z >> 4);
            if (claim == null) return FacilityScope.unclaimed();
            if (api.isOwner(claim, player) || api.isMember(claim, player) || api.isTrusted(claim, player)) {
                String id = claim.getOwnerId() + ":" + (claim.getName() == null ? "" : claim.getName());
                return FacilityScope.ownClaim(id);
            }
            return FacilityScope.foreignClaim();
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        eventAccepting = false;
        routeGoalOpen = false;
        voyageGoalOpen = false;
        defenseGoalOpen = false;
        if (boatSampleTask != null) {
            try { boatSampleTask.cancel(); } catch (RuntimeException ignored) {}
            boatSampleTask = null;
        }
        clearTrackedBoatSessions();
        closeDefenseRuntime();
        engine = null;
        pendingC8Rules = null;
        pendingTerminalNpcUuid = null;
    }
}
