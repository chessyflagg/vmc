package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.deleted.xapocalypse.xApocalypseUtils;
import io.wasteland.progression.era2.Era2C7Models;
import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * C7 medical provenance guard built only from observable xApocalypse 1.8.0-volcano side effects.
 *
 * <p>The installed xApocalypse {@code InfectionManager} exposes only
 * {@code onZombieHit(Zombie, Player, double)}, {@code isInfected(UUID)} and
 * {@code getRemainingSeconds(UUID)}; it exposes no origin field. xApocalypse's own listener runs at
 * MONITOR and calls {@code onZombieHit(z, p, event.getFinalDamage())} for the real, non-cancelled
 * {@link EntityDamageByEntityEvent}. This guard therefore:
 * <ol>
 *   <li>at LOWEST, observes the live {@code isInfected(player)} state before xApocalypse processes the hit;</li>
 *   <li>at MONITOR, for the SAME event object, requires that the event is still not cancelled, has finite
 *       positive final damage, and that the live state for the SAME attacker/zombie/world transitioned
 *       {@code false -> true}. Only then is one natural-infection episode recorded.</li>
 * </ol>
 *
 * <p>This class NEVER calls {@code onZombieHit}, never writes infection data, never grants progress, never
 * touches a ledger, reward, inventory or medicine effect. It only answers
 * {@link SeasonC7RuntimeSupport.MedicalLegitimacyGuard} using the recorded episode. The existing
 * {@link SeasonC7MedicalBridge} still owns the real before/after medicine differential and item consumption.
 *
 * <p>Lifecycle is controlled by Root: construct on the main thread only while C7 is genuinely open and
 * authorized, then call {@link #close()} when that C7 runtime ends. Construction requires xApocalypse to be
 * already enabled (so its MONITOR listener was registered first on normal startup) and binds this object
 * once as the support's medical legitimacy guard. If the state transition was not visible at MONITOR (for
 * example a same-priority ordering/lag problem), the guard fails closed for that hit.
 *
 * <p>Honest limit: this is a game-risk provenance check, not a telepathy check. A player who knowingly
 * walks into a real managed zombie can still obtain a genuine natural infection episode; this guard cannot
 * prove or disprove the player's subjective intent.
 */
final class SeasonC7NaturalInfectionGuard implements Listener, SeasonC7RuntimeSupport.MedicalLegitimacyGuard, AutoCloseable {
    static final int MAX_PENDING_EVENTS = 64;
    static final int MAX_EPISODES = 64;
    static final long PENDING_TTL_MS = 1_000L;
    static final long MAX_EPISODE_WINDOW_SECONDS = 30L * 60L;
    static final long MAX_EPISODE_WINDOW_MS = MAX_EPISODE_WINDOW_SECONDS * 1_000L;
    static final long SNAPSHOT_REMAINING_TOLERANCE_SECONDS = 1L;
    static final long DECAY_DRIFT_TOLERANCE_SECONDS = 1L;
    static final long TREATMENT_CLAIM_TTL_MS = 5_000L;

    private final SeasonC7RuntimeSupport support;
    private final xApocalypse xa;
    private final String expectedWorld;
    private final Policy policy;
    private volatile boolean closed;

    /**
     * Root calls this only after C7 is open/authorized, on the main thread. Registers the LOWEST/MONITOR
     * view of real damage events and binds {@code this} as the support's one-shot legitimacy guard.
     */
    SeasonC7NaturalInfectionGuard(JavaPlugin plugin, SeasonC7RuntimeSupport support) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        Objects.requireNonNull(plugin, "plugin");
        Objects.requireNonNull(support, "support");
        if (!support.isReadyForChapterSeven()) {
            throw new IllegalStateException("C7 is not open and authorized; natural-infection guard refused");
        }
        String world = support.primaryWorld();
        if (!Era2C7Models.REQUIRED_WORLD.equals(world)) {
            throw new IllegalStateException("C7 natural-infection guard requires world=" + Era2C7Models.REQUIRED_WORLD);
        }
        xApocalypse live;
        try {
            var xaPlugin = plugin.getServer().getPluginManager().getPlugin("xApocalypse");
            if (!(xaPlugin instanceof xApocalypse x) || !x.isEnabled() || x.getInfectionManager() == null) {
                throw new IllegalStateException("xApocalypse InfectionManager unavailable; natural-infection guard refused");
            }
            live = x;
        } catch (RuntimeException | LinkageError ex) {
            throw new IllegalStateException("xApocalypse InfectionManager unavailable; natural-infection guard refused", ex);
        }
        this.support = support;
        this.xa = live;
        this.expectedWorld = world;
        this.policy = new Policy(world);
        try {
            plugin.getServer().getPluginManager().registerEvents(this, plugin);
            support.bindMedicalLegitimacyGuard(this);
        } catch (RuntimeException ex) {
            failStartup();
            throw ex;
        } catch (LinkageError ex) {
            failStartup();
            throw new IllegalStateException("C7 natural-infection guard startup failed", ex);
        }
    }

    private void failStartup() {
        closed = true;
        policy.clearAll();
        try {
            HandlerList.unregisterAll(this);
        } catch (RuntimeException ignored) {
        }
    }

    // ------------------------------------------------------------------ real native damage observation

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = false)
    public void onZombieDamagedBefore(EntityDamageByEntityEvent event) {
        if (closed || !Bukkit.isPrimaryThread() || event == null) return;
        long now = System.currentTimeMillis();
        if (!activeOnMainThread()) {
            policy.clearAll();
            return;
        }
        policy.prune(now);
        Hit hit = hitShape(event);
        if (hit == null) return;
        if (!isEligibleActor(hit.player) || !isTrustedZombie(hit.zombie)) return;

        Boolean before = liveInfected(hit.playerId);
        if (before == null || before) return; // unknown state or already infected: only false is useful provenance
        policy.clearPlayer(hit.playerId); // any older episode for this player is already over
        policy.rememberBefore(event, hit.zombieId, hit.playerId, hit.worldName, now);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onZombieDamagedAfter(EntityDamageByEntityEvent event) {
        if (closed || !Bukkit.isPrimaryThread() || event == null) return;
        long now = System.currentTimeMillis();
        if (!activeOnMainThread()) {
            policy.clearAll();
            return;
        }
        Hit hit = hitShape(event);
        if (hit == null) {
            policy.discardPending(event);
            return;
        }
        // Removes the exact same-event observation even on cancellation / zero damage / identity mismatch / TTL.
        Policy.Pending pending = policy.takeAfter(event, hit.zombieId, hit.playerId, hit.worldName,
                event.isCancelled(), event.getFinalDamage(), now);
        if (pending == null) return;
        if (!isEligibleActor(hit.player) || !isTrustedZombie(hit.zombie)) return;

        Long remaining = liveRemainingIfInfected(hit.playerId);
        if (remaining == null || remaining <= 0L) return;
        policy.recordEpisode(hit.playerId, hit.zombieId, hit.worldName, remaining, now);
    }

    private Hit hitShape(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof Zombie zombie)) return null;
        if (!(event.getEntity() instanceof Player player)) return null; // real managed zombie directly attacks player
        UUID zombieId = zombie.getUniqueId();
        UUID playerId = player.getUniqueId();
        if (zombieId == null || playerId == null) return null;
        try {
            World zombieWorld = zombie.getWorld();
            World playerWorld = player.getWorld();
            if (zombieWorld == null || playerWorld == null || zombieWorld != playerWorld) return null;
            String worldName = zombieWorld.getName();
            if (!expectedWorld.equals(worldName)) return null;
            return new Hit(zombie, player, zombieId, playerId, worldName);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private boolean isEligibleActor(Player player) {
        if (player == null) return false;
        try {
            return support.isMedicalActorEligible(player)
                    && player.isOnline() && !player.isDead()
                    && player.getGameMode() == GameMode.SURVIVAL
                    && !player.isOp()
                    && player.getWorld() != null
                    && expectedWorld.equals(player.getWorld().getName());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean isTrustedZombie(Zombie zombie) {
        if (zombie == null) return false;
        try {
            if (xa == null || !xa.isEnabled() || xa.getUtils() == null) return false;
            if (!zombie.isValid() || zombie.isDead()) return false;
            if (DefenseEvent.owned(zombie)) return false;
            if (zombie.getPersistentDataContainer().has(xApocalypseUtils.TURNED_ZOMBIE_KEY, PersistentDataType.BYTE)) {
                return false;
            }
            return xa.getUtils().isManagedZombie(zombie);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ MedicalLegitimacyGuard

    /**
     * Live read-only prechecks (C7 gate, actor eligibility, real current infection and episode/time window)
     * run first. A passing call creates one short-lived claim instead of immediately consuming the episode.
     * Every failed precheck leaves the episode untouched. While the claim is active another attempt is
     * denied. Root can call {@link #confirmTreatment(UUID, long)} after the existing bridge really credits
     * the treatment (same remaining-seconds token) or {@link #releaseUnconfirmedTreatment(UUID, long)} when
     * the bridge/engine rejected the attempt before any effective treatment. If neither callback is wired,
     * an expired claim is conservatively forfeited on the next attempt, so one episode still yields at most
     * one treatment (possible false negative, never double credit).
     */
    @Override
    public boolean isLegitimateTreatment(Player player, String medicineId, boolean infectedBefore,
                                         long remainingSecondsBefore) {
        if (closed || !Bukkit.isPrimaryThread() || player == null) return false;
        // medicineId, consumption and effectiveness remain owned by SeasonC7MedicalBridge/Era2C7Engine.
        long now = System.currentTimeMillis();
        if (!activeOnMainThread()) {
            policy.clearAll();
            return false;
        }
        policy.prune(now);
        if (!isEligibleActor(player)) return false;
        if (!infectedBefore || remainingSecondsBefore <= 0L) return false;
        UUID playerId = player.getUniqueId();
        if (playerId == null) return false;

        Boolean stillInfected = liveInfected(playerId);
        if (stillInfected == null) return false; // unobservable: fail closed, do not consume
        if (!stillInfected) {
            policy.clearPlayer(playerId); // real cure observed: old provenance must never survive it
            return false;
        }
        Long actualRemaining = liveRemainingSeconds(playerId);
        if (actualRemaining == null) return false;
        return policy.authorizeTreatment(playerId, infectedBefore, remainingSecondsBefore,
                true, actualRemaining, now);
    }

    /**
     * Optional Root callback: call ONLY after the existing C7 medical bridge/engine actually credited the
     * treatment. {@code claimedRemainingSeconds} is the before-snapshot remaining-seconds value passed to
     * {@link #isLegitimateTreatment}. A wrong/stale token or an already-consumed episode returns false.
     */
    public boolean confirmTreatment(UUID playerId, long claimedRemainingSeconds) {
        if (closed || !Bukkit.isPrimaryThread() || playerId == null) return false;
        return policy.confirmTreatment(playerId, claimedRemainingSeconds);
    }

    /**
     * Optional Root callback: call ONLY when the bridge/engine rejected the claimed attempt BEFORE any
     * effective treatment (for example reservation refused or confirmed unused/no-effect). Never call this
     * after an effective medicine use or credit; doing so could authorize a second treatment for the same
     * infection episode. A wrong/stale token, an expired/forfeited claim or a confirmed episode returns false.
     */
    public boolean releaseUnconfirmedTreatment(UUID playerId, long claimedRemainingSeconds) {
        if (closed || !Bukkit.isPrimaryThread() || playerId == null) return false;
        return policy.releaseUnconfirmedTreatment(playerId, claimedRemainingSeconds);
    }

    // ------------------------------------------------------------------ lifecycle / explicit cleanup

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onPlayerDeath(PlayerDeathEvent event) {
        if (closed || !Bukkit.isPrimaryThread() || event == null || event.getEntity() == null) return;
        policy.clearPlayer(event.getEntity().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onPlayerQuit(PlayerQuitEvent event) {
        if (closed || !Bukkit.isPrimaryThread() || event == null || event.getPlayer() == null) return;
        policy.clearPlayer(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (closed || !Bukkit.isPrimaryThread() || event == null || event.getPlayer() == null) return;
        policy.clearPlayer(event.getPlayer().getUniqueId()); // reconnect: cold/unknown provenance
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            HandlerList.unregisterAll(this);
        } finally {
            policy.clearAll();
        }
    }

    // ------------------------------------------------------------------ live xApocalypse reads only

    private boolean activeOnMainThread() {
        if (closed || !Bukkit.isPrimaryThread()) return false;
        try {
            return support.isReadyForChapterSeven()
                    && expectedWorld.equals(support.primaryWorld());
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private Boolean liveInfected(UUID playerId) {
        if (playerId == null) return null;
        try {
            if (xa == null || !xa.isEnabled()) return null;
            var im = xa.getInfectionManager();
            return im == null ? null : im.isInfected(playerId);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private Long liveRemainingSeconds(UUID playerId) {
        if (playerId == null) return null;
        try {
            if (xa == null || !xa.isEnabled()) return null;
            var im = xa.getInfectionManager();
            return im == null ? null : im.getRemainingSeconds(playerId);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private Long liveRemainingIfInfected(UUID playerId) {
        if (playerId == null) return null;
        try {
            if (xa == null || !xa.isEnabled()) return null;
            var im = xa.getInfectionManager();
            if (im == null || !im.isInfected(playerId)) return null;
            return im.getRemainingSeconds(playerId);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private record Hit(Zombie zombie, Player player, UUID zombieId, UUID playerId, String worldName) {
    }

    // ------------------------------------------------------------------ pure bounded policy (testable without Bukkit)

    /**
     * Pure, main-thread-confined state machine. The live adapter supplies only facts it actually read; this
     * class never queries xApocalypse/Bukkit and never fabricates a source. Pending event keys hold the event
     * only weakly. Both maps are small and bounded.
     */
    static final class Policy {
        private final String expectedWorld;
        private final LinkedHashMap<IdentityWeakKey, Pending> pending = new LinkedHashMap<>();
        private final LinkedHashMap<UUID, Episode> episodes = new LinkedHashMap<>();

        Policy(String expectedWorld) {
            if (expectedWorld == null || expectedWorld.isBlank()) {
                throw new IllegalArgumentException("expectedWorld required");
            }
            this.expectedWorld = expectedWorld;
        }

        boolean rememberBefore(Object event, UUID zombieId, UUID playerId, String worldName, long nowMs) {
            if (event == null || zombieId == null || playerId == null || nowMs < 0L
                    || !expectedWorld.equals(worldName)) return false;
            prunePending(nowMs);
            IdentityWeakKey key = new IdentityWeakKey(event);
            if (!pending.containsKey(key) && pending.size() >= MAX_PENDING_EVENTS) evictOldestPending();
            pending.put(key, new Pending(zombieId, playerId, worldName, nowMs));
            return true;
        }

        /** Removes the same-event observation first, then applies cancellation/damage/identity/TTL checks. */
        Pending takeAfter(Object event, UUID zombieId, UUID playerId, String worldName,
                          boolean cancelled, double finalDamage, long nowMs) {
            if (event == null) return null;
            Pending observation = pending.remove(new IdentityWeakKey(event));
            if (observation == null) return null;
            if (zombieId == null || playerId == null || nowMs < 0L
                    || !expectedWorld.equals(worldName)
                    || !observation.zombieId.equals(zombieId)
                    || !observation.playerId.equals(playerId)
                    || !observation.worldName.equals(worldName)) return null;
            if (cancelled || !Double.isFinite(finalDamage) || finalDamage <= 0.0) return null;
            if (nowMs < observation.observedAtMs || nowMs - observation.observedAtMs > PENDING_TTL_MS) return null;
            return observation;
        }

        void discardPending(Object event) {
            if (event != null) pending.remove(new IdentityWeakKey(event));
        }

        boolean recordEpisode(UUID playerId, UUID zombieId, String worldName, long remainingSeconds, long nowMs) {
            if (playerId == null || zombieId == null || nowMs < 0L
                    || !expectedWorld.equals(worldName) || remainingSeconds <= 0L) return false;
            prune(nowMs);
            if (!episodes.containsKey(playerId) && episodes.size() >= MAX_EPISODES) evictOldestEpisode();
            long windowSeconds = Math.min(remainingSeconds, MAX_EPISODE_WINDOW_SECONDS);
            long expiresAtMs = nowMs + windowSeconds * 1_000L;
            episodes.put(playerId, new Episode(nowMs, windowSeconds, expiresAtMs));
            return true;
        }

        /**
         * Evaluates one real treatment attempt. A failed precheck never consumes or claims the episode. A
         * confirmed cure ({@code !stillInfected}) always clears it. A remaining-time reset/increase,
         * wall-clock mismatch or expiry clears/ignores stale provenance. One passing attempt creates a
         * short-lived claim; the same episode can never create a second claim after confirmation,
         * conservative claim forfeiture or expiry.
         */
        boolean authorizeTreatment(UUID playerId, boolean infectedBefore, long remainingSecondsBefore,
                                   boolean stillInfected, long actualRemainingSeconds, long nowMs) {
            if (playerId == null || nowMs < 0L) return false;
            if (!stillInfected) {
                episodes.remove(playerId);
                return false;
            }
            if (!infectedBefore || remainingSecondsBefore <= 0L) return false;
            prune(nowMs);
            Episode episode = episodes.get(playerId);
            if (episode == null || episode.consumed) return false;
            if (episode.claimStartedAtMs >= 0L) {
                if (nowMs < episode.claimStartedAtMs) {
                    episodes.remove(playerId);
                    return false;
                }
                if (nowMs - episode.claimStartedAtMs <= TREATMENT_CLAIM_TTL_MS) return false;
                // No confirmation arrived: conservatively forfeit the one episode rather than reopen it.
                episode.consumed = true;
                episode.claimStartedAtMs = -1L;
                episode.claimedRemainingSeconds = -1L;
                return false;
            }
            if (actualRemainingSeconds <= 0L) return false;
            long elapsedMs = nowMs - episode.observedAtMs;
            if (elapsedMs < 0L || nowMs > episode.expiresAtMs || elapsedMs > MAX_EPISODE_WINDOW_MS) {
                episodes.remove(playerId);
                return false;
            }
            if (Math.abs(actualRemainingSeconds - remainingSecondsBefore) > SNAPSHOT_REMAINING_TOLERANCE_SECONDS) {
                return false; // inconsistent live reads: precheck failure, preserve until a clean read
            }
            if (actualRemainingSeconds > episode.observedRemainingSeconds) {
                episodes.remove(playerId); // remaining went up: old episode cannot describe this infection
                return false;
            }
            long elapsedCeilSeconds = (elapsedMs + 999L) / 1_000L;
            long maxPlausibleRemaining = episode.observedRemainingSeconds - elapsedCeilSeconds
                    + DECAY_DRIFT_TOLERANCE_SECONDS;
            if (actualRemainingSeconds > maxPlausibleRemaining) {
                // An unobserved cure followed by a fresh/reset infection has a full timer that is too high
                // for the elapsed wall clock. Fail closed and discard the stale source.
                episodes.remove(playerId);
                return false;
            }
            episode.claimStartedAtMs = nowMs;
            episode.claimedRemainingSeconds = remainingSecondsBefore; // token visible to Root before snapshot
            return true;
        }

        /** Root confirms an actual credited treatment; only the matching live claim may become consumed. */
        boolean confirmTreatment(UUID playerId, long claimedRemainingSeconds) {
            if (playerId == null || claimedRemainingSeconds <= 0L) return false;
            Episode episode = episodes.get(playerId);
            if (episode == null || episode.consumed || episode.claimStartedAtMs < 0L
                    || episode.claimedRemainingSeconds != claimedRemainingSeconds) return false;
            episode.consumed = true;
            episode.claimStartedAtMs = -1L;
            episode.claimedRemainingSeconds = -1L;
            return true;
        }

        /** Root releases only a pre-effective-use rejection; a consumed/forfeited/other claim is untouched. */
        boolean releaseUnconfirmedTreatment(UUID playerId, long claimedRemainingSeconds) {
            if (playerId == null || claimedRemainingSeconds <= 0L) return false;
            Episode episode = episodes.get(playerId);
            if (episode == null || episode.consumed || episode.claimStartedAtMs < 0L
                    || episode.claimedRemainingSeconds != claimedRemainingSeconds) return false;
            episode.claimStartedAtMs = -1L;
            episode.claimedRemainingSeconds = -1L;
            return true;
        }

        void clearPlayer(UUID playerId) {
            if (playerId == null) return;
            episodes.remove(playerId);
            Iterator<Map.Entry<IdentityWeakKey, Pending>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                if (playerId.equals(it.next().getValue().playerId)) it.remove();
            }
        }

        void clearAll() {
            pending.clear();
            episodes.clear();
        }

        void prune(long nowMs) {
            prunePending(nowMs);
            Iterator<Map.Entry<UUID, Episode>> it = episodes.entrySet().iterator();
            while (it.hasNext()) {
                Episode episode = it.next().getValue();
                if (nowMs < episode.observedAtMs || nowMs > episode.expiresAtMs) it.remove();
            }
        }

        int pendingCount() {
            return pending.size();
        }

        int episodeCount() {
            return episodes.size();
        }

        boolean hasEpisode(UUID playerId) {
            return playerId != null && episodes.containsKey(playerId);
        }

        boolean episodeConsumed(UUID playerId) {
            Episode episode = playerId == null ? null : episodes.get(playerId);
            return episode != null && episode.consumed;
        }

        boolean episodeClaimed(UUID playerId) {
            Episode episode = playerId == null ? null : episodes.get(playerId);
            return episode != null && !episode.consumed && episode.claimStartedAtMs >= 0L;
        }

        long episodeExpiresAtMs(UUID playerId) {
            Episode episode = playerId == null ? null : episodes.get(playerId);
            return episode == null ? -1L : episode.expiresAtMs;
        }

        private void prunePending(long nowMs) {
            Iterator<Map.Entry<IdentityWeakKey, Pending>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<IdentityWeakKey, Pending> entry = it.next();
                Pending observation = entry.getValue();
                if (entry.getKey().get() == null
                        || nowMs < observation.observedAtMs
                        || nowMs - observation.observedAtMs > PENDING_TTL_MS) it.remove();
            }
        }

        private void evictOldestPending() {
            Iterator<Map.Entry<IdentityWeakKey, Pending>> it = pending.entrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }

        private void evictOldestEpisode() {
            Iterator<Map.Entry<UUID, Episode>> it = episodes.entrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }

        static final class Pending {
            final UUID zombieId;
            final UUID playerId;
            final String worldName;
            final long observedAtMs;

            Pending(UUID zombieId, UUID playerId, String worldName, long observedAtMs) {
                this.zombieId = zombieId;
                this.playerId = playerId;
                this.worldName = worldName;
                this.observedAtMs = observedAtMs;
            }
        }

        private static final class Episode {
            final long observedAtMs;
            final long observedRemainingSeconds;
            final long expiresAtMs;
            boolean consumed;
            long claimStartedAtMs = -1L;
            long claimedRemainingSeconds = -1L;

            Episode(long observedAtMs, long observedRemainingSeconds, long expiresAtMs) {
                this.observedAtMs = observedAtMs;
                this.observedRemainingSeconds = observedRemainingSeconds;
                this.expiresAtMs = expiresAtMs;
            }
        }

        private static final class IdentityWeakKey extends WeakReference<Object> {
            private final int hash;

            IdentityWeakKey(Object referent) {
                super(referent);
                this.hash = System.identityHashCode(referent);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof IdentityWeakKey key)) return false;
                Object mine = get();
                return mine != null && mine == key.get();
            }
        }
    }
}
