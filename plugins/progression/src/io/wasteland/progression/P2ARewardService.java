package io.wasteland.progression;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.regex.Pattern;

/**
 * P2-A3 reward service. All methods must be called from the server main thread.
 * The main plugin calls start() once, tick() at low frequency (about every 20 seconds),
 * and close() on disable. This class never schedules tasks by itself.
 */
public final class P2ARewardService {

    private static final String ENABLED_KEY = "p2a-rewards-enabled";
    private static final String INIT_KEY = "p2a-rewards-initialized";
    private static final String MARKER_NAME = "p2a-rewards.initialized";
    private static final String LEDGER_NAME = "p2a-rewards.ledger";
    private static final byte[] MARKER_BYTES =
            "WASTELAND-P2A-REWARDS-INITIALIZED v1\n".getBytes(StandardCharsets.UTF_8);
    private static final int MAX_CHAPTER = 16;
    private static final int MAX_ITEM_QUANTITY = 100_000;
    private static final List<String> CHOICE_IDS = List.of("engineering", "equipment", "memorial");
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern CHAPTER_PATTERN = Pattern.compile("[1-9][0-9]?");

    private enum State { DISABLED, AWAITING_INIT, READY, FAULT }

    private record ReceiptView(int chapter, UUID player, String status, String tier, String locked,
                               Map<String, Integer> base, List<P2APlan.ChoiceOption> options,
                               Map<String, Integer> delivery) {
    }

    private record Staged(ItemStack[] snapshot, ItemStack[] slots, Map<String, Integer> delivery, String error) {
    }

    private final JavaPlugin plugin;
    private final CampaignLedger campaign;
    private final String worldName;
    private final BooleanSupplier campaignAvailable;

    private State state = State.DISABLED;
    private boolean started;
    private boolean closed;
    private boolean enabled;
    private boolean claiming;
    private String fault;
    private Path markerPath;
    private Path ledgerPath;
    private P2APlan plan;
    private P2AReceiptLedger ledger;

    public P2ARewardService(JavaPlugin plugin, CampaignLedger campaign, String worldName,
                            BooleanSupplier campaignAvailable) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.campaign = Objects.requireNonNull(campaign, "campaign");
        this.worldName = Objects.requireNonNull(worldName, "worldName");
        this.campaignAvailable = Objects.requireNonNull(campaignAvailable, "campaignAvailable");
    }

    // ------------------------------------------------------------------ lifecycle

    boolean isReady() { return state == State.READY && ledger != null && !closed; }

    public void start() {
        if (started || closed) {
            return;
        }
        started = true;
        try {
            FileConfiguration cfg = plugin.getConfig();
            enabled = cfg.getBoolean(ENABLED_KEY, false);
            if (!enabled) {
                state = State.DISABLED;
                return;
            }
            if (cfg.isSet(INIT_KEY) && !cfg.isBoolean(INIT_KEY)) {
                fail("配置项 " + INIT_KEY + " 不是布尔值，奖励模块已封闭（不会自动重置）。", null);
                return;
            }
            boolean flag = cfg.getBoolean(INIT_KEY, false);
            Path dir = plugin.getDataFolder().toPath();
            markerPath = dir.resolve(MARKER_NAME);
            ledgerPath = dir.resolve(LEDGER_NAME);
            boolean markerPresent = Files.exists(markerPath, LinkOption.NOFOLLOW_LINKS);
            boolean ledgerPresent = Files.exists(ledgerPath, LinkOption.NOFOLLOW_LINKS);

            if (!markerPresent && !ledgerPresent && !flag) {
                loadPlan(dir);
                state = State.AWAITING_INIT;
                plugin.getLogger().info("[P2A奖励] 尚未初始化；战役可用后请在控制台执行 /wq rewards init。");
                return;
            }
            if (!(markerPresent && ledgerPresent && flag)) {
                fail("奖励初始化状态不一致（标记文件=" + markerPresent + "，账本=" + ledgerPresent
                        + "，配置标志=" + flag + "），已封闭，不会自动修复。", null);
                return;
            }
            if (!Files.isRegularFile(markerPath, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(markerPath) != MARKER_BYTES.length
                    || !Arrays.equals(Files.readAllBytes(markerPath), MARKER_BYTES)) {
                fail("初始化标记文件内容无效，已封闭，不会自动修复。", null);
                return;
            }
            if (!Files.isRegularFile(ledgerPath, LinkOption.NOFOLLOW_LINKS)) {
                fail("奖励账本不是普通文件，已封闭，不会自动修复。", null);
                return;
            }
            loadPlan(dir);
            ledger = P2AReceiptLedger.openExisting(ledgerPath);
            Optional<String> lf = ledger.fault();
            if (lf.isPresent()) {
                fail("奖励账本报告故障：" + lf.get(), null);
                return;
            }
            state = State.READY;
            int pending = ledger.inFlight().size();
            if (pending > 0) {
                plugin.getLogger().warning("[P2A奖励] 存在 " + pending
                        + " 条待确认(IN_FLIGHT)发放，请控制台执行 /wq rewards pending 处理。");
            }
        } catch (Exception e) {
            fail("奖励模块启动失败", e);
        }
    }

    public void tick() {
        if (state != State.READY || ledger == null || closed) {
            return;
        }
        try {
            if (!campaignAvailable.getAsBoolean()) {
                return;
            }
            Optional<String> lf = ledger.fault();
            if (lf.isPresent()) {
                fail("奖励账本报告故障：" + lf.get(), null);
                return;
            }
            for (int ch = 1; ch <= MAX_CHAPTER; ch++) {
                if (!campaign.done(ch)) {
                    continue;
                }
                if (ledger.hasChapter(ch)) {
                    continue;
                }
                settleChapter(ch);
            }
        } catch (Exception e) {
            fail("章节奖励结算失败", e);
        }
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        P2AReceiptLedger l = ledger;
        ledger = null;
        state = State.DISABLED;
        if (l != null) {
            try {
                l.close();
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "[P2A奖励] 关闭账本失败", e);
            }
        }
    }

    private void loadPlan(Path dir) throws Exception {
        Predicate<String> validator = id -> {
            if (id == null) {
                return false;
            }
            try {
                Material m = Material.valueOf(id);
                return m.isItem() && !m.isLegacy() && !m.isAir();
            } catch (IllegalArgumentException e) {
                return false;
            }
        };
        Path campaignFile = dir.resolve("campaign.tsv");
        if (!Files.isRegularFile(campaignFile)) {
            throw new IOException("缺少 campaign.tsv");
        }
        try (InputStream c = Files.newInputStream(campaignFile);
             InputStream w = resource("p2a-weights.tsv");
             InputStream p = resource("p2a-pools.tsv");
             InputStream h = resource("p2a-choices.tsv")) {
            plan = P2APlan.read(c, w, p, h, validator);
        }
    }

    private InputStream resource(String name) throws IOException {
        InputStream in = plugin.getResource(name);
        if (in == null) {
            throw new IOException("缺少内置资源 " + name);
        }
        return in;
    }

    private void settleChapter(int ch) throws Exception {
        Map<String, Map<UUID, Integer>> contributions = campaign.chapterContributions(ch);
        var settlement = P2AAllocation.settle(plan, ch, contributions);
        boolean committed = ledger.commitSettlement(settlement);
        if (!committed && !ledger.hasChapter(ch)) {
            throw new IllegalStateException("第" + ch + "章结算快照提交失败");
        }
        if (committed) {
            plugin.getLogger().info("[P2A奖励] 已生成第" + ch + "章奖励快照。");
        }
    }

    private void fail(String reason, Throwable t) {
        state = State.FAULT;
        if (fault == null) {
            fault = reason;
            if (t != null) {
                plugin.getLogger().log(Level.WARNING, "[P2A奖励] " + reason, t);
            } else {
                plugin.getLogger().warning("[P2A奖励] " + reason);
            }
        }
    }

    // ------------------------------------------------------------------ commands

    public boolean command(CommandSender sender, String[] a) {
        try {
            dispatch(sender, a);
        } catch (Exception e) {
            fail("奖励命令处理异常", e);
            try {
                say(sender, "奖励模块发生内部错误，已暂停，请联系管理员。", NamedTextColor.RED);
            } catch (Exception ignored) {
                // nothing more can be done
            }
        }
        return true;
    }

    private void dispatch(CommandSender sender, String[] a) throws Exception {
        if (a == null || a.length < 1 || !"rewards".equalsIgnoreCase(a[0])) {
            say(sender, "用法：/wq rewards", NamedTextColor.RED);
            return;
        }
        boolean console = sender instanceof ConsoleCommandSender;
        if (a.length == 1) {
            if (sender instanceof Player p) {
                list(p);
            } else if (console) {
                say(sender, "控制台用法：/wq rewards init|status|pending|resolve <章节> <uuid> delivered|not-delivered",
                        NamedTextColor.YELLOW);
            } else {
                say(sender, "该命令仅限玩家或控制台使用。", NamedTextColor.RED);
            }
            return;
        }
        String sub = a[1].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "view" -> {
                if (!(sender instanceof Player p)) {
                    say(sender, "该命令仅限玩家使用。", NamedTextColor.RED);
                } else if (a.length != 3) {
                    say(sender, "用法：/wq rewards view <章节>", NamedTextColor.RED);
                } else {
                    view(p, a[2]);
                }
            }
            case "claim" -> {
                if (!(sender instanceof Player p)) {
                    say(sender, "该命令仅限玩家使用。", NamedTextColor.RED);
                } else if (a.length != 3 && a.length != 4) {
                    say(sender, "用法：/wq rewards claim <章节> [engineering|equipment|memorial]",
                            NamedTextColor.RED);
                } else {
                    claim(p, a[2], a.length == 4 ? a[3] : null);
                }
            }
            case "init", "status", "pending", "resolve" -> {
                if (!console) {
                    say(sender, "该命令仅限服务器控制台执行。", NamedTextColor.RED);
                    return;
                }
                switch (sub) {
                    case "init" -> {
                        if (a.length != 2) {
                            say(sender, "用法：/wq rewards init", NamedTextColor.RED);
                        } else {
                            init(sender);
                        }
                    }
                    case "status" -> {
                        if (a.length != 2) {
                            say(sender, "用法：/wq rewards status", NamedTextColor.RED);
                        } else {
                            status(sender);
                        }
                    }
                    case "pending" -> {
                        if (a.length != 2) {
                            say(sender, "用法：/wq rewards pending", NamedTextColor.RED);
                        } else {
                            pending(sender);
                        }
                    }
                    default -> {
                        if (a.length != 5) {
                            say(sender, "用法：/wq rewards resolve <章节> <uuid> delivered|not-delivered",
                                    NamedTextColor.RED);
                        } else {
                            resolve(sender, a[2], a[3], a[4]);
                        }
                    }
                }
            }
            default -> say(sender, "未知的奖励子命令。", NamedTextColor.RED);
        }
    }

    // ------------------------------------------------------------------ player commands

    /** Returns true when the player may use reward commands; otherwise tells the player why. */
    private boolean eligible(Player p) {
        switch (state) {
            case DISABLED -> {
                say(p, "章节奖励系统当前未启用。", NamedTextColor.RED);
                return false;
            }
            case AWAITING_INIT -> {
                say(p, "章节奖励系统尚未初始化，请联系管理员。", NamedTextColor.RED);
                return false;
            }
            case FAULT -> {
                say(p, "章节奖励系统暂时不可用，请联系管理员。", NamedTextColor.RED);
                return false;
            }
            default -> {
            }
        }
        if (ledger == null || plan == null) {
            say(p, "章节奖励系统暂时不可用。", NamedTextColor.RED);
            return false;
        }
        if (!campaignAvailable.getAsBoolean()) {
            say(p, "战役系统当前不可用，暂时无法查看或领取奖励。", NamedTextColor.RED);
            return false;
        }
        if (!p.getWorld().getName().equals(worldName)) {
            say(p, "只能在主世界中查看或领取章节奖励。", NamedTextColor.RED);
            return false;
        }
        if (p.getGameMode() != GameMode.SURVIVAL) {
            say(p, "只有生存模式下才能查看或领取章节奖励。", NamedTextColor.RED);
            return false;
        }
        return true;
    }

    private void list(Player p) throws Exception {
        if (!eligible(p)) {
            return;
        }
        UUID id = p.getUniqueId();
        List<ReceiptView> available = loadAvailable(id);
        List<ReceiptView> pendingOwn = new ArrayList<>();
        for (ReceiptView r : loadInFlight()) {
            if (id.equals(r.player())) {
                pendingOwn.add(r);
            }
        }
        if (available.isEmpty()) {
            say(p, "你目前没有可领取的章节奖励。", NamedTextColor.YELLOW);
        } else {
            say(p, "你有 " + available.size() + " 份可领取的章节奖励：", NamedTextColor.GREEN);
            for (ReceiptView r : available) {
                Component line = Component.text("  第" + r.chapter() + "章「" + chapterTitle(r.chapter()) + "」 ",
                                NamedTextColor.WHITE)
                        .append(Component.text("[查看]", NamedTextColor.AQUA)
                                .clickEvent(ClickEvent.runCommand("/wq rewards view " + r.chapter()))
                                .hoverEvent(HoverEvent.showText(Component.text("点击查看奖励内容"))));
                p.sendMessage(line);
            }
        }
        if (!pendingOwn.isEmpty()) {
            say(p, "你有 " + pendingOwn.size() + " 份奖励正在结算确认中，请联系管理员，请勿重复领取。",
                    NamedTextColor.GOLD);
        }
    }

    private void view(Player p, String chapterArg) throws Exception {
        if (!eligible(p)) {
            return;
        }
        int ch = parseChapter(chapterArg);
        if (ch < 0) {
            say(p, "章节编号无效，应为 1 到 " + MAX_CHAPTER + " 的整数。", NamedTextColor.RED);
            return;
        }
        ReceiptView r = load(ch, p.getUniqueId());
        if (r == null) {
            say(p, "第" + ch + "章没有属于你的奖励记录。", NamedTextColor.RED);
            return;
        }
        String problem = statusProblem(r);
        if (problem != null) {
            say(p, "第" + ch + "章：" + problem, NamedTextColor.RED);
            return;
        }
        say(p, "第" + ch + "章「" + chapterTitle(ch) + "」奖励预览", NamedTextColor.GREEN); ledger.settlement(ch).ifPresent(s->{var result=s.player(p.getUniqueId());if(result!=null)say(p,"本人有效贡献："+result.score().stripTrailingZeros().toPlainString()+" 分",NamedTextColor.GRAY);});
        p.sendMessage(Component.text("基础奖励：", NamedTextColor.YELLOW).append(itemsComponent(r.base())));
        if ("NONE".equals(r.tier())) {
            p.sendMessage(Component.text("本章没有可选择的额外奖励。", NamedTextColor.GRAY));
            p.sendMessage(Component.text("  [领取奖励]", NamedTextColor.GREEN)
                    .clickEvent(ClickEvent.suggestCommand("/wq rewards claim " + ch))
                    .hoverEvent(HoverEvent.showText(Component.text("点击填入领取命令，回车确认"))));
            return;
        }
        if (r.locked() != null) {
            p.sendMessage(Component.text("你已锁定选择：" + choiceLabel(r.locked()) + "（不可更改）", NamedTextColor.GOLD));
        } else {
            p.sendMessage(Component.text("请从以下选项中选择一项（领取后不可更改）：", NamedTextColor.YELLOW));
        }
        boolean any = false;
        for (P2APlan.ChoiceOption o : r.options()) {
            String choice = String.valueOf(o.choice());
            if (r.locked() != null && !r.locked().equals(choice)) {
                continue;
            }
            any = true;
            Component line = Component.text("  ▸ " + safeText(String.valueOf(o.name()), 32)
                            + "：", NamedTextColor.WHITE)
                    .append(itemsComponent(softCounts(o.items())))
                    .append(Component.text(" "))
                    .append(Component.text("[选择并领取]", NamedTextColor.GREEN)
                            .clickEvent(ClickEvent.suggestCommand("/wq rewards claim " + ch + " " + choice))
                            .hoverEvent(HoverEvent.showText(Component.text("点击填入领取命令，回车确认"))));
            p.sendMessage(line);
            if ("memorial".equals(choice)) {
                p.sendMessage(Component.text("    纪念奖励的旗帜会带有纪念名称与说明文字。", NamedTextColor.GRAY));
            }
        }
        if (!any) {
            p.sendMessage(Component.text("当前没有有效的选项，请联系管理员。", NamedTextColor.RED));
        }
    }

    private void claim(Player p, String chapterArg, String choiceArg) throws Exception {
        if (!eligible(p)) {
            return;
        }
        if (claiming) {
            say(p, "奖励正在处理中，请稍后再试。", NamedTextColor.RED);
            return;
        }
        int ch = parseChapter(chapterArg);
        if (ch < 0) {
            say(p, "章节编号无效，应为 1 到 " + MAX_CHAPTER + " 的整数。", NamedTextColor.RED);
            return;
        }
        if (choiceArg != null && !CHOICE_IDS.contains(choiceArg)) {
            say(p, "选项无效，只能是 engineering、equipment 或 memorial。", NamedTextColor.RED);
            return;
        }
        UUID id = p.getUniqueId();
        ReceiptView r = load(ch, id);
        if (r == null) {
            say(p, "第" + ch + "章没有属于你的奖励记录。", NamedTextColor.RED);
            return;
        }
        String problem = statusProblem(r);
        if (problem != null) {
            say(p, "第" + ch + "章：" + problem, NamedTextColor.RED);
            return;
        }

        String choice = null;
        P2APlan.ChoiceOption option = null;
        if ("NONE".equals(r.tier())) {
            if (choiceArg != null) {
                say(p, "第" + ch + "章没有可选择的奖励，请不要指定选项。", NamedTextColor.RED);
                return;
            }
        } else {
            if (r.locked() != null) {
                if (choiceArg != null && !choiceArg.equals(r.locked())) {
                    say(p, "你已锁定选择 " + choiceLabel(r.locked()) + "，不能更改。", NamedTextColor.RED);
                    return;
                }
                choice = r.locked();
            } else {
                if (choiceArg == null) {
                    say(p, "本章需要先选择奖励，请使用 /wq rewards view " + ch + " 查看选项。",
                            NamedTextColor.RED);
                    return;
                }
                choice = choiceArg;
            }
            for (P2APlan.ChoiceOption o : r.options()) {
                if (choice.equals(String.valueOf(o.choice()))) {
                    option = o;
                    break;
                }
            }
            if (option == null) {
                say(p, "该选项对本章无效。", NamedTextColor.RED);
                return;
            }
        }

        Staged st = stage(p, ch, r.base(), choice, option);
        if (st.error() != null) {
            say(p, st.error(), NamedTextColor.RED);
            return;
        }

        claiming = true;
        try {
            performClaim(p, ch, id, choice, st);
        } finally {
            claiming = false;
        }
    }

    private void performClaim(Player p, int ch, UUID id, String choice, Staged st) {
        // 1. begin claim in the ledger
        var begun = beginClaimSafely(p, ch, id, choice);
        if (begun == null) {
            return;
        }
        if (begun.isEmpty()) {
            say(p, "奖励当前无法开始领取（可能已被领取或状态已变化），背包未做任何更改。", NamedTextColor.RED);
            return;
        }
        var claim = begun.get();

        // 2. verify the ledger claim matches what we staged
        boolean consistent;
        try {
            Map<String, Integer> merged = mergeDelivery(claim.baseMaterials(), claim.choiceItems());
            Map<String, Integer> cd = claim.delivery();
            consistent = merged != null && cd != null
                    && merged.equals(cd) && st.delivery().equals(cd)
                    && Objects.equals(claim.choiceId(), choice)
                    && claim.chapter() == ch
                    && id.equals(claim.player());
        } catch (Exception e) {
            consistent = false;
        }
        if (!consistent) {
            abortNoDelivery(p, ch, id, "奖励数据校验未通过，未发放任何物品。");
            return;
        }

        // 3. last checks before touching the inventory
        if (!p.isOnline() || state != State.READY || !campaignAvailable.getAsBoolean()
                || !p.getWorld().getName().equals(worldName) || p.getGameMode() != GameMode.SURVIVAL) {
            abortNoDelivery(p, ch, id, "领取条件在处理过程中发生变化，未发放任何物品，请重试。");
            return;
        }
        ItemStack[] current;
        try {
            current = p.getInventory().getStorageContents();
        } catch (Exception e) {
            abortNoDelivery(p, ch, id, "无法读取背包，未发放任何物品。");
            return;
        }
        if (!Arrays.equals(current, st.snapshot())) {
            abortNoDelivery(p, ch, id, "背包在领取过程中发生变化，未发放任何物品，请重试。");
            return;
        }

        // 4. mutate; from here on any uncertainty leaves the claim IN_FLIGHT
        try {
            p.getInventory().setStorageContents(st.slots());
            p.saveData();
        } catch (Exception e) {
            fail("发放奖励时出现异常，第" + ch + "章领取保持待确认状态", e);
            plugin.getLogger().severe("[P2A奖励] 待人工确认：章节=" + ch + " 选项=" + choice
                    + " 发放=" + st.delivery());
            say(p, "奖励发放过程中出现异常，状态已转入人工确认，请联系管理员，请勿重复领取。", NamedTextColor.RED);
            return;
        }

        // 5. confirm in the ledger
        boolean resolved;
        try {
            resolved = ledger.resolveClaim(ch, id, true);
        } catch (Exception e) {
            fail("奖励已发放但账本确认异常，第" + ch + "章保持待确认状态", e);
            plugin.getLogger().severe("[P2A奖励] 已发放待账本确认：章节=" + ch + " 发放="
                    + st.delivery());
            say(p, "奖励已发放，但记录确认出现异常，请联系管理员，请勿重复领取。", NamedTextColor.GOLD);
            return;
        }
        if (!resolved) {
            fail("账本拒绝确认已发放的领取（第" + ch + "章）", null);
            plugin.getLogger().severe("[P2A奖励] 账本拒绝确认：章节=" + ch + " 发放="
                    + st.delivery());
            say(p, "奖励已发放，但记录确认失败，请联系管理员，请勿重复领取。", NamedTextColor.GOLD);
            return;
        }
        p.sendMessage(Component.text("[荒原奖励] ", NamedTextColor.GOLD)
                .append(Component.text("已领取第" + ch + "章奖励：", NamedTextColor.GREEN))
                .append(itemsComponent(st.delivery())));
    }

    private Optional<P2AReceiptLedger.Claim> beginClaimSafely(Player p, int ch, UUID id, String choice) {
        try {
            return ledger.beginClaim(ch, id, choice);
        } catch (Exception e) {
            fail("开始领取时账本异常（第" + ch + "章）", e);
            plugin.getLogger().severe("[P2A奖励] 开始领取异常，状态未知，请人工核对：章节=" + ch);
            say(p, "奖励记录出现异常，系统已暂停，请联系管理员，请勿重复领取。", NamedTextColor.RED);
            return null;
        }
    }

    /** Called only when nothing has been written to the inventory. */
    private void abortNoDelivery(Player p, int ch, UUID id, String message) {
        try {
            boolean ok = ledger.resolveClaim(ch, id, false);
            if (!ok) {
                fail("无法将第" + ch + "章未发放的领取回滚为可领取", null);
                say(p, message + " 但记录回滚失败，请联系管理员。", NamedTextColor.RED);
                return;
            }
            say(p, message, NamedTextColor.RED);
        } catch (Exception e) {
            fail("回滚未发放的领取时账本异常（第" + ch + "章）", e);
            say(p, message + " 但记录回滚出现异常，请联系管理员。", NamedTextColor.RED);
        }
    }

    // ------------------------------------------------------------------ staging items

    private Staged stage(Player p, int ch, Map<String, Integer> base, String choiceId,
                         P2APlan.ChoiceOption option) {
        boolean memorial = "memorial".equals(choiceId);
        TreeMap<String, Integer> plain = new TreeMap<>();
        TreeMap<String, Integer> banners = new TreeMap<>();
        TreeMap<String, Integer> total = new TreeMap<>();
        try {
            if (base != null) {
                for (Map.Entry<String, Integer> e : base.entrySet()) {
                    String id = e.getKey();
                    long q = e.getValue() == null ? 0 : e.getValue();
                    put(plain, id, q);
                    put(total, id, q);
                }
            }
            if (option != null && option.items() != null) {
                for (P2APlan.ItemAmount ia : option.items()) {
                    String id = str(ia.material());
                    long q = num(ia.quantity());
                    if (memorial && id.endsWith("_BANNER")) {
                        put(banners, id, q);
                    } else {
                        put(plain, id, q);
                    }
                    put(total, id, q);
                }
            }
        } catch (IllegalArgumentException | ArithmeticException ex) {
            return new Staged(null, null, null, "奖励数据无效，无法领取：" + ex.getMessage());
        }
        if (total.isEmpty()) {
            return new Staged(null, null, null, "该奖励没有可领取的物品。");
        }

        long requiredSlots = 0;
        for (var group : List.of(plain, banners)) {
            for (var entry : group.entrySet()) {
                int max = Math.max(1, Material.valueOf(entry.getKey()).getMaxStackSize());
                requiredSlots += ((long) entry.getValue() + max - 1) / max;
            }
        }
        if (requiredSlots > p.getInventory().getStorageContents().length) {
            return new Staged(null, null, null, "背包空间不足：奖励需要 " + requiredSlots + " 个空位。");
        }
        List<ItemStack> stacks = new ArrayList<>();
        for (Map.Entry<String, Integer> e : plain.entrySet()) {
            splitInto(stacks, Material.valueOf(e.getKey()), e.getValue(), null, 0);
        }
        String name = option == null ? "" : safeText(String.valueOf(option.name()), 32);
        for (Map.Entry<String, Integer> e : banners.entrySet()) {
            splitInto(stacks, Material.valueOf(e.getKey()), e.getValue(), name.isBlank() ? "纪念旗帜" : name, ch);
        }

        ItemStack[] original = p.getInventory().getStorageContents();
        if (original == null || original.length == 0) {
            return new Staged(null, null, null, "无法读取背包，无法领取。");
        }
        ItemStack[] snapshot = cloneArray(original);
        ItemStack[] slots = cloneArray(original);
        int next = 0;
        for (ItemStack s : stacks) {
            while (next < slots.length && slots[next] != null && !slots[next].getType().isAir()) {
                next++;
            }
            if (next >= slots.length) {
                return new Staged(null, null, null, "背包空位不足，需要至少 " + stacks.size()
                        + " 个空格，请整理背包后重试。");
            }
            slots[next] = s;
            next++;
        }
        return new Staged(snapshot, slots, total, null);
    }

    private static void splitInto(List<ItemStack> out, Material m, int quantity, String memorialName, int chapter) {
        int max = Math.max(1, m.getMaxStackSize());
        int remaining = quantity;
        while (remaining > 0) {
            int n = Math.min(remaining, max);
            ItemStack stack = new ItemStack(m, n);
            if (memorialName != null) {
                ItemMeta meta = stack.getItemMeta();
                if (meta != null) {
                    meta.displayName(Component.text(memorialName, NamedTextColor.GOLD)
                            .decoration(TextDecoration.ITALIC, false));
                    meta.lore(List.of(Component.text("荒原纪念 · 第" + chapter + "章纪念奖励", NamedTextColor.GRAY)
                            .decoration(TextDecoration.ITALIC, false)));
                    stack.setItemMeta(meta);
                }
            }
            out.add(stack);
            remaining -= n;
        }
    }

    private static void put(Map<String, Integer> target, String id, long quantity) {
        Material m = material(id);
        if (m == null) {
            throw new IllegalArgumentException("无效物品 " + id);
        }
        if (quantity <= 0 || quantity > MAX_ITEM_QUANTITY) {
            throw new IllegalArgumentException("无效数量 " + id + "×" + quantity);
        }
        int sum = Math.addExact(target.getOrDefault(id, 0), (int) quantity);
        if (sum > MAX_ITEM_QUANTITY) {
            throw new ArithmeticException("数量过大 " + id);
        }
        target.put(id, sum);
    }

    private static Map<String, Integer> mergeDelivery(Map<String, Integer> base, List<P2APlan.ItemAmount> items) {
        try {
            TreeMap<String, Integer> total = new TreeMap<>();
            if (base != null) {
                for (Map.Entry<String, Integer> e : base.entrySet()) {
                    put(total, e.getKey(), e.getValue() == null ? 0 : e.getValue());
                }
            }
            if (items != null) {
                for (P2APlan.ItemAmount ia : items) {
                    put(total, str(ia.material()), num(ia.quantity()));
                }
            }
            return total;
        } catch (IllegalArgumentException | ArithmeticException e) {
            return null;
        }
    }

    private static Map<String, Integer> softCounts(List<P2APlan.ItemAmount> items) {
        TreeMap<String, Integer> out = new TreeMap<>();
        if (items == null) {
            return out;
        }
        for (P2APlan.ItemAmount ia : items) {
            long q = num(ia.quantity());
            if (q > 0 && q <= MAX_ITEM_QUANTITY) {
                out.merge(str(ia.material()), (int) q, Integer::sum);
            }
        }
        return out;
    }

    private static Material material(String id) {
        if (id == null) {
            return null;
        }
        try {
            Material m = Material.valueOf(id);
            if (!m.isItem() || m.isLegacy() || m.isAir()) {
                return null;
            }
            return m;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ItemStack[] cloneArray(ItemStack[] src) {
        ItemStack[] out = new ItemStack[src.length];
        for (int i = 0; i < src.length; i++) {
            out[i] = src[i] == null ? null : src[i].clone();
        }
        return out;
    }

    // ------------------------------------------------------------------ console commands

    private void init(CommandSender sender) {
        if (!enabled) {
            say(sender, "奖励模块未启用（" + ENABLED_KEY + "=false），无法初始化。", NamedTextColor.RED);
            return;
        }
        if (state != State.AWAITING_INIT) {
            say(sender, "当前状态为 " + state + "，不允许初始化（仅在全新且无任何痕迹时可执行）。", NamedTextColor.RED);
            return;
        }
        if (!campaignAvailable.getAsBoolean()) {
            say(sender, "战役系统尚不可用，暂不能初始化。", NamedTextColor.RED);
            return;
        }
        try {
            FileConfiguration cfg = plugin.getConfig();
            if (cfg.getBoolean(INIT_KEY, false)
                    || Files.exists(markerPath, LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(ledgerPath, LinkOption.NOFOLLOW_LINKS)) {
                fail("初始化前检测到已有痕迹，已封闭，不会自动修复。", null);
                say(sender, "检测到已有初始化痕迹，已封闭，请人工处理。", NamedTextColor.RED);
                return;
            }
        } catch (Exception e) {
            fail("初始化前检查失败", e);
            say(sender, "初始化前检查失败，已封闭。", NamedTextColor.RED);
            return;
        }

        // marker first (CREATE_NEW + force)
        try {
            Files.createDirectories(plugin.getDataFolder().toPath());
            try (FileChannel fc = FileChannel.open(markerPath, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                ByteBuffer bb = ByteBuffer.wrap(MARKER_BYTES); while(bb.hasRemaining()) fc.write(bb);
                fc.force(true);
            }
        } catch (Exception e) {
            fail("创建初始化标记失败；若标记文件已存在则保留，不会自动重置", e);
            say(sender, "创建初始化标记失败，已封闭；不会自动重置，请人工处理。", NamedTextColor.RED);
            return;
        }
        // config flag, saved BEFORE the ledger is created
        try {
            FileConfiguration cfg = plugin.getConfig();
            cfg.set(INIT_KEY, true);
            saveInitConfig(cfg);
        } catch (Exception e) {
            fail("保存初始化配置标志失败；标记文件与标志保持原样，不会自动重置", e);
            say(sender, "保存配置标志失败，已封闭；标记文件已保留，不会自动重置，请人工处理。", NamedTextColor.RED);
            return;
        }
        try {
            ledger = P2AReceiptLedger.createNew(ledgerPath);
        } catch (Exception e) {
            fail("创建奖励账本失败；标记与配置标志已保留，不会自动重置", e);
            say(sender, "创建账本失败，已封闭；标记与标志已保留，不会自动重置，请人工处理。", NamedTextColor.RED);
            return;
        }
        state = State.READY;
        say(sender, "奖励模块初始化完成，将在下一次检查时为已完成章节生成奖励快照。", NamedTextColor.GREEN);
        plugin.getLogger().info("[P2A奖励] 初始化完成。");
    }

    private void saveInitConfig(FileConfiguration cfg) throws IOException {
        Path dir = plugin.getDataFolder().toPath();
        Path temp = Files.createTempFile(dir, "p2a-config-init-", ".tmp");
        try {
            cfg.save(temp.toFile());
            try(FileChannel ch=FileChannel.open(temp,StandardOpenOption.WRITE)){ch.force(true);}
            Files.move(temp,dir.resolve("config.yml"),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            try(FileChannel ch=FileChannel.open(dir,StandardOpenOption.READ)){ch.force(true);}
            catch(IOException|UnsupportedOperationException ex){if(!System.getProperty("os.name","").toLowerCase(Locale.ROOT).startsWith("windows"))throw ex;}
        }finally{Files.deleteIfExists(temp);}
    }

    private void status(CommandSender sender) throws Exception {
        say(sender, "启用=" + enabled + "，状态=" + state + "，战役可用=" + campaignAvailable.getAsBoolean()
                + "，配置标志=" + plugin.getConfig().getBoolean(INIT_KEY, false), NamedTextColor.YELLOW);
        if (plan != null) {
            say(sender, "规则哈希=" + plan.rulesHash(), NamedTextColor.GRAY);
        }
        if (ledger != null) {
            say(sender, "已结算章节数=" + ledger.chapterCount() + "，章节=" + ledger.settledChapters()
                    + "，待确认=" + ledger.inFlight().size(), NamedTextColor.GRAY);
            Optional<String> lf = ledger.fault();
            lf.ifPresent(s -> say(sender, "账本故障：" + s, NamedTextColor.RED));
        }
        if (fault != null) {
            say(sender, "模块故障：" + fault, NamedTextColor.RED);
        }
    }

    private void pending(CommandSender sender) throws Exception {
        if (ledger == null) {
            say(sender, "账本未打开。", NamedTextColor.RED);
            return;
        }
        List<ReceiptView> list = loadInFlight();
        if (list.isEmpty()) {
            say(sender, "没有待确认的发放。", NamedTextColor.GREEN);
            return;
        }
        say(sender, "待确认发放共 " + list.size() + " 条：", NamedTextColor.YELLOW);
        for (ReceiptView r : list) {
            sender.sendMessage(Component.text("  第" + r.chapter() + "章 uuid=" + r.player()
                    + " 选项=" + (r.locked() == null ? "无" : r.locked())
                    + " 发放=" + r.delivery(), NamedTextColor.WHITE));
        }
    }

    private void resolve(CommandSender sender, String chapterArg, String uuidArg, String outcome) throws Exception {
        if (ledger == null) {
            say(sender, "账本未打开。", NamedTextColor.RED);
            return;
        }
        int ch = parseChapter(chapterArg);
        if (ch < 0 || !UUID_PATTERN.matcher(uuidArg).matches()) {
            say(sender, "章节或 uuid 格式无效。", NamedTextColor.RED);
            return;
        }
        boolean delivered;
        if ("delivered".equals(outcome)) {
            delivered = true;
        } else if ("not-delivered".equals(outcome)) {
            delivered = false;
        } else {
            say(sender, "结果只能是 delivered 或 not-delivered。", NamedTextColor.RED);
            return;
        }
        UUID id = UUID.fromString(uuidArg);
        ReceiptView r = load(ch, id);
        if (r == null || !"IN_FLIGHT".equals(r.status())) {
            say(sender, "没有找到该章节该玩家的待确认发放。", NamedTextColor.RED);
            return;
        }
        boolean ok = ledger.resolveClaim(ch, id, delivered);
        if (ok) {
            say(sender, "已将第" + ch + "章 " + id + " 标记为" + (delivered ? "已发放" : "未发放") + "。",
                    NamedTextColor.GREEN);
            plugin.getLogger().info("[P2A奖励] 控制台处理待确认发放：章节=" + ch
                    + " 结果=" + outcome);
        } else {
            say(sender, "账本拒绝了该处理。", NamedTextColor.RED);
        }
    }

    // ------------------------------------------------------------------ tab completion

    public List<String> complete(CommandSender sender, String[] a) {
        try {
            if (a == null || a.length < 2 || !"rewards".equalsIgnoreCase(a[0])) {
                return List.of();
            }
            if (sender instanceof ConsoleCommandSender) {
                return completeConsole(a);
            }
            if (sender instanceof Player p) {
                return completePlayer(p, a);
            }
        } catch (Exception ignored) {
            // tab completion must never throw
        }
        return List.of();
    }

    private List<String> completePlayer(Player p, String[] a) throws Exception {
        if (state != State.READY || ledger == null) {
            return List.of();
        }
        String sub = a[1].toLowerCase(Locale.ROOT);
        if (a.length == 2) {
            return filter(List.of("view", "claim"), a[1]);
        }
        if (!sub.equals("view") && !sub.equals("claim")) {
            return List.of();
        }
        List<ReceiptView> mine = loadAvailable(p.getUniqueId());
        if (a.length == 3) {
            List<String> chapters = new ArrayList<>();
            for (ReceiptView r : mine) {
                chapters.add(String.valueOf(r.chapter()));
            }
            return filter(chapters, a[2]);
        }
        if (a.length == 4 && sub.equals("claim")) {
            int ch = parseChapter(a[2]);
            for (ReceiptView r : mine) {
                if (r.chapter() != ch || "NONE".equals(r.tier())) {
                    continue;
                }
                List<String> choices = new ArrayList<>();
                for (P2APlan.ChoiceOption o : r.options()) {
                    String c = String.valueOf(o.choice());
                    if ((r.locked() == null || r.locked().equals(c)) && CHOICE_IDS.contains(c)) {
                        choices.add(c);
                    }
                }
                return filter(choices, a[3]);
            }
        }
        return List.of();
    }

    private List<String> completeConsole(String[] a) throws Exception {
        if (a.length == 2) {
            return filter(List.of("init", "status", "pending", "resolve"), a[1]);
        }
        if (!"resolve".equalsIgnoreCase(a[1]) || ledger == null) {
            return List.of();
        }
        List<ReceiptView> flight = loadInFlight();
        if (a.length == 3) {
            List<String> chapters = new ArrayList<>();
            for (ReceiptView r : flight) {
                String c = String.valueOf(r.chapter());
                if (!chapters.contains(c)) {
                    chapters.add(c);
                }
            }
            return filter(chapters, a[2]);
        }
        if (a.length == 4) {
            int ch = parseChapter(a[2]);
            List<String> ids = new ArrayList<>();
            for (ReceiptView r : flight) {
                if (r.chapter() == ch) {
                    ids.add(String.valueOf(r.player()));
                }
            }
            return filter(ids, a[3]);
        }
        if (a.length == 5) {
            return filter(List.of("delivered", "not-delivered"), a[4]);
        }
        return List.of();
    }

    private static List<String> filter(Collection<String> options, String prefix) {
        String p = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String o : options) {
            if (o.toLowerCase(Locale.ROOT).startsWith(p)) {
                out.add(o);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ ledger views

    private ReceiptView load(int ch, UUID id) throws Exception {
        if (ledger == null) {
            return null;
        }
        var opt = ledger.receipt(ch, id);
        if (opt.isEmpty()) {
            return null;
        }
        var r = opt.get();
        return new ReceiptView(r.chapter(), r.player(), String.valueOf(r.status()), String.valueOf(r.choiceTier()),
                r.choiceId(), nzMap(r.baseMaterials()), nzList(r.choiceOptions()), nzMap(r.delivery()));
    }

    private List<ReceiptView> loadAvailable(UUID id) throws Exception {
        List<ReceiptView> out = new ArrayList<>();
        if (ledger == null) {
            return out;
        }
        for (var r : ledger.available(id)) {
            out.add(new ReceiptView(r.chapter(), r.player(), String.valueOf(r.status()),
                    String.valueOf(r.choiceTier()), r.choiceId(), nzMap(r.baseMaterials()),
                    nzList(r.choiceOptions()), nzMap(r.delivery())));
        }
        return out;
    }

    private List<ReceiptView> loadInFlight() throws Exception {
        List<ReceiptView> out = new ArrayList<>();
        if (ledger == null) {
            return out;
        }
        for (var r : ledger.inFlight()) {
            out.add(new ReceiptView(r.chapter(), r.player(), String.valueOf(r.status()),
                    String.valueOf(r.choiceTier()), r.choiceId(), nzMap(r.baseMaterials()),
                    nzList(r.choiceOptions()), nzMap(r.delivery())));
        }
        return out;
    }

    private static Map<String, Integer> nzMap(Map<String, Integer> m) {
        return m == null ? Map.of() : m;
    }

    private static List<P2APlan.ChoiceOption> nzList(List<P2APlan.ChoiceOption> l) {
        return l == null ? List.of() : l;
    }

    private static String statusProblem(ReceiptView r) {
        return switch (r.status()) {
            case "AVAILABLE" -> null;
            case "IN_FLIGHT" -> "该奖励正在结算确认中，请联系管理员，请勿重复领取。";
            case "DONE" -> "该奖励已经领取。";
            case "EMPTY" -> "本章没有可领取的奖励。";
            default -> "该奖励当前不可领取。";
        };
    }

    private String chapterTitle(int ch) {
        try {
            if (plan != null) {
                String t = String.valueOf(plan.chapter(ch).title());
                if (!t.isBlank() && !"null".equals(t)) {
                    return safeText(t, 40);
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        return "第" + ch + "章";
    }

    // ------------------------------------------------------------------ helpers

    private static Component itemsComponent(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return Component.text("无", NamedTextColor.GRAY);
        }
        Component out = Component.empty();
        boolean first = true;
        for (Map.Entry<String, Integer> e : new TreeMap<>(counts).entrySet()) {
            if (!first) {
                out = out.append(Component.text("、", NamedTextColor.GRAY));
            }
            first = false;
            out = out.append(itemComponent(e.getKey(), e.getValue() == null ? 0 : e.getValue()));
        }
        return out;
    }

    private static Component itemComponent(String id, int quantity) {
        Component name;
        try {
            name = Component.translatable(Material.valueOf(id).translationKey());
        } catch (IllegalArgumentException e) {
            name = Component.text(String.valueOf(id));
        }
        return name.color(NamedTextColor.WHITE).append(Component.text("×" + quantity, NamedTextColor.GRAY));
    }

    private static String choiceLabel(String c) { return switch(c){case "engineering" -> "工程补给"; case "equipment" -> "行动装备"; case "memorial" -> "纪念收藏"; default -> c;}; }
    private static int parseChapter(String s) {
        if (s == null || !CHAPTER_PATTERN.matcher(s).matches()) {
            return -1;
        }
        int v = Integer.parseInt(s);
        return v >= 1 && v <= MAX_CHAPTER ? v : -1;
    }

    private static String safeText(String s, int max) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < max; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f && c != '§') {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static void say(CommandSender s, String text, NamedTextColor color) {
        s.sendMessage(Component.text("[荒原奖励] ", NamedTextColor.GOLD).append(Component.text(text, color)));
    }
}