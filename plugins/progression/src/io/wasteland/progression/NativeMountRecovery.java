package io.wasteland.progression;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.rismr1.noblesteeds.api.NobleSteedsApi;
import com.rismr1.noblesteeds.api.NobleSteedsApiProvider;
import io.wasteland.progression.season.AccountEntitlementLedger;
import io.wasteland.progression.season.AccountEntitlementLedger.ConsumeTx;
import io.wasteland.progression.season.AccountEntitlementLedger.ConsumeTxState;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveOutcome;
import io.wasteland.progression.season.AccountEntitlementLedger.ReserveResult;
import io.wasteland.progression.season.CanonicalKV;
import io.wasteland.progression.season.DurableCanonicalStore;
import io.wasteland.progression.season.EraRankRewardRuntime;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedMementoReceipt;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.InputStreamReader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Narrow native reward-mount recovery bridge (NobleSteeds 2.0.0 public API only).
 *
 * Safety model:
 * - Only own immutable/DONE reward receipts from NativeMountRewards (ownChapterMountId / ownRankMountId).
 *   Ordinary captured mounts are never listed or eligible; logical mount UUID is the only identity.
 * - Public NobleSteedsApi.mount snapshot is the only native state truth; slot is read from the exact
 *   snapshot and is never used as identity. No native DB/private/internal access.
 * - Permission baseline: noblesteeds.revive must be registered PermissionDefault.FALSE and effectively
 *   false for the player. Temporary attachment is synchronous and always removed/recalculated in finally;
 *   the native plugin's exact PluginCommand("ns") is invoked directly (never Bukkit.dispatchCommand).
 * - One durable compact mount-state row per (logical mountId, original owner): first-free flag, dead flag,
 *   death timestamp, count, and at most one durable txn (intent/paid/commit timestamps + review state).
 * - First recovery per reward mount is free; later recoveries cost exactly 55 absolute XP points via
 *   calculateTotalExperiencePoints/setExperienceLevelAndProgress + checkable saveData, or 1 ledger coupon
 *   MOUNT_RESCUE_COUPON (reserveConsume -> commitConsume/releaseConsume). No lifetime cap.
 * - Every uncertain outcome is persisted as UNCERTAIN/RELEASING and fails closed for explicit console
 *   reconciliation; nothing is auto-refunded or auto-granted twice across restarts.
 * - No polling daemon: snapshots are only read on /wq mount commands, console reconcile, or the bounded
 *   2-5 second readback after an invoked native revive.
 */
final class NativeMountRecovery implements AutoCloseable {
    static final long COOLDOWN_MS = 30L * 60L * 1000L;
    static final int XP_COST = 55;
    static final String PERM_REVIVE = "noblesteeds.revive";
    static final String PERM_COMMAND = "noblesteeds.command";
    static final String STATUS_DEAD = "DEAD";
    static final String STATUS_ACTIVE = "ACTIVE";
    static final String VOUCHER_CHAPTER_DOMAIN = "p3-mount-rescue-chapter-v1:";
    static final String VOUCHER_LOOP_DOMAIN = "p3-mount-rescue-loop-v1:";
    private static final Set<String> LOOP_RESCUE_CATEGORIES = Set.of("weekly", "expedition", "exploration", "festival");
    private static final Set<String> NOTE_ALLOWED = Set.of("OK", "BASELINE_CHANGED", "ATTACH_NULL", "ATTACH_INEFFECTIVE",
            "CMD_PLUGIN_CHANGED", "ATTACH_PREP_THREW", "EXECUTE_THREW", "PERMISSION_NOT_RESTORED",
            "XP_CHARGE_UNCERTAIN", "COUPON_RESERVE_ERROR", "DUPLICATE_TX", "NOT_CONSUMABLE", "PLAYER_OFFLINE_XP_REFUND",
            "XP_API_UNAVAILABLE", "XP_REFUND_UNCERTAIN", "XP_PAYMENT_NOT_CONFIRMED", "COUPON_ALREADY_COMMITTED",
            "COUPON_RELEASED_BEFORE_COMMIT", "COUPON_TX_MISSING", "ACCOUNT_FAULT", "COUPON_COMMIT_ERROR",
            "ACCOUNT_FAULT_AFTER_COMMIT", "RELEASE_UNCERTAIN", "SNAPSHOT_NOT_ACTIVE", "READBACK_UNCERTAIN",
            "STATE_WRITE_FAILED", "MOUNT_ALREADY_ACTIVE", "PRECONDITION_CHANGED", "FAILED_CONFIRMED", "MANUAL_FAILED",
            "MANUAL_COMPENSATED", "MANUAL_NOT_CHARGED");

    enum Pay { FREE, XP, COUPON }

    enum Stage { INTENT, PAID, UNCERTAIN, RELEASING }

    enum ChargeOutcome { CHARGED, UNCHANGED, UNCERTAIN }

    record OwnedMount(UUID mountId, String label) {}

    record MountView(UUID mountId, UUID entityId, UUID ownerId, int slot, String status, double health) {}

    record NativeReady(Plugin noble, PluginCommand cmd) {}

    record CallResult(boolean invoked, boolean clean, String detail) {}

    static final class Txn {
        String id;
        Pay pay;
        Stage stage;
        long at;
        long paidAt;
        boolean refundMarked;
        String note;

        Txn(String id, Pay pay, Stage stage, long at, long paidAt, boolean refundMarked, String note) {
            this.id = id;
            this.pay = pay;
            this.stage = stage;
            this.at = at;
            this.paidAt = paidAt;
            this.refundMarked = refundMarked;
            this.note = safeNote(note);
        }

        Txn copy() { return new Txn(id, pay, stage, at, paidAt, refundMarked, note); }
    }

    static final class MountState {
        final UUID mountId;
        final UUID owner;
        boolean freeUsed;
        boolean dead;
        long deathAt;
        long count;
        long lastCommitAt;
        Txn txn;

        MountState(UUID mountId, UUID owner, boolean freeUsed, boolean dead, long deathAt, long count, long lastCommitAt, Txn txn) {
            this.mountId = mountId;
            this.owner = owner;
            this.freeUsed = freeUsed;
            this.dead = dead;
            this.deathAt = deathAt;
            this.count = count;
            this.lastCommitAt = lastCommitAt;
            this.txn = txn;
        }

        MountState copy() { return new MountState(mountId, owner, freeUsed, dead, deathAt, count, lastCommitAt, txn == null ? null : txn.copy()); }

        String encode() {
            String tx = txn == null ? "-,-,-,0,0,0,-"
                    : txn.id + "," + txn.pay.name() + "," + txn.stage.name() + "," + txn.at + "," + txn.paidAt
                    + "," + (txn.refundMarked ? "1" : "0") + "," + safeNote(txn.note);
            return "v1," + (freeUsed ? "1" : "0") + "," + (dead ? "1" : "0") + "," + deathAt + "," + count + "," + lastCommitAt + "," + tx;
        }

        static MountState decode(UUID mountId, UUID owner, String raw) {
            if (raw == null) throw new IllegalArgumentException("null mount state");
            String[] f = raw.split(",", -1);
            if (f.length != 13 || !"v1".equals(f[0])) throw new IllegalArgumentException("bad mount state shape");
            if (!"0".equals(f[1]) && !"1".equals(f[1])) throw new IllegalArgumentException("bad free flag");
            if (!"0".equals(f[2]) && !"1".equals(f[2])) throw new IllegalArgumentException("bad dead flag");
            boolean free = "1".equals(f[1]), dead = "1".equals(f[2]);
            long deathAt = Long.parseLong(f[3]), count = Long.parseLong(f[4]), lastCommitAt = Long.parseLong(f[5]);
            if (deathAt < 0 || count < 0 || lastCommitAt < 0) throw new IllegalArgumentException("negative mount state number");
            Txn txn;
            if ("-".equals(f[6])) {
                if (!"-".equals(f[7]) || !"-".equals(f[8]) || !"0".equals(f[9]) || !"0".equals(f[10])
                        || !"0".equals(f[11]) || !"-".equals(f[12])) throw new IllegalArgumentException("bad empty txn placeholders");
                txn = null;
            } else {
                if (!f[6].matches("mr-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))
                    throw new IllegalArgumentException("bad txn id");
                Pay pay = Pay.valueOf(f[7]);
                Stage stage = Stage.valueOf(f[8]);
                long at = Long.parseLong(f[9]), paidAt = Long.parseLong(f[10]);
                if (at <= 0 || paidAt < 0) throw new IllegalArgumentException("bad txn timestamps");
                if (!"0".equals(f[11]) && !"1".equals(f[11])) throw new IllegalArgumentException("bad refund flag");
                String note = "-".equals(f[12]) ? "-" : safeNote(f[12]);
                txn = new Txn(f[6], pay, stage, at, paidAt, "1".equals(f[11]), note);
            }
            return new MountState(mountId, owner, free, dead, deathAt, count, lastCommitAt, txn);
        }
    }

    private static final class StateStore implements AutoCloseable {
        static final String HEADER = "P3-MOUNT-RECOVERY|1";
        private final DurableCanonicalStore store;
        private TreeMap<String, String> kv;

        private StateStore(DurableCanonicalStore store, TreeMap<String, String> kv) {
            this.store = store;
            this.kv = kv;
        }

        static StateStore openOrCreate(Path path) throws DurableCanonicalStore.StoreException {
            if (Files.exists(path)) {
                DurableCanonicalStore s = DurableCanonicalStore.openExisting(path);
                boolean ok = false;
                try {
                    TreeMap<String, String> kv = CanonicalKV.decode(HEADER, s.currentBody());
                    validate(kv);
                    ok = true;
                    return new StateStore(s, kv);
                } catch (DurableCanonicalStore.StoreException ex) {
                    throw ex;
                } catch (RuntimeException ex) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                            "corrupt mount recovery state: " + ex.getMessage(), ex);
                } finally {
                    if (!ok) s.close();
                }
            }
            TreeMap<String, String> kv = new TreeMap<>();
            kv.put("schema", "1");
            DurableCanonicalStore s = DurableCanonicalStore.createNew(path, CanonicalKV.encode(HEADER, kv));
            return new StateStore(s, kv);
        }

        private static void validate(TreeMap<String, String> kv) {
            if (!"1".equals(kv.get("schema"))) throw new IllegalArgumentException("unsupported mount recovery schema");
            for (var e : kv.entrySet()) {
                String k = e.getKey();
                if ("schema".equals(k)) continue;
                if (!k.startsWith("m.")) throw new IllegalArgumentException("unknown mount recovery key");
                String[] p = k.split("\\.", -1);
                if (p.length != 3) throw new IllegalArgumentException("malformed mount recovery key");
                UUID mid = canonicalUuid(p[1]), own = canonicalUuid(p[2]);
                MountState.decode(mid, own, e.getValue());
            }
        }

        synchronized Optional<String> fault() { return store.fault(); }

        synchronized MountState get(UUID mountId, UUID owner) {
            if (mountId == null || owner == null) return null;
            String raw = kv.get(key(mountId, owner));
            return raw == null ? null : MountState.decode(mountId, owner, raw);
        }

        synchronized List<MountState> all() {
            List<MountState> out = new ArrayList<>();
            for (var e : kv.entrySet()) {
                String k = e.getKey();
                if (!k.startsWith("m.")) continue;
                String[] p = k.split("\\.", -1);
                if (p.length != 3) continue;
                UUID mid = canonicalUuid(p[1]), own = canonicalUuid(p[2]);
                out.add(MountState.decode(mid, own, e.getValue()));
            }
            out.sort((a, b) -> {
                int c = a.mountId.compareTo(b.mountId);
                return c != 0 ? c : a.owner.compareTo(b.owner);
            });
            return List.copyOf(out);
        }

        synchronized boolean put(MountState st) {
            try {
                TreeMap<String, String> next = new TreeMap<>(kv);
                next.put(key(st.mountId, st.owner), st.encode());
                store.persistBody(CanonicalKV.encode(HEADER, next));
                kv = next;
                return true;
            } catch (RuntimeException ex) {
                return false;
            }
        }

        private static String key(UUID mountId, UUID owner) { return "m." + mountId + "." + owner; }

        @Override public void close() { store.close(); }
    }

    private final JavaPlugin plugin;
    private final NativeMountRewards rewards;
    private final Supplier<SeasonLedger> seasonLedger;
    private final Supplier<EraRankRewardRuntime> rankRuntime;
    private final AccountEntitlementLedger accounts;
    private final SeasonActorPolicy actorPolicy;
    private final Predicate<Player> safeLocation;
    private final boolean enabled;
    private final StateStore store;
    private final Map<Integer, String> chapterMementos;
    private final Set<UUID> pendingMounts = new HashSet<>();
    private final Map<UUID, BukkitTask> readbackTasks = new LinkedHashMap<>();
    private boolean closed;

    NativeMountRecovery(JavaPlugin plugin, Path stateFile, NativeMountRewards rewards,
                        Supplier<SeasonLedger> seasonLedger, Supplier<EraRankRewardRuntime> rankRuntime,
                        AccountEntitlementLedger accounts, SeasonActorPolicy actorPolicy,
                        Predicate<Player> safeLocation, boolean enabled) throws Exception {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.rewards = Objects.requireNonNull(rewards, "rewards");
        this.seasonLedger = Objects.requireNonNull(seasonLedger, "seasonLedger");
        this.rankRuntime = rankRuntime;
        this.accounts = accounts;
        this.actorPolicy = Objects.requireNonNull(actorPolicy, "actorPolicy");
        this.safeLocation = safeLocation;
        this.enabled = enabled;
        this.chapterMementos = loadChapterMementos(plugin);
        this.store = enabled ? StateStore.openOrCreate(Objects.requireNonNull(stateFile, "stateFile")) : null;
    }

    boolean isEnabled() { return enabled && !closed && store != null; }

    private static Map<Integer, String> loadChapterMementos(JavaPlugin plugin) {
        try (var in = plugin.getResource("mount-rewards-v1.json")) {
            if (in == null) return Map.of();
            JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!"p3-mount-reward-v1".equals(root.get("schema").getAsString())) return Map.of();
            TreeMap<Integer, String> out = new TreeMap<>();
            for (JsonElement el : root.getAsJsonArray("mounts")) {
                JsonObject o = el.getAsJsonObject();
                out.put(o.get("chapter").getAsInt(), o.get("mementoId").getAsString());
            }
            return Collections.unmodifiableMap(out);
        } catch (Exception | LinkageError ex) {
            return Map.of();
        }
    }

    private static UUID canonicalUuid(String raw) {
        UUID u = UUID.fromString(raw);
        if (!u.toString().equals(raw)) throw new IllegalArgumentException("non-canonical UUID");
        return u;
    }

    private static String safeNote(String note) {
        if (note == null || note.isBlank()) return "-";
        String n = note.trim().toUpperCase(Locale.ROOT);
        if (NOTE_ALLOWED.contains(n)) return n;
        return "STATE_WRITE_FAILED";
    }

    private static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** Stable chapter-attached voucher receipt domain; never reuses p3-mount-v1 or loop-tpa ids. */
    static String chapterRescueSourceId(String seasonId, String sourceReceiptId, UUID owner) {
        Objects.requireNonNull(seasonId, "seasonId");
        Objects.requireNonNull(sourceReceiptId, "sourceReceiptId");
        Objects.requireNonNull(owner, "owner");
        return VOUCHER_CHAPTER_DOMAIN + sha256Hex("chapter-rescue|" + seasonId + "|" + sourceReceiptId + "|" + owner);
    }

    /** Stable loop rescue receipt domain; independent from TPA coupon and selected reward receipts. */
    static String loopRescueSourceId(String cycleKey, String category, UUID owner) {
        Objects.requireNonNull(cycleKey, "cycleKey");
        Objects.requireNonNull(category, "category");
        Objects.requireNonNull(owner, "owner");
        return VOUCHER_LOOP_DOMAIN + sha256Hex("loop-rescue|" + cycleKey + "|" + category.toLowerCase(Locale.ROOT) + "|" + owner);
    }

    private boolean ledgerReady() {
        return accounts != null && accounts.fault().isEmpty();
    }

    private boolean usable() {
        return enabled && !closed && plugin.isEnabled() && store != null && store.fault().isEmpty() && ledgerReady();
    }

    private SeasonLedger currentSeason() {
        try {
            SeasonLedger sl = seasonLedger.get();
            if (sl == null || sl.fault().isPresent()) return null;
            String id = sl.activeSeasonId();
            if (id == null || id.isBlank()) return null;
            return sl;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private boolean actorAllowed(Player p) {
        return p != null && !p.isOp() && actorPolicy.allowsPlayerAction(p.getUniqueId(), false);
    }

    private boolean playerAuthenticated(Player p) {
        return p != null && p.isOnline() && !p.isDead() && p.getGameMode() == GameMode.SURVIVAL && actorAllowed(p);
    }

    private List<OwnedMount> ownRewardMounts(UUID owner) {
        if (owner == null || rewards == null) return List.of();
        SeasonLedger sl = currentSeason();
        if (sl == null) return List.of();
        LinkedHashMap<UUID, OwnedMount> out = new LinkedHashMap<>();
        for (int ch = 1; ch <= 16; ch++) {
            try {
                Optional<UUID> id = rewards.ownChapterMountId(owner, sl, ch);
                if (id.isPresent()) {
                    String name = rewards.displayName(ch);
                    out.putIfAbsent(id.get(), new OwnedMount(id.get(),
                            "第" + ch + "章奖励坐骑" + (name == null || name.isBlank() ? "" : "「" + name + "」")));
                }
            } catch (RuntimeException ignored) {
            }
        }
        EraRankRewardRuntime rt = null;
        try {
            rt = rankRuntime == null ? null : rankRuntime.get();
        } catch (RuntimeException ignored) {
        }
        if (rt != null) {
            for (int era = 1; era <= 4; era++) {
                for (int rank = 1; rank <= 2; rank++) {
                    try {
                        Optional<UUID> id = rewards.ownRankMountId(owner, sl, rt, era, rank);
                        if (id.isPresent()) {
                            String name = rewards.rankDisplayName(era, rank);
                            out.putIfAbsent(id.get(), new OwnedMount(id.get(),
                                    "时代" + era + "第" + rank + "名奖励坐骑" + (name == null || name.isBlank() ? "" : "「" + name + "」")));
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        return List.copyOf(out.values());
    }

    private Optional<OwnedMount> ownRewardMount(UUID owner, UUID mountId) {
        for (OwnedMount m : ownRewardMounts(owner)) if (m.mountId().equals(mountId)) return Optional.of(m);
        return Optional.empty();
    }

    private boolean isOwnRewardMount(UUID owner, UUID mountId) {
        return owner != null && mountId != null && ownRewardMount(owner, mountId).isPresent();
    }

    /**
     * ONLY compile seam for the public NobleSteeds 2.0.0 mount snapshot API:
     * NobleSteedsApi.mount(UUID) -> Optional<snapshot with mountId/entityId/ownerId/slot/status/health/history>.
     * Every field other than identity is read from this snapshot; history is not used as identity.
     */
    private static Optional<MountView> querySnapshot(UUID mountId) {
        if (mountId == null) return Optional.empty();
        try {
            Optional<NobleSteedsApi> apiOpt = NobleSteedsApiProvider.get();
            if (apiOpt == null || apiOpt.isEmpty()) return Optional.empty();
            NobleSteedsApi api = apiOpt.get();
            if (api == null || !NobleSteedsApi.API_VERSION.equals(api.version())) return Optional.empty();
            var snapOpt = api.mount(mountId);
            if (snapOpt == null || snapOpt.isEmpty()) return Optional.empty();
            var snap = snapOpt.get();
            if (snap == null) return Optional.empty();
            UUID snapMount = snap.mountId();
            UUID snapOwner = snap.ownerId();
            if (snapMount == null || !snapMount.equals(mountId) || snapOwner == null) return Optional.empty();
            UUID entityId = snap.entityId();
            int slot = snap.slot();
            Object rawStatus = snap.status();
            String status = rawStatus == null ? "" : String.valueOf(rawStatus).toUpperCase(Locale.ROOT);
            double health = snap.health();
            return Optional.of(new MountView(snapMount, entityId, snapOwner, slot, status, health));
        } catch (RuntimeException | LinkageError ex) {
            return Optional.empty();
        }
    }

    private static boolean isDead(MountView v) { return v != null && STATUS_DEAD.equals(v.status()); }

    private static boolean isActive(MountView v) { return v != null && STATUS_ACTIVE.equals(v.status()); }

    private static boolean registeredLockedRevivePermission() {
        Permission revive = Bukkit.getPluginManager().getPermission(PERM_REVIVE);
        return revive != null && revive.getDefault() == PermissionDefault.FALSE;
    }

    private static NativeReady nativeReady(Player p) {
        if (p == null || p.isOp()) return null;
        Plugin noble = Bukkit.getPluginManager().getPlugin("NobleSteeds");
        if (noble == null || !noble.isEnabled()) return null;
        PluginCommand cmd = Bukkit.getPluginCommand("ns");
        if (cmd == null || cmd.getPlugin() != noble || !"noblesteeds".equalsIgnoreCase(cmd.getName()) || cmd.getAliases().stream().noneMatch("ns"::equalsIgnoreCase)) return null;
        if (!registeredLockedRevivePermission()) return null;
        Permission commandPerm = Bukkit.getPluginManager().getPermission(PERM_COMMAND);
        if (commandPerm == null) return null;
        if (p.hasPermission(PERM_REVIVE)) return null; // effective false required before temporary attachment
        return new NativeReady(noble, cmd);
    }

    private CallResult executeNativeRevive(Player p, NativeReady ready, int slot) {
        boolean commandBefore = p.hasPermission(PERM_COMMAND);
        boolean invoked = false, clean = true;
        String detail = "OK";
        PermissionAttachment attachment = null;
        try {
            NativeReady now = nativeReady(p);
            if (now == null || now.cmd() != ready.cmd() || now.noble() != ready.noble()) {
                detail = "BASELINE_CHANGED";
            } else {
                attachment = p.addAttachment(plugin);
                if (attachment == null) {
                    detail = "ATTACH_NULL";
                } else {
                    attachment.setPermission(PERM_REVIVE, true);
                    attachment.setPermission(PERM_COMMAND, true);
                    p.recalculatePermissions();
                    if (!p.hasPermission(PERM_REVIVE) || !p.hasPermission(PERM_COMMAND)) {
                        detail = "ATTACH_INEFFECTIVE";
                    } else if (ready.cmd().getPlugin() != ready.noble()) {
                        detail = "CMD_PLUGIN_CHANGED";
                    } else {
                        invoked = true;
                        // Exact direct PluginCommand execution; never Bukkit.dispatchCommand.
                        ready.cmd().execute(p, "ns", new String[]{"revive", Integer.toString(slot)});
                    }
                }
            }
        } catch (Exception | LinkageError ex) {
            detail = invoked ? "EXECUTE_THREW" : "ATTACH_PREP_THREW";
        } finally {
            if (attachment != null) {
                try {
                    // Paper 26.4 removeAttachment is void. Revoke both temporary grants before removing the attachment, then verify effective permissions below.
                    try { attachment.unsetPermission(PERM_REVIVE); attachment.unsetPermission(PERM_COMMAND); } catch (RuntimeException | LinkageError ex) { clean = false; }
                    p.removeAttachment(attachment);
                } catch (RuntimeException | LinkageError ex) {
                    clean = false;
                }
            }
            try {
                p.recalculatePermissions();
            } catch (RuntimeException | LinkageError ex) {
                clean = false;
            }
        }
        boolean reviveAfter = p.hasPermission(PERM_REVIVE);
        boolean commandAfter = p.hasPermission(PERM_COMMAND);
        if (reviveAfter || commandAfter != commandBefore) clean = false;
        if (!clean) detail = "PERMISSION_NOT_RESTORED";
        return new CallResult(invoked, clean, detail);
    }

    private Integer totalXp(Player p) {
        if (p == null) return null;
        try {
            return p.calculateTotalExperiencePoints();
        } catch (RuntimeException | LinkageError ignored) {
        }
        return null;
    }

    private boolean setTotalXpRaw(Player p, int points) {
        if (p == null) return false;
        try {
            p.setExperienceLevelAndProgress(points);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean savePlayerChecked(Player p) {
        try {
            p.saveData();
            return true;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private MountState observeDeadSnapshot(UUID mountId, UUID owner, long now) {
        try {
            MountState st = store.get(mountId, owner);
            if (st == null) st = new MountState(mountId, owner, false, false, 0L, 0L, 0L, null);
            if (st.dead && st.deathAt > 0L) return st; // never reset timestamp on every poll
            if (st.txn != null) return st;
            st.dead = true;
            st.deathAt = now; // conservative fallback: first confirmed DEAD observation
            if (!store.put(st)) return null;
            return st;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void observeActiveSnapshot(UUID mountId, UUID owner) {
        try {
            MountState st = store.get(mountId, owner);
            if (st == null || st.txn != null) return;
            if (!st.dead && st.deathAt == 0L) return;
            st.dead = false;
            st.deathAt = 0L;
            store.put(st);
        } catch (RuntimeException ignored) {
        }
    }

    /** MountChangedEvent getMount() DEAD entry point (called by root's public-event listener). */
    void recordMountDeathEvent(UUID mountId, UUID owner, long eventAtMillis) {
        if (mountId == null || owner == null || eventAtMillis <= 0L) return;
        if (!Bukkit.isPrimaryThread()) {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> recordMountDeathEvent(mountId, owner, eventAtMillis));
            } catch (RuntimeException | LinkageError ignored) {
            }
            return;
        }
        if (!isEnabled() || closed || store == null || store.fault().isPresent()) return;
        try {
            MountState st = store.get(mountId, owner);
            if (st != null && !st.owner.equals(owner)) return;
            if (st == null) {
                if (!isOwnRewardMount(owner, mountId)) return; // ordinary captured mounts never enter state
                st = new MountState(mountId, owner, false, false, 0L, 0L, 0L, null);
            }
            if (st.txn != null || (st.dead && st.deathAt > 0L)) return; // never restart an already recorded death cooldown
            long now = System.currentTimeMillis();
            st.dead = true;
            st.deathAt = Math.min(eventAtMillis, now); // verified new actual death timestamp
            store.put(st);
        } catch (RuntimeException ignored) {
        }
    }

    /** Optional MountChangedEvent ACTIVE entry point to clear a prior death episode without polling. */
    void recordMountAliveEvent(UUID mountId, UUID owner) {
        if (mountId == null || owner == null) return;
        if (!Bukkit.isPrimaryThread()) {
            try {
                Bukkit.getScheduler().runTask(plugin, () -> recordMountAliveEvent(mountId, owner));
            } catch (RuntimeException | LinkageError ignored) {
            }
            return;
        }
        if (!isEnabled() || closed || store == null || store.fault().isPresent()) return;
        try {
            MountState st = store.get(mountId, owner);
            if (st == null || st.txn != null) return;
            if (!st.dead && st.deathAt == 0L) return;
            st.dead = false;
            st.deathAt = 0L;
            store.put(st);
        } catch (RuntimeException ignored) {
        }
    }

    // -------------------- Rescue voucher distribution (closed-gate helpers; no public grant API) --------------------

    /**
     * Attaches exactly 1 MOUNT_RESCUE_COUPON to each own DONE memento receipt of the 6 mount chapters.
     * Idempotent source receipt domain: p3-mount-rescue-chapter-v1:<sha256>. Original memento/mount/reward untouched.
     */
    boolean issueChapterRescueVoucher(SeasonLedger sl, UUID owner, int chapter, boolean voucherGateOpen) {
        return issueChapterRescueVoucherWithMap(chapterMementos, accounts, sl, owner, chapter, voucherGateOpen);
    }

    /** Static entry for actual chapter reward DONE grant sites (does not require recovery menu/state to be enabled). */
    static boolean issueChapterRescueVoucher(JavaPlugin plugin, AccountEntitlementLedger accounts, boolean voucherGateOpen,
                                             SeasonLedger sl, UUID owner, int chapter) {
        if (plugin == null) return false;
        return issueChapterRescueVoucherWithMap(loadChapterMementos(plugin), accounts, sl, owner, chapter, voucherGateOpen);
    }

    private static boolean issueChapterRescueVoucherWithMap(Map<Integer, String> chapterMementos,
                                                             AccountEntitlementLedger accounts, SeasonLedger sl,
                                                             UUID owner, int chapter, boolean voucherGateOpen) {
        if (!voucherGateOpen || accounts == null || accounts.fault().isPresent()) return false;
        if (sl == null || sl.fault().isPresent() || owner == null) return false;
        String expectedMemento = chapterMementos.get(chapter);
        if (expectedMemento == null) return false;
        Optional<PersistedMementoReceipt> opt = sl.mementoReceipt(chapter, owner);
        if (opt.isEmpty()) return false;
        PersistedMementoReceipt rec = opt.get();
        if (rec.status() != ReceiptStatus.DONE || !owner.equals(rec.player()) || !expectedMemento.equals(rec.mementoId())) return false;
        String season = sl.activeSeasonId();
        if (season == null || season.isBlank() || rec.receiptId() == null || rec.receiptId().isBlank()) return false;
        String sourceId = chapterRescueSourceId(season, rec.receiptId(), owner);
        try {
            var grants=Map.of(EntitlementKind.MOUNT_RESCUE_COUPON,1L);
            if(accounts.hasAppliedGrant(sourceId,owner,grants))return false;
            accounts.grantFromVerifiedReceipt(sourceId,owner,grants);
            return !accounts.fault().isPresent()&&accounts.hasAppliedGrant(sourceId,owner,grants);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    /**
     * Loop rich DONE (weekly/expedition/festival only): attaches 1 MOUNT_RESCUE_COUPON with deterministic
     * source receipt id. Never replaces TPA coupon or selected rich reward; requires explicit open gate and
     * verified DONE reward receipt supplied by the actual grant site (no caller-supplied amount/UUID list).
     */
    static boolean issueLoopRescueVoucher(AccountEntitlementLedger accounts, boolean voucherGateOpen,
                                          String cycleKey, String category, boolean rich,
                                          boolean rewardReceiptDone, UUID owner) {
        if (!voucherGateOpen || accounts == null || accounts.fault().isPresent() || owner == null) return false;
        if (!rich || !rewardReceiptDone || cycleKey == null || cycleKey.isBlank() || category == null) return false;
        String cat = category.toLowerCase(Locale.ROOT);
        if (!LOOP_RESCUE_CATEGORIES.contains(cat)) return false;
        String sourceId = loopRescueSourceId(cycleKey, cat, owner);
        try {
            var grants=Map.of(EntitlementKind.MOUNT_RESCUE_COUPON,1L);
            if(accounts.hasAppliedGrant(sourceId,owner,grants))return false;
            accounts.grantFromVerifiedReceipt(sourceId,owner,grants);
            return !accounts.fault().isPresent()&&accounts.hasAppliedGrant(sourceId,owner,grants);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    // -------------------- Recovery runtime --------------------

    private ChargeOutcome chargeXp(Player p, int before, int target) {
        try {
            if (!setTotalXpRaw(p, target)) return readXpOutcome(p, before, target);
            Integer rb = totalXp(p);
            if (rb == null) return ChargeOutcome.UNCERTAIN;
            if (rb == before) return ChargeOutcome.UNCHANGED;
            if (rb != target) return ChargeOutcome.UNCERTAIN;
            if (!savePlayerChecked(p)) return ChargeOutcome.UNCERTAIN;
            Integer after = totalXp(p);
            if (after == null) return ChargeOutcome.UNCERTAIN;
            if (after == target) return ChargeOutcome.CHARGED;
            if (after == before) return ChargeOutcome.UNCHANGED;
            return ChargeOutcome.UNCERTAIN;
        } catch (RuntimeException | LinkageError ex) {
            return readXpOutcome(p, before, target);
        }
    }

    private ChargeOutcome readXpOutcome(Player p, int before, int target) {
        Integer rb = totalXp(p);
        if (rb == null) return ChargeOutcome.UNCERTAIN;
        if (rb == before) return ChargeOutcome.UNCHANGED;
        return ChargeOutcome.UNCERTAIN;
    }

    private boolean markUncertain(UUID mountId, UUID owner, long now, String note) {
        try {
            MountState st = store.get(mountId, owner);
            if (st == null || st.txn == null) return false;
            Txn t = st.txn.copy();
            t.stage = Stage.UNCERTAIN;
            t.note = safeNote(note);
            st.txn = t;
            return store.put(st);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean abortBeforeNative(UUID mountId, UUID owner, long now, Player online) {
        return resolveFailureInternal(mountId, owner, now, online, "PRECONDITION_CHANGED");
    }

    private void recoverCommand(Player p, String uuidArg, String optionArg) {
        if (!Bukkit.isPrimaryThread()) {
            p.sendMessage("§6[坐骑恢复] §c必须在服务器主线程执行。");
            return;
        }
        if (!enabled) {
            p.sendMessage("§6[坐骑恢复] §e坐骑恢复入口未启用（默认关闭）。");
            return;
        }
        if (!usable()) {
            p.sendMessage("§6[坐骑恢复] §c恢复账本不可用或处于故障关闭状态，未执行任何操作。");
            return;
        }
        if (!playerAuthenticated(p)) {
            p.sendMessage("§6[坐骑恢复] §c仅限本人非OP生存玩家在授权状态下操作。");
            return;
        }
        if (safeLocation == null || !safeLocation.test(p)) {
            p.sendMessage("§6[坐骑恢复] §c仅可在安全营地或本人主世界领地内恢复坐骑。");
            return;
        }
        UUID mountId;
        try {
            mountId = UUID.fromString(uuidArg);
        } catch (RuntimeException ex) {
            p.sendMessage("§6[坐骑恢复] §c逻辑坐骑UUID无效。");
            return;
        }
        Pay pay;
        switch (optionArg == null ? "" : optionArg.toLowerCase(Locale.ROOT)) {
            case "free" -> pay = Pay.FREE;
            case "xp" -> pay = Pay.XP;
            case "coupon" -> pay = Pay.COUPON;
            default -> {
                p.sendMessage("§6[坐骑恢复] §e用法：/wq mount recover <逻辑坐骑UUID> free|xp|coupon");
                return;
            }
        }
        UUID owner = p.getUniqueId();
        if (!isOwnRewardMount(owner, mountId)) {
            p.sendMessage("§6[坐骑恢复] §c只能恢复本人奖励回执对应的奖励坐骑；普通捕获坐骑永久死亡且不可恢复。");
            return;
        }
        NativeReady ready = nativeReady(p);
        if (ready == null) {
            p.sendMessage("§6[坐骑恢复] §c原生恢复前置条件未满足（精确插件命令或锁定权限未通过）。");
            return;
        }
        Optional<MountView> snapOpt = querySnapshot(mountId);
        if (snapOpt.isEmpty()) {
            p.sendMessage("§6[坐骑恢复] §e未读取到该坐骑的公开快照，未执行恢复。");
            return;
        }
        MountView snap = snapOpt.get();
        if (!mountId.equals(snap.mountId()) || !owner.equals(snap.ownerId())) {
            p.sendMessage("§6[坐骑恢复] §c快照归属或逻辑ID不匹配，未执行恢复。");
            return;
        }
        if (!isDead(snap)) {
            p.sendMessage("§6[坐骑恢复] §e该坐骑当前不是死亡状态，无需恢复。");
            return;
        }
        if (snap.slot() < 0) {
            p.sendMessage("§6[坐骑恢复] §c快照槽位无效，未执行恢复。");
            return;
        }
        long now = System.currentTimeMillis();
        MountState st = observeDeadSnapshot(mountId, owner, now);
        if (st == null) {
            p.sendMessage("§6[坐骑恢复] §c坐骑状态保存失败，未执行恢复。");
            return;
        }
        if (st.txn != null) {
            p.sendMessage("§6[坐骑恢复] §e该坐骑已有待处理或待人工核对事务，已阻止并发恢复。");
            return;
        }
        if (st.deathAt <= 0L || now - st.deathAt < COOLDOWN_MS) {
            long remain = st.deathAt <= 0L ? COOLDOWN_MS : Math.max(0L, COOLDOWN_MS - (now - st.deathAt));
            long mins = (remain + 59_999L) / 60_000L;
            p.sendMessage("§6[坐骑恢复] §e坐骑死亡后需满30分钟才可恢复，剩余约 " + mins + " 分钟。");
            return;
        }
        if (pay == Pay.FREE && st.freeUsed) {
            p.sendMessage("§6[坐骑恢复] §e该奖励坐骑的首次免费恢复已使用；后续请选择 55 经验点或 1 张救援券。");
            return;
        }
        if (pay != Pay.FREE && !st.freeUsed) {
            p.sendMessage("§6[坐骑恢复] §e该奖励坐骑的首次恢复免费，请先选择 free。");
            return;
        }
        Integer xpBefore = null;
        if (pay == Pay.XP) {
            xpBefore = totalXp(p);
            if (xpBefore == null) {
                p.sendMessage("§6[坐骑恢复] §c当前服务端经验接口不可用，未执行恢复。");
                return;
            }
            if (xpBefore < XP_COST) {
                p.sendMessage("§6[坐骑恢复] §e经验点不足：后续恢复固定需要 " + XP_COST + " 经验点。");
                return;
            }
        }
        if (pay == Pay.COUPON) {
            try {
                if (accounts.available(owner, EntitlementKind.MOUNT_RESCUE_COUPON) < 1L) {
                    p.sendMessage("§6[坐骑恢复] §e救援券不足（每次后续恢复固定消耗 1 张）。");
                    return;
                }
            } catch (RuntimeException ex) {
                p.sendMessage("§6[坐骑恢复] §c救援券账本读取失败，未执行恢复。");
                return;
            }
        }
        if (!pendingMounts.add(mountId)) {
            p.sendMessage("§6[坐骑恢复] §e该坐骑正在恢复核对中，请稍候。");
            return;
        }
        boolean scheduled = false;
        try {
            Txn txn = new Txn("mr-" + UUID.randomUUID(), pay, Stage.INTENT, now, 0L, false, "OK");
            MountState intentState = st.copy();
            intentState.txn = txn;
            if (!store.put(intentState)) {
                p.sendMessage("§6[坐骑恢复] §c恢复事务意图保存失败，未执行任何扣费或原生恢复。");
                return;
            }
            st = intentState;

            if (pay == Pay.FREE) {
                Txn paid = txn.copy();
                paid.stage = Stage.PAID;
                paid.paidAt = now;
                MountState paidState = st.copy();
                paidState.txn = paid;
                if (!store.put(paidState)) {
                    p.sendMessage("§6[坐骑恢复] §c恢复事务状态保存失败，未执行原生恢复；请稍后查看人工核对。");
                    return;
                }
                st = paidState;
            } else if (pay == Pay.XP) {
                int target = xpBefore - XP_COST;
                ChargeOutcome outcome = chargeXp(p, xpBefore, target);
                if (outcome == ChargeOutcome.UNCHANGED) {
                    MountState clr = st.copy();
                    clr.txn = null;
                    store.put(clr);
                    p.sendMessage("§6[坐骑恢复] §e经验点未扣除（未生效或不足），未执行原生恢复。");
                    return;
                }
                if (outcome != ChargeOutcome.CHARGED) {
                    markUncertain(mountId, owner, now, "XP_CHARGE_UNCERTAIN");
                    p.sendMessage("§6[坐骑恢复] §c经验点扣除结果不确定，已转入人工核对，未执行原生恢复，请勿重复操作。");
                    return;
                }
                Txn paid = txn.copy();
                paid.stage = Stage.PAID;
                paid.paidAt = now;
                MountState paidState = st.copy();
                paidState.txn = paid;
                if (!store.put(paidState)) {
                    p.sendMessage("§6[坐骑恢复] §c经验已扣除但事务确认保存失败，未执行原生恢复；已进入人工核对。");
                    return;
                }
                st = paidState;
            } else {
                ReserveOutcome ro;
                try {
                    ReserveResult rr = accounts.reserveConsume(txn.id, owner,
                            EntitlementKind.MOUNT_RESCUE_COUPON, 1L, "mount_recovery");
                    ro = rr == null ? null : rr.outcome();
                } catch (RuntimeException ex) {
                    ro = null;
                }
                if (ro == ReserveOutcome.RESERVED) {
                    Txn paid = txn.copy();
                    paid.stage = Stage.PAID;
                    paid.paidAt = now;
                    MountState paidState = st.copy();
                    paidState.txn = paid;
                    if (!store.put(paidState)) {
                        try {
                            accounts.releaseConsume(txn.id, "mount_recovery_abort");
                        } catch (RuntimeException ignored) {
                        }
                        p.sendMessage("§6[坐骑恢复] §c救援券预留后事务状态保存失败，已尝试释放预留，未执行原生恢复；请核对余额。");
                        return;
                    }
                    st = paidState;
                } else if (ro == ReserveOutcome.INSUFFICIENT_BALANCE) {
                    MountState clr = st.copy();
                    clr.txn = null;
                    store.put(clr);
                    p.sendMessage("§6[坐骑恢复] §e救援券余额不足，未执行恢复。");
                    return;
                } else {
                    markUncertain(mountId, owner, now, ro == null ? "COUPON_RESERVE_ERROR" : ro.name());
                    p.sendMessage("§6[坐骑恢复] §c救援券预留异常，已转入人工核对，未执行原生恢复。");
                    return;
                }
            }

            // Revalidate all safety gates synchronously after payment and immediately before native call.
            if (!usable() || !playerAuthenticated(p) || safeLocation == null || !safeLocation.test(p)) {
                boolean cleared = abortBeforeNative(mountId, owner, now, p);
                p.sendMessage("§6[坐骑恢复] §e恢复前条件发生变化，未执行原生恢复；" + (cleared ? "费用已退回。" : "费用退还待人工核对。"));
                return;
            }
            NativeReady ready2 = nativeReady(p);
            Optional<MountView> snap2Opt = querySnapshot(mountId);
            MountView snap2 = snap2Opt.orElse(null);
            if (ready2 == null || snap2 == null || !mountId.equals(snap2.mountId()) || !owner.equals(snap2.ownerId())
                    || !isDead(snap2) || snap2.slot() < 0) {
                boolean active = isActive(snap2) && mountId.equals(snap2.mountId()) && owner.equals(snap2.ownerId());
                boolean cleared = abortBeforeNative(mountId, owner, now, p);
                if (active) observeActiveSnapshot(mountId, owner);
                p.sendMessage("§6[坐骑恢复] §e坐骑状态或前置条件已变化，未执行原生恢复；" + (cleared ? "费用已退回。" : "费用退还待人工核对。"));
                return;
            }

            CallResult call = executeNativeRevive(p, ready2, snap2.slot());
            if (!call.invoked()) {
                if (call.clean()) {
                    boolean cleared = abortBeforeNative(mountId, owner, now, p);
                    p.sendMessage("§6[坐骑恢复] §e原生恢复未执行；" + (cleared ? "费用已退回。" : "费用退还待人工核对。"));
                } else {
                    markUncertain(mountId, owner, now, "PERMISSION_NOT_RESTORED");
                    p.sendMessage("§6[坐骑恢复] §c临时权限恢复校验失败，已转入人工核对。");
                }
                return;
            }
            if (!call.clean() || !"OK".equals(call.detail())) {
                markUncertain(mountId, owner, now, call.clean() ? call.detail() : "PERMISSION_NOT_RESTORED");
                p.sendMessage("§6[坐骑恢复] §c原生恢复结果不确定，已转入人工核对，请勿重复操作。");
                return;
            }
            scheduleReadback(p, mountId, owner, now);
            scheduled = true;
            p.sendMessage("§6[坐骑恢复] §e已提交原生恢复，正在核对结果（2-5秒），期间请勿重复操作。");
        } finally {
            if (!scheduled) pendingMounts.remove(mountId);
        }
    }

    private void scheduleReadback(Player player, UUID mountId, UUID owner, long callAt) {
        final int[] checks = {0};
        final BukkitTask[] holder = new BukkitTask[1];
        if (!plugin.isEnabled()) {
            markUncertain(mountId, owner, System.currentTimeMillis(), "READBACK_UNCERTAIN");
            pendingMounts.remove(mountId);
            return;
        }
        holder[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            if (closed || !plugin.isEnabled()) {
                cancelTask(mountId);
                pendingMounts.remove(mountId);
                return;
            }
            checks[0]++;
            MountState st = store == null ? null : store.get(mountId, owner);
            if (st == null || st.txn == null) {
                cancelTask(mountId);
                pendingMounts.remove(mountId);
                return;
            }
            Optional<MountView> so = querySnapshot(mountId);
            MountView v = so.orElse(null);
            boolean sameOwner = v != null && mountId.equals(v.mountId()) && owner.equals(v.ownerId());
            long now = System.currentTimeMillis();
            if (sameOwner && isActive(v)) {
                cancelTask(mountId);
                boolean ok = finishSuccessInternal(mountId, owner, now, true);
                pendingMounts.remove(mountId);
                Player online = player.isOnline() ? player : null;
                if (online != null) online.sendMessage(ok
                        ? "§6[坐骑恢复] §a恢复成功：原逻辑坐骑已 ACTIVE，归属与装备由原生恢复保留。"
                        : "§6[坐骑恢复] §e恢复已执行但账务确认待人工核对，请勿重复操作。");
                if (!ok) plugin.getLogger().warning("[P3MountRecovery] success confirmation uncertain mount=" + mountId + " owner=" + owner);
                return;
            }
            if (checks[0] >= 4) {
                cancelTask(mountId);
                if (sameOwner && isDead(v)) {
                    boolean cleared = resolveFailureInternal(mountId, owner, now,
                            player.isOnline() ? player : null, "FAILED_CONFIRMED");
                    pendingMounts.remove(mountId);
                    Player online = player.isOnline() ? player : null;
                    if (online != null) online.sendMessage(cleared
                            ? "§6[坐骑恢复] §e原生恢复未生效，费用已按规则退回，坐骑仍为 DEAD。"
                            : "§6[坐骑恢复] §c原生恢复未生效，但费用退还待人工核对，请勿重复操作。");
                    if (!cleared) plugin.getLogger().warning("[P3MountRecovery] failure refund uncertain mount=" + mountId + " owner=" + owner);
                } else {
                    markUncertain(mountId, owner, now, "READBACK_UNCERTAIN");
                    pendingMounts.remove(mountId);
                    Player online = player.isOnline() ? player : null;
                    if (online != null) online.sendMessage("§6[坐骑恢复] §c未能在限定时间内确认坐骑状态，已转入人工核对，请勿重复操作。");
                    plugin.getLogger().warning("[P3MountRecovery] readback uncertain mount=" + mountId + " owner=" + owner);
                }
            }
        }, 40L, 20L);
        readbackTasks.put(mountId, holder[0]);
    }

    private void cancelTask(UUID mountId) {
        BukkitTask t = readbackTasks.remove(mountId);
        if (t != null) {
            try {
                t.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private boolean finishSuccessInternal(UUID mountId, UUID owner, long now, boolean snapshotVerifiedActive) {
        try {
            MountState st = store.get(mountId, owner);
            if (st == null || st.txn == null) return false;
            Txn tx = st.txn;
            if (tx.paidAt <= 0L) {
                markUncertain(mountId, owner, now, "XP_PAYMENT_NOT_CONFIRMED");
                return false;
            }
            if (tx.stage == Stage.RELEASING || tx.refundMarked) {
                // A refund/release may already have been applied; never turn it into a free success.
                markUncertain(mountId, owner, now, tx.pay == Pay.XP ? "XP_REFUND_UNCERTAIN" : "RELEASE_UNCERTAIN");
                return false;
            }
            if (!snapshotVerifiedActive) {
                MountView v = querySnapshot(mountId).orElse(null);
                if (!isActive(v) || !mountId.equals(v.mountId()) || !owner.equals(v.ownerId())) {
                    markUncertain(mountId, owner, now, "SNAPSHOT_NOT_ACTIVE");
                    return false;
                }
            }
            if (tx.pay == Pay.COUPON) {
                if (!ledgerReady()) {
                    markUncertain(mountId, owner, now, "ACCOUNT_FAULT");
                    return false;
                }
                ConsumeTx ledgerTx;
                try {
                    ledgerTx = accounts.consumeTx(tx.id).orElse(null);
                } catch (RuntimeException ex) {
                    markUncertain(mountId, owner, now, "ACCOUNT_FAULT");
                    return false;
                }
                if (ledgerTx == null || !owner.equals(ledgerTx.player())
                        || ledgerTx.kind() != EntitlementKind.MOUNT_RESCUE_COUPON || ledgerTx.amount() != 1L) {
                    markUncertain(mountId, owner, now, "COUPON_TX_MISSING");
                    return false;
                }
                if (ledgerTx.state() == ConsumeTxState.RELEASED) {
                    markUncertain(mountId, owner, now, "COUPON_RELEASED_BEFORE_COMMIT");
                    return false;
                }
                if (ledgerTx.state() == ConsumeTxState.PENDING) {
                    boolean committed;
                    try {
                        committed = accounts.commitConsume(tx.id, true);
                    } catch (RuntimeException ex) {
                        committed = false;
                    }
                    ConsumeTx after = null;
                    try {
                        after = accounts.consumeTx(tx.id).orElse(null);
                    } catch (RuntimeException ignored) {
                    }
                    if (after == null || after.state() != ConsumeTxState.COMMITTED) {
                        markUncertain(mountId, owner, now, committed ? "ACCOUNT_FAULT" : "COUPON_COMMIT_ERROR");
                        return false;
                    }
                } else if (ledgerTx.state() != ConsumeTxState.COMMITTED) {
                    markUncertain(mountId, owner, now, "COUPON_COMMIT_ERROR");
                    return false;
                }
                if (!ledgerReady()) {
                    markUncertain(mountId, owner, now, "ACCOUNT_FAULT_AFTER_COMMIT");
                    return false;
                }
            }
            MountState next = st.copy();
            next.freeUsed = true;
            next.dead = false;
            next.deathAt = 0L;
            next.count = Math.addExact(st.count, 1L);
            next.lastCommitAt = now;
            next.txn = null;
            if (!store.put(next)) {
                plugin.getLogger().warning("[P3MountRecovery] state commit failed after verified ACTIVE mount=" + mountId + " owner=" + owner);
                return false;
            }
            plugin.getLogger().info("[P3MountRecovery] AUDIT RECOVERY_COMMITTED mount=" + mountId + " owner=" + owner
                    + " method=" + tx.pay + " count=" + next.count + " commitAt=" + now);
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean resolveFailureInternal(UUID mountId, UUID owner, long now, Player onlinePlayer, String note) {
        try {
            MountState st = store.get(mountId, owner);
            if (st == null) return true;
            if (st.txn == null) return true;
            Txn tx = st.txn;
            if (tx.pay == Pay.COUPON) {
                if (!ledgerReady()) {
                    markUncertain(mountId, owner, now, "ACCOUNT_FAULT");
                    return false;
                }
                ConsumeTx ledgerTx;
                try {
                    ledgerTx = accounts.consumeTx(tx.id).orElse(null);
                } catch (RuntimeException ex) {
                    markUncertain(mountId, owner, now, "ACCOUNT_FAULT");
                    return false;
                }
                if (ledgerTx == null) {
                    MountState next = st.copy();
                    next.txn = null;
                    return store.put(next);
                }
                if (!owner.equals(ledgerTx.player()) || ledgerTx.kind() != EntitlementKind.MOUNT_RESCUE_COUPON
                        || ledgerTx.amount() != 1L) {
                    markUncertain(mountId, owner, now, "COUPON_TX_MISSING");
                    return false;
                }
                if (ledgerTx.state() == ConsumeTxState.COMMITTED) {
                    markUncertain(mountId, owner, now, "COUPON_ALREADY_COMMITTED");
                    return false;
                }
                if (ledgerTx.state() == ConsumeTxState.PENDING) {
                    Txn releasing = tx.copy();
                    releasing.stage = Stage.RELEASING;
                    releasing.refundMarked = true;
                    releasing.note = safeNote(note);
                    MountState rel = st.copy();
                    rel.txn = releasing;
                    if (!store.put(rel)) return false;
                    st = rel;
                    boolean released;
                    try {
                        released = accounts.releaseConsume(tx.id, "mount_recovery_failed");
                    } catch (RuntimeException ex) {
                        released = false;
                    }
                    ConsumeTx after = null;
                    try {
                        after = accounts.consumeTx(tx.id).orElse(null);
                    } catch (RuntimeException ignored) {
                    }
                    if (!released && (after == null || after.state() != ConsumeTxState.RELEASED)) {
                        markUncertain(mountId, owner, now,
                                after != null && after.state() == ConsumeTxState.COMMITTED ? "COUPON_ALREADY_COMMITTED" : "RELEASE_UNCERTAIN");
                        return false;
                    }
                }
                if (!ledgerReady()) {
                    markUncertain(mountId, owner, now, "ACCOUNT_FAULT");
                    return false;
                }
                MountState next = st.copy();
                next.txn = null;
                return store.put(next);
            }
            if (tx.pay == Pay.FREE) {
                MountState next = st.copy();
                next.txn = null; // free flag is only consumed on verified success
                return store.put(next);
            }
            // Pay.XP
            if (tx.paidAt <= 0L) {
                markUncertain(mountId, owner, now, "XP_PAYMENT_NOT_CONFIRMED");
                return false;
            }
            Player p = onlinePlayer;
            if (p == null || !p.isOnline() || !owner.equals(p.getUniqueId())) {
                markUncertain(mountId, owner, now, "PLAYER_OFFLINE_XP_REFUND");
                return false;
            }
            if (tx.stage != Stage.RELEASING || !tx.refundMarked) {
                Txn releasing = tx.copy();
                releasing.stage = Stage.RELEASING;
                releasing.refundMarked = true;
                releasing.note = safeNote(note);
                MountState rel = st.copy();
                rel.txn = releasing;
                if (!store.put(rel)) return false;
                st = rel;
                tx = releasing;
            }
            Integer cur = totalXp(p);
            if (cur == null) {
                markUncertain(mountId, owner, now, "XP_API_UNAVAILABLE");
                return false;
            }
            int target;
            try {
                target = Math.addExact(cur, XP_COST);
            } catch (ArithmeticException ex) {
                markUncertain(mountId, owner, now, "XP_REFUND_UNCERTAIN");
                return false;
            }
            if (!setTotalXpRaw(p, target)) {
                markUncertain(mountId, owner, now, "XP_REFUND_UNCERTAIN");
                return false;
            }
            Integer rb = totalXp(p);
            if (rb == null || rb != target) {
                markUncertain(mountId, owner, now, "XP_REFUND_UNCERTAIN");
                return false;
            }
            if (!savePlayerChecked(p)) {
                markUncertain(mountId, owner, now, "XP_REFUND_UNCERTAIN");
                return false;
            }
            Integer after = totalXp(p);
            if (after == null || after != target) {
                markUncertain(mountId, owner, now, "XP_REFUND_UNCERTAIN");
                return false;
            }
            MountState next = st.copy();
            next.txn = null;
            boolean cleared = store.put(next);
            plugin.getLogger().info("[P3MountRecovery] AUDIT XP_REFUNDED mount=" + mountId + " owner=" + owner + " refunded=" + XP_COST);
            return cleared;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    // -------------------- Commands / clickable menu --------------------

    private void sendRecoveryList(Player p) {
        UUID owner = p.getUniqueId();
        List<OwnedMount> owned = ownRewardMounts(owner);
        if (owned.isEmpty()) {
            p.sendMessage("§6[坐骑恢复] §7未找到本人奖励回执对应的已发放坐骑记录。");
            return;
        }
        if (safeLocation == null || !safeLocation.test(p)) {
            p.sendMessage("§6[坐骑恢复] §e当前不在安全营地或本人主世界领地内，未显示恢复操作。");
            return;
        }
        boolean safe = true;
        int shown = 0;
        long now = System.currentTimeMillis();
        for (OwnedMount om : owned) {
            Optional<MountView> so = querySnapshot(om.mountId());
            if (so.isEmpty()) continue;
            MountView v = so.get();
            if (!om.mountId().equals(v.mountId()) || !owner.equals(v.ownerId())) continue;
            if (isActive(v)) {
                observeActiveSnapshot(om.mountId(), owner);
                continue;
            }
            if (!isDead(v)) continue;
            MountState st = observeDeadSnapshot(om.mountId(), owner, now);
            if (st == null || st.txn != null) continue; // pending/manual actions stay hidden
            if (st.deathAt <= 0L || now - st.deathAt < COOLDOWN_MS) {
                shown++;long remaining=Math.max(1L,(COOLDOWN_MS-Math.max(0L,now-st.deathAt)+59999L)/60000L);
                p.sendMessage("§7  • "+om.label()+"：疗养中，还需约 "+remaining+" 分钟。");continue;
            }
            List<String> options = new ArrayList<>();
            if (!st.freeUsed) {
                options.add("free");
            } else {
                Integer xp = totalXp(p);
                if (xp != null && xp >= XP_COST) options.add("xp");
                try {
                    if (accounts.available(owner, EntitlementKind.MOUNT_RESCUE_COUPON) >= 1L) options.add("coupon");
                } catch (RuntimeException ignored) {
                }
            }
            if (options.isEmpty()) continue;
            shown++;
            Component line = Component.text("  • " + om.label() + " ", NamedTextColor.GOLD);
            for (String opt : options) {
                String cmd = "/wq mount recover " + om.mountId() + " " + opt;
                String label = switch (opt) {
                    case "free" -> "[免费恢复]";
                    case "xp" -> "[" + XP_COST + " 经验点恢复]";
                    default -> "[1 张救援券恢复]";
                };
                line = line.append(Component.text(label + " ", NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.suggestCommand(cmd))
                        .hoverEvent(HoverEvent.showText(Component.text("点击填入后按回车确认：" + cmd, NamedTextColor.YELLOW))));
            }
            p.sendMessage(line);
        }
        if (shown == 0 && safe) {
            p.sendMessage("§6[坐骑恢复] §7当前没有满足条件的已死亡奖励坐骑（需死亡满30分钟、非待核对且费用可选）。");
        }
    }

    void handleMountCommand(CommandSender sender, String[] args) {
        if (sender == null || args == null || args.length == 0 || !"mount".equalsIgnoreCase(args[0])) return;
        String sub = args.length >= 2 && args[1] != null ? args[1].toLowerCase(Locale.ROOT) : "list";
        if (sender instanceof ConsoleCommandSender console) {
            if (sub.equals("pending") && args.length == 2) {
                for (String line : consolePendingLines()) console.sendMessage(line);
                return;
            }
            if (sub.equals("reconcile") && args.length == 5) {
                for (String line : consoleReconcileLines(args)) console.sendMessage(line);
                return;
            }
            console.sendMessage("[P3MountRecovery] 控制台仅支持 wq mount pending 或 wq mount reconcile <txId> <ownerUuid> <delivered|failed|xp-compensated|xp-not-charged>。");
            return;
        }
        if (!(sender instanceof Player p)) {
            sender.sendMessage("§c仅限本人在线玩家或控制台使用坐骑恢复指令。");
            return;
        }
        if (!enabled) {
            p.sendMessage("§6[坐骑恢复] §e坐骑恢复入口未启用（默认关闭）。");
            return;
        }
        if (!usable()) {
            p.sendMessage("§6[坐骑恢复] §c恢复账本不可用或处于故障关闭状态。");
            return;
        }
        if (!Bukkit.isPrimaryThread() || !playerAuthenticated(p)) {
            p.sendMessage("§6[坐骑恢复] §c仅限本人非OP生存玩家在授权状态下操作。");
            return;
        }
        if (sub.equals("list")) {
            if (args.length > 2) {
                p.sendMessage("§6[坐骑恢复] §e用法：/wq mount list（仅查看本人奖励坐骑）。");
                return;
            }
            sendRecoveryList(p);
            return;
        }
        if (sub.equals("recover")) {
            if (args.length != 4) {
                p.sendMessage("§6[坐骑恢复] §e用法：/wq mount recover <逻辑坐骑UUID> free|xp|coupon");
                return;
            }
            recoverCommand(p, args[2], args[3]);
            return;
        }
        p.sendMessage("§6[坐骑恢复] §e用法：/wq mount list 或 /wq mount recover <逻辑坐骑UUID> free|xp|coupon");
    }

    List<String> consolePendingLines() {
        List<String> out = new ArrayList<>();
        if (!enabled || store == null) {
            out.add("[P3MountRecovery] disabled");
            return List.copyOf(out);
        }
        if (store.fault().isPresent()) {
            out.add("[P3MountRecovery] fault=" + store.fault().get());
            return List.copyOf(out);
        }
        int pending = 0;
        try {
            for (MountState st : store.all()) {
                if (st.txn == null) continue;
                pending++;
                Txn t = st.txn;
                out.add("PENDING txId=" + t.id + " mountId=" + st.mountId + " owner=" + st.owner
                        + " pay=" + t.pay + " stage=" + t.stage + " at=" + t.at + " paidAt=" + t.paidAt
                        + " refundMarked=" + t.refundMarked + " note=" + t.note);
            }
        } catch (RuntimeException ex) {
            out.add("[P3MountRecovery] state read fault");
            return List.copyOf(out);
        }
        if (pending == 0) out.add("[P3MountRecovery] no pending recovery transactions");
        else out.add("[P3MountRecovery] pendingCount=" + pending
                + (accounts == null ? " accountLedger=INACTIVE" : " pendingConsumeTxs=" + accounts.listPendingConsumeTxs().size()));
        return List.copyOf(out);
    }

    List<String> consoleReconcileLines(String[] args) {
        List<String> out = new ArrayList<>();
        if (!enabled || store == null || accounts == null || store.fault().isPresent() || accounts.fault().isPresent()) {
            out.add("[P3MountRecovery] 状态或权益账本不可用，拒绝对账。");
            return List.copyOf(out);
        }
        String txId = args[2] == null ? "" : args[2];
        UUID owner;
        try {
            owner = canonicalUuid(args[3] == null ? "" : args[3]);
        } catch (RuntimeException ex) {
            out.add("[P3MountRecovery] owner UUID 无效。");
            return List.copyOf(out);
        }
        if (!txId.matches("[A-Za-z0-9_.:-]{1,128}")) {
            out.add("[P3MountRecovery] txId 无效。");
            return List.copyOf(out);
        }
        String verdict = args[4] == null ? "" : args[4].toLowerCase(Locale.ROOT);
        if (!Set.of("delivered", "failed", "xp-compensated", "xp-not-charged").contains(verdict)) {
            out.add("[P3MountRecovery] verdict 仅允许 delivered|failed|xp-compensated|xp-not-charged。");
            return List.copyOf(out);
        }
        if (!actorPolicy.allowsPlayerAction(owner, false)) {
            out.add("[P3MountRecovery] 目标账号不符合身份策略，拒绝对账。");
            return List.copyOf(out);
        }
        Player online = Bukkit.getPlayer(owner);
        if (online != null && online.isOnline()) {
            out.add("[P3MountRecovery] 玩家仍在线，请先让其退出并核对实际状态后再对账。");
            return List.copyOf(out);
        }
        MountState found = null;
        for (MountState st : store.all()) {
            if (st.txn != null && txId.equals(st.txn.id) && owner.equals(st.owner)) {
                found = st;
                break;
            }
        }
        if (found == null) {
            out.add("[P3MountRecovery] 未找到对应的待核对事务。");
            return List.copyOf(out);
        }
        MountView v = querySnapshot(found.mountId).orElse(null);
        boolean sameOwner = v != null && found.mountId.equals(v.mountId()) && owner.equals(v.ownerId());
        boolean active = sameOwner && isActive(v);
        boolean dead = sameOwner && isDead(v);
        long now = System.currentTimeMillis();
        if (verdict.equals("delivered")) {
            if (!active) {
                out.add("[P3MountRecovery] 公开快照未确认同一逻辑坐骑同一归属 ACTIVE，拒绝按 delivered 对账。");
                return List.copyOf(out);
            }
            boolean ok = finishSuccessInternal(found.mountId, owner, now, true);
            if (ok) {
                cancelTask(found.mountId);
                pendingMounts.remove(found.mountId);
                plugin.getLogger().info("[P3MountRecovery] AUDIT console delivered txId=" + txId + " mount=" + found.mountId + " owner=" + owner + " ok=true");
                out.add("[P3MountRecovery] delivered 对账完成。");
            } else {
                out.add("[P3MountRecovery] delivered 对账未完成（费用/账本状态不一致），保留待核对。");
            }
            return List.copyOf(out);
        }
        if (!dead) {
            out.add("[P3MountRecovery] 公开快照未确认同一逻辑坐骑同一归属 DEAD，拒绝对账。");
            return List.copyOf(out);
        }
        if (verdict.equals("failed")) {
            if (found.txn.pay == Pay.XP) {
                out.add("[P3MountRecovery] XP 事务不会自动退款；如已人工补偿请用 xp-compensated，如确认从未扣费请用 xp-not-charged。");
                return List.copyOf(out);
            }
            boolean ok = resolveFailureInternal(found.mountId, owner, now, null, "MANUAL_FAILED");
            if (ok) {
                cancelTask(found.mountId);
                pendingMounts.remove(found.mountId);
                plugin.getLogger().info("[P3MountRecovery] AUDIT console failed txId=" + txId + " mount=" + found.mountId + " owner=" + owner + " ok=true");
                out.add("[P3MountRecovery] failed 对账完成（救援券预留已释放/无需退款）。");
            } else {
                out.add("[P3MountRecovery] failed 对账未完成（可能已扣券或账本异常），保留待核对。");
            }
            return List.copyOf(out);
        }
        if (found.txn.pay != Pay.XP) {
            out.add("[P3MountRecovery] 该事务不是 XP 事务，不能使用 " + verdict + "。");
            return List.copyOf(out);
        }
        if (verdict.equals("xp-not-charged") && found.txn.paidAt > 0L) {
            out.add("[P3MountRecovery] 该 XP 事务已持久标记扣费完成，不能按 xp-not-charged 清除。");
            return List.copyOf(out);
        }
        MountState next = found.copy();
        next.txn = null;
        if (!store.put(next)) {
            out.add("[P3MountRecovery] 状态提交失败，保留待核对。");
            return List.copyOf(out);
        }
        cancelTask(found.mountId);
        pendingMounts.remove(found.mountId);
        plugin.getLogger().info("[P3MountRecovery] AUDIT console " + verdict + " txId=" + txId + " mount=" + found.mountId
                + " owner=" + owner + " ok=true (no automatic XP refund)");
        out.add("[P3MountRecovery] " + verdict + " 对账完成（代码未重复退款；仅人工确认）。");
        return List.copyOf(out);
    }

    List<String> tabComplete(CommandSender sender, String[] args) {
        if (args == null || args.length == 0 || !"mount".equalsIgnoreCase(args[0])) return List.of();
        String prefix = args[args.length - 1] == null ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 2) {
            List<String> base = sender instanceof ConsoleCommandSender ? List.of("pending", "reconcile") : List.of("list", "recover");
            return base.stream().filter(x -> x.startsWith(prefix)).toList();
        }
        if (args.length == 4 && "recover".equalsIgnoreCase(args[1])) {
            return List.of("free", "xp", "coupon").stream().filter(x -> x.startsWith(prefix)).toList();
        }
        if (args.length == 5 && "reconcile".equalsIgnoreCase(args[1]) && sender instanceof ConsoleCommandSender) {
            return List.of("delivered", "failed", "xp-compensated", "xp-not-charged").stream().filter(x -> x.startsWith(prefix)).toList();
        }
        return List.of(); // never enumerate other-account data or hidden actions
    }

    @Override
    public void close() {
        closed = true;
        for (UUID id : new ArrayList<>(readbackTasks.keySet())) cancelTask(id);
        pendingMounts.clear();
        if (store != null) {
            try {
                store.close();
            } catch (RuntimeException ignored) {
            }
        }
    }
}
