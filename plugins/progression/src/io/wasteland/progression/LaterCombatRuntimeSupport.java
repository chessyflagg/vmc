package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionSpawnBudget;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.era3.Era3C9RecipePolicy;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.later.LaterChapterEngine;
import io.wasteland.progression.later.LaterChapterEngine.DefenseOutcome;
import io.wasteland.progression.later.LaterChapterEngine.LaterResult;
import io.wasteland.progression.later.LaterChapterModels;
import io.wasteland.progression.later.LaterChapterModels.LaterGoal;
import io.wasteland.progression.later.LaterChapterModels.LaterSite;
import io.wasteland.progression.later.LaterCombatPolicy;
import io.wasteland.progression.later.LaterEvidence.EliteContributionAuthority;
import io.wasteland.progression.later.LaterEvidence.EliteContributionReceipt;
import io.wasteland.progression.later.LaterOpenGate.OpenProof;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonDefensePolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonDefenseReceiptPort;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Isolated Root-runtime composition for the later-chapter shared combat layer (C11/C15/C16
 * controlled elite/miniboss and C13/C16 controlled defense).
 *
 * <p>It creates NOTHING new in terms of ledger, event framework, lease or region services: defense
 * reuses {@link SeasonDefenseRuntime#tryStartLater} (same {@code DefenseEvent} / single
 * {@link RegionSpawnBudget} lease / QA gate) and elite reuses {@link LaterEliteEvent} which uses the
 * same single lease. Both credit ONLY through the existing {@link SeasonLedger} atomic shared
 * target=1 path via the existing pure {@link LaterChapterEngine} defense/elite methods. The shared
 * regions/spawn/difficulty/transition objects are the exact singleton objects from the C4/C8 shared
 * runtime ({@link SeasonC8SharedRuntime}); this class never opens any chapter, never auto-advances an
 * era, never writes P1/RegionLedger state and never adds a daily reward pool.
 *
 * <p>ROOT integration is intentionally explicit (this candidate does not edit the composition root
 * to avoid conflicting with parallel network/grid work):
 * <ul>
 *   <li>QA constructor requires {@link SeasonPluginGate#isQaLaterCombatNativeAuthorized}; production
 *       constructor requires the open production activation context and separate default-off gates.
 *       Both reuse the same C8 shared runtime on the main thread;</li>
 *   <li>route {@code /wq defense ...} to {@link #defenseCommand} when {@link #hasOpenLaterDefenseGoal()};</li>
 *   <li>route a new {@code /wq later-elite <status|start|join|leave|cancel> [goalId]} to
 *       {@link #eliteCommand} / {@link #eliteComplete};</li>
 *   <li>call {@link #close()} on plugin disable.</li>
 * </ul>
 */
final class LaterCombatRuntimeSupport implements AutoCloseable {
    static final String LOG_PREFIX = "[P3-Later-Combat]";
    static final String CONFIG_FLAG = "qa-era3-later-combat-native";

    private final JavaPlugin plugin;
    private final SeasonLedger ledger;
    private final String world;
    private final SeasonC8SharedRuntime shared;
    private final boolean qaAuthorized;
    private final io.wasteland.progression.season.SeasonActivationContext activation;
    private final boolean production;
    private final SeasonActorPolicy actorPolicy;
    private final Map<Integer, LaterChapterEngine> engines = new HashMap<>();
    private final EliteContributionAuthority eliteAuthority = this::verifyEliteAuthority;

    private Map<String,String> physicalRegions=Map.of();
    void bindPhysicalRegions(Map<String,String> map) {
        if(!Bukkit.isPrimaryThread()||!physicalRegions.isEmpty()||map==null||map.isEmpty())
            throw new IllegalStateException("invalid physical region map binding");
        for(var e:map.entrySet())if(e.getKey()==null||e.getValue()==null||!e.getValue().matches("[a-z0-9_]{1,48}"))
            throw new IllegalArgumentException("invalid physical region id");
        physicalRegions=Map.copyOf(map);
    }
    private String physicalRegion(String logical) {
        String actual=physicalRegions.get(logical);
        return actual!=null?actual:production?"":logical;
    }
    private BukkitTask tickTask;
    private volatile boolean closed;
    private volatile boolean runtimeFault;
    private SeasonDefenseRuntime laterDefense;
    private Era1C4Engine.DefenseReceiptAuthority defenseAuthority;
    private LaterCombatPolicy.DefenseTarget defenseTarget;
    private String defenseAttemptKey = "";
    private String defenseBlockedReason = "";

    private LaterEliteEvent activeElite;
    private String activeEliteGoal = "";
    private EliteContributionReceipt inFlightEliteReceipt;
    private long eliteRetryAt;
    private String eliteBlockedReason = "";

    LaterCombatRuntimeSupport(JavaPlugin plugin, SeasonLedger ledger, String world,
                              SeasonC8SharedRuntime shared, boolean qaAuthorized) {
        this(plugin, ledger, world, shared, qaAuthorized, SeasonActorPolicy.qaOnly());
    }

    LaterCombatRuntimeSupport(JavaPlugin plugin, SeasonLedger ledger, String world,
                              SeasonC8SharedRuntime shared, boolean qaAuthorized,
                              SeasonActorPolicy actorPolicy) {
        this(plugin, ledger, world, shared, qaAuthorized, actorPolicy, null);
    }

    LaterCombatRuntimeSupport(JavaPlugin plugin, io.wasteland.progression.season.SeasonActivationContext activation,
                              SeasonLedger ledger, String world, SeasonC8SharedRuntime shared) {
        this(plugin, ledger, world, shared, false, activation.actorPolicy(), activation);
    }

    private LaterCombatRuntimeSupport(JavaPlugin plugin, SeasonLedger ledger, String world,
                                       SeasonC8SharedRuntime shared, boolean qaAuthorized,
                                       SeasonActorPolicy actorPolicy,
                                       io.wasteland.progression.season.SeasonActivationContext activation) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.activation = activation;
        this.production = activation != null && activation.isOpen() && activation.isProduction()
                && activation.seasonLedger().orElse(null) == ledger
                && plugin.getConfig().getBoolean("season-production-later-native", false)
                && plugin.getConfig().getBoolean("season-production-later-combat-native", false);
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.world = world == null ? "" : world.trim();
        this.shared = shared;
        this.qaAuthorized = qaAuthorized;
        this.actorPolicy = Objects.requireNonNull(actorPolicy, "actorPolicy");
        if (!production && (!qaAuthorized || actorPolicy != SeasonActorPolicy.qaOnly()))
            throw new IllegalStateException("later combat authorization missing");
        if (production && actorPolicy != SeasonActorPolicy.productionRealPlayers())
            throw new IllegalStateException("production actor policy required");
        if (!LaterCombatPolicy.WORLD.equals(this.world)) {
            throw new IllegalStateException("later combat requires world=" + LaterCombatPolicy.WORLD);
        }
        if (shared == null || shared.regionQuery() == null || shared.spawnBudget() == null
                || shared.difficultyProfiles() == null || shared.eraTransitionAdapter() == null) {
            throw new IllegalStateException("later combat requires the Root-owned shared C4/C8 runtime");
        }
        try {
            RegionSpawnBudget registeredBudget = plugin.getServer().getServicesManager().load(RegionSpawnBudget.class);
            RegionQueryService registeredRegions = plugin.getServer().getServicesManager().load(RegionQueryService.class);
            if (registeredBudget != shared.spawnBudget() || registeredRegions != shared.regionQuery()) {
                throw new IllegalStateException("shared spawn/region are not the registered singleton services");
            }
        } catch (RuntimeException | LinkageError ex) {
            throw new IllegalStateException("later combat shared service identity check failed", ex);
        }
        this.tickTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tickSafely, 20L, 20L);
        plugin.getLogger().info(LOG_PREFIX + " runtime ready: C11/C15/C16 elite + C13/C16 defense reuse the"
                + " single RegionSpawnBudget lease, DefenseEvent and shared SeasonLedger target=1");
    }

    // ------------------------------------------------------------------ low-frequency tick

    private void tickSafely() {
        if (closed) return;
        try {
            tick();
        } catch (RuntimeException | LinkageError ex) {
            runtimeFault = true;
            plugin.getLogger().warning(LOG_PREFIX + " tick isolated failure: " + ex.getClass().getSimpleName());
            closeDefenseRuntime();
        }
    }

    private void tick() {
        if (closed) return;
        if (!authorized()) { close(); return; }
        if (activeElite != null && activeElite.isClosed()) {
            activeElite = null;
            activeEliteGoal = "";
            eliteRetryAt = System.currentTimeMillis() + LaterEliteEvent.RETRY_MS;
        }
        syncLaterDefense();
    }

    // ------------------------------------------------------------------ shared helpers

    private xApocalypse xApocalypseOrNull() {
        var xa = plugin.getServer().getPluginManager().getPlugin("xApocalypse");
        return xa instanceof xApocalypse x ? x : null;
    }

    SeasonLedger ledger() { return ledger; }
    SeasonC8SharedRuntime sharedRuntime() { return shared; }
    SeasonActorPolicy actorPolicy() { return actorPolicy; }
    boolean isProduction() { return production; }
    io.wasteland.progression.season.SeasonActivationContext activationContext() { return activation; }
    private boolean authorized() { return production ? activation.isOpen() && activation.isProduction() : qaAuthorized; }

    LaterChapterEngine engineFor(int chapterId) {
        LaterChapterEngine existing = engines.get(chapterId);
        if (existing != null) return existing;
        if (production) return null; // production engines are owned/registered by the single later runtime
        try {
            LaterChapterEngine built = new LaterChapterEngine(ledger, chapterId, TerritoryPolicy.NO_LANDCLAIM,
                    Era3C9RecipePolicy.denyAll(), false);
            built.bindActorPolicy(actorPolicy);
            engines.put(chapterId, built);
            return built;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    /**
     * Shares the exact same {@link LaterChapterEngine} instance created by the C9-C16 shared runtime so
     * combat goals (C11/C13/C15/C16) and non-combat goals never run on two different engine instances.
     * Refuses to replace an already different engine for the same chapter.
     */
    boolean registerEngine(int chapterId, LaterChapterEngine engine) {
        if (engine == null || engine.chapterId() != chapterId || engine.ledger() != ledger
                || !openProof(chapterId).acceptsMode(engine.frozenContent().mode())) return false;
        LaterChapterEngine existing = engines.get(chapterId);
        if (existing != null && existing != engine) return false;
        try {
            engine.bindActorPolicy(actorPolicy);
        } catch (RuntimeException ex) {
            return false;
        }
        engines.put(chapterId, engine);
        return true;
    }

    private OpenProof openProof(int chapterId) {
        int era = LaterChapterModels.eraOf(chapterId);
        boolean nativeOk = nativeDifficultyHealthy(era);
        return new OpenProof(Bukkit.isPrimaryThread(), qaAuthorized, nativeOk,
                ledger.currentEra(), ledger.currentDifficulty(),
                nativeOk ? "shared native runtime verified era=" + era
                        : "native era difficulty/shared runtime unavailable or mismatched", production && authorized());
    }

    private boolean nativeDifficultyHealthy(int era) {
        try {
            DifficultyProfiles difficulty = shared.difficultyProfiles();
            SpawnBalance budget = shared.spawnBudget();
            if (difficulty == null || budget == null) return false;
            return difficulty.matches(era) && budget.era() == era && budget.runtimeMatches(era)
                    && ledger.currentEra() == era && ledger.currentDifficulty() == era;
        } catch (Exception ex) {
            return false;
        } catch (LinkageError ex) {
            return false;
        }
    }

    private boolean safeEnvironment() {
        try {
            if (closed || runtimeFault || shared == null || !authorized()) return false;
            if (ledger.fault().isPresent() || ledger.isPaused()
                    || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()
                    || ledger.eraTransitionState() != EraTransitionState.NONE) {
                return false;
            }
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

    private boolean regionMatchesFrozenSite(RegionSnapshot region, LaterSite site) {
        if (region == null || site == null) return false;
        if (!world.equals(site.worldName()) || !world.equals(region.world())) return false;
        double fx = Math.floor(site.x());
        double fz = Math.floor(site.z());
        return Math.abs(region.centerX() - fx) <= 1.0
                && Math.abs(region.centerY() - site.y()) <= 2.0
                && Math.abs(region.centerZ() - fz) <= 1.0;
    }

    /** Frozen site + real registered public protected-core region (never a private claim). */
    private boolean laterSiteRegionReady(int chapterId, String siteRef) {
        try {
            RegionQueryService regions = shared.regionQuery();
            if (regions == null || !regions.isBusinessAvailable()) return false;
            LaterChapterEngine engine = engineFor(chapterId);
            if (engine == null) return false;
            LaterSite site = engine.frozenContent().sites().get(siteRef);
            if (site == null || !world.equals(site.worldName())) return false;
            RegionSnapshot region = regions.getRegion(physicalRegion(siteRef)).orElse(null);
            if (region == null || !regionMatchesFrozenSite(region, site)) return false;
            boolean protectedCore = regions.isProtectedCoreChunk(region.world(),
                    region.centerX() >> 4, region.centerZ() >> 4);
            World liveWorld = Bukkit.getWorld(world);
            return liveWorld != null && liveWorld.isChunkLoaded(region.centerX() >> 4, region.centerZ() >> 4)
                    && "VERIFIED".equals(region.verificationState())
                    && SeasonDefensePolicy.isAuthorizedSite(region, physicalRegion(siteRef), world, protectedCore);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean defenseRegionReady(LaterCombatPolicy.DefenseTarget target) {
        return target != null && laterSiteRegionReady(target.chapterId(), target.siteRef());
    }

    private boolean eliteRegionReady(LaterCombatPolicy.EliteTarget target) {
        return target != null && laterSiteRegionReady(target.chapterId(), target.siteRef());
    }

    private boolean publicChunkAt(Location l) {
        if (l == null || l.getWorld() == null || !world.equals(l.getWorld().getName())) return false;
        int cx = l.getBlockX() >> 4;
        int cz = l.getBlockZ() >> 4;
        RegionQueryService regions = shared.regionQuery();
        if (regions == null || !regions.isProtectedCoreChunk(world, cx, cz)
                || !l.getWorld().isChunkLoaded(cx, cz)) return false;
        if (!plugin.getServer().getPluginManager().isPluginEnabled("LandClaimPlugin")) return false;
        try {
            var api = LandClaimAPI.getInstance();
            if (api == null) return false;
            var claim = api.getClaimAt(world, cx, cz);
            return claim == null || claim.isAdminClaim();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean playerNearSite(Player p, LaterCombatPolicy.EliteTarget target) {
        if (p == null || p.getWorld() == null || !world.equals(p.getWorld().getName())) return false;
        RegionSnapshot r = shared.regionQuery() == null ? null
                : shared.regionQuery().getRegion(physicalRegion(target.siteRef())).orElse(null);
        if (r == null || !r.world().equals(world)) return false;
        Location l = p.getLocation();
        double dx = l.getX() - r.centerX() - 0.5;
        double dz = l.getZ() - r.centerZ() - 0.5;
        return dx * dx + dz * dz <= 144.0 && Math.abs(l.getY() - r.centerY()) <= 5.0 && publicChunkAt(l);
    }

    // ------------------------------------------------------------------ C13/C16 controlled defense

    private boolean defenseObjectiveOpen(LaterCombatPolicy.DefenseTarget target) {
        return !closed && !runtimeFault && defenseTarget != null
                && defenseTarget.chapterId() == target.chapterId()
                && defenseTarget.goalId().equals(target.goalId())
                && ledger.isChapterOpen(target.chapterId())
                && ledger.isGoalOpen(target.chapterId(), target.goalId())
                && ledger.eraTransitionState() == EraTransitionState.NONE
                && defenseRegionReady(target);
    }

    private void syncLaterDefense() {
        LaterCombatPolicy.DefenseTarget openTarget = null;
        for (LaterCombatPolicy.DefenseTarget t : LaterCombatPolicy.DEFENSE_TARGETS) {
            if (ledger.isChapterOpen(t.chapterId()) && ledger.isGoalOpen(t.chapterId(), t.goalId())
                    && ledger.frozenRules(t.chapterId()).isPresent()) {
                openTarget = t;
                break;
            }
        }
        if (openTarget == null) {
            if (laterDefense != null) closeDefenseRuntime();
            defenseAttemptKey = "";
            return;
        }
        String key = openTarget.chapterId() + ":" + openTarget.goalId();
        if (laterDefense != null) {
            if (laterDefense.isClosed()) {
                closeDefenseRuntime();
                defenseAttemptKey = "";
                return;
            }
            if (defenseTarget != null && defenseTarget.chapterId() == openTarget.chapterId()
                    && defenseTarget.goalId().equals(openTarget.goalId())) return;
            closeDefenseRuntime();
            defenseAttemptKey = "";
        }
        if (key.equals(defenseAttemptKey)) return;
        if (!defenseRegionReady(openTarget) || !nativeDifficultyHealthy(LaterChapterModels.eraOf(openTarget.chapterId()))) {
            return;
        }
        defenseAttemptKey = key;
        defenseTarget = openTarget;
        startLaterDefense(openTarget);
    }

    private void startLaterDefense(LaterCombatPolicy.DefenseTarget target) {
        try {
            xApocalypse x = xApocalypseOrNull();
            if (x == null) {
                defenseBlockedReason = "XAPOCALYPSE_UNAVAILABLE";
                defenseAuthority = null;
                defenseTarget = null;
                plugin.getLogger().warning(LOG_PREFIX + " defense blocked: xApocalypse unavailable");
                return;
            }
            boolean qaSeason = plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_ACTIVE, false);
            boolean qaMutation = plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_MUTATIONS, false);
            boolean qaDefense = plugin.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_DEFENSE, false);
            this.defenseAuthority = new Era1C4Engine.DefenseReceiptAuthority() {
                @Override
                public boolean verifySiteBinding(SeasonDefenseReceipt receipt, String expectedFrozenSiteId,
                                                 String expectedWorld) {
                    LaterCombatPolicy.DefenseTarget t = defenseTarget;
                    if (!Bukkit.isPrimaryThread() || receipt == null || t == null) return false;
                    if (!t.siteRef().equals(expectedFrozenSiteId) || !world.equals(expectedWorld)
                            || !t.siteRef().equals(receipt.siteId()) || !world.equals(receipt.world())
                            || !t.goalId().equals(receipt.chapterGoalId())) {
                        return false;
                    }
                    SeasonDefenseRuntime d = laterDefense;
                    return d != null && d.isAuthenticInFlightReceipt(receipt) && defenseRegionReady(t);
                }

                @Override
                public boolean verifyDefenseLease(SeasonDefenseReceipt receipt) {
                    LaterCombatPolicy.DefenseTarget t = defenseTarget;
                    SeasonDefenseRuntime d = laterDefense;
                    return Bukkit.isPrimaryThread() && receipt != null && t != null && d != null
                            && d.isAuthenticInFlightReceipt(receipt) && defenseRegionReady(t);
                }

                @Override
                public boolean verifyZeroCoreDamage(SeasonDefenseReceipt receipt) {
                    return receipt != null && !receipt.coreBreached() && verifyDefenseLease(receipt);
                }
            };
            SeasonDefenseRuntime started = production
                    ? SeasonDefenseRuntime.tryStartLaterProduction(plugin, x, shared.spawnBudget(), shared.regionQuery(),
                            this::handleNativeDefenseReceipt, world, target.chapterId(), target.goalId(), engineFor(target.chapterId()).site(target.siteRef()), physicalRegion(target.siteRef()),
                            ledger::currentDifficulty, () -> defenseObjectiveOpen(target), this::safeEnvironment, activation)
                    : SeasonDefenseRuntime.tryStartLaterMappedQa(
                    plugin, x, shared.spawnBudget(), shared.regionQuery(), this::handleNativeDefenseReceipt,
                    world, target.chapterId(), target.goalId(), engineFor(target.chapterId()).site(target.siteRef()), physicalRegion(target.siteRef()),
                    ledger::currentDifficulty, () -> defenseObjectiveOpen(target), this::safeEnvironment,
                    qaSeason, qaMutation, qaDefense);
            if (started == null || !started.enabled()) {
                defenseBlockedReason = started == null ? "START_NULL" : started.disabledReason();
                if (started != null) started.close();
                defenseAuthority = null;
                defenseTarget = null;
                plugin.getLogger().warning(LOG_PREFIX + " defense runtime blocked: " + defenseBlockedReason);
                return;
            }
            this.laterDefense = started;
            defenseBlockedReason = "";
            plugin.getLogger().info(LOG_PREFIX + " defense ready chapter=" + target.chapterId()
                    + " goal=" + target.goalId() + " site=" + target.siteRef()
                    + " sameDefenseEvent=true sameRegisteredLease=true");
        } catch (RuntimeException | LinkageError ex) {
            laterDefense = null;
            defenseAuthority = null;
            defenseTarget = null;
            defenseBlockedReason = "START_EXCEPTION_" + ex.getClass().getSimpleName();
            plugin.getLogger().log(Level.WARNING, LOG_PREFIX + " defense runtime unavailable", ex);
        }
    }

    private void closeDefenseRuntime() {
        LaterCombatPolicy.DefenseTarget ignored = defenseTarget;
        defenseTarget = null;
        SeasonDefenseRuntime d = laterDefense;
        laterDefense = null;
        defenseAuthority = null;
        defenseBlockedReason = "";
        if (d != null) {
            try {
                d.close();
            } catch (RuntimeException | LinkageError ex) {
                plugin.getLogger().warning(LOG_PREFIX + " defense close failed: " + ex.getClass().getSimpleName());
            }
        }
    }

    private SeasonDefenseReceiptPort.Acknowledgement handleNativeDefenseReceipt(SeasonDefenseReceipt receipt) {
        SeasonDefenseRuntime d = laterDefense;
        LaterCombatPolicy.DefenseTarget t = defenseTarget;
        if (closed || runtimeFault || d == null || t == null || receipt == null
                || !d.isAuthenticInFlightReceipt(receipt)
                || !ledger.isChapterOpen(t.chapterId())
                || !ledger.isGoalOpen(t.chapterId(), t.goalId())) {
            return SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
        }
        LaterChapterEngine engine = engineFor(t.chapterId());
        if (engine == null) return SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
        OpenProof proof = openProof(t.chapterId());
        if (!proof.nativeDifficultyVerified()) return SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
        DefenseOutcome outcome = engine.onDefenseSuccess(t.goalId(), receipt, defenseAuthority, proof);
        boolean accepted = outcome != null && outcome.main() != null && outcome.main().credited();
        if (accepted) {
            notifyDefenseParticipants(receipt, outcome);
            schedulePostCombatRefresh();
        }
        return accepted ? SeasonDefenseReceiptPort.Acknowledgement.ACKNOWLEDGED
                : SeasonDefenseReceiptPort.Acknowledgement.REJECTED;
    }

    private void notifyDefenseParticipants(SeasonDefenseReceipt receipt, DefenseOutcome outcome) {
        if (receipt == null || outcome == null || outcome.main() == null) return;
        for (UUID participant : receipt.participants()) {
            Player p = Bukkit.getPlayer(participant);
            if (p != null && p.isOnline()) {
                p.sendMessage(Component.text("【后段防守】", NamedTextColor.GOLD)
                        .append(Component.text(outcome.main().message(), NamedTextColor.WHITE)));
            }
        }
    }

    /** Never close the defense listener inside its own synchronous receipt callback; refresh next tick. */
    private void schedulePostCombatRefresh() {
        try {
            Bukkit.getScheduler().runTask(plugin, this::tickSafely);
        } catch (RuntimeException | LinkageError ignored) {
            // Tick will still converge within one second.
        }
    }

    boolean hasOpenLaterDefenseGoal() {
        for (LaterCombatPolicy.DefenseTarget t : LaterCombatPolicy.DEFENSE_TARGETS) {
            if (ledger.isChapterOpen(t.chapterId()) && ledger.isGoalOpen(t.chapterId(), t.goalId())) return true;
        }
        return false;
    }

    boolean defenseCommand(CommandSender sender, String[] args) {
        if (closed || runtimeFault || !authorized()) return false;
        SeasonDefenseRuntime d = laterDefense;
        if (d == null) return false;
        return d.command(sender, args);
    }

    List<String> defenseComplete(CommandSender sender, String[] args) {
        if (closed || runtimeFault || !authorized()) return List.of();
        SeasonDefenseRuntime d = laterDefense;
        return d == null ? List.of() : d.complete(sender, args);
    }

    // ------------------------------------------------------------------ C11/C15/C16 controlled elite

    boolean hasOpenEliteGoal() {
        for (LaterCombatPolicy.EliteTarget t : LaterCombatPolicy.ELITE_TARGETS) {
            if (ledger.isChapterOpen(t.chapterId()) && ledger.isGoalOpen(t.chapterId(), t.goalId())) return true;
        }
        return false;
    }

    private boolean eliteGoalStartable(LaterCombatPolicy.EliteTarget target) {
        try {
            int chapterId = target.chapterId();
            if (!ledger.isChapterOpen(chapterId) || !ledger.isGoalOpen(chapterId, target.goalId())) return false;
            if (ledger.goalCount(chapterId, target.goalId()) >= 1) return false;
            if (!nativeDifficultyHealthy(LaterChapterModels.eraOf(chapterId))) return false;
            LaterChapterEngine engine = engineFor(chapterId);
            if (engine == null) return false;
            LaterGoal goal = engine.goalsById().get(target.goalId());
            if (goal == null || goal.operationKind() != OperationKind.CONTROLLED_ELITE_OR_MINIBOSS_EVENT) return false;
            if (!goal.siteRefs().equals(List.of(target.siteRef())) || goal.target() != 1 || !goal.mandatory()) return false;
            if (goal.leaseServiceRef() == null || !target.leaseServiceRef().equals(goal.leaseServiceRef())) return false;
            if (goal.mobTagPdc() == null || !target.mobTagPdc().equals(goal.mobTagPdc())) return false;
            if (!new HashSet<>(goal.variantPool()).equals(new HashSet<>(target.variantPool()))) return false;
            for (String dep : goal.requiresCompletedGoalIds()) {
                LaterGoal dg = engine.goalsById().get(dep);
                if (dg == null || ledger.goalCount(chapterId, dep) < dg.target()) return false;
            }
            for (String dep : goal.forbidSimultaneousLeaseWith()) {
                LaterGoal dg = engine.goalsById().get(dep);
                if (dg == null || ledger.goalCount(chapterId, dep) < dg.target()) return false;
            }
            if (!target.requiresCompletedGoalId().isEmpty()
                    && !goal.requiresCompletedGoalIds().contains(target.requiresCompletedGoalId())) return false;
            return eliteRegionReady(target);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean eligibleElitePlayer(Player player) {
        if (player == null || !player.isOnline() || player.isDead()
                || player.getGameMode() != GameMode.SURVIVAL || player.isOp()) return false;
        if (player.getWorld() == null || !world.equals(player.getWorld().getName())) return false;
        return authorized() && player.hasPermission("wasteland.later")
                && actorPolicy.allowsPlayerAction(player.getUniqueId(), player.isOp());
    }

    private boolean eliteSiteAllowed(LaterCombatPolicy.EliteTarget target, RegionSnapshot region) {
        if (target == null || region == null) return false;
        try {
            RegionQueryService regions = shared.regionQuery();
            if (regions == null) return false;
            LaterChapterEngine engine = engineFor(target.chapterId());
            if (engine == null) return false;
            LaterSite site = engine.frozenContent().sites().get(target.siteRef());
            if (site == null || !physicalRegion(target.siteRef()).equals(region.id()) || !world.equals(region.world())
                    || !regionMatchesFrozenSite(region, site)) return false;
            boolean protectedCore = regions.isProtectedCoreChunk(region.world(),
                    region.centerX() >> 4, region.centerZ() >> 4);
            return SeasonDefensePolicy.isAuthorizedSite(region, physicalRegion(target.siteRef()), world, protectedCore);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    /**
     * Command shape: args[0] is the routed command token (ignored), args[1] is
     * {@code status|start|join|leave|cancel}, args[2] is the frozen goal id for {@code start}.
     */
    boolean eliteCommand(CommandSender sender, String[] args) {
        if (!Bukkit.isPrimaryThread()) {
            sender.sendMessage("§e受控精英事件仅可在主线程执行。");
            return true;
        }
        if (closed || runtimeFault || !authorized()) {
            sender.sendMessage("§e后段受控精英原生支持未启用。");
            return true;
        }
        String sub = args == null || args.length < 2 ? "status" : args[1].toLowerCase(Locale.ROOT);
        if (sub.equals("status")) {
            if (activeElite != null && activeElite.running()) sender.sendMessage(activeElite.statusText());
            else sender.sendMessage("§7受控精英事件空闲。" + (eliteBlockedReason.isEmpty() ? "" : " 上次阻塞=" + eliteBlockedReason));
            return true;
        }
        if (!(sender instanceof Player p)) {
            sender.sendMessage("§e此指令须由玩家现场执行。");
            return true;
        }
        if (!eligibleElitePlayer(p)) {
            p.sendMessage("§e当前账号不符合非OP/生存/在线/世界/行动身份策略，已拒绝。");
            return true;
        }
        switch (sub) {
            case "start" -> {
                String goalArg = args.length >= 3 ? args[2] : "";
                startElite(p, goalArg);
            }
            case "join" -> {
                if (activeElite == null || !activeElite.join(p)) {
                    p.sendMessage("§e当前没有可加入的受控精英报名（需在公共站点范围内且报名未结束）。");
                }
            }
            case "leave" -> {
                if (activeElite == null || !activeElite.leave(p)) p.sendMessage("§7你当前未参加受控精英事件。");
            }
            case "cancel" -> {
                if (activeElite == null) p.sendMessage("§7当前没有进行中的受控精英事件。");
                else {
                    activeElite.abortManual();
                    p.sendMessage("§e受控精英事件已取消并释放租约。");
                }
            }
            default -> p.sendMessage("§e/wq later-elite status | start <goalId> | join | leave | cancel");
        }
        return true;
    }

    List<String> eliteComplete(CommandSender sender, String[] args) {
        if (args == null) return List.of();
        if (args.length == 2) {
            return List.of("status", "start", "join", "leave", "cancel").stream()
                    .filter(v -> v.startsWith(args[1].toLowerCase(Locale.ROOT))).toList();
        }
        if (args.length == 3 && "start".equalsIgnoreCase(args[1])) {
            List<String> out = new ArrayList<>();
            for (LaterCombatPolicy.EliteTarget t : LaterCombatPolicy.ELITE_TARGETS) {
                if (t.goalId().startsWith(args[2]) && ledger.isChapterOpen(t.chapterId())) out.add(t.goalId());
            }
            return List.copyOf(out);
        }
        return List.of();
    }

    private void startElite(Player player, String goalArg) {
        if (activeElite != null && activeElite.running()) {
            player.sendMessage("§e已有受控精英事件进行中。");
            return;
        }
        long now = System.currentTimeMillis();
        if (now < eliteRetryAt) {
            player.sendMessage("§e受控精英事件冷却中，请稍后重试。");
            return;
        }
        if (!safeEnvironment()) {
            player.sendMessage("§e血月、负载过高或账本阻塞时不能开始受控精英事件。");
            return;
        }
        if (shared.spawnBudget().activeLease().isPresent()) {
            player.sendMessage("§e当前已有区域活动租约，稍后重试。");
            return;
        }
        xApocalypse x = xApocalypseOrNull();
        if (x == null) {
            eliteBlockedReason = "XAPOCALYPSE_UNAVAILABLE";
            player.sendMessage("§e原生 xApocalypse 不可用，受控精英事件已阻塞。");
            return;
        }
        LaterCombatPolicy.EliteTarget target = LaterCombatPolicy.eliteTargetByGoal(goalArg);
        if (target == null) {
            player.sendMessage("§e未知的受控精英目标，请使用 /wq later-elite start <goalId>。");
            return;
        }
        if (!eliteGoalStartable(target)) {
            eliteBlockedReason = "GOAL_NOT_STARTABLE";
            player.sendMessage("§e该精英目标当前阶段未开放、前置未完成或公共站点未就绪。");
            return;
        }
        if (!playerNearSite(player, target)) {
            player.sendMessage("§e请到该冻结公共站点的公共核心范围内再开始。");
            return;
        }
        RegionSnapshot region = shared.regionQuery().getRegion(physicalRegion(target.siteRef())).orElse(null);
        if (region == null) {
            player.sendMessage("§e公共站点尚未注册。");
            return;
        }
        LaterEliteEvent event = new LaterEliteEvent(
                plugin, x, shared.regionQuery(), shared.spawnBudget(), world, physicalRegion(target.siteRef()), target,
                region.centerX(), region.centerY(), region.centerZ(),
                snapshot -> eliteSiteAllowed(target, snapshot),
                this::eligibleElitePlayer, this::safeEnvironment, this::handleEliteCompletion,
                UUID.randomUUID(), player.getUniqueId());
        eliteBlockedReason = "";
        if (!event.start()) {
            eliteBlockedReason = "START_REFUSED";
            event.close();
            eliteRetryAt = System.currentTimeMillis() + LaterEliteEvent.RETRY_MS;
            player.sendMessage("§e无法取得唯一区域活动租约或事件启动失败，已释放。");
            return;
        }
        this.activeElite = event;
        this.activeEliteGoal = target.goalId();
        player.sendMessage("§6【受控精英】" + target.goalId() + " 开始报名，10 秒内到站 /wq later-elite join。");
    }

    private EliteContributionReceipt currentEliteReceiptIdentity() {
        return inFlightEliteReceipt;
    }

    private boolean verifyEliteAuthority(EliteContributionReceipt receipt, String expectedGoalId,
                                         String expectedSiteRef, String expectedWorld) {
        if (!Bukkit.isPrimaryThread() || closed || runtimeFault || receipt == null) return false;
        if (receipt != currentEliteReceiptIdentity()) return false;
        LaterCombatPolicy.EliteTarget target = LaterCombatPolicy.eliteTargetByGoal(receipt.chapterGoalId());
        if (target == null) return false;
        if (!target.goalId().equals(expectedGoalId) || !target.siteRef().equals(expectedSiteRef)
                || !target.world().equals(expectedWorld)) return false;
        if (!world.equals(receipt.worldName()) || !target.siteRef().equals(receipt.siteId())) return false;
        if (!ledger.isChapterOpen(target.chapterId()) || !ledger.isGoalOpen(target.chapterId(), target.goalId())) {
            return false;
        }
        if (!nativeDifficultyHealthy(LaterChapterModels.eraOf(target.chapterId()))) return false;
        try {
            var active = shared.spawnBudget().activeLease();
            if (active.isPresent() && receipt.leaseId().equals(active.get().leaseId())) return false;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
        return eliteRegionReady(target);
    }

    private boolean handleEliteCompletion(EliteContributionReceipt receipt) {
        if (closed || runtimeFault || receipt == null) return false;
        LaterCombatPolicy.EliteTarget target = LaterCombatPolicy.eliteTargetByGoal(receipt.chapterGoalId());
        if (target == null) return false;
        LaterChapterEngine engine = engineFor(target.chapterId());
        if (engine == null) return false;
        if (!ledger.isChapterOpen(target.chapterId()) || !ledger.isGoalOpen(target.chapterId(), target.goalId())) {
            return false;
        }
        OpenProof proof = openProof(target.chapterId());
        if (!proof.nativeDifficultyVerified() || !eliteRegionReady(target)) return false;
        this.inFlightEliteReceipt = receipt;
        try {
            LaterResult result = engine.onEliteEvent(target.goalId(), receipt, eliteAuthority, proof);
            boolean accepted = result != null && result.credited();
            if (accepted) {
                notifyEliteParticipants(receipt, result);
                schedulePostCombatRefresh();
            } else if (result != null) {
                eliteBlockedReason = result.code();
            }
            return accepted;
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().log(Level.WARNING, LOG_PREFIX + " elite delivery failed", ex);
            return false;
        } finally {
            this.inFlightEliteReceipt = null;
        }
    }

    private void notifyEliteParticipants(EliteContributionReceipt receipt, LaterResult result) {
        if (receipt == null || result == null) return;
        for (UUID participant : receipt.participants()) {
            Player p = Bukkit.getPlayer(participant);
            if (p != null && p.isOnline()) {
                p.sendMessage(Component.text("【后段精英】", NamedTextColor.GOLD)
                        .append(Component.text(result.message(), NamedTextColor.WHITE)));
            }
        }
    }

    String debugStatus() {
        return LOG_PREFIX + " closed=" + closed + " fault=" + runtimeFault
                + " defenseGoalOpen=" + hasOpenLaterDefenseGoal()
                + " defenseReady=" + (laterDefense != null) + " defenseBlocked=" + defenseBlockedReason
                + " eliteRunning=" + (activeElite != null && activeElite.running())
                + " eliteGoalOpen=" + hasOpenEliteGoal() + " eliteBlocked=" + eliteBlockedReason;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            if (tickTask != null) tickTask.cancel();
        } catch (RuntimeException | LinkageError ignored) {
            // Best effort cancel; state below still releases everything.
        }
        tickTask = null;
        LaterEliteEvent event = activeElite;
        activeElite = null;
        activeEliteGoal = "";
        if (event != null) {
            try {
                event.close();
            } catch (RuntimeException | LinkageError ex) {
                plugin.getLogger().warning(LOG_PREFIX + " elite close failed: " + ex.getClass().getSimpleName());
            }
        }
        closeDefenseRuntime();
        inFlightEliteReceipt = null;
        engines.clear();
    }
}
