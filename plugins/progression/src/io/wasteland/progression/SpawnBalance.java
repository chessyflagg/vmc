package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import io.wasteland.progression.api.RegionSpawnBudget;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;

/**
 * Main-world native/horde guard & unified regional activity budget owner.
 * P1-A preserves P0 global spawn limits/periods unchanged while exposing
 * RegionSpawnBudget (max 1 concurrent regional activity lease within global cap)
 * and read-only restored safe-zone non-Blood-Moon suppression.
 */
final class SpawnBalance implements Listener, RegionSpawnBudget {
    static final int[] LIMIT = {12, 16, 24, 32}, PERIOD = {400, 200, 100, 60};
    static final int[] FARM_PERIOD = {5, 5, 5, 5}; // QA candidate; reviewed against farm tests before release.
    private static final NamespacedKey ORIGIN=NamespacedKey.fromString("wastelandprogression:p2_origin");
    private boolean farmBalanceEnabled;
    private int estimatedNatural;
    private long naturalReserveDenied, automatedDeathIgnored;
    private final xApocalypse xa;
    private final String worldName;
    private final IntSupplier cap;
    private final ChapterPressure.Gate chapterGate=new ChapterPressure.Gate();
    private long chapterDenied;
    private boolean chapterGateFault;
    private final LongSupplier clockMs;
    private final SpawnPressure pressure = new SpawnPressure();
    private Predicate<Location> restoredSafeZoneCheck;
    private ActivityLease currentLease;
    private int era = 0, lastTick = Integer.MIN_VALUE, estimated = 0;
    private long natural, horde, capDenied, quietDenied, regionSafeDenied, zones;

    SpawnBalance(xApocalypse xa, String worldName, IntSupplier cap) {
        this(xa, worldName, cap, System::currentTimeMillis);
    }

    SpawnBalance(xApocalypse xa, String worldName, IntSupplier cap, LongSupplier clockMs) {
        this.xa = xa;
        this.worldName = worldName;
        this.cap = cap;
        this.clockMs = clockMs;
    }

    void setRestoredSafeZoneCheck(Predicate<Location> restoredSafeZoneCheck) {
        this.restoredSafeZoneCheck = restoredSafeZoneCheck;
    }

    World world() { return xa.getServer().getWorld(worldName); }
    int era() { return era; }
    void setFarmBalanceEnabled(boolean enabled){farmBalanceEnabled=enabled;lastTick=Integer.MIN_VALUE;}
    int periodFor(int e){return (farmBalanceEnabled?FARM_PERIOD:PERIOD)[e];}
    ChapterPressure.Stage chapterStage(){return chapterGate.active();}
    boolean chapterGateFault(){return chapterGateFault;}
    void setChapterStage(ChapterPressure.Stage stage){if(chapterGateFault||stage.era()!=era)throw new IllegalStateException("chapter era mismatch/fault");chapterGate.apply(stage);}
    void clearChapterStage(){chapterGate.clear();}

    void apply(int e) {
        World w = world();
        if (w == null) throw new IllegalStateException("Missing campaign world " + worldName);
        w.setSpawnLimit(SpawnCategory.MONSTER, LIMIT[e]);
        w.setTicksPerSpawns(SpawnCategory.MONSTER, periodFor(e));
        if (!runtimeMatches(e)) throw new IllegalStateException("Natural spawning runtime mismatch");
        if(era!=e)chapterGate.clear();
        era = e;
        pressure.setEra(e);
        lastTick = Integer.MIN_VALUE;
    }

    boolean runtimeMatches(int e) {
        World w = world();
        return w != null && w.getSpawnLimit(SpawnCategory.MONSTER) == LIMIT[e]
                && w.getTicksPerSpawns(SpawnCategory.MONSTER) == periodFor(e);
    }

    static long now() { return System.nanoTime() / 1_000_000L; }
    static SpawnPressure.Point point(Location l) { return new SpawnPressure.Point(l.getX(), l.getY(), l.getZ()); }

    boolean relevant(CreatureSpawnEvent e) {
        return e.getEntity() instanceof Zombie && e.getLocation().getWorld().getName().equals(worldName);
    }

    boolean natural(CreatureSpawnEvent e) {
        return e.getSpawnReason() == CreatureSpawnEvent.SpawnReason.NATURAL
                || e.getSpawnReason() == CreatureSpawnEvent.SpawnReason.CHUNK_GEN;
    }

    boolean ordinaryHorde(CreatureSpawnEvent e) { return xa.getHordeManager().isPluginSpawning(); }

    // ==================== RegionSpawnBudget (Max 1 Concurrent Activity Lease) ====================

    @Override
    public int currentGlobalCap() {
        return Math.max(1, cap.getAsInt());
    }

    @Override
    public synchronized Optional<ActivityLease> activeLease() {
        long nowMs = clockMs.getAsLong();
        if (currentLease != null && currentLease.isExpired(nowMs)) {
            currentLease = null;
        }
        return Optional.ofNullable(currentLease);
    }

    @Override
    public synchronized Optional<ActivityLease> tryAcquireActivityLease(String regionId, String activityId, int requestedBudget, long ttlMs) {
        if (regionId == null || regionId.isBlank() || activityId == null || activityId.isBlank() || requestedBudget < 0 || ttlMs < 1000L) {
            return Optional.empty();
        }
        if (activeLease().isPresent()) {
            return Optional.empty(); // Hard cap: MAX_CONCURRENT_ACTIVITIES = 1
        }
        int globalCap = currentGlobalCap();
        // Reserve at most half of the global cap (never exceeding existing era cap)
        int maxAllowed = Math.max(1, globalCap / 2);
        if(chapterGate.active()!=null)maxAllowed=chapterGate.proposedEventBudget(globalCap,maxAllowed);
        int granted = Math.min(requestedBudget, maxAllowed);
        long nowMs = clockMs.getAsLong();
        ActivityLease lease = new ActivityLease(
                UUID.randomUUID().toString(), regionId, activityId, granted, nowMs, nowMs + Math.min(ttlMs, 1_800_000L));
        currentLease = lease;
        return Optional.of(lease);
    }

    @Override
    public synchronized boolean releaseActivityLease(String leaseId) {
        if (leaseId == null || currentLease == null || !currentLease.leaseId().equals(leaseId)) return false;
        currentLease = null;
        return true;
    }

    @Override
    public boolean isRestoredSafeZone(Location loc) {
        Predicate<Location> fn = restoredSafeZoneCheck;
        return fn != null && loc != null && fn.test(loc);
    }

    int effectiveOrdinaryCap() {
        int globalCap = currentGlobalCap();
        int reserved = activeLease().map(ActivityLease::reservedBudget).orElse(0);
        return Math.max(0, globalCap - reserved);
    }

    int effectiveChapterHordeCap(){
        var stage=chapterGate.active();
        if(stage==null)return effectiveOrdinaryCap();
        int reserved=activeLease().map(ActivityLease::reservedBudget).orElse(0);
        return ChapterPressure.effectiveHordeCap(stage,currentGlobalCap(),reserved);
    }
    // ==================== Event Guards ====================

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void guard(CreatureSpawnEvent e) {
        if (!relevant(e) || (!natural(e) && !ordinaryHorde(e))) return;
        World w = e.getLocation().getWorld();
        if (natural(e) && !xa.getUtils().isManagedZombie((Zombie) e.getEntity())) return;
        if (!xa.isBloodMoonActive(w)) {
            if (isRestoredSafeZone(e.getLocation())) {
                regionSafeDenied++;
                e.setCancelled(true);
                return;
            }
            if (pressure.sheltered(point(e.getLocation()), now())) {
                quietDenied++;
                e.setCancelled(true);
                return;
            }
        }
        int t = Bukkit.getCurrentTick();
        if (t != lastTick) {
            if(farmBalanceEnabled){estimated=0;estimatedNatural=0;for(Zombie z:w.getEntitiesByClass(Zombie.class))if(xa.getUtils().isManagedZombie(z)){estimated++;if(FarmBalancePolicy.countsAsNatural(z.getPersistentDataContainer().get(ORIGIN,org.bukkit.persistence.PersistentDataType.BYTE)))estimatedNatural++;}}
            else estimated = xa.getUtils().countManagedZombies(w);
            lastTick = t;
        }
        if (estimated >= effectiveOrdinaryCap()) {
            capDenied++;
            e.setCancelled(true);
            return;
        }
        if(farmBalanceEnabled&&natural(e)&&estimatedNatural>=FarmBalancePolicy.naturalAllowance(LIMIT[era],effectiveOrdinaryCap())){naturalReserveDenied++;e.setCancelled(true);return;}
        if(!natural(e)&&ordinaryHorde(e)&&chapterGate.active()!=null){
            try{if(!chapterGate.allow(true,xa.isBloodMoonActive(w),t,estimated,effectiveChapterHordeCap(),xa.getConfig().getInt("apocalypse-settings.max-single-horde-size",1))){chapterDenied++;e.setCancelled(true);}}
            catch(RuntimeException ex){chapterGate.clear();chapterGateFault=true;xa.getLogger().warning("Chapter pressure disabled after isolated guard error: "+ex.getClass().getSimpleName());}
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void accepted(CreatureSpawnEvent e) {
        if (!relevant(e)) return;
        boolean n = natural(e), h = ordinaryHorde(e);
        if (!n && !h) return;
        if (n && !xa.getUtils().isManagedZombie((Zombie) e.getEntity())) return;
        if(farmBalanceEnabled){e.getEntity().getPersistentDataContainer().set(ORIGIN,org.bukkit.persistence.PersistentDataType.BYTE,(byte)(n?1:2));if(n&&Bukkit.getCurrentTick()==lastTick)estimatedNatural++;}
        if (n) natural++;
        else {horde++;if(chapterGate.active()!=null){try{chapterGate.accepted(true,xa.isBloodMoonActive(e.getLocation().getWorld()),Bukkit.getCurrentTick());}catch(RuntimeException ex){chapterGate.clear();chapterGateFault=true;xa.getLogger().warning("Chapter pressure monitor disabled: "+ex.getClass().getSimpleName());}}}
        if (Bukkit.getCurrentTick() == lastTick) estimated++;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void killed(EntityDeathEvent e) {
        if (DefenseEvent.owned(e.getEntity()) || era >= 2 || !(e.getEntity() instanceof Zombie z) || !z.getWorld().getName().equals(worldName)
                || !xa.getUtils().isManagedZombie(z) || xa.isBloodMoonActive(z.getWorld())) return;
        if(farmBalanceEnabled&&e.getEntity().getLastDamageCause()!=null&&!FarmBalancePolicy.threatDeath(e.getEntity().getLastDamageCause().getCause().name())){automatedDeathIgnored++;return;}
        Location l = z.getLocation();
        boolean nearby = false;
        for (Player p : z.getWorld().getPlayers()) {
            if (p.getGameMode() != GameMode.SURVIVAL) continue;
            Location q = p.getLocation();
            double x = l.getX() - q.getX(), zz = l.getZ() - q.getZ();
            if (x * x + zz * zz <= 64 * 64 && Math.abs(l.getY() - q.getY()) <= 32) {
                nearby = true;
                break;
            }
        }
        if (nearby && pressure.death(point(l), now())) zones++;
    }

    void prune() {
        pressure.prune(now());
        activeLease();
    }

    String status() {
        World w = world();
        String leaseStr = activeLease().map(l -> l.regionId() + ":" + l.activityId() + "(" + l.reservedBudget() + ")").orElse("none");
        return "spawn-balance era=" + (era + 1) + " natural-limit=" + w.getSpawnLimit(SpawnCategory.MONSTER)
                + " period=" + w.getTicksPerSpawns(SpawnCategory.MONSTER)
                + " managed=" + xa.getUtils().countManagedZombies(w) + "/" + cap.getAsInt()
                + " natural-accepted=" + natural + " horde-accepted=" + horde
                + " chapter-stage=" + (chapterGate.active()==null?"base":(chapterGate.active().era()+1)+"-"+(chapterGate.active().step()+1))
                + " chapter-denied=" + chapterDenied
                + " farm-mode=" + farmBalanceEnabled + " natural-reserve-denied="+naturalReserveDenied+" automated-death-ignored="+automatedDeathIgnored
                + " cap-denied=" + capDenied + " quiet-denied=" + quietDenied
                + " region-safe-denied=" + regionSafeDenied
                + " quiet-zones=" + pressure.activeZones(now()) + " zones-created=" + zones
                + " activity-lease=" + leaseStr;
    }
}
