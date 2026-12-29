package io.wasteland.progression;
import io.wasteland.progression.season.ApprovedRewardRevision;

import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SeasonModels.RewardSourceKind;
import io.wasteland.progression.season.SeasonPluginGate;
import io.wasteland.progression.season.SeasonRuntimeFacade;
import io.wasteland.progression.season.UnifiedRewardCatalog;
import io.wasteland.progression.season.UnifiedRewardCatalog.EntryResolution;
import io.wasteland.progression.season.UnifiedRewardCatalog.UnifiedRewardEntry;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.logging.Level;

/**
 * Restricted QA-only native Paper main-thread reward service for P3-A Batch 4.
 *
 * Security & transaction invariants:
 * - Active ONLY when SEASON_ACTIVE is booted AND separate `qa-season-mutations: true` is authorized
 *   (verified `.P3-QA-ONLY` + port 25579 + explicit loopback bind).
 * - Default SEASON_ACTIVE remains strictly read-only.
 * - Claims permitted ONLY for online synthetic whitelist identities (`QA_P3_Warp1`, `QA_P3_Warp2`);
 *   arbitrary players and console payouts are always refused.
 * - Derives exact goods strictly from server UnifiedRewardCatalog (never caller-supplied items).
 * - Reuses P2ARewardService's preflight full-slot fit -> durable IN_FLIGHT reservation ->
 *   snapshot re-check -> inventory write -> player.saveData() -> durable DONE commit + local readback.
 *   (Note: durable persist + readback verifies local canonical ledger atomic persist and in-memory
 *   state consistency; it does NOT claim cross-Bukkit absolute exactly-once across a hard JVM crash
 *   between player.saveData() and ledger commit, which is why IN_FLIGHT requires manual reconciliation.)
 * - Preserves exact P2A memorial banner semantics: base materials remain plain stacks; ONLY *_BANNER
 *   items from the chosen `memorial` option receive the frozen UTF-8 option displayName (safeText 32,
 *   fallback "纪念旗帜") and chapter memorial lore.
 * - Pre-calculates overflow-safe `long requiredSlots` against actual inventory capacity & empty slots
 *   BEFORE allocating any ItemStack.
 * - Console audited reconciliation is strictly limited to QA synthetic whitelist identities.
 */
public final class NativeSeasonRewardService {
    private static final int MAX_ITEM_QUANTITY = 100_000;

    /** Pure-Java separated delivery plan preserving exact P2A base vs memorial-choice banner distinction. */
    public record DeliveryPlan(
            Map<String, Integer> plain,
            Map<String, Integer> memorialBanners,
            String memorialDisplayName,
            int memorialChapter,
            Map<String, Integer> total,
            String error) {}

    private record StagedInventory(ItemStack[] snapshot, ItemStack[] slots, Map<String, Integer> delivery, String error) {}

    private final JavaPlugin plugin;
    private final SeasonRuntimeFacade facade;
    private final UnifiedRewardCatalog catalog;
    private final boolean qaMutationsAuthorized;
    private final boolean mutationsAuthorized;
    private final boolean productionPlayers;
    private final SeasonActorPolicy actorPolicy;

    private boolean claiming;
    private String fault;

    /** Existing QA-compatible constructor: exact synthetic whitelist and qa-season-mutations gate. */
    public NativeSeasonRewardService(
            JavaPlugin plugin,
            SeasonRuntimeFacade facade,
            UnifiedRewardCatalog catalog,
            boolean qaMutationsAuthorized) {
        this(plugin, facade, catalog, qaMutationsAuthorized, SeasonActorPolicy.qaOnly(), false);
    }

    /**
     * P3-103 explicit policy constructor. QA callers keep the historical constructor above; production passes
     * {@code mutationsAuthorized=true}, {@link SeasonActorPolicy#productionRealPlayers()} and true so ordinary
     * real non-OP survival players can claim their own receipts without touching any QA flag or whitelist.
     */
    public NativeSeasonRewardService(
            JavaPlugin plugin,
            SeasonRuntimeFacade facade,
            UnifiedRewardCatalog catalog,
            boolean mutationsAuthorized,
            SeasonActorPolicy actorPolicy,
            boolean productionPlayers) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.facade = Objects.requireNonNull(facade, "facade");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.mutationsAuthorized = mutationsAuthorized;
        this.productionPlayers = productionPlayers;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.qaMutationsAuthorized = mutationsAuthorized && !productionPlayers;
    }

    public boolean isQaMutationsAuthorized() { return qaMutationsAuthorized; }
    public boolean isClaimActive() { return mutationsAuthorized; }
    public Optional<String> fault() { return Optional.ofNullable(fault); }

    /** Offline-safe Material enum check (does not invoke Paper RegistryAccess). */
    public static boolean isKnownNonLegacyNonAirMaterial(String id) {
        if (id == null || !UnifiedRewardCatalog.defaultPureItemKeyCheck(id)) return false;
        try {
            Material m = Material.valueOf(id);
            return !m.isLegacy() && m != Material.AIR && m != Material.CAVE_AIR && m != Material.VOID_AIR;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    /** Native validator backed by real Bukkit Material registry (rejects non-items, legacy, air, custom/XP keys). */
    public static boolean isValidNativeMaterial(String id) {
        if (!isKnownNonLegacyNonAirMaterial(id)) return false;
        Material m = Material.valueOf(id);
        return m.isItem() && !m.isAir();
    }

    // ------------------------------------------------------------------ Localized /wq rewards view

    public void sendPlayerRewardsView(Player player) {
        sendPlayerRewardsView(player, false);
    }

    /**
     * Renders the player's own unified reward view.
     * When excludeSeasonChapterPool==true, SEASON_CHAPTER pool receipts are omitted here so
     * NativeTypedRewardService can render all 3 chapter child receipts (pool + choice + memento)
     * together under a single chapter header without duplicate display.
     */
    public void sendPlayerRewardsView(Player player, boolean excludeSeasonChapterPool) {
        sendPlayerRewardsView(player,excludeSeasonChapterPool,false);
    }
    void sendPlayerRewardsView(Player player,boolean excludeSeasonChapterPool,boolean pendingOnly){
        Objects.requireNonNull(player, "player");
        UUID uid = player.getUniqueId();
        List<UnifiedRewardEntry> entries = catalog.entriesForPlayer(uid).stream()
                .filter(e -> !excludeSeasonChapterPool || e.sourceKind() != RewardSourceKind.SEASON_CHAPTER)
                .filter(e->!pendingOnly||e.effectiveStatus()==ReceiptStatus.AVAILABLE||e.effectiveStatus()==ReceiptStatus.IN_FLIGHT)
                .toList();
        String seasonId = facade.activeSeasonId().orElse("unknown");
        boolean canClaim = mutationsAuthorized
                && fault == null
                && actorPolicy.allowsPlayerAction(uid, player.isOp())
                && (!productionPlayers || player.getGameMode() == GameMode.SURVIVAL);

        player.sendMessage(Component.text(pendingOnly?"【待领与待核对历史奖励】":"【统一奖励清单】", NamedTextColor.GOLD)
                .append(Component.text(" 赛季 " + seasonId + " · "+entries.size()+" 条", NamedTextColor.WHITE)));

        if (entries.isEmpty()) {
            player.sendMessage(Component.text(pendingOnly?"  当前没有待领或待核对的历史回执。":"  当前无本人关联的待领或历史回执。", NamedTextColor.GRAY));
        } else {
            for (UnifiedRewardEntry e : entries) {
                Component statusComp = switch (e.effectiveStatus()) {
                    case AVAILABLE -> e.payable()
                            ? Component.text(canClaim ? "可领取" : "可领取（只读预览）", NamedTextColor.GREEN)
                            : Component.text("暂不可发放（未映射）", NamedTextColor.RED);
                    case IN_FLIGHT -> Component.text("待管理员核对", NamedTextColor.YELLOW);
                    case DONE -> Component.text("已领取", NamedTextColor.GRAY);
                    case EMPTY -> Component.text("空", NamedTextColor.GRAY);
                };

                Component header = Component.text("  [" + UnifiedRewardCatalog.sourceLabel(e.sourceKind()) + "] ", NamedTextColor.AQUA)
                        .append(Component.text(e.displayTitle() + " ", NamedTextColor.WHITE))
                        .append(Component.text("(" + e.shortToken() + ") ", NamedTextColor.DARK_GRAY))
                        .append(statusComp);
                player.sendMessage(header);

                if (!e.exactItems().isEmpty() || !e.selectableChoices().isEmpty()) {
                    Component goodsLine = Component.text("    内容：", NamedTextColor.GRAY);
                    if (!e.exactItems().isEmpty()) {
                        goodsLine = goodsLine.append(itemsComponent(e.exactItems()));
                    }
                    if (!e.selectableChoices().isEmpty()) {
                        if (!e.exactItems().isEmpty()) {
                            goodsLine = goodsLine.append(Component.text(" + ", NamedTextColor.GRAY));
                        }
                        goodsLine = goodsLine.append(Component.text("任选一档：", NamedTextColor.YELLOW));
                        boolean first = true;
                        for (var c : e.selectableChoices().entrySet()) {
                            if (!first) goodsLine = goodsLine.append(Component.text(" / ", NamedTextColor.DARK_GRAY));
                            first = false;
                            goodsLine = goodsLine.append(Component.text(UnifiedRewardCatalog.choiceLabelZh(c.getKey()) + "(", NamedTextColor.AQUA))
                                    .append(itemsComponent(c.getValue()))
                                    .append(Component.text(")", NamedTextColor.AQUA));
                        }
                    }
                    if (e.lockedChoice() != null && !e.lockedChoice().isBlank()) {
                        goodsLine = goodsLine.append(Component.text("（已锁定：" + UnifiedRewardCatalog.choiceLabelZh(e.lockedChoice()) + "）", NamedTextColor.YELLOW));
                    }
                    player.sendMessage(goodsLine);
                }

                if(e.sourceKind()==RewardSourceKind.OPTIONAL_BOUNTY&&!e.resolutionDetail().isBlank())
                    player.sendMessage(Component.text("    "+e.resolutionDetail(),NamedTextColor.GRAY));

                if (e.resolution() != EntryResolution.RESOLVED_EXACT
                        && e.resolution() != EntryResolution.RESOLVED_WITH_CHOICE
                        && !e.resolutionDetail().isEmpty()) {
                    player.sendMessage(Component.text("    说明：" + e.resolutionDetail(), NamedTextColor.RED));
                }

                // Interactive click buttons ONLY when QA mutations are authorized for this whitelisted player
                if (canClaim && e.payable() && e.effectiveStatus() == ReceiptStatus.AVAILABLE) {
                    if (e.resolution() == EntryResolution.RESOLVED_WITH_CHOICE) {
                        Component actionLine = Component.text("    操作：", NamedTextColor.GRAY);
                        boolean first = true;
                        for (String choiceKey : e.selectableChoices().keySet()) {
                            if (!first) actionLine = actionLine.append(Component.text(" ", NamedTextColor.GRAY));
                            first = false;
                            String label = UnifiedRewardCatalog.choiceLabelZh(choiceKey);
                            String cmd = "/wq claim " + e.shortToken() + " " + choiceKey;
                            actionLine = actionLine.append(Component.text("[领取·" + label + "]", NamedTextColor.GREEN)
                                    .clickEvent(ClickEvent.runCommand(cmd))
                                    .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW))));
                        }
                        player.sendMessage(actionLine);
                    } else {
                        String cmd = "/wq claim " + e.shortToken();
                        player.sendMessage(Component.text("    操作：", NamedTextColor.GRAY)
                                .append(Component.text("[立即领取]", NamedTextColor.GREEN)
                                        .clickEvent(ClickEvent.runCommand(cmd))
                                        .hoverEvent(HoverEvent.showText(Component.text("点击执行：" + cmd, NamedTextColor.YELLOW)))));
                    }
                }
            }
        }

        if (canClaim) {
            player.sendMessage(Component.text(productionPlayers
                    ? "[新赛季奖励领取] 可点击上方按钮或执行 /wq claim <短编号> [选项] 领取本人可领回执。"
                    : "[隔离QA受限发奖模式] 可点击上方按钮或执行 /wq claim <短编号> [选项] 领取本人可领回执。", NamedTextColor.GRAY));
        } else {
            player.sendMessage(Component.text(productionPlayers
                    ? "[新赛季奖励] 当前账号暂不具备领取条件（仅限非 OP 生存玩家本人），未执行任何背包或账本写入。"
                    : "[隔离QA只读模式] 实际领奖/发物命令未开放，未执行任何背包或账本写入。", NamedTextColor.GRAY));
        }
    }

    // ------------------------------------------------------------------ QA-only restricted native /wq claim

    public void handlePlayerClaimCommand(CommandSender sender, String[] args) {
        if (!Bukkit.isPrimaryThread()) {
            say(sender, "奖励领取必须在服务器主线程执行。", NamedTextColor.RED);
            return;
        }
        if (sender instanceof ConsoleCommandSender) {
            say(sender, "控制台不支持执行 /wq claim 发奖；如需核对待确认回执请使用 wq season pending / reconcile。", NamedTextColor.RED);
            return;
        }
        if (!(sender instanceof Player player)) {
            say(sender, "该命令仅限在线玩家本人执行。", NamedTextColor.RED);
            return;
        }
        if (!mutationsAuthorized) {
            say(player, productionPlayers
                    ? "当前新赛季奖励领取尚未开放，/wq claim 未执行任何写入或发奖。"
                    : "当前处于新赛季隔离只读模式，/wq claim 暂未开放，未执行任何写入或发奖。", NamedTextColor.YELLOW);
            return;
        }
        if (!actorPolicy.allowsPlayerAction(player.getUniqueId(), player.isOp())) {
            say(player, productionPlayers
                    ? "当前账号不符合新赛季领取资格（仅限非 OP 的真实玩家本人），已拒绝领取。"
                    : "当前账号不在隔离 QA 受限发奖白名单内，已拒绝领取。", NamedTextColor.RED);
            return;
        }
        if (productionPlayers && player.getGameMode() != GameMode.SURVIVAL) {
            say(player, "新赛季奖励领取仅限生存模式玩家，已拒绝领取。", NamedTextColor.RED);
            return;
        }
        if (fault != null) {
            say(player, "奖励模块处于故障保护状态，已暂停领取，请联系管理员核对。", NamedTextColor.RED);
            return;
        }
        if (claiming) {
            say(player, "正在处理领取请求，请勿重复点击。", NamedTextColor.YELLOW);
            return;
        }
        if (!player.isOnline() || player.isDead()) {
            say(player, "玩家当前状态不可领取奖励。", NamedTextColor.RED);
            return;
        }
        if (args == null || args.length < 2 || args.length > 3) {
            say(player, "用法：/wq claim <回执短编号> [选项]（先执行 /wq rewards 查看本人编号）。", NamedTextColor.YELLOW);
            return;
        }

        String token = args[1];
        String choiceArg = args.length == 3 ? args[2].toLowerCase(Locale.ROOT) : null;

        claiming = true;
        try {
            executeClaimOnMainThread(player, token, choiceArg);
        } finally {
            claiming = false;
        }
    }

    private void executeClaimOnMainThread(Player player, String token, String choiceArg) {
        UUID uid = player.getUniqueId();
        Optional<UnifiedRewardEntry> opt = catalog.findEntryByToken(token, uid);
        if (opt.isEmpty()) {
            say(player, "未找到本人名下的回执编号：" + token + "（禁止跨账号领取）。", NamedTextColor.RED);
            return;
        }
        UnifiedRewardEntry entry = opt.get();

        // Reject DONE, IN_FLIGHT, EMPTY, UNRESOLVED_*
        if (entry.originalStatus() == ReceiptStatus.DONE || entry.effectiveStatus() == ReceiptStatus.DONE) {
            say(player, "该回执已领取，不可重复发放。", NamedTextColor.GRAY);
            return;
        }
        if (entry.effectiveStatus() == ReceiptStatus.IN_FLIGHT) {
            say(player, "该回执正处于待人工核对状态(IN_FLIGHT)，请勿重复领取。", NamedTextColor.YELLOW);
            return;
        }
        if (!entry.payable() || entry.effectiveStatus() != ReceiptStatus.AVAILABLE) {
            say(player, "该回执当前不可发放（状态=" + entry.effectiveStatus() + "，解析=" + entry.resolution() + "）。", NamedTextColor.RED);
            return;
        }

        // Resolve exact separated delivery plan strictly from server catalog (NEVER player-supplied items)
        String choiceToLock = entry.lockedChoice();
        if (entry.resolution() == EntryResolution.RESOLVED_WITH_CHOICE) {
            if (choiceArg == null || choiceArg.isBlank()) {
                say(player, "该回执需指定选奖档位：/wq claim " + entry.shortToken() + " <engineering|equipment|memorial>", NamedTextColor.YELLOW);
                return;
            }
            if (!entry.selectableChoices().containsKey(choiceArg)) {
                say(player, "无效选奖档位：" + choiceArg + "。", NamedTextColor.RED);
                return;
            }
            choiceToLock = choiceArg;
        } else if (entry.lockedChoice() != null && choiceArg != null && !choiceArg.isBlank()
                && !entry.lockedChoice().equals(choiceArg)) {
            say(player, "该回执已锁定档位「" + UnifiedRewardCatalog.choiceLabelZh(entry.lockedChoice()) + "」，不可更改选项。", NamedTextColor.RED);
            return;
        }

        DeliveryPlan plan = buildDeliveryPlan(entry, choiceToLock);
        if (plan.error() != null) {
            say(player, plan.error(), NamedTextColor.RED);
            return;
        }

        // 1. Inventory preflight (overflow-safe requiredSlots BEFORE allocating any ItemStack)
        // Only new season chapter pools use task bottles; legacy and compensation sources keep their original vanilla stacks.
        StagedInventory staged = stageInventory(player, plan, entry.sourceKind());
        if (staged.error() != null) {
            say(player, staged.error(), NamedTextColor.RED);
            return;
        }

        // 2. Durable reservation BEFORE touching player inventory (AVAILABLE -> IN_FLIGHT)
        boolean reserved;
        try {
            reserved = beginClaimDurable(entry, choiceToLock, staged.delivery());
        } catch (Exception ex) {
            enterFault("开始领取持久化异常(" + entry.sourceKind() + ":" + entry.receiptId() + ")", ex);
            say(player, "奖励记录持久化异常，状态待人工核对，请勿重复领取。", NamedTextColor.RED);
            return;
        }
        if (!reserved) {
            say(player, "回执状态已变化或锁定冲突，未发放任何物品。", NamedTextColor.RED);
            return;
        }

        // 3. Verify inventory snapshot unchanged before mutating
        ItemStack[] current;
        try {
            current = player.getInventory().getStorageContents();
        } catch (Exception ex) {
            abortBeforeInventoryMutation(player, entry, "无法读取背包，未发放任何物品。");
            return;
        }
        if (!Arrays.equals(current, staged.snapshot())) {
            abortBeforeInventoryMutation(player, entry, "背包在领取过程中发生变化，未发放任何物品，请重试。");
            return;
        }

        // 4. Mutate inventory + saveData(); any error leaves IN_FLIGHT for manual audited reconciliation
        try {
            player.getInventory().setStorageContents(staged.slots());
            player.saveData();
        } catch (Exception ex) {
            enterFault("背包发放或 saveData 异常，保持 IN_FLIGHT(" + entry.sourceKind() + ":" + entry.receiptId() + ")", ex);
            plugin.getLogger().severe("[P3-NativeReward] AUDIT IN_FLIGHT delivery uncertain: source=" + entry.sourceKind()
                    + " receiptId=" + entry.receiptId() + " choice=" + choiceToLock + " items=" + staged.delivery());
            say(player, "奖励发放过程中出现异常，已转入待人工核对状态(IN_FLIGHT)，请勿重复领取。", NamedTextColor.RED);
            return;
        }

        // 5. Durable commit (IN_FLIGHT -> DONE) + mandatory durable readback verification
        boolean reconciled;
        try {
            reconciled = reconcileDurable(entry, true);
        } catch (Exception ex) {
            enterFault("账本确认 DONE 异常，保持 IN_FLIGHT(" + entry.sourceKind() + ":" + entry.receiptId() + ")", ex);
            plugin.getLogger().severe("[P3-NativeReward] AUDIT IN_FLIGHT reconcile threw: source=" + entry.sourceKind()
                    + " receiptId=" + entry.receiptId() + " items=" + staged.delivery());
            say(player, "奖励已发放但账本确认异常，已转入待人工核对，请勿重复领取。", NamedTextColor.GOLD);
            return;
        }
        if (!reconciled) {
            enterFault("账本拒绝确认 DONE(" + entry.sourceKind() + ":" + entry.receiptId() + ")", null);
            say(player, "奖励已发放但账本确认失败，已转入待人工核对，请勿重复领取。", NamedTextColor.GOLD);
            return;
        }

        // 6. Verify durable readback before reporting success!
        Optional<UnifiedRewardEntry> readback = catalog.findEntry(entry.sourceKind(), entry.receiptId(), uid);
        if (readback.isEmpty() || readback.get().effectiveStatus() != ReceiptStatus.DONE) {
            enterFault("账本回读未确认 DONE(" + entry.sourceKind() + ":" + entry.receiptId() + ")", null);
            say(player, "奖励已发放但回读校验异常，请联系管理员核对，请勿重复领取。", NamedTextColor.GOLD);
            return;
        }

        plugin.getLogger().info("[P3-NativeReward] AUDIT DELIVERED: source=" + entry.sourceKind()
                + " receiptId=" + entry.receiptId() + " token=" + entry.shortToken()
                + " choice=" + (choiceToLock == null ? "-" : choiceToLock)
                + " items=" + staged.delivery());

        player.sendMessage(Component.text("[荒原奖励] ", NamedTextColor.GOLD)
                .append(Component.text("已领取「" + entry.displayTitle() + "」：", NamedTextColor.GREEN))
                .append(itemsComponent(staged.delivery())));
    }

    private void abortBeforeInventoryMutation(Player player, UnifiedRewardEntry entry, String message) {
        try {
            boolean ok = reconcileDurable(entry, false);
            if (!ok) {
                enterFault("未发放前取消预留失败(" + entry.sourceKind() + ":" + entry.receiptId() + ")", null);
                say(player, message + " 但回执回滚失败，请联系管理员核对。", NamedTextColor.RED);
                return;
            }
            say(player, message, NamedTextColor.RED);
        } catch (Exception ex) {
            enterFault("未发放前取消预留异常(" + entry.sourceKind() + ":" + entry.receiptId() + ")", ex);
            say(player, message + " 但回执回滚异常，请联系管理员核对。", NamedTextColor.RED);
        }
    }

    // ------------------------------------------------------------------ Console-only audited reconciliation

    public List<String> handleConsolePending() {
        List<UnifiedRewardEntry> pending = catalog.allInFlightEntries();
        List<String> lines = new ArrayList<>();
        lines.add("[P3-NativeReward] IN_FLIGHT pending count=" + pending.size()
                + " fault=" + (fault == null ? "NONE" : fault));
        for (UnifiedRewardEntry e : pending) {
            lines.add("  source=" + e.sourceKind() + " receiptId=" + e.receiptId()
                    + " token=" + e.shortToken() + " player=" + e.player()
                    + " lockedChoice=" + (e.lockedChoice() == null ? "-" : e.lockedChoice()));
        }
        return List.copyOf(lines);
    }

    public List<String> handleConsoleReconcile(String[] args) {
        // wq season reconcile <sourceKind> <receiptId> <playerUuid> <delivered|not-delivered>
        if (!mutationsAuthorized) {
            return List.of("[P3-NativeReward] 当前未开启奖励写入授权，拒绝执行对账写入。");
        }
        if (args == null || args.length != 6) {
            return List.of("[P3-NativeReward] 用法：wq season reconcile <SEASON_CHAPTER|MIGRATION_COMPENSATION|REVISION_COMPENSATION|OPTIONAL_BOUNTY|LEGACY_CAMPAIGN|LEGACY_P2A> <receiptId> <playerUuid> <delivered|not-delivered>");
        }
        RewardSourceKind kind;
        UUID playerUuid;
        boolean delivered;
        try {
            kind = RewardSourceKind.valueOf(args[2].toUpperCase(Locale.ROOT));
            playerUuid = UUID.fromString(args[4]);
            if ("delivered".equalsIgnoreCase(args[5])) delivered = true;
            else if ("not-delivered".equalsIgnoreCase(args[5])) delivered = false;
            else return List.of("[P3-NativeReward] 第6参数必须为 delivered 或 not-delivered。");
        } catch (IllegalArgumentException ex) {
            return List.of("[P3-NativeReward] 参数格式无效：" + ex.getMessage());
        }
        if (!actorPolicy.allowsPlayerAction(playerUuid, false)) {
            return List.of("[P3-NativeReward] 当前账号不符合对账身份策略，已拒绝对账写入。");
        }

        String receiptId = args[3];
        Optional<UnifiedRewardEntry> opt = catalog.findEntry(kind, receiptId, playerUuid);
        if (opt.isEmpty() || opt.get().effectiveStatus() != ReceiptStatus.IN_FLIGHT) {
            return List.of("[P3-NativeReward] 未找到处于 IN_FLIGHT 状态的对应回执，未执行写入。");
        }
        UnifiedRewardEntry entry = opt.get();
        try {
            boolean ok = reconcileDurable(entry, delivered);
            if (!ok) {
                return List.of("[P3-NativeReward] 账本拒绝执行对账（状态未变化）。");
            }
            Optional<UnifiedRewardEntry> after = catalog.findEntry(kind, receiptId, playerUuid);
            ReceiptStatus expected = delivered ? ReceiptStatus.DONE : ReceiptStatus.AVAILABLE;
            if (after.isEmpty() || after.get().effectiveStatus() != expected) {
                return List.of("[P3-NativeReward] 对账回读校验失败，请检查账本文件！");
            }
            plugin.getLogger().info("[P3-NativeReward] AUDIT CONSOLE_RECONCILE: source=" + kind
                    + " receiptId=" + receiptId + " delivered=" + delivered + " newStatus=" + expected);
            return List.of("[P3-NativeReward] 对账完成：source=" + kind + " receiptId=" + receiptId + " newStatus=" + expected);
        } catch (Exception ex) {
            enterFault("控制台对账写入异常", ex);
            return List.of("[P3-NativeReward] 对账写入异常：" + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ Pure-Java delivery planning & overflow-safe slot math

    /** Exact match to P2ARewardService.safeText(s, max). */
    public static String safeText(String s, int max) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < max; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f && c != '§') sb.append(c);
        }
        return sb.toString().trim();
    }

    /**
     * Separates plain items from memorial-choice banner items exactly matching P2ARewardService.stage():
     * - Base materials (even if they include *_BANNER) ALWAYS stay in `plain`.
     * - ONLY *_BANNER items inside the chosen `memorial` option of LEGACY_P2A go into `memorialBanners`,
     *   using frozen UTF-8 option name (safeText(..., 32), fallback "纪念旗帜") and chapter memorial lore.
     * - If exact separation cannot be verified for a LEGACY_P2A memorial choice, fails closed (never guesses).
     */
    public static DeliveryPlan buildDeliveryPlan(UnifiedRewardEntry entry, String choiceToLock) {
        Objects.requireNonNull(entry, "entry");
        TreeMap<String, Integer> plain = new TreeMap<>();
        TreeMap<String, Integer> banners = new TreeMap<>();
        TreeMap<String, Integer> total = new TreeMap<>();

        try {
            if (entry.sourceKind() == RewardSourceKind.LEGACY_P2A && choiceToLock != null && !choiceToLock.isBlank()) {
                Map<String, Integer> optItems = entry.allChoiceOptions().get(choiceToLock);
                if (optItems == null) {
                    return new DeliveryPlan(Map.of(), Map.of(), null, 0, Map.of(),
                            "旧 P2A 选项定义缺失，无法安全还原物品元数据（已禁发该源，不猜测）。");
                }
                for (var e : entry.baseItems().entrySet()) {
                    addValidatedQty(plain, e.getKey(), e.getValue());
                    addValidatedQty(total, e.getKey(), e.getValue());
                }
                boolean isMemorial = "memorial".equals(choiceToLock);
                for (var e : optItems.entrySet()) {
                    if (isMemorial && e.getKey().endsWith("_BANNER")) {
                        addValidatedQty(banners, e.getKey(), e.getValue());
                    } else {
                        addValidatedQty(plain, e.getKey(), e.getValue());
                    }
                    addValidatedQty(total, e.getKey(), e.getValue());
                }
                // Cross-check against locked exactItems if already locked
                if (entry.resolution() == EntryResolution.RESOLVED_EXACT && !total.equals(entry.exactItems())) {
                    return new DeliveryPlan(Map.of(), Map.of(), null, 0, Map.of(),
                            "旧 P2A 基底与选项合并结果与锁定交付清单不一致（已禁发，不猜测）。");
                }
                String displayName = null;
                int ch = 0;
                if (isMemorial && !banners.isEmpty()) {
                    String rawName = entry.choiceNames().get("memorial");
                    String cleaned = safeText(rawName, 32);
                    displayName = cleaned.isBlank() ? "纪念旗帜" : cleaned;
                    ch = parseP2aChapter(entry.receiptId());
                    if (ch < 1 || ch > 16) {
                        return new DeliveryPlan(Map.of(), Map.of(), null, 0, Map.of(),
                                "旧 P2A 纪念旗帜章节号无效，已禁发该源。");
                    }
                }
                if (total.isEmpty()) {
                    return new DeliveryPlan(Map.of(), Map.of(), null, 0, Map.of(), "该回执没有可发放的物品。");
                }
                return new DeliveryPlan(
                        Collections.unmodifiableMap(plain),
                        Collections.unmodifiableMap(banners),
                        displayName, ch,
                        Collections.unmodifiableMap(total),
                        null);
            }

            // All other sources (SEASON_CHAPTER, MIGRATION_COMPENSATION, LEGACY_CAMPAIGN, or tier=NONE P2A)
            for (var e : entry.exactItems().entrySet()) {
                addValidatedQty(plain, e.getKey(), e.getValue());
                addValidatedQty(total, e.getKey(), e.getValue());
            }
            if (total.isEmpty()) {
                return new DeliveryPlan(Map.of(), Map.of(), null, 0, Map.of(), "该回执没有可发放的物品。");
            }
            return new DeliveryPlan(
                    Collections.unmodifiableMap(plain),
                    Map.of(), null, 0,
                    Collections.unmodifiableMap(total),
                    null);
        } catch (IllegalArgumentException | ArithmeticException ex) {
            return new DeliveryPlan(Map.of(), Map.of(), null, 0, Map.of(), "奖励数量或键无效：" + ex.getMessage());
        }
    }

    private static void addValidatedQty(Map<String, Integer> map, String key, Integer qtyObj) {
        if (key == null || qtyObj == null || qtyObj <= 0 || qtyObj > MAX_ITEM_QUANTITY) {
            throw new IllegalArgumentException("无效数量 " + key + "×" + qtyObj);
        }
        int sum = Math.addExact(map.getOrDefault(key, 0), qtyObj);
        if (sum > MAX_ITEM_QUANTITY) {
            throw new ArithmeticException("数量超限 " + key);
        }
        map.put(key, sum);
    }

    /**
     * Overflow-safe pre-calculation of total inventory slots required across plain & memorial banner groups.
     * MUST run BEFORE allocating any ItemStack so oversized deliveries are rejected with O(distinct keys) cost.
     */
    public static long computeRequiredSlots(
            Map<String, Integer> plain,
            Map<String, Integer> banners,
            java.util.function.ToIntFunction<String> maxStackResolver) {
        long required = 0L;
        for (Map<String, Integer> group : List.of(plain, banners)) {
            for (var e : group.entrySet()) {
                int qty = e.getValue() == null ? 0 : e.getValue();
                if (qty <= 0 || qty > MAX_ITEM_QUANTITY) {
                    throw new IllegalArgumentException("invalid quantity: " + e.getKey() + "x" + qty);
                }
                int max = Math.max(1, maxStackResolver.applyAsInt(e.getKey()));
                long stacksForEntry = ((long) qty + max - 1L) / max;
                required = Math.addExact(required, stacksForEntry);
            }
        }
        return required;
    }

    // ------------------------------------------------------------------ Inventory staging & helpers

    private static StagedInventory stageInventory(Player player, DeliveryPlan plan, RewardSourceKind sourceKind) {
        boolean taskBottles=sourceKind==RewardSourceKind.SEASON_CHAPTER;
        boolean revision=sourceKind==RewardSourceKind.REVISION_COMPENSATION||sourceKind==RewardSourceKind.OPTIONAL_BOUNTY;
        if (plan.error() != null) {
            return new StagedInventory(null, null, null, plan.error());
        }
        // 1. Validate every material key FIRST (zero ItemStack allocation yet)
        for (String id : plan.total().keySet()) {
            if (!(revision&&ApprovedRewardRevision.RESEARCH_BOTTLE.equals(id))&&!isValidNativeMaterial(id)) {
                return new StagedInventory(null, null, null, "回执包含未映射物品键（已拒绝部分发放）：" + id);
            }
        }

        // 2. Read inventory & compute overflow-safe requiredSlots BEFORE creating any ItemStack!
        ItemStack[] original = player.getInventory().getStorageContents();
        if (original == null || original.length == 0) {
            return new StagedInventory(null, null, null, "无法读取玩家背包，无法领取。");
        }
        int emptySlots = 0;
        for (ItemStack slot : original) {
            if (slot == null || slot.getType().isAir()) emptySlots++;
        }
        long requiredSlots;
        try {
            requiredSlots = computeRequiredSlots(
                    plan.plain(), plan.memorialBanners(),
                    id -> Math.max(1, (revision&&ApprovedRewardRevision.RESEARCH_BOTTLE.equals(id)?Material.EXPERIENCE_BOTTLE:Material.valueOf(id)).getMaxStackSize()));
        } catch (RuntimeException ex) {
            return new StagedInventory(null, null, null, "计算背包格数失败：" + ex.getMessage());
        }
        if (requiredSlots > original.length || requiredSlots > emptySlots) {
            return new StagedInventory(null, null, null,
                    "背包空位不足：需要 " + requiredSlots + " 个完整空格（当前空位 " + emptySlots + "，不丢地、不部分发放），请整理背包后重试。");
        }

        // 3. Only AFTER passing capacity check, allocate ItemStacks (bounded by <= original.length!)
        List<ItemStack> stacks = new ArrayList<>((int) requiredSlots);
        try {
            for (var e : plan.plain().entrySet()) {
                boolean explicitResearch=revision&&ApprovedRewardRevision.RESEARCH_BOTTLE.equals(e.getKey());
                splitIntoStacks(stacks, explicitResearch?Material.EXPERIENCE_BOTTLE:Material.valueOf(e.getKey()),
                        e.getValue(), null, 0, taskBottles||explicitResearch);
            }
            for (var e : plan.memorialBanners().entrySet()) {
                splitIntoStacks(stacks, Material.valueOf(e.getKey()), e.getValue(),
                        plan.memorialDisplayName(), plan.memorialChapter(), taskBottles);
            }
        } catch (RuntimeException ex) {
            return new StagedInventory(null, null, null, "构建物品堆失败：" + ex.getMessage());
        }

        ItemStack[] snapshot = cloneArray(original);
        ItemStack[] slots = cloneArray(original);
        int next = 0;
        for (ItemStack s : stacks) {
            while (next < slots.length && slots[next] != null && !slots[next].getType().isAir()) {
                next++;
            }
            if (next >= slots.length) {
                return new StagedInventory(null, null, null,
                        "背包空位不足：需要至少 " + stacks.size() + " 个完整空格，请整理背包后重试。");
            }
            slots[next] = s;
            next++;
        }
        return new StagedInventory(snapshot, slots, plan.total(), null);
    }

    private static void splitIntoStacks(List<ItemStack> out, Material m, int quantity, String memorialName, int chapter, boolean taskBottles) {
        int max = Math.max(1, m.getMaxStackSize());
        int remaining = quantity;
        while (remaining > 0) {
            int n = Math.min(remaining, max);
            // Same Material and max stack size, so slot preflight/settlement maps stay unchanged; only stack metadata is task-specific.
            ItemStack stack = taskBottles && m == Material.EXPERIENCE_BOTTLE
                    ? TaskExperienceBottle.research(n)
                    : new ItemStack(m, n);
            if (memorialName != null && m != Material.EXPERIENCE_BOTTLE) {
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

    private static ItemStack[] cloneArray(ItemStack[] src) {
        ItemStack[] out = new ItemStack[src.length];
        for (int i = 0; i < src.length; i++) {
            out[i] = src[i] == null ? null : src[i].clone();
        }
        return out;
    }

    private boolean beginClaimDurable(UnifiedRewardEntry entry, String choiceId, Map<String, Integer> delivery) {
        return switch (entry.sourceKind()) {
            case SEASON_CHAPTER -> {
                int ch = Integer.parseInt(entry.receiptId().substring(1));
                yield facade.seasonLedger().orElseThrow().beginClaim(ch, entry.player());
            }
            case OPTIONAL_BOUNTY -> facade.seasonLedger().orElseThrow().beginOptionalBounty(Integer.parseInt(entry.receiptId().substring(8)),entry.player());
            case MIGRATION_COMPENSATION ->
                    facade.compensationLedger().orElseThrow().beginClaim(entry.player());
            case REVISION_COMPENSATION ->
                    facade.revisionCompensationLedger(entry.receiptId(),entry.player()).beginClaim(entry.player());
            case LEGACY_CAMPAIGN, LEGACY_P2A ->
                    facade.legacyClaimOverlay().orElseThrow().beginClaim(
                            entry.sourceKind(), entry.receiptId(), entry.player(), entry.originalStatus(), choiceId, delivery);
        };
    }

    private boolean reconcileDurable(UnifiedRewardEntry entry, boolean delivered) {
        return switch (entry.sourceKind()) {
            case SEASON_CHAPTER -> {
                int ch = Integer.parseInt(entry.receiptId().substring(1));
                yield facade.seasonLedger().orElseThrow().reconcileInFlight(ch, entry.player(), delivered);
            }
            case OPTIONAL_BOUNTY -> facade.seasonLedger().orElseThrow().reconcileOptionalBounty(Integer.parseInt(entry.receiptId().substring(8)),entry.player(),delivered);
            case MIGRATION_COMPENSATION ->
                    facade.compensationLedger().orElseThrow().reconcileInFlight(entry.player(), delivered);
            case REVISION_COMPENSATION ->
                    facade.revisionCompensationLedger(entry.receiptId(),entry.player()).reconcileInFlight(entry.player(), delivered);
            case LEGACY_CAMPAIGN, LEGACY_P2A ->
                    facade.legacyClaimOverlay().orElseThrow().reconcileInFlight(
                            entry.sourceKind(), entry.receiptId(), entry.player(), delivered);
        };
    }

    private static int parseP2aChapter(String receiptId) {
        if (receiptId != null && receiptId.startsWith("p2a_c")) {
            try { return Integer.parseInt(receiptId.substring(5)); } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    private void enterFault(String reason, Throwable t) {
        if (fault == null) {
            fault = reason;
            if (t != null) plugin.getLogger().log(Level.SEVERE, "[P3-NativeReward] " + reason, t);
            else plugin.getLogger().severe("[P3-NativeReward] " + reason);
        }
    }

    public static Component itemsComponent(Map<String, Integer> counts) {
        if (counts == null || counts.isEmpty()) {
            return Component.text("无", NamedTextColor.GRAY);
        }
        Component out = Component.empty();
        boolean first = true;
        for (Map.Entry<String, Integer> e : new TreeMap<>(counts).entrySet()) {
            if (!first) out = out.append(Component.text("、", NamedTextColor.GRAY));
            first = false;
            Component name;
            try {
                name = ApprovedRewardRevision.RESEARCH_BOTTLE.equals(e.getKey())
                        ? Component.text("研究经验瓶（21点）")
                        : Component.translatable(Material.valueOf(e.getKey()).translationKey());
            } catch (IllegalArgumentException ex) {
                name = Component.text(e.getKey());
            }
            out = out.append(name.color(NamedTextColor.WHITE)
                    .append(Component.text("×" + e.getValue(), NamedTextColor.GRAY)));
        }
        return out;
    }

    private static void say(CommandSender s, String text, NamedTextColor color) {
        s.sendMessage(Component.text("[荒原奖励] ", NamedTextColor.GOLD).append(Component.text(text, color)));
    }
}
