package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C4WiringPolicy;
import io.wasteland.progression.era1.Era1JsonLoader;
import io.wasteland.progression.era1.Era1Models.FrozenChapterContentSnapshot;
import io.wasteland.progression.era1.Era1Models.SiteRef;
import io.wasteland.progression.era2.Era2C6Catalog;
import io.wasteland.progression.era2.Era2C6Models;
import io.wasteland.progression.era2.Era2C7Catalog;
import io.wasteland.progression.era2.Era2C7Engine;
import io.wasteland.progression.era2.Era2C7Engine.C7Result;
import io.wasteland.progression.era2.Era2C7Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C7Evidence.FacilityBlock;
import io.wasteland.progression.era2.Era2C7Evidence.FacilitySnapshot;
import io.wasteland.progression.era2.Era2C7Evidence.KillOrigin;
import io.wasteland.progression.era2.Era2C7Evidence.MedicalUse;
import io.wasteland.progression.era2.Era2C7Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C7Evidence.SignoffSnapshot;
import io.wasteland.progression.era2.Era2C7Evidence.SiteVisit;
import io.wasteland.progression.era2.Era2C7Models;
import io.wasteland.progression.era2.Era2C7Models.C7Goal;
import io.wasteland.progression.era2.Era2C7Models.C7Site;
import io.wasteland.progression.era2.Era2C7Models.CompiledC7;
import io.wasteland.progression.era2.Era2C7Models.GoalOperation;
import io.wasteland.progression.era2.Era2C7OpenGate;
import io.wasteland.progression.era2.Era2C7SiteFixture;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonPluginGate;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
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
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Isolated Root-runtime support for the Era II C7 ("工匠与医疗队") native slice.
 *
 * <p>This class owns ONLY C7 runtime composition:
 * <ul>
 *   <li>explicit read-only QA fixture/config and one explicit C7 opening gate invocation;</li>
 *   <li>one dedicated C7 medicine-event bridge, registered only after C3 is completed/closed and C7's
 *       joint rescue/clear goal is genuinely open; it is unregistered as soon as that goal closes;</li>
 *   <li>main-thread live world / loaded-chunk / vanilla-block / LandClaim / FancyNpcs / xApocalypse
 *       verification for C7 actions;</li>
 *   <li>concise Simplified Chinese player text and Root callable central-listener hooks.</li>
 * </ul>
 *
 * <p>It NEVER auto-opens C7 from the constructor, NEVER opens C8, NEVER grants a reward (the C7 active
 * reward pool is empty), NEVER writes a contribution at startup, NEVER creates a second ledger, and NEVER
 * modifies C1-C6 rules or the legacy campaign. Cold start of a frozen/open C7 decodes ONLY the ledger
 * binding; external candidate JSON is read only while C7 is not yet frozen.
 *
 * <p>No duplicate central teleport/move/join/damage/death listener is registered. Root must call the
 * package-private hooks from the single existing central listeners in {@code NativeEra1C1Service}/
 * {@code Era1FancyNpcsBridgeListener}. Only the narrow C7 medicine bridge registers a listener, and only
 * while its owning goal is open. Active flags are cached and refreshed only at open/action completion/
 * reconciliation/explicit Root refresh; high-frequency moves use cached flags only and stop immediately
 * when the visit goal is not open or the support is closed.
 */
final class SeasonC7RuntimeSupport implements AutoCloseable {
    static final String LOG_PREFIX = "[P3-Era2-C7]";
    static final String CONFIG_SOURCE_JSON = "qa-era2-c7-source-json";
    static final String CONFIG_FULL_SEASON_JSON = "qa-era2-c7-full-season-json";
    static final String CONFIG_MEDIC_NPC_ID = "qa-era2-c7-medic-npc-id";
    static final String CONFIG_MEDIC_NPC_UUID = "qa-era2-c7-medic-npc-uuid";
    static final String CONFIG_MEDIC_LOCATION = "qa-era2-c7-medic-location";
    static final String CONFIG_HUB_SITE = "qa-era2-c7-hub-site";
    static final String CONFIG_EAST_CAMP_SITE = "qa-era2-c7-east-camp-a-site";
    // P3-109 explicit production keys (never reuse qa-* switches as production gates).
    static final String CONFIG_PRODUCTION_SOURCE_JSON = "season-production-c7-source-json";
    static final String CONFIG_PRODUCTION_FULL_SEASON_JSON = "season-production-c7-full-season-json";
    static final String CONFIG_PRODUCTION_MEDIC_NPC_ID = "season-production-c7-medic-npc-id";
    static final String CONFIG_PRODUCTION_MEDIC_NPC_UUID = "season-production-c7-medic-npc-uuid";
    static final String CONFIG_PRODUCTION_MEDIC_LOCATION = "season-production-c7-medic-location";
    static final String CONFIG_PRODUCTION_HUB_SITE = "season-production-c7-hub-site";
    static final String CONFIG_PRODUCTION_EAST_CAMP_SITE = "season-production-c7-east-camp-a-site";

    /** Small loaded-only read-only scan box around the registered hub centre (never force-loads). */
    static final int STATION_SCAN_RADIUS = 6;
    static final int STATION_SCAN_DY_MIN = -2;
    static final int STATION_SCAN_DY_MAX = 4;
    private static final int MAX_STATION_SCAN_RESULTS = 48;
    private static final double MAX_FIXTURE_COORD = 30_000_000.0;
    private static final String UUID_REGEX =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";

    /**
     * Root-injected, auditable attestation that a real infected medicine use is a legitimate treatment
     * (not deliberate self-harm and not a forced/artificial infection). Fail-closed when unbound.
     */
    @FunctionalInterface
    interface MedicalLegitimacyGuard {
        boolean isLegitimateTreatment(Player player, String medicineId, boolean infectedBefore, long remainingSecondsBefore);
    }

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
    private final String medicNpcId;
    private final UUID medicNpcUuid;
    private final double[] medicCoord;
    private final double[] hubCoord;
    private final double[] eastCampCoord;
    private final boolean medicalNativeAvailable;
    private final NamespacedKey medicineKey;
    private final xApocalypse xa;
    private final Map<UUID, Long> eastCampWalkEpochMs = new HashMap<>();

    private FrozenChapterRules pendingC7Rules;
    private volatile Era2C7Engine engine;
    private volatile SeasonC7MedicalBridge medicalBridge;
    private SeasonC7NaturalInfectionGuard naturalGuard;
    private boolean naturalGuardFault;
    private volatile MedicalLegitimacyGuard medicalGuard;
    private volatile Set<String> preferredVariants = Set.of();
    private volatile boolean eventAccepting;
    private volatile boolean visitGoalOpen;
    private volatile boolean stationGoalOpen;
    private volatile boolean signoffGoalOpen;
    private volatile boolean hybridGoalOpen;
    private volatile boolean optionalGoalOpen;
    private volatile boolean medicalGoalOpen;
    private volatile boolean combatTracking;
    private volatile boolean runtimeFault;
    private volatile boolean closed;

    SeasonC7RuntimeSupport(
            JavaPlugin plugin,
            NativeEra1C1Service service,
            SeasonLedger ledger,
            String world,
            SeasonC4RuntimeSupport c4Support,
            boolean qaC7Authorized) {
        this(plugin, service, ledger, world, (SeasonC8SharedRuntime) c4Support, qaC7Authorized,
                SeasonActorPolicy.qaOnly(), false);
    }

    /** P3-109 production-capable constructor: explicit actor policy + exact shared production services. */
    SeasonC7RuntimeSupport(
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
        if (!authorized) throw new IllegalStateException("C7 isolated QA / production authorization missing");
        if (productionMode && c4Support == null) throw new IllegalStateException("production C7 requires shared production runtime view");
        if (!Era2C7Models.REQUIRED_WORLD.equals(this.world)) {
            throw new IllegalStateException("C7 runtime requires world=" + Era2C7Models.REQUIRED_WORLD);
        }
        this.territory = new C7LandClaimTerritoryPolicy();
        this.medicineKey = Objects.requireNonNull(NamespacedKey.fromString("xapocalypse:medicine"),
                "xapocalypse:medicine");

        var xaPlugin = plugin.getServer().getPluginManager().getPlugin("xApocalypse");
        this.xa = (xaPlugin instanceof xApocalypse x && x.isEnabled()) ? x : null;
        this.medicalNativeAvailable = service.isMedicalNativeEnabled() && isMedicalOperatorLive();

        String npcRaw = configString(CONFIG_MEDIC_NPC_ID, CONFIG_PRODUCTION_MEDIC_NPC_ID);
        String uuidRaw = configString(CONFIG_MEDIC_NPC_UUID, CONFIG_PRODUCTION_MEDIC_NPC_UUID);
        this.medicCoord = parseCoordTriple(configString(CONFIG_MEDIC_LOCATION, CONFIG_PRODUCTION_MEDIC_LOCATION));
        this.hubCoord = parseCoordTriple(configString(CONFIG_HUB_SITE, CONFIG_PRODUCTION_HUB_SITE));
        this.eastCampCoord = parseCoordTriple(configString(CONFIG_EAST_CAMP_SITE, CONFIG_PRODUCTION_EAST_CAMP_SITE));
        if (npcRaw == null || npcRaw.isBlank()) {
            throw new IllegalStateException("missing " + configKey(CONFIG_MEDIC_NPC_ID, CONFIG_PRODUCTION_MEDIC_NPC_ID) + " for C7 explicit fixture");
        }
        if (uuidRaw == null || uuidRaw.isBlank()) {
            throw new IllegalStateException("missing " + configKey(CONFIG_MEDIC_NPC_UUID, CONFIG_PRODUCTION_MEDIC_NPC_UUID) + " for C7 explicit fixture");
        }
        if (medicCoord == null || hubCoord == null || eastCampCoord == null) {
            throw new IllegalStateException("missing/invalid explicit C7 fixture coordinates (medic, hub, east camp A)");
        }
        this.medicNpcId = npcRaw.trim();
        this.medicNpcUuid = requireUuid(configKey(CONFIG_MEDIC_NPC_UUID, CONFIG_PRODUCTION_MEDIC_NPC_UUID), uuidRaw);
        if (productionMode && !actorPolicy.allowsSharedContributionIdentity(this.medicNpcUuid)) {
            throw new IllegalStateException("production C7 medic NPC UUID must not be a QA/synthetic fixture identity");
        }

        Era2C7SiteFixture fixture;
        try {
            fixture = Era2C7SiteFixture.of(this.world, this.medicNpcId, this.medicNpcUuid,
                    medicCoord[0], medicCoord[1], medicCoord[2],
                    hubCoord[0], hubCoord[1], hubCoord[2],
                    eastCampCoord[0], eastCampCoord[1], eastCampCoord[2]);
        } catch (RuntimeException ex) {
            throw new IllegalStateException("C7 fixture refused (fail-closed): " + ex.getMessage(), ex);
        }

        if (ledger.frozenRules(Era2C7Models.CHAPTER_ID).isPresent()) {
            // Cold restart of an already frozen C7: decode ONLY from the existing ledger binding.
            try {
                Era2C7Engine existing = new Era2C7Engine(ledger, territory, medicalNativeAvailable, actorPolicy);
                verifyFixtureMatchesFrozen(existing);
                requireExpectedContentMode(existing.frozenC7().mode());
                cachePreferredVariants(existing);
                this.engine = existing;
            } catch (RuntimeException ex) {
                throw new IllegalStateException("existing frozen C7 content refused: " + ex.getMessage(), ex);
            }
        } else {
            // Not opened yet: compile reviewable rules with Root's explicit fixture, but DO NOT open/write.
            String sourceRaw = configString(CONFIG_SOURCE_JSON, CONFIG_PRODUCTION_SOURCE_JSON);
            String fullRaw = configString(CONFIG_FULL_SEASON_JSON, CONFIG_PRODUCTION_FULL_SEASON_JSON);
            if (sourceRaw == null || sourceRaw.isBlank() || fullRaw == null || fullRaw.isBlank()) {
                throw new IllegalStateException("missing "
                        + configKey(CONFIG_SOURCE_JSON, CONFIG_PRODUCTION_SOURCE_JSON) + " or "
                        + configKey(CONFIG_FULL_SEASON_JSON, CONFIG_PRODUCTION_FULL_SEASON_JSON)
                        + " for C7 pending compile");
            }
            try {
                Path sourcePath = Path.of(sourceRaw.trim()).toAbsolutePath().normalize();
                Path fullPath = Path.of(fullRaw.trim()).toAbsolutePath().normalize();
                CompiledC7 compiled = productionMode
                        ? Era2C7Catalog.compileProduction(sourcePath, fullPath, ledger.activeSeasonId(), fixture)
                        : Era2C7Catalog.compile(sourcePath, fullPath, ledger.activeSeasonId(), fixture);
                this.pendingC7Rules = compiled.frozenRules();
                plugin.getLogger().info(LOG_PREFIX + " C7 candidate compiled (NOT opened automatically): mode="
                        + compiled.content().mode() + " signature=" + compiled.contentSignature()
                        + " medicNpc=" + fixture.medicNpcId());
            } catch (RuntimeException ex) {
                throw new IllegalStateException("C7 candidate/fixture refused (fail-closed): " + ex.getMessage(), ex);
            }
        }

        // C4 East Camp A and C6 hub freezes are immutable: configured fixture must exactly equal them.
        verifyConfiguredPriorSites();

        Era2C7Engine eng = this.engine;
        if (eng != null && ledger.isChapterOpen(Era2C7Models.CHAPTER_ID)) {
            // Cold start of a genuinely open C7 needs real read-only native difficulty before activating.
            if (c4Support == null || !c4Support.verifyC5PrerequisiteDifficulty()) {
                throw new IllegalStateException("C7 cold native difficulty unavailable; runtime not activated");
            }
            activateRuntime();
            if (runtimeFault || !eventAccepting) {
                deactivateRuntime();
                throw new IllegalStateException("C7 native runtime activation failed; medical bridge not active");
            }
        } else {
            // Frozen/completed C7 is read-only; pending C7 has no engine and no active listeners.
            syncRuntimeFlags();
        }

        plugin.getLogger().info(LOG_PREFIX + " runtime ready: engine=" + (this.engine != null)
                + " c7Open=" + ledger.isChapterOpen(Era2C7Models.CHAPTER_ID)
                + " pendingRules=" + (pendingC7Rules != null)
                + " eventAccepting=" + eventAccepting
                + " medicalNative=" + medicalNativeAvailable
                + " fancyNpcs=" + service.isFancyNpcsHooked()
                + " hub=[" + hubCoord[0] + "," + hubCoord[1] + "," + hubCoord[2] + "]"
                + " eastCampA=[" + eastCampCoord[0] + "," + eastCampCoord[1] + "," + eastCampCoord[2] + "]");
    }

    // ------------------------------------------------------------------ explicit fixture / config parsing

    private void requireExpectedContentMode(String actualMode) {
        String expected = productionMode ? Era2C7Models.MODE_PRODUCTION_CANONICAL : Era2C7Models.MODE_TEST_ONLY_SYNTHETIC;
        if (!expected.equals(actualMode)) {
            throw new IllegalStateException("C7 content mode mismatch: expected " + expected + " got " + actualMode);
        }
    }

    private String configKey(String qaKey, String productionKey) {
        return productionMode ? productionKey : qaKey;
    }

    private String configString(String qaKey, String productionKey) {
        return plugin.getConfig().getString(configKey(qaKey, productionKey), "");
    }

    private static UUID requireUuid(String key, String raw) {
        UUID id = Era1C4WiringPolicy.parseUuid(raw);
        if (id == null) throw new IllegalStateException("missing/invalid " + key);
        return id;
    }

    /** Strict finite x,y,z triple parser (same semantics as the C6 runtime fixture parser). */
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

    private void verifyFixtureMatchesFrozen(Era2C7Engine eng) {
        if (!medicNpcId.equals(eng.medicNpcId())) {
            throw new IllegalStateException("configured medic NPC id differs from frozen C7 content");
        }
        if (!medicNpcUuid.equals(eng.medicNpcUuid())) {
            throw new IllegalStateException("configured medic NPC UUID differs from frozen C7 content");
        }
        if (!siteMatches(eng.medicSite(), medicCoord)) {
            throw new IllegalStateException("configured medic NPC coordinates differ from frozen C7 content");
        }
        if (!siteMatches(eng.hubSite(), hubCoord)) {
            throw new IllegalStateException("configured hub coordinates differ from frozen C7 content");
        }
        if (!siteMatches(eng.eastCampSite(), eastCampCoord)) {
            throw new IllegalStateException("configured East Camp A coordinates differ from frozen C7 content");
        }
        if (!world.equals(eng.primaryWorld())) {
            throw new IllegalStateException("frozen C7 primary world differs from configured world");
        }
    }

    private boolean siteMatches(C7Site site, double[] coord) {
        return site != null && world.equals(site.worldName()) && coord != null
                && Double.compare(site.x(), coord[0]) == 0
                && Double.compare(site.y(), coord[1]) == 0
                && Double.compare(site.z(), coord[2]) == 0;
    }

    private void verifyConfiguredPriorSites() {
        try {
            if (ledger.frozenRules(4).isPresent() && ledger.hasFrozenContentBinding(4)) {
                FrozenChapterContentSnapshot c4 = Era1JsonLoader.decodeFrozenChapterFromLedger(ledger, 4).orElse(null);
                SiteRef c4East = c4 == null ? null : c4.relevantSites().get(Era2C7Models.EAST_CAMP_A_SITE_ID);
                if (c4East == null || c4East.worldName() == null || c4East.x() == null
                        || c4East.y() == null || c4East.z() == null
                        || !world.equals(c4East.worldName())
                        || Double.compare(c4East.x(), eastCampCoord[0]) != 0
                        || Double.compare(c4East.y(), eastCampCoord[1]) != 0
                        || Double.compare(c4East.z(), eastCampCoord[2]) != 0) {
                    throw new IllegalStateException(
                            "C7 East Camp A fixture must equal the frozen C4 landmark coordinates exactly");
                }
            }
            if (ledger.frozenRules(Era2C6Models.CHAPTER_ID).isPresent()
                    && ledger.hasFrozenContentBinding(Era2C6Models.CHAPTER_ID)) {
                var c6 = Era2C6Catalog.decodeFromLedger(ledger);
                var c6Hub = c6.sites().get(Era2C6Models.HUB_SITE_ID);
                if (c6Hub == null || !world.equals(c6Hub.worldName())
                        || Double.compare(c6Hub.x(), hubCoord[0]) != 0
                        || Double.compare(c6Hub.y(), hubCoord[1]) != 0
                        || Double.compare(c6Hub.z(), hubCoord[2]) != 0) {
                    throw new IllegalStateException(
                            "C7 hub fixture must equal the frozen C6 hub coordinates exactly");
                }
            }
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IllegalStateException("C7 prior frozen site verification refused: " + ex.getMessage(), ex);
        }
    }

    private void cachePreferredVariants(Era2C7Engine eng) {
        C7Goal optional = eng == null ? null : eng.c7GoalsById().get(Era2C7Models.GOAL_OPT_VARIANT_SAMPLE);
        this.preferredVariants = optional == null ? Set.of() : Set.copyOf(optional.preferredVariants());
    }

    // ------------------------------------------------------------------ explicit opening gate

    /** Explicit console/runtime action; never called from the constructor, a tick or any player input. */
    boolean tryOpenC7Chapter() {
        return openChapterOnMainThread().opened();
    }

    List<String> handleConsoleOpenCommand() {
        Era2C7OpenGate.Decision d = openChapterOnMainThread();
        return List.of(LOG_PREFIX + " " + d.code() + " " + d.message());
    }

    private Era2C7OpenGate.Decision openChapterOnMainThread() {
        if (!Bukkit.isPrimaryThread()) {
            return Era2C7OpenGate.Decision.denied("NOT_MAIN_THREAD", "第 7 章开门仅允许在主线程执行。");
        }
        if (closed || runtimeFault) {
            return Era2C7OpenGate.Decision.denied("RUNTIME_FAULT", "第 7 章原生接线当前不可用，拒绝开门。");
        }
        if (ledger.frozenRules(Era2C7Models.CHAPTER_ID).isPresent()) {
            return Era2C7OpenGate.Decision.denied("ALREADY_OPEN", "第 7 章已冻结/开放，不重复开启。");
        }
        if (pendingC7Rules == null) {
            return Era2C7OpenGate.Decision.denied("C7_NOT_CONFIGURED", "第 7 章冻结规则尚未编译，拒绝开门。");
        }
        try {
            verifyConfiguredPriorSites();
        } catch (RuntimeException ex) {
            return Era2C7OpenGate.Decision.denied("PREREQ_SITE_MISMATCH",
                    "第 7 章站点夹具与 C4/C6 冻结站点不一致，拒绝开门：" + ex.getMessage());
        }
        boolean nativeDifficultyVerified = c4Support != null && c4Support.verifyC5PrerequisiteDifficulty();
        Era2C7OpenGate.OpenProof proof = new Era2C7OpenGate.OpenProof(
                true, qaAuthorized, nativeDifficultyVerified,
                ledger.currentEra(), ledger.currentDifficulty(),
                nativeDifficultyVerified ? "native difficulty profile verified (era=1,difficulty=1)"
                        : "native difficulty verification unavailable or mismatched",
                productionMode && authorized);
        Era2C7OpenGate.Decision decision = Era2C7OpenGate.tryOpen(ledger, pendingC7Rules, proof);
        plugin.getLogger().info(LOG_PREFIX + " open decision " + decision.code() + ": " + decision.message());
        if (!decision.opened()) return decision;
        try {
            Era2C7Engine eng = new Era2C7Engine(ledger, territory, medicalNativeAvailable, actorPolicy);
            verifyFixtureMatchesFrozen(eng);
            requireExpectedContentMode(eng.frozenC7().mode());
            cachePreferredVariants(eng);
            this.engine = eng;
            this.pendingC7Rules = null;
            if (c4Support == null || !c4Support.verifyC5PrerequisiteDifficulty()) {
                runtimeFault = true;
                syncRuntimeFlags();
                return Era2C7OpenGate.Decision.denied("NATIVE_DIFFICULTY_LOST",
                        "第 7 章已写入账本，但原生难度复核失败，原生写入已拒绝。");
            }
            activateRuntime();
            if (runtimeFault || !eventAccepting) {
                deactivateRuntime();
                return Era2C7OpenGate.Decision.denied("RUNTIME_INIT_FAILED",
                        "第 7 章已写入账本，但原生运行时激活失败，已拒绝写入。");
            }
        } catch (RuntimeException ex) {
            runtimeFault = true;
            deactivateRuntime();
            plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " C7 engine init failed after ledger open", ex);
            return Era2C7OpenGate.Decision.denied("ENGINE_INIT_FAILED",
                    "第 7 章已写入账本但运行时引擎初始化失败，需人工核对。");
        }
        return decision;
    }

    // ------------------------------------------------------------------ cached active flags / activation

    private void activateRuntime() {
        if (closed || runtimeFault) return;
        syncRuntimeFlags();
        if (!eventAccepting) return;
        resyncOnlineArrivals();
    }

    private void deactivateRuntime() {
        setFlagsFalse();
        closeMedicalBridge();
        closeNaturalGuard();
    }

    private void setFlagsFalse() {
        eventAccepting = false;
        visitGoalOpen = false;
        stationGoalOpen = false;
        signoffGoalOpen = false;
        hybridGoalOpen = false;
        optionalGoalOpen = false;
        medicalGoalOpen = false;
        combatTracking = false;
        eastCampWalkEpochMs.clear();
    }

    /**
     * Refreshes cached read-only goal flags. Called only on open, after real credited actions,
     * reconciliation or explicit Root refresh; never from a move/high-frequency tick loop.
     */
    private void syncRuntimeFlags() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        if (closed || runtimeFault) {
            setFlagsFalse();
            closeMedicalBridge();
            closeNaturalGuard();
            return;
        }
        try {
            Era2C7Engine eng = engine;
            boolean c7Open = ledger.isChapterOpen(Era2C7Models.CHAPTER_ID);
            boolean c6Done = ledger.isChapterCompleted(Era2C6Models.CHAPTER_ID);
            boolean c3Done = ledger.isChapterCompleted(3);
            boolean c3Open = ledger.isChapterOpen(3);
            boolean healthy = eng != null && authorized && c7Open && c6Done
                    && ledger.hasFrozenContentBinding(Era2C6Models.CHAPTER_ID)
                    && ledger.hasFrozenContentBinding(Era2C7Models.CHAPTER_ID)
                    && c4Support != null && c4Support.c5RuntimeHealthy()
                    && ledger.fault().isEmpty() && !ledger.isPaused();
            boolean visit = healthy && ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, Era2C7Models.GOAL_VISIT_EAST_CAMP_A);
            boolean station = healthy && ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, Era2C7Models.GOAL_VERIFY_MEDIC_STATION);
            boolean signoff = healthy && ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, Era2C7Models.GOAL_JOINT_SIGNOFF);
            boolean hybrid = healthy && ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, Era2C7Models.GOAL_JOINT_RESCUE_GROUP);
            boolean optional = healthy && ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, Era2C7Models.GOAL_OPT_VARIANT_SAMPLE);
            eventAccepting = healthy;
            visitGoalOpen = visit;
            stationGoalOpen = station;
            signoffGoalOpen = signoff;
            hybridGoalOpen = hybrid;
            optionalGoalOpen = optional;
            medicalGoalOpen = healthy && c7OwnsMedicalLane(c3Done, c3Open, c6Done, c7Open, hybrid, medicalNativeAvailable)
                    && isMedicalOperatorLive();
            combatTracking = hybrid || optional;
            if (!visit) eastCampWalkEpochMs.clear();
            if (medicalGoalOpen) {
                if(naturalGuard==null&&!naturalGuardFault){
                    try{naturalGuard=new SeasonC7NaturalInfectionGuard(plugin,this);}
                    catch(RuntimeException|LinkageError ex){naturalGuardFault=true;plugin.getLogger().warning(LOG_PREFIX+" natural infection proof unavailable; medical route fail-closed, clearance remains available: "+ex.getClass().getSimpleName());}
                }
                if (medicalBridge == null || medicalBridge.isClosed()) {
                    closeMedicalBridge();
                    medicalBridge = new SeasonC7MedicalBridge(plugin, this);
                }
            } else {
                closeMedicalBridge();
                closeNaturalGuard();
            }
        } catch (RuntimeException | LinkageError ex) {
            setFlagsFalse();
            closeMedicalBridge();
            closeNaturalGuard();
            runtimeFault = true;
            plugin.getLogger().log(Level.SEVERE, LOG_PREFIX + " C7 runtime flag refresh failed", ex);
        }
    }

    /** Explicit Root refresh hook after an external ledger transition (e.g. unpause/reconciliation). */
    void refreshRuntimeFlags() {
        if (closed) return;
        syncRuntimeFlags();
    }

    private void closeNaturalGuard(){
        SeasonC7NaturalInfectionGuard guard=naturalGuard;
        naturalGuard=null;
        if(guard!=null){
            if(medicalGuard==guard)medicalGuard=null;
            try{guard.close();}catch(RuntimeException ignored){}
        }
    }
    void confirmNaturalTreatment(Player p,MedicalUse before){
        if(naturalGuard!=null&&p!=null&&before!=null&&before.infectionObservable()&&before.infected()&&!before.selfHarmOrForcedInfection()){
            naturalGuard.confirmTreatment(p.getUniqueId(),before.remainingSeconds());
        }
    }
    void releaseNaturalTreatment(Player p,MedicalUse before){
        if(naturalGuard!=null&&p!=null&&before!=null&&before.infectionObservable()&&before.infected()&&!before.selfHarmOrForcedInfection()){
            naturalGuard.releaseUnconfirmedTreatment(p.getUniqueId(),before.remainingSeconds());
        }
    }
    private void closeMedicalBridge() {
        SeasonC7MedicalBridge bridge = medicalBridge;
        medicalBridge = null;
        if (bridge != null) {
            try {
                bridge.close();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void resyncOnlineArrivals() {
        Era2C7Engine eng = engine;
        if (eng == null) return;
        long now = System.currentTimeMillis();
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (!actorPolicy.allowsPlayerAction(online.getUniqueId(), online.isOp())) continue;
            Location loc = online.getLocation();
            if (loc.getWorld() == null) continue;
            eng.recordTeleportDestination(online.getUniqueId(), now,
                    loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ());
            eastCampWalkEpochMs.remove(online.getUniqueId());
        }
    }

    boolean acceptsC7MedicalEvents() {
        SeasonC7MedicalBridge bridge = medicalBridge;
        return !closed && !runtimeFault && eventAccepting && medicalGoalOpen
                && bridge != null && !bridge.isClosed();
    }

    Era2C7Engine engineOrNull() {
        return engine;
    }

    boolean isReadyForChapterSeven() {
        return !closed && !runtimeFault && authorized && engine != null && eventAccepting;
    }

    String primaryWorld() {
        return world;
    }

    // ------------------------------------------------------------------ central teleport / move / reconnect hooks

    /** Called from the single existing central PlayerTeleportEvent handler; never registers its own. */
    void handlePlayerTeleport(PlayerTeleportEvent event) {
        if (closed || runtimeFault || !visitGoalOpen || event == null || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (!actorPolicy.allowsPlayerAction(id, player.isOp())) return;
        Era2C7Engine eng = engine;
        if (eng == null) return;
        long now = System.currentTimeMillis();
        Location to = event.getTo();
        if (to != null && to.getWorld() != null) {
            eng.recordTeleportDestination(id, now, to.getWorld().getName(), to.getX(), to.getY(), to.getZ());
        } else {
            eng.recordTeleport(id, now);
        }
        eastCampWalkEpochMs.remove(id);
    }

    /**
     * Called from the single existing central PlayerMoveEvent handler. High-frequency path uses ONLY
     * cached flags and in-memory maps; it stops immediately when the visit goal is not open/closed.
     */
    void handlePlayerMove(PlayerMoveEvent event) {
        if (closed || runtimeFault || !visitGoalOpen || event == null || event instanceof PlayerTeleportEvent) return;
        Player player = event.getPlayer();
        if (player == null || !actorPolicy.allowsPlayerAction(player.getUniqueId(), player.isOp())) return;
        Era2C7Engine eng = engine;
        if (eng == null) return;
        Location to = event.getTo();
        if (to == null || to.getWorld() == null) return;
        UUID id = player.getUniqueId();
        String worldName = to.getWorld().getName();
        eng.clearTeleportArrivalIfOutside(id, worldName, to.getX(), to.getY(), to.getZ());
        eng.clearReconnectArrivalIfOutside(id, worldName, to.getX(), to.getY(), to.getZ());
        C7Site site = eng.eastCampSite();
        boolean inside = site != null && world.equals(worldName) && site.worldName().equals(worldName)
                && withinSite(to, site)
                && to.getWorld().isChunkLoaded(to.getBlockX() >> 4, to.getBlockZ() >> 4);
        if (inside) eastCampWalkEpochMs.put(id, System.currentTimeMillis());
        else eastCampWalkEpochMs.remove(id);
    }

    /** Called from the single existing central PlayerJoinEvent handler; reconnect landing is guarded. */
    void handlePlayerJoin(PlayerJoinEvent event) {
        if (closed || runtimeFault || !visitGoalOpen || event == null || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (!actorPolicy.allowsPlayerAction(id, player.isOp())) return;
        Era2C7Engine eng = engine;
        if (eng == null) return;
        Location loc = player.getLocation();
        if (loc.getWorld() == null) return;
        eng.recordReconnectDestination(id, System.currentTimeMillis(),
                loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ());
        eastCampWalkEpochMs.remove(id);
    }

    // ------------------------------------------------------------------ NPC interactions (brief / joint sign-off)

    /**
     * Called by Root from the single existing central FancyNpcs dispatch. Only the exact frozen medic id
     * reaches the engine. {@code npcUuid} MUST be the live NPC's actual stable UUID read from a
     * javap-verified FancyNpcs API; it is never defaulted from the fixture.
     */
    void handleNativeNpcInteract(Player player, boolean registeredInNpcManager, String npcName,
                                 String npcId, UUID npcUuid, Location npcLoc) {
        if (player == null || npcLoc == null || npcLoc.getWorld() == null) return;
        if (npcId == null || !medicNpcId.equals(npcId)) return; // same-name / other NPCs are ignored
        if (!closed) syncRuntimeFlags();
        if (!isReadyForChapterSeven()) {
            if (ledger.isChapterOpen(Era2C7Models.CHAPTER_ID)) {
                player.sendMessage(Component.text("第 7 章原生接线尚未就绪。", NamedTextColor.RED));
            }
            return;
        }
        if (!c7PlayerAllowed(player)) {
            player.sendMessage(Component.text("缺少第 7 章隔离 QA 操作权限，已拒绝。", NamedTextColor.RED));
            return;
        }
        Era2C7Engine eng = engine;
        if (eng == null) return;
        Location pLoc = player.getLocation();
        World pWorld = pLoc.getWorld();
        World npcWorld = npcLoc.getWorld();
        if (pWorld == null || npcWorld == null) return;
        if (!npcWorld.isChunkLoaded(npcLoc.getBlockX() >> 4, npcLoc.getBlockZ() >> 4)
                || !pWorld.isChunkLoaded(pLoc.getBlockX() >> 4, pLoc.getBlockZ() >> 4)) {
            player.sendMessage(Component.text("【第 7 章·战地医官】NPC 或玩家所在区块尚未加载，拒绝交互。",
                    NamedTextColor.YELLOW));
            return;
        }
        NpcInteraction npc = new NpcInteraction(
                registeredInNpcManager && service.isFancyNpcsHooked(),
                npcName, npcId, npcUuid, Era2C7Models.NPC_ROLE_MEDIC,
                npcLoc.getWorld().getName(), npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                pLoc.getX(), pLoc.getY(), pLoc.getZ());
        Era2C7OpenGate.OpenProof proof = nativeProof();
        if (signoffGoalOpen) {
            C7Site medicSite = eng.medicSite();
            boolean geometryOk = medicSite != null
                    && medicSite.worldName().equals(npcLoc.getWorld().getName())
                    && distSq(npcLoc.getX(), npcLoc.getY(), npcLoc.getZ(),
                            medicSite.x(), medicSite.y(), medicSite.z())
                            <= Era2C7Engine.NPC_PROXIMITY_RADIUS * Era2C7Engine.NPC_PROXIMITY_RADIUS
                    && distSq(pLoc.getX(), pLoc.getY(), pLoc.getZ(),
                            npcLoc.getX(), npcLoc.getY(), npcLoc.getZ())
                            <= Era2C7Engine.NPC_PROXIMITY_RADIUS * Era2C7Engine.NPC_PROXIMITY_RADIUS;
            SignoffSnapshot snapshot = geometryOk ? buildSignoffSnapshot(eng, player.getUniqueId()) : null;
            C7Result res = eng.onJointSignoff(player.getUniqueId(), npc, snapshot, proof);
            notifyC7Progress(player, res);
            return;
        }
        C7Result res = eng.onNpcInteract(player.getUniqueId(), npc, proof);
        notifyC7Progress(player, res);
    }

    // ------------------------------------------------------------------ stage 2 donations (existing gateway pattern)

    void handleDonateCommand(Player player, String[] args) {
        if (player == null) return;
        if (!closed) syncRuntimeFlags();
        if (!isReadyForChapterSeven()) {
            player.sendMessage(Component.text("第 7 章原生接线尚未就绪。", NamedTextColor.RED));
            return;
        }
        if (!c7PlayerAllowed(player)) {
            player.sendMessage(Component.text("缺少第 7 章隔离 QA 操作权限，已拒绝提交。", NamedTextColor.RED));
            return;
        }
        Era2C7Engine eng = engine;
        if (eng == null) return;
        if (args == null || args.length < 2 || args.length > 3) {
            player.sendMessage(Component.text("用法：/wq deliver <目标> [数量]（先执行 /wq next 查看可提交目标）。",
                    NamedTextColor.YELLOW));
            return;
        }
        Integer amount = null;
        if (args.length == 3) {
            try {
                amount = Integer.parseInt(args[2]);
            } catch (NumberFormatException ex) {
                player.sendMessage(Component.text("数量必须为正整数。", NamedTextColor.RED));
                return;
            }
        }
        C7Result res = eng.onDonate(player.getUniqueId(), args[1], amount,
                new BukkitDonationGateway(player), nativeProof());
        notifyC7Progress(player, res);
    }

    C7Result reconcilePendingDonation(String txId, boolean debited) {
        Era2C7Engine eng = engine;
        if (eng == null) return C7Result.denied("C7_NATIVE_NOT_READY", "第 7 章引擎不可用，拒绝核销捐献事务。");
        C7Result res = eng.reconcilePendingDonation(txId, debited);
        if (res != null && res.credited() && !closed) syncRuntimeFlags();
        return res;
    }

    // ------------------------------------------------------------------ verify / report commands (visit / station)

    void handleVerifyOrReportCommand(Player player, Location ignoredLoc, String selector, long now) {
        if (player == null) return;
        if (!closed) syncRuntimeFlags();
        if (!isReadyForChapterSeven()) {
            player.sendMessage(Component.text("第 7 章原生接线尚未就绪。", NamedTextColor.RED));
            return;
        }
        if (!c7PlayerAllowed(player)) {
            player.sendMessage(Component.text("缺少第 7 章隔离 QA 操作权限，已拒绝核验。", NamedTextColor.RED));
            return;
        }
        Era2C7Engine eng = engine;
        if (eng == null) return;
        String sel = selector == null ? "" : selector.trim().toLowerCase(Locale.ROOT);
        if (sel.equals("east") || sel.equals("east_camp") || sel.equals("east_camp_a")
                || sel.equals("camp_a") || sel.equals("landmark_p1_east_camp_a")
                || sel.equals(Era2C7Models.GOAL_VISIT_EAST_CAMP_A)) {
            handleEastCampVisit(eng, player, now);
            return;
        }
        if (sel.equals("station") || sel.equals("medic_station") || sel.equals("medical")
                || sel.equals("hub") || sel.equals("facility") || sel.equals(Era2C7Models.GOAL_VERIFY_MEDIC_STATION)) {
            handleMedicStationVerify(eng, player);
            return;
        }
        if (sel.equals("medic") || sel.equals("npc") || sel.equals("doctor")
                || sel.equals("signoff") || sel.equals("brief")) {
            player.sendMessage(Component.text("第 7 章战地医官任务/签收只接受真实 FancyNpcs 交互；请右键已登记的战地医官。",
                    NamedTextColor.RED));
            return;
        }
        if (sel.isEmpty()) {
            if (visitGoalOpen) {
                handleEastCampVisit(eng, player, now);
            } else if (stationGoalOpen) {
                handleMedicStationVerify(eng, player);
            } else {
                player.sendMessage(Component.text(
                        "第 7 章现场登记：/wq report east；战地医疗站核验：/wq verify station。",
                        NamedTextColor.YELLOW));
            }
            return;
        }
        player.sendMessage(Component.text("未知第 7 章核验目标：" + selector
                + "（可用 /wq report east、/wq verify station）。", NamedTextColor.YELLOW));
    }

    private void handleEastCampVisit(Era2C7Engine eng, Player player, long now) {
        Location loc = player.getLocation();
        World w = loc.getWorld();
        C7Site site = eng.eastCampSite();
        boolean loaded = false;
        if (w != null && site != null && site.worldName().equals(w.getName())) {
            int sx = (int) Math.floor(site.x());
            int sz = (int) Math.floor(site.z());
            loaded = w.isChunkLoaded(sx >> 4, sz >> 4)
                    && w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4);
        }
        UUID id = player.getUniqueId();
        boolean guarded = eng.isTeleportArrivalGuarded(id) || eng.isReconnectArrivalGuarded(id);
        boolean naturalWalk = eastCampWalkEpochMs.containsKey(id);
        long observed = now > 0L ? now : System.currentTimeMillis();
        SiteVisit visit = new SiteVisit(
                w == null ? "" : w.getName(),
                loc.getX(), loc.getY(), loc.getZ(),
                false, guarded, naturalWalk, loaded, observed);
        C7Result res = eng.onVisitEastCampA(id, visit, nativeProof());
        if (res.credited()) {
            eastCampWalkEpochMs.remove(id);
            notifyC7Progress(player, res);
        } else {
            player.sendMessage(Component.text("【第 7 章·东营地A】" + playerFacingMessage(res), NamedTextColor.YELLOW));
        }
    }

    private void handleMedicStationVerify(Era2C7Engine eng, Player player) {
        C7Site hub = eng.hubSite();
        Location loc = player.getLocation();
        World w = loc.getWorld();
        if (w == null || hub == null || !world.equals(w.getName()) || !hub.worldName().equals(w.getName())) {
            player.sendMessage(Component.text("【第 7 章·战地医疗站】当前世界与冻结枢纽站点不匹配。",
                    NamedTextColor.YELLOW));
            return;
        }
        double dx = loc.getX() - hub.x(), dy = loc.getY() - hub.y(), dz = loc.getZ() - hub.z();
        if (dx * dx + dy * dy + dz * dz > Era2C7Engine.HUB_ZONE_RADIUS * Era2C7Engine.HUB_ZONE_RADIUS) {
            player.sendMessage(Component.text("【第 7 章·战地医疗站】请靠近已登记枢纽（12 格内）再执行只读核验。",
                    NamedTextColor.YELLOW));
            return;
        }
        if (!w.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) {
            player.sendMessage(Component.text("【第 7 章·战地医疗站】玩家所在区块尚未加载，禁止强加载。",
                    NamedTextColor.YELLOW));
            return;
        }
        FacilitySnapshot snapshot = buildStationSnapshot(eng, player.getUniqueId());
        if (snapshot == null) {
            player.sendMessage(Component.text(
                    "【第 7 章·战地医疗站】只读核验未取得合法公共区或本人同权属范围快照，拒绝核验。",
                    NamedTextColor.YELLOW));
            return;
        }
        C7Result res = eng.onVerifyMedicStation(player.getUniqueId(), snapshot, nativeProof());
        notifyC7Progress(player, res);
    }

    // ------------------------------------------------------------------ stage 4 real read-only station snapshot

    private FacilitySnapshot buildStationSnapshot(Era2C7Engine eng, UUID playerId) {
        if (eng == null || playerId == null || closed || runtimeFault || !Bukkit.isPrimaryThread()) return null;
        C7Site hub = eng.hubSite();
        if (hub == null || !world.equals(hub.worldName())) return null;
        World w = Bukkit.getWorld(world);
        if (w == null) return null;
        int cx = (int) Math.floor(hub.x());
        int cy = (int) Math.floor(hub.y());
        int cz = (int) Math.floor(hub.z());
        if (cy < w.getMinHeight() || cy >= w.getMaxHeight()) return null;
        FacilityScope scope = resolveScope(playerId, cx, cy, cz);
        if (scope == null) return null;
        List<FacilityBlock> blocks = scanStationBlocks(w, eng, scope, playerId);
        return new FacilitySnapshot(world, Era2C7Models.HUB_SITE_ID, scope, blocks);
    }

    private SignoffSnapshot buildSignoffSnapshot(Era2C7Engine eng, UUID playerId) {
        if (eng == null || playerId == null || closed || runtimeFault || !Bukkit.isPrimaryThread()) return null;
        C7Site medic = eng.medicSite();
        if (medic == null || !world.equals(medic.worldName())) return null;
        World w = Bukkit.getWorld(world);
        if (w == null) return null;
        int mx = (int) Math.floor(medic.x());
        int mz = (int) Math.floor(medic.z());
        if (!w.isChunkLoaded(mx >> 4, mz >> 4)) return null; // never force-loads
        FacilitySnapshot facility = buildStationSnapshot(eng, playerId);
        if (facility == null) return null;
        return new SignoffSnapshot(world, facility);
    }

    /**
     * Loaded-only, small-radius read-only scan for the four vanilla station blocks. Never force-loads,
     * never places/breaks a block and rejects any Slimefun/BlockStorage-backed copier as an impersonation.
     */
    private List<FacilityBlock> scanStationBlocks(World w, Era2C7Engine eng, FacilityScope scope, UUID playerId) {
        List<FacilityBlock> out = new ArrayList<>();
        C7Site hub = eng.hubSite();
        if (w == null || hub == null || scope == null) return List.copyOf(out);
        int cx = (int) Math.floor(hub.x());
        int cy = (int) Math.floor(hub.y());
        int cz = (int) Math.floor(hub.z());
        try {
            for (int dx = -STATION_SCAN_RADIUS; dx <= STATION_SCAN_RADIUS; dx++) {
                int bx = cx + dx;
                for (int dz = -STATION_SCAN_RADIUS; dz <= STATION_SCAN_RADIUS; dz++) {
                    if ((long) dx * dx + (long) dz * dz > (long) STATION_SCAN_RADIUS * STATION_SCAN_RADIUS) continue;
                    int bz = cz + dz;
                    if (!w.isChunkLoaded(bx >> 4, bz >> 4)) continue; // never force-loads
                    for (int dy = STATION_SCAN_DY_MIN; dy <= STATION_SCAN_DY_MAX; dy++) {
                        if (out.size() >= MAX_STATION_SCAN_RESULTS) return List.copyOf(out);
                        int by = cy + dy;
                        if (by < w.getMinHeight() || by >= w.getMaxHeight()) continue;
                        if (!withinHubZone(hub, world, bx, by, bz)) continue;
                        if (!matchesScope(scope, bx, by, bz, playerId)) continue;
                        Block block = w.getBlockAt(bx, by, bz);
                        Material material = block.getType();
                        if (!isStationMaterial(material)) continue;
                        if (isSlimefunBlock(block)) continue; // reject SF/custom block-storage impersonation
                        out.add(new FacilityBlock(material.name(), bx, by, bz));
                    }
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            return List.of(); // fail closed; no guessed credit
        }
        return List.copyOf(out);
    }

    private boolean isSlimefunBlock(Block block) {
        if (block == null) return true;
        try {
            if (!plugin.getServer().getPluginManager().isPluginEnabled("Slimefun")) return true;
            if (StorageCacheUtils.isBlockPendingRemove(block)) return true;
            var ctrl=Slimefun.getDatabaseManager().getBlockDataController();
            var chunk=ctrl.getChunkDataFromCache(block.getLocation());
            if(chunk==null||!chunk.isDataLoaded())return true;
            return StorageCacheUtils.getBlock(block.getLocation())!=null;
        } catch (RuntimeException | LinkageError ex) {
            return true; // unknown custom-block state is treated as unsafe, never as vanilla
        }
    }

    static boolean isAllowedStationBlockId(String blockId) {
        String id = blockId == null ? "" : blockId.trim().toUpperCase(Locale.ROOT);
        return Era2C7Models.validVanillaToken(id) && Era2C7Models.STATION_COMPONENTS.containsKey(id);
    }

    private static boolean isStationMaterial(Material material) {
        return material != null && isAllowedStationBlockId(material.name());
    }

    private FacilityScope resolveScope(UUID playerId, int x, int y, int z) {
        if (playerId == null) return null;
        FacilityScope actual = territory.claimScopeAt(world, x, y, z, playerId);
        if (actual == null) return null;
        if (actual.kind() == ScopeKind.UNCLAIMED) return FacilityScope.publicZone(Era2C7Models.HUB_SITE_ID);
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

    private static boolean withinHubZone(C7Site hub, String worldName, int x, int y, int z) {
        if (hub == null || worldName == null || !hub.worldName().equals(worldName)) return false;
        double dx = (x + 0.5) - hub.x();
        double dy = y - hub.y();
        double dz = (z + 0.5) - hub.z();
        return dx * dx + dy * dy + dz * dz <= Era2C7Engine.HUB_ZONE_RADIUS * Era2C7Engine.HUB_ZONE_RADIUS;
    }

    private static boolean withinSite(Location loc, C7Site site) {
        if (loc == null || loc.getWorld() == null || site == null) return false;
        if (!site.worldName().equals(loc.getWorld().getName())) return false;
        double dx = loc.getX() - site.x(), dy = loc.getY() - site.y(), dz = loc.getZ() - site.z();
        return dx * dx + dy * dy + dz * dz <= Era2C7Engine.SITE_VISIT_RADIUS * Era2C7Engine.SITE_VISIT_RADIUS;
    }

    // ------------------------------------------------------------------ combat (existing central tracker)

    /**
     * Root keeps the existing central tracker switching a damage listener when this returns true; C7
     * registers NO second EntityDamage/EntityDeath listener. Uses cached goal flags only.
     */
    boolean wantsCombatTracking(String worldName) {
        return !closed && !runtimeFault && combatTracking && world.equals(worldName);
    }

    /**
     * Pure evidence builder from the central tracker's already-verified damage attribution. Returns null
     * for unmanaged/turned/defense-event/automated/non-direct/low-damage kills so no ambiguous event
     * reaches the ledger. Natural managed zombie kills get a deterministic victim-UUID receipt.
     */
    static CombatKill combatKillEvidence(
            UUID victimId, String worldName, String zombieVariant,
            boolean managedZombie, boolean defenseEventMob, boolean turnedZombie,
            String lastDamageCause, double killerDamage, double totalEligiblePlayerDamage,
            double maxHealth, long lastDamageEpochMs, long nowEpochMs) {
        if (victimId == null) return null;
        String world = worldName == null ? "" : worldName.trim();
        if (world.isEmpty() || world.length() > 64) return null;
        if (!managedZombie || turnedZombie || defenseEventMob) return null;
        if (!(killerDamage > 0.0) || !(totalEligiblePlayerDamage > 0.0) || !(maxHealth > 0.0)) return null;
        if (totalEligiblePlayerDamage < maxHealth * 0.5) return null;
        if (lastDamageEpochMs <= 0L || nowEpochMs <= 0L || lastDamageEpochMs > nowEpochMs) return null;
        if (nowEpochMs - lastDamageEpochMs > Era2C7Engine.COMBAT_RECENCY_TTL_MS) return null;
        String cause = lastDamageCause == null ? "NONE" : lastDamageCause.trim().toUpperCase(Locale.ROOT);
        if (!Era1C1Engine.DIRECT_PLAYER_KILL_CAUSES.contains(cause)) return null;
        int basisPoints = playerDamageBasisPoints(killerDamage, totalEligiblePlayerDamage);
        if (basisPoints < Era2C7Engine.MIN_COMBAT_DAMAGE_BASIS_POINTS) return null;
        String variant = zombieVariant == null ? "" : zombieVariant.trim().toUpperCase(Locale.ROOT);
        return new CombatKill("mob-" + victimId, world, "ZOMBIE", variant, cause,
                lastDamageEpochMs, basisPoints, KillOrigin.NATURAL, true, false, nowEpochMs);
    }

    static int playerDamageBasisPoints(double killerDamage, double totalEligiblePlayerDamage) {
        if (!(killerDamage > 0.0) || !(totalEligiblePlayerDamage > 0.0)) return 0;
        long bps = Math.round(killerDamage * 10_000.0 / totalEligiblePlayerDamage);
        return (int) Math.max(0L, Math.min(10_000L, bps));
    }

    /**
     * Called by Root from the single existing central zombie-death handler when {@link #wantsCombatTracking}
     * was true; all values come from the central tracker, never a second listener or guessed operator.
     * Hybrid rescue/clear has priority while open; otherwise an optional preferred-variant sample is tried.
     */
    void handleNativeZombieDeath(
            Player killer, UUID victimId, String worldName, Location victimLocation, String zombieVariant,
            boolean managedZombie, boolean defenseEventMob, boolean turnedZombie,
            String lastDamageCause, double killerDamage, double totalEligiblePlayerDamage,
            double maxHealth, long lastDamageEpochMs, long nowEpochMs) {
        if (closed || runtimeFault || killer == null || victimId == null) return;
        if (!isReadyForChapterSeven() || !c7PlayerAllowed(killer)) return;
        if (!world.equals(worldName) || !combatTracking) return;
        CombatKill evidence = combatKillEvidence(victimId, worldName, zombieVariant,
                managedZombie, defenseEventMob, turnedZombie, lastDamageCause,
                killerDamage, totalEligiblePlayerDamage, maxHealth, lastDamageEpochMs, nowEpochMs);
        if (evidence == null) return;
        Era2C7Engine eng = engine;
        if (eng == null) return;
        if (hybridGoalOpen) {
            if(victimLocation==null||victimLocation.getWorld()==null||!world.equals(victimLocation.getWorld().getName())
              ||!ChapterFieldPolicy.c7(victimLocation.getX(),victimLocation.getZ(),eastCampCoord[0],eastCampCoord[2]))return;
            C7Result res = eng.onHybridKill(killer.getUniqueId(), evidence, nativeProof());
            if (res.credited()) notifyC7Progress(killer, res);
            return;
        }
        if (optionalGoalOpen && preferredVariants.contains(evidence.zombieVariant())) {
            C7Result res = eng.onOptionalVariantKill(killer.getUniqueId(), evidence, nativeProof());
            if (res.credited()) notifyC7Progress(killer, res);
        }
    }

    // ------------------------------------------------------------------ medical native operator helpers

    private boolean isMedicalOperatorLive() {
        if (xa == null || !xa.isEnabled()) return false;
        try {
            return xa.getInfectionManager() != null;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /** C7 owns the medical lane only after C3 completed and is closed; never duplicate C3 attribution. */
    static boolean c7OwnsMedicalLane(boolean c3Completed, boolean c3Open, boolean c6Completed,
                                     boolean c7Open, boolean hybridGoalOpen, boolean medicalNativeAvailable) {
        return c3Completed && !c3Open && c6Completed && c7Open && hybridGoalOpen && medicalNativeAvailable;
    }

    /**
     * Pure evidence builder: a real infected medicine use is marked self-harm/forced-infection excluded
     * unless the auditable guard attests legitimacy. Unobservable or non-infected states are not marked
     * as self-harm (the engine will keep unobservable pending and reject healthy empty-use attempts).
     */
    static MedicalUse medicalUseEvidence(String medicineId, int handAmount, boolean infected,
                                         long remainingSeconds, boolean infectionObservable,
                                         boolean legitimateTreatment) {
        String id = medicineId == null ? "" : medicineId.trim();
        boolean selfHarm = infectionObservable && infected && !legitimateTreatment;
        return new MedicalUse(id, handAmount, infected, remainingSeconds, infectionObservable, selfHarm);
    }

    /**
     * Root-injected auditable attestation. Until bound, infected medicine uses are explicitly excluded;
     * the kill lane remains fully available and no progress is fabricated.
     */
    void bindMedicalLegitimacyGuard(MedicalLegitimacyGuard guard) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        if (closed) throw new IllegalStateException("C7 runtime closed");
        Objects.requireNonNull(guard, "guard");
        if (medicalGuard != null) throw new IllegalStateException("C7 medical legitimacy guard already bound");
        this.medicalGuard = guard;
    }

    boolean isMedicalActorEligible(Player player) {
        return !closed && !runtimeFault && authorized
                && player != null && player.isOnline() && !player.isDead()
                && player.getGameMode() == GameMode.SURVIVAL && !player.isOp()
                && actorPolicy.allowsPlayerAction(player.getUniqueId(), player.isOp())
                && (!productionMode || (player.getWorld() != null && world.equals(player.getWorld().getName())
                    && player.hasPermission("wasteland.era2.c7")));
    }

    String medicineIdOf(ItemStack stack) {
        if (stack == null || stack.getType() == Material.AIR || !stack.hasItemMeta()) return null;
        String id;
        try {
            id = stack.getItemMeta().getPersistentDataContainer().get(medicineKey, PersistentDataType.STRING);
        } catch (RuntimeException ex) {
            return null;
        }
        return (id == null || id.isBlank()) ? null : id.trim();
    }

    private Integer medicineCountInSlot(Player player, int heldSlot, String medicineId) {
        ItemStack slot = player.getInventory().getItem(heldSlot);
        if (slot == null || slot.getType() == Material.AIR) return 0;
        String id = medicineIdOf(slot);
        if (id != null) return medicineId.equals(id) ? Math.max(0, slot.getAmount()) : null;
        if (slot.getType() == Material.GLASS_BOTTLE && "z_antidote".equals(medicineId)) return 0;
        return null;
    }

    MedicalUse snapshotMedicalUseBefore(Player player, int heldSlot, String medicineId) {
        Integer amount = medicineCountInSlot(player, heldSlot, medicineId);
        if (amount == null) return null;
        if (xa == null || !xa.isEnabled()) return MedicalUse.unobservable(medicineId, amount);
        try {
            var im = xa.getInfectionManager();
            if (im == null) return MedicalUse.unobservable(medicineId, amount);
            boolean infected = im.isInfected(player.getUniqueId());
            long remaining = Math.max(0L, im.getRemainingSeconds(player.getUniqueId()));
            boolean legitimate = !infected || isLegitimateTreatment(player, medicineId, true, remaining);
            return medicalUseEvidence(medicineId, amount, infected, remaining, true, legitimate);
        } catch (RuntimeException | LinkageError ex) {
            return MedicalUse.unobservable(medicineId, amount);
        }
    }

    MedicalUse snapshotMedicalUseAfter(Player player, int heldSlot, String medicineId) {
        Integer amount = medicineCountInSlot(player, heldSlot, medicineId);
        if (amount == null) return null;
        if (xa == null || !xa.isEnabled()) return MedicalUse.unobservable(medicineId, amount);
        try {
            var im = xa.getInfectionManager();
            if (im == null) return MedicalUse.unobservable(medicineId, amount);
            boolean infected = im.isInfected(player.getUniqueId());
            long remaining = Math.max(0L, im.getRemainingSeconds(player.getUniqueId()));
            return medicalUseEvidence(medicineId, amount, infected, remaining, true, true);
        } catch (RuntimeException | LinkageError ex) {
            return MedicalUse.unobservable(medicineId, amount);
        }
    }

    private boolean isLegitimateTreatment(Player player, String medicineId, boolean infectedBefore,
                                          long remainingSecondsBefore) {
        MedicalLegitimacyGuard guard = medicalGuard;
        if (guard == null) return false;
        try {
            return guard.isLegitimateTreatment(player, medicineId, infectedBefore, remainingSecondsBefore);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    void sendMedicalDenial(Player player, C7Result denial) {
        if (player == null || denial == null) return;
        String code = denial.code() == null ? "" : denial.code();
        if (code.equals("NOT_INFECTED_NO_EFFECT") || code.equals("STAGE_NOT_OPEN")
                || code.equals("ALREADY_CREDITED") || code.equals("DUPLICATE_EVENT")
                || code.equals("CHAPTER_NOT_OPEN")) {
            return;
        }
        if ("SELF_HARM_EXCLUDED".equals(code) && medicalGuard == null) {
            sendMedicalMessage(player,
                    "尚未绑定合法治疗校验，本次医疗不计分；可通过合格清障击杀推进联合目标。");
            return;
        }
        sendMedicalMessage(player, playerFacingMessage(denial));
    }

    void sendMedicalMessage(Player player, String message) {
        if (player == null || !player.isOnline()) return;
        player.sendMessage(Component.text("【第 7 章·战地医疗】" + (message == null ? "" : message),
                NamedTextColor.YELLOW));
    }

    C7Result reconcilePendingMedical(String txId, boolean verifiedEffectiveUse) {
        Era2C7Engine eng = engine;
        if (eng == null) return C7Result.denied("C7_NATIVE_NOT_READY", "第 7 章引擎不可用，拒绝核销医疗事务。");
        C7Result res = eng.reconcilePendingMedical(txId, verifiedEffectiveUse);
        if (res != null && res.credited() && !closed) syncRuntimeFlags();
        return res;
    }

    /** Console audited reconciliation: wq season resolve-medical <txId> effective|ineffective. */
    List<String> handleConsoleResolveMedical(String[] args) {
        if (args == null || args.length != 4
                || !Set.of("effective", "ineffective").contains(args[3].toLowerCase(Locale.ROOT))) {
            return List.of(LOG_PREFIX + " 用法：wq season resolve-medical <txId> effective|ineffective");
        }
        String txId = args[2];
        boolean effective = "effective".equalsIgnoreCase(args[3]);
        C7Result res = reconcilePendingMedical(txId, effective);
        if (res == null) return List.of(LOG_PREFIX + " 医疗核销无结果，需人工核对。");
        if (!res.credited()) {
            return List.of(LOG_PREFIX + " 拒绝核销（" + res.code() + "）：" + res.message());
        }
        return List.of(LOG_PREFIX + " " + res.message()
                + " c7Done=" + ledger.isChapterCompleted(Era2C7Models.CHAPTER_ID));
    }

    // ------------------------------------------------------------------ cached flag refresh for external ledger changes

    private boolean c7PlayerAllowed(Player player) {
        return !closed && !runtimeFault && authorized && c4Support != null && c4Support.c5RuntimeHealthy()
                && isMedicalActorEligible(player);
    }

    private Era2C7OpenGate.OpenProof nativeProof() {
        boolean nativeVerified = false;
        int era = -1;
        int difficulty = -1;
        try {
            era = ledger.currentEra();
            difficulty = ledger.currentDifficulty();
            nativeVerified = !closed && !runtimeFault && c4Support != null
                    && c4Support.verifyC5PrerequisiteDifficulty();
        } catch (RuntimeException ex) {
            nativeVerified = false;
        }
        return new Era2C7OpenGate.OpenProof(
                Bukkit.isPrimaryThread(), qaAuthorized, nativeVerified, era, difficulty,
                nativeVerified ? "native difficulty profile verified (era=1,difficulty=1)"
                        : "native difficulty verification unavailable or mismatched",
                productionMode && authorized);
    }

    Era2C7OpenGate.OpenProof nativeProofForMedical() {
        return nativeProof();
    }

    // ------------------------------------------------------------------ UI / progression messages

    /** Returns true when C7 owns the view (open or completed); false lets Root fall back to earlier chapters. */
    boolean sendNextViewIfCurrent(Player player) {
        if (player == null) return false;
        if (ledger.isChapterCompleted(Era2C7Models.CHAPTER_ID)) {
            player.sendMessage(Component.text("【第 7 章·工匠与医疗队】", NamedTextColor.GOLD)
                    .append(Component.text(" 已全部完成！后续章节暂未开放，奖励保持未激活。", NamedTextColor.GREEN)));
            return true;
        }
        Era2C7Engine eng = engine;
        if (eng == null || !ledger.isChapterOpen(Era2C7Models.CHAPTER_ID)) return false;
        if (!isReadyForChapterSeven()) {
            player.sendMessage(Component.text("第 7 章原生接线尚未就绪。", NamedTextColor.YELLOW));
            return true;
        }
        int stage = ledger.currentActiveStage(Era2C7Models.CHAPTER_ID);
        player.sendMessage(Component.text("【第 7 章·工匠与医疗队】", NamedTextColor.GOLD)
                .append(Component.text(" 当前阶段 " + stage + "/4", NamedTextColor.WHITE)));
        for (C7Goal g : eng.currentlyOpenC7Goals()) {
            int cur = ledger.goalCount(Era2C7Models.CHAPTER_ID, g.goalId());
            Component line = Component.text("  • ", NamedTextColor.GOLD)
                    .append(Component.text(Era2C7Engine.goalDisplayName(g.goalId()),
                            g.mandatory() ? NamedTextColor.WHITE : NamedTextColor.AQUA))
                    .append(Component.text(" (" + cur + "/" + g.target() + ") ", NamedTextColor.GREEN));
            switch (g.operationKind()) {
                case DELIVER -> {
                    String alias = Era2C7Engine.shortDonateAlias(g.goalId());
                    String cmd = "/wq deliver " + alias;
                    line = line.append(Component.text("需 ", NamedTextColor.GRAY))
                            .append(Component.translatable(NativeEra1C1Service.vanillaTranslationKey(g.itemMaterial()),
                                    NamedTextColor.YELLOW))
                            .append(Component.text(" ", NamedTextColor.GRAY))
                            .append(Component.text("[提交]", NamedTextColor.GREEN)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd,
                                            NamedTextColor.YELLOW))));
                }
                case FIELD_NODE_VISIT -> {
                    C7Site site = eng.eastCampSite();
                    String coord = site == null ? ""
                            : "(" + (int) Math.floor(site.x()) + "," + (int) Math.floor(site.y()) + ","
                            + (int) Math.floor(site.z()) + ")";
                    line = line.append(Component.text("自然步行抵达既有P1东营地A" + coord + " ",
                                    NamedTextColor.GRAY))
                            .append(Component.text("[现场登记]", NamedTextColor.AQUA)
                                    .clickEvent(ClickEvent.runCommand("/wq report east"))
                                    .hoverEvent(HoverEvent.showText(Component.text(
                                            "步行抵达后点击登记；坐标券、传送或重连落点无效", NamedTextColor.YELLOW))));
                }
                case FACILITY_VERIFY -> line = line
                        .append(Component.text("同一现场范围需 木桶+工作台+熔炉+白色床（四种原版方块，只读小扫描） ",
                                NamedTextColor.GRAY))
                        .append(Component.text("[现场核验]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/wq verify station"))
                                .hoverEvent(HoverEvent.showText(Component.text(
                                        "靠近已登记枢纽只读核验已加载区块；不强加载、不放块、不接受SF假冒",
                                        NamedTextColor.YELLOW))));
                case ADAPTER_ONE_OF_GROUP -> line = line.append(Component.text(
                        medicalNativeAvailable
                                ? "真实医疗×16（最多3次，需合法治疗）或 合格托管僵尸清障×3（最多16次），合计48"
                                : "真实医疗原生算子未就绪（医疗轨阻塞）；可由 合格托管僵尸清障×3（最多16次）完成48",
                        NamedTextColor.GRAY));
                case NPC_INTERACT -> {
                    boolean signoff = Era2C7Models.GOAL_JOINT_SIGNOFF.equals(g.goalId());
                    line = line.append(Component.text(signoff
                            ? "完成全部前置后右键同一名战地医官联合签收（再次核验医疗站仍在）"
                            : "右键已登记的战地医官领取工匠医疗联合任务", NamedTextColor.GRAY));
                }
                case VALID_COMBAT_KILL -> line = line.append(Component.text(
                        "【可选】回收护士/喷吐者/霜冻变种样本（不要求血月，不阻塞主线）", NamedTextColor.GRAY));
            }
            player.sendMessage(line);
        }
        // Never expose internal transaction ids / UUIDs in player-facing text.
        if (ledger.pendingDonationTx().isPresent()) {
            player.sendMessage(Component.text("  ⚠ 存在待核对捐献事务，等待管理员核对。", NamedTextColor.RED));
        }
        if (ledger.pendingHybridMedicalTx().isPresent()) {
            player.sendMessage(Component.text("  ⚠ 存在待核对医疗事务，等待管理员核对。", NamedTextColor.RED));
        }
        return true;
    }

    List<String> tabCompleteDonateGoals(String prefix) {
        String pfx = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        Era2C7Engine eng = engine;
        if (eng == null || !isReadyForChapterSeven()) return List.of();
        List<String> out = new ArrayList<>();
        for (C7Goal g : eng.currentlyOpenC7Goals()) {
            if (g.operationKind() != GoalOperation.DELIVER) continue;
            String alias = Era2C7Engine.shortDonateAlias(g.goalId());
            if (alias.startsWith(pfx)) out.add(alias);
        }
        return List.copyOf(out);
    }

    List<String> tabCompleteReportNodes() {
        return visitGoalOpen ? List.of("east") : List.of();
    }

    List<String> tabCompleteVerifyNodes() {
        return stationGoalOpen ? List.of("station") : List.of();
    }

    void notifyC7Progress(Player player, C7Result res) {
        if (res == null) return;
        if (res.credited()) syncRuntimeFlags();
        if (res.credited()) {
            if (player != null && plugin instanceof WastelandProgression wp) wp.refreshLandAfterContribution(player);
            if (player != null && player.isOnline()) {
                String suffix = res.delta() > 0 ? " (" + res.newCount() + "/" + res.target() + ")" : "";
                player.sendMessage(Component.text("【第 7 章进度】", NamedTextColor.GREEN)
                        .append(Component.text(playerFacingMessage(res) + suffix, NamedTextColor.WHITE)));
            }
            if (res.chapterCompleted()) broadcastC7Completed();
        } else if (player != null && player.isOnline()) {
            player.sendMessage(Component.text("【第 7 章】" + playerFacingMessage(res), NamedTextColor.YELLOW));
        }
    }

    private void broadcastC7Completed() {
        // No reward; C8 may be opened ONLY through the existing production completion gate (single transfer).
        boolean next = plugin instanceof WastelandProgression wp && wp.tryOpenC8AfterC7();
        Bukkit.broadcast(Component.text("【世界主线】", NamedTextColor.GOLD)
                .append(Component.text("第 7 章「工匠与医疗队」已完成！"
                        + (next ? "第 8 章已开放。" : "后续章节暂未开放。")
                        + "奖励保持未激活。", NamedTextColor.GREEN)));
    }

    /** Player-facing text never exposes internal UUIDs / transaction ids / implementation codes. */
    static String playerFacingMessage(C7Result res) {
        if (res == null) return "";
        String code = res.code() == null ? "" : res.code();
        if (code.equals("UNCERTAIN_PENDING") || code.equals("COMMIT_FAILED")
                || code.equals("LEDGER_FAULT") || code.equals("RESOLVE_FAILED")) {
            return "交付暂未确认，已保留待管理员核对，请勿重复提交。";
        }
        if (code.equals(Era2C7Engine.CODE_MEDICAL_UNOBSERVABLE_PENDING)
                || code.equals(Era2C7Engine.CODE_MEDICAL_DIFF_UNCERTAIN_PENDING)) {
            return "药品使用结果暂无法确认，已保留待管理员核对（未计分），请勿重复使用。";
        }
        String msg = res.message() == null ? "" : res.message();
        msg = msg.replaceAll("c7-don-[A-Za-z0-9-]+", "待核对事务")
                .replaceAll("c7-med-[A-Za-z0-9-]+", "待核对事务")
                .replaceAll("c7:hybrid:[A-Za-z0-9_.:-]+", "待核对事务")
                .replaceAll("c7:donate:[A-Za-z0-9_.:-]+", "待核对事务")
                .replaceAll(UUID_REGEX, "待核对事务");
        return msg;
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2, dy = y1 - y2, dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }

    // ------------------------------------------------------------------ Bukkit inventory / territory adapters

    /** Same safe two-phase plain-material adapter as existing C5/C6 runtime (no custom metadata). */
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

    private static final class C7LandClaimTerritoryPolicy implements TerritoryPolicy {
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
        engine = null;
        pendingC7Rules = null;
        preferredVariants = Set.of();
    }
}
