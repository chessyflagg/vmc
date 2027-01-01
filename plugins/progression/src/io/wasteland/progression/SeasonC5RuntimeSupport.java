package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.operations.CraftingOperation;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityPrecheck;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C4WiringPolicy;
import io.wasteland.progression.era1.Era1C4WiringPolicy.TeamFacilitySpec;
import io.wasteland.progression.era2.C5RecipePolicy;
import io.wasteland.progression.era2.Era2C5Catalog;
import io.wasteland.progression.era2.Era2C5Engine;
import io.wasteland.progression.era2.Era2C5Engine.C5Result;
import io.wasteland.progression.era2.Era2C5Models;
import io.wasteland.progression.era2.Era2C5Models.C5Goal;
import io.wasteland.progression.era2.Era2C5Models.C5MachineRegistration;
import io.wasteland.progression.era2.Era2C5Models.C5MachineSnapshot;
import io.wasteland.progression.era2.Era2C5Models.C5Site;
import io.wasteland.progression.era2.Era2C5Models.CompiledC5;
import io.wasteland.progression.era2.Era2C5Models.GoalOperation;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import io.wasteland.progression.era2.Era2C5OpenGate;
import io.wasteland.progression.era2.Era2C5SiteFixture;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonPluginGate;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.logging.Level;
import me.mrCookieSlime.Slimefun.api.BlockStorage;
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
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Isolated Root-runtime support for the Era II C5 native vertical slice.
 *
 * <p>Owns only C5 runtime composition: explicit config/fixture, C5 chapter opening gate invocation,
 * real Slimefun machine bridge handoff, main-thread world/block-storage/team verification, and concise
 * Chinese command/UI helpers. It NEVER auto-opens C5 on construction, NEVER writes a contribution at
 * startup, NEVER opens legacy CampaignLedger/Expansion/P2A and NEVER touches C4 frozen rules or reward
 * pools. When config/authorization is incomplete the constructor fails closed (no support bound).
 */
final class SeasonC5RuntimeSupport implements Listener, AutoCloseable {
    static final String LOG_PREFIX = "[P3-Era2-C5]";
    static final String CONFIG_CANDIDATE_JSON = "qa-era2-c5-candidate-json";
    static final String CONFIG_ENGINEER_NPC_ID = "qa-era2-c5-engineer-npc-id";
    static final String CONFIG_ENGINEER_LOCATION = "qa-era2-c5-engineer-location";
    static final String CONFIG_WORKSHOP_SITE = "qa-era2-c5-workshop-site";
    static final String CONFIG_TEAM_FURNACE = "qa-era2-c5-team-furnace";
    static final String CONFIG_TEAM_GRINDER = "qa-era2-c5-team-grinder";
    static final String CONFIG_TEAM_REPRESENTATIVE = "qa-era2-c5-team-representative";
    static final String CONFIG_TEAM_MEMBERS = "qa-era2-c5-team-members";
    static final String CONFIG_FURNACE_RECIPES = "qa-era2-c5-furnace-recipes";
    static final String CONFIG_GRINDER_RECIPES = "qa-era2-c5-grinder-recipes";
    // P3-109 explicit production keys (never reuse qa-* switches as production gates).
    static final String CONFIG_PRODUCTION_CANDIDATE_JSON = "season-production-c5-candidate-json";
    static final String CONFIG_PRODUCTION_ENGINEER_NPC_ID = "season-production-c5-engineer-npc-id";
    static final String CONFIG_PRODUCTION_ENGINEER_LOCATION = "season-production-c5-engineer-location";
    static final String CONFIG_PRODUCTION_WORKSHOP_SITE = "season-production-c5-workshop-site";
    static final String CONFIG_PRODUCTION_TEAM_FURNACE = "season-production-c5-team-furnace";
    static final String CONFIG_PRODUCTION_TEAM_GRINDER = "season-production-c5-team-grinder";
    static final String CONFIG_PRODUCTION_TEAM_REPRESENTATIVE = "season-production-c5-team-representative";
    static final String CONFIG_PRODUCTION_TEAM_MEMBERS = "season-production-c5-team-members";
    static final String CONFIG_PRODUCTION_FURNACE_RECIPES = "season-production-c5-furnace-recipes";
    static final String CONFIG_PRODUCTION_GRINDER_RECIPES = "season-production-c5-grinder-recipes";

    private static final int FACILITY_SCAN_RADIUS = 6;
    private static final int FACILITY_SCAN_DY_MIN = -2;
    private static final int FACILITY_SCAN_DY_MAX = 4;

    private final JavaPlugin plugin;
    private final SeasonLedger ledger;
    private final String world;
    private final SeasonC8SharedRuntime c4Support;
    private final boolean qaAuthorized;
    private final boolean authorized;
    private final boolean productionMode;
    private final SeasonActorPolicy actorPolicy;
    private final TerritoryPolicy territory;
    private final C5RecipePolicy recipePolicy;
    private final TeamFacilitySpec furnaceFacility;
    private final TeamFacilitySpec grinderFacility;
    private final UUID teamRepresentative;
    private final ProductionFacilityTeam productionTeam=new ProductionFacilityTeam();
    private final Set<UUID> teamMembers;
    private final ArrayBlockingQueue<C5MachineSnapshot> inbound =
            new ArrayBlockingQueue<>(Era2C5Models.MAX_PENDING_MACHINE_SNAPSHOTS);

    private FrozenChapterRules pendingC5Rules;
    private volatile Era2C5Engine engine;
    private volatile C5OperationEvidenceExtractor evidenceExtractor = op -> C5OperationEvidenceExtractor.ItemEvidence.copyStacks(op.getIngredients());
    private SeasonC5MachineBridge machineBridge;
    private BukkitTask ticker;
    private volatile boolean eventAccepting;
    private volatile boolean closed;
    private boolean runtimeFault;

    SeasonC5RuntimeSupport(
            JavaPlugin plugin,
            NativeEra1C1Service service,
            SeasonLedger ledger,
            String world,
            SeasonC4RuntimeSupport c4Support,
            boolean qaC5Authorized) {
        this(plugin, service, ledger, world, (SeasonC8SharedRuntime) c4Support, qaC5Authorized,
                SeasonActorPolicy.qaOnly(), false);
    }

    /** P3-109 production-capable constructor: explicit actor policy + exact shared production services. */
    SeasonC5RuntimeSupport(
            JavaPlugin plugin,
            NativeEra1C1Service service,
            SeasonLedger ledger,
            String world,
            SeasonC8SharedRuntime c4Support,
            boolean authorizedFlag,
            SeasonActorPolicy actorPolicy,
            boolean productionMode) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(service, "service");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.world = world == null ? "" : world.trim();
        this.c4Support = c4Support;
        this.productionMode = productionMode;
        this.qaAuthorized = authorizedFlag && !productionMode;
        this.authorized = productionMode || authorizedFlag;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        if (!authorized) throw new IllegalStateException("C5 isolated QA / production authorization missing");
        if (productionMode && c4Support == null) throw new IllegalStateException("production C5 requires shared production runtime view");
        if (!Era2C5Models.REQUIRED_WORLD.equals(this.world)) {
            throw new IllegalStateException("C5 runtime requires world=" + Era2C5Models.REQUIRED_WORLD);
        }
        this.territory = new C5LandClaimTerritoryPolicy();
        this.recipePolicy = C5RecipePolicy.parseConfig(
                configString(CONFIG_FURNACE_RECIPES, CONFIG_PRODUCTION_FURNACE_RECIPES),
                configString(CONFIG_GRINDER_RECIPES, CONFIG_PRODUCTION_GRINDER_RECIPES));
        this.furnaceFacility = requireTeamFacility(CONFIG_TEAM_FURNACE, CONFIG_PRODUCTION_TEAM_FURNACE, Era2C5Models.MACHINE_ELECTRIC_FURNACE);
        this.grinderFacility = requireTeamFacility(CONFIG_TEAM_GRINDER, CONFIG_PRODUCTION_TEAM_GRINDER, Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER);
        this.teamRepresentative = productionMode?null:requireUuid(
                configKey(CONFIG_TEAM_REPRESENTATIVE, CONFIG_PRODUCTION_TEAM_REPRESENTATIVE),
                configString(CONFIG_TEAM_REPRESENTATIVE, CONFIG_PRODUCTION_TEAM_REPRESENTATIVE));
        this.teamMembers = productionMode?Set.of():requireMembers(
                configKey(CONFIG_TEAM_MEMBERS, CONFIG_PRODUCTION_TEAM_MEMBERS),
                configString(CONFIG_TEAM_MEMBERS, CONFIG_PRODUCTION_TEAM_MEMBERS));
        if (!productionMode && !this.teamMembers.contains(this.teamRepresentative)) {
            throw new IllegalStateException("C5 team representative must be one of the explicit team members");
        }


        if (ledger.frozenRules(Era2C5Models.CHAPTER_ID).isPresent()) {
            // Cold restart of an already frozen C5 chapter: decode only from the ledger binding.
            try {
                this.engine = new Era2C5Engine(ledger, territory, recipePolicy, null, actorPolicy);
                requireExpectedContentMode(this.engine.frozenC5().mode());
            } catch (RuntimeException ex) {
                throw new IllegalStateException("existing frozen C5 content refused: " + ex.getMessage(), ex);
            }
        } else {
            // Not opened yet: compile reviewable rules with Root's explicit fixture, but DO NOT open!
            String candidateRaw = configString(CONFIG_CANDIDATE_JSON, CONFIG_PRODUCTION_CANDIDATE_JSON);
            String engineerNpcId = configString(CONFIG_ENGINEER_NPC_ID, CONFIG_PRODUCTION_ENGINEER_NPC_ID);
            double[] engineer = parseCoordTriple(configString(CONFIG_ENGINEER_LOCATION, CONFIG_PRODUCTION_ENGINEER_LOCATION));
            double[] workshop = parseCoordTriple(configString(CONFIG_WORKSHOP_SITE, CONFIG_PRODUCTION_WORKSHOP_SITE));
            if (candidateRaw == null || candidateRaw.isBlank()) {
                throw new IllegalStateException("missing " + configKey(CONFIG_CANDIDATE_JSON, CONFIG_PRODUCTION_CANDIDATE_JSON) + " for C5 freeze");
            }
            if (engineerNpcId == null || engineerNpcId.isBlank()) {
                throw new IllegalStateException("missing " + configKey(CONFIG_ENGINEER_NPC_ID, CONFIG_PRODUCTION_ENGINEER_NPC_ID) + " for C5 explicit fixture");
            }
            if (engineer == null || workshop == null) {
                throw new IllegalStateException("missing/invalid explicit fixture coordinates for C5");
            }
            try {
                Path path = Path.of(candidateRaw.trim()).toAbsolutePath().normalize();
                Era2C5SiteFixture fixture = Era2C5SiteFixture.of(
                        this.world, engineerNpcId.trim(),
                        engineer[0], engineer[1], engineer[2],
                        workshop[0], workshop[1], workshop[2]);
                CompiledC5 compiled = productionMode
                        ? Era2C5Catalog.compileProductionFromFullSeason(path, ledger.activeSeasonId(), fixture)
                        : Era2C5Catalog.compileFromFullSeason(path, ledger.activeSeasonId(), fixture);
                this.pendingC5Rules = compiled.frozenRules();
                plugin.getLogger().info(LOG_PREFIX + " C5 candidate compiled (NOT opened automatically): mode="
                        + compiled.content().mode() + " signature=" + compiled.contentSignature()
                        + " engineerNpc=" + fixture.engineerNpcId());
            } catch (RuntimeException ex) {
                throw new IllegalStateException("C5 candidate/fixture refused (fail-closed): " + ex.getMessage(), ex);
            }
        }

        // An already-open C5 is not permission to accept actions if native difficulty failed cold startup.
        // Completed C5 stays readable at a later era; only an open chapter needs era=1 proof.
        if (ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)
                && (c4Support == null || !c4Support.verifyC5PrerequisiteDifficulty())) {
            throw new IllegalStateException("C5 cold native difficulty unavailable; mutation bridge not registered");
        }
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        this.machineBridge = new SeasonC5MachineBridge(plugin, this);
        this.ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
        syncEventAccepting();
        if (this.engine != null) resyncOnlineArrivals();
        plugin.getLogger().info(LOG_PREFIX + " runtime ready: engine=" + (engine != null)
                + " c5Open=" + ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)
                + " pendingRules=" + (pendingC5Rules != null)
                + " recipes(furnace=" + recipePolicy.recipeCount(Era2C5Models.MACHINE_ELECTRIC_FURNACE)
                + ", grinder=" + recipePolicy.recipeCount(Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER) + ")"
                + " inputExtractor=" + evidenceExtractor.getClass().getSimpleName());
    }

    private void requireExpectedContentMode(String actualMode) {
        String expected = productionMode ? Era2C5Models.MODE_PRODUCTION_CANONICAL : Era2C5Models.MODE_TEST_ONLY_SYNTHETIC;
        if (!expected.equals(actualMode)) {
            throw new IllegalStateException("C5 content mode mismatch: expected " + expected + " got " + actualMode);
        }
    }

    private String configKey(String qaKey, String productionKey) {
        return productionMode ? productionKey : qaKey;
    }

    private String configString(String qaKey, String productionKey) {
        return plugin.getConfig().getString(configKey(qaKey, productionKey), "");
    }

    private TeamFacilitySpec requireTeamFacility(String qaKey, String productionKey, String expectedMachineId) {
        String key = configKey(qaKey, productionKey);
        TeamFacilitySpec spec = Era1C4WiringPolicy.parseTeamFacility(plugin.getConfig().getString(key, null));
        if (spec == null) throw new IllegalStateException("missing/invalid " + key + " (world,x,y,z,machineId,teamId)");
        if (!world.equals(spec.world())) throw new IllegalStateException(key + " world must equal " + world);
        if (!expectedMachineId.equals(spec.machineId())) {
            throw new IllegalStateException(key + " machineId must equal " + expectedMachineId);
        }
        return spec;
    }

    private static UUID requireUuid(String key, String raw) {
        UUID id = Era1C4WiringPolicy.parseUuid(raw);
        if (id == null) throw new IllegalStateException("missing/invalid " + key);
        return id;
    }

    private static Set<UUID> requireMembers(String key, String raw) {
        Set<UUID> members = Era1C4WiringPolicy.parseUuidList(raw);
        if (members == null) throw new IllegalStateException("missing/invalid " + key);
        return Set.copyOf(members);
    }

    private static double[] parseCoordTriple(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length != 3) return null;
        try {
            double x = Double.parseDouble(parts[0].trim());
            double y = Double.parseDouble(parts[1].trim());
            double z = Double.parseDouble(parts[2].trim());
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) return null;
            return new double[]{x, y, z};
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    // ------------------------------------------------------------------ explicit opening gate

    /** Explicit console/runtime action; never called from the constructor or a tick. */
    boolean tryOpenC5Chapter() {
        return openChapterOnMainThread().opened();
    }

    List<String> handleConsoleOpenCommand() {
        Era2C5OpenGate.Decision d = openChapterOnMainThread();
        return List.of(LOG_PREFIX + " " + d.code() + " " + d.message());
    }

    private Era2C5OpenGate.Decision openChapterOnMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            return Era2C5OpenGate.Decision.denied("NOT_MAIN_THREAD", "第 5 章开门仅允许在主线程执行。");
        }
        if (closed || runtimeFault) {
            return Era2C5OpenGate.Decision.denied("RUNTIME_FAULT", "第 5 章原生接线当前不可用，拒绝开门。");
        }
        if (ledger.frozenRules(Era2C5Models.CHAPTER_ID).isPresent()) {
            return Era2C5OpenGate.Decision.denied("ALREADY_OPEN", "第 5 章已冻结/开放，不重复开启。");
        }
        if (pendingC5Rules == null) {
            return Era2C5OpenGate.Decision.denied("C5_NOT_CONFIGURED", "第 5 章冻结规则尚未编译，拒绝开门。");
        }
        boolean nativeDifficultyVerified = c4Support != null && c4Support.verifyC5PrerequisiteDifficulty();
        Era2C5OpenGate.OpenProof proof = new Era2C5OpenGate.OpenProof(
                true, qaAuthorized, nativeDifficultyVerified,
                ledger.currentEra(), ledger.currentDifficulty(),
                nativeDifficultyVerified ? "native difficulty profile verified (era=1,difficulty=1)"
                        : "native difficulty verification unavailable or mismatched",
                productionMode && authorized);
        Era2C5OpenGate.Decision decision = Era2C5OpenGate.tryOpen(ledger, pendingC5Rules, proof);
        plugin.getLogger().info(LOG_PREFIX + " open decision " + decision.code() + ": " + decision.message());
        if (!decision.opened()) return decision;
        try {
            this.engine = new Era2C5Engine(ledger, territory, recipePolicy, null, actorPolicy);
            requireExpectedContentMode(this.engine.frozenC5().mode());
            this.pendingC5Rules = null;
            syncEventAccepting();
            resyncOnlineArrivals();
        } catch (RuntimeException ex) {
            runtimeFault = true;
            plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " C5 engine init failed after ledger open", ex);
            return Era2C5OpenGate.Decision.denied("ENGINE_INIT_FAILED",
                    "第 5 章已写入账本但运行时引擎初始化失败，需人工核对。");
        }
        return decision;
    }

    /** Optional Root binding for a javap-verified ingredient extractor (main thread, before machine activity). */
    void bindC5RecipeEvidenceExtractor(C5OperationEvidenceExtractor extractor) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        if (closed) throw new IllegalStateException("C5 runtime closed");
        Objects.requireNonNull(extractor, "extractor");
        this.evidenceExtractor = extractor;
    }

    // ------------------------------------------------------------------ async bridge boundary

    boolean acceptsAsyncC5Events() {
        return !closed && eventAccepting;
    }

    /** Async-safe: extracts immutable recipe inputs only; no world/ledger/player access. */
    Optional<List<RecipeItem>> extractC5RecipeInputs(CraftingOperation op) {
        C5OperationEvidenceExtractor extractor = this.evidenceExtractor;
        if (extractor == null || op == null) return Optional.empty();
        try {
            Optional<List<RecipeItem>> out = extractor.extract(op);
            return out == null ? Optional.empty() : out;
        } catch (RuntimeException | LinkageError ex) {
            return Optional.empty();
        }
    }

    /** Async-safe immutable registration prefilter, no world reads or player access. */
    boolean acceptsC5Facility(String worldName, int x, int y, int z, String machineId) {
        TeamFacilitySpec spec = Era2C5Models.MACHINE_ELECTRIC_FURNACE.equals(machineId) ? furnaceFacility
                : Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER.equals(machineId) ? grinderFacility : null;
        return spec != null && spec.world().equals(worldName) && spec.x() == x && spec.y() == y
                && spec.z() == z && spec.machineId().equals(machineId);
    }

    /** Async-safe bounded handoff; no Bukkit/world/ledger access. */
    boolean acceptAsyncC5Snapshot(C5MachineSnapshot snapshot) {
        if (closed || !eventAccepting || snapshot == null) return false;
        if(productionMode&&!productionTeam.accepts(snapshot.observedEpochMs()))return false;
        return inbound.offer(snapshot);
    }

    private void syncEventAccepting() {
        Era2C5Engine e = engine;
        eventAccepting = !closed && !runtimeFault && e != null && ledger.isChapterOpen(Era2C5Models.CHAPTER_ID) && c4Support != null && c4Support.c5RuntimeHealthy();
    }

    // ------------------------------------------------------------------ main-thread consumer

    private void tick() {
        if (closed) return;
        if (runtimeFault) {
            inbound.clear();
            return;
        }
        Era2C5Engine eng = engine;
        if (eng == null) {
            inbound.clear();
            syncEventAccepting();
            return;
        }
        syncEventAccepting();
        if (inbound.isEmpty() || !eventAccepting) {
            if (!eventAccepting) inbound.clear();
            return;
        }
        Map<String, C5MachineRegistration> registrations = null;
        C5MachineSnapshot snapshot;
        for (int i = 0; i < Era2C5Models.MAX_PENDING_MACHINE_SNAPSHOTS && (snapshot = inbound.poll()) != null; i++) {
            try {
                if (!eventAccepting || productionMode&&!productionTeam.accepts(snapshot.observedEpochMs())) continue;
                long now = System.currentTimeMillis();
                long age = now - snapshot.observedEpochMs();
                if (age < 0 || age > 5000L) continue;
                if (!verifySnapshotOnMainThread(eng, snapshot)) continue;
                if (registrations == null) registrations = buildTeamRegistrations(eng);
                C5MachineRegistration registration = registrations.get(snapshot.facilityCoordKey());
                C5Result res = eng.onTeamProductionSnapshot(snapshot, registration);
                if (res.credited()) notifyC5TeamProgress(registration, res);
                else plugin.getLogger().warning(LOG_PREFIX + " machine snapshot blocked: " + res.code());
            } catch (RuntimeException | LinkageError ex) {
                plugin.getLogger().log(Level.WARNING, LOG_PREFIX + " machine verification unavailable", ex);
            }
        }
    }

    /** Real main-thread world/block-storage validation of the exact machine block (never force-loads). */
    private boolean verifySnapshotOnMainThread(Era2C5Engine eng, C5MachineSnapshot snapshot) {
        if (!Bukkit.isPrimaryThread() || snapshot == null) return false;
        if (!eng.primaryWorld().equals(snapshot.worldName())) return false;
        World w = Bukkit.getWorld(snapshot.worldName());
        if (w == null) return false;
        int x = snapshot.blockX(), y = snapshot.blockY(), z = snapshot.blockZ();
        if (!w.isChunkLoaded(x >> 4, z >> 4)) return false;
        if (y < w.getMinHeight() || y >= w.getMaxHeight()) return false;
        Block block = w.getBlockAt(x, y, z);
        if (block.getType().isAir()) return false;
        return actualSlimefunMachineMatches(block, snapshot.machineSlimefunId());
    }

    private boolean actualSlimefunMachineMatches(Block block, String expectedMachineId) {
        if (block == null || expectedMachineId == null) return false;
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return false;
            if (com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.isBlockPendingRemove(block)) {
                return false;
            }
            var sf = com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getSlimefunItem(block.getLocation());
            if (sf == null) sf = BlockStorage.check(block);
            if (sf == null) {
                String id = BlockStorage.checkID(block);
                if (id != null) sf = SlimefunItem.getById(id);
            }
            return sf != null && !sf.isDisabled() && expectedMachineId.equals(sf.getId());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * Builds explicit team registrations ONLY from operator config + live main-thread block storage + real
     * same-claim ownership. No online-player count, nearby player or async event field can influence it.
     */
    UUID chapterProductionRepresentative(){return productionMode?productionTeam.representative():null;}
    boolean releaseProductionTeam(Player p){
        return productionMode&&c5PlayerAllowed(p)&&productionTeam.releaseWhenIdle(plugin,p,List.of(furnaceFacility,grinderFacility),inbound.isEmpty());
    }
    boolean registerProductionTeam(Player p) {
        if(!productionMode||!c5PlayerAllowed(p)||( !ledger.isGoalOpen(5,Era2C5Models.GOAL_TEAM_FURNACE_BATCH)
                && !ledger.isGoalOpen(5,Era2C5Models.GOAL_TEAM_GRINDER_BATCH)))return false;
        return productionTeam.registerWhenIdle(plugin,p,List.of(furnaceFacility,grinderFacility),inbound.isEmpty());
    }
    private Map<String, C5MachineRegistration> buildTeamRegistrations(Era2C5Engine eng) {
        UUID teamRepresentative=productionMode?productionTeam.representative():this.teamRepresentative;
        Set<UUID> teamMembers=productionMode?productionTeam.members():this.teamMembers;
        if (teamRepresentative == null || teamMembers == null || teamMembers.isEmpty()) return Map.of();
        Player representative = Bukkit.getPlayer(teamRepresentative);
        if (!c5PlayerAllowed(representative)) return Map.of();
        for (UUID member : teamMembers) {
            if (!actorPolicy.allowsSharedContributionIdentity(member)) return Map.of();
        }
        if (!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin")) return Map.of();
        if (LandClaimAPI.getInstance() == null) return Map.of();
        if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return Map.of();
        World w = Bukkit.getWorld(world);
        if (w == null) return Map.of();
        Map<String, C5MachineRegistration> out = new LinkedHashMap<>();
        for (TeamFacilitySpec spec : List.of(furnaceFacility, grinderFacility)) {
            if (spec == null || !world.equals(spec.world())) return Map.of();
            if (spec.y() < w.getMinHeight() || spec.y() >= w.getMaxHeight()) return Map.of();
            if (!w.isChunkLoaded(spec.x() >> 4, spec.z() >> 4)) return Map.of();
            Block block = w.getBlockAt(spec.x(), spec.y(), spec.z());
            if (block.getType().isAir()) return Map.of();
            if (!actualSlimefunMachineMatches(block, spec.machineId())) return Map.of();
            if (productionMode ? !ProductionFacilityTeam.isValidFacility(plugin,spec,teamRepresentative) : !Era1C4WiringPolicy.sameOwnedClaimForAll(territory, spec, teamRepresentative, teamMembers)) {
                return Map.of();
            }
            C5MachineRegistration registration = new C5MachineRegistration(
                    spec.world(), spec.x(), spec.y(), spec.z(), spec.machineId(), spec.teamId(),
                    teamRepresentative, teamMembers);
            out.put(registration.facilityKey(), registration);
        }
        return Map.copyOf(out);
    }

    private void resyncOnlineArrivals() {
        Era2C5Engine eng = engine;
        if (eng == null) return;
        long now = System.currentTimeMillis();
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (!actorPolicy.allowsPlayerAction(online.getUniqueId(), online.isOp())) continue;
            Location loc = online.getLocation();
            if (loc.getWorld() == null) continue;
            eng.recordTeleportDestination(online.getUniqueId(), now,
                    loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ());
        }
    }

    // ------------------------------------------------------------------ teleport / move arrival guards

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        Era2C5Engine eng = engine;
        if (closed || eng == null || event.getPlayer() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        if (!actorPolicy.allowsPlayerAction(id, event.getPlayer().isOp())) return;
        long now = System.currentTimeMillis();
        Location to = event.getTo();
        if (to != null && to.getWorld() != null) {
            eng.recordTeleportDestination(id, now, to.getWorld().getName(), to.getX(), to.getY(), to.getZ());
        } else {
            eng.recordTeleport(id, now);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (event instanceof PlayerTeleportEvent) return;
        Era2C5Engine eng = engine;
        if (closed || eng == null || event.getPlayer() == null || event.getTo() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        if (!actorPolicy.allowsPlayerAction(id, event.getPlayer().isOp())) return;
        Location to = event.getTo();
        if (to.getWorld() == null) return;
        eng.clearTeleportArrivalIfOutside(id, to.getWorld().getName(), to.getX(), to.getY(), to.getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Era2C5Engine eng = engine;
        if (closed || eng == null || event.getPlayer() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        if (!actorPolicy.allowsPlayerAction(id, event.getPlayer().isOp())) return;
        Location loc = event.getPlayer().getLocation();
        if (loc.getWorld() == null) return;
        eng.recordTeleportDestination(id, System.currentTimeMillis(),
                loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ());
    }

    // ------------------------------------------------------------------ NativeEra1C1Service routing

    void handleNativeNpcInteract(Player player, boolean registeredInNpcManager, String npcName, String npcId, Location npcLoc) {
        if (player == null || npcLoc == null || npcLoc.getWorld() == null) return;
        if (!c5PlayerAllowed(player)) {
            player.sendMessage(Component.text("缺少第 5 章操作权限，已拒绝。", NamedTextColor.RED));
            return;
        }
        Era2C5Engine eng = engine;
        if (eng == null || !ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            player.sendMessage(Component.text("第 5 章原生接线尚未就绪。", NamedTextColor.RED));
            return;
        }
        Location pLoc = player.getLocation();
        if (pLoc.getWorld() == null) return;
        C5Result res = eng.onNpcInteract(player.getUniqueId(), registeredInNpcManager, npcName, npcId,
                npcLoc.getWorld().getName(), npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                pLoc.getX(), pLoc.getY(), pLoc.getZ());
        if (res.credited()) notifyC5Progress(player, res);
        else player.sendMessage(Component.text("【营地工程师】" + res.message(), NamedTextColor.YELLOW));
    }

    void handleDonateCommand(Player p, String[] args) {
        if (p == null) return;
        if (!c5PlayerAllowed(p)) {
            p.sendMessage(Component.text("缺少第 5 章操作权限，已拒绝提交。", NamedTextColor.RED));
            return;
        }
        Era2C5Engine eng = engine;
        if (eng == null || !ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            p.sendMessage(Component.text("第 5 章原生接线尚未就绪。", NamedTextColor.RED));
            return;
        }
        if (args == null || args.length < 2 || args.length > 3) {
            p.sendMessage(Component.text("用法：/wq deliver <目标> [数量]（先执行 /wq next 查看可提交目标）。", NamedTextColor.YELLOW));
            return;
        }
        Integer amount = null;
        if (args.length == 3) {
            try {
                amount = Integer.parseInt(args[2]);
            } catch (NumberFormatException ex) {
                p.sendMessage(Component.text("数量必须为正整数。", NamedTextColor.RED));
                return;
            }
        }
        C5Result res = eng.onDonate(p.getUniqueId(), args[1], amount, new BukkitDonationGateway(p));
        if (res.credited()) notifyC5Progress(p, res);
        else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
    }

    void handleVerifyOrReportCommand(Player p, Location loc, String selector, long now) {
        if (p == null || loc == null || loc.getWorld() == null) return;
        if (!c5PlayerAllowed(p)) {
            p.sendMessage(Component.text("缺少第 5 章操作权限，已拒绝核验。", NamedTextColor.RED));
            return;
        }
        Era2C5Engine eng = engine;
        if (eng == null || !ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            p.sendMessage(Component.text("第 5 章原生接线尚未就绪。", NamedTextColor.RED));
            return;
        }
        String sel = selector == null ? "" : selector.trim().toLowerCase(Locale.ROOT);
        if (sel.equals("site") || sel.equals("workshop") || sel.equals("inspect")
                || sel.equals(Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE)) {
            handleWorkshopVisit(eng, p, loc, now);
            return;
        }
        if (sel.equals("rig") || sel.equals("smelt") || sel.equals("facility")
                || sel.equals(Era2C5Models.GOAL_VERIFY_SMELT_RIG)) {
            handleFacilityVerify(eng, p, Era2C5Models.GOAL_VERIFY_SMELT_RIG, loc, now);
            return;
        }
        if (sel.equals("solar") || sel.equals(Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY)) {
            handleFacilityVerify(eng, p, Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY, loc, now);
            return;
        }
        if (sel.equals("furnace") || sel.equals("grinder") || sel.equals("team_order")
                || sel.equals("engineer") || sel.equals("npc") || sel.equals("signoff")) {
            p.sendMessage(Component.text("第 5 章试产只接受真实电炉/电磨完成事件；领单与签收请右键营地工程师。", NamedTextColor.RED));
            return;
        }
        if (sel.isEmpty()) {
            if (ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE)) {
                handleWorkshopVisit(eng, p, loc, now);
            } else if (ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, Era2C5Models.GOAL_VERIFY_SMELT_RIG)) {
                handleFacilityVerify(eng, p, Era2C5Models.GOAL_VERIFY_SMELT_RIG, loc, now);
            } else {
                p.sendMessage(Component.text("第 5 章现场登记：/wq report site；设施核验：/wq verify rig 或 /wq verify solar。", NamedTextColor.YELLOW));
            }
            return;
        }
        p.sendMessage(Component.text("未知第 5 章核验目标：" + selector + "（可用 /wq report site、/wq verify rig|solar）。", NamedTextColor.YELLOW));
    }

    private void handleWorkshopVisit(Era2C5Engine eng, Player p, Location loc, long now) {
        World w = loc.getWorld();
        C5Site site = eng.workshopSite();
        boolean chunkLoaded = false;
        if (w != null && site != null && site.worldName().equals(w.getName())) {
            int sx = (int) Math.floor(site.x());
            int sz = (int) Math.floor(site.z());
            chunkLoaded = w.isChunkLoaded(sx >> 4, sz >> 4)
                    && w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        }
        C5Result res = eng.onInspectWorkshopSite(p.getUniqueId(), w == null ? "" : w.getName(),
                loc.getX(), loc.getY(), loc.getZ(), false, chunkLoaded, now);
        if (res.credited()) notifyC5Progress(p, res);
        else p.sendMessage(Component.text("【第 5 章·工坊现场】" + res.message(), NamedTextColor.YELLOW));
    }

    private void handleFacilityVerify(Era2C5Engine eng, Player p, String goalId, Location loc, long now) {
        World w = loc.getWorld();
        C5Site site = eng.workshopSite();
        if (w == null || site == null || !site.worldName().equals(w.getName())) {
            p.sendMessage(Component.text("【第 5 章·工坊设施】当前世界与冻结工坊站点不匹配。", NamedTextColor.YELLOW));
            return;
        }
        double dx = loc.getX() - site.x(), dy = loc.getY() - site.y(), dz = loc.getZ() - site.z();
        if (dx * dx + dy * dy + dz * dz > Era2C5Engine.PUBLIC_ZONE_RADIUS * Era2C5Engine.PUBLIC_ZONE_RADIUS) {
            p.sendMessage(Component.text("【第 5 章·工坊设施】请靠近冶炼工坊（12 格内）再执行只读核验。", NamedTextColor.YELLOW));
            return;
        }
        int cx = (int) Math.floor(site.x());
        int cy = (int) Math.floor(site.y());
        int cz = (int) Math.floor(site.z());
        int minCx = (cx - FACILITY_SCAN_RADIUS) >> 4;
        int maxCx = (cx + FACILITY_SCAN_RADIUS) >> 4;
        int minCz = (cz - FACILITY_SCAN_RADIUS) >> 4;
        int maxCz = (cz + FACILITY_SCAN_RADIUS) >> 4;
        for (int ccx = minCx; ccx <= maxCx; ccx++) {
            for (int ccz = minCz; ccz <= maxCz; ccz++) {
                if (!w.isChunkLoaded(ccx, ccz)) {
                    p.sendMessage(Component.text("【第 5 章·工坊设施】核验范围内存在未加载区块；禁止强制加载，请先让区域自然加载后重试。", NamedTextColor.YELLOW));
                    return;
                }
            }
        }
        FacilityPrecheck pre = eng.precheckFacilityVerify(p.getUniqueId(), goalId, w.getName(), cx, cy, cz, now);
        if (!pre.allowed()) {
            p.sendMessage(Component.text("【第 5 章·工坊设施】" + pre.denial().message(), NamedTextColor.YELLOW));
            return;
        }
        Map<String, Integer> scanned = scanWorkshopSlimefunBlocks(w, cx, cy, cz, pre.scope(), p.getUniqueId(), eng);
        C5Result res = eng.completeFacilityVerify(p.getUniqueId(), goalId, pre.scope(), w.getName(),
                cx, cy, cz, scanned);
        if (res.credited()) notifyC5Progress(p, res);
        else p.sendMessage(Component.text("【第 5 章·工坊设施】" + res.message(), NamedTextColor.YELLOW));
    }

    /** Read-only loaded-chunk Slimefun block-storage scan restricted to the exact same workshop scope. */
    private Map<String, Integer> scanWorkshopSlimefunBlocks(
            World world, int cx, int cy, int cz, FacilityScope scope, UUID player, Era2C5Engine eng) {
        Map<String, Integer> counts = new HashMap<>();
        String worldName = world.getName();
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return counts;
            for (int dx = -FACILITY_SCAN_RADIUS; dx <= FACILITY_SCAN_RADIUS; dx++) {
                int bx = cx + dx;
                for (int dz = -FACILITY_SCAN_RADIUS; dz <= FACILITY_SCAN_RADIUS; dz++) {
                    int bz = cz + dz;
                    if (!world.isChunkLoaded(bx >> 4, bz >> 4)) continue;
                    if (!eng.columnMatchesFacilityScope(scope, worldName, bx, cy, bz, player)) continue;
                    for (int dy = FACILITY_SCAN_DY_MIN; dy <= FACILITY_SCAN_DY_MAX; dy++) {
                        int by = cy + dy;
                        if (by < world.getMinHeight() || by >= world.getMaxHeight()) continue;
                        Block block = world.getBlockAt(bx, by, bz);
                        if (block.getType().isAir()) continue;
                        if (com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.isBlockPendingRemove(block)) continue;
                        var sf = com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getSlimefunItem(block.getLocation());
                        if (sf == null) sf = BlockStorage.check(block);
                        if (sf == null) {
                            String id = BlockStorage.checkID(block);
                            if (id != null) sf = SlimefunItem.getById(id);
                        }
                        if (sf != null && !sf.isDisabled() && sf.getId() != null) {
                            counts.merge(sf.getId(), 1, Integer::sum);
                        }
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            return new HashMap<>();
        }
        return counts;
    }

    // ------------------------------------------------------------------ UI / progression messages (concise Chinese)

    void sendNextView(Player p) {
        if (p == null) return;
        Era2C5Engine eng = engine;
        if (eng == null || !ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            if (eng != null && ledger.isChapterCompleted(Era2C5Models.CHAPTER_ID)) {
                p.sendMessage(Component.text("【第 5 章·冶炼工坊】", NamedTextColor.GOLD)
                        .append(Component.text(" 已全部完成！第 6 章原生接线暂未启用，暂不开放。", NamedTextColor.GREEN)));
            } else {
                p.sendMessage(Component.text("第 5 章原生接线尚未就绪。", NamedTextColor.YELLOW));
            }
            return;
        }
        int stage = ledger.currentActiveStage(Era2C5Models.CHAPTER_ID);
        p.sendMessage(Component.text("【第 5 章·冶炼工坊】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + stage + "/4", NamedTextColor.WHITE)));
        for (C5Goal g : eng.currentlyOpenC5Goals()) {
            int cur = ledger.goalCount(Era2C5Models.CHAPTER_ID, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(Era2C5Engine.goalDisplayName(g.goalId()),
                            g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));
            if (g.operationKind() == GoalOperation.DELIVER && g.itemMaterial() != null) {
                String alias = Era2C5Engine.shortDonateAlias(g.goalId());
                String cmd = "/wq deliver " + alias;
                line = line.append(Component.text("需 ", NamedTextColor.GRAY))
                        .append(Component.translatable(NativeEra1C1Service.vanillaTranslationKey(g.itemMaterial()), NamedTextColor.YELLOW))
                        .append(Component.text(" ", NamedTextColor.GRAY))
                        .append(Component.text("[提交]", NamedTextColor.GREEN)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
            } else if (g.operationKind() == GoalOperation.FIELD_NODE_VISIT) {
                C5Site site = eng.workshopSite();
                String coord = site == null ? "" : "(" + (int) Math.floor(site.x()) + "," + (int) Math.floor(site.y()) + "," + (int) Math.floor(site.z()) + ")";
                line = line.append(Component.text("步行抵达 " + Era2C5Models.WORKSHOP_DISPLAY + coord + " ", NamedTextColor.GRAY))
                        .append(Component.text("[现场登记]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/wq report site"))
                                .hoverEvent(HoverEvent.showText(Component.text("步行抵达后点击或右键登记；传送落点无效", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == GoalOperation.FACILITY_VERIFY) {
                StringBuilder need = new StringBuilder();
                for (String c : g.slimefunComponents()) {
                    if (need.length() > 0) need.append("+");
                    need.append(Era2C5Engine.componentDisplayName(c));
                }
                boolean solar = Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY.equals(g.goalId());
                String cmd = solar ? "/wq verify solar" : "/wq verify rig";
                line = line.append(Component.text("同一权属内需 " + need + " ", NamedTextColor.GRAY))
                        .append(Component.text("[现场核验]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand(cmd))
                                .hoverEvent(HoverEvent.showText(Component.text("在工坊公共区或本人合法领地内只读核验真实 Slimefun 设施", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == GoalOperation.TEAM_PRODUCTION_ORDER) {
                line = line.append(Component.text("在登记工坊的" + Era2C5Engine.machineDisplayName(g.slimefunMachineId())
                        + "完成试产，贡献计入工单代表", NamedTextColor.GRAY));
            } else if (g.operationKind() == GoalOperation.NPC_INTERACT) {
                boolean signoff = Era2C5Models.GOAL_WORKSHOP_SIGNOFF.equals(g.goalId());
                line = line.append(Component.text(signoff
                        ? "完成全部前置后右键营地工程师签收" : "右键营地工程师接取任务", NamedTextColor.GRAY));
            }
            String guidance=MidgameGuide.hint(plugin,g.goalId(),"");
            if(!guidance.isBlank())line=line.append(Component.text(" · "+guidance,NamedTextColor.GRAY));
            p.sendMessage(line);
        }
        sendPendingWarningIfAny(p);
    }

    private void sendPendingWarningIfAny(Player p) {
        ledger.pendingDonationTx().ifPresent(tx -> p.sendMessage(
                Component.text("  ⚠ 存在待核对捐献事务：" + tx.txId() + "，等待管理员核对。", NamedTextColor.RED)));
    }

    private void notifyC5Progress(Player p, C5Result res) {
        if (p != null && plugin instanceof WastelandProgression wp) wp.refreshLandAfterContribution(p);
        if (p != null && p.isOnline()) {
            p.sendMessage(Component.text("【第 5 章进度】", NamedTextColor.GREEN)
                    .append(Component.text(res.message() + " (" + res.newCount() + "/" + res.target() + ")", NamedTextColor.WHITE)));
        }
        if (res.chapterCompleted()) {
            String nextLine = (res.c6Opened() || (plugin instanceof WastelandProgression wp && wp.tryOpenC6AfterC5()))
                    ? "第 6 章已开放。"
                    : "第 6 章原生接线暂未启用，暂不开放。";
            Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                    .append(Component.text("第 5 章「冶炼工坊」已完成！" + nextLine, NamedTextColor.GREEN)));
        }
    }

    private void notifyC5TeamProgress(C5MachineRegistration registration, C5Result res) {
        if (registration == null) return;
        Player representative = registration.teamRepresentative() == null ? null : Bukkit.getPlayer(registration.teamRepresentative());
        if (representative != null && representative.isOnline() && plugin instanceof WastelandProgression wp)
            wp.refreshLandAfterContribution(representative);
        Set<UUID> targets = new LinkedHashSet<>();
        if (registration.teamRepresentative() != null) targets.add(registration.teamRepresentative());
        targets.addAll(registration.teamMembers());
        for (UUID id : targets) {
            Player p = Bukkit.getPlayer(id);
            if (p == null || !p.isOnline()) continue;
            p.sendMessage(Component.text("【第 5 章进度】", NamedTextColor.GREEN)
                    .append(Component.text("团队试产批次已真实登记 " + res.newCount() + "/" + res.target()
                            + "（贡献计入登记代表）", NamedTextColor.WHITE)));
        }
        if (res.chapterCompleted()) {
            Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                    .append(Component.text("第 5 章「冶炼工坊」已完成！第 6 章原生接线暂未启用，暂不开放。", NamedTextColor.GREEN)));
        }
    }

    List<String> tabCompleteDonateGoals(String prefix) {
        String pfx = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        Era2C5Engine eng = engine;
        if (eng == null || !ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) return List.of();
        List<String> out = new ArrayList<>();
        for (C5Goal g : eng.currentlyOpenC5Goals()) {
            if (g.operationKind() != GoalOperation.DELIVER) continue;
            String alias = Era2C5Engine.shortDonateAlias(g.goalId());
            if (alias.startsWith(pfx)) out.add(alias);
        }
        return List.copyOf(out);
    }

    List<String> tabCompleteReportNodes() {
        if (engine == null || !ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) return List.of();
        return List.of("site", "workshop");
    }

    List<String> tabCompleteVerifyNodes() {
        if (engine == null || !ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) return List.of();
        return List.of("rig", "solar");
    }

    C5Result reconcilePendingDonation(String txId, boolean debited) {
        Era2C5Engine eng = engine;
        if (eng == null) return C5Result.denied("C5_NATIVE_NOT_READY", "第 5 章引擎不可用，拒绝核销捐献事务。");
        return eng.reconcilePendingDonation(txId, debited);
    }

    boolean isReadyForChapterFive() {
        return !closed && !runtimeFault && engine != null && ledger.isChapterOpen(Era2C5Models.CHAPTER_ID);
    }

    private boolean c5PlayerAllowed(Player p) {
        return !closed && !runtimeFault && c4Support != null && c4Support.c5RuntimeHealthy() && p != null && p.isOnline() && !p.isDead()
                && p.getGameMode() == GameMode.SURVIVAL
                && actorPolicy.allowsPlayerAction(p.getUniqueId(), p.isOp())
                && (!productionMode || (p.getWorld() != null && world.equals(p.getWorld().getName())))
                && p.hasPermission("wasteland.era2.c5");
    }

    // ------------------------------------------------------------------ Bukkit inventory / territory adapters

    private final class BukkitDonationGateway implements DonationInventoryGateway {
        private final Player player;

        BukkitDonationGateway(Player player) {
            this.player = player;
        }

        @Override
        public int countPlainMaterial(UUID playerUuid, String materialName) {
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
                plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " uncertain donation debit/saveData failure", ex);
                throw new UncertainDebitException("inventory debit/saveData uncertain", ex);
            }
        }
    }

    private static final class C5LandClaimTerritoryPolicy implements TerritoryPolicy {
        @Override
        public FacilityScope claimScopeAt(String world, int x, int y, int z, UUID player) {
            LandClaimAPI api = LandClaimAPI.getInstance();
            if (api == null) return FacilityScope.unclaimed();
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
        if (ticker != null) {
            try { ticker.cancel(); } catch (RuntimeException ignored) {}
            ticker = null;
        }
        if (machineBridge != null) {
            try { machineBridge.close(); } catch (RuntimeException ignored) {}
            machineBridge = null;
        }
        HandlerList.unregisterAll(this);
        inbound.clear();
        engine = null;
    }
}
