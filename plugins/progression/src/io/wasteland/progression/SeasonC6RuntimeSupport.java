package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.core.networks.energy.EnergyNet;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.era1.Era1C4WiringPolicy;
import io.wasteland.progression.era1.Era1C4WiringPolicy.TeamFacilitySpec;
import io.wasteland.progression.era1.Era1Models.SiteRef;
import io.wasteland.progression.era2.Era2C6Catalog;
import io.wasteland.progression.era2.Era2C6Engine;
import io.wasteland.progression.era2.Era2C6Engine.C6Result;
import io.wasteland.progression.era2.Era2C6Evidence.CoalBurnOperation;
import io.wasteland.progression.era2.Era2C6Evidence.CoalFacilityRegistration;
import io.wasteland.progression.era2.Era2C6Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C6Evidence.FacilityComponent;
import io.wasteland.progression.era2.Era2C6Evidence.FacilitySnapshot;
import io.wasteland.progression.era2.Era2C6Evidence.KillOrigin;
import io.wasteland.progression.era2.Era2C6Evidence.LanternPlacement;
import io.wasteland.progression.era2.Era2C6Evidence.LanternPresence;
import io.wasteland.progression.era2.Era2C6Evidence.LanternRemoval;
import io.wasteland.progression.era2.Era2C6Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C6Evidence.SignoffSnapshot;
import io.wasteland.progression.era2.Era2C6Evidence.SiteVisit;
import io.wasteland.progression.era2.Era2C6Models;
import io.wasteland.progression.era2.Era2C6Models.C6Goal;
import io.wasteland.progression.era2.Era2C6Models.C6Site;
import io.wasteland.progression.era2.Era2C6Models.CompiledC6;
import io.wasteland.progression.era2.Era2C6Models.GoalOperation;
import io.wasteland.progression.era2.Era2C6OpenGate;
import io.wasteland.progression.era2.Era2C6SiteFixture;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonPluginGate;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Isolated Root-runtime support for the Era II C6 ("点亮营地") native vertical slice.
 *
 * <p>Owns ONLY C6 runtime composition: explicit read-only QA fixture/config, explicit C6 opening gate
 * invocation, real Slimefun COAL_GENERATOR {@code FuelOperation} bridge handoff, main-thread
 * world/block-storage/EnergyNet/LandClaim/team verification and concise Chinese UI/tab helpers.
 *
 * <p>Boundaries kept on purpose:
 * <ul>
 *   <li>NEVER auto-opens C6 on construction; opening is an explicit console action and only the existing
 *       {@link Era2C6OpenGate} may freeze C6 in the existing ledger.</li>
 *   <li>NEVER writes a contribution at startup, NEVER creates a second ledger, NEVER opens C7, NEVER grants
 *       rewards (the frozen C6 shared pool stays empty), NEVER modifies C1-C5 rules or the legacy campaign.</li>
 *   <li>Reads frozen C6 ONLY from the ledger binding on cold start; external candidate JSON is read only while
 *       C6 is not yet frozen (to compile reviewable pending rules that are NOT written until an explicit open).</li>
 *   <li>Registers NO central duplicate listeners/cycles: NPC, teleport, move, join, block place/break, donation,
 *       damage/death and UI/tab are package-private methods for Root to call from the single existing central
 *       listeners. The only listener owned here is the dedicated C6 coal {@code FuelOperation} bridge, and it is
 *       registered only after C6 is genuinely open AND native difficulty has been verified on the main thread.
 *       The only scheduled task is a low-frequency (10-tick, not per-tick) bounded coal-queue drain, cancelled on
 *       close; Root may instead call {@link #drainPendingCoalOperations()} from its own main-thread consumer.</li>
 * </ul>
 */
final class SeasonC6RuntimeSupport implements Listener, AutoCloseable {
    static final String LOG_PREFIX = "[P3-Era2-C6]";
    static final String CONFIG_CANDIDATE_JSON = "qa-era2-c6-candidate-json";
    static final String CONFIG_ENGINEER_NPC_ID = "qa-era2-c6-engineer-npc-id";
    static final String CONFIG_ENGINEER_LOCATION = "qa-era2-c6-engineer-location";
    static final String CONFIG_HUB_SITE = "qa-era2-c6-hub-site";
    static final String CONFIG_TERMINAL_SITE = "qa-era2-c6-terminal-site";
    static final String CONFIG_COAL_GENERATOR = "qa-era2-c6-coal-generator";
    static final String CONFIG_ENERGY_REGULATOR = "qa-era2-c6-energy-regulator";
    static final String CONFIG_TEAM_REPRESENTATIVE = "qa-era2-c6-team-representative";
    static final String CONFIG_TEAM_MEMBERS = "qa-era2-c6-team-members";
    static final String CONFIG_LANTERN_ZONE = "qa-era2-c6-lantern-zone";
    // P3-109 explicit production keys (never reuse qa-* switches as production gates).
    static final String CONFIG_PRODUCTION_CANDIDATE_JSON = "season-production-c6-candidate-json";
    static final String CONFIG_PRODUCTION_ENGINEER_NPC_ID = "season-production-c6-engineer-npc-id";
    static final String CONFIG_PRODUCTION_ENGINEER_LOCATION = "season-production-c6-engineer-location";
    static final String CONFIG_PRODUCTION_HUB_SITE = "season-production-c6-hub-site";
    static final String CONFIG_PRODUCTION_TERMINAL_SITE = "season-production-c6-terminal-site";
    static final String CONFIG_PRODUCTION_COAL_GENERATOR = "season-production-c6-coal-generator";
    static final String CONFIG_PRODUCTION_ENERGY_REGULATOR = "season-production-c6-energy-regulator";
    static final String CONFIG_PRODUCTION_TEAM_REPRESENTATIVE = "season-production-c6-team-representative";
    static final String CONFIG_PRODUCTION_TEAM_MEMBERS = "season-production-c6-team-members";
    static final String CONFIG_PRODUCTION_LANTERN_ZONE = "season-production-c6-lantern-zone";

    private static final long COAL_OPERATION_MAX_AGE_MS = 5000L;
    private static final long COAL_DRAIN_PERIOD_TICKS = 10L;
    private static final int MAX_LANTERN_SCAN_RESULTS = 32;
    private static final int MAX_PRESENT_LANTERNS = 64;
    private static final double MAX_FIXTURE_COORD = 30_000_000.0;
    private static final String UUID_REGEX =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    /** Explicit QA lantern box (inclusive); must lie completely inside the frozen hub 12-block zone. */
    record LanternZone(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }
    }

    private record HubProof(FacilityScope scope, List<FacilityComponent> components) {}

    private final JavaPlugin plugin;
    private final NativeEra1C1Service service;
    private final SeasonLedger ledger;
    private final String world;
    private final SeasonC8SharedRuntime c4Support;
    private final boolean qaAuthorized;
    private final boolean authorized;
    private final boolean productionMode;
    private final SeasonActorPolicy actorPolicy;
    private final TerritoryPolicy territory;
    private final String engineerNpcId;
    private final double[] engineerCoord;
    private final double[] hubCoord;
    private final double[] terminalCoord;
    private final TeamFacilitySpec coalFacility;
    private final TeamFacilitySpec regulatorFacility;
    private final UUID teamRepresentative;
    private final ProductionFacilityTeam productionTeam=new ProductionFacilityTeam();
    private final Set<UUID> teamMembers;
    private final LanternZone lanternZone;
    private final ArrayBlockingQueue<CoalBurnOperation> inbound =
            new ArrayBlockingQueue<>(Era2C6Engine.MAX_PENDING_COAL_OPERATIONS);

    private FrozenChapterRules pendingC6Rules;
    private volatile Era2C6Engine engine;
    private volatile SeasonC6MachineBridge machineBridge;
    private BukkitTask coalDrainTask;
    private volatile boolean eventAccepting;
    private volatile boolean coalEventAccepting;
    private volatile boolean closed;
    private boolean runtimeFault;

    SeasonC6RuntimeSupport(
            JavaPlugin plugin,
            NativeEra1C1Service service,
            SeasonLedger ledger,
            String world,
            SeasonC4RuntimeSupport c4Support,
            boolean qaC6Authorized) {
        this(plugin, service, ledger, world, (SeasonC8SharedRuntime) c4Support, qaC6Authorized,
                SeasonActorPolicy.qaOnly(), false);
    }

    /** P3-109 production-capable constructor: explicit actor policy + exact shared production services. */
    SeasonC6RuntimeSupport(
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
        this.service = Objects.requireNonNull(service, "service");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.world = world == null ? "" : world.trim();
        this.c4Support = c4Support;
        this.productionMode = productionMode;
        this.qaAuthorized = authorizedFlag && !productionMode;
        this.authorized = productionMode || authorizedFlag;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        if (!authorized) throw new IllegalStateException("C6 isolated QA / production authorization missing");
        if (productionMode && c4Support == null) throw new IllegalStateException("production C6 requires shared production runtime view");
        if (!Era2C6Models.REQUIRED_WORLD.equals(this.world)) {
            throw new IllegalStateException("C6 runtime requires world=" + Era2C6Models.REQUIRED_WORLD);
        }
        this.territory = new C6LandClaimTerritoryPolicy();

        // Explicit fixture comes ONLY from read-only operator config; never from player input or events.
        String npcRaw = configString(CONFIG_ENGINEER_NPC_ID, CONFIG_PRODUCTION_ENGINEER_NPC_ID);
        this.engineerCoord = parseCoordTriple(configString(CONFIG_ENGINEER_LOCATION, CONFIG_PRODUCTION_ENGINEER_LOCATION));
        this.hubCoord = parseCoordTriple(configString(CONFIG_HUB_SITE, CONFIG_PRODUCTION_HUB_SITE));
        this.terminalCoord = parseCoordTriple(configString(CONFIG_TERMINAL_SITE, CONFIG_PRODUCTION_TERMINAL_SITE));
        if (npcRaw == null || npcRaw.isBlank()) {
            throw new IllegalStateException("missing " + configKey(CONFIG_ENGINEER_NPC_ID, CONFIG_PRODUCTION_ENGINEER_NPC_ID) + " for C6 explicit fixture");
        }
        if (engineerCoord == null || hubCoord == null || terminalCoord == null) {
            throw new IllegalStateException("missing/invalid explicit fixture coordinates for C6");
        }
        this.engineerNpcId = npcRaw.trim();
        this.coalFacility = requireTeamFacility(CONFIG_COAL_GENERATOR, CONFIG_PRODUCTION_COAL_GENERATOR, Era2C6Models.MACHINE_COAL_GENERATOR);
        this.regulatorFacility = requireTeamFacility(CONFIG_ENERGY_REGULATOR, CONFIG_PRODUCTION_ENERGY_REGULATOR, Era2C6Models.MACHINE_ENERGY_REGULATOR);
        if (!this.coalFacility.teamId().equals(this.regulatorFacility.teamId())) {
            throw new IllegalStateException("C6 coal generator and energy regulator must share the same explicit team id");
        }
        this.teamRepresentative = productionMode?null:requireUuid(
                configKey(CONFIG_TEAM_REPRESENTATIVE, CONFIG_PRODUCTION_TEAM_REPRESENTATIVE),
                configString(CONFIG_TEAM_REPRESENTATIVE, CONFIG_PRODUCTION_TEAM_REPRESENTATIVE));
        this.teamMembers = productionMode?Set.of():requireMembers(
                configKey(CONFIG_TEAM_MEMBERS, CONFIG_PRODUCTION_TEAM_MEMBERS),
                configString(CONFIG_TEAM_MEMBERS, CONFIG_PRODUCTION_TEAM_MEMBERS));
        if (!productionMode && !this.teamMembers.contains(this.teamRepresentative)) {
            throw new IllegalStateException("C6 team representative must be one of the explicit team members");
        }
        if (this.teamMembers.size() > Era2C6Engine.MAX_TEAM_MEMBERS) {
            throw new IllegalStateException("C6 explicit team member list exceeds bound");
        }

        LanternZone zone = parseLanternZone(configString(CONFIG_LANTERN_ZONE, CONFIG_PRODUCTION_LANTERN_ZONE), this.hubCoord);
        if (zone == null) {
            throw new IllegalStateException("missing/invalid " + configKey(CONFIG_LANTERN_ZONE, CONFIG_PRODUCTION_LANTERN_ZONE)
                    + " (minX,minY,minZ,maxX,maxY,maxZ; must lie inside the registered hub 12-block zone)");
        }
        this.lanternZone = zone;

        Era2C6SiteFixture fixture = Era2C6SiteFixture.of(
                this.world, this.engineerNpcId,
                engineerCoord[0], engineerCoord[1], engineerCoord[2],
                hubCoord[0], hubCoord[1], hubCoord[2],
                terminalCoord[0], terminalCoord[1], terminalCoord[2]);

        if (ledger.frozenRules(Era2C6Models.CHAPTER_ID).isPresent()) {
            // Cold restart of an already frozen C6 chapter: decode ONLY from the ledger binding.
            try {
                Era2C6Engine existing = new Era2C6Engine(ledger, territory, actorPolicy);
                verifyFixtureMatchesFrozen(existing);
                requireExpectedContentMode(existing.frozenC6().mode());
                this.engine = existing;
            } catch (RuntimeException ex) {
                throw new IllegalStateException("existing frozen C6 content refused: " + ex.getMessage(), ex);
            }
        } else {
            // Not opened yet: compile reviewable rules with Root's explicit fixture, but DO NOT open or write!
            String candidateRaw = configString(CONFIG_CANDIDATE_JSON, CONFIG_PRODUCTION_CANDIDATE_JSON);
            if (candidateRaw == null || candidateRaw.isBlank()) {
                throw new IllegalStateException("missing " + configKey(CONFIG_CANDIDATE_JSON, CONFIG_PRODUCTION_CANDIDATE_JSON) + " for C6 freeze");
            }
            try {
                Path path = Path.of(candidateRaw.trim()).toAbsolutePath().normalize();
                CompiledC6 compiled = productionMode
                        ? Era2C6Catalog.compileProductionFromFullSeason(path, ledger.activeSeasonId(), fixture)
                        : Era2C6Catalog.compileFromFullSeason(path, ledger.activeSeasonId(), fixture);
                this.pendingC6Rules = compiled.frozenRules();
                plugin.getLogger().info(LOG_PREFIX + " C6 candidate compiled (NOT opened automatically): mode="
                        + compiled.content().mode() + " signature=" + compiled.contentSignature()
                        + " engineerNpc=" + fixture.engineerNpcId());
            } catch (RuntimeException ex) {
                throw new IllegalStateException("C6 candidate/fixture refused (fail-closed): " + ex.getMessage(), ex);
            }
        }

        // The C6 terminal site must be the already frozen C4 signal terminal; never a look-alike coordinate.
        if (ledger.frozenRules(4).isPresent()) {
            SiteRef c4Terminal = frozenC4Terminal();
            if (!c4TerminalMatches(c4Terminal, terminalCoord)) {
                throw new IllegalStateException("C6 terminal fixture must equal the frozen C4 signal terminal coordinates");
            }
        }

        Era2C6Engine eng = this.engine;
        if (eng != null && ledger.isChapterOpen(Era2C6Models.CHAPTER_ID)) {
            // Cold start of an OPEN C6: actual native difficulty verification must pass BEFORE registering anything.
            if (c4Support == null || !c4Support.verifyC5PrerequisiteDifficulty()) {
                throw new IllegalStateException("C6 cold native difficulty unavailable; mutation bridge not registered");
            }
            activateRuntime();
            if (runtimeFault || !eventAccepting) {
                deactivateRuntime();
                throw new IllegalStateException("C6 native runtime activation failed; mutation bridge not active");
            }
        } else if (eng != null) {
            // Frozen C6 that is not open (completed): read-only UI only, zero mutation listeners/tasks.
            syncEventAccepting();
        }
        plugin.getLogger().info(LOG_PREFIX + " runtime ready: engine=" + (this.engine != null)
                + " c6Open=" + ledger.isChapterOpen(Era2C6Models.CHAPTER_ID)
                + " pendingRules=" + (pendingC6Rules != null)
                + " eventAccepting=" + eventAccepting
                + " fancyNpcs=" + service.isFancyNpcsHooked()
                + " lanternZone=[" + zone.minX() + ".." + zone.maxX() + "," + zone.minY() + ".." + zone.maxY()
                + "," + zone.minZ() + ".." + zone.maxZ() + "]");
    }

    // ------------------------------------------------------------------ explicit fixture / config parsing

    private void requireExpectedContentMode(String actualMode) {
        String expected = productionMode ? Era2C6Models.MODE_PRODUCTION_CANONICAL : Era2C6Models.MODE_TEST_ONLY_SYNTHETIC;
        if (!expected.equals(actualMode)) {
            throw new IllegalStateException("C6 content mode mismatch: expected " + expected + " got " + actualMode);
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
        if (Math.abs((long) spec.x()) > 30_000_000L || Math.abs((long) spec.y()) > 30_000_000L
                || Math.abs((long) spec.z()) > 30_000_000L) {
            throw new IllegalStateException(key + " coordinates out of range");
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

    /** Strict finite x,y,z triple parser (same semantics as the C5 runtime fixture parser). */
    static double[] parseCoordTriple(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length != 3) return null;
        try {
            double x = Double.parseDouble(parts[0].trim());
            double y = Double.parseDouble(parts[1].trim());
            double z = Double.parseDouble(parts[2].trim());
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) return null;
            if (Math.abs(x) > MAX_FIXTURE_COORD || Math.abs(y) > MAX_FIXTURE_COORD || Math.abs(z) > MAX_FIXTURE_COORD) {
                return null;
            }
            return new double[]{x, y, z};
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * Strict {@code minX,minY,minZ,maxX,maxY,maxZ} parser. The whole box (all 8 corners, block centers with the
     * same formula as the engine) must lie inside the hub 12-block zone; the box can only narrow the hub zone.
     * Returns null on any malformed / out-of-zone input.
     */
    static LanternZone parseLanternZone(String raw, double[] hub) {
        if (raw == null || raw.isBlank() || hub == null || hub.length != 3) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length != 6) return null;
        int[] v = new int[6];
        try {
            for (int i = 0; i < 6; i++) v[i] = Integer.parseInt(parts[i].trim());
        } catch (NumberFormatException ex) {
            return null;
        }
        if (v[0] > v[3] || v[1] > v[4] || v[2] > v[5]) return null;
        for (int x : new int[]{v[0], v[3]}) {
            for (int y : new int[]{v[1], v[4]}) {
                for (int z : new int[]{v[2], v[5]}) {
                    if (!inHubSphere(x, y, z, hub)) return null;
                }
            }
        }
        return new LanternZone(v[0], v[1], v[2], v[3], v[4], v[5]);
    }

    private static boolean inHubSphere(int x, int y, int z, double[] hub) {
        double dx = (x + 0.5) - hub[0];
        double dy = y - hub[1];
        double dz = (z + 0.5) - hub[2];
        return dx * dx + dy * dy + dz * dz <= Era2C6Engine.HUB_ZONE_RADIUS * Era2C6Engine.HUB_ZONE_RADIUS;
    }

    private void verifyFixtureMatchesFrozen(Era2C6Engine eng) {
        if (!engineerNpcId.equals(eng.engineerNpcId())) {
            throw new IllegalStateException("configured engineer NPC id differs from frozen C6 content");
        }
        if (!siteMatches(eng.engineerSite(), engineerCoord)) {
            throw new IllegalStateException("configured engineer coordinates differ from frozen C6 content");
        }
        if (!siteMatches(eng.hubSite(), hubCoord)) {
            throw new IllegalStateException("configured hub coordinates differ from frozen C6 content");
        }
        if (!siteMatches(eng.terminalSite(), terminalCoord)) {
            throw new IllegalStateException("configured terminal coordinates differ from frozen C6 content");
        }
    }

    private boolean siteMatches(C6Site site, double[] coord) {
        return site != null && world.equals(site.worldName()) && coord != null
                && Double.compare(site.x(), coord[0]) == 0
                && Double.compare(site.y(), coord[1]) == 0
                && Double.compare(site.z(), coord[2]) == 0;
    }

    // ------------------------------------------------------------------ explicit opening gate

    /** Explicit console/runtime action; never called from the constructor, a tick or any player input. */
    boolean tryOpenC6Chapter() {
        return openChapterOnMainThread().opened();
    }

    List<String> handleConsoleOpenCommand() {
        Era2C6OpenGate.Decision d = openChapterOnMainThread();
        return List.of(LOG_PREFIX + " " + d.code() + " " + d.message());
    }

    private Era2C6OpenGate.Decision openChapterOnMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            return Era2C6OpenGate.Decision.denied("NOT_MAIN_THREAD", "第 6 章开门仅允许在主线程执行。");
        }
        if (closed || runtimeFault) {
            return Era2C6OpenGate.Decision.denied("RUNTIME_FAULT", "第 6 章原生接线当前不可用，拒绝开门。");
        }
        if (ledger.frozenRules(Era2C6Models.CHAPTER_ID).isPresent()) {
            return Era2C6OpenGate.Decision.denied("ALREADY_OPEN", "第 6 章已冻结/开放，不重复开启。");
        }
        if (pendingC6Rules == null) {
            return Era2C6OpenGate.Decision.denied("C6_NOT_CONFIGURED", "第 6 章冻结规则尚未编译，拒绝开门。");
        }
        SiteRef c4Terminal = frozenC4Terminal();
        if (c4Terminal == null || !c4TerminalMatches(c4Terminal, terminalCoord)) {
            return Era2C6OpenGate.Decision.denied("C4_TERMINAL_MISMATCH",
                    "第 6 章终端站点与已冻结的 C4 信号站终端不一致，拒绝开门。");
        }
        boolean nativeDifficultyVerified = c4Support != null && c4Support.verifyC5PrerequisiteDifficulty();
        Era2C6OpenGate.OpenProof proof = new Era2C6OpenGate.OpenProof(
                true, qaAuthorized, nativeDifficultyVerified,
                ledger.currentEra(), ledger.currentDifficulty(),
                nativeDifficultyVerified ? "native difficulty profile verified (era=1,difficulty=1)"
                        : "native difficulty verification unavailable or mismatched",
                productionMode && authorized);
        Era2C6OpenGate.Decision decision = Era2C6OpenGate.tryOpen(ledger, pendingC6Rules, proof);
        plugin.getLogger().info(LOG_PREFIX + " open decision " + decision.code() + ": " + decision.message());
        if (!decision.opened()) return decision;
        try {
            Era2C6Engine eng = new Era2C6Engine(ledger, territory, actorPolicy);
            verifyFixtureMatchesFrozen(eng);
            requireExpectedContentMode(eng.frozenC6().mode());
            this.engine = eng;
            this.pendingC6Rules = null;
            if (c4Support == null || !c4Support.verifyC5PrerequisiteDifficulty()) {
                runtimeFault = true;
                syncEventAccepting();
                return Era2C6OpenGate.Decision.denied("NATIVE_DIFFICULTY_LOST",
                        "第 6 章已写入账本，但原生难度复核失败，原生写入已拒绝。");
            }
            activateRuntime();
            if (runtimeFault || !eventAccepting) {
                deactivateRuntime();
                return Era2C6OpenGate.Decision.denied("RUNTIME_INIT_FAILED",
                        "第 6 章已写入账本，但原生运行时激活失败，已拒绝写入。");
            }
        } catch (RuntimeException ex) {
            runtimeFault = true;
            deactivateRuntime();
            plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " C6 engine init failed after ledger open", ex);
            return Era2C6OpenGate.Decision.denied("ENGINE_INIT_FAILED",
                    "第 6 章已写入账本但运行时引擎初始化失败，需人工核对。");
        }
        return decision;
    }

    // ------------------------------------------------------------------ runtime activation / async boundary

    private void activateRuntime() {
        if (closed || runtimeFault) return;
        syncEventAccepting();
        if (!eventAccepting) return;
        if (machineBridge == null) {
            try {
                machineBridge = new SeasonC6MachineBridge(plugin, this);
            } catch (RuntimeException | LinkageError ex) {
                runtimeFault = true;
                deactivateRuntime();
                plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " C6 coal bridge registration failed", ex);
                return;
            }
        }
        if (coalDrainTask == null) {
            try {
                // Bounded low-frequency drain (every 10 ticks, NOT per tick). Cancelled on close.
                coalDrainTask = Bukkit.getScheduler().runTaskTimer(plugin, this::drainTick,
                        COAL_DRAIN_PERIOD_TICKS, COAL_DRAIN_PERIOD_TICKS);
            } catch (RuntimeException ex) {
                runtimeFault = true;
                deactivateRuntime();
                plugin.getLogger().log(Level.WARNING,
                        LOG_PREFIX + " C6 coal drain task unavailable; Root must call drainPendingCoalOperations()", ex);
                return;
            }
        }
        resyncOnlineArrivals();
    }

    /** Clears ONLY this support's own task/listener/queue; never touches central listeners or the ledger. */
    private void deactivateRuntime() {
        eventAccepting = false;
        coalEventAccepting = false;
        if (coalDrainTask != null) {
            try { coalDrainTask.cancel(); } catch (RuntimeException ignored) {}
            coalDrainTask = null;
        }
        if (machineBridge != null) {
            try { machineBridge.close(); } catch (RuntimeException ignored) {}
            machineBridge = null;
        }
        inbound.clear();
    }

    private void drainTick() {
        if (closed) return;
        try {
            drainPendingCoalOperations();
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().log(Level.WARNING, LOG_PREFIX + " C6 coal drain unavailable", ex);
        }
    }

    boolean acceptsAsyncC6Events() {
        return !closed && coalEventAccepting;
    }

    /** Async-safe immutable prefilter against the fixed configured coal generator registration only. */
    boolean acceptsC6CoalFacility(String worldName, int x, int y, int z, String machineId) {
        return coalFacility != null && world.equals(worldName) && coalFacility.x() == x && coalFacility.y() == y
                && coalFacility.z() == z && coalFacility.machineId().equals(machineId);
    }

    /** Async-safe bounded handoff; no Bukkit/world/player/ledger access. */
    boolean acceptAsyncC6Operation(CoalBurnOperation operation) {
        if (closed || !coalEventAccepting || operation == null) return false;
        if(productionMode&&!productionTeam.accepts(operation.observedEpochMs()))return false;
        return inbound.offer(operation);
    }

    private void syncEventAccepting() {
        Era2C6Engine eng = engine;
        eventAccepting = !closed && !runtimeFault && authorized && eng != null
                && ledger.isChapterOpen(Era2C6Models.CHAPTER_ID)
                && c4Support != null && c4Support.c5RuntimeHealthy();
        coalEventAccepting=eventAccepting && ledger.isGoalOpen(Era2C6Models.CHAPTER_ID,Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER);
    }

    /**
     * Main-thread bounded drain of verified native coal operations. Root may call this from its existing
     * main-thread consumer; the internal 10-tick task also calls it. Idempotent and safe when the queue is empty.
     */
    int drainPendingCoalOperations() {
        if (!Bukkit.isPrimaryThread()) return 0;
        if (closed) {
            inbound.clear();
            return 0;
        }
        syncEventAccepting();
        Era2C6Engine eng = engine;
        if (eng == null || !coalEventAccepting) {
            inbound.clear();
            return 0;
        }
        if (inbound.isEmpty()) return 0;
        CoalFacilityRegistration registration = buildCoalRegistration(eng);
        Era2C6OpenGate.OpenProof proof = null;
        int processed = 0;
        CoalBurnOperation operation;
        for (int i = 0; i < Era2C6Engine.MAX_PENDING_COAL_OPERATIONS && (operation = inbound.poll()) != null; i++) {
            try {
                if (closed || runtimeFault) {
                    inbound.clear();
                    break;
                }
                if(productionMode&&!productionTeam.accepts(operation.observedEpochMs()))continue;
                long now = System.currentTimeMillis();
                long age = now - operation.observedEpochMs();
                if (age < 0 || age > COAL_OPERATION_MAX_AGE_MS) continue;
                if (registration == null) {
                    inbound.clear();
                    plugin.getLogger().warning(LOG_PREFIX + " coal operation dropped: registered facility/team not verified");
                    break;
                }
                if (!registration.facilityKey().equals(operation.facilityCoordKey())) continue;
                if (!verifyCoalOperationOnMainThread(eng, operation, registration)) {
                    plugin.getLogger().warning(LOG_PREFIX + " coal operation rejected by live main-thread verification");
                    continue;
                }
                if (proof == null) proof = nativeProof();
                if (!eng.enqueueAsyncCoalOperation(operation)) continue;
                List<C6Result> results = eng.processPendingCoalOperations(
                        java.util.Map.of(registration.facilityKey(), registration), proof);
                for (C6Result res : results) {
                    processed++;
                    if (res.credited()) notifyC6TeamProgress(registration, res);
                    else if(ledger.isGoalOpen(Era2C6Models.CHAPTER_ID,Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER))plugin.getLogger().warning(LOG_PREFIX + " coal operation blocked: " + res.code());
                }
            } catch (RuntimeException | LinkageError ex) {
                plugin.getLogger().log(Level.WARNING, LOG_PREFIX + " coal verification unavailable", ex);
            }
        }
        return processed;
    }

    private Era2C6OpenGate.OpenProof nativeProof() {
        boolean nativeDifficultyVerified = !closed && !runtimeFault && c4Support != null
                && c4Support.verifyC5PrerequisiteDifficulty();
        return new Era2C6OpenGate.OpenProof(
                Bukkit.isPrimaryThread(), qaAuthorized, nativeDifficultyVerified,
                ledger.currentEra(), ledger.currentDifficulty(),
                nativeDifficultyVerified ? "native difficulty profile verified (era=1,difficulty=1)"
                        : "native difficulty verification unavailable or mismatched",
                productionMode && authorized);
    }

    // ------------------------------------------------------------------ real machine / energy network proof

    private static boolean inHubZone(C6Site hub, String worldName, int x, int y, int z) {
        if (hub == null || worldName == null || !hub.worldName().equals(worldName)) return false;
        double dx = (x + 0.5) - hub.x();
        double dy = y - hub.y();
        double dz = (z + 0.5) - hub.z();
        return dx * dx + dy * dy + dz * dz <= Era2C6Engine.HUB_ZONE_RADIUS * Era2C6Engine.HUB_ZONE_RADIUS;
    }

    private boolean actualSlimefunMachineMatches(Block block, String expectedMachineId) {
        if (block == null || expectedMachineId == null || !block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)) return false;
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return false;
            var data = com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getBlock(block.getLocation());
            if (data == null || !data.isDataLoaded() || data.isPendingRemove() || !expectedMachineId.equals(data.getSfId())) return false;
            SlimefunItem sf = SlimefunItem.getById(expectedMachineId);
            return sf != null && !sf.isDisabled() && !sf.isDisabledIn(block.getWorld());
        } catch (RuntimeException | LinkageError ex) { return false; }
    }
    private FacilityScope resolveScope(UUID playerId, int x, int y, int z) {
        if (playerId == null) return null;
        FacilityScope actual = territory.claimScopeAt(world, x, y, z, playerId);
        if (actual == null) return null;
        if (actual.kind() == ScopeKind.UNCLAIMED) return FacilityScope.publicZone(Era2C6Models.HUB_SITE_ID);
        if (actual.kind() == ScopeKind.OWN_CLAIM) return actual;
        return null;
    }

    private boolean matchesScope(FacilityScope scope, int x, int y, int z, UUID playerId) {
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

    /** Exact live Slimefun machine at an explicitly registered hub coordinate (loaded chunk only). */
    private Block requireLiveHubMachine(World w, C6Site hub, TeamFacilitySpec spec, String expectedMachineId,
                                        FacilityScope scope, UUID playerId) {
        if (w == null || spec == null || !world.equals(spec.world()) || !expectedMachineId.equals(spec.machineId())) {
            return null;
        }
        int x = spec.x(), y = spec.y(), z = spec.z();
        if (y < w.getMinHeight() || y >= w.getMaxHeight()) return null;
        if (!w.isChunkLoaded(x >> 4, z >> 4)) return null; // never force-loads a chunk
        if (!inHubZone(hub, world, x, y, z)) return null;
        if (!matchesScope(scope, x, y, z, playerId)) return null;
        Block block = w.getBlockAt(x, y, z);
        if (block.getType().isAir()) return null;
        if (!actualSlimefunMachineMatches(block, expectedMachineId)) return null;
        return block;
    }

    /** Read-only membership check over EnergyNet collections; supports Block or Location elements. */
    private static boolean networkContains(Iterable<?> entries, Block block) {
        if (entries == null || block == null || block.getWorld() == null) return false;
        World targetWorld = block.getWorld();
        int tx = block.getX(), ty = block.getY(), tz = block.getZ();
        for (Object entry : entries) {
            if (entry instanceof Block b) {
                if (b.getWorld() != null && targetWorld.equals(b.getWorld())
                        && b.getX() == tx && b.getY() == ty && b.getZ() == tz) {
                    return true;
                }
            } else if (entry instanceof Location l) {
                if (l.getWorld() != null && targetWorld.equals(l.getWorld())
                        && l.getBlockX() == tx && l.getBlockY() == ty && l.getBlockZ() == tz) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Proves the hub from live read-only state: the exact registered COAL_GENERATOR and ENERGY_REGULATOR blocks,
     * real Slimefun identities, same actual EnergyNet object (same root), generator present in getGenerators() and
     * regulator exactly matches native Network.getRegulator(), both inside the hub zone and the same legal scope.
     * Uses ONLY EnergyNet.getNetworkFromLocation (never ...OrCreate) and never writes generator output or charge.
     */
    private HubProof buildPowerHubProof(Era2C6Engine eng, UUID playerId) {
        if (eng == null || playerId == null || closed || runtimeFault || !Bukkit.isPrimaryThread()) return null;
        C6Site hub = eng.hubSite();
        if (hub == null || !world.equals(hub.worldName())) return null;
        if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return null;
        World w = Bukkit.getWorld(world);
        if (w == null) return null;
        FacilityScope scope = resolveScope(playerId,
                (int) Math.floor(hub.x()), (int) Math.floor(hub.y()), (int) Math.floor(hub.z()));
        if (scope == null) return null;
        Block generator = requireLiveHubMachine(w, hub, coalFacility,
                Era2C6Models.MACHINE_COAL_GENERATOR, scope, playerId);
        Block regulator = requireLiveHubMachine(w, hub, regulatorFacility,
                Era2C6Models.MACHINE_ENERGY_REGULATOR, scope, playerId);
        if (generator == null || regulator == null) return null;
        try {
            EnergyNet generatorNet = EnergyNet.getNetworkFromLocation(generator.getLocation());
            EnergyNet regulatorNet = EnergyNet.getNetworkFromLocation(regulator.getLocation());
            if (generatorNet == null || regulatorNet == null || generatorNet != regulatorNet) return null;
            // Native 4.1.86 EnergyNet returns maps keyed by Location, and the regulator is
            // Network.getRegulator(), NOT a capacitor/consumer. Refuse any different actual controller.
            if (!generatorNet.getGenerators().containsKey(generator.getLocation())) return null;
            Location boundRegulator = regulatorNet.getRegulator();
            if (!networkContains(boundRegulator == null ? List.of() : List.of(boundRegulator), regulator)) return null;
            String networkId = "net-" + Integer.toHexString(System.identityHashCode(generatorNet));
            List<FacilityComponent> components = List.of(
                    new FacilityComponent(Era2C6Models.MACHINE_COAL_GENERATOR,
                            coalFacility.x(), coalFacility.y(), coalFacility.z(), networkId),
                    new FacilityComponent(Era2C6Models.MACHINE_ENERGY_REGULATOR,
                            regulatorFacility.x(), regulatorFacility.y(), regulatorFacility.z(), networkId));
            return new HubProof(scope, components);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private FacilitySnapshot buildFacilitySnapshot(Era2C6Engine eng, UUID playerId, boolean withOptionalLamps) {
        HubProof proof = buildPowerHubProof(eng, playerId);
        if (proof == null) return null;
        List<FacilityComponent> components = proof.components();
        if (withOptionalLamps) {
            components = scanRegisteredRedstoneLamps(eng, playerId, proof.scope());
        }
        return new FacilitySnapshot(world, Era2C6Models.HUB_SITE_ID, proof.scope(), components);
    }

    private FacilitySnapshot buildOptionalLampSnapshot(Era2C6Engine eng, UUID playerId) {
        C6Site hub = eng.hubSite();
        if (hub == null || !world.equals(hub.worldName())) return null;
        FacilityScope scope = resolveScope(playerId,
                (int) Math.floor(hub.x()), (int) Math.floor(hub.y()), (int) Math.floor(hub.z()));
        if (scope == null) return null;
        List<FacilityComponent> lamps = scanRegisteredRedstoneLamps(eng, playerId, scope);
        return new FacilitySnapshot(world, Era2C6Models.HUB_SITE_ID, scope, lamps);
    }

    /** Optional read-only REDSTONE_LAMP scan inside the hub zone; loaded chunks only, no force-load, never credits. */
    private List<FacilityComponent> scanRegisteredRedstoneLamps(Era2C6Engine eng, UUID playerId, FacilityScope scope) {
        C6Site hub = eng.hubSite();
        World w = Bukkit.getWorld(world);
        if (hub == null || w == null || scope == null) return List.of();
        if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return List.of();
        int cx = (int) Math.floor(hub.x());
        int cy = (int) Math.floor(hub.y());
        int cz = (int) Math.floor(hub.z());
        int r = (int) Math.floor(Era2C6Engine.HUB_ZONE_RADIUS);
        List<FacilityComponent> lamps = new ArrayList<>();
        try {
            for (int dx = -r; dx <= r; dx++) {
                int bx = cx + dx;
                for (int dz = -r; dz <= r; dz++) {
                    if ((long) dx * dx + (long) dz * dz > (long) r * r) continue;
                    int bz = cz + dz;
                    if (!w.isChunkLoaded(bx >> 4, bz >> 4)) continue; // never scans or loads an unloaded chunk
                    for (int dy = -r; dy <= r; dy++) {
                        if (lamps.size() >= MAX_LANTERN_SCAN_RESULTS) return List.copyOf(lamps);
                        int by = cy + dy;
                        if (by < w.getMinHeight() || by >= w.getMaxHeight()) continue;
                        if (!inHubZone(hub, world, bx, by, bz)) continue;
                        Block block = w.getBlockAt(bx, by, bz);
                        if (block.getType() != Material.REDSTONE_LAMP) continue;
                        if (com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getBlock(block.getLocation()) != null) continue;
                        if (!matchesScope(scope, bx, by, bz, playerId)) continue;
                        lamps.add(new FacilityComponent(Era2C6Models.MACHINE_REDSTONE_LAMP, bx, by, bz, ""));
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            return List.of();
        }
        return List.copyOf(lamps);
    }

    /** Read-only scan of actually present lantern blocks inside the explicit lantern zone; loaded chunks only. */
    private List<LanternPresence> scanPresentLanterns(Era2C6Engine eng, UUID playerId, FacilityScope scope) {
        C6Site hub = eng.hubSite();
        World w = Bukkit.getWorld(world);
        if (hub == null || w == null || scope == null) return List.of();
        List<LanternPresence> out = new ArrayList<>();
        for (int x = lanternZone.minX(); x <= lanternZone.maxX(); x++) {
            for (int z = lanternZone.minZ(); z <= lanternZone.maxZ(); z++) {
                if (!w.isChunkLoaded(x >> 4, z >> 4)) continue; // loaded chunks only; never force-load
                for (int y = lanternZone.minY(); y <= lanternZone.maxY(); y++) {
                    if (y < w.getMinHeight() || y >= w.getMaxHeight()) continue;
                    if (!inHubZone(hub, world, x, y, z)) continue;
                    Block block = w.getBlockAt(x, y, z);
                    if (block.getType() != Material.LANTERN) continue;
                    if (!ledger.hasEventDedupKey(Era2C6Engine.lanternPositionReceipt(world, x, y, z))) continue;
                    if (com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getBlock(block.getLocation()) != null) continue;
                    if (!matchesScope(scope, x, y, z, playerId)) continue;
                    out.add(new LanternPresence("LANTERN", x, y, z));
                    if (out.size() >= MAX_PRESENT_LANTERNS) return List.copyOf(out);
                }
            }
        }
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------ real coal generator registration / verification

    /**
     * Builds the single explicit coal facility registration ONLY from operator config + live main-thread block
     * storage + real same-claim ownership for the fixed representative and every fixed member. No online-player
     * count, nearby player or async event field can influence attribution.
     */
    UUID chapterProductionRepresentative(){return productionMode?productionTeam.representative():null;}
    boolean releaseProductionTeam(Player p){
        return productionMode&&c6PlayerAllowed(p)&&productionTeam.releaseWhenIdle(plugin,p,List.of(coalFacility,regulatorFacility),inbound.isEmpty());
    }
    boolean registerProductionTeam(Player p) {
        if(!productionMode||!c6PlayerAllowed(p)||!ledger.isGoalOpen(6,Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER))return false;
        return productionTeam.registerWhenIdle(plugin,p,List.of(coalFacility,regulatorFacility),inbound.isEmpty());
    }
    private CoalFacilityRegistration buildCoalRegistration(Era2C6Engine eng) {
        UUID teamRepresentative=productionMode?productionTeam.representative():this.teamRepresentative;
        Set<UUID> teamMembers=productionMode?productionTeam.members():this.teamMembers;
        if (eng == null || coalFacility == null || teamRepresentative == null || teamMembers == null) return null;
        if (!world.equals(coalFacility.world())) return null;
        if (!Era2C6Models.MACHINE_COAL_GENERATOR.equals(coalFacility.machineId())) return null;
        if (!coalFacility.teamId().matches("[A-Za-z0-9_.:-]{1,64}")) return null;
        if (teamMembers.isEmpty() || teamMembers.size() > Era2C6Engine.MAX_TEAM_MEMBERS
                || !teamMembers.contains(teamRepresentative)) {
            return null;
        }
        Player representative = Bukkit.getPlayer(teamRepresentative);
        if (!c6PlayerAllowed(representative)) return null;
        for (UUID member : teamMembers) {
            if (member == null || !actorPolicy.allowsSharedContributionIdentity(member)) return null;
        }
        if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return null;
        World w = Bukkit.getWorld(world);
        if (w == null) return null;
        C6Site hub = eng.hubSite();
        if (hub == null) return null;
        int x = coalFacility.x(), y = coalFacility.y(), z = coalFacility.z();
        if (y < w.getMinHeight() || y >= w.getMaxHeight()) return null;
        if (!w.isChunkLoaded(x >> 4, z >> 4)) return null; // never force-loads
        if (!inHubZone(hub, world, x, y, z)) return null;
        Block block = w.getBlockAt(x, y, z);
        if (block.getType().isAir()) return null;
        if (!actualSlimefunMachineMatches(block, Era2C6Models.MACHINE_COAL_GENERATOR)) return null;
        FacilityScope scope = resolveScope(teamRepresentative, x, y, z);
        if (scope == null) return null;
        if (!matchesScope(scope, x, y, z, teamRepresentative)) return null;
        for (UUID member : teamMembers) {
            if (!matchesScope(scope, x, y, z, member)) return null;
        }
        return new CoalFacilityRegistration(world, x, y, z, Era2C6Models.MACHINE_COAL_GENERATOR,
                coalFacility.teamId(), teamRepresentative, teamMembers, scope);
    }

    private boolean verifyCoalOperationOnMainThread(Era2C6Engine eng, CoalBurnOperation op, CoalFacilityRegistration reg) {
        if (!Bukkit.isPrimaryThread() || eng == null || op == null || reg == null || closed || runtimeFault) return false;
        if (!world.equals(op.worldName()) || !world.equals(eng.primaryWorld())) return false;
        if (!reg.facilityKey().equals(op.facilityCoordKey())) return false;
        if (!coalFacility.facilityKey().equals(reg.facilityKey())) return false;
        World w = Bukkit.getWorld(world);
        if (w == null) return false;
        int x = op.blockX(), y = op.blockY(), z = op.blockZ();
        if (y < w.getMinHeight() || y >= w.getMaxHeight()) return false;
        if (!w.isChunkLoaded(x >> 4, z >> 4)) return false; // never force-loads
        C6Site hub = eng.hubSite();
        if (hub == null || !inHubZone(hub, world, x, y, z)) return false;
        Block block = w.getBlockAt(x, y, z);
        if (block.getType().isAir()) return false;
        if (!actualSlimefunMachineMatches(block, Era2C6Models.MACHINE_COAL_GENERATOR)) return false;
        // The registered generator must be on the same actual EnergyNet root as the registered regulator.
        HubProof hubProof = buildPowerHubProof(eng, reg.teamRepresentative());
        return hubProof != null && hubProof.scope() != null && hubProof.scope().equals(reg.scope());
    }

    // ------------------------------------------------------------------ C4 terminal binding

    private SiteRef frozenC4Terminal() {
        if (ledger.frozenRules(4).isEmpty()) return null;
        try {
            // Read-only decode of the existing frozen C4 binding; no listener/ledger write/transition
            // and no legacy/QA-mode engine construction is needed.
            var snapshot = io.wasteland.progression.era1.Era1JsonLoader
                    .decodeFrozenChapterFromLedger(ledger, 4).orElse(null);
            return snapshot == null ? null : snapshot.relevantSites().get(Era1C4Engine.NPC_TERMINAL_SITE_ID);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static boolean c4TerminalMatches(SiteRef c4Terminal, double[] c6Terminal) {
        return c4Terminal != null && c4Terminal.worldName() != null && c4Terminal.x() != null
                && c4Terminal.y() != null && c4Terminal.z() != null && c6Terminal != null
                && Double.compare(c4Terminal.x(), c6Terminal[0]) == 0
                && Double.compare(c4Terminal.y(), c6Terminal[1]) == 0
                && Double.compare(c4Terminal.z(), c6Terminal[2]) == 0;
    }

    private boolean c4TerminalUnlocked(Era2C6Engine eng) {
        if (eng == null || !ledger.isChapterCompleted(4) || !ledger.hasFrozenContentBinding(4)) return false;
        SiteRef c4Terminal = frozenC4Terminal();
        C6Site c6Terminal = eng.terminalSite();
        if (c4Terminal == null || c6Terminal == null || c4Terminal.worldName() == null) return false;
        return c4Terminal.worldName().equals(c6Terminal.worldName())
                && c4Terminal.x() != null && c4Terminal.y() != null && c4Terminal.z() != null
                && Double.compare(c4Terminal.x(), c6Terminal.x()) == 0
                && Double.compare(c4Terminal.y(), c6Terminal.y()) == 0
                && Double.compare(c4Terminal.z(), c6Terminal.z()) == 0;
    }

    // ------------------------------------------------------------------ NPC (stage 1 brief / stage 4 signoff)

    /**
     * Called by Root from the single existing central FancyNpcs dispatch. Only the exact frozen engineer NPC id
     * is handled (same-name decoys are ignored; unregistered flags are passed through so the engine can deny).
     */
    void handleNativeNpcInteract(Player player, boolean registeredInNpcManager, String npcName, String npcId, Location npcLoc) {
        if (player == null || npcLoc == null || npcLoc.getWorld() == null) return;
        if (npcId == null || !engineerNpcId.equals(npcId)) return; // only the exact bound engineer NPC
        if (!isReadyForChapterSix()) {
            if (ledger.isChapterOpen(Era2C6Models.CHAPTER_ID)) {
                player.sendMessage(Component.text("第 6 章原生接线尚未就绪。", NamedTextColor.RED));
            }
            return;
        }
        if (!c6PlayerAllowed(player)) {
            player.sendMessage(Component.text("缺少第 6 章操作权限，已拒绝。", NamedTextColor.RED));
            return;
        }
        Era2C6Engine eng = engine;
        Location pLoc = player.getLocation();
        if (eng == null || pLoc.getWorld() == null) return;
        NpcInteraction npc = new NpcInteraction(registeredInNpcManager, npcName, npcId,
                npcLoc.getWorld().getName(), npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                pLoc.getX(), pLoc.getY(), pLoc.getZ());
        Era2C6OpenGate.OpenProof proof = nativeProof();
        if (ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, Era2C6Models.GOAL_ENGINEER_SIGNOFF)) {
            C6Site engineerSite = eng.engineerSite();
            boolean geometryOk = engineerSite != null
                    && engineerSite.worldName().equals(npcLoc.getWorld().getName())
                    && distSq(npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                            engineerSite.x(), engineerSite.y(), engineerSite.z())
                            <= Era2C6Engine.NPC_PROXIMITY_RADIUS * Era2C6Engine.NPC_PROXIMITY_RADIUS
                    && distSq(pLoc.getX(), pLoc.getY(), pLoc.getZ(),
                            npcLoc.getX(), npcLoc.getY(), npcLoc.getZ())
                            <= Era2C6Engine.NPC_PROXIMITY_RADIUS * Era2C6Engine.NPC_PROXIMITY_RADIUS;
            SignoffSnapshot snapshot = null;
            if (geometryOk) {
                // Fresh read-only facility + actually present lanterns, built on the main thread at sign-off.
                FacilitySnapshot facility = buildFacilitySnapshot(eng, player.getUniqueId(), false);
                if (facility != null) {
                    List<LanternPresence> present = scanPresentLanterns(eng, player.getUniqueId(), facility.scope());
                    snapshot = new SignoffSnapshot(eng.primaryWorld(), facility, present);
                }
            }
            C6Result res = eng.onEngineerSignoff(player.getUniqueId(), npc, snapshot, proof);
            notifyC6Progress(player, res);
            return;
        }
        C6Result res = eng.onNpcInteract(player.getUniqueId(), npc, proof);
        notifyC6Progress(player, res);
    }

    // ------------------------------------------------------------------ stage 1 walk-in terminal visit

    private void handleTerminalVisit(Era2C6Engine eng, Player p, Location loc, long now) {
        World w = loc.getWorld();
        C6Site site = eng.terminalSite();
        boolean chunkLoaded = false;
        if (w != null && site != null && site.worldName().equals(w.getName())) {
            int sx = (int) Math.floor(site.x());
            int sz = (int) Math.floor(site.z());
            chunkLoaded = w.isChunkLoaded(sx >> 4, sz >> 4)
                    && w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        }
        boolean unlocked = c4TerminalUnlocked(eng);
        SiteVisit visit = new SiteVisit(w == null ? "" : w.getName(),
                loc.getX(), loc.getY(), loc.getZ(), false, chunkLoaded, unlocked, now);
        C6Result res = eng.onVisitSignalTerminal(p.getUniqueId(), visit, nativeProof());
        notifyC6Progress(p, res);
    }

    // ------------------------------------------------------------------ stage 2 donations (reuse safe adapter)

    void handleDonateCommand(Player p, String[] args) {
        if (p == null) return;
        if (!isReadyForChapterSix()) {
            p.sendMessage(Component.text("第 6 章原生接线尚未就绪。", NamedTextColor.RED));
            return;
        }
        if (!c6PlayerAllowed(p)) {
            p.sendMessage(Component.text("缺少第 6 章操作权限，已拒绝提交。", NamedTextColor.RED));
            return;
        }
        Era2C6Engine eng = engine;
        if (eng == null) return;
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
        C6Result res = eng.onDonate(p.getUniqueId(), args[1], amount,
                new BukkitDonationGateway(p), nativeProof());
        notifyC6Progress(p, res);
    }

    // ------------------------------------------------------------------ stage 3 facility verify / optional lamps

    void handleVerifyOrReportCommand(Player p, Location loc, String selector, long now) {
        if (p == null || loc == null || loc.getWorld() == null) return;
        if (!isReadyForChapterSix()) {
            p.sendMessage(Component.text("第 6 章原生接线尚未就绪。", NamedTextColor.RED));
            return;
        }
        if (!c6PlayerAllowed(p)) {
            p.sendMessage(Component.text("缺少第 6 章操作权限，已拒绝核验。", NamedTextColor.RED));
            return;
        }
        Era2C6Engine eng = engine;
        if (eng == null) return;
        String sel = selector == null ? "" : selector.trim().toLowerCase(Locale.ROOT);
        if (sel.equals("terminal") || sel.equals("signal") || sel.equals("site")
                || sel.equals(Era2C6Models.GOAL_VISIT_HUB_TERMINAL)) {
            handleTerminalVisit(eng, p, loc, now);
            return;
        }
        if (sel.equals("hub") || sel.equals("power") || sel.equals("facility")
                || sel.equals(Era2C6Models.GOAL_VERIFY_POWER_HUB)) {
            handleFacilityVerify(eng, p, Era2C6Models.GOAL_VERIFY_POWER_HUB, loc);
            return;
        }
        if (sel.equals("lamp") || sel.equals("lamps") || sel.equals("redstone_lamp")
                || sel.equals(Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK)) {
            handleFacilityVerify(eng, p, Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK, loc);
            return;
        }
        if (sel.equals("coal") || sel.equals("generator") || sel.equals("team_order")
                || sel.equals("engineer") || sel.equals("npc") || sel.equals("signoff")) {
            p.sendMessage(Component.text("第 6 章煤发电机试产只接受真实机器完成事件；领单与签收请右键营地工程师。",
                    NamedTextColor.RED));
            return;
        }
        if (sel.isEmpty()) {
            if (ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, Era2C6Models.GOAL_VISIT_HUB_TERMINAL)) {
                handleTerminalVisit(eng, p, loc, now);
            } else if (ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, Era2C6Models.GOAL_VERIFY_POWER_HUB)) {
                handleFacilityVerify(eng, p, Era2C6Models.GOAL_VERIFY_POWER_HUB, loc);
            } else {
                p.sendMessage(Component.text("第 6 章现场登记：/wq report terminal；设施核验：/wq verify hub 或 /wq verify lamp。",
                        NamedTextColor.YELLOW));
            }
            return;
        }
        p.sendMessage(Component.text("未知第 6 章核验目标：" + selector + "（可用 /wq report terminal、/wq verify hub|lamp）。",
                NamedTextColor.YELLOW));
    }

    private void handleFacilityVerify(Era2C6Engine eng, Player p, String goalId, Location loc) {
        World w = loc.getWorld();
        C6Site hub = eng.hubSite();
        if (w == null || hub == null || !hub.worldName().equals(w.getName())
                || !Era2C6Models.REQUIRED_WORLD.equals(w.getName())) {
            p.sendMessage(Component.text("【第 6 章·营地供电枢纽】当前世界与冻结枢纽站点不匹配。", NamedTextColor.YELLOW));
            return;
        }
        double dx = loc.getX() - hub.x(), dy = loc.getY() - hub.y(), dz = loc.getZ() - hub.z();
        if (dx * dx + dy * dy + dz * dz > Era2C6Engine.HUB_ZONE_RADIUS * Era2C6Engine.HUB_ZONE_RADIUS) {
            p.sendMessage(Component.text("【第 6 章·营地供电枢纽】请靠近营地供电枢纽（12 格内）再执行只读核验。",
                    NamedTextColor.YELLOW));
            return;
        }
        boolean optional = Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK.equals(goalId);
        FacilitySnapshot snapshot = optional
                ? buildOptionalLampSnapshot(eng, p.getUniqueId())
                : buildFacilitySnapshot(eng, p.getUniqueId(), false);
        if (snapshot == null) {
            p.sendMessage(Component.text(optional
                    ? "【第 6 章·营地供电枢纽】可选红石灯核验未取得合法许可范围内的只读快照。"
                    : "【第 6 章·营地供电枢纽】只读核验未通过：登记煤发电机与能源调节器需真实存在、位于同一能源网络并属于同一合法许可范围。",
                    NamedTextColor.YELLOW));
            return;
        }
        C6Result res = eng.onVerifyFacility(p.getUniqueId(), goalId, snapshot, nativeProof());
        notifyC6Progress(p, res);
    }

    // ------------------------------------------------------------------ stage 3 lantern place / break

    /** Called by Root from the single existing central BlockPlaceEvent listener (never a second listener). */
    void handleBlockPlace(BlockPlaceEvent event) {
        if (closed || runtimeFault || event == null || event.isCancelled()) return;
        if (!isReadyForChapterSix()) return;
        Era2C6Engine eng = engine;
        if (eng == null) return;
        Player player = event.getPlayer();
        if (!c6PlayerAllowed(player)) return;
        Block block = event.getBlockPlaced();
        if (block == null || block.getWorld() == null) return;
        if (!Era2C6Models.REQUIRED_WORLD.equals(block.getWorld().getName())) return;
        if (!world.equals(block.getWorld().getName())) return;
        if (block.getType() != Material.LANTERN) return; // only the real frozen lantern block
        if (SlimefunItem.getByItem(event.getItemInHand()) != null || com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getBlock(block.getLocation()) != null) return;
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, Era2C6Models.GOAL_PLACE_CAMP_LIGHTS)) return;
        int x = block.getX(), y = block.getY(), z = block.getZ();
        if (!lanternZone.contains(x, y, z)) return; // explicit QA lantern box (narrows the hub zone only)
        if (!inHubZone(eng.hubSite(), world, x, y, z)) return;
        FacilityScope actual = territory.claimScopeAt(world, x, y, z, player.getUniqueId());
        if (actual == null || actual.kind() == ScopeKind.FOREIGN_CLAIM) return;
        LanternPlacement evidence = new LanternPlacement(world, x, y, z, block.getType().name());
        C6Result res = eng.onLanternPlacement(player.getUniqueId(), evidence, nativeProof());
        if (res.credited()) {
            notifyC6Progress(player, res);
        } else if ("DUPLICATE_POSITION".equals(res.code())) {
            player.sendMessage(Component.text("该位置的灯笼已登记，拆除重放不会刷新进度。", NamedTextColor.YELLOW));
        }
    }

    /** Called by Root from the single existing central BlockBreakEvent listener (never refunds or resets). */
    void handleBlockBreak(BlockBreakEvent event) {
        if (closed || runtimeFault || event == null || event.isCancelled()) return;
        if (!isReadyForChapterSix()) return;
        Era2C6Engine eng = engine;
        if (eng == null) return;
        Player player = event.getPlayer();
        if (!c6PlayerAllowed(player)) return;
        Block block = event.getBlock();
        if (block == null || block.getWorld() == null) return;
        if (!world.equals(block.getWorld().getName())) return;
        String itemId = block.getType().name();
        if (!"LANTERN".equals(itemId) && !"WALL_LANTERN".equals(itemId)) return;
        int x = block.getX(), y = block.getY(), z = block.getZ();
        if (!lanternZone.contains(x, y, z) || !inHubZone(eng.hubSite(), world, x, y, z)) return;
        LanternRemoval removal = new LanternRemoval(world, x, y, z, itemId);
        C6Result res = eng.onLanternRemoval(player.getUniqueId(), removal, nativeProof());
        if ("REMOVAL_NO_REFRESH".equals(res.code())) {
            player.sendMessage(Component.text("灯笼已撤除；该位置已登记，重新放置不会刷新进度。", NamedTextColor.YELLOW));
        }
    }

    // ------------------------------------------------------------------ teleport / move / join guards (central bridge calls)

    void handlePlayerTeleport(PlayerTeleportEvent event) {
        Era2C6Engine eng = engine;
        if (closed || eng == null || event == null || event.getPlayer() == null) return;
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

    void handlePlayerMove(PlayerMoveEvent event) {
        if (event instanceof PlayerTeleportEvent) return;
        Era2C6Engine eng = engine;
        if (closed || eng == null || event == null || event.getPlayer() == null || event.getTo() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        if (!actorPolicy.allowsPlayerAction(id, event.getPlayer().isOp())) return;
        Location to = event.getTo();
        if (to.getWorld() == null) return;
        eng.clearTeleportArrivalIfOutside(id, to.getWorld().getName(), to.getX(), to.getY(), to.getZ());
    }

    void handlePlayerJoin(PlayerJoinEvent event) {
        Era2C6Engine eng = engine;
        if (closed || eng == null || event == null || event.getPlayer() == null) return;
        UUID id = event.getPlayer().getUniqueId();
        if (!actorPolicy.allowsPlayerAction(id, event.getPlayer().isOp())) return;
        Location loc = event.getPlayer().getLocation();
        if (loc.getWorld() == null) return;
        eng.recordTeleportDestination(id, System.currentTimeMillis(),
                loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ());
    }

    private void resyncOnlineArrivals() {
        Era2C6Engine eng = engine;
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

    // ------------------------------------------------------------------ stage 4 combat (reuse central damage tracker)

    /**
     * Root keeps the existing central combat tracker switching on damage while this returns true; no second
     * EntityDamage listener is registered by C6.
     */
    boolean wantsCombatTracking(String worldName) {
        return isReadyForChapterSix() && world.equals(worldName)
                && ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, Era2C6Models.GOAL_PATROL_LIT_PERIMETER);
    }

    /**
     * Pure builder for real combat evidence from the central tracker's already-verified damage attribution.
     * Returns null for ineligible targets (unmanaged / turned / non-positive damage / total player damage below
     * half of max health), mirroring the existing C1/C2 native kill evidence semantics. Defense-event mobs are
     * marked DEFENSE_EVENT so the frozen engine explicitly rejects them; no player input or amount is accepted.
     */
    static CombatKill combatKillEvidence(
            UUID victimId, String worldName, boolean managedZombie, boolean defenseEventMob, boolean turnedZombie,
            String lastDamageCause, double killerDamage, double totalEligiblePlayerDamage, double maxHealth,
            long lastDamageEpochMs, long nowEpochMs) {
        if (victimId == null) return null;
        String world = worldName == null ? "" : worldName.trim();
        if (world.isEmpty() || world.length() > 64) return null;
        if (!managedZombie || turnedZombie) return null;
        if (!(killerDamage > 0.0) || !(totalEligiblePlayerDamage > 0.0) || !(maxHealth > 0.0)) return null;
        if (totalEligiblePlayerDamage < maxHealth * 0.5) return null;
        if (lastDamageEpochMs <= 0L || nowEpochMs <= 0L) return null;
        int basisPoints = playerDamageBasisPoints(killerDamage, totalEligiblePlayerDamage);
        KillOrigin origin = defenseEventMob ? KillOrigin.DEFENSE_EVENT : KillOrigin.NATURAL;
        String cause = lastDamageCause == null ? "NONE" : lastDamageCause;
        return new CombatKill("mob-" + victimId, world, "ZOMBIE", cause,
                lastDamageEpochMs, basisPoints, origin, nowEpochMs);
    }

    static int playerDamageBasisPoints(double killerDamage, double totalEligiblePlayerDamage) {
        if (!(killerDamage > 0.0) || !(totalEligiblePlayerDamage > 0.0)) return 0;
        long bps = Math.round(killerDamage * 10_000.0 / totalEligiblePlayerDamage);
        return (int) Math.max(0L, Math.min(10_000L, bps));
    }

    /**
     * Called by Root from the single existing central zombie-death listener when {@link #wantsCombatTracking}
     * was true; uses the central tracker's values (never a second damage listener or guessed operator).
     */
    void handleNativeZombieDeath(
            Player killer, UUID victimId, String worldName, boolean managedZombie, boolean defenseEventMob,
            boolean turnedZombie, String lastDamageCause, double killerDamage, double totalEligiblePlayerDamage,
            double maxHealth, long lastDamageEpochMs, long nowEpochMs) {
        if (closed || runtimeFault || killer == null || victimId == null) return;
        if (!isReadyForChapterSix() || !c6PlayerAllowed(killer)) return;
        if (!world.equals(worldName)) return;
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, Era2C6Models.GOAL_PATROL_LIT_PERIMETER)) return;
        CombatKill evidence = combatKillEvidence(victimId, worldName, managedZombie, defenseEventMob, turnedZombie,
                lastDamageCause, killerDamage, totalEligiblePlayerDamage, maxHealth, lastDamageEpochMs, nowEpochMs);
        if (evidence == null) return;
        Era2C6Engine eng = engine;
        if (eng == null) return;
        C6Result res = eng.onValidCombatKill(killer.getUniqueId(), evidence, nativeProof());
        if (res.credited()) notifyC6Progress(killer, res);
    }

    // ------------------------------------------------------------------ UI / tab / reconciliation

    /** Returns true when C6 owns the view (open or completed); false lets Root fall back to earlier chapters. */
    boolean sendNextViewIfCurrent(Player p) {
        if (p == null) return false;
        if (ledger.isChapterCompleted(Era2C6Models.CHAPTER_ID)) {
            p.sendMessage(Component.text("【第 6 章·点亮营地】", NamedTextColor.GOLD)
                    .append(Component.text(" 已全部完成！后续章节暂未开放。", NamedTextColor.GREEN)));
            return true;
        }
        Era2C6Engine eng = engine;
        if (eng == null || !ledger.isChapterOpen(Era2C6Models.CHAPTER_ID)) return false;
        if (!isReadyForChapterSix()) {
            p.sendMessage(Component.text("第 6 章原生接线尚未就绪。", NamedTextColor.YELLOW));
            return true;
        }
        int stage = ledger.currentActiveStage(Era2C6Models.CHAPTER_ID);
        p.sendMessage(Component.text("【第 6 章·点亮营地】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + stage + "/4", NamedTextColor.WHITE)));
        for (C6Goal g : eng.currentlyOpenC6Goals()) {
            int cur = ledger.goalCount(Era2C6Models.CHAPTER_ID, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(Era2C6Engine.goalDisplayName(g.goalId()),
                            g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));
            switch (g.operationKind()) {
                case DELIVER -> {
                    String alias = Era2C6Engine.shortDonateAlias(g.goalId());
                    String cmd = "/wq deliver " + alias;
                    line = line.append(Component.text("需 ", NamedTextColor.GRAY))
                            .append(Component.translatable(NativeEra1C1Service.vanillaTranslationKey(g.itemMaterial()),
                                    NamedTextColor.YELLOW))
                            .append(Component.text(" ", NamedTextColor.GRAY))
                            .append(Component.text("[提交]", NamedTextColor.GREEN)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
                }
                case FIELD_NODE_VISIT -> {
                    C6Site site = eng.terminalSite();
                    String coord = site == null ? ""
                            : "(" + (int) Math.floor(site.x()) + "," + (int) Math.floor(site.y()) + ","
                            + (int) Math.floor(site.z()) + ")";
                    line = line.append(Component.text("步行抵达 " + Era2C6Models.SIGNAL_TERMINAL_DISPLAY + coord + " ",
                                    NamedTextColor.GRAY))
                            .append(Component.text("[现场登记]", NamedTextColor.AQUA)
                                    .clickEvent(ClickEvent.runCommand("/wq report terminal"))
                                    .hoverEvent(HoverEvent.showText(Component.text("步行抵达后点击登记；传送落点无效",
                                            NamedTextColor.YELLOW))));
                }
                case FACILITY_VERIFY -> {
                    boolean optional = Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK.equals(g.goalId());
                    String cmd = optional ? "/wq verify lamp" : "/wq verify hub";
                    String need = optional ? "登记范围内需 2 盏红石灯（只读，不阻塞主线）"
                            : "登记煤发电机与能源调节器需实际同网、同许可范围";
                    line = line.append(Component.text(need + " ", NamedTextColor.GRAY))
                            .append(Component.text("[现场核验]", NamedTextColor.AQUA)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text("靠近营地供电枢纽只读核验真实设施",
                                            NamedTextColor.YELLOW))));
                }
                case TEAM_PRODUCTION_ORDER -> line = line.append(Component.text(
                        "在登记营地供电枢纽让煤发电机真实完成燃烧批次，贡献计入工单代表", NamedTextColor.GRAY));
                case PLACE_IN_REGISTERED_ZONE -> line = line.append(Component.text(
                        "在登记营地供电枢纽区域实际放置灯笼（8 个唯一位置，拆放不重复计分）", NamedTextColor.GRAY));
                case VALID_COMBAT_KILL -> line = line.append(Component.text(
                        "在营地外围完成有效战斗击杀（排除自动死亡与防御事件生物）", NamedTextColor.GRAY));
                case NPC_INTERACT -> {
                    boolean signoff = Era2C6Models.GOAL_ENGINEER_SIGNOFF.equals(g.goalId());
                    line = line.append(Component.text(signoff
                            ? "完成全部前置后右键营地工程师签收" : "右键营地工程师领取供电任务", NamedTextColor.GRAY));
                }
            }
            String guidance=MidgameGuide.hint(plugin,g.goalId(),"");
            if(!guidance.isBlank())line=line.append(Component.text(" · "+guidance,NamedTextColor.GRAY));
            p.sendMessage(line);
        }
        // Never expose internal transaction ids / UUIDs in player-facing text.
        if (ledger.pendingDonationTx().isPresent()) {
            p.sendMessage(Component.text("  ⚠ 存在待核对捐献事务，等待管理员核对。", NamedTextColor.RED));
        }
        return true;
    }

    List<String> tabCompleteDonateGoals(String prefix) {
        String pfx = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        Era2C6Engine eng = engine;
        if (eng == null || !isReadyForChapterSix()) return List.of();
        List<String> out = new ArrayList<>();
        for (C6Goal g : eng.currentlyOpenC6Goals()) {
            if (g.operationKind() != GoalOperation.DELIVER) continue;
            String alias = Era2C6Engine.shortDonateAlias(g.goalId());
            if (alias.startsWith(pfx)) out.add(alias);
        }
        return List.copyOf(out);
    }

    List<String> tabCompleteReportNodes() {
        if (!isReadyForChapterSix()) return List.of();
        return ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, Era2C6Models.GOAL_VISIT_HUB_TERMINAL)
                ? List.of("terminal") : List.of();
    }

    List<String> tabCompleteVerifyNodes() {
        return isReadyForChapterSix() ? List.of("hub", "lamp") : List.of();
    }

    C6Result reconcilePendingDonation(String txId, boolean debited) {
        Era2C6Engine eng = engine;
        if (eng == null) return C6Result.denied("C6_NATIVE_NOT_READY", "第 6 章引擎不可用，拒绝核销捐献事务。");
        return eng.reconcilePendingDonation(txId, debited);
    }

    boolean isReadyForChapterSix() {
        Era2C6Engine eng = engine;
        return !closed && !runtimeFault && authorized && eng != null
                && ledger.isChapterOpen(Era2C6Models.CHAPTER_ID)
                && c4Support != null && c4Support.c5RuntimeHealthy();
    }

    String primaryWorld() {
        return world;
    }

    private boolean c6PlayerAllowed(Player p) {
        return !closed && !runtimeFault && c4Support != null && c4Support.c5RuntimeHealthy()
                && p != null && p.isOnline() && !p.isDead()
                && p.getGameMode() == GameMode.SURVIVAL
                && actorPolicy.allowsPlayerAction(p.getUniqueId(), p.isOp())
                && (!productionMode || (p.getWorld() != null && world.equals(p.getWorld().getName())
                    && p.hasPermission("wasteland.era2.c6")));
    }

    private void notifyC6Progress(Player p, C6Result res) {
        if (res == null) return;
        if (res.credited()) {
            if (p != null && plugin instanceof WastelandProgression wp) wp.refreshLandAfterContribution(p);
            if (p != null && p.isOnline()) {
                String suffix = res.delta() > 0 ? " (" + res.newCount() + "/" + res.target() + ")" : "";
                p.sendMessage(Component.text("【第 6 章进度】", NamedTextColor.GREEN)
                        .append(Component.text(playerFacingMessage(res) + suffix, NamedTextColor.WHITE)));
            }
            if (res.chapterCompleted()) broadcastC6Completed();
        } else if (p != null && p.isOnline()) {
            p.sendMessage(Component.text("【第 6 章】" + playerFacingMessage(res), NamedTextColor.YELLOW));
        }
    }

    private void notifyC6TeamProgress(CoalFacilityRegistration registration, C6Result res) {
        if (registration == null || res == null || !res.credited()) return;
        Player representative = registration.teamRepresentative() == null
                ? null : Bukkit.getPlayer(registration.teamRepresentative());
        if (representative != null && representative.isOnline() && plugin instanceof WastelandProgression wp) {
            wp.refreshLandAfterContribution(representative);
        }
        Set<UUID> targets = new LinkedHashSet<>();
        if (registration.teamRepresentative() != null) targets.add(registration.teamRepresentative());
        targets.addAll(registration.teamMembers());
        for (UUID id : targets) {
            Player p = Bukkit.getPlayer(id);
            if (p == null || !p.isOnline()) continue;
            p.sendMessage(Component.text("【第 6 章进度】", NamedTextColor.GREEN)
                    .append(Component.text("煤发电机燃烧批次已登记 " + res.newCount() + "/" + res.target()
                            + "（贡献计入登记代表）", NamedTextColor.WHITE)));
        }
        if (res.chapterCompleted()) broadcastC6Completed();
    }

    private void broadcastC6Completed() {
        deactivateRuntime();
        // Chapter opening remains behind the independent native C7 gate; no reward is activated here.
        boolean next=plugin instanceof WastelandProgression wp && wp.tryOpenC7AfterC6();
        Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                .append(Component.text("第 6 章「点亮营地」已完成！"+(next?"第 7 章已开放。":"后续章节暂未开放。"),
                        NamedTextColor.GREEN)));
    }

    /** Player-facing text never exposes internal UUIDs / transaction ids / technical implementation details. */
    static String playerFacingMessage(C6Result res) {
        if (res == null) return "";
        String code = res.code() == null ? "" : res.code();
        if (code.equals("UNCERTAIN_PENDING") || code.equals("COMMIT_FAILED")
                || code.equals("LEDGER_FAULT") || code.equals("RESOLVE_FAILED")) {
            return "交付暂未确认，已保留待管理员核对，请勿重复提交。";
        }
        String msg = res.message() == null ? "" : res.message();
        return msg.replaceAll(UUID_REGEX, "待核对事务");
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2, dy = y1 - y2, dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }

    // ------------------------------------------------------------------ Bukkit inventory / territory adapters

    /** Same safe two-phase plain-material adapter as the existing C5 runtime (no custom metadata, saveData first). */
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

    private static final class C6LandClaimTerritoryPolicy implements TerritoryPolicy {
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
        deactivateRuntime();
        HandlerList.unregisterAll(this);
        engine = null;
        pendingC6Rules = null;
    }
}
