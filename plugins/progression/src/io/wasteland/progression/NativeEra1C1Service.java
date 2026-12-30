package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.deleted.xapocalypse.xApocalypseUtils;
import io.wasteland.progression.era1.Era1BalanceCandidate;
import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.ActionResult;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityPrecheck;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C2Engine;
import io.wasteland.progression.era1.Era1C3Engine;
import io.wasteland.progression.era1.Era1C3Engine.MedicalUseReservation;
import io.wasteland.progression.era1.Era1C3Engine.MedicalUseSnapshot;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.era1.Era1C4Engine.C4Result;
import io.wasteland.progression.era1.Era1C4Engine.DefenseOutcome;
import io.wasteland.progression.era1.Era1C4Engine.LandmarkPhysicalProof;
import io.wasteland.progression.era1.Era1C4Engine.TeamFacilityRegistration;
import io.wasteland.progression.era1.Era1C4VanillaFurnacePolicy;
import io.wasteland.progression.era1.Era1C4WiringPolicy;
import io.wasteland.progression.era1.Era1C4WiringPolicy.AnchorCheck;
import io.wasteland.progression.era1.Era1C4WiringPolicy.AnchorObservation;
import io.wasteland.progression.era1.Era1C4WiringPolicy.AnchorSpec;
import io.wasteland.progression.era1.Era1C4WiringPolicy.CompletedRewardHint;
import io.wasteland.progression.era1.Era1C4WiringPolicy.TeamFacilitySpec;
import io.wasteland.progression.era1.Era1Models.Era1Manifest;
import io.wasteland.progression.era1.Era1Models.GoalMetadata;
import io.wasteland.progression.era1.Era1Models.OperationKind;
import io.wasteland.progression.era1.Era1Models.SiteRef;
import io.wasteland.progression.era2.Era2C5Engine.C5Result;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.AsyncMachineSnapshot;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonModels.PendingHybridMedicalTx;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SeasonPluginGate;
import io.wasteland.progression.season.SeasonRuntimeFacade;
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
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;
import org.bukkit.block.data.type.Bed;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.logging.Level;

/**
 * Restricted QA-only Paper native vertical slice for Era I Chapters 1-4 (C1 + C2 + C3 + C4).
 *
 * - C1-C3 are active ONLY when SEASON_ACTIVE + qa-season-mutations + qa-era1-c1-native are all authorized
 *   AND SeasonLedger carries verified TEST_ONLY_SYNTHETIC frozen JSON bindings.
 * - C4 native wiring is ADDITIONALLY explicitly opted in by {@code qa-era1-c4-native=true} plus an exact
 *   terminal NPC id / concrete physical anchor / relay anchor config; absent config fails closed.
 * - Routes /wq next, /wq status, /wq donate|deliver, /wq verify, /wq report, NPC interact, combat kills,
 *   medicine use (before/after differential) and block events strictly by active chapter
 *   (C1 -> C2 -> C3 -> C4; zero stale views of earlier chapters once the next one opens).
 * - Preserves 100% of verified C1-C3 behavior and adds the C4 route: exact terminal NPC, three configured
 *   loaded physical landmark anchors (dock must BARREL), teleport/coord-coupon guards, exact deliveries with
 *   console reconciliation, read-only frozen relay facility block scan, async Slimefun snapshot seam +
 *   QA-pinned same-claim team registration, and a non-command defense receipt seam. Era advance is ONLY
 *   requested through a Root-injected real SeasonEraTransitionAdapter; default is explicitly blocked.
 * - Any native operator that is not enabled/verified is explicitly blocked; the service never fabricates progress.
 */
public final class NativeEra1C1Service implements Listener {
    public static final String CONFIG_QA_C1_NPC_ID = "qa-era1-c1-npc-id";
    public static final String CONFIG_QA_C2_DOCK = "qa-era1-c2-dock";
    public static final String CONFIG_QA_C2_GRANARY = "qa-era1-c2-granary";
    public static final String CONFIG_QA_C3_MEDIC_NPC_ID = "qa-era1-c3-medic-npc-id";
    public static final String CONFIG_QA_C3_MEDIC = "qa-era1-c3-medic";
    public static final String CONFIG_QA_C3_RECON = "qa-era1-c3-recon";
    public static final String CONFIG_QA_C3_TRIAGE = "qa-era1-c3-triage";
    /** Must be explicitly true in isolated QA after the native medical probe passes; default false = blocked. */
    public static final String CONFIG_QA_C3_MEDICAL_NATIVE = "qa-era1-c3-medical-native";
    /** Explicit isolated-QA C4 opt-in; default false keeps C4 native wiring blocked. */
    public static final String CONFIG_QA_C4_NATIVE = "qa-era1-c4-native";
    /** Exact registered FancyNpcs terminal ID; the NPC must be in the frozen world at 36.5,72,36.5. */
    public static final String CONFIG_QA_C4_TERMINAL_NPC_ID = "qa-era1-c4-terminal-npc-id";
    /** Concrete loaded anchor specs: MATERIAL,X,Y,Z. Dock MUST be BARREL. */
    public static final String CONFIG_QA_C4_ANCHOR_DOCK = "qa-era1-c4-anchor-dock";
    public static final String CONFIG_QA_C4_ANCHOR_EAST_CAMP_A = "qa-era1-c4-anchor-east-camp-a";
    public static final String CONFIG_QA_C4_ANCHOR_EAST_CAMP_B = "qa-era1-c4-anchor-east-camp-b";
    /** Frozen relay facility block anchor: X,Y,Z (must equal TEST_ONLY_C4_RELAY_FACILITY 1050,70,1050). */
    public static final String CONFIG_QA_C4_RELAY_ANCHOR = "qa-era1-c4-relay-anchor";
    /** QA-pinned team facility: world,x,y,z,machineId,teamId; no player-supplied team input exists. */
    public static final String CONFIG_QA_C4_TEAM_FACILITY = "qa-era1-c4-team-facility";
    public static final String CONFIG_QA_C4_TEAM_REPRESENTATIVE = "qa-era1-c4-team-representative";
    public static final String CONFIG_QA_C4_TEAM_MEMBERS = "qa-era1-c4-team-members";
    /** Independent new-version candidate gate for the C4 vanilla public furnace route + chapter budgets. Default false. */
    public static final String CONFIG_ERA1_BALANCE_CANDIDATE = "qa-era1-balance-candidate-v2";

    // P3-109 explicit production keys (never reuse qa-* switches as production gates).
    public static final String CONFIG_PRODUCTION_ERA1_CONTENT_JSON = "season-production-era1-content-json";
    public static final String CONFIG_PRODUCTION_C1_NPC_ID = "season-production-c1-npc-id";
    public static final String CONFIG_PRODUCTION_C2_DOCK = "season-production-c2-dock";
    public static final String CONFIG_PRODUCTION_C2_GRANARY = "season-production-c2-granary";
    public static final String CONFIG_PRODUCTION_C3_MEDIC_NPC_ID = "season-production-c3-medic-npc-id";
    public static final String CONFIG_PRODUCTION_C3_MEDIC = "season-production-c3-medic";
    public static final String CONFIG_PRODUCTION_C3_RECON = "season-production-c3-recon";
    public static final String CONFIG_PRODUCTION_C3_TRIAGE = "season-production-c3-triage";
    public static final String CONFIG_PRODUCTION_C3_MEDICAL_NATIVE = "season-production-c3-medical-native";
    public static final String CONFIG_PRODUCTION_C4_TERMINAL_NPC_ID = "season-production-c4-terminal-npc-id";
    public static final String CONFIG_PRODUCTION_C4_ANCHOR_DOCK = "season-production-c4-anchor-dock";
    public static final String CONFIG_PRODUCTION_C4_ANCHOR_EAST_CAMP_A = "season-production-c4-anchor-east-camp-a";
    public static final String CONFIG_PRODUCTION_C4_ANCHOR_EAST_CAMP_B = "season-production-c4-anchor-east-camp-b";
    public static final String CONFIG_PRODUCTION_C4_RELAY_ANCHOR = "season-production-c4-relay-anchor";
    public static final String CONFIG_PRODUCTION_C4_TEAM_FACILITY = "season-production-c4-team-facility";
    public static final String CONFIG_PRODUCTION_C4_TEAM_REPRESENTATIVE = "season-production-c4-team-representative";
    public static final String CONFIG_PRODUCTION_C4_TEAM_MEMBERS = "season-production-c4-team-members";

    private static final int FACILITY_SCAN_RADIUS = 6;
    private static final int FACILITY_SCAN_DY_MIN = -2;
    private static final int FACILITY_SCAN_DY_MAX = 4;
    private static final int DOCK_BARREL_SCAN_RADIUS = 3;
    private static final int MAX_TRACKED_COMBAT_ENTITIES = 512;
    private static final int MAX_TRACKED_MEDICAL_USES = 128;
    /** xApocalypse medicine PDC key (STRING: bandage | antibiotics | z_antidote), verified in API-MAP §2.1. */
    private static final NamespacedKey XAPOCALYPSE_MEDICINE_KEY = Objects.requireNonNull(
            NamespacedKey.fromString("xapocalypse:medicine"), "xapocalypse:medicine");

    private static final class CombatTracker {
        final Map<UUID, Double> playerDamage = new LinkedHashMap<>();
        long lastDamageEpochMs;
    }

    /**
     * One in-flight medicine use bound to exactly ONE native event object: captured at LOWEST (main hand PDC id,
     * held slot, before snapshot) and resolved at MONITOR of that same event. A later PlayerItemConsumeEvent
     * is an independent use with its own reservation.
     */
    private static final class PendingMedicalUse {
        final UUID player;
        final String txId;
        final MedicalUseSnapshot before;
        final int heldSlot; final Object eventIdentity; boolean nestedInterference;
        PendingMedicalUse(UUID player, String txId, MedicalUseSnapshot before, int heldSlot, Object eventIdentity) {
            this.player = player;
            this.txId = txId;
            this.before = before;
            this.heldSlot = heldSlot; this.eventIdentity = eventIdentity;
        }
    }

    private final JavaPlugin plugin;
    private final SeasonLedger ledger;
    private final TerritoryPolicy territory;
    private final SeasonActorPolicy actorPolicy;
    private final boolean productionMode;
    private final Era1Manifest productionManifest;
    private final String exactNpcId;
    private final String exactMedicNpcId;
    private final boolean medicalNativeEnabled;
    private final Map<String, double[]> c3SiteCoords;
    private final Era1C1Engine engine;
    private Era1C2Engine c2Engine;
    private Era1C3Engine c3Engine;
    private volatile Era1C4Engine c4Engine;
    private volatile SeasonC5RuntimeSupport c5Support;
    private volatile SeasonC6RuntimeSupport c6Support;
    private volatile SeasonC7RuntimeSupport c7Support;
    private volatile SeasonC8RuntimeSupport c8Support;
    private volatile LaterSeasonRuntimeSupport laterSupport;
    private volatile NativePublicRouteDirectory publicRouteDirectory;
    void bindPublicRouteDirectory(NativePublicRouteDirectory directory){publicRouteDirectory=directory;}
    void bindLaterRuntimeSupport(LaterSeasonRuntimeSupport support){
        if(!Bukkit.isPrimaryThread()||support==null||laterSupport!=null)throw new IllegalStateException("invalid later binding");
        laterSupport=support;
    }
    void bindC8RuntimeSupport(SeasonC8RuntimeSupport support){
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("main thread required");
        Objects.requireNonNull(support,"support");
        if(c8Support!=null)throw new IllegalStateException("C8 already bound");
        c8Support=support;
    }
    void bindC7RuntimeSupport(SeasonC7RuntimeSupport support){
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("main thread required");
        Objects.requireNonNull(support,"support");
        if(c7Support!=null)throw new IllegalStateException("C7 already bound");
        c7Support=support;
    }
    void bindC6RuntimeSupport(SeasonC6RuntimeSupport support){
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("main thread required");
        Objects.requireNonNull(support,"support");
        if(c6Support!=null)throw new IllegalStateException("C6 already bound");
        c6Support=support;
    }
    private volatile SeasonEraTransitionAdapter c4EraTransitionAdapter;
    private Era1C4Engine.DefenseReceiptAuthority c4DefenseAuthority;
    private volatile C4MachineSource c4MachineSource;
    private volatile boolean c4TeamAccepting;
    private boolean c4TeamClosedForever;
    private Era1VanillaFurnaceBridge era1VanillaFurnaceBridge;
    private final java.util.concurrent.ArrayBlockingQueue<AsyncMachineSnapshot> c4MachineQueue =
            new java.util.concurrent.ArrayBlockingQueue<>(Era1C4Engine.MAX_PENDING_MACHINE_SNAPSHOTS);
    private final Map<UUID, Long> c4Teleports = new HashMap<>();
    private final Map<UUID, Set<String>> c4TeleportArrivals = new HashMap<>();

    /** Root's verified event adapter, not a player/team registration or a grant API. */
    interface C4MachineSource {
        boolean verifySuccessOnMainThread(AsyncMachineSnapshot snapshot);
    }
    private final boolean c4NativeEnabled;
    private final boolean era1BalanceCandidateEnabled;
    private final String exactC4TerminalNpcId;
    private final Map<String, AnchorSpec> c4Anchors;
    private final int[] c4RelayAnchor;
    private final TeamFacilitySpec c4TeamFacility;
    private final UUID c4TeamRepresentative;
    private final ProductionFacilityTeam c4ProductionTeam=new ProductionFacilityTeam();
    private final Set<UUID> c4TeamMembers;
    private final xApocalypse xa;
    private final boolean fancyNpcsHooked;
    private final boolean landClaimHooked;
    private final LinkedHashMap<UUID, CombatTracker> combatDamage = new LinkedHashMap<>(64, 0.75f, true);
    private final LinkedHashMap<UUID, PendingMedicalUse> pendingMedicalUses = new LinkedHashMap<>(32, 0.75f, true);

    public NativeEra1C1Service(JavaPlugin plugin, SeasonRuntimeFacade facade) {
        this(plugin, facade, SeasonActorPolicy.qaOnly(), null, false);
    }

    /**
     * P3-109 production constructor. Uses the explicit production activation actor policy and the
     * canonical PRODUCTION_CANDIDATE era1 manifest (real configured sites/NPC/facility, no TEST_ONLY).
     */
    public NativeEra1C1Service(JavaPlugin plugin, SeasonRuntimeFacade facade,
                               SeasonActorPolicy actorPolicy, Era1Manifest productionManifest) {
        this(plugin, facade, actorPolicy, productionManifest, productionManifest != null);
    }

    private NativeEra1C1Service(JavaPlugin plugin, SeasonRuntimeFacade facade,
                                SeasonActorPolicy actorPolicy, Era1Manifest productionManifest,
                                boolean productionMode) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(facade, "facade");
        this.ledger = facade.seasonLedger()
                .orElseThrow(() -> new IllegalStateException("SeasonLedger unavailable for NativeEra1C1Service"));
        this.productionMode = productionMode;
        this.productionManifest = productionManifest;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        if (productionMode && productionManifest == null) {
            throw new IllegalStateException("production era1 canonical manifest missing");
        }

        Plugin xaPlugin = plugin.getServer().getPluginManager().getPlugin("xApocalypse");
        this.xa = (xaPlugin instanceof xApocalypse x && x.isEnabled()) ? x : null;

        Plugin lcPlugin = plugin.getServer().getPluginManager().getPlugin("LandClaimPlugin");
        this.landClaimHooked = lcPlugin != null && lcPlugin.isEnabled();
        this.territory = landClaimHooked ? new NativeLandClaimTerritoryPolicy() : TerritoryPolicy.NO_LANDCLAIM;

        this.exactNpcId = cfg(CONFIG_QA_C1_NPC_ID, CONFIG_PRODUCTION_C1_NPC_ID, null);
        this.exactMedicNpcId = cfg(CONFIG_QA_C3_MEDIC_NPC_ID, CONFIG_PRODUCTION_C3_MEDIC_NPC_ID, null);
        this.medicalNativeEnabled = cfgBool(CONFIG_QA_C3_MEDICAL_NATIVE, CONFIG_PRODUCTION_C3_MEDICAL_NATIVE, false);
        this.c4NativeEnabled = productionMode || cfgBool(CONFIG_QA_C4_NATIVE, null, false);
        this.era1BalanceCandidateEnabled = c4NativeEnabled && (productionMode
                ? plugin.getConfig().getBoolean("season-production-c4-vanilla-route",false)
                : plugin.getConfig().getBoolean(CONFIG_ERA1_BALANCE_CANDIDATE, false));
        String rawC4Npc = cfg(CONFIG_QA_C4_TERMINAL_NPC_ID, CONFIG_PRODUCTION_C4_TERMINAL_NPC_ID, null);
        this.exactC4TerminalNpcId = (rawC4Npc == null || rawC4Npc.isBlank()) ? null : rawC4Npc.trim();
        Map<String, AnchorSpec> anchors = new TreeMap<>();
        putAnchor(anchors, Era1C4Engine.LANDMARK_DOCK_BARREL,
                Era1C4WiringPolicy.parseAnchor(cfg(CONFIG_QA_C4_ANCHOR_DOCK, CONFIG_PRODUCTION_C4_ANCHOR_DOCK, null)));
        putAnchor(anchors, Era1C4Engine.LANDMARK_EAST_CAMP_A,
                Era1C4WiringPolicy.parseAnchor(cfg(CONFIG_QA_C4_ANCHOR_EAST_CAMP_A, CONFIG_PRODUCTION_C4_ANCHOR_EAST_CAMP_A, null)));
        putAnchor(anchors, Era1C4Engine.LANDMARK_EAST_CAMP_B,
                Era1C4WiringPolicy.parseAnchor(cfg(CONFIG_QA_C4_ANCHOR_EAST_CAMP_B, CONFIG_PRODUCTION_C4_ANCHOR_EAST_CAMP_B, null)));
        this.c4Anchors = Collections.unmodifiableMap(anchors);
        this.c4RelayAnchor = Era1C4WiringPolicy.parseCoordTriple(
                cfg(CONFIG_QA_C4_RELAY_ANCHOR, CONFIG_PRODUCTION_C4_RELAY_ANCHOR, null));
        this.c4TeamFacility = Era1C4WiringPolicy.parseTeamFacility(
                cfg(CONFIG_QA_C4_TEAM_FACILITY, CONFIG_PRODUCTION_C4_TEAM_FACILITY, null));
        this.c4TeamRepresentative = Era1C4WiringPolicy.parseUuid(
                cfg(CONFIG_QA_C4_TEAM_REPRESENTATIVE, CONFIG_PRODUCTION_C4_TEAM_REPRESENTATIVE, null));
        this.c4TeamMembers = Era1C4WiringPolicy.parseUuidList(
                cfg(CONFIG_QA_C4_TEAM_MEMBERS, CONFIG_PRODUCTION_C4_TEAM_MEMBERS, null));
        Map<String, double[]> c3 = new TreeMap<>();
        putCoord(c3, Era1C2Engine.C3_MEDIC_SITE, parseCoordTriple(cfg(CONFIG_QA_C3_MEDIC, CONFIG_PRODUCTION_C3_MEDIC, null)));
        putCoord(c3, Era1C2Engine.C3_TRIAGE_RECON_SITE, parseCoordTriple(cfg(CONFIG_QA_C3_RECON, CONFIG_PRODUCTION_C3_RECON, null)));
        putCoord(c3, Era1C2Engine.C3_TRIAGE_SITE, parseCoordTriple(cfg(CONFIG_QA_C3_TRIAGE, CONFIG_PRODUCTION_C3_TRIAGE, null)));
        this.c3SiteCoords = Collections.unmodifiableMap(c3);
        double[] c2Dock = parseCoordTriple(cfg(CONFIG_QA_C2_DOCK, CONFIG_PRODUCTION_C2_DOCK, null));
        double[] c2Granary = parseCoordTriple(cfg(CONFIG_QA_C2_GRANARY, CONFIG_PRODUCTION_C2_GRANARY, null));
        if (productionMode) validateProductionConfig();
        this.engine = new Era1C1Engine(ledger, territory, exactNpcId, c2Dock, c2Granary, actorPolicy, productionManifest);
        ensureC2Engine();
        ensureC3Engine();
        ensureC4Engine();
        ensureEra1VanillaFurnaceBridge();

        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        if (c4NativeEnabled) {
            // One fixed consumer task; async arrivals never create an unbounded scheduler backlog.
            Bukkit.getScheduler().runTaskTimer(plugin, this::processPendingC4TeamOrders, 1L, 1L);
        }

        Plugin fnPlugin = plugin.getServer().getPluginManager().getPlugin("FancyNpcs");
        if (fnPlugin != null && fnPlugin.isEnabled()) {
            var bridge = new Era1FancyNpcsBridgeListener(plugin, this);
            plugin.getServer().getPluginManager().registerEvents(bridge, plugin);
            var regionQuery = plugin.getServer().getServicesManager().load(io.wasteland.progression.api.RegionQueryService.class);
            if (regionQuery instanceof RegionManager manager) manager.bindNativeNpcHandoff(bridge::onRegionOwnedInteract);
            this.fancyNpcsHooked = true;
        } else {
            this.fancyNpcsHooked = false;
            plugin.getLogger().warning("[P3-Era1-Native] FancyNpcs plugin not enabled; NPC interact listener inactive.");
        }
        plugin.getLogger().info("[P3-Era1-Native] QA-only C1/C2/C3 native vertical slice ready: season="
                + engine.frozenC1().seasonId() + " world=" + engine.primaryC1World()
                + " fancyNpcs=" + fancyNpcsHooked + " landClaim=" + landClaimHooked
                + " xApocalypse=" + (xa != null)
                + " c1Open=" + ledger.isChapterOpen(1)
                + " c2Open=" + ledger.isChapterOpen(2)
                + " c2Recovered=" + engine.wasC2RecoveredOnInit()
                + " c3Recovered=" + (c2Engine != null && c2Engine.wasC3RecoveredOnInit())
                + " c3Open=" + ledger.isChapterOpen(3)
                + " c4Recovered=" + (c3Engine != null && c3Engine.wasC4RecoveredOnInit())
                + " c4NativeEnabled=" + c4NativeEnabled
                + " c4Open=" + ledger.isChapterOpen(4)
                + " c4Done=" + ledger.isChapterCompleted(4)
                + " c4Engine=" + (c4Engine != null)
                + " c4EraAdapterWired=" + (c4EraTransitionAdapter != null)
                + " medicalNative=" + medicalNativeEnabled
                + " infectionApi=" + isMedicineOperatorAvailable());
    }

    private String cfg(String qaKey, String productionKey, String def) {
        String key = productionMode ? productionKey : qaKey;
        return plugin.getConfig().getString(key, def == null ? null : def);
    }

    private boolean cfgBool(String qaKey, String productionKey, boolean def) {
        String key = productionMode ? productionKey : qaKey;
        return key == null ? def : plugin.getConfig().getBoolean(key, def);
    }

    private void validateProductionConfig() {
        List<String> missing = new ArrayList<>();
        if (exactNpcId == null || exactNpcId.isBlank()) missing.add(CONFIG_PRODUCTION_C1_NPC_ID);
        if (exactMedicNpcId == null || exactMedicNpcId.isBlank()) missing.add(CONFIG_PRODUCTION_C3_MEDIC_NPC_ID);
        if (exactC4TerminalNpcId == null) missing.add(CONFIG_PRODUCTION_C4_TERMINAL_NPC_ID);
        if (!c4Anchors.keySet().containsAll(List.of(Era1C4Engine.LANDMARK_DOCK_BARREL,
                Era1C4Engine.LANDMARK_EAST_CAMP_A, Era1C4Engine.LANDMARK_EAST_CAMP_B))) {
            missing.add(CONFIG_PRODUCTION_C4_ANCHOR_DOCK + "/" + CONFIG_PRODUCTION_C4_ANCHOR_EAST_CAMP_A
                    + "/" + CONFIG_PRODUCTION_C4_ANCHOR_EAST_CAMP_B);
        }
        if (c4RelayAnchor == null) missing.add(CONFIG_PRODUCTION_C4_RELAY_ANCHOR);
        if (c4TeamFacility == null && (!era1BalanceCandidateEnabled || plugin.getConfig().getStringList("season-production-c4-vanilla-furnaces").isEmpty())) missing.add(CONFIG_PRODUCTION_C4_TEAM_FACILITY);


        if (!missing.isEmpty()) {
            throw new IllegalStateException("正式 C1-C4 生产站点/厂区配置缺失或无效，已 fail-closed: " + String.join(", ", missing));
        }
        if (c4TeamRepresentative!=null && !actorPolicy.allowsSharedContributionIdentity(c4TeamRepresentative)
                || c4TeamMembers!=null && c4TeamMembers.stream().anyMatch(id -> !actorPolicy.allowsSharedContributionIdentity(id))) {
            throw new IllegalStateException("正式 C1-C4 团队配置包含被正式策略拒绝的合成/QA 身份，已 fail-closed");
        }
    }

    private static void putCoord(Map<String, double[]> target, String key, double[] coords) {
        if (coords != null) target.put(key, coords);
    }

    private static void putAnchor(Map<String, AnchorSpec> target, String key, AnchorSpec spec) {
        if (spec != null) target.put(key, spec);
    }

    public Era1C1Engine engine() { return engine; }
    public Optional<Era1C2Engine> c2Engine() { ensureC2Engine(); return Optional.ofNullable(c2Engine); }
    public Optional<Era1C3Engine> c3Engine() { ensureC3Engine(); return Optional.ofNullable(c3Engine); }
    Optional<Era1C4Engine> c4Engine() { ensureC4Engine(); return Optional.ofNullable(c4Engine); }
    public boolean isFancyNpcsHooked() { return fancyNpcsHooked; }
    public boolean isLandClaimHooked() { return landClaimHooked; }
    public boolean isMedicalNativeEnabled() { return medicalNativeEnabled; }
    public boolean isC4NativeEnabled() { return c4NativeEnabled; }
    boolean isEra1BalanceCandidateEnabled() { return era1BalanceCandidateEnabled; }
    public boolean isC4EraAdapterWired() { return c4EraTransitionAdapter != null; }

    private void ensureC2Engine() {
        if (c2Engine == null && (ledger.isChapterOpen(2) || ledger.isChapterCompleted(2)) && ledger.hasFrozenContentBinding(2)) {
            c2Engine = new Era1C2Engine(ledger, territory, exactNpcId, c3SiteCoords, actorPolicy, productionManifest);
        }
    }

    private void ensureC3Engine() {
        if (c3Engine == null && (ledger.isChapterOpen(3) || ledger.isChapterCompleted(3)) && ledger.hasFrozenContentBinding(3)) {
            c3Engine = new Era1C3Engine(ledger, territory, exactMedicNpcId, medicalNativeEnabled && isMedicineOperatorAvailable(),
                    actorPolicy, productionManifest);
        }
    }

    /**
     * Lazily creates the C4 engine ONLY after explicit QA opt-in AND C3 has frozen/opened C4 in the
     * real ledger. Missing exact terminal NPC id or invalid/unverified frozen C4 binding = fail closed
     * (c4Engine stays null; no progress is ever fabricated by a command).
     */
    private void ensureC4Engine() {
        if (c4Engine != null) return;
        if (!c4NativeEnabled) return;
        if (!(ledger.isChapterOpen(4) || ledger.isChapterCompleted(4))) return;
        if (!ledger.hasFrozenContentBinding(4)) return;
        if (exactC4TerminalNpcId == null) {
            plugin.getLogger().warning("[P3-Era1-Native] C4 native wiring blocked: missing exact "
                    + (productionMode ? CONFIG_PRODUCTION_C4_TERMINAL_NPC_ID : CONFIG_QA_C4_TERMINAL_NPC_ID));
            return;
        }
        try {
            c4Engine = new Era1C4Engine(ledger, territory, exactC4TerminalNpcId, this::requestC4EraAdvance,
                    actorPolicy, productionManifest);
            if (productionMode) {
                var frozen = c4Engine.frozenC4();
                if (frozen.mode() != io.wasteland.progression.era1.Era1Models.CompileMode.PRODUCTION_CANDIDATE) {
                    throw new IllegalStateException("正式 C4 冻结内容不是 PRODUCTION_CANDIDATE: " + frozen.mode());
                }
                for (var site : frozen.relevantSites().values()) {
                    if (site == null || site.isSynthetic() || !site.isProductionReady()) {
                        throw new IllegalStateException("正式 C4 站点未冻结为真实可用/非合成: "
                                + (site == null ? "-" : site.refId()));
                    }
                }
                if (c4Engine.expectedRelaySiteId() == null || c4Engine.expectedRelaySiteId().isBlank()) {
                    throw new IllegalStateException("正式 C4 冻结内容缺少中继设施站点");
                }
            } else if (!Era1C4WiringPolicy.expectedFrozenSites(c4Engine.frozenC4().relevantSites())
                    || !"TEST_ONLY_C4_RELAY_FACILITY".equals(c4Engine.expectedRelaySiteId())) {
                throw new IllegalStateException("C4 frozen sites differ from authorized task-36 fixtures; no rewrite allowed");
            }
            for (var teleport : c4Teleports.entrySet()) c4Engine.recordTeleport(teleport.getKey(), teleport.getValue());
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (!actorPolicy.allowsPlayerAction(online.getUniqueId(), online.isOp())) continue;
                Set<String> arrivals = c4TeleportArrivals.computeIfAbsent(online.getUniqueId(), id -> new HashSet<>());
                for (String node : List.of(Era1C4Engine.LANDMARK_DOCK_BARREL,
                        Era1C4Engine.LANDMARK_EAST_CAMP_A, Era1C4Engine.LANDMARK_EAST_CAMP_B)) {
                    if (withinC4Site(online.getLocation(), c4Engine.frozenC4().relevantSites().get(node), 6.0)) arrivals.add(node);
                }
            }
            plugin.getLogger().info("[P3-Era1-Native] C4 native wiring ready: world=" + c4Engine.primaryC4World()
                    + " terminalNpcBound=true relaySite=" + c4Engine.expectedRelaySiteId()
                    + " anchors=" + c4Anchors.keySet()
                    + " relayAnchor=" + Arrays.toString(c4RelayAnchor)
                    + " teamFacility=" + (c4TeamFacility != null ? c4TeamFacility.facilityKey() : "UNCONFIGURED")
                    + " eraAdapterWired=" + (c4EraTransitionAdapter != null));
            ensureEra1VanillaFurnaceBridge();
        } catch (RuntimeException ex) {
            c4Engine = null;
            plugin.getLogger().log(Level.SEVERE, "[P3-Era1-Native] C4 native wiring refused (fail-closed): " + ex.getMessage(), ex);
        }
    }

    /** Registers the independent candidate vanilla-furnace listener only after C4 is truly ready. */
    private void ensureEra1VanillaFurnaceBridge() {
        if (!era1BalanceCandidateEnabled || c4Engine == null || era1VanillaFurnaceBridge != null) return;
        if (!Bukkit.isPrimaryThread()) return;
        try {
            era1VanillaFurnaceBridge = new Era1VanillaFurnaceBridge(plugin, this);
            plugin.getLogger().info("[P3-Era1-Native] C4 vanilla public furnace candidate route ready (version="
                    + Era1BalanceCandidate.VERSION + ", manifest=" + Era1BalanceCandidate.MANIFEST_VERSION
                    + ", registeredFurnaces=" + era1VanillaFurnaceBridge.registeredFurnaceCount() + ")");
        } catch (RuntimeException | LinkageError ex) {
            era1VanillaFurnaceBridge = null;
            plugin.getLogger().log(Level.SEVERE, "[P3-Era1-Native] C4 vanilla public furnace candidate route refused (fail-closed)", ex);
        }
    }

    /** The medical native operator exists only when xApocalypse AND its InfectionManager are live. */
    private boolean isMedicineOperatorAvailable() {
        if (xa == null) return false;
        try {
            return xa.getInfectionManager() != null;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ C4 Root integration seams

    /**
     * Root-owned injection point for the REAL era transition adapter. The service never constructs a
     * fake adapter and never applies difficulty / confirms an era / opens C5 by itself. Until Root
     * injects a real adapter bound to THIS SeasonLedger, C4 completion explicitly returns
     * ERA_ADVANCE_TRIGGER_UNWIRED and leaves the ledger transition at NONE.
     */
    void injectC4EraTransitionAdapter(SeasonEraTransitionAdapter adapter) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        Objects.requireNonNull(adapter, "adapter");
        if (c4EraTransitionAdapter != null) throw new IllegalStateException("era adapter already bound");
        this.c4EraTransitionAdapter = adapter;
    }

    /** Called once by Root composition root; the same package Runtime must retain this exact authority. */
    void bindC4DefenseAuthority(Era1C4Engine.DefenseReceiptAuthority authority) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        Objects.requireNonNull(authority, "authority");
        if (c4DefenseAuthority != null) throw new IllegalStateException("defense authority already bound");
        c4DefenseAuthority = authority;
    }

    /** No adapter is installed by default. Root binds only after javap + genuine success-event verification. */
    void bindC4MachineSource(C4MachineSource source) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        Objects.requireNonNull(source, "source");
        if (c4MachineSource != null) throw new IllegalStateException("machine source already bound");
        c4MachineSource = source;
    }

    /**
     * Root-owned C5 runtime support binding. This is the only way C5 commands/NPC interactions are routed;
     * absent binding = explicit blocked state. Binding itself never opens C5 or writes contribution.
     */
    void bindC5RuntimeSupport(SeasonC5RuntimeSupport support) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        Objects.requireNonNull(support, "support");
        if (c5Support != null) throw new IllegalStateException("C5 runtime support already bound");
        c5Support = support;
    }

    private SeasonEraTransitionAdapter.TransitionResult requestC4EraAdvance(UUID applicant) {
        SeasonEraTransitionAdapter adapter = c4EraTransitionAdapter;
        if (adapter == null) {
            return new SeasonEraTransitionAdapter.TransitionResult(
                    SeasonEraTransitionAdapter.TransitionOutcomeCode.REJECTED_PAUSED_OR_BLOCKED,
                    ledger.currentEra(), ledger.currentDifficulty(), ledger.eraTransitionState(),
                    "ERA_ADVANCE_TRIGGER_UNWIRED: Root 尚未注入真实 SeasonEraTransitionAdapter（默认显式阻塞，不自动升时代/难度）");
        }
        try {
            return adapter.requestAdvance(applicant);
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.SEVERE, "[P3-Era1-Native] C4 era transition adapter request failed", ex);
            return new SeasonEraTransitionAdapter.TransitionResult(
                    SeasonEraTransitionAdapter.TransitionOutcomeCode.REJECTED_INVALID_STATE,
                    ledger.currentEra(), ledger.currentDifficulty(), ledger.eraTransitionState(),
                    "ERA_ADVANCE_TRIGGER_ERROR: " + ex.getClass().getSimpleName());
        }
    }

    /**
     * Cold-restart recovery seam (Root/manual only, never a player command): only asks the real injected
     * adapter to request advancement when C4 is already COMPLETED and transition state is NONE. An
     * existing REQUESTED/APPLYING/RECONCILIATION transition is left untouched by the engine.
     */
    C4Result recoverPendingC4EraAdvanceRequest(UUID applicant) {
        if (!Bukkit.isPrimaryThread()) return C4Result.denied("NOT_MAIN_THREAD", "恢复请求仅限主线程。");
        ensureC4Engine();
        if (c4Engine == null) {
            return C4Result.denied("C4_NATIVE_NOT_READY", "第 4 章原生接线未启用或引擎不可用，拒绝恢复请求。");
        }
        return c4Engine.recoverEraAdvanceRequest(applicant);
    }

    /**
     * C4 native defense seam. ONLY a real Root-owned Runtime callback (task 34) may call this with a
     * genuine {@link SeasonDefenseReceipt} plus its {@link Era1C4Engine.DefenseReceiptAuthority}.
     * It is intentionally NOT reachable from any /wq command and never constructs/synthesises a receipt.
     * Returns the real engine outcome (success/failure plus the separately gated optional bonus result).
     */
    DefenseOutcome handleNativeC4DefenseReceipt(
            SeasonDefenseReceipt receipt,
            Era1C4Engine.DefenseReceiptAuthority authority) {
        if (!Bukkit.isPrimaryThread()) {
            return c4DefenseDenied("NOT_MAIN_THREAD", "站防回执只能在主线程由 Root Runtime 回调提交。");
        }
        ensureC4Engine();
        if (!c4NativeEnabled || c4Engine == null) {
            return c4DefenseDenied("C4_NATIVE_DISABLED", "第 4 章 QA 原生接线未启用或引擎不可用，站防回执显式阻塞。");
        }
        if (authority == null || authority != c4DefenseAuthority) {
            return c4DefenseDenied("DEFENSE_AUTHORITY_REQUIRED", "缺少已唯一绑定的 Root Runtime authority，拒绝回执。");
        }
        DefenseOutcome outcome = c4Engine.onDefenseSuccess(receipt, authority);
        if (outcome != null && outcome.main() != null && outcome.main().credited()) {
            plugin.getLogger().info("[P3-Era1-Native] C4 defense receipt accepted: event="
                    + (receipt == null ? "-" : receipt.eventId()) + " optionalCoreBlocked="
                    + outcome.optionalCoreBlocked() + " reason=" + outcome.optionalBlockedReason());
        }
        return outcome;
    }

    /**
     * C4 candidate vanilla furnace seam. Only {@link Era1VanillaFurnaceBridge} may call this after a complete
     * 8-batch Smelt+Extract chain has been witnessed on the main thread. It is package-private, never reachable
     * from player commands, and fails closed unless the independent new-version candidate gate is open.
     */
    C4Result handleNativeC4VanillaFurnaceOrder(Era1C4VanillaFurnacePolicy.VerifiedOrder order) {
        if (!Bukkit.isPrimaryThread()) {
            return C4Result.denied("NOT_MAIN_THREAD", "原版炉证据只能在主线程提交。");
        }
        ensureC4Engine();
        Era1C4Engine engine = c4Engine;
        if (!era1BalanceCandidateEnabled || engine == null) {
            return C4Result.denied("CANDIDATE_GATE_CLOSED", "第一时代平衡候选版本门未开启或 C4 引擎不可用，拒绝原版炉证据。");
        }
        C4Result outcome = engine.onVanillaFurnaceOrderVerified(order, true);
        if (outcome != null && outcome.credited()) {
            plugin.getLogger().info("[P3-Era1-Native] C4 vanilla furnace route accepted: site="
                    + (order == null ? "-" : order.siteId()) + " events=" + (order == null ? "-" : order.eventId()));
        }
        return outcome;
    }

    private static DefenseOutcome c4DefenseDenied(String code, String message) {
        return new DefenseOutcome(
                ActionResult.denied(code, message),
                ActionResult.denied("NOT_EVALUATED", "主站防未成功，可选核心条件不计。"),
                false, "MAIN_DEFENSE_NOT_SUCCESSFUL");
    }

    /**
     * Async-safe Slimefun bridge handoff. ONLY a real Slimefun success event adapter (Root javap-verified
     * against the deployed Slimefun API) may call this off-thread with an immutable snapshot built from
     * the actual finished machine block and its actual output. No player command, no scheduler task and
     * no service code ever fabricates a snapshot. Only immutable data is queued in the service's bounded
     * queue; all ledger/world/ownership work happens on the main thread in {@link #processPendingC4TeamOrders()}.
     *
     * @return false when C4 is not active, snapshot is invalid, or the bounded queue is full
     */
    boolean acceptC4AsyncMachineSnapshot(C4MachineSource source, AsyncMachineSnapshot snapshot) {
        if (!c4NativeEnabled || !c4TeamAccepting || c4Engine == null || source == null || source != c4MachineSource) return false;
        if (snapshot == null || snapshot.worldName() == null || snapshot.worldName().length() > 64
                || snapshot.machineSlimefunId() == null || snapshot.machineSlimefunId().length() > 64
                || snapshot.outputItemId() == null || snapshot.outputItemId().length() > 128
                || snapshot.outputAmount() < 1 || snapshot.outputAmount() > 4096
                || snapshot.observedEpochMs() <= 0) return false;
        if(productionMode&&!c4ProductionTeam.accepts(snapshot.observedEpochMs()))return false;
        return c4MachineQueue.offer(snapshot); // no Bukkit, ledger, world or mutable object access here
    }

    /** Fixed main-thread consumer. At most 128 immutable observations are consumed per tick. */
    private void processPendingC4TeamOrders() {
        if (!Bukkit.isPrimaryThread()) return;
        if(c4TeamClosedForever)return;
        if(ledger.isChapterCompleted(4)){c4TeamAccepting=false;c4TeamClosedForever=true;c4MachineQueue.clear();return;}
        c4TeamAccepting=ledger.isGoalOpen(4,Era1C4Engine.GOAL_TEAM_FURNACE_ORDER);
        if(!c4TeamAccepting){c4MachineQueue.clear();return;}
        if(c4MachineQueue.isEmpty())return;
        Era1C4Engine engine = c4Engine;
        AsyncMachineSnapshot snapshot;
        for (int i = 0; i < Era1C4Engine.MAX_PENDING_MACHINE_SNAPSHOTS
                && (snapshot = c4MachineQueue.poll()) != null; i++) {
            if (engine == null || !c4NativeEnabled || c4MachineSource == null) continue;
            try {
                if(productionMode&&!c4ProductionTeam.accepts(snapshot.observedEpochMs()))continue;
                long age = System.currentTimeMillis() - snapshot.observedEpochMs();
                if (age < 0 || age > 5000L || !c4MachineSource.verifySuccessOnMainThread(snapshot)) continue;
                Map<String, TeamFacilityRegistration> registrations = buildC4TeamRegistrations(engine);
                C4Result res = engine.onTeamProductionSnapshot(snapshot, registrations.get(snapshot.facilityCoordKey()));
                if (res.credited()) notifyC4TeamResultOnline(engine, registrations, res);
                else if(ledger.isGoalOpen(4,Era1C4Engine.GOAL_TEAM_FURNACE_ORDER))plugin.getLogger().warning("[P3-Era1-Native] C4 machine blocked: " + res.code());
            } catch (RuntimeException | LinkageError ex) {
                // Discard this observation, not a blind retry/credit; missing APIs fail closed.
                plugin.getLogger().log(Level.WARNING, "[P3-Era1-Native] C4 machine verification unavailable", ex);
            }
        }
    }

    private void notifyC4TeamResultOnline(Era1C4Engine engine, Map<String, TeamFacilityRegistration> registrations, C4Result res) {
        Set<UUID> notified = new HashSet<>();
        for (TeamFacilityRegistration reg : registrations.values()) {
            if (!notified.add(reg.teamRepresentative())) continue;
            Player p = Bukkit.getPlayer(reg.teamRepresentative());
            if (p != null && p.isOnline()) notifyC4Progress(p, res);
        }
    }

    /**
     * Builds the single explicit QA-pinned team registration. Every source field comes from operator
     * config (never from the async event / nearby players / player commands) and actual same-claim
     * ownership is re-read on the main thread before the engine may credit a real snapshot.
     */
    boolean hasProductionTeamGoal() {
        return productionMode&&(ledger.isGoalOpen(4,Era1C4Engine.GOAL_TEAM_FURNACE_ORDER)
                || ledger.isGoalOpen(5,io.wasteland.progression.era2.Era2C5Models.GOAL_TEAM_FURNACE_BATCH)
                || ledger.isGoalOpen(5,io.wasteland.progression.era2.Era2C5Models.GOAL_TEAM_GRINDER_BATCH)
                || ledger.isGoalOpen(6,io.wasteland.progression.era2.Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER));
    }
    boolean registerProductionTeam(Player p) {
        if(!productionMode||p==null)return false;
        if(ledger.isChapterOpen(5)&&c5Support!=null)return c5Support.registerProductionTeam(p);
        if(ledger.isChapterOpen(6)&&c6Support!=null)return c6Support.registerProductionTeam(p);
        if(!c4PlayerAllowed(p)||!ledger.isGoalOpen(4,Era1C4Engine.GOAL_TEAM_FURNACE_ORDER))return false;
        if(era1VanillaFurnaceBridge!=null&&era1VanillaFurnaceBridge.registerProductionPlayer(p))return true;
        if(c4TeamFacility==null)return false;
        if(!c4ProductionTeam.register(plugin,p,List.of(c4TeamFacility)))return false;
        c4MachineQueue.clear();return true;
    }
    private Map<String, TeamFacilityRegistration> buildC4TeamRegistrations(Era1C4Engine engine) {
        UUID c4TeamRepresentative=productionMode?c4ProductionTeam.representative():this.c4TeamRepresentative;
        Set<UUID> c4TeamMembers=productionMode?c4ProductionTeam.members():this.c4TeamMembers;
        if (c4TeamFacility == null || c4TeamRepresentative == null || c4TeamMembers == null) return Map.of();
        Player representative = Bukkit.getPlayer(c4TeamRepresentative);
        if (!c4PlayerAllowed(representative)) return Map.of();
        if (!c4TeamFacility.world().equals(engine.primaryC4World())) return Map.of();
        GoalMetadata orderGoal = engine.c4GoalsById().get(Era1C4Engine.GOAL_TEAM_FURNACE_ORDER);
        if (orderGoal == null || orderGoal.slimefunMachineId() == null
                || !orderGoal.slimefunMachineId().equals(c4TeamFacility.machineId())) {
            return Map.of();
        }
        if (!c4TeamMembers.contains(c4TeamRepresentative)) return Map.of();
        for (UUID member : c4TeamMembers) {
            if (!actorPolicy.allowsSharedContributionIdentity(member)) return Map.of();
        }
        World world = Bukkit.getWorld(c4TeamFacility.world());
        if (world == null) return Map.of();
        if (!world.isChunkLoaded(c4TeamFacility.x() >> 4, c4TeamFacility.z() >> 4)) return Map.of();
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();
        if (c4TeamFacility.y() < minY || c4TeamFacility.y() >= maxY) return Map.of();
        Block machineBlock = world.getBlockAt(c4TeamFacility.x(), c4TeamFacility.y(), c4TeamFacility.z());
        if (machineBlock.getType().isAir()) return Map.of();
        if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return Map.of();
        // Same existing storage APIs as RegionManager; no RegionManager instance/wiring is introduced.
        if (com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.isBlockPendingRemove(machineBlock)) return Map.of();
        var sf = com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getSlimefunItem(machineBlock.getLocation());
        if (sf == null) sf = me.mrCookieSlime.Slimefun.api.BlockStorage.check(machineBlock);
        if (sf == null) {
            String id = me.mrCookieSlime.Slimefun.api.BlockStorage.checkID(machineBlock);
            if (id != null) sf = io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getById(id);
        }
        if (sf == null || sf.isDisabled() || !c4TeamFacility.machineId().equals(sf.getId())) return Map.of();
        if (!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin")) return Map.of();
        LandClaimAPI claimApi = LandClaimAPI.getInstance();
        if (claimApi == null) return Map.of();
        ClaimProfile claim = claimApi.getClaimAt(c4TeamFacility.world(), c4TeamFacility.x() >> 4, c4TeamFacility.z() >> 4);
        if(productionMode){if(!ProductionFacilityTeam.isValidFacility(plugin,c4TeamFacility,c4TeamRepresentative))return Map.of();}
        else if (claim == null || !claimApi.isOwner(claim, c4TeamRepresentative)) return Map.of();
        if (!productionMode && !Era1C4WiringPolicy.sameOwnedClaimForAll(
                territory, c4TeamFacility, c4TeamRepresentative, c4TeamMembers)) {
            return Map.of();
        }
        TeamFacilityRegistration registration = new TeamFacilityRegistration(
                c4TeamFacility.world(), c4TeamFacility.x(), c4TeamFacility.y(), c4TeamFacility.z(),
                c4TeamFacility.machineId(), c4TeamFacility.teamId(), c4TeamRepresentative, c4TeamMembers);
        return Map.of(registration.facilityKey(), registration);
    }

    private static final Set<String> KNOWN_VANILLA_BLOCKS = Set.of(
            "TORCH", "OAK_FENCE", "OAK_PLANKS", "CRAFTING_TABLE", "FURNACE",
            "CHEST", "WHITE_BED", "BARREL", "COMPOSTER", "CAMPFIRE",
            "COPPER_BLOCK", "REDSTONE_LAMP", "LIGHTNING_ROD", "LEVER",
            "GLASS", "WHITE_WOOL", "LANTERN", "HOPPER",
            "WHEAT", "POTATOES", "CARROTS"
    );

    public static String vanillaTranslationKey(String materialName) {
        if (materialName == null || materialName.isBlank()) return "item.minecraft.air";
        String upper = materialName.trim().toUpperCase(Locale.ROOT);
        String lower = upper.toLowerCase(Locale.ROOT);
        if (Bukkit.getServer() != null) {
            try {
                return Material.valueOf(upper).translationKey();
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // offline fallback below
            }
        }
        return (KNOWN_VANILLA_BLOCKS.contains(upper) ? "block.minecraft." : "item.minecraft.") + lower;
    }

    // Routing only; the original native engine still validates identity, proximity, player and receipts.
    boolean matchesOpenRegionNpc(Player player,String id,Location location) {
        if (player==null || location==null || location.getWorld()==null
            || !player.getWorld().equals(location.getWorld()) || ledger.fault().isPresent()
            || ledger.isPaused() || !"NONE".equals(ledger.eraTransitionState().name())) return false;
        for (int ch : ledger.trackedChapters()) {
            if (!ledger.isChapterOpen(ch)) continue;
            var rules=ledger.frozenRules(ch).orElse(null);
            if (rules==null || !rules.hasContentBinding()) continue;
            for (var goal:rules.goals()) {
                if (!ledger.isGoalOpen(ch,goal.goalId()) || ledger.goalCount(ch,goal.goalId())>=goal.target()) continue;
                if (TaskPlaces.matchesNpc(plugin,rules,goal.goalId(),id,location)) return true;
            }
        }
        return false;
    }

    boolean regionNpcActorAllowed(Player player) {
        if (isEligibleQaPlayer(player)) return true;
        if (player!=null) player.sendMessage(Component.text(actorDeniedMessage(),NamedTextColor.YELLOW));
        return false;
    }

    // ------------------------------------------------------------------ Real Paper event listeners

    void handleNativeNpcInteract(Player player, boolean registeredInNpcManager, String npcName, String npcId, Location npcLoc) {
        handleNativeNpcInteract(player,registeredInNpcManager,npcName,npcId,null,npcLoc);
    }
    void handleNativeNpcInteract(Player player, boolean registeredInNpcManager, String npcName, String npcId, UUID actualNpcUuid, Location npcLoc) {
        if (!isEligibleQaPlayer(player)) return;
        Location pLoc = player.getLocation();
        if (pLoc.getWorld() == null || !pLoc.getWorld().equals(npcLoc.getWorld())) return;

        if(publicRouteDirectory!=null)publicRouteDirectory.observe(player,registeredInNpcManager,actualNpcUuid,npcLoc);
        if(laterSupport!=null&&laterSupport.isLaterChapterViewActive()){laterSupport.handleNativeNpcInteract(player,registeredInNpcManager,npcName,npcId,actualNpcUuid,npcLoc);return;}
        if (ledger.isChapterOpen(1)) {
            ActionResult res = engine.onNpcInteract(
                    player.getUniqueId(), registeredInNpcManager, npcName, npcId,
                    npcLoc.getWorld().getName(),
                    npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                    pLoc.getX(), pLoc.getY(), pLoc.getZ());
            if (res.credited()) {
                ensureC2Engine();
                notifyProgress(player, 1, res);
            } else if ("STAGE_NOT_OPEN".equals(res.code()) || "PLAYER_TOO_FAR".equals(res.code())) {
                player.sendMessage(Component.text("【幸存者联络员】" + res.message(), NamedTextColor.YELLOW));
            }
            return;
        }
        ensureC2Engine();
        if (ledger.isChapterOpen(2) && c2Engine != null) {
            ActionResult res = c2Engine.onNpcInteract(
                    player.getUniqueId(), registeredInNpcManager, npcName, npcId,
                    npcLoc.getWorld().getName(),
                    npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                    pLoc.getX(), pLoc.getY(), pLoc.getZ());
            if (res.credited()) {
                ensureC3Engine();
                notifyProgress(player, 2, res);
            } else if ("STAGE_NOT_OPEN".equals(res.code()) || "PLAYER_TOO_FAR".equals(res.code())) {
                player.sendMessage(Component.text("【幸存者联络员】" + res.message(), NamedTextColor.YELLOW));
            }
            return;
        }
        ensureC3Engine();
        if (ledger.isChapterOpen(3) && c3Engine != null) {
            ActionResult res = c3Engine.onNpcInteract(
                    player.getUniqueId(), registeredInNpcManager, npcName, npcId,
                    npcLoc.getWorld().getName(),
                    npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                    pLoc.getX(), pLoc.getY(), pLoc.getZ());
            if (res.credited()) {
                notifyProgress(player, 3, res);
            } else if ("STAGE_NOT_OPEN".equals(res.code()) || "PLAYER_TOO_FAR".equals(res.code())) {
                player.sendMessage(Component.text("【战地医官】" + res.message(), NamedTextColor.YELLOW));
            } else if ("UNLINKED_NPC".equals(res.code())) {
                // Do not leak which NPC is bound; the liaison NPC simply stays silent once C3 is active.
                player.sendMessage(Component.text("【战地医官】请与登记在册的战地医官交谈。", NamedTextColor.YELLOW));
            }
            return;
        }
        ensureC4Engine();
        if (ledger.isChapterOpen(4) && c4Engine != null) {
            if (!c4PlayerAllowed(player)) {
                player.sendMessage(Component.text("缺少 C4 QA 权限。", NamedTextColor.RED));
                return;
            }
            SiteRef terminal = c4Engine.frozenC4().relevantSites().get(Era1C4Engine.NPC_TERMINAL_SITE_ID);
            if (!withinC4Site(npcLoc, terminal, 0.001)) {
                player.sendMessage(Component.text("终端 NPC 坐标必须与冻结站点精确一致。", NamedTextColor.RED));
                return;
            }
            C4Result res = c4Engine.onNpcInteract(
                    player.getUniqueId(), registeredInNpcManager, npcName, npcId,
                    npcLoc.getWorld().getName(),
                    npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                    pLoc.getX(), pLoc.getY(), pLoc.getZ());
            if (res.credited()) {
                notifyC4Progress(player, res);
            } else if ("STAGE_NOT_OPEN".equals(res.code()) || "PLAYER_TOO_FAR".equals(res.code())) {
                player.sendMessage(Component.text("【信号站终端】" + res.message(), NamedTextColor.YELLOW));
            } else if ("UNLINKED_NPC".equals(res.code()) || "UNREGISTERED_NPC".equals(res.code())) {
                player.sendMessage(Component.text("【信号站终端】请与登记在册的信号站终端交谈。", NamedTextColor.YELLOW));
            } else {
                player.sendMessage(Component.text("【信号站终端】" + res.message(), NamedTextColor.YELLOW));
            }
            return;
        }
        if(ledger.isChapterOpen(8)||ledger.isChapterCompleted(8)){
            if(c8Support==null){
                if(ledger.isChapterOpen(8))player.sendMessage(Component.text("第 8 章原生接线尚未就绪。",NamedTextColor.RED));
                return;
            }
            c8Support.handleNativeNpcInteract(player,registeredInNpcManager,npcName,npcId,actualNpcUuid,npcLoc);
            return;
        }
        if(ledger.isChapterOpen(7)&&c7Support!=null){c7Support.handleNativeNpcInteract(player,registeredInNpcManager,npcName,npcId,actualNpcUuid,npcLoc);return;}
        if(ledger.isChapterOpen(6)&&c6Support!=null){c6Support.handleNativeNpcInteract(player,registeredInNpcManager,npcName,npcId,npcLoc);return;}
        SeasonC5RuntimeSupport c5 = c5Support;
        if (ledger.isChapterOpen(5)) {
            if (c5 != null) {
                c5.handleNativeNpcInteract(player, registeredInNpcManager, npcName, npcId, npcLoc);
            } else {
                player.sendMessage(Component.text("第 5 章原生接线尚未就绪。", NamedTextColor.RED));
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if(c6Support!=null)c6Support.handleBlockPlace(event);
        if (!ledger.isChapterOpen(1)) return;
        Player player = event.getPlayer();
        if (!isEligibleQaPlayer(player)) return;
        Block b = event.getBlockPlaced();
        ActionResult res = engine.onBlockPlace(
                player.getUniqueId(), b.getType().name(),
                b.getWorld().getName(), b.getX(), b.getY(), b.getZ());
        if (res.credited()) {
            ensureC2Engine();
            notifyProgress(player, 1, res);
        }
    }

    /** Real uncancelled player mature crop harvest for C2 Stage 2 (no piston/explosion/auto breaks). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if(c6Support!=null)c6Support.handleBlockBreak(event);
        if (!ledger.isChapterOpen(2)) return;
        ensureC2Engine();
        if (c2Engine == null) return;
        Player player = event.getPlayer();
        if (!isEligibleQaPlayer(player)) return;
        Block b = event.getBlock();
        if (!(b.getBlockData() instanceof Ageable age)) return;
        ActionResult res = c2Engine.onMatureCropBreak(
                player.getUniqueId(), true, b.getType().name(),
                age.getAge(), age.getMaximumAge(),
                b.getWorld().getName(), b.getX(), b.getY(), b.getZ(),
                null, System.currentTimeMillis());
        if (res.credited()) {
            notifyProgress(player, 2, res);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onZombieDamaged(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Zombie z)) return;
        boolean c1Open = ledger.isGoalOpen(1, "c1_patrol_clear");
        boolean c2Open = ledger.isGoalOpen(2, "c2_granary_clear");
        boolean c3Open = ledger.isGoalOpen(3, Era1C3Engine.HYBRID_GOAL_ID) || ledger.isGoalOpen(3, "c3_opt_variant_sample");
        boolean c6Open=c6Support!=null&&c6Support.wantsCombatTracking(z.getWorld().getName());
        boolean c7Open=c7Support!=null&&c7Support.wantsCombatTracking(z.getWorld().getName());
        boolean laterOpen=laterSupport!=null&&laterSupport.wantsLaterHybridCombat(z.getWorld().getName());
        if (!c1Open && !c2Open && !c3Open && !c6Open && !c7Open && !laterOpen) return;
        String expectedWorld = c7Open ? c7Support.primaryWorld() : c6Open ? c6Support.primaryWorld() : c1Open ? engine.primaryC1World()
                : (c2Open && c2Engine != null ? c2Engine.primaryC2World()
                : (c3Engine != null ? c3Engine.primaryC3World() : engine.primaryC1World()));
        if (expectedWorld != null && !expectedWorld.equals(z.getWorld().getName())) return;
        if (xa == null || !xa.getUtils().isManagedZombie(z)) return;
        if (DefenseEvent.owned(z)) return;
        if (z.getPersistentDataContainer().has(xApocalypseUtils.TURNED_ZOMBIE_KEY, PersistentDataType.BYTE)) return;

        Entity damager = event.getDamager();
        if (damager instanceof Projectile proj && proj.getShooter() instanceof Entity shooter) {
            damager = shooter;
        }
        if (!(damager instanceof Player p) || !isEligibleQaPlayer(p)) return;
        double dmg = Math.max(0.0, event.getFinalDamage());
        if (dmg <= 0.0) return;

        long now = System.currentTimeMillis();
        pruneExpiredCombatTrackers(now);
        CombatTracker tr = combatDamage.get(z.getUniqueId());
        if (tr == null) {
            if (combatDamage.size() >= MAX_TRACKED_COMBAT_ENTITIES) {
                Iterator<UUID> it = combatDamage.keySet().iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            tr = new CombatTracker();
            combatDamage.put(z.getUniqueId(), tr);
        }
        tr.playerDamage.merge(p.getUniqueId(), dmg, Double::sum);
        tr.lastDamageEpochMs = now;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        if (combatDamage.isEmpty()) return;
        for (Entity e : event.getEntities()) {
            if (e instanceof Zombie) {
                combatDamage.remove(e.getUniqueId());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onZombieDeath(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof Zombie z)) return;
        CombatTracker tracker = combatDamage.remove(z.getUniqueId());
        if (tracker == null || tracker.playerDamage.isEmpty()) return;
        boolean c1KillOpen = ledger.isGoalOpen(1, "c1_patrol_clear");
        boolean c2KillOpen = ledger.isGoalOpen(2, "c2_granary_clear");
        boolean c3HybridOpen = ledger.isGoalOpen(3, Era1C3Engine.HYBRID_GOAL_ID);
        boolean c3VariantOpen = ledger.isGoalOpen(3, "c3_opt_variant_sample");
        boolean c6Kill=c6Support!=null&&c6Support.wantsCombatTracking(z.getWorld().getName());
        boolean c7Kill=c7Support!=null&&c7Support.wantsCombatTracking(z.getWorld().getName());
        boolean laterKill=laterSupport!=null&&laterSupport.wantsLaterHybridCombat(z.getWorld().getName());
        if (!c1KillOpen && !c2KillOpen && !c3HybridOpen && !c3VariantOpen && !c6Kill && !c7Kill && !laterKill) return;

        Player killer = z.getKiller();
        if (killer == null || !isEligibleQaPlayer(killer)) return;

        double killerDmg = tracker.playerDamage.getOrDefault(killer.getUniqueId(), 0.0);
        double totalEligibleDmg = tracker.playerDamage.values().stream().mapToDouble(Double::doubleValue).sum();

        boolean managed = xa != null && xa.getUtils().isManagedZombie(z);
        boolean defenseOwned = DefenseEvent.owned(z);
        boolean turnedOwned = z.getPersistentDataContainer().has(xApocalypseUtils.TURNED_ZOMBIE_KEY, PersistentDataType.BYTE);
        EntityDamageEvent last = z.getLastDamageCause();
        String lastCause = last != null ? last.getCause().name() : "NONE";
        AttributeInstance hpAttr = z.getAttribute(Attribute.MAX_HEALTH);
        double maxHp = hpAttr != null ? hpAttr.getValue() : 20.0;
        long now = System.currentTimeMillis();

        if(laterKill){
            String variant=null;try{variant=xa==null?null:String.valueOf(xa.getUtils().getZombieType(z));}catch(RuntimeException ignored){}
            laterSupport.handleNativeZombieDeath(killer,z.getUniqueId(),z.getWorld().getName(),z.getLocation(),variant,managed,defenseOwned,turnedOwned,lastCause,killerDmg,totalEligibleDmg,maxHp,tracker.lastDamageEpochMs,now);return;
        }
        if(c7Kill){
            String variant=null;try{variant=xa==null?null:String.valueOf(xa.getUtils().getZombieType(z));}catch(RuntimeException ignored){}
            c7Support.handleNativeZombieDeath(killer,z.getUniqueId(),z.getWorld().getName(),z.getLocation(),variant,managed,defenseOwned,turnedOwned,lastCause,killerDmg,totalEligibleDmg,maxHp,tracker.lastDamageEpochMs,now);return;
        }
        if(c6Kill){c6Support.handleNativeZombieDeath(killer,z.getUniqueId(),z.getWorld().getName(),managed,defenseOwned,turnedOwned,lastCause,killerDmg,totalEligibleDmg,maxHp,tracker.lastDamageEpochMs,now);return;}
        if (c1KillOpen) {
            ActionResult res = engine.onCombatKill(
                    killer.getUniqueId(), z.getUniqueId(), z.getWorld().getName(),
                    managed, defenseOwned, turnedOwned, lastCause,
                    killerDmg, totalEligibleDmg, maxHp, tracker.lastDamageEpochMs, now);
            if (res.credited()) {
                ensureC2Engine();
                notifyProgress(killer, 1, res);
            }
            return;
        }
        ensureC2Engine();
        if (c2KillOpen && c2Engine != null) {
            ActionResult res = c2Engine.onCombatKill(
                    killer.getUniqueId(), z.getUniqueId(), z.getWorld().getName(),
                    managed, defenseOwned, turnedOwned, lastCause,
                    killerDmg, totalEligibleDmg, maxHp, tracker.lastDamageEpochMs, now);
            if (res.credited()) {
                notifyProgress(killer, 2, res);
            }
            return;
        }
        ensureC3Engine();
        if (c3Engine == null) return;
        if (c3HybridOpen) {
            ActionResult res = c3Engine.onHybridKill(
                    killer.getUniqueId(), z.getUniqueId(), z.getWorld().getName(),
                    managed, defenseOwned, turnedOwned, lastCause,
                    killerDmg, totalEligibleDmg, maxHp, tracker.lastDamageEpochMs, now);
            if (res.credited()) notifyProgress(killer, 3, res);
            return;
        }
        if (c3VariantOpen) {
            String variant = null;
            try {
                variant = String.valueOf(xa != null ? xa.getUtils().getZombieType(z) : null);
            } catch (RuntimeException ignored) {
                variant = null;
            }
            ActionResult res = c3Engine.onOptionalVariantKill(
                    killer.getUniqueId(), z.getUniqueId(), z.getWorld().getName(), variant,
                    managed, defenseOwned, turnedOwned, lastCause,
                    killerDmg, totalEligibleDmg, maxHp, tracker.lastDamageEpochMs, now);
            if (res.credited()) notifyProgress(killer, 3, res);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if(laterSupport!=null)laterSupport.handlePlayerTeleport(event);
        if(c8Support!=null)c8Support.handlePlayerTeleport(event);
        if(c7Support!=null)c7Support.handlePlayerTeleport(event);
        if(c6Support!=null)c6Support.handlePlayerTeleport(event);
        if (event.getPlayer() != null
                && actorPolicy.allowsPlayerAction(event.getPlayer().getUniqueId(), event.getPlayer().isOp())) {
            long now = System.currentTimeMillis();
            engine.recordTeleport(event.getPlayer().getUniqueId(), now);
            if (c2Engine != null) c2Engine.recordTeleport(event.getPlayer().getUniqueId(), now);
            ensureC3Engine();
            if (c3Engine != null) c3Engine.recordTeleport(event.getPlayer().getUniqueId(), now);
            c4Teleports.put(event.getPlayer().getUniqueId(), now);
            ensureC4Engine();
            if (c4Engine != null) {
                c4Engine.recordTeleport(event.getPlayer().getUniqueId(), now);
                // Conservative: every teleport landing in a node radius is a shortcut until a real
                // move leaves that radius. Thus coordinate-coupon teleports cannot simply wait 5s to score.
                Set<String> arrivals = new HashSet<>();
                Location to = event.getTo();
                if (to != null && to.getWorld() != null) {
                    for (String id : List.of(Era1C4Engine.LANDMARK_DOCK_BARREL,
                            Era1C4Engine.LANDMARK_EAST_CAMP_A, Era1C4Engine.LANDMARK_EAST_CAMP_B)) {
                        SiteRef site = c4Engine.frozenC4().relevantSites().get(id);
                        if (withinC4Site(to, site, Era1C4Engine.LANDMARK_VISIT_RADIUS)) arrivals.add(id);
                    }
                }
                c4TeleportArrivals.put(event.getPlayer().getUniqueId(), arrivals);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onC4Walk(org.bukkit.event.player.PlayerMoveEvent event) {
        if(laterSupport!=null)laterSupport.handlePlayerMove(event);
        if(c7Support!=null)c7Support.handlePlayerMove(event);
        if(c6Support!=null)c6Support.handlePlayerMove(event);
        if (event instanceof PlayerTeleportEvent || c4Engine == null || event.getTo() == null) return;
        Set<String> arrivals = c4TeleportArrivals.get(event.getPlayer().getUniqueId());
        if (arrivals == null) return;
        arrivals.removeIf(id -> !withinC4Site(event.getTo(), c4Engine.frozenC4().relevantSites().get(id),
                Era1C4Engine.LANDMARK_VISIT_RADIUS));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onC4Join(org.bukkit.event.player.PlayerJoinEvent event) {
        if(laterSupport!=null)laterSupport.handlePlayerJoin(event);
        if(c8Support!=null)c8Support.handlePlayerJoin(event);
        if(c7Support!=null)c7Support.handlePlayerJoin(event);
        if(c6Support!=null)c6Support.handlePlayerJoin(event);
        UUID id = event.getPlayer().getUniqueId();
        if (!actorPolicy.allowsPlayerAction(id, event.getPlayer().isOp())) return;
        c4Teleports.put(id, System.currentTimeMillis());
        ensureC4Engine();
        if (c4Engine != null) {
            c4Engine.recordTeleport(id, c4Teleports.get(id));
            // Cold reconnect inside a landmark cannot erase the arrival guard.
            Set<String> arrivals = new HashSet<>();
            for (String node : List.of(Era1C4Engine.LANDMARK_DOCK_BARREL,
                    Era1C4Engine.LANDMARK_EAST_CAMP_A, Era1C4Engine.LANDMARK_EAST_CAMP_B)) {
                if (withinC4Site(event.getPlayer().getLocation(), c4Engine.frozenC4().relevantSites().get(node), 6.0)) arrivals.add(node);
            }
            c4TeleportArrivals.put(id, arrivals);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onC8PlayerQuit(org.bukkit.event.player.PlayerQuitEvent event) {
        if(laterSupport!=null)laterSupport.handlePlayerQuit(event);
        if(c8Support!=null)c8Support.handlePlayerQuit(event);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onC8PlayerChangedWorld(org.bukkit.event.player.PlayerChangedWorldEvent event) {
        if(laterSupport!=null)laterSupport.handlePlayerChangedWorld(event);
        if(c8Support!=null)c8Support.handlePlayerChangedWorld(event);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onC8VehicleExit(org.bukkit.event.vehicle.VehicleExitEvent event) {
        if(laterSupport!=null&&event!=null&&event.getExited() instanceof Player p)laterSupport.handlePlayerLeaveVessel(p);
        if(c8Support!=null&&event!=null&&event.getExited() instanceof Player p)c8Support.handlePlayerLeaveVessel(p);
    }

    private static boolean withinC4Site(Location location, SiteRef site, double radius) {
        if (location == null || location.getWorld() == null || site == null
                || !location.getWorld().getName().equals(site.worldName())) return false;
        double dx = location.getX() - site.x(), dy = location.getY() - site.y(), dz = location.getZ() - site.z();
        return dx * dx + dy * dy + dz * dz <= radius * radius;
    }

    private boolean c4PlayerAllowed(Player player) {
        return isEligibleQaPlayer(player) && player.hasPermission("wasteland.era1.c4");
    }

    private String relayAnchorConfigKey() {
        return productionMode ? CONFIG_PRODUCTION_C4_RELAY_ANCHOR : CONFIG_QA_C4_RELAY_ANCHOR;
    }

    // ------------------------------------------------------------------ C3 real medicine use (before/after differential)
    //
    // xApocalypse handles PlayerInteractEvent at NORMAL and PlayerItemConsumeEvent at HIGHEST; once it
    // recognises the medicine PDC it always cancels the event. Therefore:
    // - LOWEST (ignoreCancelled=false) binds the immutable BEFORE snapshot of THIS event (event item == main
    //   hand with PDC id, held hotbar slot, isInfected, remainingSeconds) and durably reserves the medical tx;
    // - MONITOR (ignoreCancelled=false) of the SAME event re-reads the SAME hotbar slot and resolves from the
    //   real differential. The cancel flag is never an input.
    // - Confirmed unused (nothing consumed AND infection state unchanged): released without credit - a plain
    //   right-click on an edible item never hangs. A later PlayerItemConsumeEvent is an independent use with
    //   its own reservation.
    // - Any unobservable read (InfectionManager failure, changed hotbar slot / swapped hand item) or an
    //   inconsistent differential keeps the durable tx PENDING for console reconciliation; never a blind
    //   credit and never a blind release.

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onMedicineUseBefore(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action a = event.getAction();
        if (a != Action.RIGHT_CLICK_AIR && a != Action.RIGHT_CLICK_BLOCK) return;
        captureMedicineUseBefore(event.getPlayer(), event.getItem(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onMedicineUseAfter(PlayerInteractEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        Action a = event.getAction();
        if (a != Action.RIGHT_CLICK_AIR && a != Action.RIGHT_CLICK_BLOCK) return;
        resolveMedicineUseAfter(event.getPlayer(), event);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onMedicineConsumeBefore(PlayerItemConsumeEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return; // off-hand consumption never counts
        captureMedicineUseBefore(event.getPlayer(), event.getItem(), event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onMedicineConsumeAfter(PlayerItemConsumeEvent event) {
        if (event.getHand() != EquipmentSlot.HAND) return;
        resolveMedicineUseAfter(event.getPlayer(), event);
    }

    /** Returns the xApocalypse medicine id carried by the given stack, or null when it is not a medicine. */
    private static String medicineIdOf(ItemStack stack) {
        if (stack == null || stack.getType() == Material.AIR || !stack.hasItemMeta()) return null;
        String id;
        try {
            id = stack.getItemMeta().getPersistentDataContainer().get(XAPOCALYPSE_MEDICINE_KEY, PersistentDataType.STRING);
        } catch (RuntimeException ex) {
            return null;
        }
        return (id == null || id.isBlank()) ? null : id.trim();
    }

    /**
     * Reads the SAME hotbar slot that held the before snapshot. Returns null when the slot now holds an item
     * that is neither the medicine (same PDC id) nor a known empty/remainder container (AIR / GLASS_BOTTLE):
     * a swapped-in unrelated item is NOT treated as consumption (the differential becomes "unobservable").
     */
    private static Integer medicineCountInSlot(Player p, int heldSlot, String medicineId) {
        ItemStack slot = p.getInventory().getItem(heldSlot);
        if (slot == null || slot.getType() == Material.AIR) return 0;
        String id = medicineIdOf(slot);
        if (id != null) return medicineId.equals(id) ? Math.max(0, slot.getAmount()) : null;
        if (slot.getType() == Material.GLASS_BOTTLE && "z_antidote".equals(medicineId)) return 0; // honey-bottle remainder
        return null;
    }

    /**
     * Builds an immutable snapshot from the SAME hotbar slot. A failed InfectionManager read is recorded as
     * {@code infectionObservable=false} (never as healthy / 0 seconds). A null return means the hand state itself
     * is unobservable (swapped item).
     */
    private MedicalUseSnapshot snapshotMedicineUse(Player p, int heldSlot, String medicineId) {
        Integer amount = medicineCountInSlot(p, heldSlot, medicineId);
        if (amount == null) return null;
        if (xa == null) return MedicalUseSnapshot.unobservable(medicineId, amount);
        try {
            var im = xa.getInfectionManager();
            if (im == null) return MedicalUseSnapshot.unobservable(medicineId, amount);
            boolean infected = im.isInfected(p.getUniqueId());
            long remaining = Math.max(0L, im.getRemainingSeconds(p.getUniqueId()));
            return new MedicalUseSnapshot(medicineId, amount, infected, remaining, true);
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "[P3-Era1-Native] InfectionManager read failed; snapshot marked unobservable", ex);
            return MedicalUseSnapshot.unobservable(medicineId, amount);
        }
    }

    private void captureMedicineUseBefore(Player p, ItemStack eventItem, Object eventIdentity) {
        PendingMedicalUse pending = pendingMedicalUses.get(p.getUniqueId()); if (pending != null) { if (pending.eventIdentity != eventIdentity) pending.nestedInterference = true; return; } // nested events never borrow the outer tx
        ensureC3Engine();
        if (c3Engine == null || !ledger.isChapterOpen(3) || !isEligibleQaPlayer(p)) return;
        if (!ledger.isGoalOpen(3, Era1C3Engine.HYBRID_GOAL_ID)) return;
        String medicineId = medicineIdOf(eventItem);
        if (medicineId == null) return;
        int heldSlot = p.getInventory().getHeldItemSlot();
        ItemStack inSlot = p.getInventory().getItem(heldSlot);
        if (inSlot == null || inSlot.getType() != eventItem.getType() || !medicineId.equals(medicineIdOf(inSlot))) {
            return; // the event item must be the real main-hand medicine (wrong slot / stale event item)
        }
        MedicalUseSnapshot before = snapshotMedicineUse(p, heldSlot, medicineId);
        if (before == null) return; // hand unobservable before: never reserve on a guess
        MedicalUseReservation res = c3Engine.beginMedicalUse(
                p.getUniqueId(), before, p.getWorld().getName(), System.currentTimeMillis());
        if (!res.reserved()) {
            if (res.denial() != null && !"NOT_INFECTED_NO_EFFECT".equals(res.denial().code())
                    && !"STAGE_NOT_OPEN".equals(res.denial().code())) {
                p.sendMessage(Component.text("【战地救援】" + res.denial().message(), NamedTextColor.YELLOW));
            }
            return;
        }
        if (pendingMedicalUses.size() >= MAX_TRACKED_MEDICAL_USES) {
            Iterator<UUID> it = pendingMedicalUses.keySet().iterator();
            if (it.hasNext()) {
                UUID stalePlayer = it.next();
                PendingMedicalUse staleUse = pendingMedicalUses.remove(stalePlayer);
                if (staleUse != null) {
                    // Cannot observe this use any more: keep the durable tx PENDING (never blind credit/release).
                    c3Engine.completeMedicalUse(staleUse.txId, null);
                    plugin.getLogger().severe("[P3-Era1-Native] evicted unobserved medicine tx " + staleUse.txId
                            + " KEPT PENDING for console reconciliation");
                }
            }
        }
        pendingMedicalUses.put(p.getUniqueId(), new PendingMedicalUse(p.getUniqueId(), res.txId(), before, heldSlot, eventIdentity));
    }

    /** MONITOR of the SAME event object that reserved the tx: resolve from the real differential only. */
    private void resolveMedicineUseAfter(Player p, Object eventIdentity) {
        PendingMedicalUse use = pendingMedicalUses.get(p.getUniqueId());
        if (use == null || c3Engine == null || use.eventIdentity != eventIdentity) return; pendingMedicalUses.remove(p.getUniqueId());
        MedicalUseSnapshot after;
        if (use.nestedInterference || p.getInventory().getHeldItemSlot() != use.heldSlot) {
            after = null; // hotbar switched between LOWEST and MONITOR: hand identity lost -> uncertain
        } else {
            after = snapshotMedicineUse(p, use.heldSlot, use.before.medicineId());
        }
        ActionResult res = c3Engine.completeMedicalUse(use.txId, after);
        if (res.credited()) {
            notifyProgress(p, 3, res);
        } else if ("NO_EFFECTIVE_USE".equals(res.code())) {
            if (after != null && after.handAmount() < use.before.handAmount()) {
                p.sendMessage(Component.text("【战地救援】" + res.message(), NamedTextColor.YELLOW));
            }
        } else if (Era1C3Engine.CODE_UNOBSERVABLE_PENDING.equals(res.code())
                || Era1C3Engine.CODE_DIFF_UNCERTAIN_PENDING.equals(res.code())) {
            plugin.getLogger().severe("[P3-Era1-Native] medicine tx " + use.txId + " for " + use.player
                    + " left PENDING (" + res.code() + ") for console reconciliation");
            p.sendMessage(Component.text("【战地救援】药品使用结果暂无法确认，事务 " + use.txId
                    + " 保持待核对（未记分），请联系管理员执行 wq season resolve-medical。", NamedTextColor.RED));
        } else {
            p.sendMessage(Component.text("【战地救援】" + res.message(), NamedTextColor.RED));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteractLandmark(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND) return;
        Player p = event.getPlayer();
        if (!isEligibleQaPlayer(p) || event.getClickedBlock() == null) return;
        Location loc = p.getLocation();
        if (loc.getWorld() == null) return;
        long now = System.currentTimeMillis();

        if (ledger.isGoalOpen(1, "c1_opt_east_camp_visit")) {
            ActionResult res = engine.onOptionalFieldVisit(
                    p.getUniqueId(), loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ(), now);
            if (res.credited()) notifyProgress(p, 1, res);
            return;
        }
        ensureC2Engine();
        if (c2Engine != null && ledger.isGoalOpen(2, "c2_visit_dock_marker")) {
            boolean barrelPresent = hasPhysicalDockBarrel(loc.getWorld());
            ActionResult res = c2Engine.onDockLandmarkVisit(
                    p.getUniqueId(), loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ(), barrelPresent, now);
            if (res.credited()) notifyProgress(p, 2, res);
            return;
        }
        ensureC3Engine();
        if (c3Engine != null && ledger.isGoalOpen(3, "c3_triage_recon")) {
            ActionResult res = c3Engine.onTriageReconVisit(
                    p.getUniqueId(), loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ(), now);
            if (res.credited()) notifyProgress(p, 3, res);
            return;
        }
        ensureC4Engine();
        if (c4Engine != null && ledger.isGoalOpen(4, Era1C4Engine.GOAL_RECON_NODES)) {
            String siteRef = c4SiteRefForConfiguredAnchor(event.getClickedBlock());
            if (siteRef != null) handleC4ReconAttempt(p, siteRef, loc.getWorld(), now);
        }
    }

    // ------------------------------------------------------------------ Player & Console Commands (Active-Chapter Routed)

    public void handleDonateCommand(CommandSender sender, String[] args) {
        if (!Bukkit.isPrimaryThread()) {
            sender.sendMessage(Component.text("物资提交必须在主线程执行。", NamedTextColor.RED));
            return;
        }
        if (sender instanceof ConsoleCommandSender || !(sender instanceof Player p)) {
            sender.sendMessage(Component.text(productionMode
                    ? "控制台禁止执行 /wq donate；仅限在线玩家本人提交。"
                    : "控制台禁止执行 /wq donate；仅限在线 QA 测试玩家本人提交。", NamedTextColor.RED));
            return;
        }
        if (!isEligibleQaPlayer(p)) {
            p.sendMessage(Component.text(actorDeniedMessage(), NamedTextColor.RED));
            return;
        }
        if (args == null || args.length < 2 || args.length > 3) {
            p.sendMessage(Component.text("用法：/wq donate <目标短编号> [数量]（先执行 /wq next 查看当前章节可提交目标）。", NamedTextColor.YELLOW));
            return;
        }
        Integer reqAmt = null;
        if (args.length == 3) {
            try {
                reqAmt = Integer.parseInt(args[2]);
            } catch (NumberFormatException ex) {
                p.sendMessage(Component.text("数量必须为正整数。", NamedTextColor.RED));
                return;
            }
        }
        if (ledger.isChapterOpen(1)) {
            ActionResult res = engine.onDonate(p.getUniqueId(), args[1], reqAmt, new BukkitDonationGateway(p));
            if (res.credited()) {
                ensureC2Engine();
                notifyProgress(p, 1, res);
            } else {
                p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            }
            return;
        }
        ensureC2Engine();
        if (ledger.isChapterOpen(2) && c2Engine != null) {
            ActionResult res = c2Engine.onDonate(p.getUniqueId(), args[1], reqAmt, new BukkitDonationGateway(p));
            if (res.credited()) notifyProgress(p, 2, res);
            else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            return;
        }
        ensureC3Engine();
        if (ledger.isChapterOpen(3) && c3Engine != null) {
            ActionResult res = c3Engine.onDonate(p.getUniqueId(), args[1], reqAmt, new BukkitDonationGateway(p));
            if (res.credited()) notifyProgress(p, 3, res);
            else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            return;
        }
        ensureC4Engine();
        if (ledger.isChapterOpen(4)) {
            if (!c4PlayerAllowed(p)) {
                p.sendMessage(Component.text("缺少 C4 QA 权限。", NamedTextColor.RED));
                return;
            }
            if (c4Engine == null) {
                p.sendMessage(Component.text(c4InactiveMessage(), NamedTextColor.RED));
                return;
            }
            C4Result res = c4Engine.onDonate(p.getUniqueId(), args[1], reqAmt, new BukkitDonationGateway(p));
            if (res.credited()) notifyC4Progress(p, res);
            else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            return;
        }
        SeasonC5RuntimeSupport c5 = c5Support;
        if (ledger.isChapterOpen(5)) {
            if (c5 == null) {
                p.sendMessage(Component.text("第 5 章原生接线尚未就绪。", NamedTextColor.RED));
                return;
            }
            c5.handleDonateCommand(p, args);
            return;
        }
        if(ledger.isChapterOpen(6)){if(c6Support!=null)c6Support.handleDonateCommand(p,args);else p.sendMessage(Component.text("第6章原生接线未就绪。",NamedTextColor.RED));return;}
        if(ledger.isChapterOpen(7)){if(c7Support!=null)c7Support.handleDonateCommand(p,args);else p.sendMessage(Component.text("第7章原生接线未就绪。",NamedTextColor.RED));return;}
        p.sendMessage(Component.text("当前无开放中的物资交付目标。", NamedTextColor.YELLOW));
    }

    public void handleVerifyOrReportCommand(CommandSender sender, String[] args) {
        if (!Bukkit.isPrimaryThread()) {
            sender.sendMessage(Component.text("现场核验必须在主线程执行。", NamedTextColor.RED));
            return;
        }
        if (sender instanceof ConsoleCommandSender || !(sender instanceof Player p)) {
            sender.sendMessage(Component.text(productionMode
                    ? "仅限在线玩家本人现场执行核验/侦察登记。"
                    : "仅限在线 QA 玩家现场执行核验/侦察登记。", NamedTextColor.RED));
            return;
        }
        if (!isEligibleQaPlayer(p)) {
            p.sendMessage(Component.text(actorDeniedMessage(), NamedTextColor.RED));
            return;
        }
        String selector = (args != null && args.length >= 2) ? args[1].trim().toLowerCase(Locale.ROOT) : "";
        Location loc = p.getLocation();
        World w = loc.getWorld();
        if (w == null) return;
        long now = System.currentTimeMillis();

        if (ledger.isChapterOpen(1)) {
            handleC1VerifyOrReport(p, w, loc, selector, now);
            return;
        }
        ensureC2Engine();
        if (ledger.isChapterOpen(2) && c2Engine != null) {
            handleC2VerifyOrReport(p, w, loc, selector, now);
            return;
        }
        ensureC3Engine();
        if (ledger.isChapterOpen(3) && c3Engine != null) {
            handleC3VerifyOrReport(p, w, loc, selector, now);
            return;
        }
        ensureC4Engine();
        if (ledger.isChapterOpen(4)) {
            if (c4Engine == null) {
                p.sendMessage(Component.text(c4InactiveMessage(), NamedTextColor.RED));
                return;
            }
            handleC4VerifyOrReport(p, w, loc, selector, now);
            return;
        }
        SeasonC5RuntimeSupport c5 = c5Support;
        if (ledger.isChapterOpen(5)) {
            if (c5 == null) {
                p.sendMessage(Component.text("第 5 章原生接线尚未就绪。", NamedTextColor.RED));
                return;
            }
            c5.handleVerifyOrReportCommand(p, loc, selector, now);
            return;
        }
        if(ledger.isChapterOpen(6)){if(c6Support!=null)c6Support.handleVerifyOrReportCommand(p,loc,selector,now);else p.sendMessage(Component.text("第6章原生接线未就绪。",NamedTextColor.RED));return;}
        if(ledger.isChapterOpen(7)){if(c7Support!=null)c7Support.handleVerifyOrReportCommand(p,loc,selector,now);else p.sendMessage(Component.text("第7章原生接线未就绪。",NamedTextColor.RED));return;}
        p.sendMessage(Component.text("当前无开放中的现场核验目标。", NamedTextColor.YELLOW));
    }

    private String c4InactiveMessage() {
        return productionMode
                ? "第 4 章正式原生接线未就绪（需冻结 PRODUCTION_CANDIDATE 内容、真实固定 terminal NPC、站点/厂区配置与正式激活上下文）；不提供任何伪造进度入口。"
                : "第 4 章 QA 原生接线未启用或配置缺失（需隔离 QA 显式开启 qa-era1-c4-native 并配置精确 terminal NPC id）；"
                + "不提供任何伪造进度入口。";
    }

    private void handleC4VerifyOrReport(Player p, World w, Location loc, String selector, long now) {
        if (!c4PlayerAllowed(p)) {
            p.sendMessage(Component.text(productionMode ? "缺少第 4 章操作权限或未满足正式参与资格。" : "缺少 C4 QA 权限。", NamedTextColor.RED));
            return;
        }
        String nodeSiteRef = Era1C4WiringPolicy.resolveReconNode(selector);
        if (nodeSiteRef != null) {
            handleC4ReconAttempt(p, nodeSiteRef, w, now);
            return;
        }
        if ("relay".equals(selector) || "facility".equals(selector) || "c4_verify_relay_facility".equals(selector)
                || "relay_facility".equals(selector)
                || (selector.isEmpty() && ledger.isGoalOpen(4, Era1C4Engine.GOAL_VERIFY_RELAY_FACILITY))) {
            verifyC4RelayFacility(p, w, now);
            return;
        }
        if ("defense".equals(selector) || "hold".equals(selector) || "c4_defense_hold".equals(selector)
                || "furnace".equals(selector) || "team_order".equals(selector)
                || "terminal".equals(selector) || "confirm".equals(selector)) {
            p.sendMessage(Component.text("第 4 章站防/团队电炉/终验只接受真实 Root Runtime 回调、真实 Slimefun 成功事件或登记 NPC 交互，"
                    + "不接受命令伪事件。", NamedTextColor.RED));
            return;
        }
        if (selector.isEmpty() || "recon".equals(selector) || "nodes".equals(selector)) {
            p.sendMessage(Component.text("第 4 章现场登记节点：/wq report dock | camp_a | camp_b（三处冻结地标，需步行抵达且在传送 5 秒后、区块已加载）；"
                    + "中继设施：/wq verify relay。", NamedTextColor.YELLOW));
            return;
        }
        p.sendMessage(Component.text("未知第 4 章核验目标：" + selector
                + "（可用 /wq report dock|camp_a|camp_b 或 /wq verify relay）。", NamedTextColor.YELLOW));
    }

    private void handleC4ReconAttempt(Player p, String siteRefId, World world, long now) {
        if (!c4PlayerAllowed(p)) {
            p.sendMessage(Component.text(productionMode ? "缺少第 4 章操作权限或未满足正式参与资格。" : "缺少 C4 QA 权限。", NamedTextColor.RED));
            return;
        }
        if (c4TeleportArrivals.getOrDefault(p.getUniqueId(), Set.of()).contains(siteRefId)) {
            p.sendMessage(Component.text("传送/坐标券落点不能直接登记；请步行离开该节点6格范围后重新接近。", NamedTextColor.YELLOW));
            return;
        }
        ensureC4Engine();
        if (c4Engine == null) {
            p.sendMessage(Component.text(c4InactiveMessage(), NamedTextColor.RED));
            return;
        }
        if (world == null) {
            p.sendMessage(Component.text("【第 4 章·故障节点】当前世界不可用。", NamedTextColor.YELLOW));
            return;
        }
        SiteRef ref = c4Engine.frozenC4().relevantSites().get(siteRefId);
        if (ref == null) {
            p.sendMessage(Component.text("【第 4 章·故障节点】冻结内容缺少该地标：" + siteRefId, NamedTextColor.YELLOW));
            return;
        }
        if (ref.worldName() == null || !ref.worldName().equals(world.getName())) {
            p.sendMessage(Component.text("【第 4 章·故障节点】当前世界与冻结地标世界不匹配。", NamedTextColor.YELLOW));
            return;
        }
        AnchorSpec spec = c4Anchors.get(siteRefId);
        if (spec == null) {
            p.sendMessage(Component.text("【第 4 章·故障节点】配置缺少具体物理锚点（"
                    + anchorConfigKey(siteRefId) + "：MATERIAL,X,Y,Z），已拒绝登记。", NamedTextColor.RED));
            return;
        }
        boolean loaded = world.isChunkLoaded(spec.x() >> 4, spec.z() >> 4);
        String actual = "";
        if (loaded) {
            int minY = world.getMinHeight();
            int maxY = world.getMaxHeight();
            if (spec.y() >= minY && spec.y() < maxY) {
                Material mat = world.getBlockAt(spec.x(), spec.y(), spec.z()).getType();
                actual = mat == null ? "" : mat.name();
            }
        }
        AnchorObservation obs = new AnchorObservation(loaded, actual, spec.x(), spec.y(), spec.z());
        boolean dock = Era1C4Engine.LANDMARK_DOCK_BARREL.equals(siteRefId);
        AnchorCheck check = Era1C4WiringPolicy.checkAnchor(dock, spec, obs);
        if (check != AnchorCheck.OK) {
            p.sendMessage(Component.text("【第 4 章·故障节点】"
                    + Era1C4WiringPolicy.describeAnchorFailure(check, spec, obs), NamedTextColor.YELLOW));
            return;
        }
        // Real loaded-block proof only; never force-load, never use any arbitrary block as a marker.
        // C4 never exposes a coordinate-coupon input, so usedCoordCoupon is always false here (engine guard retained).
        LandmarkPhysicalProof proof = new LandmarkPhysicalProof(
                world.getName(), true, true, actual, spec.x(), spec.y(), spec.z());
        Location pLoc = p.getLocation();
        C4Result res = c4Engine.onReconLandmarkVisit(
                p.getUniqueId(), siteRefId, world.getName(),
                pLoc.getX(), pLoc.getY(), pLoc.getZ(), false, proof, now);
        if (res.credited()) notifyC4Progress(p, res);
        else p.sendMessage(Component.text("【第 4 章·故障节点】" + res.message(), NamedTextColor.YELLOW));
    }

    private String anchorConfigKey(String siteRefId) {
        return switch (siteRefId == null ? "" : siteRefId) {
            case Era1C4Engine.LANDMARK_DOCK_BARREL -> productionMode ? CONFIG_PRODUCTION_C4_ANCHOR_DOCK : CONFIG_QA_C4_ANCHOR_DOCK;
            case Era1C4Engine.LANDMARK_EAST_CAMP_A -> productionMode ? CONFIG_PRODUCTION_C4_ANCHOR_EAST_CAMP_A : CONFIG_QA_C4_ANCHOR_EAST_CAMP_A;
            case Era1C4Engine.LANDMARK_EAST_CAMP_B -> productionMode ? CONFIG_PRODUCTION_C4_ANCHOR_EAST_CAMP_B : CONFIG_QA_C4_ANCHOR_EAST_CAMP_B;
            default -> productionMode ? "season-production-c4-anchor" : "qa-era1-c4-anchor";
        };
    }

    private String c4SiteRefForConfiguredAnchor(Block clicked) {
        if (clicked == null) return null;
        for (var entry : c4Anchors.entrySet()) {
            AnchorSpec spec = entry.getValue();
            if (spec.x() == clicked.getX() && spec.y() == clicked.getY() && spec.z() == clicked.getZ()
                    && spec.material().equals(clicked.getType().name())) {
                return entry.getKey();
            }
        }
        return null;
    }

    private void verifyC4RelayFacility(Player p, World w, long now) {
        Era1C4Engine engine = c4Engine;
        if (engine == null) {
            p.sendMessage(Component.text(c4InactiveMessage(), NamedTextColor.RED));
            return;
        }
        if (w == null) return;
        if (!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin") || LandClaimAPI.getInstance() == null) {
            p.sendMessage(Component.text("【第 4 章·中继设施】土地权属 API 不可用，拒绝核验。", NamedTextColor.RED));
            return;
        }
        String relaySiteId = engine.expectedRelaySiteId();
        SiteRef ref = engine.frozenC4().relevantSites().get(relaySiteId);
        if (ref == null || ref.worldName() == null || ref.x() == null || ref.y() == null || ref.z() == null) {
            p.sendMessage(Component.text("【第 4 章·中继设施】冻结中继站点缺少坐标，拒绝核验。", NamedTextColor.RED));
            return;
        }
        if (c4RelayAnchor == null || !Era1C4WiringPolicy.relayAnchorMatchesFrozenSite(c4RelayAnchor, ref)) {
            p.sendMessage(Component.text("【第 4 章·中继设施】配置锚点 " + relayAnchorConfigKey()
                    + " 缺失或与冻结 " + relaySiteId + " 坐标不一致，已拒绝。", NamedTextColor.RED));
            return;
        }
        int rx = c4RelayAnchor[0];
        int ry = c4RelayAnchor[1];
        int rz = c4RelayAnchor[2];
        if (!ref.worldName().equals(w.getName())) {
            p.sendMessage(Component.text("【第 4 章·中继设施】当前世界与冻结中继设施世界不匹配。", NamedTextColor.YELLOW));
            return;
        }
        double dx = p.getLocation().getX() - (rx + 0.5);
        double dy = p.getLocation().getY() - ry;
        double dz = p.getLocation().getZ() - (rz + 0.5);
        double maxDist = Era1C1Engine.PUBLIC_ZONE_RADIUS;
        if (dx * dx + dy * dy + dz * dz > maxDist * maxDist) {
            p.sendMessage(Component.text("【第 4 章·中继设施】请靠近冻结中继设施 " + rx + "," + ry + "," + rz
                    + "（12 格内）再执行只读核验。", NamedTextColor.YELLOW));
            return;
        }
        // Fail closed on ANY unloaded chunk in the bounded scan square: never force-load/generate.
        int minCx = (rx - FACILITY_SCAN_RADIUS) >> 4;
        int maxCx = (rx + FACILITY_SCAN_RADIUS) >> 4;
        int minCz = (rz - FACILITY_SCAN_RADIUS) >> 4;
        int maxCz = (rz + FACILITY_SCAN_RADIUS) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!w.isChunkLoaded(cx, cz)) {
                    p.sendMessage(Component.text("【第 4 章·中继设施】核验范围内存在未加载区块；"
                            + "禁止强制加载新区块，请先让该区域自然加载后重试。", NamedTextColor.YELLOW));
                    return;
                }
            }
        }
        int minY = w.getMinHeight();
        int maxY = w.getMaxHeight();
        if (ry < minY || ry >= maxY) {
            p.sendMessage(Component.text("【第 4 章·中继设施】锚点高度超出世界范围。", NamedTextColor.YELLOW));
            return;
        }
        Material anchorType = w.getBlockAt(rx, ry, rz).getType();
        String anchorMat = anchorType == null ? "" : anchorType.name();
        if (!Era1C4WiringPolicy.isAllowedRelayAnchorBlock(anchorMat)) {
            p.sendMessage(Component.text("【第 4 章·中继设施】冻结锚点 (" + rx + "," + ry + "," + rz
                    + ") 实际方块必须为 CRAFTING_TABLE/FURNACE/BARREL 之一，实际=" + anchorMat, NamedTextColor.YELLOW));
            return;
        }
        FacilityPrecheck pre = engine.precheckRelayVerify(p.getUniqueId(), w.getName(), rx, ry, rz, now);
        if (!pre.allowed()) {
            p.sendMessage(Component.text("【第 4 章·中继设施】" + pre.denial().message(), NamedTextColor.YELLOW));
            return;
        }
        Map<String, Integer> scanned = scanC4RelayBlocks(w, rx, ry, rz, pre.scope(), p.getUniqueId());
        C4Result res = engine.completeRelayVerify(
                p.getUniqueId(), pre.scope(), w.getName(), rx, ry, rz, scanned);
        if (res.credited()) notifyC4Progress(p, res);
        else p.sendMessage(Component.text("【第 4 章·中继设施】" + res.message(), NamedTextColor.YELLOW));
    }

    /** Loaded-only same-scope relay block scan (all chunks verified loaded by caller before this runs). */
    private Map<String, Integer> scanC4RelayBlocks(World world, int cx, int cy, int cz, FacilityScope scope, UUID player) {
        Map<String, Integer> counts = new HashMap<>();
        String worldName = world.getName();
        for (int dx = -FACILITY_SCAN_RADIUS; dx <= FACILITY_SCAN_RADIUS; dx++) {
            int bx = cx + dx;
            for (int dz = -FACILITY_SCAN_RADIUS; dz <= FACILITY_SCAN_RADIUS; dz++) {
                int bz = cz + dz;
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) continue;
                if (!c4Engine.columnMatchesRelayScope(scope, worldName, bx, cy, bz, player)) continue;
                for (int dy = FACILITY_SCAN_DY_MIN; dy <= FACILITY_SCAN_DY_MAX; dy++) {
                    int by = cy + dy;
                    if (by < world.getMinHeight() || by >= world.getMaxHeight()) continue;
                    Block block = world.getBlockAt(bx, by, bz);
                    Material type = block.getType();
                    if (type.isAir()) continue;
                    if (block.getBlockData() instanceof Bed bed && bed.getPart() != Bed.Part.HEAD) continue;
                    counts.merge(type.name(), 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    private void handleC3VerifyOrReport(Player p, World w, Location loc, String selector, long now) {
        if ("triage_recon".equals(selector) || "recon".equals(selector) || "c3_triage_recon".equals(selector)
                || (selector.isEmpty() && ledger.isGoalOpen(3, "c3_triage_recon"))) {
            ActionResult res = c3Engine.onTriageReconVisit(
                    p.getUniqueId(), w.getName(), loc.getX(), loc.getY(), loc.getZ(), now);
            if (res.credited()) notifyProgress(p, 3, res);
            else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            return;
        }
        if (selector.isEmpty() || "triage".equals(selector) || "first_aid".equals(selector) || "c3_verify_triage".equals(selector)) {
            FacilityPrecheck pre = c3Engine.precheckTriageVerify(
                    p.getUniqueId(), w.getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), now);
            if (!pre.allowed()) {
                p.sendMessage(Component.text(pre.denial().message(), NamedTextColor.YELLOW));
                return;
            }
            Map<String, Integer> scanned = scanLoadedBlocksInSameScope(
                    w, loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), pre.scope(), p.getUniqueId(),
                    (scope, worldName, bx, by, bz, player) -> c3Engine.columnMatchesTriageScope(scope, worldName, bx, by, bz, player));
            ActionResult res = c3Engine.completeTriageVerify(
                    p.getUniqueId(), pre.scope(), w.getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), scanned);
            if (res.credited()) notifyProgress(p, 3, res);
            else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            return;
        }
        p.sendMessage(Component.text("未知第 3 章核验目标：" + selector + "（可用 /wq report triage_recon 或 /wq verify triage）。", NamedTextColor.YELLOW));
    }

    private void handleC1VerifyOrReport(Player p, World w, Location loc, String selector, long now) {
        if ("visit".equals(selector) || "c1_opt_east_camp_visit".equals(selector)) {
            ActionResult res = engine.onOptionalFieldVisit(p.getUniqueId(), w.getName(), loc.getX(), loc.getY(), loc.getZ(), now);
            if (res.credited()) notifyProgress(p, 1, res);
            else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            return;
        }
        if (selector.isEmpty() || "shelter".equals(selector) || "c1_verify_shelter".equals(selector)) {
            FacilityPrecheck pre = engine.precheckFacilityVerify(
                    p.getUniqueId(), w.getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), now);
            if (!pre.allowed()) {
                if (selector.isEmpty() && "STAGE_NOT_OPEN".equals(pre.denial().code())
                        && ledger.isGoalOpen(1, "c1_opt_east_camp_visit")) {
                    ActionResult visitRes = engine.onOptionalFieldVisit(
                            p.getUniqueId(), w.getName(), loc.getX(), loc.getY(), loc.getZ(), now);
                    if (visitRes.credited()) {
                        notifyProgress(p, 1, visitRes);
                        return;
                    }
                }
                p.sendMessage(Component.text(pre.denial().message(), NamedTextColor.YELLOW));
                return;
            }
            Map<String, Integer> scanned = scanLoadedBlocksInSameScope(
                    w, loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), pre.scope(), p.getUniqueId(),
                    (scope, worldName, bx, by, bz, player) -> engine.columnMatchesFacilityScope(scope, worldName, bx, by, bz, player));
            ActionResult res = engine.completeFacilityVerify(
                    p.getUniqueId(), pre.scope(), w.getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), scanned);
            if (res.credited()) {
                ensureC2Engine();
                notifyProgress(p, 1, res);
            } else {
                p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            }
            return;
        }
        p.sendMessage(Component.text("未知第 1 章核验目标：" + selector + "（可用 /wq verify 或 /wq report visit）。", NamedTextColor.YELLOW));
    }

    private void handleC2VerifyOrReport(Player p, World w, Location loc, String selector, long now) {
        if ("dock".equals(selector) || "c2_visit_dock_marker".equals(selector)
                || (selector.isEmpty() && ledger.isGoalOpen(2, "c2_visit_dock_marker"))) {
            boolean barrelPresent = hasPhysicalDockBarrel(w);
            ActionResult res = c2Engine.onDockLandmarkVisit(
                    p.getUniqueId(), w.getName(), loc.getX(), loc.getY(), loc.getZ(), barrelPresent, now);
            if (res.credited()) notifyProgress(p, 2, res);
            else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            return;
        }
        if (selector.isEmpty() || "granary".equals(selector) || "c2_verify_granary_blocks".equals(selector)) {
            FacilityPrecheck pre = c2Engine.precheckGranaryVerify(
                    p.getUniqueId(), w.getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), now);
            if (!pre.allowed()) {
                p.sendMessage(Component.text(pre.denial().message(), NamedTextColor.YELLOW));
                return;
            }
            Map<String, Integer> scanned = scanLoadedBlocksInSameScope(
                    w, loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), pre.scope(), p.getUniqueId(),
                    (scope, worldName, bx, by, bz, player) -> c2Engine != null
                            && c2Engine.columnMatchesGranaryScope(scope, worldName, bx, by, bz, player));
            ActionResult res = c2Engine.completeGranaryVerify(
                    p.getUniqueId(), pre.scope(), w.getName(), loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), scanned);
            if (res.credited()) notifyProgress(p, 2, res);
            else p.sendMessage(Component.text(res.message(), NamedTextColor.YELLOW));
            return;
        }
        p.sendMessage(Component.text("未知第 2 章核验目标：" + selector + "（可用 /wq report dock 或 /wq verify granary）。", NamedTextColor.YELLOW));
    }

    public List<String> handleConsoleResolveDonation(String[] args) {
        if (args == null || args.length != 4 || !Set.of("debited", "not-debited").contains(args[3].toLowerCase(Locale.ROOT))) {
            return List.of("[P3-Era1-Native] 用法：wq season resolve-donation <txId> debited|not-debited");
        }
        String txId = args[2];
        boolean debited = "debited".equalsIgnoreCase(args[3]);
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return List.of("[P3-Era1-Native] 未找到匹配的待核对捐献事务：" + txId);
        }
        int ch = pendingOpt.get().chapterId();
        ensureC2Engine();
        ensureC3Engine();
        ensureC4Engine();
        if(ch==8){
            if(c8Support==null)return List.of("第8章原生接线未就绪，拒绝核销。");
            var result=c8Support.reconcilePendingDonation(txId,debited);
            return List.of("第8章核销："+result.code()+" "+result.message());
        }
        if(ch==7){
            if(c7Support==null)return List.of("第7章原生接线未就绪，拒绝核销。");
            var result=c7Support.reconcilePendingDonation(txId,debited);
            return List.of("第7章核销："+result.code()+" "+result.message());
        }
        if(ch==6){
            if(c6Support==null)return List.of("第6章原生接线未就绪，拒绝核销。");
            var result=c6Support.reconcilePendingDonation(txId,debited);
            return List.of("第6章核销："+result.code()+" "+result.message());
        }
        if (ch == 5) {
            SeasonC5RuntimeSupport c5 = c5Support;
            if (c5 == null) {
                return List.of("[P3-Era1-Native] 第 5 章引擎不可用或 QA 接线未启用，拒绝核销捐献事务：" + txId);
            }
            C5Result c5Res = c5.reconcilePendingDonation(txId, debited);
            if (!c5Res.credited()) {
                return List.of("[P3-Era1-Native] 拒绝核销（" + c5Res.code() + "）：" + c5Res.message());
            }
            return List.of("[P3-Era1-Native] " + c5Res.message()
                    + " c4Open=" + ledger.isChapterOpen(4)
                    + " c4Done=" + ledger.isChapterCompleted(4)
                    + " c5Open=" + ledger.isChapterOpen(5)
                    + " c5Done=" + ledger.isChapterCompleted(5));
        }
        if (ch == 4) {
            if (c4Engine == null) {
                return List.of("[P3-Era1-Native] 第 4 章引擎不可用或 QA 接线未启用，拒绝核销捐献事务：" + txId);
            }
            C4Result c4Res = c4Engine.reconcilePendingDonation(txId, debited);
            if (!c4Res.credited()) {
                return List.of("[P3-Era1-Native] 拒绝核销（" + c4Res.code() + "）：" + c4Res.message());
            }
            return List.of("[P3-Era1-Native] " + c4Res.message()
                    + " c1Done=" + ledger.isChapterCompleted(1)
                    + " c2Done=" + ledger.isChapterCompleted(2)
                    + " c3Done=" + ledger.isChapterCompleted(3)
                    + " c4Open=" + ledger.isChapterOpen(4)
                    + " c4Done=" + ledger.isChapterCompleted(4));
        }
        ActionResult res = (ch == 2 && c2Engine != null) ? c2Engine.reconcilePendingDonation(txId, debited)
                : (ch == 3 && c3Engine != null) ? c3Engine.reconcilePendingDonation(txId, debited)
                : engine.reconcilePendingDonation(txId, debited);
        if (!res.credited()) {
            return List.of("[P3-Era1-Native] 拒绝核销（" + res.code() + "）：" + res.message());
        }
        ensureC2Engine();
        ensureC3Engine();
        return List.of("[P3-Era1-Native] " + res.message()
                + " c1Done=" + ledger.isChapterCompleted(1)
                + " c2Open=" + ledger.isChapterOpen(2)
                + " c2Done=" + ledger.isChapterCompleted(2)
                + " c3Open=" + ledger.isChapterOpen(3)
                + " c3Done=" + ledger.isChapterCompleted(3)
                + " c4Open=" + ledger.isChapterOpen(4));
    }

    /** Console audited reconciliation of a pending C3 hybrid medical tx: wq season resolve-medical <txId> effective|ineffective */
    public List<String> handleConsoleResolveMedical(String[] args) {
        if (args == null || args.length != 4 || !Set.of("effective", "ineffective").contains(args[3].toLowerCase(Locale.ROOT))) {
            return List.of("[P3-Era1-Native] 用法：wq season resolve-medical <txId> effective|ineffective");
        }
        String txId = args[2];
        boolean effective = "effective".equalsIgnoreCase(args[3]);
        Optional<PendingHybridMedicalTx> pendingOpt = ledger.pendingHybridMedicalTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return List.of("[P3-Era1-Native] 未找到匹配的待核对医疗事务：" + txId);
        }
        if(pendingOpt.get().chapterId()==7){return c7Support==null?List.of("第7章医疗接线未就绪，拒绝核销。"):c7Support.handleConsoleResolveMedical(args);}
        ensureC3Engine();
        if (c3Engine == null) {
            return List.of("[P3-Era1-Native] 第 3 章引擎不可用，拒绝核销医疗事务：" + txId);
        }
        ActionResult res = c3Engine.reconcilePendingMedical(txId, effective);
        if (!res.credited()) {
            return List.of("[P3-Era1-Native] 拒绝核销（" + res.code() + "）：" + res.message());
        }
        return List.of("[P3-Era1-Native] " + res.message()
                + " c3Done=" + ledger.isChapterCompleted(3)
                + " c4Open=" + ledger.isChapterOpen(4));
    }

    // ------------------------------------------------------------------ Localized /wq next UI (Active-Chapter Routed)

    public void sendPlayerNextView(Player p) {
        if (ledger.isChapterOpen(1)) {
            sendC1NextView(p);
            return;
        }
        ensureC2Engine();
        if (ledger.isChapterOpen(2) && c2Engine != null) {
            sendC2NextView(p);
            return;
        }
        ensureC3Engine();
        if (ledger.isChapterOpen(3) && c3Engine != null) {
            sendC3NextView(p);
            return;
        }
        ensureC4Engine();
        if (ledger.isChapterOpen(4)) {
            if (c4Engine != null) sendC4NextView(p);
            else p.sendMessage(Component.text(c4InactiveMessage(), NamedTextColor.RED));
            return;
        }
        SeasonC5RuntimeSupport c5 = c5Support;
        if (ledger.isChapterOpen(5)) {
            if (c5 != null) c5.sendNextView(p);
            else p.sendMessage(Component.text("第 5 章原生接线尚未就绪。", NamedTextColor.RED));
            return;
        }
        if(c7Support!=null&&c7Support.sendNextViewIfCurrent(p))return;
        if(c6Support!=null&&c6Support.sendNextViewIfCurrent(p))return;
        if (ledger.isChapterCompleted(5)) {
            p.sendMessage(Component.text("【第 5 章·冶炼工坊】", NamedTextColor.GOLD)
                    .append(Component.text(" 已全部完成！第 6 章原生接线暂未启用，暂不开放。", NamedTextColor.GREEN)));
            sendPendingWarningIfAny(p);
            return;
        }
        if (ledger.isChapterCompleted(4)) {
            if (ledger.currentEra() >= 1) {
                p.sendMessage(Component.text("【第 4 章·第一束信号】", NamedTextColor.GOLD)
                        .append(Component.text(" 已完成！当前时代 " + (ledger.currentEra() + 1)
                                + "/4；第 5 章尚未开启（须满足开门条件并由 Root 显式开启）。", NamedTextColor.GREEN)));
                sendPendingWarningIfAny(p);
                return;
            }
            String eraNote = switch (ledger.eraTransitionState()) {
                case REQUESTED -> "等待安全黎明推进时代";
                case APPLYING, RECONCILIATION_REQUIRED -> "时代推进待核对";
                default -> "当前时代状态已确认";
            };
            ensureC4Engine();
            sendCompletedChapterSummary(p, 4, "第一束信号",
                    "已全部完成！当前时代 " + (ledger.currentEra() + 1) + "/4（" + eraNote + "），");
            return;
        }
        if (ledger.isChapterCompleted(3)) {
            sendCompletedChapterSummary(p, 3, "战地救援",
                    "已全部完成！第 4 章已开放（时代 1/4 未推进），");
            return;
        }
        if (ledger.isChapterCompleted(2)) {
            p.sendMessage(Component.text("【第 2 章·幸存者粮仓】", NamedTextColor.GOLD)
                    .append(Component.text(" 已全部完成！第 3 章已开放（时代 1/4 未推进），可领取第 2 章结算奖励：", NamedTextColor.GREEN))
                    .append(Component.text("[查看奖励 /wq rewards]", NamedTextColor.AQUA)
                            .clickEvent(ClickEvent.runCommand("/wq rewards"))));
            return;
        }
        if (ledger.isChapterCompleted(1)) {
            p.sendMessage(Component.text("【第 1 章·营地立足】", NamedTextColor.GOLD)
                    .append(Component.text(" 已完成！可前往领取奖励：", NamedTextColor.GREEN))
                    .append(Component.text("[查看奖励 /wq rewards]", NamedTextColor.AQUA)
                            .clickEvent(ClickEvent.runCommand("/wq rewards"))));
            return;
        }
        p.sendMessage(Component.text("当前暂无开放中的第 1、2、3、4 或 5 章目标。", NamedTextColor.GRAY));
    }

    /**
     * Completed C3/C4 (review fix): once the selectable reward is DONE (or everything is claimed),
     * /wq next must NOT keep saying "可领取" / induce another claim. Pending/available states still
     * guide truthfully; /wq rewards remains reachable as a neutral read-only view.
     */
    private void sendCompletedChapterSummary(Player p, int chapterId, String title, String completedPrefix) {
        UUID uid = p.getUniqueId();
        ReceiptStatus pool = ledger.receiptStatus(chapterId, uid);
        var choice = ledger.choiceReceipt(chapterId, uid);
        var memento = ledger.mementoReceipt(chapterId, uid);
        ReceiptStatus choiceStatus = choice.map(c -> c.status()).orElse(null);
        ReceiptStatus mementoStatus = memento.map(m -> m.status()).orElse(null);
        CompletedRewardHint hint = Era1C4WiringPolicy.completedRewardHint(
                chapterId,
                pool == ReceiptStatus.AVAILABLE,
                choiceStatus == ReceiptStatus.AVAILABLE,
                mementoStatus == ReceiptStatus.AVAILABLE,
                pool == ReceiptStatus.IN_FLIGHT,
                choiceStatus == ReceiptStatus.IN_FLIGHT,
                mementoStatus == ReceiptStatus.IN_FLIGHT,
                choiceStatus == ReceiptStatus.DONE,
                choice.isPresent());
        String guidance = switch (hint) {
            case CLAIM_AVAILABLE -> "可领取本章结算奖励：";
            case SELECTED_CLAIM_DONE -> "选奖已领取，不再重复提示领取；奖励状态只读查看：";
            case RECONCILE_PENDING -> "奖励发放待管理员核对，请勿重复领取：";
            case ALREADY_CLAIMED -> "本章结算奖励已领取完毕（无待领取项），只读查看：";
        };
        Component msg = Component.text("【第 " + chapterId + " 章·" + title + "】", NamedTextColor.GOLD)
                .append(Component.text(" " + completedPrefix + guidance, NamedTextColor.GREEN));
        if (hint == CompletedRewardHint.CLAIM_AVAILABLE) {
            msg = msg.append(Component.text("[查看奖励 /wq rewards]", NamedTextColor.AQUA)
                    .clickEvent(ClickEvent.runCommand("/wq rewards")));
        } else {
            msg = msg.append(Component.text("[只读查看 /wq rewards]", NamedTextColor.GRAY)
                    .clickEvent(ClickEvent.runCommand("/wq rewards")));
        }
        p.sendMessage(msg);
        sendPendingWarningIfAny(p);
    }

    private void sendC4NextView(Player p) {
        int stage = ledger.currentActiveStage(4);
        p.sendMessage(Component.text("【第 4 章·第一束信号】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + stage + "/4", NamedTextColor.WHITE)));
        for (GoalMetadata g : c4Engine.currentlyOpenC4Goals()) {
            int cur = ledger.goalCount(4, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(Era1C4Engine.goalDisplayName(g.goalId()), g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));
            if (g.operationKind() == OperationKind.DELIVER && g.itemMaterial() != null) {
                String alias = Era1C4Engine.shortDonateAlias(g.goalId());
                String cmd = "/wq deliver " + alias;
                line = line.append(Component.text("需 ", NamedTextColor.GRAY))
                        .append(Component.translatable(vanillaTranslationKey(g.itemMaterial()), NamedTextColor.YELLOW))
                        .append(Component.text(" ", NamedTextColor.GRAY))
                        .append(Component.text("[提交]", NamedTextColor.GREEN)
                                .clickEvent(ClickEvent.suggestCommand(cmd + " "))
                                .hoverEvent(HoverEvent.showText(Component.text("填写数量并确认：" + cmd
                                        + "（/wq donate " + alias + " 同样有效）", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.FIELD_NODE_VISIT) {
                line = line.append(Component.text("步行现场登记三处冻结地标（6格内；传送后5秒；禁坐标券）：", NamedTextColor.GRAY));
                for (String siteRefId : g.siteRefs()) {
                    SiteRef site = c4Engine.frozenC4().relevantSites().get(siteRefId);
                    String coord = site != null
                            ? "(" + site.x().intValue() + "," + site.y().intValue() + "," + site.z().intValue() + ")"
                            : "";
                    String alias = switch (siteRefId) {
                        case Era1C4Engine.LANDMARK_DOCK_BARREL -> "dock";
                        case Era1C4Engine.LANDMARK_EAST_CAMP_A -> "camp_a";
                        case Era1C4Engine.LANDMARK_EAST_CAMP_B -> "camp_b";
                        default -> siteRefId;
                    };
                    String cmd = "/wq report " + alias;
                    line = line.append(Component.text(" [" + Era1C4Engine.siteDisplayName(siteRefId) + coord + "]", NamedTextColor.AQUA)
                            .clickEvent(ClickEvent.runCommand(cmd))
                            .hoverEvent(HoverEvent.showText(Component.text("步行抵达后点击或右键登记：" + cmd, NamedTextColor.YELLOW))));
                }
            } else if (g.operationKind() == OperationKind.FACILITY_VERIFY) {
                SiteRef site = c4Engine.frozenC4().relevantSites().get(g.siteRefs().get(0));
                String coord = site != null
                        ? "(" + site.x().intValue() + "," + site.y().intValue() + "," + site.z().intValue() + ")"
                        : "";
                StringBuilder need = new StringBuilder();
                for (var req : g.facilityComponents().entrySet()) {
                    if (need.length() > 0) need.append("+");
                    need.append(req.getValue()).append(req.getKey());
                }
                line = line.append(Component.text("同一权属内需 " + need + " " + coord + " ", NamedTextColor.GRAY))
                        .append(Component.text("[现场核验]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/wq verify relay"))
                                .hoverEvent(HoverEvent.showText(Component.text("在冻结中继设施公共区或本人领地内只读核验实际方块", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.TEAM_PRODUCTION_ORDER) {
                String facility = c4TeamFacility != null
                        ? "在登记电炉 ("+c4TeamFacility.x()+","+c4TeamFacility.y()+","+c4TeamFacility.z()+") 实际完成一次冶炼"
                        : "冶炼工坊暂未开放";
                line = line.append(Component.text("团队冶炼："
                        + facility, NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.CONTROLLED_DEFENSE_EVENT) {
                line = line.append(Component.text("前往信号站，完成两波据点防守。 ", NamedTextColor.GRAY)).append(Component.text("[查看防守]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/wq defense status")));
            } else if (g.operationKind() == OperationKind.DEFENSE_BONUS_CONDITION) {
                line = line.append(Component.text("可选：防守期间守住核心，避免感染者接近", NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.NPC_INTERACT) {
                boolean confirm = Era1C4Engine.GOAL_CONFIRM_OUTPOST.equals(g.goalId());
                line = line.append(Component.text(confirm
                        ? "完成全部前置后右键登记在册的信号站终端 NPC 复命"
                        : "右键登记在册的信号站终端 NPC", NamedTextColor.GRAY));
            }
            p.sendMessage(line);
        }
        if (c4Engine != null && ledger.isChapterCompleted(4) && ledger.eraTransitionState() != EraTransitionState.REQUESTED) {
            p.sendMessage(Component.text("  ⚠ 第 4 章已完成，但时代推进请求尚未生效（默认未注入真实 SeasonEraTransitionAdapter 时显式阻塞；不会自动升时代/难度）。", NamedTextColor.YELLOW));
        }
        sendPendingWarningIfAny(p);
    }

    private void sendC3NextView(Player p) {
        int stage = ledger.currentActiveStage(3);
        p.sendMessage(Component.text("【第 3 章·战地救援】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + stage + "/4", NamedTextColor.WHITE)));

        for (GoalMetadata g : c3Engine.currentlyOpenC3Goals()) {
            int cur = ledger.goalCount(3, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(Era1C3Engine.goalDisplayName(g.goalId()), g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));

            if (g.operationKind() == OperationKind.DELIVER && g.itemMaterial() != null) {
                String alias = Era1C3Engine.shortDonateAlias(g.goalId());
                String cmd = "/wq donate " + alias;
                line = line.append(Component.text("需 ", NamedTextColor.GRAY))
                        .append(Component.translatable(vanillaTranslationKey(g.itemMaterial()), NamedTextColor.YELLOW))
                        .append(Component.text(" ", NamedTextColor.GRAY))
                        .append(Component.text("[提交材料]", NamedTextColor.GREEN)
                                .clickEvent(ClickEvent.suggestCommand(cmd + " "))
                                .hoverEvent(HoverEvent.showText(Component.text("填写数量并确认：" + cmd, NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.ADAPTER_ONE_OF_GROUP) {
                Era1C3Engine.HybridTrackContract c = c3Engine.hybridContract();
                String med = c3Engine.isMedicalNativeEnabled()
                        ? "在感染态下真实使用绷带/抗生素/解药（每次 +" + c.medicalCredit() + "）"
                        : "医疗轨未启用（原生算子阻塞）";
                line = line.append(Component.text("剩余 " + c.remaining() + "：真实击杀托管感染者每次 +" + c.killCredit()
                        + "（最多 " + c.killEventsStillCreditable() + " 次）；" + med + "；两轨可任选或累积", NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.FACILITY_VERIFY) {
                SiteRef z = c3Engine.frozenC3().relevantSites().get(g.siteRefs().get(0));
                String coord = z != null ? ("(" + z.x().intValue() + "," + z.y().intValue() + "," + z.z().intValue() + ")") : "";
                line = line.append(Component.text("需 1营火+1工作台+1白床 " + coord + " ", NamedTextColor.GRAY))
                        .append(Component.text("[现场核验]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/wq verify triage"))
                                .hoverEvent(HoverEvent.showText(Component.text("在登记急救点公共区或本人领地内只读核验", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.FIELD_NODE_VISIT) {
                SiteRef recon = c3Engine.frozenC3().relevantSites().get(g.siteRefs().get(0));
                String coord = recon != null ? ("(" + recon.x().intValue() + "," + recon.y().intValue() + "," + recon.z().intValue() + ")") : "";
                line = line.append(Component.text("步行抵达分诊勘察点 " + coord + " ", NamedTextColor.GRAY))
                        .append(Component.text("[现场登记]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/wq report triage_recon"))
                                .hoverEvent(HoverEvent.showText(Component.text("步行抵达后点击或右键登记（禁传送直刷）", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.NPC_INTERACT) {
                line = line.append(Component.text("右键战地医官 NPC", NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.VALID_COMBAT_KILL) {
                line = line.append(Component.text("亲手击败护士/喷吐者变种感染者（直击击杀且玩家伤害≥50%）", NamedTextColor.GRAY));
            }
            p.sendMessage(line);
        }
        sendPendingWarningIfAny(p);
    }

    private void sendPendingWarningIfAny(Player p) {
        ledger.pendingDonationTx().ifPresent(tx -> p.sendMessage(
                Component.text("  ⚠ 存在待核对捐献事务：" + tx.txId() + "，等待管理员核对。", NamedTextColor.RED)));
        ledger.pendingHybridMedicalTx().ifPresent(tx -> p.sendMessage(
                Component.text("  ⚠ 存在待核对医疗事务：" + tx.txId() + "，等待管理员核对。", NamedTextColor.RED)));
    }

    List<String> tabCompleteDonateGoals(String prefix) {
        String pfx = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        if (ledger.isChapterOpen(1)) {
            for (GoalMetadata g : engine.currentlyOpenC1Goals()) {
                if (g.operationKind() == OperationKind.DELIVER) {
                    String alias = Era1C1Engine.shortDonateAlias(g.goalId());
                    if (alias.startsWith(pfx)) out.add(alias);
                }
            }
        } else if (ledger.isChapterOpen(2)) {
            ensureC2Engine();
            if (c2Engine != null) {
                for (GoalMetadata g : c2Engine.currentlyOpenC2Goals()) {
                    if (g.operationKind() == OperationKind.DELIVER) {
                        String alias = Era1C2Engine.shortDonateAlias(g.goalId());
                        if (alias.startsWith(pfx)) out.add(alias);
                    }
                }
            }
        } else if (ledger.isChapterOpen(3)) {
            ensureC3Engine();
            if (c3Engine != null) {
                for (GoalMetadata g : c3Engine.currentlyOpenC3Goals()) {
                    if (g.operationKind() == OperationKind.DELIVER) {
                        String alias = Era1C3Engine.shortDonateAlias(g.goalId());
                        if (alias.startsWith(pfx)) out.add(alias);
                    }
                }
            }
        } else if (ledger.isChapterOpen(4)) {
            ensureC4Engine();
            if (c4Engine != null) {
                for (GoalMetadata g : c4Engine.currentlyOpenC4Goals()) {
                    if (g.operationKind() == OperationKind.DELIVER) {
                        String alias = Era1C4Engine.shortDonateAlias(g.goalId());
                        if (alias.startsWith(pfx)) out.add(alias);
                    }
                }
            }
        } else if (ledger.isChapterOpen(5)) {
            SeasonC5RuntimeSupport c5 = c5Support;
            if (c5 != null) out.addAll(c5.tabCompleteDonateGoals(pfx));
        } else if(ledger.isChapterOpen(6)&&c6Support!=null){
            out.addAll(c6Support.tabCompleteDonateGoals(pfx));
        } else if(ledger.isChapterOpen(7)&&c7Support!=null){
            out.addAll(c7Support.tabCompleteDonateGoals(pfx));
        }
        return out;
    }

    /** /wq report tab completion: preserve existing C1-C4 suggestions and add C5 nodes when open. */
    public List<String> tabCompleteReportNodes() {
        if(ledger.isChapterOpen(7))return c7Support==null?List.of():c7Support.tabCompleteReportNodes();
        if(ledger.isChapterOpen(6))return c6Support==null?List.of():c6Support.tabCompleteReportNodes();
        List<String> out = new ArrayList<>(List.of("shelter", "visit", "dock", "granary", "triage_recon"));
        if (ledger.isChapterOpen(4)) out.addAll(List.of("camp_a", "camp_b", "relay"));
        SeasonC5RuntimeSupport c5 = c5Support;
        if (ledger.isChapterOpen(5) && c5 != null) out.addAll(c5.tabCompleteReportNodes());
        return out;
    }

    /** /wq verify tab completion: preserve existing C1-C4 suggestions and add C5 facilities when open. */
    public List<String> tabCompleteVerifyNodes() {
        if(ledger.isChapterOpen(7))return c7Support==null?List.of():c7Support.tabCompleteVerifyNodes();
        if(ledger.isChapterOpen(6))return c6Support==null?List.of():c6Support.tabCompleteVerifyNodes();
        List<String> out = new ArrayList<>(List.of("shelter", "granary", "triage"));
        if (ledger.isChapterOpen(4)) out.add("relay");
        SeasonC5RuntimeSupport c5 = c5Support;
        if (ledger.isChapterOpen(5) && c5 != null) out.addAll(c5.tabCompleteVerifyNodes());
        return out;
    }

    private void sendC1NextView(Player p) {
        int stage = ledger.currentActiveStage(1);
        p.sendMessage(Component.text("【第 1 章·营地立足】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + stage + "/3", NamedTextColor.WHITE)));

        for (GoalMetadata g : engine.currentlyOpenC1Goals()) {
            int cur = ledger.goalCount(1, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(Era1C1Engine.goalDisplayName(g.goalId()), g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));

            if (g.operationKind() == OperationKind.DELIVER && g.itemMaterial() != null) {
                String alias = Era1C1Engine.shortDonateAlias(g.goalId());
                String cmd = "/wq donate " + alias;
                line = line.append(Component.text("需 ", NamedTextColor.GRAY))
                        .append(Component.translatable(vanillaTranslationKey(g.itemMaterial()), NamedTextColor.YELLOW))
                        .append(Component.text(" ", NamedTextColor.GRAY))
                        .append(Component.text("[提交材料]", NamedTextColor.GREEN)
                                .clickEvent(ClickEvent.suggestCommand(cmd + " "))
                                .hoverEvent(HoverEvent.showText(Component.text("填写数量并确认：" + cmd, NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.FACILITY_VERIFY) {
                line = line.append(Component.text("[现场核验]", NamedTextColor.AQUA)
                        .clickEvent(ClickEvent.runCommand("/wq verify"))
                        .hoverEvent(HoverEvent.showText(Component.text("点击在当前同一权属营地/领地内只读核验庇护所组合", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.PLACE_IN_REGISTERED_ZONE && g.itemMaterial() != null) {
                SiteRef z = engine.frozenC1().relevantSites().get(g.siteRefs().get(0));
                String coord = z != null ? ("(" + z.x().intValue() + "," + z.y().intValue() + "," + z.z().intValue() + ")") : "";
                line = line.append(Component.text("放置 ", NamedTextColor.GRAY))
                        .append(Component.translatable(vanillaTranslationKey(g.itemMaterial()), NamedTextColor.YELLOW))
                        .append(Component.text(" 于登记区 " + coord, NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.NPC_INTERACT) {
                line = line.append(Component.text("右键幸存者联络员 NPC", NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.VALID_COMBAT_KILL) {
                line = line.append(Component.text("亲手击败感染者（直击击杀且玩家伤害≥50%，不含摔死/刷怪塔）", NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.FIELD_NODE_VISIT) {
                line = line.append(Component.text("[现场登记]", NamedTextColor.AQUA)
                        .clickEvent(ClickEvent.runCommand("/wq report visit"))
                        .hoverEvent(HoverEvent.showText(Component.text("步行抵达东营地A后点击或右键登记（禁传送直刷）", NamedTextColor.YELLOW))));
            }
            p.sendMessage(line);
        }
        sendPendingWarningIfAny(p);
    }

    private void sendC2NextView(Player p) {
        int stage = ledger.currentActiveStage(2);
        p.sendMessage(Component.text("【第 2 章·幸存者粮仓】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + stage + "/4", NamedTextColor.WHITE)));

        for (GoalMetadata g : c2Engine.currentlyOpenC2Goals()) {
            int cur = ledger.goalCount(2, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(Era1C2Engine.goalDisplayName(g.goalId()), g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));

            if (g.operationKind() == OperationKind.DELIVER && g.itemMaterial() != null) {
                String alias = Era1C2Engine.shortDonateAlias(g.goalId());
                String cmd = "/wq donate " + alias;
                line = line.append(Component.text("需 ", NamedTextColor.GRAY))
                        .append(Component.translatable(vanillaTranslationKey(g.itemMaterial()), NamedTextColor.YELLOW))
                        .append(Component.text(" ", NamedTextColor.GRAY))
                        .append(Component.text("[提交材料]", NamedTextColor.GREEN)
                                .clickEvent(ClickEvent.suggestCommand(cmd + " "))
                                .hoverEvent(HoverEvent.showText(Component.text("填写数量并确认：" + cmd, NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.MATURE_CROP_HARVEST && g.blockMaterial() != null) {
                line = line.append(Component.text("亲手收割完全成熟的 ", NamedTextColor.GRAY))
                        .append(Component.translatable(vanillaTranslationKey(g.blockMaterial()), NamedTextColor.YELLOW))
                        .append(Component.text("（可重种复收）", NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.FACILITY_VERIFY) {
                SiteRef z = c2Engine.frozenC2().relevantSites().get(g.siteRefs().get(0));
                String coord = z != null ? ("(" + z.x().intValue() + "," + z.y().intValue() + "," + z.z().intValue() + ")") : "";
                line = line.append(Component.text("需 2木桶+1堆肥桶+1熔炉 " + coord + " ", NamedTextColor.GRAY))
                        .append(Component.text("[现场核验]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/wq verify granary"))
                                .hoverEvent(HoverEvent.showText(Component.text("在登记粮仓公共区或本人领地内只读核验", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.FIELD_NODE_VISIT) {
                SiteRef dock = c2Engine.frozenC2().relevantSites().get(g.siteRefs().get(0));
                String coord = dock != null ? ("(" + dock.x().intValue() + "," + dock.y().intValue() + "," + dock.z().intValue() + ")") : "";
                line = line.append(Component.text("抵达码头木桶 " + coord + " ", NamedTextColor.GRAY))
                        .append(Component.text("[现场登记]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/wq report dock"))
                                .hoverEvent(HoverEvent.showText(Component.text("步行抵达码头木桶后点击或右键登记（禁传送直刷）", NamedTextColor.YELLOW))));
            } else if (g.operationKind() == OperationKind.NPC_INTERACT) {
                line = line.append(Component.text("右键幸存者联络员 NPC", NamedTextColor.GRAY));
            } else if (g.operationKind() == OperationKind.VALID_COMBAT_KILL) {
                line = line.append(Component.text("亲手击败感染者（直击击杀且玩家伤害≥50%，不含摔死/刷怪塔）", NamedTextColor.GRAY));
            }
            p.sendMessage(line);
        }
        sendPendingWarningIfAny(p);
    }

    // ------------------------------------------------------------------ Helpers

    private void pruneExpiredCombatTrackers(long now) {
        Iterator<Map.Entry<UUID, CombatTracker>> it = combatDamage.entrySet().iterator();
        while (it.hasNext()) {
            if ((now - it.next().getValue().lastDamageEpochMs) > Era1C1Engine.COMBAT_RECENCY_TTL_MS) {
                it.remove();
            }
        }
    }

    private boolean isEligibleQaPlayer(Player p) {
        return p != null
                && p.isOnline()
                && !p.isDead()
                && p.getGameMode() == GameMode.SURVIVAL
                && actorPolicy.allowsPlayerAction(p.getUniqueId(), p.isOp());
    }

    private String actorDeniedMessage() {
        return productionMode
                ? "当前账号不满足正式参与资格（需非OP、在线、存活生存玩家）。"
                : "当前账号不在 QA 白名单或非生存模式，已拒绝提交。";
    }

    public boolean isProductionMode() { return productionMode; }
    public SeasonActorPolicy actorPolicy() { return actorPolicy; }
    public boolean isC4EngineReady() { ensureC4Engine(); return c4Engine != null; }
    Optional<Era1C4Engine> productionC4Engine() { ensureC4Engine(); return Optional.ofNullable(c4Engine); }

    private void notifyProgress(Player p, int chapterId, ActionResult res) {
        landContribution(p);
        p.sendMessage(Component.text("【第 " + chapterId + " 章进度】", NamedTextColor.GREEN)
                .append(Component.text(res.message() + " (" + res.newCount() + "/" + res.target() + ")", NamedTextColor.WHITE)));
        if (res.chapterCompleted()) {
            String title = chapterId == 1 ? "营地立足" : chapterId == 2 ? "幸存者粮仓" : "战地救援";
            Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                    .append(Component.text("第 " + chapterId + " 章「" + title + "」已完成！奖励已结算，执行 /wq rewards 查看领取。", NamedTextColor.GREEN)));
            if (res.c2Opened()) {
                String nextTitle = switch (chapterId) {
                    case 1 -> "第 2 章「幸存者粮仓」";
                    case 2 -> "第 3 章「战地救援」";
                    case 3 -> "第 4 章「第一束信号」";
                    default -> "下一章";
                };
                Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                        .append(Component.text(nextTitle + "已顺序开放（未触发时代推进）。", NamedTextColor.AQUA)));
            }
            if (chapterId == 3) ensureC4Engine();
        }
    }

    private void landContribution(Player p) {
        if (plugin instanceof WastelandProgression wp) wp.refreshLandAfterContribution(p);
    }

    private void notifyC4Progress(Player p, C4Result res) {
        landContribution(p);
        if (p != null && p.isOnline()) {
            p.sendMessage(Component.text("【第 4 章进度】", NamedTextColor.GREEN)
                    .append(Component.text(res.message() + " (" + res.newCount() + "/" + res.target() + ")", NamedTextColor.WHITE)));
        }
        if (res.chapterCompleted()) {
            String eraLine = res.eraAdvanceRequested()
                    ? "已仅发起时代推进请求 REQUESTED（未应用难度、未自动升时代、未开启第 5 章）。"
                    : "当前时代状态已确认；详情：" + res.message();
            Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                    .append(Component.text("第 4 章「第一束信号」已完成！" + eraLine, NamedTextColor.GREEN)));
        }
    }

    /** Loaded-chunk-only check that an actual physical BARREL exists at frozen `landmark_p1_dock_barrel`. */
    private boolean hasPhysicalDockBarrel(World world) {
        if (c2Engine == null) return false;
        SiteRef dock = c2Engine.frozenC2().relevantSites().get("landmark_p1_dock_barrel");
        if (dock == null || !world.getName().equals(dock.worldName())) return false;
        int cx = dock.x().intValue();
        int cy = dock.y().intValue();
        int cz = dock.z().intValue();
        for (int dx = -DOCK_BARREL_SCAN_RADIUS; dx <= DOCK_BARREL_SCAN_RADIUS; dx++) {
            int bx = cx + dx;
            for (int dz = -DOCK_BARREL_SCAN_RADIUS; dz <= DOCK_BARREL_SCAN_RADIUS; dz++) {
                int bz = cz + dz;
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) continue;
                for (int dy = -2; dy <= 3; dy++) {
                    int by = cy + dy;
                    if (by < world.getMinHeight() || by >= world.getMaxHeight()) continue;
                    if (world.getBlockAt(bx, by, bz).getType() == Material.BARREL) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @FunctionalInterface
    private interface ColumnScopeMatcher {
        boolean matches(FacilityScope scope, String world, int bx, int by, int bz, UUID player);
    }

    /** Read-only loaded-chunk scan; every column must satisfy the caller's exact same-scope matcher. */
    private Map<String, Integer> scanLoadedBlocksInSameScope(
            World world, int cx, int cy, int cz, FacilityScope scope, UUID player, ColumnScopeMatcher columnMatcher) {
        Map<String, Integer> counts = new HashMap<>();
        String worldName = world.getName();
        for (int dx = -FACILITY_SCAN_RADIUS; dx <= FACILITY_SCAN_RADIUS; dx++) {
            int bx = cx + dx;
            for (int dz = -FACILITY_SCAN_RADIUS; dz <= FACILITY_SCAN_RADIUS; dz++) {
                int bz = cz + dz;
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) continue;
                boolean matches = columnMatcher.matches(scope, worldName, bx, cy, bz, player);
                if (!matches) continue;
                for (int dy = FACILITY_SCAN_DY_MIN; dy <= FACILITY_SCAN_DY_MAX; dy++) {
                    int by = cy + dy;
                    if (by < world.getMinHeight() || by >= world.getMaxHeight()) continue;
                    Block block = world.getBlockAt(bx, by, bz);
                    Material type = block.getType();
                    if (type.isAir()) continue;
                    if (block.getBlockData() instanceof Bed bed && bed.getPart() != Bed.Part.HEAD) {
                        continue;
                    }
                    counts.merge(type.name(), 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    private static double[] parseCoordTriple(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.trim().split(",", -1);
        if (parts.length != 3) return null;
        try {
            return new double[]{
                    Double.parseDouble(parts[0].trim()),
                    Double.parseDouble(parts[1].trim()),
                    Double.parseDouble(parts[2].trim())
            };
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static final class NativeLandClaimTerritoryPolicy implements TerritoryPolicy {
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
                if (it != null && it.getType() == mat && !it.hasItemMeta()) {
                    total += it.getAmount();
                }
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
            if (remaining != 0) {
                return false;
            }
            try {
                player.getInventory().setStorageContents(next);
                player.saveData();
                return true;
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.SEVERE, "[P3-Era1-Native] Uncertain donation debit/saveData failure", ex);
                throw new UncertainDebitException("inventory debit/saveData uncertain", ex);
            }
        }
    }
}
