package io.wasteland.progression.season;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.ayosynk.landClaimPlugin.LandClaimPlugin;
import org.ayosynk.landClaimPlugin.models.ClaimPlayer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Native 4.0.2 projection adapter; default OFF, no listeners/tasks or DB access.
 * Root baseline-52 confirmed the types, plugin-config path and getIfPresent cache-only lookup.
 * No loading getPlayer/getClaimPlayer/DAO access. Missing cache remains untrusted, never guessed zero.
 */
public final class LandClaimPermissionAdapter implements NativeLandEntitlementPort, AutoCloseable {
    public static final String NATIVE_VERSION = "4.0.2";
    public static final String LIMIT_PREFIX = "landclaim.limit.";
    public static final String ADMIN_PERMISSION = "landclaim.admin";
    public static final String CONFIG_BASE_PATH = "limits.chunkClaimLimit";
    public static final boolean DEFAULT_ENABLED = false;

    /** Trusted integration boundary. Must return null unless the real native cache entry is loaded. */
    @FunctionalInterface
    public interface CacheOnlyAccess {
        ClaimPlayer peekLoaded(LandClaimPlugin nativePlugin, UUID player);
    }
    private record Owned(Player player, PermissionAttachment attachment, int node) {}
    // Bukkit recreates effective-permission info on recalculation. Retaining this exact self-info
    // detects even an external same-name node masked by ours. Missing/replaced info forces detach.
    private final Map<UUID, PermissionAttachmentInfo> verifiedSelfInfo = new HashMap<>();
    private PermissionAttachmentInfo selfInfo(Player player, Owned owned) {
        for (PermissionAttachmentInfo info : player.getEffectivePermissions())
            if (info.getAttachment() == owned.attachment() && info.getPermission().equals(LIMIT_PREFIX + owned.node()))
                return info;
        return null;
    }
    private final JavaPlugin owner;
    private final boolean enabled;
    private final CacheOnlyAccess cacheOnly;
    private final Map<UUID, Owned> own = new HashMap<>();
    private final Map<UUID, Snapshot> observed = new HashMap<>();

    public LandClaimPermissionAdapter(JavaPlugin owner) {
        this(owner, DEFAULT_ENABLED, (lc, uuid) -> null);
    }
    /** Explicit opt-in with Root-confirmed 4.0.2 cache-only binding. */
    public LandClaimPermissionAdapter(JavaPlugin owner, boolean enabled) {
        this(owner, enabled, (lc, uuid) -> lc.getCacheManager() == null || lc.getCacheManager().getPlayerCache() == null ? null : lc.getCacheManager().getPlayerCache().getIfPresent(uuid));
    }
    public LandClaimPermissionAdapter(JavaPlugin owner, boolean enabled, CacheOnlyAccess cacheOnly) {
        this.owner = Objects.requireNonNull(owner);
        this.enabled = enabled;
        this.cacheOnly = Objects.requireNonNull(cacheOnly);
    }
    public boolean enabled() { return enabled; }
    @Override public boolean planningAvailable() {
        try { return enabled && Bukkit.isPrimaryThread() && supported(nativePlugin()); }
        catch (RuntimeException | LinkageError ex) { return false; }
    }
    private LandClaimPlugin nativePlugin() {
        Plugin raw = Bukkit.getPluginManager().getPlugin("LandClaimPlugin");
        return raw instanceof LandClaimPlugin lc && lc.isEnabled() ? lc : null;
    }
    private static boolean admin(Player p) { return p.isOp() || p.hasPermission(ADMIN_PERMISSION); }
    private static Player online(UUID id) {
        Player p = Bukkit.getPlayer(id);
        return p != null && p.isOnline() ? p : null;
    }
    private boolean supported(LandClaimPlugin lc) {
        return lc != null && NATIVE_VERSION.equals(lc.getPluginMeta().getVersion());
    }

    @Override public Observe observe(UUID id) {
        observed.remove(id);
        if (!enabled) return Observe.no(Status.GATE_OFF);
        if (!Bukkit.isPrimaryThread()) return Observe.no(Status.NOT_PRIMARY_THREAD);
        LandClaimPlugin lc = nativePlugin();
        if (lc == null) return Observe.no(Status.NATIVE_UNAVAILABLE);
        if (!supported(lc)) return Observe.no(Status.WRONG_VERSION);
        Player p = online(id);
        if (p == null) return Observe.no(Status.NOT_ONLINE);
        if (admin(p)) return Observe.no(Status.ADMIN);
        Owned old = own.get(id);
        int previous = old == null ? 0 : old.node();
        try {
            clear(id); // failure aborts the read; a self-node must never become a native baseline
            Snapshot s = readBaseline(lc, p);
            if (s == null) return new Observe(Status.UNTRUSTED, previous, null);
            // Restore the old projection before the coordinator may fsync its baseline. No detached
            // attachment is left across a disk write or scheduled task. apply rechecks after detaching.
            if (previous > 0 && s.total() < LandRewardAllocator.CAP)
                restore(id, Math.min(previous, LandRewardAllocator.CAP - s.bonus()));
            observed.put(id, s);
            return new Observe(Status.OK, previous, s);
        } catch (RuntimeException | LinkageError ex) {
            return new Observe(Status.UNTRUSTED, previous, null);
        }
    }

    private Snapshot readBaseline(LandClaimPlugin lc, Player p) { return readBaseline(lc, p, null); }

    // Fast path excludes ONLY our attachment by identity, without detaching it.
    private Snapshot readBaseline(LandClaimPlugin lc, Player p, Owned retained) {
        // Do NOT call a loading getter. No cache -> no getClaimLimit, no guessed zero bonus.
        ClaimPlayer cache = cacheOnly.peekLoaded(lc, p.getUniqueId());
        if (cache == null) return null;
        int bonus = cache.getBonusClaimBlocks();
        if (bonus < 0) return null;
        // Root javap-confirmed 4.0.2 configuration source (not JavaPlugin#getConfig).
        if (lc.getConfigManager() == null || lc.getConfigManager().getPluginConfig() == null || lc.getConfigManager().getPluginConfig().limits == null) return null;
        int configBase = lc.getConfigManager().getPluginConfig().limits.chunkClaimLimit;
        if (configBase < 0) return null;
        int base = configBase;
        for (PermissionAttachmentInfo info : p.getEffectivePermissions()) {
            if (retained != null && info.getAttachment() == retained.attachment()) continue;
            String name = info.getPermission();
            if (!name.startsWith(LIMIT_PREFIX)) continue;
            String suffix = name.substring(LIMIT_PREFIX.length());
            // Unknown native parsing behavior fails closed rather than undercounting an external right.
            if (!suffix.matches("[0-9]{1,10}")) return null;
            long n = Long.parseLong(suffix);
            if (n > Integer.MAX_VALUE) return null;
            base = Math.max(base, (int) n); // deliberately includes FALSE external nodes
        }
        long total = (long) base + bonus;
        if (total > Integer.MAX_VALUE) return null;
        var cm = lc.getClaimManager();
        if (cm == null || cacheOnly.peekLoaded(lc, p.getUniqueId()) != cache) return null;
        int byPlayer = cm.getClaimLimit(p);
        int byUuid = cm.getClaimLimit(p.getUniqueId());
        long expected = retained == null ? total : (long) Math.max(base, retained.node()) + bonus;
        if (cacheOnly.peekLoaded(lc, p.getUniqueId()) != cache || cache.getBonusClaimBlocks() != bonus
                || byPlayer != expected || byUuid != expected) return null;
        return new Snapshot(p.getUniqueId(), configBase, base, bonus, (int) total);
    }

    @Override public int unchangedEffective(UUID id, Snapshot baseline, long earned) {
        if (!planningAvailable()) return -1;
        Player p = online(id);
        if (p == null || admin(p)) return -1;
        Owned retained = own.get(id);
        if (retained != null && (verifiedSelfInfo.get(id) == null
                || selfInfo(p, retained) != verifiedSelfInfo.get(id))) return -1;
        // This is NOT new baseline evidence. Planning always forces a detached read because
        // Bukkit can hide an external same-name node underneath our own effective node.
        Snapshot now = readBaseline(nativePlugin(), p, retained);
        if (!baseline.equals(now)) return -1;
        int target = (int) Math.min(LandRewardAllocator.CAP, (long) now.total() + earned);
        if (retained == null) return earned == 0 || now.total() >= LandRewardAllocator.CAP ? now.total() : -1;
        if (retained.player() != p || retained.node() != target - now.bonus()) return -1;
        if (!Boolean.TRUE.equals(retained.attachment().getPermissions().get(LIMIT_PREFIX + retained.node()))) return -1;
        return target;
    }

    @Override public int apply(UUID id, int node, Snapshot baseline) {
        if (!enabled || !Bukkit.isPrimaryThread() || node <= 0 || baseline == null
                || !baseline.equals(observed.remove(id)) || !id.equals(baseline.player())) return -1;
        LandClaimPlugin lc = nativePlugin();
        Player p = online(id);
        if (!supported(lc) || p == null || admin(p)) return -1;
        try {
            clear(id);
            // Recheck ALL external rights immediately before application; still no own node installed.
            if (!baseline.equals(readBaseline(lc, p))) return -1;
            long expected = (long) Math.max(baseline.permissionBase(), node) + baseline.bonus();
            if (expected > LandRewardAllocator.CAP || expected <= baseline.total()) return -1;
            PermissionAttachment attachment = p.addAttachment(owner);
            if (attachment == null) return -1;
            own.put(id, new Owned(p, attachment, node)); // track BEFORE any fallible mutation
            attachment.setPermission(LIMIT_PREFIX + node, true);
            p.recalculatePermissions();
            ClaimPlayer cache = cacheOnly.peekLoaded(lc, id);
            if (cache == null || cache.getBonusClaimBlocks() != baseline.bonus()) throw new IllegalStateException("cache lost");
            int byPlayer = lc.getClaimManager().getClaimLimit(p);
            int byUuid = lc.getClaimManager().getClaimLimit(id);
            if (cacheOnly.peekLoaded(lc, id) != cache || cache.getBonusClaimBlocks() != baseline.bonus()
                    || byPlayer != expected || byUuid != expected) throw new IllegalStateException("dual read mismatch");
            verifiedSelfInfo.put(id, selfInfo(p, own.get(id)));
            return byPlayer;
        } catch (RuntimeException | LinkageError ex) {
            try { clear(id); } catch (RuntimeException | LinkageError cleanupFailure) {
                owner.getLogger().warning("P3 land attachment cleanup pending; no projection success reported");
            }
            return -1;
        }
    }

    @Override public void restore(UUID id, int previousNode) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("primary thread required");
        clear(id); // if cleanup throws, keep reference and NEVER stack another attachment
        Player p = online(id);
        if (!enabled || previousNode <= 0 || p == null || admin(p) || !supported(nativePlugin())) return;
        Snapshot current = readBaseline(nativePlugin(), p);
        if (current != null) {
            if (current.total() >= LandRewardAllocator.CAP) return;
            previousNode = Math.min(previousNode, LandRewardAllocator.CAP - current.bonus());
        }
        PermissionAttachment attachment = p.addAttachment(owner);
        if (attachment == null) return;
        own.put(id, new Owned(p, attachment, previousNode));
        try {
            attachment.setPermission(LIMIT_PREFIX + previousNode, true);
            p.recalculatePermissions();
        } catch (RuntimeException | LinkageError ex) {
            clear(id);
            throw ex;
        }
    }

    @Override public void clear(UUID id) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("primary thread required");
        verifiedSelfInfo.remove(id);
        observed.remove(id);
        Owned attachment = own.get(id);
        if (attachment == null) return;
        // Remove via the actual Player which owns the attachment, including the quit-event window.
        attachment.player().removeAttachment(attachment.attachment());
        attachment.player().recalculatePermissions();
        own.remove(id); // preserve reference on failure so cleanup can be retried, never set a FALSE node
    }
    @Override public void clearAll() {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("primary thread required");
        observed.clear();
        for (UUID id : new ArrayList<>(own.keySet())) {
            try { clear(id); }
            catch (RuntimeException | LinkageError ex) {
                owner.getLogger().warning("P3 land own-attachment cleanup failed; check native lifecycle");
            }
        }
    }
    @Override public void close() { clearAll(); }
}
