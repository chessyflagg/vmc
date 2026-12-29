package io.wasteland.progression;

import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.sefiraat.networks.NetworkStorage;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.core.networks.energy.EnergyNet;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionSpawnBudget;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era2.Era2C6Evidence.FacilityComponent;
import io.wasteland.progression.era2.Era2C6Evidence.FacilitySnapshot;
import io.wasteland.progression.era2.Era2C7Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C7Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C7Evidence.SiteVisit;
import io.wasteland.progression.era3.Era3C9Evidence.MachineFinishSnapshot;
import io.wasteland.progression.era3.Era3C9Evidence.TeamFacilityRegistration;
import io.wasteland.progression.era3.Era3C9RecipePolicy;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.later.LaterCatalog;
import io.wasteland.progression.later.LaterChapterEngine;
import io.wasteland.progression.later.LaterChapterEngine.LaterResult;
import io.wasteland.progression.later.LaterChapterModels;
import io.wasteland.progression.later.LaterChapterModels.CompiledLater;
import io.wasteland.progression.later.LaterChapterModels.LaterContent;
import io.wasteland.progression.later.LaterChapterModels.LaterGoal;
import io.wasteland.progression.later.LaterChapterModels.LaterRouteGeometry;
import io.wasteland.progression.later.LaterChapterModels.LaterSite;
import io.wasteland.progression.later.LaterChapterModels.LaterTrack;
import io.wasteland.progression.later.LaterCombatPolicy;
import io.wasteland.progression.later.LaterEvidence.NodeSample;
import io.wasteland.progression.later.LaterNativeProofPolicy;
import io.wasteland.progression.later.LaterNativeProofPolicy.NativeRegistration;
import io.wasteland.progression.later.LaterNativeProofRegistry;
import io.wasteland.progression.later.LaterOpenGate;
import io.wasteland.progression.later.LaterOpenGate.OpenProof;
import io.wasteland.progression.later.LaterSeasonPolicy;
import io.wasteland.progression.later.LaterSeasonPolicy.EraAdvanceAction;
import io.wasteland.progression.later.LaterSeasonPolicy.NodeMarkerSpec;
import io.wasteland.progression.later.LaterSeasonPolicy.SiteSpec;
import io.wasteland.progression.later.LaterSeasonPolicy.TeamSpec;
import io.wasteland.progression.season.SeasonActivationContext;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionOutcomeCode;
import io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionResult;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonPluginGate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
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
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Single shared Root-runtime composition for the later chapters C9-C16.
 *
 * <p>One instance reuses the existing {@link SeasonLedger}, the frozen {@link LaterCatalog} content, the
 * generic {@link LaterChapterEngine}, {@link LaterOpenGate}, the exact shared C8 runtime objects
 * ({@link RegionQueryService}/SpawnBalance/DifficultyProfiles/SeasonEraTransitionAdapter) and the single
 * existing {@link LaterCombatRuntimeSupport} instance for C11/C13/C15/C16. It never creates a second
 * ledger, never opens the legacy CampaignLedger, never adds a Boss framework or another daily pool, and
 * never registers a duplicate central teleport/move/join/quit/world-change/vehicle-exit listener.
 *
 * <p>QA and production origins have separate config namespaces and matching frozen content modes.
 * Production requires an open production activation context and explicit default-off later gates.
 * Opening checks registered public/protected fault-free sites without loading them; each onsite action
 * checks only its actual loaded/verified target. Remote delivery never waits for unrelated chunks.
 * Native evidence, single shared services and the context's instance actor policy remain fail-closed.
 */
final class LaterSeasonRuntimeSupport implements AutoCloseable, LaterNativeC9Bridge.Sink,
        LaterNativeWorldBridge.Host {
    static final String LOG_PREFIX = "[P3-Later-Season]";
    static final String CONFIG_QA_LATER_NATIVE = SeasonPluginGate.CONFIG_QA_LATER_NATIVE;
    static final String CONFIG_AUTO_PROGRESS = "qa-later-auto-progress";
    static final String CONFIG_MEDICAL_ENABLED = "qa-later-medical-enabled";
    static final long BOAT_SAMPLE_PERIOD_TICKS = 10L;
    static final long TICK_PERIOD_TICKS = 20L;
    static final String GOAL_C10 = "c10_auto_craft_batch_proof";
    static final String GOAL_C13 = "c13_grid_sustained_load_proof";
    private static final int FACILITY_SCAN_RADIUS = 8;
    private static final int FACILITY_SCAN_DY_MIN = -2;
    private static final int FACILITY_SCAN_DY_MAX = 4;
    private static final int MAX_FACILITY_SCAN_RESULTS = 96;
    private static final long VISIT_WALK_TTL_MS = 30_000L;

    private record SitePoint(int chapterId, String goalId, String refId, double x, double y, double z) {}

    private final JavaPlugin plugin;
    private final SeasonActivationContext activation;
    private final SeasonActorPolicy actorPolicy;
    private final SeasonLedger ledger;
    private final String world;
    private final SeasonC8SharedRuntime shared;
    private final LaterCombatRuntimeSupport combat;
    private final boolean qaAuthorized;
    private final boolean production;
    static final String CONFIG_PRODUCTION_NATIVE = "season-production-later-native";
    private final Map<String, TeamSpec> registeredTeams = new HashMap<>();
    private final Map<String, Long> registeredTeamSince = new HashMap<>();
    private final TerritoryPolicy territory;
    private final LaterNativeSiteBinder binder;
    private final Era3C9RecipePolicy recipePolicy;
    private final boolean autoProgress;
    private final boolean medicalConfigured;
    private final LaterNativeProofRegistry proofRegistry = new LaterNativeProofRegistry();
    private final Map<Integer, LaterChapterEngine> engines = new HashMap<>();
    private final Map<Integer, FrozenChapterRules> pendingRules = new HashMap<>();
    private final Set<Integer> compileBlocked = new HashSet<>();

    private BukkitTask tickTask;
    private BukkitTask boatSampleTask;
    private LaterNativeC9Bridge c9Bridge;
    private LaterNativeWorldBridge worldBridge;
    private volatile boolean closed;
    private volatile boolean runtimeFault;
    private volatile LaterChapterEngine engine9;

    private LaterNativeNetworkProofAdapter c10Adapter;
    private LaterNativeEnergyGridProofAdapter c13Adapter;
    private boolean c10Attempted, c13Attempted;
    private String c10Blocked = "", c13Blocked = "";
    private String c10SubmittedToken = "", c13SubmittedToken = "";
    private String progressBlockedReason = "";
    private String lastOpenAttemptKey = "";
    private boolean finaleAnnounced;

    // Cached main-thread flags (refreshed at 1 Hz and read by the narrow listeners / central hooks).
    private volatile boolean nodeInteractionActive, medicalActive, hybridKillGoalOpen, visitOrNodeTracking;
    private volatile int medicalChapter = -1;
    private volatile String medicalGoalId = "";
    private volatile boolean boatRouteOpen, boatVoyageOpen;
    private String boatBlockedReason = "";
    private volatile boolean c9TeamOrderOpen;
    private volatile Map<String, TeamSpec> c9AcceptedFacilities = Map.of();
    private record RegisteredFinish(MachineFinishSnapshot snapshot, TeamSpec registration) {}
    private final java.util.concurrent.ArrayBlockingQueue<RegisteredFinish> c9Finishes =
            new java.util.concurrent.ArrayBlockingQueue<>(128);
    private volatile List<SitePoint> trackedVisitSites = List.of();

    // Simple main-thread arrival / natural-walk guards (teleport, reconnect and world change are guarded).
    private final Set<UUID> arrivalGuarded = new HashSet<>();
    private final Map<UUID, Long> walkObservedAt = new HashMap<>();
    private final Set<UUID> trackedBoatPlayers = new HashSet<>();
    private final Map<UUID, String> lastBoatProgress = new HashMap<>();

    /** Production overload: authorization is derived from the context and independent default-off config. */
    LaterSeasonRuntimeSupport(JavaPlugin plugin, SeasonActivationContext activation, SeasonLedger ledger,
                              String world, SeasonC8SharedRuntime shared, LaterCombatRuntimeSupport combat) {
        this(plugin, activation, ledger, world, shared, combat, false);
    }

    LaterSeasonRuntimeSupport(JavaPlugin plugin, SeasonActivationContext activation, SeasonLedger ledger,
                              String world, SeasonC8SharedRuntime shared, LaterCombatRuntimeSupport combat,
                              boolean qaAuthorized) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.activation = Objects.requireNonNull(activation, "activation");
        this.production = activation.isProduction();
        if (!activation.isOpen() || (production
                ? !plugin.getConfig().getBoolean(CONFIG_PRODUCTION_NATIVE, false)
                : !activation.isQa() || !qaAuthorized)) {
            throw new IllegalStateException("later activation gate closed");
        }
        this.actorPolicy = Objects.requireNonNull(activation.actorPolicy(), "actorPolicy");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        if (activation.seasonLedger().orElse(null) != ledger) {
            throw new IllegalStateException("later runtime must reuse the exact activation ledger");
        }
        this.world = world == null ? "" : world.trim();
        if (!LaterChapterModels.REQUIRED_WORLD.equals(this.world)) {
            throw new IllegalStateException("later runtime requires world=wasteland");
        }
        this.shared = Objects.requireNonNull(shared, "shared");
        this.combat = Objects.requireNonNull(combat, "combat");
        if (combat.ledger() != ledger || combat.sharedRuntime() != shared || combat.actorPolicy() != actorPolicy
                || combat.isProduction() != production || (production && combat.activationContext() != activation)) {
            throw new IllegalStateException("later runtime must reuse the exact LaterCombatRuntimeSupport ledger");
        }
        this.qaAuthorized = !production && qaAuthorized;
        if (shared.regionQuery() == null || shared.spawnBudget() == null
                || shared.difficultyProfiles() == null || shared.eraTransitionAdapter() == null) {
            throw new IllegalStateException("later runtime requires the exact shared C4/C8 runtime objects");
        }
        try {
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != shared.spawnBudget() || registeredRegions != shared.regionQuery()) {
                throw new IllegalStateException("shared spawn/region are not the registered singleton services");
            }
        } catch (RuntimeException | LinkageError ex) {
            throw new IllegalStateException("later runtime shared service identity check failed", ex);
        }
        this.territory = new LaterLandClaimTerritoryPolicy();
        this.binder = new LaterNativeSiteBinder(plugin, shared, production);
        var physicalMap=new java.util.HashMap<String,String>();binder.sites().forEach((key,value)->physicalMap.put(key,value.regionId()));combat.bindPhysicalRegions(physicalMap);
        this.recipePolicy = binder.recipePolicy();
        this.autoProgress = plugin.getConfig().getBoolean(LaterSeasonPolicy.configKey(CONFIG_AUTO_PROGRESS, production), !production);
        this.medicalConfigured = plugin.getConfig().getBoolean(LaterSeasonPolicy.configKey(CONFIG_MEDICAL_ENABLED, production), false);

        ensureTrackedEngines();
        this.worldBridge = new LaterNativeWorldBridge(plugin, this, this.world);
        this.c9Bridge = new LaterNativeC9Bridge(plugin, this);
        try {
            this.tickTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tickSafely,
                    TICK_PERIOD_TICKS, TICK_PERIOD_TICKS);
        } catch (RuntimeException | LinkageError ex) {
            close();
            throw new IllegalStateException("later tick task unavailable; runtime not started", ex);
        }
        plugin.getLogger().info(LOG_PREFIX + " runtime ready: one shared C9-C16 runtime, autoProgress=" + autoProgress
                + " medical=" + (medicalConfigured && xApocalypseInfectionLive())
                + " siteBindings=" + binder.sites().size() + " nodeMarkers=" + binder.nodeMarkers().size()
                + " c10Window=" + (binder.c10Registration() != null)
                + " c13Window=" + (binder.c13Registration() != null)
                + " combatSameInstance=true ledgerSameInstance=true");
    }

    // ------------------------------------------------------------------ engine initialization / shared helpers

    private boolean xApocalypseInfectionLive() {
        try {
            var xaPlugin = plugin.getServer().getPluginManager().getPlugin("xApocalypse");
            return xaPlugin instanceof com.deleted.xapocalypse.xApocalypse x && x.isEnabled()
                    && x.getInfectionManager() != null;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private void ensureTrackedEngines() {
        for (int ch = LaterChapterModels.MIN_CHAPTER_ID; ch <= LaterChapterModels.MAX_CHAPTER_ID; ch++) {
            if (ledger.frozenRules(ch).isPresent() && !engines.containsKey(ch)) initEngineFor(ch);
        }
    }

    private LaterChapterEngine initEngineFor(int chapterId) {
        LaterChapterEngine existing = engines.get(chapterId);
        if (existing != null) return existing;
        FrozenChapterRules rules = ledger.frozenRules(chapterId).orElse(null);
        if (rules == null) return null;
        try {
            LaterContent content = LaterCatalog.decodeFrozenRules(rules);
            if (!openProof(chapterId).acceptsMode(content.mode())) throw new IllegalStateException("activation/content mode mismatch");
            binder.verifyFrozenContent(content);
            boolean medical = (chapterId == 12 || chapterId == 14) && medicalConfigured && xApocalypseInfectionLive();
            LaterChapterEngine built = new LaterChapterEngine(ledger, chapterId, territory, recipePolicy, medical);
            built.bindActorPolicy(actorPolicy);
            if (!combat.registerEngine(chapterId, built)) {
                progressBlockedReason = "ENGINE_SHARE_REFUSED_C" + chapterId;
                return null;
            }
            engines.put(chapterId, built);
            if (chapterId == 9) engine9 = built;
            return built;
        } catch (RuntimeException | LinkageError ex) {
            progressBlockedReason = "ENGINE_INIT_FAILED_C" + chapterId + "_" + ex.getClass().getSimpleName();
            return null;
        }
    }

    private LaterChapterEngine engineOrNull(int chapterId) {
        return engines.get(chapterId);
    }

    private boolean nativeDifficultyHealthy(int era) {
        try {
            DifficultyProfiles difficulty = shared.difficultyProfiles();
            SpawnBalance budget = shared.spawnBudget();
            if (difficulty == null || budget == null) return false;
            return difficulty.matches(era) && budget.era() == era && budget.runtimeMatches(era)
                    && ledger.currentEra() == era && ledger.currentDifficulty() == era;
        } catch (Exception | LinkageError ex) {
            return false;
        }
    }

    private boolean noActiveLease() {
        try {
            return shared.spawnBudget().activeLease().isEmpty();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean environmentSafe(boolean allowRequestedTransition) {
        try {
            if (closed || runtimeFault || shared == null) return false;
            if (ledger.fault().isPresent() || ledger.isPaused()
                    || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
                return false;
            }
            if (!allowRequestedTransition && ledger.eraTransitionState() != EraTransitionState.NONE) return false;
            DifficultyProfiles difficulty = shared.difficultyProfiles();
            if (difficulty == null || !difficulty.noBloodMoon() || plugin.getServer().getTPS()[0] < 18.5) {
                return false;
            }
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

    private boolean safeDawnForTransition() {
        World w = Bukkit.getWorld(world);
        return w != null && w.getTime() < 1000L && environmentSafe(true);
    }

    private OpenProof openProof(int chapterId) {
        int era = LaterChapterModels.eraOf(chapterId);
        boolean nativeOk = nativeDifficultyHealthy(era);
        return new OpenProof(Bukkit.isPrimaryThread(), qaAuthorized, nativeOk,
                ledger.currentEra(), ledger.currentDifficulty(),
                nativeOk ? "shared native runtime verified era=" + era
                        : "native era difficulty/shared runtime unavailable or mismatched", production && activation.isOpen());
    }

    /** Global activation/era/ledger health only. Onsite methods must separately verify their target. */
    private boolean chapterHealthy(int chapterId) {
        try {
            LaterChapterEngine eng = engines.get(chapterId);
            if (!Bukkit.isPrimaryThread() || closed || runtimeFault || eng == null || !ledger.isChapterOpen(chapterId)) return false;
            int era = LaterChapterModels.eraOf(chapterId);
            if (!nativeDifficultyHealthy(era)) return false;
            if (ledger.fault().isPresent() || ledger.isPaused()
                    || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()
                    || ledger.eraTransitionState() != EraTransitionState.NONE) return false;
            return activation.isOpen(); // remote deliveries never depend on unrelated sites
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean actorEligiblePlayer(Player player) {
        return activation.isOpen() && player != null && player.hasPermission("wasteland.later")
                && LaterSeasonPolicy.actorEligible(actorPolicy, player.getUniqueId(),
                player.isOp(), player.isOnline(), player.isDead(), player.getGameMode() == GameMode.SURVIVAL,
                player.getWorld() == null ? "" : player.getWorld().getName(), world);
    }

    private LaterChapterEngine openLaterChapterEngine() {
        for (int ch = LaterChapterModels.MIN_CHAPTER_ID; ch <= LaterChapterModels.MAX_CHAPTER_ID; ch++) {
            if (ledger.isChapterOpen(ch) && engines.containsKey(ch)) return engines.get(ch);
        }
        return null;
    }

    private List<LaterChapterEngine> openLaterEngines() {
        List<LaterChapterEngine> out = new ArrayList<>();
        for (int ch = LaterChapterModels.MIN_CHAPTER_ID; ch <= LaterChapterModels.MAX_CHAPTER_ID; ch++) {
            if (ledger.isChapterOpen(ch) && engines.containsKey(ch)) out.add(engines.get(ch));
        }
        return out;
    }

    // ------------------------------------------------------------------ 1 Hz tick / cached flags

    private void tickSafely() {
        if (closed) return;
        try {
            tick();
        } catch (RuntimeException | LinkageError ex) {
            runtimeFault = true;
            plugin.getLogger().log(Level.WARNING, LOG_PREFIX + " tick isolated failure; new later actions blocked", ex);
            clearCachedFlags();
        }
    }

    private void tick() {
        if (closed || runtimeFault) return;
        if (!activation.isOpen()) { close(); return; }
        if (!Bukkit.isPrimaryThread()) {
            runtimeFault = true;
            clearCachedFlags();
            return;
        }
        ensureTrackedEngines();
        pruneTeamRegistrations();
        syncRuntimeFlags();
        processC9TeamOrders();
        syncWindowAdapters();
        submitCompletedWindowProofs();
        syncBoatSampler();
        syncAutoProgress();
        if (!finaleAnnounced && ledger.isChapterCompleted(LaterChapterModels.MAX_CHAPTER_ID)) {
            finaleAnnounced = true;
            String line = "【世界主线】第 16 章「黎明计划」终章已真实完成；不新增第五时代/第五难度，奖励按既有账本规则处理。";
            plugin.getLogger().info(LOG_PREFIX + " " + line);
            Bukkit.broadcast(Component.text(line, NamedTextColor.GOLD));
        }
    }

    private void clearCachedFlags() {
        nodeInteractionActive = false;
        medicalActive = false;
        medicalChapter = -1;
        medicalGoalId = "";
        hybridKillGoalOpen = false;
        visitOrNodeTracking = false;
        boatRouteOpen = false;
        boatVoyageOpen = false;
        c9TeamOrderOpen = false;
        c9AcceptedFacilities = Map.of();
        trackedVisitSites = List.of();
    }

    private void syncRuntimeFlags() {
        clearCachedFlags();
        if (closed || runtimeFault) return;
        List<SitePoint> sites = new ArrayList<>();
        Map<String, TeamSpec> facilities = new HashMap<>();
        for (int ch = LaterChapterModels.MIN_CHAPTER_ID; ch <= LaterChapterModels.MAX_CHAPTER_ID; ch++) {
            LaterChapterEngine eng = engines.get(ch);
            if (eng == null || !ledger.isChapterOpen(ch) || !chapterHealthy(ch)) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                switch (g.operationKind()) {
                    case MULTI_NODE_SAMPLE_VERIFY, FIELD_NODE_VISIT -> {
                        visitOrNodeTracking = true;
                        if (g.operationKind() == OperationKind.MULTI_NODE_SAMPLE_VERIFY) nodeInteractionActive = true;
                        for (String ref : g.siteRefs()) {
                            LaterSite s = eng.site(ref);
                            if (s != null && world.equals(s.worldName())) {
                                sites.add(new SitePoint(ch, g.goalId(), ref, s.x(), s.y(), s.z()));
                            }
                        }
                    }
                    case ADAPTER_ONE_OF_GROUP -> {
                        if (ch == 12 || ch == 14) {
                            hybridKillGoalOpen = true;
                            if (eng.isMedicalNativeEnabled() && xApocalypseInfectionLive()
                                    && !ledger.isChapterOpen(7) && !medicalActive) {
                                medicalActive = true;
                                medicalChapter = ch;
                                medicalGoalId = g.goalId();
                            }
                        }
                    }
                    case BOAT_ROUTE_RUN -> {
                        if (ch == 12) boatRouteOpen = true;
                    }
                    case VOYAGE_WATER_CHUNKS -> {
                        if (ch == 12) boatVoyageOpen = true;
                    }
                    case TEAM_PRODUCTION_ORDER -> {
                        if (ch == 9) {
                            c9TeamOrderOpen = true;
                            TeamSpec spec = registeredTeams.get(g.goalId());
                            if (spec != null && spec.machineId().equals(g.slimefunMachineId())
                                    && buildC9TeamRegistrations(eng).containsKey(spec.world() + ":" + spec.x() + ":" + spec.y() + ":" + spec.z())) {
                                facilities.put(spec.world() + ":" + spec.x() + ":" + spec.y() + ":" + spec.z()
                                        + ":" + spec.machineId(), spec);
                            }
                        }
                    }
                    default -> { }
                }
            }
        }
        trackedVisitSites = List.copyOf(sites);
        c9AcceptedFacilities = Map.copyOf(facilities);
    }

    // ------------------------------------------------------------------ C10 / C13 local native window adapters

    private void syncWindowAdapters() {
        syncC10Window();
        syncC13Window();
    }

    private void syncC10Window() {
        LaterChapterEngine eng = engines.get(10);
        boolean open = !closed && !runtimeFault && eng != null && ledger.isChapterOpen(10)
                && ledger.isGoalOpen(10, GOAL_C10);
        if (!open) {
            closeC10();
            c10Attempted = false;
            c10Blocked = "";
            return;
        }
        if (c10Adapter != null || c10Attempted) return;
        if (!chapterHealthy(10)) return; // retry when live site/protection/NPC check is healthy
        c10Attempted = true;
        NativeRegistration reg = binder.c10Registration();
        if (reg == null) {
            c10Blocked = "C10_WINDOW_REGISTRATION_MISSING";
            return;
        }
        LaterGoal goal = eng.goalsById().get(GOAL_C10);
        if (goal == null || !goal.goalId().equals(reg.goalId())
                || !goal.siteRefs().equals(List.of(reg.siteRefId()))) {
            c10Blocked = "C10_WINDOW_GOAL_MISMATCH";
            return;
        }
        try {
            LaterNativeNetworkProofAdapter adapter =
                    new LaterNativeNetworkProofAdapter(plugin, proofRegistry, reg, actorPolicy,
                            id -> windowOwnerEligible(10, reg, id));
            try {
                eng.bindNetworkIoBatchAuthority(adapter);
            } catch (RuntimeException ex) {
                adapter.close();
                c10Blocked = "C10_WINDOW_AUTHORITY_BIND_REFUSED";
                return;
            }
            c10Adapter = adapter;
            c10SubmittedToken = "";
            c10Blocked = "";
            plugin.getLogger().info(LOG_PREFIX + " C10 read-only native window adapter ready (local compiled adapter)");
        } catch (RuntimeException | LinkageError ex) {
            c10Blocked = "C10_WINDOW_INIT_FAILED_" + ex.getClass().getSimpleName();
            plugin.getLogger().warning(LOG_PREFIX + " C10 window adapter blocked: " + c10Blocked);
        }
    }

    private void syncC13Window() {
        LaterChapterEngine eng = engines.get(13);
        boolean open = !closed && !runtimeFault && eng != null && ledger.isChapterOpen(13)
                && ledger.isGoalOpen(13, GOAL_C13);
        if (!open) {
            closeC13();
            c13Attempted = false;
            c13Blocked = "";
            return;
        }
        if (c13Adapter != null || c13Attempted) return;
        if (!chapterHealthy(13)) return;
        c13Attempted = true;
        NativeRegistration reg = binder.c13Registration();
        if (reg == null) {
            c13Blocked = "C13_WINDOW_REGISTRATION_MISSING";
            return;
        }
        LaterGoal goal = eng.goalsById().get(GOAL_C13);
        if (goal == null || !goal.goalId().equals(reg.goalId())
                || !goal.siteRefs().equals(List.of(reg.siteRefId()))) {
            c13Blocked = "C13_WINDOW_GOAL_MISMATCH";
            return;
        }
        try {
            LaterNativeEnergyGridProofAdapter adapter =
                    new LaterNativeEnergyGridProofAdapter(plugin, proofRegistry, reg, actorPolicy,
                            id -> windowOwnerEligible(13, reg, id));
            try {
                eng.bindEnergyGridLoadAuthority(adapter);
            } catch (RuntimeException ex) {
                adapter.close();
                c13Blocked = "C13_WINDOW_AUTHORITY_BIND_REFUSED";
                return;
            }
            c13Adapter = adapter;
            c13SubmittedToken = "";
            c13Blocked = "";
            plugin.getLogger().info(LOG_PREFIX + " C13 read-only native window adapter ready (local compiled adapter)");
        } catch (RuntimeException | LinkageError ex) {
            c13Blocked = "C13_WINDOW_INIT_FAILED_" + ex.getClass().getSimpleName();
            plugin.getLogger().warning(LOG_PREFIX + " C13 window adapter blocked: " + c13Blocked);
        }
    }

    private void closeC10() {
        LaterNativeNetworkProofAdapter a = c10Adapter;
        c10Adapter = null;
        if (a != null) {
            try { a.close(); } catch (RuntimeException | LinkageError ignored) { }
        }
    }

    private void closeC13() {
        LaterNativeEnergyGridProofAdapter a = c13Adapter;
        c13Adapter = null;
        if (a != null) {
            try { a.close(); } catch (RuntimeException | LinkageError ignored) { }
        }
    }

    private void submitCompletedWindowProofs() {
        if (c10Adapter != null) {
            LaterChapterEngine eng = engines.get(10);
            if (eng != null && ledger.isChapterOpen(10) && ledger.isGoalOpen(10, GOAL_C10)) {
                var proof = c10Adapter.completedProof();
                if (proof != null && !proof.eventToken().equals(c10SubmittedToken)) {
                    NativeRegistration reg = binder.c10Registration();
                    UUID owner = c10Adapter.windowOwner();
                    if (!windowOwnerEligible(10, reg, owner)) {
                        c10Adapter.invalidateWindow();
                        c10Blocked = "C10_OWNER_NOT_ELIGIBLE_ONLINE_SURVIVAL_NON_OP";
                    } else if (ledger.fault().isEmpty() && !ledger.isPaused()
                            && ledger.pendingDonationTx().isEmpty() && ledger.pendingHybridMedicalTx().isEmpty()
                            && ledger.eraTransitionState() == EraTransitionState.NONE && chapterHealthy(10)) {
                        c10SubmittedToken = proof.eventToken();
                        LaterResult res = eng.onNetworkIoBatchProof(owner, GOAL_C10, proof, openProof(10));
                        plugin.getLogger().info(LOG_PREFIX + " C10 window submit result=" + codeOf(res)
                                + " credited=" + (res != null && res.credited()));
                        c10Blocked = res != null && res.credited() ? "" : "C10_SUBMIT_" + codeOf(res);
                        notifyOwner(owner, "【后段·自动化网络】", res);
                        c10Adapter.discardCompleted();
                    }
                }
            }
        }
        if (c13Adapter != null) {
            LaterChapterEngine eng = engines.get(13);
            if (eng != null && ledger.isChapterOpen(13) && ledger.isGoalOpen(13, GOAL_C13)) {
                var proof = c13Adapter.completedProof();
                if (proof != null && !proof.eventToken().equals(c13SubmittedToken)) {
                    NativeRegistration reg = binder.c13Registration();
                    UUID owner = c13Adapter.windowOwner();
                    if (!windowOwnerEligible(13, reg, owner)) {
                        c13Adapter.invalidateWindow();
                        c13Blocked = "C13_OWNER_NOT_ELIGIBLE_ONLINE_SURVIVAL_NON_OP";
                    } else if (ledger.fault().isEmpty() && !ledger.isPaused()
                            && ledger.pendingDonationTx().isEmpty() && ledger.pendingHybridMedicalTx().isEmpty()
                            && ledger.eraTransitionState() == EraTransitionState.NONE && chapterHealthy(13)) {
                        c13SubmittedToken = proof.eventToken();
                        LaterResult res = eng.onEnergyGridLoadProof(owner, GOAL_C13, proof, openProof(13));
                        plugin.getLogger().info(LOG_PREFIX + " C13 window submit result=" + codeOf(res)
                                + " credited=" + (res != null && res.credited()));
                        c13Blocked = res != null && res.credited() ? "" : "C13_SUBMIT_" + codeOf(res);
                        notifyOwner(owner, "【后段·废土电网】", res);
                        c13Adapter.discardCompleted();
                    }
                }
            }
        }
    }

    private boolean windowOwnerEligible(int chapter, NativeRegistration reg, UUID ownerId) {
        if (!Bukkit.isPrimaryThread() || reg == null || ownerId == null || !chapterHealthy(chapter)
                || !ledger.isGoalOpen(chapter, reg.goalId())) return false;
        Player owner = Bukkit.getPlayer(ownerId);
        if (!actorEligiblePlayer(owner)) return false;
        LaterSite site = engines.get(chapter).site(reg.siteRefId());
        if (!binder.targetLive(site) || distSq(owner.getLocation().getX(), owner.getLocation().getY(),
                owner.getLocation().getZ(), site.x(), site.y(), site.z())
                > LaterChapterEngine.SITE_VISIT_RADIUS * LaterChapterEngine.SITE_VISIT_RADIUS) return false;
        FacilityScope scope = null;
        World w = Bukkit.getWorld(world);
        if (w == null) return false;
        for (var c : reg.components()) {
            if (!inHubZone(site, c.x(), c.y(), c.z()) || c.y() < w.getMinHeight() || c.y() >= w.getMaxHeight()
                    || !w.isChunkLoaded(c.x() >> 4, c.z() >> 4)
                    || !shared.regionQuery().isProtectedCoreChunk(world, c.x() >> 4, c.z() >> 4)) return false;
            if (scope == null) scope = resolveScope(ownerId, c.x(), c.y(), c.z(), reg.siteRefId());
            if (scope == null || !scopeMatches(scope, c.x(), c.y(), c.z(), ownerId)
                    || !actualSlimefunMachineMatches(w.getBlockAt(c.x(), c.y(), c.z()), c.slimefunId())) return false;
        }
        return scope != null;
    }

    private void notifyOwner(UUID ownerId, String prefix, LaterResult res) {
        if (ownerId == null || res == null) return;
        Player p = Bukkit.getPlayer(ownerId);
        if (p != null && p.isOnline()) {
            p.sendMessage(Component.text(prefix, NamedTextColor.GOLD)
                    .append(Component.text(res.message(), NamedTextColor.WHITE)));
        }
    }

    // ------------------------------------------------------------------ automatic mainline progression

    private UUID eraApplicant() {
        if (production) {
            return Bukkit.getOnlinePlayers().stream().filter(this::actorEligiblePlayer)
                    .map(Player::getUniqueId).sorted(java.util.Comparator.comparing(UUID::toString)).findFirst().orElse(null);
        }
        for (UUID id : SeasonPluginGate.QA_MUTATION_WHITELIST.stream()
                .sorted(java.util.Comparator.comparing(UUID::toString)).toList()) {
            return id;
        }
        return null;
    }

    private void syncAutoProgress() {
        if (!autoProgress || closed || runtimeFault || !activation.isOpen()) return;
        if (ledger.fault().isPresent() || ledger.isPaused()
                || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) return;
        boolean finalDone = ledger.isChapterCompleted(LaterChapterModels.MAX_CHAPTER_ID);
        int era = ledger.currentEra();
        EraTransitionState state = ledger.eraTransitionState();
        boolean lease = !noActiveLease();
        EraAdvanceAction action = LaterSeasonPolicy.eraAdvanceAction(era, ledger.isEraReadyToAdvance(),
                state, safeDawnForTransition(), lease, finalDone);
        if (action == EraAdvanceAction.FINAL_ERA_NO_ADVANCE) return;
        if (action == EraAdvanceAction.APPLY) {
            TransitionResult r = shared.eraTransitionAdapter().executeApplyAndConfirm(era);
            plugin.getLogger().info(LOG_PREFIX + " era apply " + r.code() + " era=" + r.currentEra()
                    + " difficulty=" + r.effectiveDifficulty());
            if (r.code() == TransitionOutcomeCode.NEEDS_RECONCILIATION) {
                progressBlockedReason = "ERA_RECONCILIATION_REQUIRED";
                runtimeFault = true;
                clearCachedFlags();
                return;
            }
            return;
        }
        if (action == EraAdvanceAction.REQUEST) {
            UUID applicant = eraApplicant();
            if (applicant != null) {
                TransitionResult r = shared.eraTransitionAdapter().requestAdvance(applicant);
                plugin.getLogger().info(LOG_PREFIX + " era request " + r.code() + " era=" + r.currentEra());
            }
            return;
        }
        if (state != EraTransitionState.NONE) return;
        int next = ledger.nextChapterToOpen();
        if (next >= LaterChapterModels.MIN_CHAPTER_ID && next <= LaterChapterModels.MAX_CHAPTER_ID) {
            tryAutoOpenChapter(next);
        }
    }

    private void tryAutoOpenChapter(int chapterId) {
        String key = "AUTO:" + chapterId + ":" + ledger.currentEra() + ":" + ledger.currentDifficulty();
        LaterOpenGate.Decision d = openChapterInternal(chapterId, key);
        if (d == null) return;
    }

    /** Shared explicit/auto opening gate; always goes through {@link LaterOpenGate#tryOpen}. */
    private LaterOpenGate.Decision openChapterInternal(int chapterId, String attemptKey) {
        if (!Bukkit.isPrimaryThread() || closed || runtimeFault || !activation.isOpen()) {
            return LaterOpenGate.Decision.denied("RUNTIME_UNAVAILABLE", "后段运行时不可用，拒绝开启章节。");
        }
        if (chapterId < LaterChapterModels.MIN_CHAPTER_ID || chapterId > LaterChapterModels.MAX_CHAPTER_ID) {
            return LaterOpenGate.Decision.denied("INVALID_CHAPTER", "仅 C9-C16 章节可由本运行时开启。");
        }
        if (ledger.frozenRules(chapterId).isPresent()) {
            return LaterOpenGate.Decision.denied("ALREADY_TRACKED", "第 " + chapterId + " 章已冻结/开放，不重复开启。");
        }
        FrozenChapterRules rules = pendingRules.get(chapterId);
        if (rules == null) {
            ensurePendingRules(chapterId);
            rules = pendingRules.get(chapterId);
        }
        if (rules == null) {
            progressBlockedReason = "C" + chapterId + "_CANONICAL_PENDING_MISSING";
            return laterAttemptDenied(attemptKey, "C" + chapterId + "_NOT_CONFIGURED",
                    "第 " + chapterId + " 章冻结规则尚未从显式配置成功编译，拒绝开启。");
        }
        try {
            LaterContent content = LaterCatalog.decodeFrozenRules(rules);
            binder.verifyContentRegistered(content);
        } catch (RuntimeException ex) {
            progressBlockedReason = "C" + chapterId + "_LIVE_SITE_OR_CONTENT_NOT_READY";
            return laterAttemptDenied(attemptKey, "C" + chapterId + "_SITE_OR_CONTENT_UNVERIFIED",
                    "第 " + chapterId + " 章站点/内容实时核验失败：" + ex.getMessage());
        }
        int era = LaterChapterModels.eraOf(chapterId);
        boolean nativeOk = nativeDifficultyHealthy(era);
        boolean prior = ledger.isChapterCompleted(chapterId - 1);
        if (!LaterSeasonPolicy.chapterOpenAllowed(era, ledger.currentEra(), ledger.currentDifficulty(), nativeOk, prior)) {
            progressBlockedReason = "C" + chapterId + "_ERA_OR_PRIOR_NOT_READY";
            return laterAttemptDenied(attemptKey, "C" + chapterId + "_ERA_OR_PRIOR_NOT_READY",
                    "第 " + chapterId + " 章需要 era=" + era + " 真实难度、已完成前置章与安全环境。");
        }
        LaterOpenGate.Decision decision = LaterOpenGate.tryOpen(ledger, rules, openProof(chapterId));
        plugin.getLogger().info(LOG_PREFIX + " open C" + chapterId + " decision " + decision.code()
                + ": " + decision.message());
        if (!decision.opened()) {
            progressBlockedReason = "C" + chapterId + "_" + decision.code();
            return decision;
        }
        pendingRules.remove(chapterId);
        compileBlocked.remove(chapterId);
        progressBlockedReason = "";
        lastOpenAttemptKey = "";
        LaterChapterEngine eng = initEngineFor(chapterId);
        if (eng == null) {
            runtimeFault = true;
            clearCachedFlags();
            return LaterOpenGate.Decision.denied("ENGINE_INIT_FAILED",
                    "第 " + chapterId + " 章已写入账本但共享引擎初始化失败，已停止后续自动写入。");
        }
        plugin.getLogger().info(LOG_PREFIX + " C" + chapterId + " opened by shared later runtime; same ledger,"
                + " frozen pipeline frozen by LaterCatalog; no reward pool activated.");
        return decision;
    }

    private LaterOpenGate.Decision laterAttemptDenied(String key, String code, String message) {
        if (!Objects.equals(key, lastOpenAttemptKey)) {
            lastOpenAttemptKey = key;
            plugin.getLogger().info(LOG_PREFIX + " open blocked " + code + ": " + message);
        }
        return LaterOpenGate.Decision.denied(code, message);
    }

    private void ensurePendingRules(int chapterId) {
        if (pendingRules.containsKey(chapterId) || compileBlocked.contains(chapterId)) return;
        Path source = binder.sourceJsonFor(chapterId);
        if (!Files.isRegularFile(source)) {
            compileBlocked.add(chapterId);
            progressBlockedReason = "C" + chapterId + "_CANONICAL_SOURCE_MISSING";
            return;
        }
        try {
            var fixture = binder.fixtureForSource(chapterId, source);
            CompiledLater compiled = production
                    ? LaterCatalog.compileProduction(chapterId, source, binder.fullSeasonJson(), ledger.activeSeasonId(), fixture)
                    : LaterCatalog.compile(chapterId, source, binder.fullSeasonJson(), ledger.activeSeasonId(), fixture);
            pendingRules.put(chapterId, compiled.frozenRules());
        } catch (RuntimeException ex) {
            compileBlocked.add(chapterId);
            progressBlockedReason = "C" + chapterId + "_CANONICAL_COMPILE_REFUSED";
            plugin.getLogger().warning(LOG_PREFIX + " C" + chapterId + " pending compile refused: " + ex.getMessage());
        }
    }

    List<String> handleConsoleOpenCommand(int chapterId) {
        LaterOpenGate.Decision d = openChapterInternal(chapterId, "CONSOLE:" + chapterId);
        return List.of(LOG_PREFIX + " " + d.code() + " " + d.message());
    }

    // ------------------------------------------------------------------ C9 real team production bridge sink

    @Override
    public boolean acceptsAsyncC9Facility(String worldName, int x, int y, int z, String machineId) {
        if (closed || runtimeFault || !c9TeamOrderOpen) return false;
        return c9AcceptedFacilities.containsKey(worldName + ":" + x + ":" + y + ":" + z + ":" + machineId);
    }

    @Override
    public boolean acceptAsyncC9Snapshot(MachineFinishSnapshot snapshot) {
        if (closed || runtimeFault || !c9TeamOrderOpen) return false;
        if (snapshot == null) return false;
        TeamSpec spec = c9AcceptedFacilities.get(snapshot.facilityCoordKey() + ":" + snapshot.machineSlimefunId());
        return spec != null && c9Finishes.offer(new RegisteredFinish(snapshot, spec));
    }

    private void processC9TeamOrders() {
        LaterChapterEngine eng = engines.get(9);
        if (eng == null || closed || runtimeFault || !ledger.isChapterOpen(9) || !c9TeamOrderOpen) {
            c9Finishes.clear();
            return;
        }
        if (!chapterHealthy(9)) { c9Finishes.clear(); return; }
        Map<String, TeamFacilityRegistration> regs = buildC9TeamRegistrations(eng);
        List<LaterResult> results = new ArrayList<>();
        RegisteredFinish finish;
        while ((finish = c9Finishes.poll()) != null) {
            TeamSpec spec = finish.registration();
            if (!LaterSeasonPolicy.registeredFinishCurrent(registeredTeams.get(spec.goalId()) == spec,
                    registeredTeamSince.getOrDefault(spec.goalId(), Long.MAX_VALUE),
                    finish.snapshot().observedEpochMs(), System.currentTimeMillis())) continue;
            TeamFacilityRegistration reg = regs.get(finish.snapshot().facilityCoordKey());
            if (reg != null) results.add(eng.onTeamProductionSnapshot(finish.snapshot(), reg, openProof(9)));
        }
        for (LaterResult r : results) {
            if (r != null && r.credited()) {
                plugin.getLogger().info(LOG_PREFIX + " C9 team production credited goal=" + r.goalId()
                        + " count=" + r.newCount() + "/" + r.target());
                notifyTeam(regs, r);
            } else if (r != null) {
                plugin.getLogger().fine(LOG_PREFIX + " C9 team production blocked: " + r.code());
            }
        }
    }

    private Map<String, TeamFacilityRegistration> buildC9TeamRegistrations(LaterChapterEngine eng) {
        Map<String, TeamFacilityRegistration> out = new HashMap<>();
        LaterSite hub = eng.site(LaterChapterModels.HUB_SITE_ID);
        if (!binder.targetLive(hub)) return out;
        for (LaterGoal g : eng.currentlyOpenGoals()) {
            if (g.operationKind() != OperationKind.TEAM_PRODUCTION_ORDER) continue;
            TeamSpec spec = registeredTeams.get(g.goalId());
            if (spec == null || g.slimefunMachineId() == null
                    || !g.slimefunMachineId().equals(spec.machineId())) continue;
            if (!world.equals(spec.world()) || spec.members().size() > LaterChapterEngine.MAX_TEAM_MEMBERS) continue;
            if (!spec.members().contains(spec.representative())) continue;
            if (!actorPolicy.allowsSharedContributionIdentity(spec.representative())) continue;
            boolean membersAllowed = true;
            for (UUID member : spec.members()) {
                if (!actorPolicy.allowsSharedContributionIdentity(member)) { membersAllowed = false; break; }
            }
            if (!membersAllowed) continue;
            Player rep = Bukkit.getPlayer(spec.representative());
            if (rep == null || !actorEligiblePlayer(rep)) continue;
            if (distSq(rep.getLocation().getX(), rep.getLocation().getY(), rep.getLocation().getZ(),
                    spec.x() + 0.5, spec.y(), spec.z() + 0.5) > 36.0) continue;
            World w = Bukkit.getWorld(world);
            if (w == null) continue;
            int x = spec.x(), y = spec.y(), z = spec.z();
            if (y < w.getMinHeight() || y >= w.getMaxHeight()) continue;
            if (!w.isChunkLoaded(x >> 4, z >> 4)
                    || !shared.regionQuery().isProtectedCoreChunk(world, x >> 4, z >> 4)) continue; // never force-loads
            if (!inHubZone(hub, x, y, z)) continue;
            Block block = w.getBlockAt(x, y, z);
            if (block.getType().isAir() || !actualSlimefunMachineMatches(block, spec.machineId())) continue;
            FacilityScope scope = resolveScope(rep.getUniqueId(), x, y, z, LaterChapterModels.HUB_SITE_ID);
            if (scope == null) continue;
            if (!scopeMatches(scope, x, y, z, rep.getUniqueId())) continue;
            boolean allMembersScope = true;
            for (UUID member : spec.members()) {
                if (!scopeMatches(scope, x, y, z, member)) { allMembersScope = false; break; }
            }
            if (!allMembersScope) continue;
            TeamFacilityRegistration reg = new TeamFacilityRegistration(world, x, y, z, spec.machineId(),
                    spec.teamId(), spec.representative(), spec.members(), scope);
            out.put(reg.facilityKey(), reg);
        }
        return out;
    }

    private void pruneTeamRegistrations() {
        LaterChapterEngine eng = engines.get(9);
        Map<String, TeamFacilityRegistration> live = eng != null && chapterHealthy(9)
                ? buildC9TeamRegistrations(eng) : Map.of();
        registeredTeams.entrySet().removeIf(e -> {
            TeamSpec s = e.getValue();
            boolean remove = !live.containsKey(s.world() + ":" + s.x() + ":" + s.y() + ":" + s.z());
            if (remove) registeredTeamSince.remove(e.getKey());
            return remove;
        });
    }

    /** Explicit onsite self-registration. No arbitrary UUID argument, no inferred nearby player. */
    private void handleTeamCommand(CommandSender sender, String[] args) {
        if (!Bukkit.isPrimaryThread() || !(sender instanceof Player p) || !actorEligiblePlayer(p)) {
            sender.sendMessage("§e仅允许现场合格的非OP生存玩家为自己登记。");
            return;
        }
        if (args.length != 4 || !("register".equalsIgnoreCase(args[2]) || "leave".equalsIgnoreCase(args[2]))) {
            sender.sendMessage("§e/wq later team register|leave <开放订单目标ID>");
            return;
        }
        String goalId = args[3];
        TeamSpec existing = registeredTeams.get(goalId);
        if ("leave".equalsIgnoreCase(args[2])) {
            if (existing != null && p.getUniqueId().equals(existing.representative())) {
                registeredTeams.remove(goalId);
                registeredTeamSince.remove(goalId);
                syncRuntimeFlags();
                sender.sendMessage("§a已退出订单代表登记；在途证据失效，可重新现场登记。");
            } else sender.sendMessage("§e只能退出自己的登记。");
            return;
        }
        pruneTeamRegistrations();
        existing = registeredTeams.get(goalId);
        if (existing != null) {
            sender.sendMessage(p.getUniqueId().equals(existing.representative()) ? "§a你已是此订单的登记代表。" : "§e已有现场代表，不能代起或替换。");
            return;
        }
        LaterChapterEngine eng = engines.get(9);
        LaterGoal goal = eng == null ? null : eng.goalsById().get(goalId);
        TeamSpec template = binder.teamSpec(goalId);
        if (goal == null || !chapterHealthy(9) || !ledger.isGoalOpen(9, goalId)
                || goal.operationKind() != OperationKind.TEAM_PRODUCTION_ORDER || template == null
                || (template.representative() != null && !p.getUniqueId().equals(template.representative()))) {
            sender.sendMessage("§e目标/配置/登记身份不符合条件。");
            return;
        }
        // First delivery is intentionally single-player. Public team contributors explicitly choose this representative.
        TeamSpec self = new TeamSpec(goalId, template.world(), template.x(), template.y(), template.z(),
                template.machineId(), template.teamId(), p.getUniqueId(), Set.of(p.getUniqueId()));
        registeredTeams.put(goalId, self);
        registeredTeamSince.put(goalId, System.currentTimeMillis());
        String key = self.world() + ":" + self.x() + ":" + self.y() + ":" + self.z();
        if (!buildC9TeamRegistrations(eng).containsKey(key)) {
            registeredTeams.remove(goalId);
            registeredTeamSince.remove(goalId);
            sender.sendMessage("§e需在登记机器6格内，真实加载/保护/验证/SF身份/领地权限一致；未登记。");
            return;
        }
        syncRuntimeFlags();
        sender.sendMessage("§a已将你本人登记为该订单唯一代表。仅登记后的真实完成事件计入；离线/离场/失效后需重新登记。");
    }

    private void notifyTeam(Map<String, TeamFacilityRegistration> regs, LaterResult r) {
        if (r == null) return;
        for (TeamFacilityRegistration reg : regs.values()) {
            for (UUID member : reg.teamMembers()) {
                Player p = Bukkit.getPlayer(member);
                if (p != null && p.isOnline()) {
                    p.sendMessage(Component.text("【后段·工业化生产】", NamedTextColor.GOLD)
                            .append(Component.text(r.message(), NamedTextColor.WHITE)));
                }
            }
        }
    }

    private boolean actualSlimefunMachineMatches(Block block, String expectedMachineId) {
        if (block == null || expectedMachineId == null) return false;
        if (!block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)) return false;
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return false;
            var data = StorageCacheUtils.getBlock(block.getLocation());
            if (data == null || !data.isDataLoaded() || data.isPendingRemove()) return false;
            if (!expectedMachineId.equals(data.getSfId())) return false;
            SlimefunItem sf = SlimefunItem.getById(expectedMachineId);
            return sf != null && !sf.isDisabled() && !sf.isDisabledIn(block.getWorld());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ central hook implementations (no listener)

    /** Root forwards the single existing FancyNpcs dispatch here after earlier chapters did not consume it. */
    void handleNativeNpcInteract(Player player, boolean registeredInNpcManager, String npcName, String npcId,
                                 UUID actualNpcUuid, Location ignoredEventLoc) {
        if (closed || runtimeFault || player == null || npcId == null || npcId.isBlank()) return;
        if (!Bukkit.isPrimaryThread()) return;
        LaterChapterEngine engine = null;
        LaterGoal goal = null;
        LaterSite site = null;
        for (LaterChapterEngine eng : openLaterEngines()) {
            if (!chapterHealthy(eng.chapterId())) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                if (g.operationKind() != OperationKind.NPC_INTERACT || g.siteRefs().size() != 1) continue;
                LaterSite s = eng.site(g.siteRefs().get(0));
                if (s != null && s.hasNpcBinding() && npcId.equals(s.npcId())) {
                    engine = eng; goal = g; site = s; break;
                }
            }
            if (engine != null) break;
        }
        if (engine == null || !binder.targetLive(site)) return; // only this target, never remote stations
        if (!actorEligiblePlayer(player)) {
            player.sendMessage(Component.text("当前账号不符合非OP/生存/在线/世界/行动身份策略，已拒绝。", NamedTextColor.RED));
            return;
        }
        UUID live = binder.liveRegisteredNpcUuid(npcId);
        if (live == null || !live.equals(site.npcUuid())
                || (actualNpcUuid != null && !actualNpcUuid.equals(live))) {
            player.sendMessage(Component.text("【后段】NPC 持久身份核验失败，拒绝交互。", NamedTextColor.RED));
            return;
        }
        if (!binder.liveNpcNearSite(npcId, site.x(), site.y(), site.z())) {
            player.sendMessage(Component.text("【后段】NPC 位置不在冻结站点范围内，拒绝交互。", NamedTextColor.RED));
            return;
        }
        Location npcLoc = liveNpcLocation(npcId);
        Location pLoc = player.getLocation();
        if (npcLoc == null || npcLoc.getWorld() == null || pLoc.getWorld() == null) return;
        if (!world.equals(npcLoc.getWorld().getName()) || !npcLoc.getWorld().isChunkLoaded(
                npcLoc.getBlockX() >> 4, npcLoc.getBlockZ() >> 4)) {
            player.sendMessage(Component.text("【后段】NPC 所在区块未加载，拒绝交互。", NamedTextColor.YELLOW));
            return;
        }
        NpcInteraction evidence = new NpcInteraction(
                registeredInNpcManager && plugin.getServer().getPluginManager().isPluginEnabled("FancyNpcs"),
                npcName, npcId, live, "",
                npcLoc.getWorld().getName(), npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                pLoc.getX(), pLoc.getY(), pLoc.getZ());
        LaterResult res = engine.onNpcInteract(player.getUniqueId(), goal.goalId(), evidence, openProof(engine.chapterId()));
        notifyProgress(player, res);
    }

    private Location liveNpcLocation(String npcId) {
        try {
            var api = de.oliver.fancynpcs.api.FancyNpcsPlugin.get();
            if (api == null || api.getNpcManager() == null) return null;
            var live = api.getNpcManager().getNpcById(npcId);
            if (live == null || live.getData() == null) return null;
            Location l = live.getData().getLocation();
            return l == null ? null : l.clone();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /** Root central death tracker hook for C12/C14 real managed-zombie clear track (C7 verified evidence). */
    boolean wantsLaterHybridCombat(String worldName) {
        return !closed && !runtimeFault && hybridKillGoalOpen && world.equals(worldName);
    }

    void handleNativeZombieDeath(Player killer, UUID victimId, String worldName, Location victimLocation, String zombieVariant,
                                 boolean managedZombie, boolean defenseEventMob, boolean turnedZombie,
                                 String lastDamageCause, double killerDamage, double totalEligiblePlayerDamage,
                                 double maxHealth, long lastDamageEpochMs, long nowEpochMs) {
        if (closed || runtimeFault || killer == null || victimId == null || !Bukkit.isPrimaryThread()) return;
        if (!hybridKillGoalOpen || !world.equals(worldName) || !actorEligiblePlayer(killer)) return;
        CombatKill evidence = SeasonC7RuntimeSupport.combatKillEvidence(victimId, worldName, zombieVariant,
                managedZombie, defenseEventMob, turnedZombie, lastDamageCause, killerDamage,
                totalEligiblePlayerDamage, maxHealth, lastDamageEpochMs, nowEpochMs);
        if (evidence == null) return;
        for (LaterChapterEngine eng : openLaterEngines()) {
            int ch = eng.chapterId();
            if ((ch != 12 && ch != 14) || !chapterHealthy(ch)) continue;
            if(victimLocation==null||victimLocation.getWorld()==null||!world.equals(victimLocation.getWorld().getName()))continue;
            if(ch==12){
                var geometry=eng.routeGeometry().get("c12_boat_route_fleet_leg");
                if(geometry==null||!ChapterFieldPolicy.c12(victimLocation.getX(),victimLocation.getZ(),geometry.minX(),geometry.maxX(),geometry.minZ(),geometry.maxZ()))continue;
            }else{
                var lab=eng.site(LaterChapterModels.HUB_SITE_ID);
                if(lab==null||!ChapterFieldPolicy.c14(victimLocation.getX(),victimLocation.getZ(),lab.x(),lab.z(),evidence.zombieVariant()))continue;
            }
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                if (g.operationKind() != OperationKind.ADAPTER_ONE_OF_GROUP) continue;
                LaterResult res = eng.onHybridKill(killer.getUniqueId(), g.goalId(), evidence, openProof(ch));
                notifyProgress(killer, res);
                return;
            }
        }
    }

    private void invalidatePlayerRegistrations(UUID id) {
        if (!Bukkit.isPrimaryThread()) return;
        registeredTeams.entrySet().removeIf(e -> {
            if (!id.equals(e.getValue().representative())) return false;
            registeredTeamSince.remove(e.getKey());
            return true;
        });
        c9AcceptedFacilities = Map.of(); // republish only after main-thread recheck
        if (c10Adapter != null && id.equals(c10Adapter.windowOwner())) c10Adapter.invalidateWindow();
        if (c13Adapter != null && id.equals(c13Adapter.windowOwner())) c13Adapter.invalidateWindow();
    }

    void handlePlayerTeleport(PlayerTeleportEvent event) {
        if (closed || event == null || event.getPlayer() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        invalidatePlayerRegistrations(id);
        markArrivalGuarded(id);
        clearBoatSession(id);
        clearRouteProgress(id);
    }

    void handlePlayerJoin(PlayerJoinEvent event) {
        if (closed || event == null || event.getPlayer() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        invalidatePlayerRegistrations(id);
        markArrivalGuarded(id);
        clearBoatSession(id);
        clearRouteProgress(id);
    }

    void handlePlayerQuit(PlayerQuitEvent event) {
        if (closed || event == null || event.getPlayer() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        invalidatePlayerRegistrations(id);
        clearBoatSession(id);
        clearRouteProgress(id);
        arrivalGuarded.remove(id);
        walkObservedAt.remove(id);
    }

    void handlePlayerChangedWorld(PlayerChangedWorldEvent event) {
        if (closed || event == null || event.getPlayer() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        invalidatePlayerRegistrations(id);
        markArrivalGuarded(id);
        clearBoatSession(id);
        clearRouteProgress(id);
    }

    void handlePlayerLeaveVessel(Player player) {
        if (closed || player == null) return;
        clearBoatSession(player.getUniqueId());
    }

    /** Root forwards the single existing central move handler; cached flags keep this cheap when idle. */
    void handlePlayerMove(PlayerMoveEvent event) {
        if (closed || runtimeFault || !Bukkit.isPrimaryThread() || !visitOrNodeTracking
                || event == null || event instanceof PlayerTeleportEvent) return;
        Player player = event.getPlayer();
        if (player == null) return;
        Location to = event.getTo();
        if (to == null || to.getWorld() == null || !world.equals(to.getWorld().getName())) return;
        UUID id = player.getUniqueId();
        boolean inside = false;
        double r2 = LaterChapterEngine.SITE_VISIT_RADIUS * LaterChapterEngine.SITE_VISIT_RADIUS;
        for (SitePoint sp : trackedVisitSites) {
            double dx = to.getX() - sp.x(), dy = to.getY() - sp.y(), dz = to.getZ() - sp.z();
            if (dx * dx + dy * dy + dz * dz <= r2) { inside = true; break; }
        }
        if (inside) {
            if (!arrivalGuarded.contains(id)) walkObservedAt.put(id, System.currentTimeMillis());
        } else {
            arrivalGuarded.remove(id);
            walkObservedAt.remove(id);
        }
    }

    private void markArrivalGuarded(UUID id) {
        if (id == null) return;
        arrivalGuarded.add(id);
        walkObservedAt.remove(id);
    }

    private boolean walkObserved(UUID id) {
        Long at = walkObservedAt.get(id);
        if (at == null) return false;
        long now = System.currentTimeMillis();
        if (now < at || now - at > VISIT_WALK_TTL_MS) {
            walkObservedAt.remove(id);
            return false;
        }
        return true;
    }

    private void clearRouteProgress(UUID id) {
        for (LaterChapterEngine eng : engines.values()) {
            try { eng.clearRouteProgress(id); } catch (RuntimeException ignored) { }
        }
    }

    // ------------------------------------------------------------------ C12 same-boat low-frequency sampling

    private void syncBoatSampler() {
        boolean need = !closed && !runtimeFault && engines.containsKey(12) && ledger.isChapterOpen(12)
                && (boatRouteOpen || boatVoyageOpen);
        if (!need) {
            if (boatSampleTask != null) {
                try { boatSampleTask.cancel(); } catch (RuntimeException ignored) { }
                boatSampleTask = null;
            }
            for (UUID id : new ArrayList<>(trackedBoatPlayers)) clearBoatSession(id);
            trackedBoatPlayers.clear();
            lastBoatProgress.clear();
            return;
        }
        if (boatSampleTask != null) return;
        try {
            boatSampleTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::boatSampleTick,
                    BOAT_SAMPLE_PERIOD_TICKS, BOAT_SAMPLE_PERIOD_TICKS);
            boatBlockedReason = "";
        } catch (RuntimeException | LinkageError ex) {
            boatBlockedReason = "BOAT_SAMPLER_UNAVAILABLE";
            plugin.getLogger().warning(LOG_PREFIX + " C12 low-frequency boat sampler unavailable: "
                    + ex.getClass().getSimpleName());
        }
    }

    private void boatSampleTick() {
        if (closed || runtimeFault) return;
        if (!Bukkit.isPrimaryThread()) {
            runtimeFault = true;
            clearCachedFlags();
            return;
        }
        LaterChapterEngine eng = engines.get(12);
        if (eng == null || !ledger.isChapterOpen(12) || (!boatRouteOpen && !boatVoyageOpen)) return;
        if (!chapterHealthy(12)) return;
        long now = System.currentTimeMillis();
        for (Player p : new ArrayList<>(Bukkit.getOnlinePlayers())) sampleBoatFor(eng, p, now);
    }

    private void sampleBoatFor(LaterChapterEngine eng, Player p, long now) {
        if (p == null) return;
        UUID id = p.getUniqueId();
        if (!actorEligiblePlayer(p)) {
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
        boolean inWater = SeasonC8RuntimeSupport.boatWaterState(
                boat.getStatus() == null ? "" : boat.getStatus().name());
        // Same C8 path: genuine Boat entity, same world, real water status; the engine's frozen C8 bridge
        // validates checkpoints/voyage bounds/vessel identity. Out-of-water or dismounted sessions are cleared.
        if (!loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)
                || !boat.getWorld().isChunkLoaded(boat.getLocation().getBlockX() >> 4, boat.getLocation().getBlockZ() >> 4)) {
            clearBoatSession(id);
            return;
        }
        if (!LaterSeasonPolicy.boatSampleEligible(true, true, true, inWater,
                boatRouteOpen || boatVoyageOpen)) {
            clearBoatSession(id);
            return;
        }
        io.wasteland.progression.Era2C8RouteBridge.RouteSample sample =
                new io.wasteland.progression.Era2C8RouteBridge.RouteSample(
                        id, p.getName(), world, loc.getX(), loc.getY(), loc.getZ(),
                        true, true, false, boat.getUniqueId(), true, now);
        trackedBoatPlayers.add(id);
        OpenProof proof = openProof(12);
        for (LaterGoal g : eng.currentlyOpenGoals()) {
            if (g.operationKind() != OperationKind.BOAT_ROUTE_RUN
                    && g.operationKind() != OperationKind.VOYAGE_WATER_CHUNKS) continue;
            LaterResult r = eng.onRouteSample(id, g.goalId(), sample, false, proof);
            notifyBoatResult(p, r, g.operationKind() == OperationKind.BOAT_ROUTE_RUN ? "ROUTE" : "VOYAGE", id);
        }
    }

    private void notifyBoatResult(Player p, LaterResult r, String lane, UUID id) {
        if (r == null) return;
        if (r.credited()) {
            lastBoatProgress.remove(id);
            notifyProgress(p, r);
            return;
        }
        String code = codeOf(r);
        if (code.endsWith("_IN_PROGRESS")) {
            String key = lane + "|" + r.message();
            if (!Objects.equals(lastBoatProgress.get(id), key)) {
                lastBoatProgress.put(id, key);
                if (p.isOnline()) {
                    p.sendMessage(Component.text("【后段·救援船队】", NamedTextColor.AQUA)
                            .append(Component.text(r.message(), NamedTextColor.WHITE)));
                }
            }
            return;
        }
        if (code.endsWith("_RESET")) {
            lastBoatProgress.remove(id);
            if (p.isOnline()) {
                p.sendMessage(Component.text("【后段·救援船队】" + r.message(), NamedTextColor.YELLOW));
            }
        }
    }

    private void clearBoatSession(UUID playerId) {
        if (playerId == null) return;
        LaterChapterEngine eng = engines.get(12);
        if (eng != null) {
            try { eng.clearRouteProgress(playerId); } catch (RuntimeException ignored) { }
        }
        trackedBoatPlayers.remove(playerId);
        lastBoatProgress.remove(playerId);
    }

    // ------------------------------------------------------------------ direct node interaction (real marker identity)

    @Override
    public boolean nodeInteractionActive() {
        return nodeInteractionActive && !closed && !runtimeFault;
    }

    @Override
    public void handleNodeBlock(Player player, Block block) {
        if (closed || runtimeFault || player == null || block == null || !Bukkit.isPrimaryThread()) return;
        if (!world.equals(block.getWorld() == null ? "" : block.getWorld().getName())) return;
        NodeMarkerSpec marker = binder.findBlockMarker(world, block.getX(), block.getY(), block.getZ(), block);
        if (marker == null) return;
        recordNodeSample(player, marker, block.getX() + 0.5, block.getY() + 0.5, block.getZ() + 0.5);
    }

    @Override
    public void handleNodeEntity(Player player, Entity entity) {
        if (closed || runtimeFault || player == null || entity == null || entity instanceof Player
                || !Bukkit.isPrimaryThread()) return;
        if (entity.getWorld() == null || !world.equals(entity.getWorld().getName())) return;
        try {
            if (!entity.isValid()) return;
        } catch (RuntimeException ex) {
            return;
        }
        NodeMarkerSpec marker = binder.findEntityMarker(world, entity.getType().name(), entity.getUniqueId(),
                entity.getLocation());
        if (marker == null) return;
        Location el = entity.getLocation();
        recordNodeSample(player, marker, el.getX(), el.getY(), el.getZ());
    }

    private void recordNodeSample(Player player, NodeMarkerSpec marker, double markerX, double markerY, double markerZ) {
        if (!actorEligiblePlayer(player)) {
            player.sendMessage(Component.text("当前账号不符合非OP/生存/在线/世界/行动身份策略，已拒绝。", NamedTextColor.RED));
            return;
        }
        LaterChapterEngine engine = null;
        LaterGoal goal = null;
        LaterSite site = null;
        for (LaterChapterEngine eng : openLaterEngines()) {
            if (!chapterHealthy(eng.chapterId())) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                if (g.operationKind() != OperationKind.MULTI_NODE_SAMPLE_VERIFY) continue;
                if (!g.siteRefs().contains(marker.siteRef())) continue;
                LaterSite s = eng.site(marker.siteRef());
                if (s == null) continue;
                engine = eng; goal = g; site = s; break;
            }
            if (engine != null) break;
        }
        if (engine == null || !binder.targetLive(site)) return;
        UUID id = player.getUniqueId();
        Location pl = player.getLocation();
        World pw = pl.getWorld();
        if (pw == null || !world.equals(pw.getName())) return;
        boolean chunkLoaded = pw.isChunkLoaded(((int) Math.floor(markerX)) >> 4, ((int) Math.floor(markerZ)) >> 4)
                && pw.isChunkLoaded(((int) Math.floor(site.x())) >> 4, ((int) Math.floor(site.z())) >> 4);
        double dx = pl.getX() - markerX, dy = pl.getY() - markerY, dz = pl.getZ() - markerZ;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double sdx = pl.getX() - site.x(), sdy = pl.getY() - site.y(), sdz = pl.getZ() - site.z();
        boolean nearSite = sdx * sdx + sdy * sdy + sdz * sdz
                <= LaterChapterEngine.SITE_VISIT_RADIUS * LaterChapterEngine.SITE_VISIT_RADIUS;
        boolean markerNearSite = distSq(markerX, markerY, markerZ, site.x(), site.y(), site.z())
                <= LaterChapterEngine.HUB_ZONE_RADIUS * LaterChapterEngine.HUB_ZONE_RADIUS;
        boolean guarded = arrivalGuarded.contains(id);
        boolean naturalWalk = walkObserved(id);
        if (!markerNearSite || !nearSite) {
            player.sendMessage(Component.text("【后段】请靠近冻结站点内的登记节点后再交互。", NamedTextColor.YELLOW));
            return;
        }
        if (guarded || !naturalWalk) {
            player.sendMessage(Component.text("【后段】节点样本需要真实自然步行到达（传送/重连落点无效，请先离开再步行进入站点范围）。",
                    NamedTextColor.YELLOW));
            return;
        }
        boolean markerProtected = shared.regionQuery().isProtectedCoreChunk(world,
                ((int) Math.floor(markerX)) >> 4, ((int) Math.floor(markerZ)) >> 4);
        if (!markerProtected || !LaterSeasonPolicy.nodeInteractionAllowed(true, true, naturalWalk, guarded, chunkLoaded, dist)) {
            player.sendMessage(Component.text("【后段】节点样本核验失败（距离/区块/自然步行条件不满足）。", NamedTextColor.YELLOW));
            return;
        }
        NodeSample sample = new NodeSample(world, marker.siteRef(), marker.nodeId(),
                pl.getX(), pl.getY(), pl.getZ(), false, false, true, chunkLoaded, true,
                System.currentTimeMillis());
        LaterResult res = engine.onNodeSample(id, goal.goalId(), sample, openProof(engine.chapterId()));
        notifyProgress(player, res);
    }

    // ------------------------------------------------------------------ real read-only facility snapshot

    private FacilitySnapshot buildFacilitySnapshot(LaterChapterEngine engine, LaterGoal goal, Player player) {
        if (engine == null || goal == null || player == null || closed || runtimeFault || !Bukkit.isPrimaryThread()) return null;
        if (goal.siteRefs().size() != 1) return null;
        String siteRef = goal.siteRefs().get(0);
        LaterSite site = engine.site(siteRef);
        if (site == null || !world.equals(site.worldName()) || !binder.targetLive(site)
                || distSq(player.getLocation().getX(), player.getLocation().getY(), player.getLocation().getZ(),
                        site.x(), site.y(), site.z()) > LaterChapterEngine.SITE_VISIT_RADIUS * LaterChapterEngine.SITE_VISIT_RADIUS) return null;
        World w = Bukkit.getWorld(world);
        if (w == null || !plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return null;
        int cx = (int) Math.floor(site.x()), cy = (int) Math.floor(site.y()), cz = (int) Math.floor(site.z());
        if (cy < w.getMinHeight() || cy >= w.getMaxHeight()) return null;
        if (!w.isChunkLoaded(cx >> 4, cz >> 4)) return null;
        FacilityScope scope = resolveScope(player.getUniqueId(), cx, cy, cz, siteRef);
        if (scope == null) return null;
        Map<String, Integer> needVanilla = new java.util.TreeMap<>();
        for (var e : goal.facilityComponents().entrySet()) {
            if (e.getKey() != null && e.getValue() != null && e.getValue() > 0) {
                needVanilla.put(e.getKey().trim().toUpperCase(Locale.ROOT), e.getValue());
            }
        }
        Map<String, Integer> needSf = new java.util.TreeMap<>();
        for (String id : goal.slimefunComponents()) {
            if (id != null && !id.isBlank()) needSf.put(id.trim().toUpperCase(Locale.ROOT), 1);
        }
        Set<String> anyOfSf = new HashSet<>();
        for (String id : goal.slimefunComponentsAnyOf()) {
            if (id != null && !id.isBlank()) anyOfSf.add(id.trim().toUpperCase(Locale.ROOT));
        }
        if (needVanilla.isEmpty() && needSf.isEmpty() && anyOfSf.isEmpty()) return null;
        Map<String, Integer> foundVanilla = new HashMap<>();
        Map<String, Integer> foundSf = new HashMap<>();
        List<FacilityComponent> raw = new ArrayList<>();
        try {
            for (int dx = -FACILITY_SCAN_RADIUS; dx <= FACILITY_SCAN_RADIUS; dx++) {
                int bx = cx + dx;
                for (int dz = -FACILITY_SCAN_RADIUS; dz <= FACILITY_SCAN_RADIUS; dz++) {
                    if ((long) dx * dx + (long) dz * dz > (long) FACILITY_SCAN_RADIUS * FACILITY_SCAN_RADIUS) continue;
                    int bz = cz + dz;
                    if (!w.isChunkLoaded(bx >> 4, bz >> 4)
                            || !shared.regionQuery().isProtectedCoreChunk(world, bx >> 4, bz >> 4)) continue; // never force-loads
                    for (int dy = FACILITY_SCAN_DY_MIN; dy <= FACILITY_SCAN_DY_MAX; dy++) {
                        if (raw.size() >= MAX_FACILITY_SCAN_RESULTS) break;
                        int by = cy + dy;
                        if (by < w.getMinHeight() || by >= w.getMaxHeight()) continue;
                        if (!inHubZone(site, bx, by, bz)) continue;
                        if (!scopeMatches(scope, bx, by, bz, player.getUniqueId())) continue;
                        Block block = w.getBlockAt(bx, by, bz);
                        if (block.getType().isAir()) continue;
                        boolean sfCandidate = false;
                        String sfId = null;
                        try {
                            var data = StorageCacheUtils.getBlock(block.getLocation());
                            if (data != null) {
                                if (!data.isDataLoaded() || data.isPendingRemove()) continue; // unreadable SF block never counts
                                sfId = data.getSfId();
                                sfCandidate = sfId != null && !sfId.isBlank();
                            }
                        } catch (RuntimeException | LinkageError ex) {
                            continue; // unknown custom-block state fails closed for that block
                        }
                        if (sfCandidate) {
                            String norm = sfId.trim().toUpperCase(Locale.ROOT);
                            SlimefunItem item = SlimefunItem.getById(norm);
                            if (item == null || item.isDisabled() || item.isDisabledIn(w)) continue;
                            boolean needed = needSf.containsKey(norm)
                                    || (anyOfSf.contains(norm) && foundSf.getOrDefault(norm, 0) < 1);
                            if (!needed) continue;
                            int limit = needSf.getOrDefault(norm, 1);
                            if (foundSf.getOrDefault(norm, 0) >= limit) continue;
                            foundSf.merge(norm, 1, Integer::sum);
                            raw.add(new FacilityComponent(norm, bx, by, bz, ""));
                        } else {
                            String material = block.getType().name().toUpperCase(Locale.ROOT);
                            Integer required = needVanilla.get(material);
                            if (required == null) continue;
                            if (foundVanilla.getOrDefault(material, 0) >= required) continue;
                            foundVanilla.merge(material, 1, Integer::sum);
                            raw.add(new FacilityComponent(material, bx, by, bz, ""));
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
        if (raw.isEmpty()) return null;
        // Real topology identity. EnergyNet same-object identity is the verified C6/C13 path; for mixed
        // vanilla container + energy goals the real Networks topology root is also tried read-only. If no
        // common native root covers every collected component the snapshot is refused (fail-closed).
        boolean needsTopology = needSf.size() > 1 || (!needVanilla.isEmpty() && !needSf.isEmpty())
                || (!needVanilla.isEmpty() && !anyOfSf.isEmpty());
        String topologyId = "";
        if (needsTopology) {
            topologyId = commonNativeTopologyId(raw, w);
            if (topologyId == null) return null;
        } else {
            String energyId = commonEnergyNetId(raw, w);
            topologyId = energyId == null ? "" : energyId;
        }
        List<FacilityComponent> components = new ArrayList<>(raw.size());
        for (FacilityComponent c : raw) {
            components.add(new FacilityComponent(c.machineId(), c.x(), c.y(), c.z(), topologyId));
        }
        return new FacilitySnapshot(world, siteRef, scope, components);
    }

    private String commonEnergyNetId(List<FacilityComponent> raw, World w) {
        try {
            EnergyNet common = null;
            for (FacilityComponent c : raw) {
                EnergyNet net = EnergyNet.getNetworkFromLocation(new Location(w, c.x(), c.y(), c.z()));
                if (net == null) return null;
                if (common == null) common = net;
                else if (common != net) return null;
            }
            return common == null ? null : "net-" + Integer.toHexString(System.identityHashCode(common));
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private String commonNativeTopologyId(List<FacilityComponent> raw, World w) {
        String energy = commonEnergyNetId(raw, w);
        if (energy != null) return energy;
        try {
            Object commonRoot = null;
            for (FacilityComponent c : raw) {
                var d = NetworkStorage.getTopologyNode(new Location(w, c.x(), c.y(), c.z()));
                if (d == null || d.getNode() == null || d.getNode().getRoot() == null) return null;
                Object root = d.getNode().getRoot();
                if (commonRoot == null) commonRoot = root;
                else if (commonRoot != root) return null;
            }
            return commonRoot == null ? null : "ntw-" + Integer.toHexString(System.identityHashCode(commonRoot));
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private FacilityScope resolveScope(UUID playerId, int x, int y, int z, String publicSiteRef) {
        if (playerId == null || publicSiteRef == null || publicSiteRef.isBlank()) return null;
        FacilityScope actual = territory.claimScopeAt(world, x, y, z, playerId);
        if (actual == null) return null;
        if (actual.kind() == ScopeKind.UNCLAIMED) return FacilityScope.publicZone(publicSiteRef);
        if (actual.kind() == ScopeKind.OWN_CLAIM) return actual;
        return null;
    }

    private boolean scopeMatches(FacilityScope scope, int x, int y, int z, UUID playerId) {
        if (scope == null || playerId == null) return false;
        FacilityScope actual = territory.claimScopeAt(world, x, y, z, playerId);
        if (actual == null) return false;
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return actual.kind() == ScopeKind.OWN_CLAIM && Objects.equals(scope.scopeId(), actual.scopeId());
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            return actual.kind() == ScopeKind.UNCLAIMED;
        }
        return false;
    }

    private boolean inHubZone(LaterSite site, int x, int y, int z) {
        if (site == null || !world.equals(site.worldName())) return false;
        double dx = (x + 0.5) - site.x(), dy = y - site.y(), dz = (z + 0.5) - site.z();
        return dx * dx + dy * dy + dz * dz <= LaterChapterEngine.HUB_ZONE_RADIUS * LaterChapterEngine.HUB_ZONE_RADIUS;
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2, dy = y1 - y2, dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }

    // ------------------------------------------------------------------ C12/C14 medical host (C7 base reuse)

    @Override
    public boolean medicalActive() {
        return medicalActive && !closed && !runtimeFault && !ledger.isChapterOpen(7);
    }

    @Override
    public LaterChapterEngine medicalEngine() {
        return medicalChapter < 0 ? null : engines.get(medicalChapter);
    }

    @Override
    public String medicalGoalId() {
        return medicalGoalId;
    }

    @Override
    public OpenProof medicalProof() {
        return medicalChapter < 0 ? null : openProof(medicalChapter);
    }

    @Override
    public boolean medicalActorEligible(Player player) {
        return actorEligiblePlayer(player);
    }

    @Override
    public void notifyMedicalResult(Player player, LaterResult result) {
        if (player == null || result == null) return;
        if (result.credited()) {
            notifyProgress(player, result);
        } else if (!"NOT_INFECTED_NO_EFFECT".equals(codeOf(result))
                && !"STAGE_NOT_OPEN".equals(codeOf(result))
                && !"ALREADY_CREDITED".equals(codeOf(result))) {
            if (player.isOnline()) {
                player.sendMessage(Component.text("【后段·医疗】", NamedTextColor.YELLOW)
                        .append(Component.text(friendlyMessage(result), NamedTextColor.YELLOW)));
            }
        }
    }

    // ------------------------------------------------------------------ player commands (kept compatible with /wq)

    void handleDonateCommand(Player player, String[] args) {
        if (closed || runtimeFault || player == null) return;
        if (!Bukkit.isPrimaryThread()) {
            player.sendMessage(Component.text("仅允许在主线程执行。", NamedTextColor.RED));
            return;
        }
        if (!actorEligiblePlayer(player)) {
            player.sendMessage(Component.text("当前账号不符合非OP/生存/在线/世界/行动身份策略，已拒绝提交。", NamedTextColor.RED));
            return;
        }
        if (args == null || args.length < 2 || args.length > 3) {
            player.sendMessage(Component.text("用法：/wq deliver <目标或材料> [数量]（/wq next 查看当前开放目标）。", NamedTextColor.YELLOW));
            return;
        }
        String selector = args[1];
        Integer amount = null;
        if (args.length == 3) {
            try { amount = Integer.parseInt(args[2]); }
            catch (NumberFormatException ex) {
                player.sendMessage(Component.text("数量必须为正整数。", NamedTextColor.RED));
                return;
            }
        }
        for (LaterChapterEngine eng : openLaterEngines()) {
            if (!chapterHealthy(eng.chapterId())) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                if (g.operationKind() != OperationKind.DELIVER) continue;
                boolean matches = g.goalId().equals(selector)
                        || (g.itemMaterial() != null && g.itemMaterial().equalsIgnoreCase(selector));
                if (!matches) continue;
                LaterResult res = eng.onDonate(player.getUniqueId(), g.goalId(), amount,
                        new LaterBukkitDonationGateway(player), openProof(eng.chapterId()));
                notifyProgress(player, res);
                return;
            }
        }
        player.sendMessage(Component.text("当前没有匹配的开放交付目标：" + selector + "。请用 /wq next 查看。", NamedTextColor.YELLOW));
    }

    void handleVerifyOrReportCommand(Player player, String[] args) {
        if (closed || runtimeFault || player == null) return;
        if (!Bukkit.isPrimaryThread()) {
            player.sendMessage(Component.text("仅允许在主线程执行。", NamedTextColor.RED));
            return;
        }
        if (!actorEligiblePlayer(player)) {
            player.sendMessage(Component.text("当前账号不符合非OP/生存/在线/世界/行动身份策略，已拒绝。", NamedTextColor.RED));
            return;
        }
        String cmd = args == null || args.length == 0 || args[0] == null ? "" : args[0].toLowerCase(Locale.ROOT);
        String selector = args != null && args.length >= 2 ? args[1].trim() : "";
        boolean verifyCmd = cmd.equals("verify");
        boolean reportCmd = cmd.equals("report");
        if (!verifyCmd && !reportCmd) verifyCmd = true;
        for (LaterChapterEngine eng : openLaterEngines()) {
            if (!chapterHealthy(eng.chapterId())) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                boolean match = selector.isEmpty() || g.goalId().equalsIgnoreCase(selector);
                if (verifyCmd && g.operationKind() == OperationKind.FACILITY_VERIFY) {
                    if (!match && !("facility".equalsIgnoreCase(selector) || "hub".equalsIgnoreCase(selector))) continue;
                    verifyFacility(eng, g, player);
                    return;
                }
                if (reportCmd && g.operationKind() == OperationKind.FIELD_NODE_VISIT) {
                    if (!match && !("visit".equalsIgnoreCase(selector) || "site".equalsIgnoreCase(selector))) continue;
                    reportVisit(eng, g, player);
                    return;
                }
                if (match && g.operationKind() == OperationKind.MULTI_NODE_SAMPLE_VERIFY) {
                    player.sendMessage(Component.text("节点样本只接受现场右键登记的实体/方块节点（节点ID+位置+物理身份白名单），命令不能代替直接交互。",
                            NamedTextColor.YELLOW));
                    return;
                }
                if (match && g.operationKind() == OperationKind.NPC_INTERACT) {
                    player.sendMessage(Component.text("该目标只接受右键已登记的真实 FancyNpcs 持久 NPC，命令不能代替交互。",
                            NamedTextColor.YELLOW));
                    return;
                }
            }
        }
        player.sendMessage(Component.text("当前没有匹配的开放核验/登记目标：" + selector + "。请用 /wq next 查看。", NamedTextColor.YELLOW));
    }

    private void verifyFacility(LaterChapterEngine eng, LaterGoal goal, Player player) {
        FacilitySnapshot snapshot = buildFacilitySnapshot(eng, goal, player);
        if (snapshot == null) {
            player.sendMessage(Component.text("【后段】只读设施核验未取得合法快照：需相同公共/本人许可范围、已加载区块、真实原版/SF 组件及同一已观测拓扑。",
                    NamedTextColor.YELLOW));
            return;
        }
        LaterResult res = eng.onVerifyFacility(player.getUniqueId(), goal.goalId(), snapshot, openProof(eng.chapterId()));
        notifyProgress(player, res);
    }

    private void reportVisit(LaterChapterEngine eng, LaterGoal goal, Player player) {
        if (goal.siteRefs().size() != 1) return;
        String siteRef = goal.siteRefs().get(0);
        LaterSite site = eng.site(siteRef);
        if (site == null || !world.equals(site.worldName()) || !binder.targetLive(site)) {
            player.sendMessage(Component.text("【后段】站点未解析，无法登记到访。", NamedTextColor.YELLOW));
            return;
        }
        Location loc = player.getLocation();
        World w = loc.getWorld();
        boolean loaded = w != null && world.equals(w.getName())
                && w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)
                && w.isChunkLoaded(((int) Math.floor(site.x())) >> 4, ((int) Math.floor(site.z())) >> 4);
        UUID id = player.getUniqueId();
        boolean guarded = arrivalGuarded.contains(id);
        boolean naturalWalk = walkObserved(id);
        long now = System.currentTimeMillis();
        SiteVisit visit = new SiteVisit(w == null ? "" : w.getName(),
                loc.getX(), loc.getY(), loc.getZ(),
                false, guarded, naturalWalk, loaded, now);
        LaterResult res = eng.onVisitSite(id, goal.goalId(), visit, openProof(eng.chapterId()));
        if (res != null && res.credited()) walkObservedAt.remove(id);
        notifyProgress(player, res);
    }

    void handleLaterCommand(CommandSender sender, String[] args) {
        if (sender == null) return;
        String sub = args == null || args.length < 2 || args[1] == null ? "status" : args[1].toLowerCase(Locale.ROOT);
        if (production && !Set.of("status", "window", "team").contains(sub)) {
            sender.sendMessage("§e生产入口不开放 QA 管理/核销命令，请交 ROOT 既有运维流程处理。");
            return;
        }
        switch (sub) {
            case "status" -> laterStatus(sender);
            case "window" -> handleWindowCommand(sender, args);
            case "team" -> handleTeamCommand(sender, args);
            case "open" -> handleOpenCommand(sender, args);
            case "reconcile-donation" -> handleReconcileDonation(sender, args);
            case "reconcile-medical" -> handleReconcileMedical(sender, args);
            default -> sender.sendMessage("§e/wq later status | team register|leave <goalId> | window start c10|c13（QA 控制台管理入口保持原命令）");
        }
    }

    private void laterStatus(CommandSender sender) {
        sender.sendMessage("§6【后段 C9-C16 共享运行】§f runtime=" + (closed ? "closed" : runtimeFault ? "fault" : "ready")
                + " autoProgress=" + autoProgress + " era=" + ledger.currentEra() + " difficulty=" + ledger.currentDifficulty()
                + " transition=" + ledger.eraTransitionState());
        boolean any = false;
        for (int ch = LaterChapterModels.MIN_CHAPTER_ID; ch <= LaterChapterModels.MAX_CHAPTER_ID; ch++) {
            if (!ledger.frozenRules(ch).isPresent()) continue;
            any = true;
            boolean open = ledger.isChapterOpen(ch);
            boolean done = ledger.isChapterCompleted(ch);
            String state = done ? "completed" : open ? ("open stage " + ledger.currentActiveStage(ch)) : "tracked";
            sender.sendMessage("§7- C" + ch + " " + state + (open && !chapterHealthy(ch) ? " §c(站点/保护/难度实时核验未通过)" : ""));
        }
        if (!any) sender.sendMessage("§7尚未冻结/开启任何 C9-C16 章节。");
        sender.sendMessage("§7C10 窗口：§f" + (c10Adapter == null ? "未就绪 " + c10Blocked
                : (c10Adapter.activeToken() == null ? "已就绪/待开始" : "观测中")));
        sender.sendMessage("§7C13 窗口：§f" + (c13Adapter == null ? "未就绪 " + c13Blocked
                : (c13Adapter.activeToken() == null ? "已就绪/待开始" : "观测中")));
        if (!boatBlockedReason.isEmpty()) sender.sendMessage("§7C12 航行采样：" + boatBlockedReason);
        if (!progressBlockedReason.isEmpty()) sender.sendMessage("§7进度阻塞：" + progressBlockedReason);
        if (sender instanceof Player p) sendNextViewIfCurrent(p);
    }

    private void handleWindowCommand(CommandSender sender, String[] args) {
        if (!Bukkit.isPrimaryThread()) {
            sender.sendMessage("§e窗口操作仅可在主线程执行。");
            return;
        }
        String action = args.length >= 3 ? args[2].toLowerCase(Locale.ROOT) : "";
        if (!"start".equals(action) || args.length < 4) {
            sender.sendMessage("§e用法：/wq later window start c10|c13");
            return;
        }
        String which = args[3].toLowerCase(Locale.ROOT);
        boolean isC10 = "c10".equals(which) || "netio".equals(which) || GOAL_C10.equals(which);
        boolean isC13 = "c13".equals(which) || "grid".equals(which) || GOAL_C13.equals(which);
        if (!isC10 && !isC13) {
            sender.sendMessage("§e未知窗口类型：请用 c10 或 c13。");
            return;
        }
        if (!(sender instanceof Player)) {
            sender.sendMessage("§e窗口只能由现场合格玩家为自己发起，控制台不能代起。");
            return;
        }
        if (sender instanceof Player p) {
            if (!actorEligiblePlayer(p)) {
                p.sendMessage("§e当前账号不符合非OP/生存/在线/世界/行动身份策略，已拒绝。");
                return;
            }
            int ch = isC10 ? 10 : 13;
            LaterChapterEngine eng = engines.get(ch);
            String goalId = isC10 ? GOAL_C10 : GOAL_C13;
            LaterGoal goal = eng == null ? null : eng.goalsById().get(goalId);
            if (goal == null || !chapterHealthy(ch) || !ledger.isGoalOpen(ch, goalId)
                    || goal.siteRefs().size() != 1) {
                p.sendMessage("§e该窗口目标当前未开放。");
                return;
            }
            LaterSite site = eng.site(goal.siteRefs().get(0));
            if (site == null || distSq(p.getLocation().getX(), p.getLocation().getY(), p.getLocation().getZ(),
                    site.x(), site.y(), site.z()) > LaterChapterEngine.SITE_VISIT_RADIUS * LaterChapterEngine.SITE_VISIT_RADIUS) {
                p.sendMessage("§e请到该冻结站点范围内再开启本地原生窗口。");
                return;
            }
        }
        if (isC10) {
            if (c10Adapter == null) {
                sender.sendMessage("§eC10 本机只读窗口未就绪：" + (c10Blocked.isEmpty() ? "配置/阶段/站点条件不满足" : c10Blocked));
                return;
            }
            String token = c10Adapter.beginWindow(((Player) sender).getUniqueId());
            sender.sendMessage(token == null ? "§eC10 窗口开启被拒绝（需初始基线：四块同网、viewer 记录稳定、蓝图/缓存就绪、无冲突窗口）。"
                    : "§aC10 本机只读窗口已开启（最多 60 秒；窗口内任何玩家开/点容器或改方块都会作废）。");
        } else {
            if (c13Adapter == null) {
                sender.sendMessage("§eC13 本机只读窗口未就绪：" + (c13Blocked.isEmpty() ? "配置/阶段/站点条件不满足" : c13Blocked));
                return;
            }
            String token = c13Adapter.beginWindow(((Player) sender).getUniqueId());
            sender.sendMessage(token == null ? "§eC13 窗口开启被拒绝（需真实同一已加载电网、初始全 0、无外来电源/预充、无冲突窗口）。"
                    : "§aC13 本机只读窗口已开启（最多 120 秒；需连续 6 段真实电炉完成与可读负电荷差）。");
        }
    }

    private void handleOpenCommand(CommandSender sender, String[] args) {
        if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
            sender.sendMessage("§e仅控制台可显式开启后段章节。");
            return;
        }
        if (args.length < 3) {
            sender.sendMessage("§e用法：/wq later open <9-16>");
            return;
        }
        int ch;
        try { ch = Integer.parseInt(args[2].trim()); }
        catch (NumberFormatException ex) { sender.sendMessage("§e章节号无效。"); return; }
        for (String line : handleConsoleOpenCommand(ch)) sender.sendMessage(line);
    }

    private void handleReconcileDonation(CommandSender sender, String[] args) {
        if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
            sender.sendMessage("§e仅控制台可核销待核对交付事务。");
            return;
        }
        if (args.length < 4 || !Set.of("debited", "not-debited").contains(args[3].toLowerCase(Locale.ROOT))) {
            sender.sendMessage("§e用法：/wq later reconcile-donation <txId> debited|not-debited");
            return;
        }
        var pending = ledger.pendingDonationTx();
        if (pending.isEmpty()) { sender.sendMessage("§e没有待核对交付事务。"); return; }
        int ch = pending.get().chapterId();
        LaterChapterEngine eng = engines.get(ch);
        if (ch < 9 || ch > 16 || eng == null) { sender.sendMessage("§e该事务不属于后段章节。"); return; }
        LaterResult r = eng.reconcilePendingDonation(args[2], "debited".equalsIgnoreCase(args[3]));
        sender.sendMessage("§7后段核销：" + codeOf(r) + " " + (r == null ? "" : r.message()));
    }

    private void handleReconcileMedical(CommandSender sender, String[] args) {
        if (!(sender instanceof org.bukkit.command.ConsoleCommandSender)) {
            sender.sendMessage("§e仅控制台可核销待核对医疗事务。");
            return;
        }
        if (args.length < 4 || !Set.of("effective", "ineffective").contains(args[3].toLowerCase(Locale.ROOT))) {
            sender.sendMessage("§e用法：/wq later reconcile-medical <txId> effective|ineffective");
            return;
        }
        var pending = ledger.pendingHybridMedicalTx();
        if (pending.isEmpty()) { sender.sendMessage("§e没有待核对医疗事务。"); return; }
        int ch = pending.get().chapterId();
        LaterChapterEngine eng = engines.get(ch);
        if (ch < 9 || ch > 16 || eng == null) { sender.sendMessage("§e该事务不属于后段章节。"); return; }
        LaterResult r = eng.reconcilePendingMedical(args[2], "effective".equalsIgnoreCase(args[3]));
        sender.sendMessage("§7后段核销：" + codeOf(r) + " " + (r == null ? "" : r.message()));
    }

    List<String> laterComplete(CommandSender sender, String[] args) {
        if (args == null) return List.of();
        if (args.length == 2) {
            return (production ? List.of("status", "window", "team")
                    : List.of("status", "window", "team", "open", "reconcile-donation", "reconcile-medical")).stream()
                    .filter(v -> v.startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        }
        if (args.length == 3 && "team".equalsIgnoreCase(args[1])) return List.of("register", "leave");
        if (args.length == 4 && "team".equalsIgnoreCase(args[1])) {
            LaterChapterEngine eng = engines.get(9);
            return eng == null ? List.of() : eng.currentlyOpenGoals().stream()
                    .filter(g -> g.operationKind() == OperationKind.TEAM_PRODUCTION_ORDER)
                    .map(LaterGoal::goalId).filter(id -> id.startsWith(args[3])).toList();
        }
        if (args.length == 3 && "window".equalsIgnoreCase(args[1])) return List.of("start");
        if (args.length == 4 && "window".equalsIgnoreCase(args[1]) && "start".equalsIgnoreCase(args[2])) {
            return List.of("c10", "c13").stream().filter(v -> v.startsWith(args[3].toLowerCase(Locale.ROOT))).toList();
        }
        if (!production && args.length == 3 && "open".equalsIgnoreCase(args[1])) {
            return java.util.stream.IntStream.rangeClosed(9, 16).mapToObj(Integer::toString)
                    .filter(v -> v.startsWith(args[2] == null ? "" : args[2])).toList();
        }
        return List.of();
    }

    List<String> tabCompleteDonateGoals(String prefix) {
        String pfx = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (LaterChapterEngine eng : openLaterEngines()) {
            if (!chapterHealthy(eng.chapterId())) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                if (g.operationKind() == OperationKind.DELIVER && g.goalId().startsWith(pfx)) out.add(g.goalId());
            }
        }
        return List.copyOf(out);
    }

    List<String> tabCompleteVerifyNodes() {
        List<String> out = new ArrayList<>();
        for (LaterChapterEngine eng : openLaterEngines()) {
            if (!chapterHealthy(eng.chapterId())) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                if (g.operationKind() == OperationKind.FACILITY_VERIFY
                        || g.operationKind() == OperationKind.FIELD_NODE_VISIT) out.add(g.goalId());
            }
        }
        return List.copyOf(out);
    }

    boolean hasOpenLaterDeliverGoal() {
        for (LaterChapterEngine eng : openLaterEngines()) {
            if (!ledger.isChapterOpen(eng.chapterId())) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                if (g.operationKind() == OperationKind.DELIVER) return true;
            }
        }
        return false;
    }

    boolean hasOpenLaterVerifyOrVisitGoal() {
        for (LaterChapterEngine eng : openLaterEngines()) {
            if (!ledger.isChapterOpen(eng.chapterId())) continue;
            for (LaterGoal g : eng.currentlyOpenGoals()) {
                if (g.operationKind() == OperationKind.FACILITY_VERIFY
                        || g.operationKind() == OperationKind.FIELD_NODE_VISIT
                        || g.operationKind() == OperationKind.MULTI_NODE_SAMPLE_VERIFY
                        || g.operationKind() == OperationKind.NPC_INTERACT) return true;
            }
        }
        return false;
    }

    boolean isLaterChapterViewActive() {
        for (int ch = LaterChapterModels.MIN_CHAPTER_ID; ch <= LaterChapterModels.MAX_CHAPTER_ID; ch++) {
            if (ledger.isChapterOpen(ch) || ledger.isChapterCompleted(ch)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ discoverable player menu / view

    /** Returns true when a later chapter owns /wq next (open C9-C16, or C16 completed finale). */
    boolean sendNextViewIfCurrent(Player player) {
        if (player == null) return false;
        LaterChapterEngine eng = openLaterChapterEngine();
        if (eng == null) {
            if (ledger.isChapterCompleted(LaterChapterModels.MAX_CHAPTER_ID)) {
                player.sendMessage(Component.text("【第 16 章·黎明计划】", NamedTextColor.GOLD)
                        .append(Component.text("终章已真实完成；不新增第五时代/第五难度，奖励按既有账本规则处理。",
                                NamedTextColor.GREEN)));
                return true;
            }
            return false;
        }
        int ch = eng.chapterId();
        int era = LaterChapterModels.eraOf(ch);
        int stage = ledger.currentActiveStage(ch);
        int stages = eng.frozenContent().stageIds().size();
        player.sendMessage(Component.text("【第 " + ch + " 章 · 时代 " + (era + 1) + "】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + Math.max(stage, 0) + "/" + stages, NamedTextColor.WHITE)));
        if (!chapterHealthy(ch)) {
            player.sendMessage(Component.text("  ⚠ 激活上下文/账本/原生难度核验未通过，当前动作暂停；"
                    + "请按 /wq later status 查看阻塞。", NamedTextColor.RED));
        }
        for (LaterGoal g : eng.currentlyOpenGoals()) {
            int cur = ledger.goalCount(ch, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(g.goalId(), g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));
            line = appendGoalHint(line, eng, g);
            player.sendMessage(line);
        }
        if (ledger.pendingDonationTx().isPresent()) {
            player.sendMessage(Component.text("  ⚠ 存在待核对交付事务，等待管理员核对。", NamedTextColor.RED));
        }
        if (ledger.pendingHybridMedicalTx().isPresent()) {
            player.sendMessage(Component.text("  ⚠ 存在待核对医疗事务，等待管理员核对。", NamedTextColor.RED));
        }
        return true;
    }

    private Component appendGoalHint(Component line, LaterChapterEngine eng, LaterGoal g) {
        switch (g.operationKind()) {
            case DELIVER -> {
                String cmd = "/wq deliver " + g.goalId();
                return line.append(Component.text("需 " + g.itemMaterial() + "（原版无自定义元数据） ", NamedTextColor.GRAY))
                        .append(Component.text("[提交]", NamedTextColor.GREEN)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
            }
            case FACILITY_VERIFY -> {
                String cmd = "/wq verify " + g.goalId();
                return line.append(Component.text("现场只读核验（真实原版/SF/同拓扑，已加载区块） ", NamedTextColor.GRAY))
                        .append(Component.text("[现场核验]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
            }
            case FIELD_NODE_VISIT -> {
                String cmd = "/wq report " + g.goalId();
                return line.append(Component.text("自然步行到冻结站点后现场登记 ", NamedTextColor.GRAY))
                        .append(Component.text("[现场登记]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd + "（传送/重连落点无效）",
                                        NamedTextColor.YELLOW))));
            }
            case MULTI_NODE_SAMPLE_VERIFY -> {
                return line.append(Component.text("现场右键登记的真实节点标记（节点ID+位置+物理身份白名单；禁止坐标券/传送）",
                        NamedTextColor.GRAY));
            }
            case NPC_INTERACT -> {
                return line.append(Component.text("右键该站点已登记的真实 FancyNpcs 持久 NPC", NamedTextColor.GRAY));
            }
            case ADAPTER_ONE_OF_GROUP -> {
                LaterTrack medical = g.track(OperationKind.MEDICAL_EFFECTIVE_USE);
                String scene=eng.chapterId()==12?"船队航线沿岸64格护航清剿":eng.chapterId()==14?"变异僵尸标本（任意变种）或研究站周边48格清剿":"合格受管僵尸清剿";
                line=line.append(Component.text(scene+"；",NamedTextColor.AQUA));
                return line.append(Component.text(eng.isMedicalNativeEnabled()
                                ? "真实医疗有效救治 +16（C7 自然感染来源/消耗事务）或 合格托管僵尸清障 +3，共享上限"
                                : "医疗原生算子未启用（医疗轨阻塞）；可用合格托管僵尸清障 +3，共享上限",
                        NamedTextColor.GRAY));
            }
            case TEAM_PRODUCTION_ORDER -> {
                String cmd = "/wq later team register " + g.goalId();
                return line.append(Component.text("现场登记自己为 " + g.slimefunMachineId() + " 订单代表（单人可完成） ", NamedTextColor.GRAY))
                        .append(Component.text("[登记本人]", NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(cmd)));

            }
            case BOAT_ROUTE_RUN, VOYAGE_WATER_CHUNKS -> {
                return line.append(Component.text("驾驶真实原版船在水面沿冻结航线航行（10 tick 低频采样；传送/离船/换世界/掉线立即清空进度）",
                        NamedTextColor.GRAY));
            }
            case NETWORK_IO_BATCH_PROOF -> {
                String cmd = "/wq later window start c10";
                String state = c10Adapter == null ? "未就绪 " + c10Blocked
                        : (c10Adapter.activeToken() == null ? "适配器就绪" : "窗口观测中");
                return line.append(Component.text("本机只读自动合成窗口（" + state + "） ", NamedTextColor.GRAY))
                        .append(Component.text("[开启窗口]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
            }
            case ENERGY_GRID_LOAD_PROOF -> {
                String cmd = "/wq later window start c13";
                String state = c13Adapter == null ? "未就绪 " + c13Blocked
                        : (c13Adapter.activeToken() == null ? "适配器就绪" : "窗口观测中");
                return line.append(Component.text("本机只读电网连续负载窗口（" + state + "） ", NamedTextColor.GRAY))
                        .append(Component.text("[开启窗口]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
            }
            case CONTROLLED_DEFENSE_EVENT -> {
                String siteId = g.siteRefs().isEmpty() ? "" : g.siteRefs().get(0);
                String cmd = "/wq defense start " + siteId;
                return line.append(Component.text("受控站防（复用同一 RegionSpawnBudget lease/DefenseEvent） ", NamedTextColor.GRAY))
                        .append(Component.text("[防守入口]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
            }
            case CONTROLLED_ELITE_OR_MINIBOSS_EVENT -> {
                String cmd = "/wq later-elite start " + g.goalId();
                return line.append(Component.text("受控精英/小Boss（同一 lease/共享有效伤害权重） ", NamedTextColor.GRAY))
                        .append(Component.text("[精英入口]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
            }
            case DEFENSE_BONUS_CONDITION -> {
                return line.append(Component.text("主防守真实成功且核心零损伤时自动判定（可选，不阻塞主线）", NamedTextColor.GRAY));
            }
            case VALID_COMBAT_KILL -> {
                return line.append(Component.text("真实合格托管僵尸战斗击杀（自然来源/直接玩家伤害/近期记录）", NamedTextColor.GRAY));
            }
            default -> {
                return line;
            }
        }
    }

    // ------------------------------------------------------------------ result notification helpers

    private void notifyProgress(Player player, LaterResult res) {
        if (res == null) return;
        if (res.credited()) {
            if (player != null && plugin instanceof WastelandProgression wp) wp.refreshLandAfterContribution(player);
            if (player != null && player.isOnline()) {
                String suffix = res.delta() > 0 ? " (" + res.newCount() + "/" + res.target() + ")" : "";
                player.sendMessage(Component.text("【后段进度】", NamedTextColor.GREEN)
                        .append(Component.text(friendlyMessage(res) + suffix, NamedTextColor.WHITE)));
            }
            if (res.chapterCompleted()) {
                Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                        .append(Component.text("后段章节已完成；主线程将按真实难度与安全黎明自动推进/过章（不发放额外奖励池）。",
                                NamedTextColor.GREEN)));
            }
        } else if (player != null && player.isOnline()) {
            player.sendMessage(Component.text("【后段】" + friendlyMessage(res), NamedTextColor.YELLOW));
        }
    }

    private static String codeOf(LaterResult r) {
        return r == null || r.code() == null ? "" : r.code();
    }

    private static String friendlyMessage(LaterResult r) {
        if (r == null) return "";
        String code = codeOf(r);
        if (code.equals("UNCERTAIN_PENDING") || code.equals("COMMIT_FAILED")
                || code.equals("LEDGER_FAULT") || code.equals("RESOLVE_FAILED")) {
            return "操作暂未确认，已保留待管理员核对，请勿重复提交。";
        }
        if (code.equals(LaterChapterEngine.CODE_MEDICAL_UNOBSERVABLE_PENDING)
                || code.equals(LaterChapterEngine.CODE_MEDICAL_DIFF_UNCERTAIN_PENDING)) {
            return "药品使用结果暂无法确认，已保留待管理员核对（未计分），请勿重复使用。";
        }
        String msg = r.message() == null ? "" : r.message();
        msg = msg.replaceAll("later-c\\d+-don-[A-Za-z0-9-]+", "待核对事务")
                .replaceAll("later:c\\d+:[A-Za-z0-9_.:-]+", "待核对事务")
                .replaceAll("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "待核对事务");
        return msg;
    }

    String debugStatus() {
        return LOG_PREFIX + " closed=" + closed + " fault=" + runtimeFault
                + " era=" + ledger.currentEra() + " transition=" + ledger.eraTransitionState()
                + " engines=" + engines.keySet() + " node=" + nodeInteractionActive
                + " medical=" + medicalActive + " boatRoute=" + boatRouteOpen + " boatVoyage=" + boatVoyageOpen
                + " c10=" + (c10Adapter != null) + (c10Blocked.isEmpty() ? "" : "(" + c10Blocked + ")")
                + " c13=" + (c13Adapter != null) + (c13Blocked.isEmpty() ? "" : "(" + c13Blocked + ")")
                + " blocked=" + progressBlockedReason;
    }

    // ------------------------------------------------------------------ Bukkit adapters / territory / close

    private final class LaterBukkitDonationGateway implements DonationInventoryGateway {
        private final Player player;

        LaterBukkitDonationGateway(Player player) {
            this.player = player;
        }

        @Override
        public int countPlainMaterial(UUID playerUuid, String materialName) {
            if (playerUuid == null || player == null || !playerUuid.equals(player.getUniqueId())) return 0;
            Material mat = Material.matchMaterial(materialName);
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
            Material mat = Material.matchMaterial(materialName);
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
                plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " uncertain later donation debit/saveData failure", ex);
                throw new UncertainDebitException("inventory debit/saveData uncertain", ex);
            }
        }
    }

    /** Fail-closed LandClaim scope resolution; an unavailable claim API never counts as a public zone. */
    private static final class LaterLandClaimTerritoryPolicy implements TerritoryPolicy {
        @Override
        public FacilityScope claimScopeAt(String world, int x, int y, int z, UUID player) {
            try {
                if (Bukkit.getServer() == null
                        || !Bukkit.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin")) return null;
                LandClaimAPI api = LandClaimAPI.getInstance();
                if (api == null) return null;
                ClaimProfile claim = api.getClaimAt(world, x >> 4, z >> 4);
                if (claim == null || claim.isAdminClaim()) return FacilityScope.unclaimed();
                if (api.isOwner(claim, player) || api.isMember(claim, player) || api.isTrusted(claim, player)) {
                    String id = claim.getOwnerId() + ":" + (claim.getName() == null ? "" : claim.getName());
                    return FacilityScope.ownClaim(id);
                }
                return FacilityScope.foreignClaim();
            } catch (RuntimeException | LinkageError ex) {
                return null;
            }
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        clearCachedFlags();
        registeredTeams.clear();
        registeredTeamSince.clear();
        c9Finishes.clear();
        if (tickTask != null) {
            try { tickTask.cancel(); } catch (RuntimeException ignored) { }
            tickTask = null;
        }
        if (boatSampleTask != null) {
            try { boatSampleTask.cancel(); } catch (RuntimeException ignored) { }
            boatSampleTask = null;
        }
        closeC10();
        closeC13();
        LaterNativeWorldBridge wb = worldBridge;
        worldBridge = null;
        if (wb != null) {
            try { wb.close(); } catch (RuntimeException | LinkageError ignored) { }
        }
        LaterNativeC9Bridge cb = c9Bridge;
        c9Bridge = null;
        if (cb != null) {
            try { cb.close(); } catch (RuntimeException | LinkageError ignored) { }
        }
        engine9 = null;
        engines.clear();
        pendingRules.clear();
        compileBlocked.clear();
        arrivalGuarded.clear();
        walkObservedAt.clear();
        trackedBoatPlayers.clear();
        lastBoatProgress.clear();
    }
}

