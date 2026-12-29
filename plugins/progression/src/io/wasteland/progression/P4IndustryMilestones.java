package io.wasteland.progression;

import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import io.github.thebusybiscuit.slimefun4.api.events.AsyncMachineOperationFinishEvent;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerProfile;
import io.github.thebusybiscuit.slimefun4.api.researches.Research;
import io.github.thebusybiscuit.slimefun4.core.networks.cargo.CargoNet;
import io.github.thebusybiscuit.slimefun4.core.networks.energy.EnergyNet;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.implementation.operations.CraftingOperation;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import me.pikamug.quests.BukkitQuestsPlugin;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.Objects.SlimefunItem.abstractItems.AContainer;
import com.xzavier0722.mc.plugin.slimefuncomplib.event.cargo.CargoOperationEvent;
import com.xzavier0722.mc.plugin.slimefuncomplib.event.cargo.CargoWithdrawEvent;
import com.xzavier0722.mc.plugin.slimefuncomplib.event.cargo.CargoInsertEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.block.data.type.Chest;
import org.bukkit.command.ConsoleCommandSender;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.ayosynk.landClaimPlugin.models.ClaimProfile;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Container;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Personal, optional industrial growth milestones for the approved P4 first-batch supplement.
 *
 * <p>All numbers come from {@link P4SupplementData}; all receipts/registrations live in an isolated
 * {@link P4IndustryLedger}. Nothing here touches chapter/state/season ledgers, world score, other
 * players' data or the legacy progression.</p>
 *
 * <p>Attribution is never guessed from nearby players: a player must explicitly register their own or
 * trusted-claim workshop, and only that registered player (online, nearby, still claim-authorized) can
 * receive credit for real Slimefun machine completions at the exact registered machine block. The async
 * finish listener copies only immutable evidence into a bounded queue; all world/ledger work happens on
 * the primary thread. Cargo transfer proof is a short explicit window with fail-closed checks (no chunk
 * loading, no map-wide scanning, void on manual inventory access/network change/timeout).</p>
 */
final class P4IndustryMilestones implements Listener, AutoCloseable {
    enum State { DONE, IN_FLIGHT, AVAILABLE, LOCKED }

    record Status(State state, String detail, List<String> missing) {}
    record MilestoneView(P4SupplementData.Milestone milestone, State state, String statusText,
                         List<String> lines, boolean claimable) {}
    record BlockRef(String id, int x, int y, int z) {
        String encode() { return id + "@" + x + "," + y + "," + z; }
        boolean matches(String machineId, int bx, int by, int bz) {
            return id.equals(machineId) && x == bx && y == by && z == bz;
        }
    }
    record Workshop(String world, List<BlockRef> blocks) {
        boolean has(String id, int x, int y, int z) {
            for (BlockRef b : blocks) if (b.matches(id, x, y, z)) return true;
            return false;
        }
        boolean hasId(String id) {
            for (BlockRef b : blocks) if (b.id().equals(id)) return true;
            return false;
        }
    }
    private record MachineSnapshot(String world, int x, int y, int z, String machineId, String token,
                                   long observedAt, List<RecipeItem> inputs, List<RecipeItem> outputs) {}

    static final Set<String> WORKSHOP_MACHINES = Set.of(
            "COAL_GENERATOR", "ENERGY_REGULATOR", "ELECTRIC_FURNACE", "ELECTRIC_ORE_GRINDER",
            "ELECTRIC_DUST_WASHER", "CARGO_MANAGER", "CARGO_NODE", "CARGO_NODE_INPUT", "CARGO_NODE_OUTPUT");
    private static final Set<String> SOURCE_MACHINES = Set.of(
            "ELECTRIC_FURNACE", "ELECTRIC_ORE_GRINDER", "ELECTRIC_DUST_WASHER");
    private static final Set<String> MILESTONE_MACHINES = Set.of("ELECTRIC_FURNACE", "ELECTRIC_ORE_GRINDER");
    private static final int MAX_PENDING_FINISHES = 64;
    private static final long MAX_FINISH_AGE_MS = 5_000L;
    private static final int WORKSHOP_SCAN_RADIUS_XZ = 8;
    private static final int WORKSHOP_SCAN_RADIUS_Y = 6;
    private static final int MAX_WORKSHOP_BLOCKS = 32;
    private static final double NEAR_MACHINE_DISTANCE_SQ = 32.0 * 32.0;
    private static final double CARGO_NEAR_DISTANCE_SQ = 48.0 * 48.0;
    private static final long CARGO_WINDOW_MS = 60_000L;
    private static final int RECENT_BATCH_TOKENS = 8;
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    private final JavaPlugin plugin;
    private final String worldName;
    private final P4SupplementData.Spec data;
    private final P4IndustryLedger ledger;
    private final SeasonC6MachineBridge.OperationIdentityTokens operationTokens =
            new SeasonC6MachineBridge.OperationIdentityTokens();
    private final ArrayBlockingQueue<MachineSnapshot> finishQueue = new ArrayBlockingQueue<>(MAX_PENDING_FINISHES);
    private final Map<UUID, CargoWindow> cargoWindows = new HashMap<>();
    // A machine has at most one active personal verified input transfer; never persist across restart.
    private record Deposit(UUID player, long since, long expires, Map<String,Integer> remaining) {}
    private final Map<Location,Deposit> deposits = new HashMap<>();
    private final Map<Location,UUID> pendingDeposits = new HashMap<>();
    private BukkitTask ticker;
    private volatile boolean closed;

    private static final class CargoWindow {
        final UUID player;
        final Location machine, input, output, manager, chest;
        final String frequency;
        final CargoNet network;
        final Map<String, Integer> baselineMachine, baselineChest;
        final long deadlineMs;
        boolean withdrew, inserted;
        long withdrawalAt;
        Map<String,Integer> transferSourceBefore, transferChestBefore, pairedLoss;
        CargoWindow(UUID player, Location machine, Location input, Location output, Location manager,
                    Location chest, String frequency, CargoNet network,
                    Map<String, Integer> baselineMachine, Map<String, Integer> baselineChest, long deadlineMs) {
            this.player = player;
            this.machine = machine.clone();
            this.input = input.clone();
            this.output = output.clone();
            this.manager = manager.clone();
            this.chest = chest.clone();
            this.frequency = frequency;
            this.network = network;
            this.baselineMachine = baselineMachine;
            this.baselineChest = baselineChest;
            this.deadlineMs = deadlineMs;
        }
    }

    private P4IndustryMilestones(JavaPlugin plugin, String worldName, P4SupplementData.Spec data,
                                 P4IndustryLedger ledger) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.worldName = Objects.requireNonNull(worldName, "worldName");
        this.data = Objects.requireNonNull(data, "data");
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        this.ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 10L);
    }

    static P4IndustryMilestones start(JavaPlugin plugin, String worldName, boolean enabled, Path dataDir) throws IOException {
        if (!enabled) return null;
        P4SupplementData.Spec data = P4SupplementData.data();
        if (data == null) throw new IOException("p4-supplement.json missing or invalid");
        P4IndustryLedger ledger = P4IndustryLedger.open(dataDir.resolve("p4-industry-milestones.ledger"));
        try { return new P4IndustryMilestones(plugin, worldName, data, ledger); }
        catch (RuntimeException | LinkageError ex) { ledger.close(); throw ex; }
    }

    boolean enabled() { return !closed; }
    P4SupplementData.Spec data() { return data; }

    // ------------------------------------------------------------------ status / views

    Status status(Player p, P4SupplementData.Milestone m) {
        if (p == null || m == null || !runtimeActive()) return new Status(State.LOCKED, "状态暂不可用", List.of("状态暂不可用"));
        String stored = ledger.get(statusKey(p.getUniqueId(), m.id()));
        if (P4IndustryLedger.STATUS_DONE.equals(stored))
            return new Status(State.DONE, "已领取", List.of());
        if (P4IndustryLedger.STATUS_IN_FLIGHT.equals(stored))
            return new Status(State.IN_FLIGHT, "领取待核对，未重复发放", List.of("领取待核对，请联系管理员核对回执"));
        List<String> prerequisites = missingPrerequisites(p, m.id());
        if (!prerequisites.isEmpty()) return new Status(State.LOCKED, "缺前置", prerequisites);
        if (P4IndustryLedger.STATUS_AVAILABLE.equals(stored)) return new Status(State.AVAILABLE, "已达成，可领取", List.of());
        return switch (m.requirementType()) {
            case "quest" -> questCompleted(p, m.questId())
                    ? new Status(State.AVAILABLE, "已完成委托，可领取", List.of())
                    : new Status(State.LOCKED, "未满足", List.of("尚未完成工程师委托 " + m.questId()));
            case "research" -> {
                List<String> missing = missingResearch(p, m.research());
                yield missing.isEmpty()
                        ? new Status(State.AVAILABLE, "已研究，可领取", List.of())
                        : new Status(State.LOCKED, "缺研究", missing);
            }
            case "proof_power" -> new Status(State.LOCKED, "待完成",
                    List.of("登记工坊后，用真实煤发电机＋能源调节器＋电炉/碎矿机完成一次合法加工"));
            case "proof_batches" -> new Status(State.LOCKED, "待完成",
                    List.of("已登记工坊真实加工批次 " + batches(p.getUniqueId()) + "/4（首批可计入）"));
            case "proof_cargo" -> new Status(State.LOCKED, "待完成",
                    List.of("在已登记工坊搭建同频道货运线后，主动核验一次真实自动取料"));
            default -> new Status(State.LOCKED, "待完成", List.of("尚未达成"));
        };
    }

    List<MilestoneView> views(Player p) {
        List<MilestoneView> out = new ArrayList<>();
        if (p == null || closed) return out;
        for (P4SupplementData.Milestone m : data.milestones()) {
            Status st = status(p, m);
            List<String> lines = new ArrayList<>();
            lines.add("状态：" + switch (st.state()) {
                case DONE -> "✅ 已领取";
                case IN_FLIGHT -> "领取待核对";
                case AVAILABLE -> "可领取";
                case LOCKED -> "未满足";
            });
            lines.add("条件：" + m.requirement());
            for (String miss : st.missing()) lines.add("缺：" + miss);
            lines.add("奖励：" + data.rewardText(m.rewards()));
            if (!m.note().isBlank()) lines.add(m.note());
            if (st.state() == State.AVAILABLE) lines.add("点击领取（一次领取）");
            out.add(new MilestoneView(m, st.state(), st.detail(), List.copyOf(lines), st.state() == State.AVAILABLE));
        }
        return List.copyOf(out);
    }

    String nextStepSummary(Player p) {
        if (p == null || closed) return "工业起步暂不可用";
        int done = 0;
        P4SupplementData.Milestone next = null;
        for (P4SupplementData.Milestone m : data.milestones()) {
            Status st = status(p, m);
            if (st.state() == State.DONE) { done++; continue; }
            if (next == null) next = m;
        }
        if (next == null) return "全部里程碑已完成（" + done + "/" + data.milestones().size() + "）";
        Status st = status(p, next);
        String tail = st.missing().isEmpty() ? next.title() : next.title() + " · " + st.missing().get(0);
        return done + "/" + data.milestones().size() + " 已完成 · 下一步：" + tail;
    }

    private boolean runtimeActive() {
        return !closed && Bukkit.isPrimaryThread() && plugin instanceof WastelandProgression wp
                && wp.p4SupplementRuntimeActive() && ledger.fault().isEmpty();
    }

    private List<String> missingPrerequisites(Player p, String id) {
        List<String> missing = new ArrayList<>();
        if (!questCompleted(p, "vol22")) missing.add("尚未完成工程师委托 vol22");
        if (!id.equals("workshop_prep_1") && !id.equals("workshop_prep_2")) {
            missing.addAll(missingResearch(p, List.of("copper_wire", "electric_motor", "gilded_iron")));
            if (id.equals("cargo_starter") || id.equals("first_cargo_transfer")) {
                String step = ledger.get(statusKey(p.getUniqueId(), "auto_processing_4"));
                if (!P4IndustryLedger.STATUS_DONE.equals(step) && !P4IndustryLedger.STATUS_AVAILABLE.equals(step))
                    missing.add("尚未完成连续自动加工（4 批）");
            }
            if (id.equals("first_cargo_transfer")) missing.addAll(missingResearch(p, List.of("cargo_basics", "cargo_nodes")));
        }
        return missing;
    }

    private List<String> missingResearch(Player p, List<String> keys) {
        List<String> missing = new ArrayList<>();
        for (String key : keys) if (!researchUnlocked(p, key)) missing.add("未研究：" + data.researchName(key) + " (" + key + ")");
        return missing;
    }

    private boolean researchUnlocked(Player p, String key) {
        try {
            NamespacedKey nk = NamespacedKey.fromString("slimefun:" + key);
            if (nk == null) return false;
            Research research = Research.getResearch(nk).orElse(null);
            if (research == null) return false;
            return PlayerProfile.find(p).map(profile -> profile.hasUnlocked(research)).orElse(false);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean questCompleted(Player p, String questId) {
        try {
            var raw = Bukkit.getPluginManager().getPlugin("Quests");
            if (!(raw instanceof BukkitQuestsPlugin qp) || !qp.isEnabled()) return false;
            var quester = qp.getQuester(p.getUniqueId());
            if (quester == null) return false;
            for (var q : quester.getCompletedQuests())
                if (q != null && questId.equals(q.getId())) return true;
            for (var entry : quester.getAmountsCompleted().entrySet())
                if (entry.getKey() != null && questId.equals(entry.getKey().getId())
                        && entry.getValue() != null && entry.getValue() > 0) return true;
            return false;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private int batches(UUID player) {
        String raw = ledger.get("player." + player + ".batches");
        if (raw == null) return 0;
        try { return Math.max(0, Math.min(4, Integer.parseInt(raw))); }
        catch (NumberFormatException ex) { return 0; }
    }

    // ------------------------------------------------------------------ claim / delivery

    void claim(Player p, String milestoneId) {
        if (closed) { p.sendMessage("§e工业里程碑暂不可用。"); return; }
        P4SupplementData.Milestone m = data.milestone(milestoneId);
        if (m == null) { p.sendMessage("§c未知里程碑编号。"); return; }
        if (!eligibleClaimPlayer(p)) { p.sendMessage("§c仅限在线生存模式非 OP 玩家领取。"); return; }
        if (!Bukkit.isPrimaryThread()) { p.sendMessage("§c请在游戏内主线程领取。"); return; }
        Status st = status(p, m);
        switch (st.state()) {
            case DONE -> { p.sendMessage("§e该里程碑奖励已领取过，不能重复领取。"); return; }
            case IN_FLIGHT -> { p.sendMessage("§e该奖励领取状态待核对，未重复发放；请联系管理员核对回执。"); return; }
            case LOCKED -> { p.sendMessage("§e尚未满足条件：" + String.join("；", st.missing())); return; }
            case AVAILABLE -> {}
        }
        if (ledger.fault().isPresent()) { p.sendMessage("§c奖励账本处于故障保护状态，未发放。"); return; }
        List<ItemStack> stacks;
        try {
            for (P4SupplementData.RewardItem reward : m.rewards().items()) {
                if (!reward.slimefun()) continue;
                SlimefunItem sf = SlimefunItem.getById(reward.id());
                if (sf == null || sf.isDisabled() || !sf.canUse(p,false)) throw new IllegalStateException("未解锁原生奖励物品："+reward.name());
            }
            stacks = buildRewardStacks(m.rewards());
        } catch (RuntimeException | LinkageError ex) {
            p.sendMessage("§c奖励物品校验失败，未发放：" + ex.getMessage());
            return;
        }
        ItemStack[] storage = p.getInventory().getStorageContents();
        int empty = 0;
        for (ItemStack stack : storage) if (isEmpty(stack)) empty++;
        if (stacks.size() > empty) {
            p.sendMessage("§e背包空位不足：完整奖励需要 " + stacks.size() + " 个空位（当前 " + empty + "），未发放，请清理后重试。");
            return;
        }
        ItemStack[] snapshot = deepClone(storage);
        ItemStack[] staged = deepClone(storage);
        int next = 0;
        for (ItemStack reward : stacks) {
            while (next < staged.length && !isEmpty(staged[next])) next++;
            if (next >= staged.length) { p.sendMessage("§e背包空位不足，未发放。"); return; }
            staged[next++] = reward.clone();
        }
        try {
            ledger.put(statusKey(p.getUniqueId(), m.id()), P4IndustryLedger.STATUS_IN_FLIGHT);
        } catch (RuntimeException ex) {
            p.sendMessage("§c账本写入失败，未发放，请稍后重试。");
            return;
        }
        try {
            p.getInventory().setStorageContents(deepClone(staged));
            p.saveData();
            ItemStack[] readback = p.getInventory().getStorageContents();
            if (sameStorage(readback, staged)) {
                try {
                    ledger.put(statusKey(p.getUniqueId(), m.id()), P4IndustryLedger.STATUS_DONE);
                } catch (RuntimeException ex) {
                    plugin.getLogger().severe("[P4-Industry] reward delivered but DONE persist failed for "
                            + p.getUniqueId() + " " + m.id() + "; receipt stays IN_FLIGHT (no duplicate grant)");
                }
                p.sendMessage("§a已领取【" + m.title() + "】：" + data.rewardText(m.rewards()));
                return;
            }
            // Readback mismatch: revert only when storage is provably unchanged, otherwise stay IN_FLIGHT.
            revertOrKeepInFlight(p, m, snapshot);
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P4-Industry] claim write/save uncertainty for " + p.getUniqueId()
                    + " " + m.id() + ": " + ex.getClass().getSimpleName());
            revertOrKeepInFlight(p, m, snapshot);
        }
    }

    private void revertOrKeepInFlight(Player p, P4SupplementData.Milestone m, ItemStack[] snapshot) {
        try {
            ItemStack[] current = p.getInventory().getStorageContents();
            if (current != null && sameStorage(current, snapshot)) {
                if (m.requirementType().startsWith("proof_"))
                    ledger.put(statusKey(p.getUniqueId(), m.id()), P4IndustryLedger.STATUS_AVAILABLE);
                else
                    ledger.remove(statusKey(p.getUniqueId(), m.id()));
                p.sendMessage("§e奖励发放未完成，背包未改变；请稍后重试。");
                return;
            }
        } catch (RuntimeException ignored) {
        }
        p.sendMessage("§c领取写入结果待核对，请勿重复操作并联系管理员核对回执。");
    }

    private List<ItemStack> buildRewardStacks(P4SupplementData.Rewards rewards) {
        List<ItemStack> stacks = new ArrayList<>();
        if (rewards.xp() > 0) {
            if (rewards.xp() % P4SupplementData.BOTTLE_XP != 0)
                throw new IllegalStateException("经验奖励不是研究经验瓶整数倍");
            int bottles = rewards.xp() / P4SupplementData.BOTTLE_XP;
            int max = Math.max(1, Material.EXPERIENCE_BOTTLE.getMaxStackSize());
            int remaining = bottles;
            while (remaining > 0) {
                int n = Math.min(remaining, max);
                stacks.add(TaskExperienceBottle.research(n));
                remaining -= n;
            }
        }
        for (P4SupplementData.RewardItem item : rewards.items()) {
            if (item.slimefun()) {
                SlimefunItem sf = SlimefunItem.getById(item.id());
                if (sf == null || sf.isDisabled())
                    throw new IllegalStateException("科技物品当前不可用：" + item.name());
                ItemStack template = sf.getItem();
                if (!(template instanceof SlimefunItemStack sfStack) || !item.id().equals(sfStack.getItemId()))
                    throw new IllegalStateException("科技物品模板校验失败：" + item.name());
                int max = Math.max(1, template.getMaxStackSize());
                int remaining = item.amount();
                while (remaining > 0) {
                    int n = Math.min(remaining, max);
                    ItemStack clone = template.clone();
                    clone.setAmount(n);
                    SlimefunItem byItem = SlimefunItem.getByItem(clone);
                    if (byItem == null || !item.id().equals(byItem.getId()))
                        throw new IllegalStateException("科技物品克隆校验失败：" + item.name());
                    stacks.add(clone);
                    remaining -= n;
                }
            } else {
                Material material = Material.matchMaterial(item.id());
                if (material == null || material.isAir() || !material.isItem())
                    throw new IllegalStateException("原版物品当前不可用：" + item.name());
                int max = Math.max(1, material.getMaxStackSize());
                int remaining = item.amount();
                while (remaining > 0) {
                    int n = Math.min(remaining, max);
                    stacks.add(new ItemStack(material, n));
                    remaining -= n;
                }
            }
        }
        if (stacks.size() > 36) throw new IllegalStateException("奖励包超过背包容量");
        return stacks;
    }

    private boolean eligibleClaimPlayer(Player p) {
        return runtimeActive() && p != null && p.isOnline() && !p.isDead() && p.getGameMode() == GameMode.SURVIVAL && !p.isOp() && plugin instanceof WastelandProgression wp && wp.p4SupplementPlayerAllowed(p);
    }

    private String statusKey(UUID player, String milestoneId) {
        return "player." + player + "." + milestoneId + ".status";
    }

    // ------------------------------------------------------------------ workshop registration

    String registerWorkshop(Player p) {
        if (closed) return "工业里程碑暂不可用。";
        if (!eligibleWorkshopPlayer(p)) return "仅限主世界生存模式非 OP 玩家登记工坊。";
        if (!Bukkit.isPrimaryThread()) return "请在游戏内登记工坊。";
        if (!questCompleted(p, "vol22")) return "尚未完成工程师委托 vol22。";
        World world = p.getWorld();
        Location origin = p.getLocation();
        int ox = origin.getBlockX(), oy = origin.getBlockY(), oz = origin.getBlockZ();
        int minY = Math.max(world.getMinHeight(), oy - WORKSHOP_SCAN_RADIUS_Y);
        int maxY = Math.min(world.getMaxHeight() - 1, oy + WORKSHOP_SCAN_RADIUS_Y);
        TreeSet<BlockRef> found = new TreeSet<>(Comparator.comparing(BlockRef::id)
                .thenComparingInt(BlockRef::x).thenComparingInt(BlockRef::y).thenComparingInt(BlockRef::z));
        for (int cx = (ox - WORKSHOP_SCAN_RADIUS_XZ) >> 4; cx <= (ox + WORKSHOP_SCAN_RADIUS_XZ) >> 4; cx++) {
            for (int cz = (oz - WORKSHOP_SCAN_RADIUS_XZ) >> 4; cz <= (oz + WORKSHOP_SCAN_RADIUS_XZ) >> 4; cz++) {
                if (!world.isChunkLoaded(cx, cz)) continue;
                int x0 = Math.max(ox - WORKSHOP_SCAN_RADIUS_XZ, cx << 4);
                int x1 = Math.min(ox + WORKSHOP_SCAN_RADIUS_XZ, (cx << 4) + 15);
                int z0 = Math.max(oz - WORKSHOP_SCAN_RADIUS_XZ, cz << 4);
                int z1 = Math.min(oz + WORKSHOP_SCAN_RADIUS_XZ, (cz << 4) + 15);
                for (int x = x0; x <= x1; x++) {
                    for (int z = z0; z <= z1; z++) {
                        for (int y = minY; y <= maxY; y++) {
                            Location loc = new Location(world, x, y, z);
                            Block block = world.getBlockAt(x, y, z);
                            if (block.getType().isAir()) continue;
                            try {
                                var blockData = StorageCacheUtils.getBlock(loc);
                                if (blockData == null || !blockData.isDataLoaded() || blockData.isPendingRemove()) continue;
                                String sfId = blockData.getSfId();
                                if (sfId == null || !WORKSHOP_MACHINES.contains(sfId)) continue;
                                SlimefunItem item = SlimefunItem.getById(sfId);
                                if (item == null || item.isDisabled()) continue;
                                if (!isTrustedWorkshopLocation(loc, p.getUniqueId())) continue;
                                found.add(new BlockRef(sfId, x, y, z));
                            } catch (RuntimeException | LinkageError ignored) {
                            }
                        }
                    }
                }
            }
        }
        if (found.isEmpty())
            return "附近 8 格内没有可登记的已授权科技机器（需在本人或可信领地的已加载区块内）。";
        if (found.size() > MAX_WORKSHOP_BLOCKS)
            return "附近机器超过 " + MAX_WORKSHOP_BLOCKS + " 台，请靠近目标机器后再登记。";
        List<BlockRef> blocks = List.copyOf(found);
        StringBuilder encoded = new StringBuilder();
        for (BlockRef b : blocks) {
            if (encoded.length() > 0) encoded.append(';');
            encoded.append(b.encode());
        }
        try {
            ledger.putAll(Map.of(
                    "workshop." + p.getUniqueId() + ".world", worldName,
                    "workshop." + p.getUniqueId() + ".blocks", encoded.toString()));
        } catch (RuntimeException ex) {
            return "工坊登记写入失败，请稍后重试。";
        }
        Map<String, Integer> counts = new TreeMap<>();
        for (BlockRef b : blocks) counts.merge(b.id(), 1, Integer::sum);
        List<String> parts = new ArrayList<>();
        counts.forEach((id, n) -> parts.add(WastelandProgression.machineNames(id) + "×" + n));
        deposits.entrySet().removeIf(e -> p.getUniqueId().equals(e.getValue().player()));
        cargoWindows.remove(p.getUniqueId());
        return "已登记当前工坊（" + blocks.size() + " 台）：" + String.join("、", parts) + "。请亲自将原料放入空闲电炉/碎矿机输入槽，等待真实加工，5 分钟内可累计 4 批。";
    }

    private boolean eligibleWorkshopPlayer(Player p) {
        return eligibleClaimPlayer(p) && p.getWorld() != null && worldName.equals(p.getWorld().getName());
    }

    private Workshop workshop(UUID player) {
        if (player == null) return null;
        String world = ledger.get("workshop." + player + ".world");
        String raw = ledger.get("workshop." + player + ".blocks");
        if (world == null || raw == null || !world.equals(worldName) || raw.isBlank()) return null;
        List<BlockRef> blocks = new ArrayList<>();
        try {
            for (String part : raw.split(";")) {
                int at = part.indexOf('@');
                if (at <= 0) return null;
                String id = part.substring(0, at);
                String[] xyz = part.substring(at + 1).split(",");
                if (xyz.length != 3 || !WORKSHOP_MACHINES.contains(id)) return null;
                blocks.add(new BlockRef(id, Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2])));
            }
        } catch (RuntimeException ex) {
            return null;
        }
        return blocks.isEmpty() ? null : new Workshop(world, List.copyOf(blocks));
    }

    private boolean isTrustedWorkshopLocation(Location loc, UUID player) {
        if (!Bukkit.isPrimaryThread() || loc == null || loc.getWorld() == null || player == null) return false;
        try {
            if (!Bukkit.getPluginManager().isPluginEnabled("LandClaimPlugin")) return false;
            LandClaimAPI api = LandClaimAPI.getInstance();
            if (api == null) return false;
            String world = loc.getWorld().getName();
            int x = loc.getBlockX(), z = loc.getBlockZ();
            if (!loc.getWorld().isChunkLoaded(x >> 4, z >> 4)) return false;
            ClaimProfile claim = api.getClaimAt(world, x >> 4, z >> 4);
            if (claim == null || claim.isAdminClaim()) return false;
            return api.isOwner(claim, player) || api.isMember(claim, player) || api.isTrusted(claim, player);
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private Location blockLocation(World world, BlockRef ref) {
        return new Location(world, ref.x(), ref.y(), ref.z());
    }

    private boolean liveBlock(Location loc, String expectedId) {
        try {
            if (loc == null || loc.getWorld() == null) return false;
            World world = loc.getWorld();
            int x = loc.getBlockX(), y = loc.getBlockY(), z = loc.getBlockZ();
            if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
            if (y < world.getMinHeight() || y >= world.getMaxHeight()) return false;
            var blockData = StorageCacheUtils.getBlock(loc);
            if (blockData == null || !blockData.isDataLoaded() || blockData.isPendingRemove()) return false;
            if (!expectedId.equals(blockData.getSfId())) return false;
            SlimefunItem item = SlimefunItem.getById(expectedId);
            if (item == null || item.isDisabled()) return false;
            Material expected = item.getItem().getType();
            Material actual = world.getBlockAt(x, y, z).getType();
            // Native Slimefun head items can be attached to a wall. Identity is already checked above.
            if (expected == Material.PLAYER_HEAD && actual == Material.PLAYER_WALL_HEAD) return true;
            if (expected.isBlock()) return actual == expected;
            return actual == expected || actual == Material.FURNACE || actual == Material.PLAYER_WALL_HEAD;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ async finish bridge + tick

    @EventHandler(priority = EventPriority.MONITOR)
    public void onMachineFinish(AsyncMachineOperationFinishEvent event) {
        if (closed || event == null) return;
        long observedAt = System.currentTimeMillis();
        try {
            if (!(event.getProcessor().getOwner() instanceof SlimefunItem sf)) return;
            String machineId = sf.getId();
            if (!MILESTONE_MACHINES.contains(machineId)) return;
            if (!(event.getOperation() instanceof CraftingOperation op) || !op.isFinished()) return;
            var pos = event.getPosition();
            if (pos == null || pos.getWorld() == null || !worldName.equals(pos.getWorld().getName())) return;
            var outputs = C5OperationEvidenceExtractor.ItemEvidence.copyStacks(op.getResults());
            if (outputs.isEmpty()) return;
            var inputs = C5OperationEvidenceExtractor.ReflectiveExtractor.INSTANCE.extract(op);
            if (inputs == null || inputs.isEmpty()) return;
            String token = operationTokens.claimToken(op);
            if (token == null) return;
            MachineSnapshot snapshot = new MachineSnapshot(worldName, pos.getX(), pos.getY(), pos.getZ(),
                    machineId, token, observedAt, inputs.get(), outputs.get());
            finishQueue.offer(snapshot); // bounded: overflow silently drops (fail closed)
        } catch (RuntimeException | LinkageError ignored) {
            // Fail closed: never fall back to a synthetic grant on a broken event.
        }
    }

    private void tick() {
        if (!runtimeActive()) { finishQueue.clear(); deposits.clear(); pendingDeposits.clear(); cargoWindows.clear(); return; }
        try {
            deposits.entrySet().removeIf(e -> System.currentTimeMillis() > e.getValue().expires());
            int drained = 0;
            MachineSnapshot snapshot;
            while (drained++ < 16 && (snapshot = finishQueue.poll()) != null) processMachineFinish(snapshot);
            if (!cargoWindows.isEmpty()) tickCargoWindows(System.currentTimeMillis());
        } catch (RuntimeException | LinkageError ex) {
            plugin.getLogger().warning("[P4-Industry] tick failed closed: " + ex.getClass().getSimpleName());
        }
    }

    private void processMachineFinish(MachineSnapshot snapshot) {
        long now = System.currentTimeMillis();
        if (now - snapshot.observedAt() < -1_000L || now - snapshot.observedAt() > MAX_FINISH_AGE_MS) return;
        World world = Bukkit.getWorld(snapshot.world());
        if (world == null) return;
        Location machineLoc = new Location(world, snapshot.x(), snapshot.y(), snapshot.z());
        if (!liveBlock(machineLoc, snapshot.machineId())) return;
        if (!MILESTONE_MACHINES.contains(snapshot.machineId())) return;
        Deposit deposit = deposits.get(machineLoc);
        if (deposit == null || snapshot.observedAt() < deposit.since() || now > deposit.expires()) return;
        UUID uuid = deposit.player();
        Player p = Bukkit.getPlayer(uuid);
        Workshop ws = workshop(uuid);
        if (!eligibleWorkshopPlayer(p) || ws == null || !ws.world().equals(snapshot.world())
                || !ws.has(snapshot.machineId(), snapshot.x(), snapshot.y(), snapshot.z())
                || p.getLocation().distanceSquared(machineLoc.clone().add(0.5,0.5,0.5)) > NEAR_MACHINE_DISTANCE_SQ
                || !isTrustedWorkshopLocation(machineLoc, uuid) || !missingPrerequisites(p, "first_power").isEmpty()
                || !researchUnlocked(p, snapshot.machineId().equals("ELECTRIC_FURNACE") ? "electric_furnaces" : "electric_ore_grinding")
                || !verifyPowerGrid(ws, snapshot.machineId(), machineLoc, uuid)
                || !registeredRecipeMatches(snapshot)) {
            deposits.remove(machineLoc); return;
        }
        Map<String,Integer> left = consumeProof(deposit.remaining(), recipeCounts(snapshot.inputs()));
        if (left == null) { deposits.remove(machineLoc); return; }
        if (left.isEmpty()) deposits.remove(machineLoc);
        else deposits.put(machineLoc, new Deposit(uuid, deposit.since(), deposit.expires(), left));
        grantPowerIfEligible(p, ws, snapshot, machineLoc);
        Location regulator = EnergyNet.getNetworkFromLocation(machineLoc).getRegulator();
        if (regulator != null) grantBatchProgress(p, snapshot, regulator.getBlockX()+","+regulator.getBlockY()+","+regulator.getBlockZ());
    }

    private static Map<String,Integer> recipeCounts(List<RecipeItem> items) {
        Map<String,Integer> result = new TreeMap<>();
        if (items != null) for (RecipeItem item : items) result.merge(item.itemId(), item.amount(), Integer::sum);
        return result;
    }

    static Map<String,Integer> consumeProof(Map<String,Integer> supplied, Map<String,Integer> recipe) {
        if (supplied == null || recipe == null || recipe.isEmpty()) return null;
        Map<String,Integer> result = new TreeMap<>(supplied);
        for (var e : recipe.entrySet()) {
            int available = result.getOrDefault(e.getKey(),0);
            if (e.getValue() <= 0 || e.getValue() > available) return null;
            if (available == e.getValue()) result.remove(e.getKey());
            else result.put(e.getKey(), available-e.getValue());
        }
        return Map.copyOf(result);
    }

    private boolean registeredRecipeMatches(MachineSnapshot snapshot) {
        try {
            if (!(SlimefunItem.getById(snapshot.machineId()) instanceof AContainer machine)) return false;
            var inputs = recipeCounts(snapshot.inputs());
            var outputs = recipeCounts(snapshot.outputs());
            if (inputs.isEmpty() || outputs.isEmpty()) return false;
            for (var recipe : machine.getMachineRecipes()) {
                var in = C5OperationEvidenceExtractor.ItemEvidence.copyStacks(recipe.getInput());
                var out = C5OperationEvidenceExtractor.ItemEvidence.copyStacks(recipe.getOutput());
                if (in.isPresent() && out.isPresent()
                        && inputs.equals(recipeCounts(in.get())) && outputs.equals(recipeCounts(out.get()))) return true;
            }
        } catch (RuntimeException | LinkageError ignored) {}
        return false;
    }

    private void grantPowerIfEligible(Player p, Workshop ws, MachineSnapshot snapshot, Location machineLoc) {
        String milestoneId = "first_power";
        if (ledger.get(statusKey(p.getUniqueId(), milestoneId)) != null) return;
        if (!verifyPowerGrid(ws, snapshot.machineId(), machineLoc, p.getUniqueId())) return;
        String proof = "power:" + snapshot.machineId() + "@" + snapshot.x() + "," + snapshot.y() + "," + snapshot.z();
        grantReceipt(p, milestoneId, proof);
    }

    private boolean verifyPowerGrid(Workshop ws, String machineId, Location machineLoc, UUID player) {
        try {
            World world = machineLoc.getWorld();
            if (world == null || !isTrustedWorkshopLocation(machineLoc, player)) return false;
            EnergyNet net = EnergyNet.getNetworkFromLocation(machineLoc);
            if (net == null) return false;
            if (!containsBlock(net.getConsumers(), machineLoc)) return false;
            Location regulator = net.getRegulator();
            if (regulator == null) return false;
            Location regBlock = new Location(world, regulator.getBlockX(), regulator.getBlockY(), regulator.getBlockZ());
            if (!ws.has("ENERGY_REGULATOR", regBlock.getBlockX(), regBlock.getBlockY(), regBlock.getBlockZ())) return false;
            if (!liveBlock(regBlock, "ENERGY_REGULATOR") || !isTrustedWorkshopLocation(regBlock, player)) return false;
            var generators = net.getGenerators();
            if (generators == null || generators.isEmpty()) return false;
            for (Location g : generators.keySet()) {
                if (g == null) continue;
                Location genBlock = new Location(world, g.getBlockX(), g.getBlockY(), g.getBlockZ());
                if (!ws.has("COAL_GENERATOR", genBlock.getBlockX(), genBlock.getBlockY(), genBlock.getBlockZ())) continue;
                if (liveBlock(genBlock, "COAL_GENERATOR") && isTrustedWorkshopLocation(genBlock, player)) return true;
            }
            return false;
        } catch (RuntimeException | LinkageError ex) {
            return false;
        }
    }

    private boolean containsBlock(Map<Location, ?> map, Location target) {
        if (map == null || target == null) return false;
        for (Location loc : map.keySet()) {
            if (loc == null || loc.getWorld() == null || target.getWorld() == null) continue;
            if (loc.getWorld().equals(target.getWorld()) && loc.getBlockX() == target.getBlockX()
                    && loc.getBlockY() == target.getBlockY() && loc.getBlockZ() == target.getBlockZ()) return true;
        }
        return false;
    }

    private void grantBatchProgress(Player p, MachineSnapshot snapshot, String grid) {
        String milestoneId = "auto_processing_4";
        if (ledger.get(statusKey(p.getUniqueId(), milestoneId)) != null) return;
        UUID uuid = p.getUniqueId();
        String previousGrid = ledger.get("player." + uuid + ".batch.grid");
        int current = grid.equals(previousGrid) ? batches(uuid) : 0;
        if (current >= 4) return;
        String recentKey = "player." + uuid + ".batch.recent";
        String recentRaw = ledger.get(recentKey);
        List<String> recent = new ArrayList<>();
        if (recentRaw != null && !recentRaw.isBlank())
            for (String t : recentRaw.split(",")) if (!t.isBlank()) recent.add(t);
        if (recent.contains(snapshot.token())) return;
        recent.add(snapshot.token());
        while (recent.size() > RECENT_BATCH_TOKENS) recent.remove(0);
        int next = current + 1;
        Map<String, String> updates = new HashMap<>();
        updates.put("player." + uuid + ".batches", Integer.toString(next));
        updates.put("player." + uuid + ".batch.grid", grid);
        updates.put(recentKey, String.join(",", recent));
        if (next >= 4) {
            updates.put(statusKey(uuid, milestoneId), P4IndustryLedger.STATUS_AVAILABLE);
            updates.put("player." + uuid + "." + milestoneId + ".proof",
                    "batches:4@" + snapshot.world() + "," + snapshot.x() + "," + snapshot.y() + "," + snapshot.z());
        }
        try {
            ledger.putAll(updates);
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("[P4-Industry] batch persist failed closed for " + uuid);
            return;
        }
        if (next >= 4) {
            p.sendMessage("§a工业起步里程碑已达成：连续自动加工（4 批真实加工）。可在 /menu tech → 工业起步 或 /wq industry 领取。");
        }
    }

    private void grantReceipt(Player p, String milestoneId, String proof) {
        if (!eligibleClaimPlayer(p) || !missingPrerequisites(p, milestoneId).isEmpty()
                || ledger.get(statusKey(p.getUniqueId(), milestoneId)) != null) return;
        try {
            Map<String, String> updates = new HashMap<>();
            updates.put(statusKey(p.getUniqueId(), milestoneId), P4IndustryLedger.STATUS_AVAILABLE);
            updates.put("player." + p.getUniqueId() + "." + milestoneId + ".proof", proof);
            ledger.putAll(updates);
            P4SupplementData.Milestone m = data.milestone(milestoneId);
            p.sendMessage("§a工业起步里程碑已达成：" + (m == null ? milestoneId : m.title())
                    + "。可在 /menu tech → 工业起步 或 /wq industry 领取。");
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("[P4-Industry] receipt persist failed closed for " + milestoneId);
        }
    }

    // ------------------------------------------------------------------ first cargo transfer window

    String startCargoVerification(Player p) {
        if (closed) return "工业里程碑暂不可用。";
        if (!eligibleWorkshopPlayer(p)) return "仅限主世界生存模式非 OP 玩家核验。";
        if (!Bukkit.isPrimaryThread()) return "请在游戏内主线程核验。";
        if (cargoWindows.containsKey(p.getUniqueId())) return "已有一个自动取料核验进行中，请稍候。";
        String milestoneId = "first_cargo_transfer";
        if (ledger.get(statusKey(p.getUniqueId(), milestoneId)) != null)
            return "首次自动取料里程碑已达成或待核对，不再重复核验。";
        List<String> missing = missingPrerequisites(p, milestoneId);
        if (!missing.isEmpty()) return String.join("；", missing);
        Workshop ws = workshop(p.getUniqueId());
        if (ws == null) return "尚未登记工坊；请先靠近机器执行 /wq industry register。";
        World world = Bukkit.getWorld(worldName);
        if (world == null) return "主世界未加载。";
        try {
            Location managerLoc = null, inputLoc = null, outputLoc = null, machineLoc = null, chestLoc = null;
            CargoNet network = null;
            String frequency = null;
            for (BlockRef ref : ws.blocks()) {
                Location loc = blockLocation(world, ref);
                if (!isTrustedWorkshopLocation(loc, p.getUniqueId())) return "工坊登记中存在无权限位置，请重新登记。";
            }
            for (BlockRef ref : ws.blocks()) {
                if (!"CARGO_MANAGER".equals(ref.id())) continue;
                Location candidateManager = blockLocation(world, ref);
                if (!liveBlock(candidateManager, "CARGO_MANAGER")) continue;
                for (BlockRef outRef : ws.blocks()) {
                    if (!"CARGO_NODE_OUTPUT".equals(outRef.id())) continue;
                    Location candidateOutput = blockLocation(world, outRef);
                    if (!liveBlock(candidateOutput, "CARGO_NODE_OUTPUT")) continue;
                    Location candidateChest = findAdjacentContainer(candidateOutput, p.getUniqueId());
                    if (candidateChest == null) continue;
                    if (hasAdjacentHopper(candidateChest)) continue;
                    for (BlockRef inRef : ws.blocks()) {
                        if (!"CARGO_NODE_INPUT".equals(inRef.id())) continue;
                        Location candidateInput = blockLocation(world, inRef);
                        if (!liveBlock(candidateInput, "CARGO_NODE_INPUT")) continue;
                        BlockRef sourceRef = findAdjacentSourceMachine(world, candidateInput, ws);
                        if (sourceRef == null) continue;
                        Location candidateMachine = blockLocation(world, sourceRef);
                        if (!liveBlock(candidateMachine, sourceRef.id())) continue;
                        if (hasAdjacentHopper(candidateMachine)) continue;
                        String freq = cargoLineFrequency(candidateManager, candidateInput, candidateOutput);
                        if (freq == null) continue;
                        CargoNet net = cargoNetAt(candidateManager);
                        if (net == null) continue;
                        managerLoc = candidateManager;
                        inputLoc = candidateInput;
                        outputLoc = candidateOutput;
                        machineLoc = candidateMachine;
                        chestLoc = candidateChest;
                        network = net;
                        frequency = freq;
                        break;
                    }
                    if (managerLoc != null) break;
                }
                if (managerLoc != null) break;
            }
            if (managerLoc == null || inputLoc == null || outputLoc == null || machineLoc == null || chestLoc == null)
                return "未找到可核验的同频道货运线：需已登记工坊内真实货运管理器、输入节点（贴机器）、输出节点（贴箱子），无相邻漏斗。";
            Map<String, Integer> machineBefore = machineCounts(machineLoc);
            Map<String, Integer> chestBefore = containerCounts(chestLoc);
            if (machineBefore == null || chestBefore == null) return "无法读取机器或箱子库存，核验未开始。";
            // An empty output is normal while a machine is processing; the native paired events and exact post-transfer delta remain mandatory.
            if (hasViewers(machineLoc) || hasViewers(chestLoc)) return "请先关闭机器和目标箱界面再核验。";
            for (CargoWindow prior : cargoWindows.values()) {
                if (sameBlock(machineLoc,prior.machine) || sameBlock(chestLoc,prior.chest))
                    return "该机器或目标箱正在由其他玩家验证；请轮流完成真实转运。";
            }
            CargoWindow window = new CargoWindow(p.getUniqueId(), machineLoc, inputLoc, outputLoc, managerLoc,
                    chestLoc, frequency, network, machineBefore, chestBefore, System.currentTimeMillis() + CARGO_WINDOW_MS);
            cargoWindows.put(p.getUniqueId(), window);
            return "已开始首次自动取料核验（60 秒）：请保持在线且不要手动打开/取放机器与目标箱，等待原生货运完成一次真实转运。";
        } catch (RuntimeException | LinkageError ex) {
            return "自动取料核验初始化失败，已放弃（未发放）。";
        }
    }

    private CargoNet cargoNetAt(Location loc) {
        try {
            var opt = Slimefun.getNetworkManager().getNetworkFromLocation(loc, CargoNet.class);
            return opt == null ? null : opt.orElse(null);
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private String cargoLineFrequency(Location manager, Location input, Location output) {
        try {
            CargoNet net = cargoNetAt(manager);
            if (net == null) return null;
            CargoNet inNet = cargoNetAt(input);
            CargoNet outNet = cargoNetAt(output);
            if (inNet != net || outNet != net) return null;
            if (!net.connectsTo(input) || !net.connectsTo(output)) return null;
            String fi = StorageCacheUtils.getData(input, "frequency");
            String fo = StorageCacheUtils.getData(output, "frequency");
            if (fi == null || fo == null || !fi.equals(fo) || !fi.matches("[0-9]{1,9}")) return null;
            return fi;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private Location findAdjacentContainer(Location node, UUID player) {
        try {
            World world = node.getWorld();
            if (world == null) return null;
            for (int i = 0; i < 6; i++) {
                int x = node.getBlockX() + DX[i], y = node.getBlockY() + DY[i], z = node.getBlockZ() + DZ[i];
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                Block block = world.getBlockAt(x, y, z);
                Material type = block.getType();
                if (type != Material.CHEST && type != Material.TRAPPED_CHEST && type != Material.BARREL) continue;
                Location loc = block.getLocation();
                if (StorageCacheUtils.getBlock(loc) != null) continue;
                if (!isTrustedWorkshopLocation(loc, player)) continue;
                if (!(block.getState() instanceof Container) || (block.getBlockData() instanceof Chest chest && chest.getType() != Chest.Type.SINGLE)) continue;
                return loc;
            }
            return null;
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private BlockRef findAdjacentSourceMachine(World world, Location inputNode, Workshop ws) {
        for (int i = 0; i < 6; i++) {
            int x = inputNode.getBlockX() + DX[i], y = inputNode.getBlockY() + DY[i], z = inputNode.getBlockZ() + DZ[i];
            for (BlockRef ref : ws.blocks()) {
                if (!SOURCE_MACHINES.contains(ref.id())) continue;
                if (ref.x() == x && ref.y() == y && ref.z() == z) return ref;
            }
        }
        return null;
    }

    private boolean hasAdjacentHopper(Location loc) {
        try {
            World world = loc.getWorld();
            if (world == null) return true;
            for (int i = 0; i < 6; i++) {
                int x = loc.getBlockX() + DX[i], y = loc.getBlockY() + DY[i], z = loc.getBlockZ() + DZ[i];
                if (!world.isChunkLoaded(x >> 4, z >> 4)) return true; // cannot rule out interference: fail closed
                if (world.getBlockAt(x, y, z).getType() == Material.HOPPER) return true;
            }
            return false;
        } catch (RuntimeException | LinkageError ex) {
            return true;
        }
    }

    private Map<String, Integer> machineCounts(Location machine) {
        try {
            if (!machine.getWorld().isChunkLoaded(machine.getBlockX() >> 4, machine.getBlockZ() >> 4)) return null;
            BlockMenu menu = StorageCacheUtils.getMenu(machine);
            if (menu == null) return null;
            var data = StorageCacheUtils.getBlock(machine);
            if (data == null || !(SlimefunItem.getById(data.getSfId()) instanceof AContainer source)) return null;
            return slotCounts(menu, source.getOutputSlots());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private Map<String, Integer> containerCounts(Location chest) {
        try {
            if (!chest.getWorld().isChunkLoaded(chest.getBlockX() >> 4, chest.getBlockZ() >> 4)) return null;
            if (!(chest.getBlock().getState() instanceof Container container)
                    || (chest.getBlock().getBlockData() instanceof Chest blockChest && blockChest.getType() != Chest.Type.SINGLE)
                    || container.getInventory() instanceof DoubleChestInventory) return null;
            return itemCounts(container.getInventory().getContents());
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private static Map<String, Integer> itemCounts(ItemStack[] contents) {
        Map<String, Integer> counts = new TreeMap<>();
        if (contents == null) return counts;
        for (ItemStack stack : contents) {
            String key = itemKey(stack);
            if (key == null) {
                if (!isEmpty(stack)) return null;
                continue;
            }
            counts.merge(key, stack.getAmount(), Integer::sum);
        }
        return counts;
    }

    private static String itemKey(ItemStack stack) {
        if (stack == null || stack.getType() == null || stack.getType().isAir()) return null;
        try {
            SlimefunItem sf = SlimefunItem.getByItem(stack);
            if (sf != null) {
                ItemStack canonical = sf.getItem().clone();
                canonical.setAmount(stack.getAmount());
                if (!SlimefunNativePackageGateway.strictStackEquals(stack, canonical)) return null;
                return "SF:" + sf.getId();
            }
            if (stack.hasItemMeta()) return null; // never guess metadata-bearing vanilla stacks
            return stack.getType().name();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private void tickCargoWindows(long now) {
        List<UUID> finished = new ArrayList<>();
        for (Map.Entry<UUID, CargoWindow> entry : cargoWindows.entrySet()) {
            UUID uuid = entry.getKey();
            CargoWindow w = entry.getValue();
            String abort = validateCargoWindow(w, uuid, now);
            if (abort != null) {
                finished.add(uuid);
                Player p = Bukkit.getPlayer(uuid);
                if (p != null && p.isOnline()) p.sendMessage("§e首次自动取料核验作废：" + abort + "（未发放奖励）。");
                continue;
            }
            Map<String, Integer> machineNow = machineCounts(w.machine);
            Map<String, Integer> chestNow = containerCounts(w.chest);
            if (machineNow == null || chestNow == null) {
                finished.add(uuid);
                Player p = Bukkit.getPlayer(uuid);
                if (p != null && p.isOnline()) p.sendMessage("§e首次自动取料核验作废：库存不可读取（未发放奖励）。");
                continue;
            }
            if (!w.withdrew || !w.inserted) continue;
            String match = w.pairedLoss!=null && w.pairedLoss.equals(difference(w.transferSourceBefore,machineNow))
                    ? matchTransfer(w.transferSourceBefore, machineNow, w.transferChestBefore, chestNow) : null;
            if (match == null) {
                finished.add(uuid);
                Player p = Bukkit.getPlayer(uuid);
                if (p != null) p.sendMessage("§e货运操作后库存未形成严格等量转移，本次未达成。");
            }
            if (match != null) {
                finished.add(uuid);
                Player p = Bukkit.getPlayer(uuid);
                if (p != null && p.isOnline()) {
                    grantReceipt(p, "first_cargo_transfer",
                            "cargo:" + sanitizeProofToken(match) + "@" + w.chest.getBlockX() + "," + w.chest.getBlockY() + "," + w.chest.getBlockZ());
                }
            }
        }
        for (UUID uuid : finished) cargoWindows.remove(uuid);
    }

    private String validateCargoWindow(CargoWindow w, UUID uuid, long now) {
        if (now > w.deadlineMs) return "核验超时，未观察到原生货运实际转运";
        if (w.withdrew && now - w.withdrawalAt > 1500L) return "货运操作未形成完整证据";
        if (hasViewers(w.machine) || hasViewers(w.chest)) return "机器或箱子已被打开";
        Player p = Bukkit.getPlayer(uuid);
        if (p == null || !p.isOnline()) return "玩家不在线";
        if (!eligibleClaimPlayer(p) || !missingPrerequisites(p,"first_cargo_transfer").isEmpty()) return "个人任务或研究前置已失效";
        if (p.isDead() || p.getGameMode() != GameMode.SURVIVAL || p.isOp()) return "玩家状态已变化";
        World world = Bukkit.getWorld(worldName);
        if (world == null || p.getWorld() != world) return "世界已变化";
        if (p.getLocation().distanceSquared(w.machine.clone().add(0.5, 0.5, 0.5)) > CARGO_NEAR_DISTANCE_SQ)
            return "离开已登记工坊范围";
        for (Location loc : List.of(w.machine, w.input, w.output, w.manager, w.chest)) {
            if (loc.getWorld() != world || !world.isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4))
                return "区块未加载";
            if (!isTrustedWorkshopLocation(loc, uuid)) return "领地权限已失效";
        }
        if (!liveBlock(w.machine, "ELECTRIC_FURNACE") && !liveBlock(w.machine, "ELECTRIC_ORE_GRINDER")
                && !liveBlock(w.machine, "ELECTRIC_DUST_WASHER")) return "源机器已变化";
        if (!liveBlock(w.input, "CARGO_NODE_INPUT") || !liveBlock(w.output, "CARGO_NODE_OUTPUT")
                || !liveBlock(w.manager, "CARGO_MANAGER")) return "货运节点已变化";
        Material chestType = w.chest.getBlock().getType();
        if (chestType != Material.CHEST && chestType != Material.TRAPPED_CHEST && chestType != Material.BARREL)
            return "目标箱已变化";
        if (StorageCacheUtils.getBlock(w.chest) != null
                || (w.chest.getBlock().getBlockData() instanceof Chest chest && chest.getType() != Chest.Type.SINGLE)) return "目标箱已变化";
        String freq = cargoLineFrequency(w.manager, w.input, w.output);
        if (freq == null || !freq.equals(w.frequency)) return "货运线路或频道已变化";
        CargoNet net = cargoNetAt(w.manager);
        if (net == null || net != w.network) return "货运网络已变化";
        if (hasAdjacentHopper(w.machine) || hasAdjacentHopper(w.chest)) return "检测到相邻漏斗";
        return null;
    }

    static String matchTransfer(Map<String, Integer> machineBefore, Map<String, Integer> machineNow,
                                Map<String, Integer> chestBefore, Map<String, Integer> chestNow) {
        if (machineBefore == null || machineNow == null || chestBefore == null || chestNow == null) return null;
        Map<String,Integer> loss = difference(machineBefore, machineNow);
        Map<String,Integer> gain = difference(chestNow, chestBefore);
        if (loss.size()!=1 || !loss.equals(gain) || loss.values().iterator().next() <= 0) return null;
        var e=loss.entrySet().iterator().next();
        return e.getKey()+"x"+e.getValue();
    }

    private static Map<String,Integer> difference(Map<String,Integer> a, Map<String,Integer> b) {
        Map<String,Integer> result=new TreeMap<>(a);
        b.forEach((k,v)->result.merge(k,-v,Integer::sum));
        result.values().removeIf(v->v==0);
        return result;
    }

    private static Map<String,Integer> slotCounts(BlockMenu menu, int[] slots) {
        ItemStack[] stacks = new ItemStack[slots.length];
        for (int i=0;i<slots.length;i++) stacks[i]=menu.getItemInSlot(slots[i]);
        return itemCounts(stacks);
    }

    private boolean hasViewers(Location loc) {
        try {
            BlockMenu menu = StorageCacheUtils.getMenu(loc);
            if (menu != null) return !menu.toInventory().getViewers().isEmpty();
            return !(loc.getBlock().getState() instanceof Container c) || !c.getInventory().getViewers().isEmpty();
        } catch (RuntimeException | LinkageError ex) { return true; }
    }

    // Native synchronous PRE-operation events in this exact Slimefun build. Never infer success
    // until matching withdrawal/insert callbacks and exact post-operation inventory changes agree.
    @EventHandler(priority=EventPriority.MONITOR, ignoreCancelled=true)
    public void cargoOperation(CargoOperationEvent e) {
        if (!Bukkit.isPrimaryThread() || !runtimeActive() || e.getTarget()==null || e.getNode()==null) return;
        Location target=e.getTarget().getLocation(), node=e.getNode().getLocation();
        deposits.remove(target); pendingDeposits.remove(target);
        for (var entry : new ArrayList<>(cargoWindows.entrySet())) {
            CargoWindow w=entry.getValue();
            if (!sameBlock(target,w.machine) && !sameBlock(target,w.chest)) {
                // A different native withdrawal/route between the observed pair destroys provenance.
                if (w.withdrew && !w.inserted) cargoWindows.remove(entry.getKey());
                continue;
            }
            boolean withdraw=e instanceof CargoWithdrawEvent && sameBlock(target,w.machine) && sameBlock(node,w.input);
            boolean insert=e instanceof CargoInsertEvent && sameBlock(target,w.chest) && sameBlock(node,w.output);
            if (withdraw && !w.inserted) {
                // Native cargo emits PRE-withdraw events even for empty or filtered output.
                // Such a poll is not evidence of a movement. A repeated poll can supersede
                // a previous no-op only if both inventories are exactly unchanged.
                var sourceBefore=machineCounts(w.machine); var chestBefore=containerCounts(w.chest);
                if (sourceBefore==null || chestBefore==null) { cargoWindows.remove(entry.getKey()); continue; }
                if (w.withdrew && (!sourceBefore.equals(w.transferSourceBefore) || !chestBefore.equals(w.transferChestBefore))) {
                    cargoWindows.remove(entry.getKey()); continue;
                }
                if (sourceBefore.isEmpty()) {
                    w.withdrew=false; w.transferSourceBefore=null; w.transferChestBefore=null; continue;
                }
                w.transferSourceBefore=sourceBefore; w.transferChestBefore=chestBefore;
                w.withdrew=true; w.withdrawalAt=System.currentTimeMillis();
            } else if (insert && w.withdrew && !w.inserted && System.currentTimeMillis()-w.withdrawalAt<=1500L) {
                var sourceNow=machineCounts(w.machine); var chestNow=containerCounts(w.chest);
                if (sourceNow==null || chestNow==null || !chestNow.equals(w.transferChestBefore)) {
                    cargoWindows.remove(entry.getKey()); continue;
                }
                var loss=difference(w.transferSourceBefore,sourceNow);
                if (loss.size()!=1 || loss.values().iterator().next()<=0) {
                    cargoWindows.remove(entry.getKey()); continue;
                }
                w.pairedLoss=Map.copyOf(loss);
                w.inserted=true;
                Bukkit.getScheduler().runTask(plugin,()->{if (runtimeActive()) tickCargoWindows(System.currentTimeMillis());});
            } else {
                cargoWindows.remove(entry.getKey());
            }
        }
    }

    private static String sanitizeProofToken(String raw) {
        String cleaned = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9_:.-]", "_");
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }

    // ------------------------------------------------------------------ interference listeners

    private static Location inventoryLocation(Inventory inv) {
        if (inv == null) return null;
        try {
            InventoryHolder holder = inv.getHolder();
            if (holder instanceof BlockMenu bm) return bm.getLocation();
            if (holder instanceof org.bukkit.inventory.BlockInventoryHolder bib) return bib.getBlock().getLocation();
            if (inv instanceof DoubleChestInventory dc && dc.getHolder() instanceof org.bukkit.block.DoubleChest d
                    && d.getLocation() instanceof Location loc) return loc;
            return inv.getLocation();
        } catch (RuntimeException | LinkageError ex) {
            return null;
        }
    }

    private void abortIfTouching(Location loc, String reason) {
        if (cargoWindows.isEmpty() || loc == null || loc.getWorld() == null) return;
        List<UUID> toAbort = new ArrayList<>();
        for (Map.Entry<UUID, CargoWindow> entry : cargoWindows.entrySet()) {
            CargoWindow w = entry.getValue();
            if (sameBlock(loc, w.machine) || sameBlock(loc, w.chest) || sameBlock(loc,w.input)
                    || sameBlock(loc,w.output) || sameBlock(loc,w.manager)) toAbort.add(entry.getKey());
        }
        for (UUID uuid : toAbort) {
            cargoWindows.remove(uuid);
            Player p = Bukkit.getPlayer(uuid);
            if (p != null && p.isOnline()) p.sendMessage("§e首次自动取料核验作废：" + reason + "（未发放奖励）。");
        }
    }

    private static boolean sameBlock(Location a, Location b) {
        return a != null && b != null && a.getWorld() != null && b.getWorld() != null
                && a.getWorld().equals(b.getWorld())
                && a.getBlockX() == b.getBlockX() && a.getBlockY() == b.getBlockY() && a.getBlockZ() == b.getBlockZ();
    }

    private Map<String,Integer> playerCounts(Player p) {
        ItemStack[] source=p.getInventory().getStorageContents();
        ItemStack[] items=java.util.Arrays.copyOf(source, source.length+1);
        items[source.length]=p.getItemOnCursor();
        // Unrelated custom/enchanted player possessions (e.g. guide book) are allowed. Unknown items
        // cannot count toward the proof; input slots themselves must remain completely identifiable.
        Map<String,Integer> counts=new TreeMap<>();
        for (ItemStack item : items) {
            String key=itemKey(item);
            if (key!=null) counts.merge(key,item.getAmount(),Integer::sum);
        }
        return counts;
    }

    // Personal participation requires a real transfer from player inventory into an empty,
    // idle, explicitly registered and authorized machine. Consume the proof recipe by recipe.
    private void captureDeposit(InventoryClickEvent event, Location machineLoc) {
        if (!runtimeActive() || machineLoc==null || event.isCancelled()) return;
        if (!(event.getWhoClicked() instanceof Player p)) return;
        if (pendingDeposits.containsKey(machineLoc)) { pendingDeposits.remove(machineLoc); return; }
        deposits.remove(machineLoc);
        if (!eligibleWorkshopPlayer(p) || !missingPrerequisites(p,"first_power").isEmpty()
                || !isTrustedWorkshopLocation(machineLoc,p.getUniqueId())) return;
        var data=StorageCacheUtils.getBlock(machineLoc);
        if (data==null || !MILESTONE_MACHINES.contains(data.getSfId())
                || !(SlimefunItem.getById(data.getSfId()) instanceof AContainer machine)) return;
        Workshop ws=workshop(p.getUniqueId());
        if (ws==null || !ws.has(data.getSfId(),machineLoc.getBlockX(),machineLoc.getBlockY(),machineLoc.getBlockZ())) return;
        if (!researchUnlocked(p,data.getSfId().equals("ELECTRIC_FURNACE")?"electric_furnaces":"electric_ore_grinding")) return;
        if (machine.getMachineProcessor().getOperation(machineLoc)!=null) return;
        BlockMenu menu=StorageCacheUtils.getMenu(machineLoc);
        if (menu==null || event.getView().getTopInventory().getViewers().size()!=1) return;
        int[] slots=machine.getInputSlots();
        int raw=event.getRawSlot();
        if (!java.util.Arrays.stream(slots).anyMatch(i->i==raw)
                && !(event.isShiftClick() && raw>=event.getView().getTopInventory().getSize())) return;
        Map<String,Integer> before=slotCounts(menu,slots);
        Map<String,Integer> playerBefore=playerCounts(p);
        if (before==null || !before.isEmpty() || playerBefore==null) return;
        UUID proof=UUID.randomUUID(); pendingDeposits.put(machineLoc,proof);
        Bukkit.getScheduler().runTask(plugin,()->{
            if (!proof.equals(pendingDeposits.remove(machineLoc)) || !eligibleWorkshopPlayer(p)
                    || !isTrustedWorkshopLocation(machineLoc,p.getUniqueId()) || !liveBlock(machineLoc,data.getSfId())) return;
            BlockMenu current=StorageCacheUtils.getMenu(machineLoc);
            if (current!=menu || machine.getMachineProcessor().getOperation(machineLoc)!=null) return;
            Map<String,Integer> after=slotCounts(current,slots), playerAfter=playerCounts(p);
            if (after==null || playerAfter==null || after.isEmpty() || !after.equals(difference(playerBefore,playerAfter))) return;
            long now=System.currentTimeMillis();
            deposits.put(machineLoc,new Deposit(p.getUniqueId(),now,now+300_000L,Map.copyOf(after)));
            p.sendMessage("§a已验证本人投入材料，等待真实工业加工。");
        });
    }

    @EventHandler(priority=EventPriority.MONITOR, ignoreCancelled=true)
    public void inventoryMove(InventoryMoveItemEvent e) {
        for (Location loc : new Location[]{inventoryLocation(e.getSource()),inventoryLocation(e.getDestination())}) {
            if (loc!=null) { deposits.remove(loc); pendingDeposits.remove(loc); abortIfTouching(loc,"检测到其他自动搬运"); }
        }
    }

    @EventHandler(priority=EventPriority.MONITOR, ignoreCancelled=true)
    public void inventoryPickup(InventoryPickupItemEvent e) {
        Location loc=inventoryLocation(e.getInventory());
        if (loc!=null) { deposits.remove(loc); pendingDeposits.remove(loc); abortIfTouching(loc,"检测到漏斗拾取"); }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryOpen(InventoryOpenEvent event) {
        Location loc=inventoryLocation(event.getInventory());
        if (loc!=null) {
            Deposit active=deposits.get(loc);
            if (active!=null && !active.player().equals(event.getPlayer().getUniqueId())) deposits.remove(loc);
            if (active==null || !active.player().equals(event.getPlayer().getUniqueId())) pendingDeposits.remove(loc);
        }
        abortIfTouching(loc, "检测到手动打开机器或目标箱");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClick(InventoryClickEvent event) {
        Location top = event.getView() == null ? null : inventoryLocation(event.getView().getTopInventory());
        abortIfTouching(top, "检测到手动点击机器或目标箱");
        captureDeposit(event,top);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryDrag(InventoryDragEvent event) {
        Location top = event.getView() == null ? null : inventoryLocation(event.getView().getTopInventory());
        if (top != null) { deposits.remove(top); pendingDeposits.remove(top); }
        abortIfTouching(top, "检测到手动拖拽机器或目标箱");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockBreak(BlockBreakEvent event) {
        if (event.getBlock() == null) return;
        Location loc=event.getBlock().getLocation(); deposits.remove(loc); pendingDeposits.remove(loc);
        abortIfTouching(loc, "工坊方块被破坏");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (event.getBlock() == null) return;
        Location loc=event.getBlock().getLocation(); deposits.remove(loc); pendingDeposits.remove(loc);
        abortIfTouching(loc, "工坊方块被放置");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (event.getPlayer() == null) return;
        deposits.entrySet().removeIf(e -> e.getValue().player().equals(event.getPlayer().getUniqueId()));
        pendingDeposits.clear();
        if (cargoWindows.remove(event.getPlayer().getUniqueId()) != null) {
            // quit voids the short active window; no reward is recorded
        }
    }

    // ------------------------------------------------------------------ commands

    void handleCommand(CommandSender sender, String[] args) {
        String sub = (args == null || args.length < 2) ? "status" : args[1].toLowerCase(Locale.ROOT);
        if (!(sender instanceof Player p)) {
            if (!(sender instanceof ConsoleCommandSender) || !runtimeActive()) return;
            if ("pending".equals(sub)) {
                for (String line : pendingLines()) sender.sendMessage(line);
                return;
            }
            if ("reconcile".equals(sub) && args.length == 5) {
                String result = reconcile(args[2], args[3], args[4]);
                sender.sendMessage(result);
                return;
            }
            sender.sendMessage("控制台用法：wq industry pending | wq industry reconcile <uuid> <milestone> delivered|retry");
            return;
        }
        if (!eligibleClaimPlayer(p)) {
            sender.sendMessage("§c仅限在线生存模式非 OP 玩家使用工业里程碑。");
            return;
        }
        switch (sub) {
            case "status", "list", "help" -> {
                p.sendMessage("§6【" + data.title() + "】§7" + data.intro());
                for (MilestoneView v : views(p)) {
                    p.sendMessage(ComponentLine.title(v));
                    for (String line : v.lines()) p.sendMessage("§7 - " + line);
                }
                p.sendMessage("§7指令：/wq industry register 登记当前工坊 · /wq industry cargo 核验首次自动取料 · /wq industry claim <id> 领取；也可用 /menu tech 点击操作。");
            }
            case "claim" -> {
                if (args.length < 3) { p.sendMessage("§e用法：/wq industry claim <里程碑ID>（/wq industry 查看ID）"); return; }
                claim(p, args[2].toLowerCase(Locale.ROOT));
            }
            case "register", "workshop" -> p.sendMessage("§6" + registerWorkshop(p));
            case "cargo", "verify", "transfer" -> p.sendMessage("§6" + startCargoVerification(p));
            default -> p.sendMessage("§e可用：/wq industry status|register|cargo|claim <id>");
        }
    }

    private static final class ComponentLine {
        static String title(MilestoneView v) {
            return ChatColor.GOLD + "【" + v.milestone().title() + "】 " + ChatColor.GRAY + "[" + v.milestone().id() + "] " + v.statusText();
        }
    }

    List<String> tabComplete(CommandSender sender, String[] args) {
        if (args == null || args.length == 0) return List.of();
        String last = args[args.length - 1] == null ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 2) {
            if (!(sender instanceof Player)) return List.of("pending", "reconcile").stream().filter(x -> x.startsWith(last)).toList();
            return List.of("status", "register", "cargo", "claim").stream().filter(x -> x.startsWith(last)).toList();
        }
        if (args.length == 3 && "claim".equalsIgnoreCase(args[1]) && sender instanceof Player)
            return P4SupplementData.EXPECTED_MILESTONES.stream().filter(x -> x.startsWith(last)).toList();
        return List.of();
    }

    List<String> pendingLines() {
        List<String> out = new ArrayList<>();
        for (String key : ledger.keysWithPrefix("player.")) {
            if (!key.endsWith(".status")) continue;
            if (!P4IndustryLedger.STATUS_IN_FLIGHT.equals(ledger.get(key))) continue;
            String middle = key.substring("player.".length(), key.length() - ".status".length());
            int dot = middle.lastIndexOf('.');
            if (dot <= 0) continue;
            out.add("IN_FLIGHT " + middle.substring(0, dot) + " " + middle.substring(dot + 1));
        }
        return out;
    }

    private String reconcile(String uuidRaw, String milestoneId, String action) {
        if (!runtimeActive()) return "工业运行状态不可用。";
        if (milestoneId == null || data.milestone(milestoneId) == null) return "未知里程碑。";
        UUID uuid;
        try { uuid = UUID.fromString(uuidRaw); } catch (RuntimeException ex) { return "无效 UUID。"; }
        String key = statusKey(uuid, milestoneId);
        if (!P4IndustryLedger.STATUS_IN_FLIGHT.equals(ledger.get(key))) return "该回执不在待核对状态。";
        try {
            if ("delivered".equalsIgnoreCase(action)) {
                ledger.put(key, P4IndustryLedger.STATUS_DONE);
                return "已标记为已发放（DONE）。";
            }
            if ("retry".equalsIgnoreCase(action)) {
                P4SupplementData.Milestone m = data.milestone(milestoneId);
                if (m != null && m.requirementType().startsWith("proof_")) ledger.put(key, P4IndustryLedger.STATUS_AVAILABLE);
                else ledger.remove(key);
                return "已恢复为可重新领取（未发现实际发放时使用）。";
            }
            return "动作仅支持 delivered|retry。";
        } catch (RuntimeException ex) {
            return "账本写入失败，状态未改变。";
        }
    }

    // ------------------------------------------------------------------ helpers

    private static boolean isEmpty(ItemStack stack) {
        return stack == null || stack.getType() == null || stack.getType().isAir();
    }

    private static ItemStack[] deepClone(ItemStack[] source) {
        ItemStack[] out = new ItemStack[source.length];
        for (int i = 0; i < source.length; i++) out[i] = source[i] == null ? null : source[i].clone();
        return out;
    }

    private static boolean sameStorage(ItemStack[] a, ItemStack[] b) {
        if (a == b) return true;
        if (a == null || b == null || a.length != b.length) return false;
        for (int i = 0; i < a.length; i++)
            if (!SlimefunNativePackageGateway.strictStackEquals(a[i], b[i])) return false;
        return true;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (ticker != null) { try { ticker.cancel(); } catch (RuntimeException ignored) {} ticker = null; }
        finishQueue.clear();
        cargoWindows.clear();
        deposits.clear();
        pendingDeposits.clear();
        operationTokens.clear();
        try { HandlerList.unregisterAll(this); } catch (RuntimeException ignored) {}
        try { ledger.close(); } catch (RuntimeException ignored) {}
    }
}
