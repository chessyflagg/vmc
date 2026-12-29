package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.deleted.xapocalypse.xApocalypseUtils.ZombieType;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionSpawnBudget;
import io.wasteland.progression.later.LaterCombatPolicy;
import io.wasteland.progression.later.LaterEvidence.EliteContributionReceipt;
import io.wasteland.progression.later.LaterEvidence.EliteMobEvidence;
import io.wasteland.progression.season.SeasonDefensePolicy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.entity.EntityTransformEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * One bounded, readable native controlled elite/miniboss event for the frozen C11/C15/C16 goals.
 *
 * <p>It reuses the existing single global {@link RegionSpawnBudget} activity lease (reserved budget
 * 1, released on every completion/abort/close path via {@link DefenseLeaseRelease}), the shared
 * {@link RegionQueryService} public-core binding and real native xApocalypse zombies with the frozen
 * own PDC tag ({@code wastelandprogression:event_mob}). It does not need MythicMobs, never force-loads
 * chunks, never edits blocks or private structures, only spawns on already-loaded unclaimed public-core
 * chunks, cancels interaction with bystanders/non-participants, and uses a small explicit two-phase
 * single-target plan (no artificial HP inflation, no extra mechanic framework).
 *
 * <p>All real participants' post-mitigation effective damage is accumulated (capped at remaining HP,
 * legal participants only, final hit never exclusive) into deterministic integer units. Completion is
 * delivered ONLY after the lease has been genuinely released, as an immutable
 * {@link EliteContributionReceipt}; no caller-supplied amount or top-killer shortcut exists.
 */
final class LaterEliteEvent implements Listener {
    /** Read by CombatLootService to distinguish the existing C16 boss phase from ordinary controlled elites. */
    static final NamespacedKey EVENT_GOAL_KEY=NamespacedKey.fromString("wastelandprogression:event_goal");
    static final long JOIN_MS = 10_000L;
    static final long NEXT_PHASE_MS = 4_000L;
    static final long RETRY_MS = 60_000L;
    static final int TOTAL_PHASES = 2;
    static final int MAX_VARIANT_ROLLS = 16;

    private static final double ARENA_RADIUS = 12.0;
    private static final double ARENA_VERTICAL = 5.0;
    private static final double MOB_VERTICAL = 7.0;
    private static final double PLAYER_CLEARANCE_SQ = 12.25;

    interface CompletionPort {
        boolean confirm(EliteContributionReceipt receipt);
    }

    private final JavaPlugin plugin;
    private final xApocalypse xa;
    private final RegionQueryService regions;
    private final RegionSpawnBudget budget;
    private final String world;
    private final String siteId;
    private final LaterCombatPolicy.EliteTarget target;
    private final Set<String> allowedVariants;
    private final int centerX;
    private final int centerY;
    private final int centerZ;
    private final Predicate<RegionSnapshot> siteAllowed;
    private final Predicate<Player> eligiblePlayer;
    private final BooleanSupplier safe;
    private final CompletionPort completion;
    private final NamespacedKey mobKey;
    private final String token;
    private final UUID eventId;
    private final long createdAtMs;
    private final long joinDeadlineMs;
    private final long deadlineMs;
    private final LinkedHashSet<UUID> joined = new LinkedHashSet<>();
    private final LinkedHashMap<UUID, Zombie> alive = new LinkedHashMap<>();
    private final LinkedHashMap<UUID, String> aliveVariant = new LinkedHashMap<>();
    private final LinkedHashMap<UUID, EliteMobEvidence> allMobs = new LinkedHashMap<>();
    private final LinkedHashMap<UUID, Double> effectiveDamage = new LinkedHashMap<>();

    private String leaseId;
    private long combatStartedAtMs;
    private long nextPhaseAtMs;
    private int spawnedPhases;
    private BukkitTask tickTask;
    private boolean closed;
    private boolean failed;
    private boolean completing;

    LaterEliteEvent(JavaPlugin plugin, xApocalypse xa, RegionQueryService regions, RegionSpawnBudget budget,
                    String world, String siteId, LaterCombatPolicy.EliteTarget target,
                    int centerX, int centerY, int centerZ,
                    Predicate<RegionSnapshot> siteAllowed, Predicate<Player> eligiblePlayer,
                    BooleanSupplier safe, CompletionPort completion, UUID eventId, UUID starter) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.xa = Objects.requireNonNull(xa, "xa");
        this.regions = Objects.requireNonNull(regions, "regions");
        this.budget = Objects.requireNonNull(budget, "budget");
        this.world = Objects.requireNonNull(world, "world");
        this.siteId = Objects.requireNonNull(siteId, "siteId");
        this.target = Objects.requireNonNull(target, "target");
        this.allowedVariants = Set.copyOf(target.variantPool());
        this.centerX = centerX;
        this.centerY = centerY;
        this.centerZ = centerZ;
        this.siteAllowed = Objects.requireNonNull(siteAllowed, "siteAllowed");
        this.eligiblePlayer = Objects.requireNonNull(eligiblePlayer, "eligiblePlayer");
        this.safe = Objects.requireNonNull(safe, "safe");
        this.completion = Objects.requireNonNull(completion, "completion");
        this.mobKey = Objects.requireNonNull(NamespacedKey.fromString(target.mobTagPdc()), "mobKey");
        this.token = UUID.randomUUID().toString();
        this.eventId = Objects.requireNonNull(eventId, "eventId");
        if (starter == null) throw new IllegalArgumentException("starter");
        this.joined.add(starter);
        this.createdAtMs = System.currentTimeMillis();
        this.joinDeadlineMs = createdAtMs + JOIN_MS;
        this.nextPhaseAtMs = joinDeadlineMs;
        this.deadlineMs = joinDeadlineMs + LaterCombatPolicy.MAX_ELITE_DURATION_MS + 1_000L;
    }

    /** Acquires the single global lease and starts the 1s ticker/listener; all-or-nothing fail-closed. */
    boolean start() {
        if (closed) return false;
        if (budget.activeLease().isPresent()) return false;
        try {
            long ttl = Math.max(1_000L, deadlineMs - System.currentTimeMillis());
            var acquired = budget.tryAcquireActivityLease(siteId, token, 1, ttl);
            if (acquired.isEmpty() || acquired.get().reservedBudget() != 1) {
                if (acquired.isPresent()) {
                    try { budget.releaseActivityLease(acquired.get().leaseId()); } catch (RuntimeException | LinkageError ignored) {}
                }
                return false;
            }
            this.leaseId = acquired.get().leaseId();
            plugin.getServer().getPluginManager().registerEvents(this, plugin);
            this.tickTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tickSafely, 20L, 20L);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            failed = true;
            plugin.getLogger().warning("LATER_ELITE_START_FAILED " + ex.getClass().getSimpleName());
            close();
            return false;
        }
    }

    boolean running() {
        return !closed && !failed && leaseId != null;
    }

    boolean isClosed() {
        return closed;
    }

    UUID eventId() {
        return eventId;
    }

    String token() {
        return token;
    }

    String leaseId() {
        return leaseId;
    }

    Set<UUID> joinedSnapshot() {
        return Set.copyOf(joined);
    }

    String statusText() {
        if (closed) return "§7受控精英事件已结束。";
        return "§6受控精英 §f" + target.goalId() + " 阶段 " + spawnedPhases + "/" + TOTAL_PHASES
                + " 存活 " + alive.size() + " 参战 " + joined.size() + " 租约=" + (leaseId == null ? "无" : "已持有");
    }

    boolean join(Player player) {
        if (closed || completing || player == null || spawnedPhases > 0) return false;
        if (System.currentTimeMillis() >= joinDeadlineMs) return false;
        if (joined.contains(player.getUniqueId()) || joined.size() >= LaterCombatPolicy.MAX_PARTICIPANTS) return false;
        if (!nearCenter(player)) return false;
        joined.add(player.getUniqueId());
        player.sendMessage("§a已加入受控精英事件，留在公共站点范围内。");
        return true;
    }

    boolean leave(Player player) {
        if (closed || player == null) return false;
        if (joined.remove(player.getUniqueId())) {
            player.sendMessage("§7已退出受控精英事件（事件将安全取消并释放租约）。");
            abort("队员退出");
            return true;
        }
        return false;
    }

    void abortManual() {
        abort("手动取消");
    }

    // ------------------------------------------------------------------ tick / state machine

    private boolean available() {
        if (closed || failed || leaseId == null) return false;
        try {
            return budget.activeLease().filter(l -> l.leaseId().equals(leaseId)).isPresent();
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private void tickSafely() {
        if (closed) return;
        try {
            tick();
        } catch (RuntimeException | LinkageError ex) {
            failed = true;
            plugin.getLogger().warning("LATER_ELITE_ISOLATED " + ex.getClass().getSimpleName());
            abort("内部校验失败");
        }
    }

    private void tick() {
        if (closed || completing) return;
        long now = System.currentTimeMillis();
        if (now >= deadlineMs) {
            abort("超时");
            return;
        }
        RegionSnapshot r = regions.getRegion(siteId).orElse(null);
        if (r == null || !r.world().equals(world) || r.centerX() != centerX
                || r.centerY() != centerY || r.centerZ() != centerZ
                || !siteAllowed.test(r) || !safe.getAsBoolean()) {
            abort("现场条件改变或环境不安全");
            return;
        }
        if (!available()) {
            abort("租约中断");
            return;
        }
        List<Player> present = present();
        if (present.isEmpty() || joined.size() != present.size()) {
            abort("参战成员离场/退出");
            return;
        }
        for (Zombie z : alive.values()) {
            if (!z.isValid() || !belongs(z) || !insideArena(z.getLocation()) || !publicChunk(z.getLocation())) {
                abort("精英目标离开公共据点或失效");
                return;
            }
        }
        if (spawnedPhases == 0 && now < joinDeadlineMs) return;
        if (spawnedPhases >= TOTAL_PHASES) {
            if (alive.isEmpty() && allMobs.size() == TOTAL_PHASES) finish();
            return;
        }
        if (!alive.isEmpty()) return;
        if (now < nextPhaseAtMs) return;
        if (!spawnPhase(present)) {
            abort("无法生成合法原生精英目标");
            return;
        }
        spawnedPhases++;
        nextPhaseAtMs = Long.MAX_VALUE;
        if (spawnedPhases == 1) combatStartedAtMs = now;
        notifyMembers("§c【受控精英】第 " + spawnedPhases + "/" + TOTAL_PHASES + " 阶段目标出现，击退它。");
    }

    private List<Player> present() {
        List<Player> out = new ArrayList<>();
        for (UUID id : joined) {
            Player p = plugin.getServer().getPlayer(id);
            if (nearCenter(p)) out.add(p);
        }
        return out;
    }

    private boolean nearCenter(Player p) {
        if (p == null || !eligiblePlayer.test(p) || !p.isOnline() || p.isDead()
                || p.getGameMode() != GameMode.SURVIVAL) return false;
        Location l = p.getLocation();
        if (l.getWorld() == null || !world.equals(l.getWorld().getName())) return false;
        double dx = l.getX() - centerX - 0.5;
        double dz = l.getZ() - centerZ - 0.5;
        return dx * dx + dz * dz <= ARENA_RADIUS * ARENA_RADIUS
                && Math.abs(l.getY() - centerY) <= ARENA_VERTICAL
                && publicChunk(l);
    }

    private boolean participant(Player p) {
        return p != null && joined.contains(p.getUniqueId()) && nearCenter(p);
    }

    private boolean insideArena(Location l) {
        if (l == null || l.getWorld() == null || !world.equals(l.getWorld().getName())) return false;
        double dx = l.getX() - centerX - 0.5;
        double dz = l.getZ() - centerZ - 0.5;
        return dx * dx + dz * dz <= ARENA_RADIUS * ARENA_RADIUS
                && Math.abs(l.getY() - centerY) <= MOB_VERTICAL;
    }

    /** Public-core only, already-loaded chunk only, never a non-admin private claim (no force-load). */
    private boolean publicChunk(Location l) {
        if (l == null || l.getWorld() == null || !world.equals(l.getWorld().getName())) return false;
        int cx = l.getBlockX() >> 4;
        int cz = l.getBlockZ() >> 4;
        if (!regions.isProtectedCoreChunk(world, cx, cz) || !l.getWorld().isChunkLoaded(cx, cz)) return false;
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

    // ------------------------------------------------------------------ spawn (bounded, real native variant)

    private List<Location> positions(int count, List<Player> members) {
        World w = plugin.getServer().getWorld(world);
        if (w == null) return List.of();
        List<Location> out = new ArrayList<>();
        for (int dx = -9; dx <= 9; dx++) {
            for (int dz = -9; dz <= 9; dz++) {
                int dd = dx * dx + dz * dz;
                if (dd < 16 || dd > 100) continue;
                for (int dy = -2; dy <= 2; dy++) {
                    Location l = new Location(w, centerX + dx + 0.5, centerY + dy, centerZ + dz + 0.5);
                    if (!publicChunk(l) || regions.isProtectedAnchor(l)
                            || regions.isProtectedAnchor(l.clone().add(0, -1, 0))) continue;
                    Block floor = l.clone().add(0, -1, 0).getBlock();
                    Block feet = l.getBlock();
                    Block head = l.clone().add(0, 1, 0).getBlock();
                    if (!floor.getType().isSolid() || !feet.isPassable() || !head.isPassable()
                            || feet.isLiquid() || head.isLiquid()) continue;
                    boolean nearPlayer = false;
                    for (Player p : members) {
                        Location pl = p.getLocation();
                        if (pl.getWorld() != null && pl.getWorld().equals(w) && pl.distanceSquared(l) < PLAYER_CLEARANCE_SQ) {
                            nearPlayer = true;
                            break;
                        }
                    }
                    if (nearPlayer) continue;
                    boolean tooClose = false;
                    for (Location existing : out) {
                        if (existing.distanceSquared(l) < 4.0) { tooClose = true; break; }
                    }
                    if (tooClose) continue;
                    out.add(l);
                    break;
                }
                if (out.size() >= count) return List.copyOf(out);
            }
        }
        return List.of();
    }

    private boolean spawnPhase(List<Player> present) {
        if (present.isEmpty()) return false;
        World w = plugin.getServer().getWorld(world);
        if (w == null) return false;
        try {
            if (xa.getUtils().countManagedZombies(w) + 1 > budget.currentGlobalCap()) return false;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
        List<Location> locations = positions(1, present);
        if (locations.isEmpty()) return false;
        Location loc = locations.get(0);
        // Bounded re-rolls: assignZombieType is the only verified native API; the actual native type is
        // read back with getZombieType and must be in the frozen variant pool, otherwise the candidate is
        // removed (no fake variant, no lowered pool check, no unbounded spawning).
        for (int attempt = 0; attempt < MAX_VARIANT_ROLLS; attempt++) {
            Zombie z;
            try {
                z = w.spawn(loc, Zombie.class, CreatureSpawnEvent.SpawnReason.CUSTOM, false, mob -> {
                    mob.getPersistentDataContainer().set(mobKey, PersistentDataType.STRING, token);
                    mob.getPersistentDataContainer().set(EVENT_GOAL_KEY, PersistentDataType.STRING, target.goalId());
                    mob.setPersistent(false);
                    mob.setRemoveWhenFarAway(true);
                    mob.setBaby(false);
                    mob.setCanBreakDoors(false);
                    mob.setCanPickupItems(false);
                    mob.setShouldBurnInDay(false);
                    mob.customName(Component.text("受控精英", NamedTextColor.RED));
                    mob.setCustomNameVisible(true);
                    if (mob.getEquipment() != null) mob.getEquipment().clear();
                });
            } catch (RuntimeException | LinkageError ex) {
                plugin.getLogger().warning("LATER_ELITE_SPAWN_FAILED " + ex.getClass().getSimpleName());
                return false;
            }
            if (z == null || !z.isValid()) return false;
            String variant = null;
            boolean managed = false;
            try {
                xa.getUtils().assignZombieType(z);
                ZombieType type = xa.getUtils().getZombieType(z);
                variant = type == null ? null : type.name();
                managed = xa.getUtils().isManagedZombie(z);
            } catch (RuntimeException | LinkageError ex) {
                variant = null;
            }
            if (managed && variant != null && allowedVariants.contains(variant)) {
                UUID id = z.getUniqueId();
                alive.put(id, z);
                aliveVariant.put(id, variant);
                try {
                    z.setTarget(present.get(0));
                } catch (RuntimeException | LinkageError ignored) {
                    // Target selection is best-effort; damage accounting/aggregation is target-agnostic.
                }
                return true;
            }
            try { z.remove(); } catch (RuntimeException | LinkageError ignored) {}
        }
        return false;
    }

    // ------------------------------------------------------------------ completion / abort / cleanup

    private void finish() {
        if (closed || completing) return;
        completing = true;
        try {
            if (spawnedPhases != TOTAL_PHASES || !alive.isEmpty() || allMobs.size() != TOTAL_PHASES) {
                abort("阶段未完成");
                return;
            }
            if (effectiveDamage.isEmpty()) {
                abort("缺少真实有效伤害贡献");
                return;
            }
            LinkedHashMap<UUID, Integer> weights = new LinkedHashMap<>();
            long total = 0L;
            for (var entry : effectiveDamage.entrySet()) {
                UUID player = entry.getKey();
                if (player == null || !joined.contains(player)) continue;
                double damage = entry.getValue() == null ? 0.0 : entry.getValue();
                int units = LaterCombatPolicy.effectiveDamageUnits(damage);
                if (units <= 0) continue;
                weights.put(player, units);
                total += units;
                if (total > LaterCombatPolicy.MAX_ELITE_DAMAGE_UNITS) {
                    abort("有效伤害权重越界");
                    return;
                }
            }
            if (weights.isEmpty()) {
                abort("缺少真实有效伤害贡献");
                return;
            }
            long completedAt = System.currentTimeMillis();
            if (combatStartedAtMs <= 0L || completedAt < combatStartedAtMs
                    || completedAt - combatStartedAtMs > LaterCombatPolicy.MAX_ELITE_DURATION_MS) {
                abort("战斗时长越界");
                return;
            }
            String releasedLeaseId = leaseId;
            if (!releaseLease()) {
                abort("租约清理失败");
                return;
            }
            // Lease is genuinely released BEFORE the receipt is delivered; authority can verify that.
            EliteContributionReceipt receipt = new EliteContributionReceipt(
                    eventId, target.goalId(), target.siteRef(), world, target.leaseServiceRef(), releasedLeaseId,
                    target.mobTagPdc(), List.copyOf(allMobs.values()), Set.copyOf(joined), weights,
                    combatStartedAtMs, completedAt);
            boolean accepted;
            try {
                accepted = completion.confirm(receipt);
            } catch (RuntimeException | LinkageError ex) {
                failed = true;
                plugin.getLogger().warning("LATER_ELITE_CONFIRM_FAILED " + ex.getClass().getSimpleName());
                accepted = false;
            }
            if (accepted) announceSuccess(receipt);
            else abort("精英回执未被共享账本确认");
        } catch (RuntimeException | LinkageError ex) {
            failed = true;
            plugin.getLogger().warning("LATER_ELITE_FINISH_FAILED " + ex.getClass().getSimpleName());
            abort("内部校验失败");
        } finally {
            completing = false;
        }
    }

    private void announceSuccess(EliteContributionReceipt receipt) {
        try {
            for (UUID id : receipt.participants()) {
                Player p = plugin.getServer().getPlayer(id);
                if (p != null) p.sendMessage("§a【受控精英】事件成功，已按真实有效伤害权重计入共享目标。");
            }
            plugin.getLogger().info("LATER_ELITE_COMPLETE goal=" + target.goalId() + " event=" + receipt.eventId()
                    + " mobs=" + receipt.mobs().size() + " contributors=" + receipt.effectiveDamageUnits().size()
                    + " weights=" + receipt.effectiveDamageUnits());
        } catch (RuntimeException | LinkageError ex) {
            failed = true;
            plugin.getLogger().warning("LATER_ELITE_NOTIFY_FAILED " + ex.getClass().getSimpleName());
        } finally {
            close();
        }
    }

    private void notifyMembers(String text) {
        for (UUID id : joined) {
            Player p = plugin.getServer().getPlayer(id);
            if (p != null) p.sendMessage(text);
        }
    }

    void abort(String reason) {
        if (closed) return;
        try {
            notifyMembers("§e【受控精英】事件已取消：" + reason + "。本次不计分，可稍后重试。");
        } catch (RuntimeException | LinkageError ex) {
            failed = true;
            plugin.getLogger().warning("LATER_ELITE_NOTIFY_FAILED " + ex.getClass().getSimpleName());
        }
        plugin.getLogger().info("LATER_ELITE_ABORT " + reason + " goal=" + target.goalId());
        close();
    }

    private boolean releaseLease() {
        if (leaseId == null) return true;
        String id = leaseId;
        leaseId = null;
        boolean released = DefenseLeaseRelease.release(budget, id,
                reason -> plugin.getLogger().warning("LATER_ELITE_LEASE_RELEASE_FAILED " + reason));
        if (!released) failed = true;
        return released;
    }

    private void cleanupMobs() {
        try {
            for (Zombie z : alive.values()) {
                if (z.isValid() && belongs(z)) z.remove();
            }
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("LATER_ELITE_MOB_CLEANUP_FAILED " + ex.getClass().getSimpleName());
        }
        alive.clear();
        aliveVariant.clear();
    }

    void close() {
        if (closed) return;
        closed = true;
        try {
            if (tickTask != null) tickTask.cancel();
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("LATER_ELITE_TASK_CANCEL_FAILED " + ex.getClass().getSimpleName());
        }
        tickTask = null;
        try {
            HandlerList.unregisterAll(this);
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("LATER_ELITE_UNREGISTER_FAILED " + ex.getClass().getSimpleName());
        }
        boolean released = releaseLease();
        cleanupMobs();
        joined.clear();
        effectiveDamage.clear();
        if (!released) plugin.getLogger().warning("LATER_ELITE_CLOSE_LEASE_FAILED");
    }

    // ------------------------------------------------------------------ listeners

    private boolean owned(Entity e) {
        return e != null && e.getPersistentDataContainer().has(mobKey, PersistentDataType.STRING);
    }

    private boolean belongs(Entity e) {
        return owned(e) && token.equals(e.getPersistentDataContainer().get(mobKey, PersistentDataType.STRING));
    }

    private static UUID lastPlayerDamagerId(EntityDamageEvent event) {
        if (!(event instanceof EntityDamageByEntityEvent by)) return null;
        Entity damager = by.getDamager();
        if (damager instanceof Projectile p && p.getShooter() instanceof Entity shooter) damager = shooter;
        return damager instanceof Player p ? p.getUniqueId() : null;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void target(EntityTargetLivingEntityEvent e) {
        if (closed) return;
        if (owned(e.getEntity()) && e.getTarget() != null
                && (!belongs(e.getEntity()) || !(e.getTarget() instanceof Player p) || !participant(p))) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void mobAttack(EntityDamageByEntityEvent e) {
        if (closed) return;
        Entity attacker = e.getDamager();
        if (attacker instanceof Projectile q && q.getShooter() instanceof Entity s) attacker = s;
        if (!owned(attacker)) return;
        if (!belongs(attacker) || !(e.getEntity() instanceof Player p) || !participant(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        if (closed) return;
        Entity victim = e.getEntity();
        if (!owned(victim)) return;
        if (!belongs(victim) || !(victim instanceof Zombie z) || !alive.containsKey(z.getUniqueId())) {
            e.setCancelled(true);
            return;
        }
        if (!(e instanceof EntityDamageByEntityEvent by)) {
            e.setCancelled(true);
            return;
        }
        Entity damager = by.getDamager();
        if (damager instanceof Projectile p && p.getShooter() instanceof Entity shooter) damager = shooter;
        if (!(damager instanceof Player p) || !participant(p)) {
            e.setCancelled(true);
            return;
        }
        Location loc = z.getLocation();
        if (!insideArena(loc) || !publicChunk(loc)) {
            e.setCancelled(true);
            return;
        }
        // Post-mitigation final damage, capped at remaining HP; every legal participant hit counts
        // (never final-hit exclusive and never above the real remaining health).
        double effective = Math.min(Math.max(0.0, by.getFinalDamage()), Math.max(0.0, z.getHealth()));
        if (effective > 0.0) effectiveDamage.merge(p.getUniqueId(), effective, Double::sum);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void changed(EntityChangeBlockEvent e) {
        if (closed) return;
        if (owned(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void transform(EntityTransformEvent e) {
        if (closed) return;
        if (owned(e.getEntity())) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void death(EntityDeathEvent e) {
        if (closed) return;
        var z = e.getEntity();
        if (!owned(z)) return;
        e.getDrops().clear();
        e.setDroppedExp(0);
        if (!belongs(z)) return;
        UUID id = z.getUniqueId();
        String variant = aliveVariant.remove(id);
        if (variant == null) return;
        alive.remove(id);
        Player killer = z.getKiller();
        UUID last = lastPlayerDamagerId(z.getLastDamageCause());
        if (!SeasonDefensePolicy.isValidPlayerKill(last, killer == null ? null : killer.getUniqueId(), joined)) {
            failed = true;
            abort("精英击杀归属无效");
            return;
        }
        allMobs.put(id, new EliteMobEvidence(id, variant, true));
        if (alive.isEmpty()) nextPhaseAtMs = System.currentTimeMillis() + NEXT_PHASE_MS;
    }

    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent e) {
        if (closed) return;
        for (Zombie z : alive.values()) {
            Location l = z.getLocation();
            if (l.getWorld() != null && world.equals(l.getWorld().getName())
                    && (l.getBlockX() >> 4) == e.getChunk().getX()
                    && (l.getBlockZ() >> 4) == e.getChunk().getZ()) {
                abort("目标区块卸载");
                return;
            }
        }
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent e) {
        if (closed) return;
        for (Entity x : e.getChunk().getEntities()) {
            if (owned(x) && !belongs(x)) x.remove();
        }
    }
}
