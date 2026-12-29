package io.wasteland.progression;

import io.wasteland.progression.MenuPolicy.*;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;

/**
 * Orchestrates /menu command handling, multi-page CampaignMenu navigation,
 * strict click/drag anti-theft guards, whitelisted command/URL dispatch,
 * permission-respecting tech guide opening, manual refresh throttling,
 * and strict fault separation:
 * - Campaign business transaction failures delegate to WastelandProgression.problem() fault isolation.
 * - Pure UI or external plugin failures degrade locally without pausing world progression.
 */
final class HandbookController {
    interface Gateway {
        HandbookSnapshot collect(Player p, boolean forceRefresh);
        default String displayPlayer(String uuid,String raw){return raw;}
        boolean campaignDonate(Player p, String goalKey, int amount);
        boolean campaignReport(Player p, String goalKey);
        boolean campaignClaim(Player p, String receiptId);
        boolean campaignAdvance(Player p);
        void campaignHistoryText(Player p, int eraZeroBased);
        void activityDonate(Player p, String cycleKey, String goalId, int amount);
        void activityReport(Player p, String cycleKey, String goalId);
        void activityClaim(Player p, String cycleKey);
        default boolean regionDonate(Player p, String regionId, String goalKey, int amount) { return true; }
        default boolean regionReport(Player p, String regionId, String goalKey) { return true; }
        default boolean regionClaim(Player p, String regionId, String receiptKey) { return true; }
        default boolean regionDailySupply(Player p, String regionId) { return true; }
        default boolean regionReplay(Player p, String regionId) { return true; }
        default void regionHonorsText(Player p, String regionId) {}
        boolean openOwnedTechBook(Player p);
        boolean isQuestsEnabled();
        Optional<String> lookupLoadedQuestName(String questId);
        default boolean showQuestObjectives(Player p, String questId) { return false; }
        default boolean hasCommandPermission(Player p, AllowedCommand cmd) {
            return cmd.permission() == null || p.hasPermission(cmd.permission());
        }
        void scheduleNextTick(Runnable task);
    }

    private final CampaignLedger ledger;
    private final Logger logger;
    private final Gateway gateway;
    private final CampaignMenu.UiBackend ui;
    private final LongSupplier clockMillis;
    private final Map<UUID, Long> lastManualRefresh = new HashMap<>();

    HandbookController(CampaignLedger ledger, Logger logger, Gateway gateway) {
        this(ledger, logger, gateway, CampaignMenu.UiBackend.BUKKIT, System::currentTimeMillis);
    }

    HandbookController(CampaignLedger ledger, Logger logger, Gateway gateway, CampaignMenu.UiBackend ui) {
        this(ledger, logger, gateway, ui, System::currentTimeMillis);
    }

    HandbookController(CampaignLedger ledger, Logger logger, Gateway gateway, CampaignMenu.UiBackend ui, LongSupplier clockMillis) {
        this.ledger = Objects.requireNonNull(ledger);
        this.logger = Objects.requireNonNull(logger);
        this.gateway = Objects.requireNonNull(gateway);
        this.ui = Objects.requireNonNull(ui);
        this.clockMillis = Objects.requireNonNull(clockMillis);
    }

    void onPlayerQuit(UUID playerId) {
        if (playerId != null) lastManualRefresh.remove(playerId);
    }

    boolean handleMenuCommand(CommandSender s, String[] args) {
        if (!s.hasPermission(MenuPolicy.PERM_MENU)) {
            s.sendMessage("§c你没有权限使用幸存者手册。");
            return true;
        }
        if (!(s instanceof Player p)) {
            s.sendMessage("§e/menu 供玩家打开幸存者手册；控制台请使用 worldquest status。");
            return true;
        }
        var target = MenuPolicy.parseSubcommand(args.length == 0 ? "" : args[0]);
        if (target.isEmpty()) {
            p.sendMessage("§e用法：/menu [tasks|world|regions|activities|honors|claim|notices|tools]");
            return true;
        }
        openMenu(p, target.get(), 0, "", false);
        return true;
    }

    List<String> tabCompleteMenu(CommandSender s, String[] args) {
        if (!s.hasPermission(MenuPolicy.PERM_MENU) || args.length != 1) return List.of();
        return MenuPolicy.menuTabCompletions(args[0]);
    }

    void openLegacyPage(Player p, String legacyPage, int chapter) {
        Page target = switch (legacyPage) {
            case "world" -> Page.WORLD;
            case "chapter" -> Page.CHAPTER;
            case "claim" -> Page.CLAIM;
            case "history" -> Page.HONORS;
            default -> Page.HOME;
        };
        openMenu(p, target, chapter, "", false);
    }

    void openMenu(Player p, Page page, int chapter, String activityKey, boolean forceRefresh) {
        openMenu(p, page, chapter, activityKey, "", forceRefresh);
    }

    void openRegionDetail(Player p, String regionId) {
        openMenu(p, Page.REGION_DETAIL, 0, "", regionId, false);
    }

    void openMenu(Player p, Page page, int chapter, String activityKey, String regionId, boolean forceRefresh) {
        if (!p.hasPermission(MenuPolicy.PERM_MENU)) {
            p.sendMessage("§c你没有权限使用幸存者手册。");
            return;
        }
        try {
            if (page == Page.CHAPTER && (chapter < 1 || chapter > ledger.plan.chapters.size())) {
                page = Page.WORLD;
            }
            HandbookSnapshot snap = gateway.collect(p, forceRefresh);
            p.openInventory(new CampaignMenu(p, ledger, snap, page, chapter, activityKey, regionId, ui, gateway::displayPlayer).getInventory());
        } catch (RuntimeException | LinkageError ex) {
            logger.log(Level.WARNING, "Could not open handbook page " + page, ex);
            p.sendMessage("§e幸存者手册暂不可用，可先使用 /wq 或 /quests。");
        }
    }

    void onInventoryClick(InventoryClickEvent e) {
        Object holder = e.getView().getTopInventory().getHolder();
        if (!(holder instanceof CampaignMenu m)) return;

        boolean isPlayer = e.getWhoClicked() instanceof Player;
        Player p = isPlayer ? (Player) e.getWhoClicked() : null;
        boolean ownerMatches = p != null && m.owner.equals(p.getUniqueId());
        boolean leftOrRight = e.getClick() == ClickType.LEFT || e.getClick() == ClickType.RIGHT;
        MenuAction action = m.actions.get(e.getRawSlot());
        ClickDecision decision = MenuPolicy.evaluateClick(
                true, isPlayer, ownerMatches, m.busy, e.getRawSlot(), m.inventory.getSize(), leftOrRight, action != null);
        e.setCancelled(true);
        if (decision != ClickDecision.EXECUTE) return;
        if (!p.hasPermission(MenuPolicy.PERM_MENU)) {
            p.closeInventory();
            p.sendMessage("§c你没有权限使用幸存者手册。");
            return;
        }

        m.busy = true;
        boolean right = e.getClick() == ClickType.RIGHT;
        gateway.scheduleNextTick(() -> {
            if (!p.isOnline() || p.getOpenInventory().getTopInventory().getHolder() != m) return;
            if (!p.hasPermission(MenuPolicy.PERM_MENU)) {
                p.closeInventory();
                p.sendMessage("§c你没有权限使用幸存者手册。");
                return;
            }
            try {
                executeAction(p, m, action, right);
            } catch (RuntimeException | LinkageError ex) {
                logger.log(Level.WARNING, "Handbook action error: " + action.kind(), ex);
                p.sendMessage("§e该按钮暂时不可用，不影响世界进度。");
            } finally {
                if (p.isOnline() && p.getOpenInventory().getTopInventory().getHolder() == m) {
                    m.busy = false;
                }
            }
        });
    }

    void onInventoryDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof CampaignMenu) {
            e.setCancelled(true);
        }
    }

    private Component backToMenuBtn() {
        return Component.text(" [返回手册]").clickEvent(ClickEvent.runCommand("/menu"));
    }

    private void sendTechFallbackHint(Player p, String reason, HandbookSnapshot.TechSummary t) {
        Component msg = Component.text("§e【科技工坊】§f" + reason + " 请右键使用随身科技书或执行 /sf guide");
        if (t != null && t.hasSfzhSearch()) {
            msg = msg.append(Component.text("  [中文搜索 /sfzh ]").clickEvent(ClickEvent.suggestCommand("/sfzh ")));
        }
        if (t == null || t.hasSearchPerm()) {
            msg = msg.append(Component.text("  [搜索 /sf search ]").clickEvent(ClickEvent.suggestCommand("/sf search ")));
        }
        msg = msg.append(Component.text("  [网页科技索引]").clickEvent(ClickEvent.openUrl(AllowedUrl.TECH.fullUrl())))
                .append(backToMenuBtn());
        p.sendMessage(msg);
    }

    private void handleTechGuide(Player p, boolean right) {
        p.closeInventory();
        HandbookSnapshot snap = gateway.collect(p, false);
        var t = snap.tech;
        TechOpenMode mode = MenuPolicy.decideTechOpen(
                t.slimefunEnabled(), t.worldEnabled(), t.jegPresent(), t.jegCompatible(),
                t.hasOpenGuidePerm(), t.hasSurvivalBook(), t.hasGuidePerm(), right);
        switch (mode) {
            case UNAVAILABLE -> sendTechFallbackHint(p, "当前世界暂不可用科技指南。", t);
            case OPEN_VIA_PERMISSION -> gateway.scheduleNextTick(() -> {
                if (!p.isOnline()) return;
                try {
                    if (!p.performCommand(AllowedCommand.SF_OPEN_GUIDE.literal())) {
                        sendTechFallbackHint(p, "科技指南未能打开。", t);
                    }
                } catch (RuntimeException | LinkageError ex) {
                    logger.log(Level.WARNING, "sf open_guide failed", ex);
                    sendTechFallbackHint(p, "科技指南暂不可用。", t);
                }
            });
            case OPEN_WITH_OWNED_BOOK -> gateway.scheduleNextTick(() -> {
                if (!p.isOnline()) return;
                if (!gateway.openOwnedTechBook(p)) {
                    sendTechFallbackHint(p, "无法可靠适配科技指南界面，已退回原生指引。", t);
                }
            });
            case GIVE_BOOK_VIA_CMD -> {
                if (p.getInventory().firstEmpty() < 0) {
                    sendTechFallbackHint(p, "背包已满，请先留出 1 格空位再领取科技指南。", t);
                    return;
                }
                gateway.scheduleNextTick(() -> {
                    if (!p.isOnline()) return;
                    try {
                        if (p.performCommand(AllowedCommand.SF_GUIDE.literal())) {
                            p.sendMessage(Component.text("§a已通过 /sf guide 领取科技指南书；右键查阅，随身携带时也可从手册直接打开。")
                                    .append(backToMenuBtn()));
                        } else {
                            sendTechFallbackHint(p, "领取科技指南书失败。", t);
                        }
                    } catch (RuntimeException | LinkageError ex) {
                        logger.log(Level.WARNING, "sf guide failed", ex);
                        sendTechFallbackHint(p, "领取科技指南书暂不可用。", t);
                    }
                });
            }
            case FALLBACK_HINT -> {
                String why = (t.jegPresent() && !t.jegCompatible())
                        ? "当前 JEG 界面适配暂不可用，已退回原生指引。"
                        : "当前账号没有无书打开或领取科技指南的权限。";
                sendTechFallbackHint(p, why, t);
            }
        }
    }

    private void runWhitelistedCommand(Player p, AllowedCommand cmd) {
        if (!gateway.hasCommandPermission(p, cmd)) {
            p.closeInventory();
            p.sendMessage("§c你没有执行 /" + cmd.literal() + " 的权限。");
            return;
        }
        p.closeInventory();
        Runnable exec = () -> {
            if (!p.isOnline()) return;
            try {
                if (!p.performCommand(cmd.literal())) {
                    p.sendMessage("§e命令 /" + cmd.literal() + " 暂不可用。");
                }
            } catch (RuntimeException | LinkageError ex) {
                logger.log(Level.WARNING, "Whitelisted menu command failed: " + cmd.literal(), ex);
                p.sendMessage("§e该功能暂时不可用，请稍后重试。");
            }
        };
        if (cmd.opensExternalGui()) gateway.scheduleNextTick(exec);
        else exec.run();
    }

    private void executeAction(Player p, CampaignMenu m, MenuAction a, boolean right) {
        switch (a.kind()) {
            case OPEN_PAGE -> {
                Page target = Page.valueOf(a.arg());
                if (m.page == Page.HOME && target == Page.TASKS && right) {
                    runWhitelistedCommand(p, AllowedCommand.WQ_NEXT);
                    return;
                }
                if (m.page == Page.HOME && target == Page.HONORS && right) {
                    openMenu(p, Page.CLAIM, 0, "", false);
                    return;
                }
                openMenu(p, target, 0, "", false);
            }
            case OPEN_CHAPTER -> openMenu(p, Page.CHAPTER, Integer.parseInt(a.arg()), "", false);
            case OPEN_ACTIVITY -> {
                if (MenuPolicy.isValidToken(a.arg())) openMenu(p, Page.ACTIVITY_DETAIL, 0, a.arg(), "", false);
            }
            case OPEN_REGION -> {
                if (MenuPolicy.isValidToken(a.arg())) openMenu(p, Page.REGION_DETAIL, 0, "", a.arg(), false);
            }
            case BACK -> openMenu(p, MenuPolicy.parentOf(m.page), 0, "", "", false);
            case REFRESH -> {
                long nowMs = clockMillis.getAsLong();
                long waitMs = MenuPolicy.refreshWaitMillis(lastManualRefresh.getOrDefault(p.getUniqueId(), Long.MIN_VALUE), nowMs);
                if (waitMs > 0L) {
                    long sec = Math.max(1L, (waitMs + 999L) / 1000L);
                    p.sendMessage("§7刷新过于频繁，请 " + sec + " 秒后再试。");
                    return;
                }
                lastManualRefresh.put(p.getUniqueId(), nowMs);
                openMenu(p, m.page, m.chapter, m.activityKey, m.regionId, true);
            }
            case CLOSE -> p.closeInventory();
            case CAMPAIGN_DONATE -> {
                boolean ok = true;
                if (m.era == ledger.era()) ok = gateway.campaignDonate(p, a.arg(), right ? Integer.MAX_VALUE : 16);
                if (ok) openMenu(p, Page.CHAPTER, m.chapter, "", false);
            }
            case CAMPAIGN_REPORT -> {
                boolean ok = true;
                if (m.era == ledger.era()) ok = gateway.campaignReport(p, a.arg());
                if (ok) openMenu(p, Page.CHAPTER, m.chapter, "", false);
            }
            case CAMPAIGN_CLAIM -> {
                boolean ok = gateway.campaignClaim(p, a.arg());
                if (ok) openMenu(p, m.page == Page.CHAPTER ? Page.CHAPTER : Page.CLAIM, m.chapter, "", false);
            }
            case CAMPAIGN_ADVANCE -> {
                p.closeInventory();
                gateway.campaignAdvance(p);
            }
            case CAMPAIGN_HISTORY_TEXT -> {
                p.closeInventory();
                gateway.campaignHistoryText(p, Integer.parseInt(a.arg()) - 1);
            }
            case ACTIVITY_DONATE -> {
                String[] parts = a.arg().split("\\|", 2);
                if (parts.length == 2) gateway.activityDonate(p, parts[0], parts[1], right ? Integer.MAX_VALUE : 4);
                openMenu(p, Page.ACTIVITY_DETAIL, 0, parts.length > 0 ? parts[0] : m.activityKey, false);
            }
            case ACTIVITY_REPORT -> {
                String[] parts = a.arg().split("\\|", 2);
                if (parts.length == 2) gateway.activityReport(p, parts[0], parts[1]);
                openMenu(p, Page.ACTIVITY_DETAIL, 0, parts.length > 0 ? parts[0] : m.activityKey, false);
            }
            case ACTIVITY_CLAIM -> {
                gateway.activityClaim(p, a.arg());
                openMenu(p, m.page == Page.CLAIM ? Page.CLAIM : Page.ACTIVITY_DETAIL, 0, a.arg(), "", false);
            }
            case REGION_DONATE -> {
                String[] parts = a.arg().split("\\|", 2);
                boolean ok = parts.length == 2 && gateway.regionDonate(p, parts[0], parts[1], right ? Integer.MAX_VALUE : 16);
                if (ok) openMenu(p, Page.REGION_DETAIL, 0, "", parts[0], false);
                else p.closeInventory();
            }
            case REGION_REPORT -> {
                String[] parts = a.arg().split("\\|", 2);
                if (parts.length == 2) gateway.regionReport(p, parts[0], parts[1]);
                openMenu(p, Page.REGION_DETAIL, 0, "", parts.length > 0 ? parts[0] : m.regionId, false);
            }
            case REGION_CLAIM -> {
                String[] parts = a.arg().split("\\|", 2);
                boolean ok = parts.length == 2 && gateway.regionClaim(p, parts[0], parts[1]);
                if (ok) openMenu(p, m.page == Page.CLAIM ? Page.CLAIM : Page.REGION_DETAIL, 0, "", parts[0], false);
                else p.closeInventory();
            }
            case REGION_SUPPLY -> {
                boolean ok = gateway.regionDailySupply(p, a.arg());
                if (ok) openMenu(p, Page.REGION_DETAIL, 0, "", a.arg(), false);
                else p.closeInventory();
            }
            case REGION_REPLAY -> {
                p.closeInventory();
                gateway.regionReplay(p, a.arg());
            }
            case REGION_HONORS -> {
                p.closeInventory();
                gateway.regionHonorsText(p, a.arg());
            }
            case TECH_GUIDE -> handleTechGuide(p, right);
            case WHITELIST_CMD -> {
                var opt = AllowedCommand.resolve(a.arg());
                if (opt.isEmpty()) {
                    p.sendMessage("§e不支持的操作。");
                    return;
                }
                AllowedCommand cmd = opt.get();
                if (cmd == AllowedCommand.AIRDROP_STATUS && right) cmd = AllowedCommand.AIRDROP_COMPASS;
                else if (cmd == AllowedCommand.CLAIM_MENU && right && gateway.hasCommandPermission(p, AllowedCommand.CLAIM_INFO)) cmd = AllowedCommand.CLAIM_INFO;
                runWhitelistedCommand(p, cmd);
            }
            case WHITELIST_URL -> {
                var opt = AllowedUrl.resolve(a.arg());
                if (opt.isEmpty()) return;
                AllowedUrl u = opt.get();
                p.closeInventory();
                p.sendMessage(Component.text("§b【网页资料】§f按 T 打开聊天，再点击： ")
                        .append(Component.text("[" + u.label() + " ↗]").clickEvent(ClickEvent.openUrl(u.fullUrl())))
                        .append(backToMenuBtn()));
            }
            case SUGGEST_QUEST -> {
                p.closeInventory();
                if (!gateway.isQuestsEnabled()) {
                    p.sendMessage("§e个人任务系统暂不可用。");
                    return;
                }
                if (!p.hasPermission("quests.take")) {
                    p.sendMessage("§c你没有接取个人任务的权限。");
                    return;
                }
                var optName = gateway.lookupLoadedQuestName(a.arg());
                if (optName.isEmpty() || !MenuPolicy.isSafeQuestName(optName.get())) {
                    p.sendMessage("§e未找到该任务，请使用 /quests list 查看。");
                    return;
                }
                String qName = optName.get();
                // Dispatch the exact name resolved from an actual loaded quest ID, as this player.
                // Quests owns eligibility checks and its native acceptance confirmation.
                if (!p.performCommand("quests take " + qName)) {
                    p.sendMessage("§e暂时无法接取任务，请使用 /quests list。");
                }
            }
            case QUEST_DETAIL -> {
                p.closeInventory();
                if (!p.hasPermission("quests.quest")) {
                    p.sendMessage("§c你没有查看任务详情的权限。");
                    return;
                }
                if (!MenuPolicy.isValidToken(a.arg()) || !gateway.showQuestObjectives(p, a.arg())) {
                    p.sendMessage("§e该任务已不在进行中，请重新打开手册。");
                }
            }
            case CHAT_FEEDBACK -> {
                p.closeInventory();
                p.sendMessage(Component.text("§e【公开反馈】§f提交后匿名公示，请勿填写私人信息或链接： ")
                        .append(Component.text("[填写 /feedback ]").clickEvent(ClickEvent.suggestCommand("/feedback ")))
                        .append(Component.text("  [反馈公示]").clickEvent(ClickEvent.openUrl(AllowedUrl.FEEDBACK.fullUrl())))
                        .append(backToMenuBtn()));
            }
            case CHAT_TPA -> {
                p.closeInventory();
                if (!p.hasPermission("tphandler.tpa")) {
                    p.sendMessage("§c你没有使用队友传送的权限。");
                    return;
                }
                Component msg = Component.text("§b【队友传送】§f同维度站稳 5 秒生效，冷却 180 秒： ")
                        .append(Component.text("[发起 /tpa ]").clickEvent(ClickEvent.suggestCommand("/tpa ")));
                if (p.hasPermission("tphandler.tpaccept")) {
                    msg = msg.append(Component.text("  [接受]").clickEvent(ClickEvent.runCommand("/tpaccept")));
                }
                if (p.hasPermission("tphandler.tpdeny")) {
                    msg = msg.append(Component.text("  [拒绝]").clickEvent(ClickEvent.runCommand("/tpdeny")));
                }
                p.sendMessage(msg.append(backToMenuBtn()));
            }
            case CHAT_TECH_SEARCH -> {
                p.closeInventory();
                HandbookSnapshot snap = gateway.collect(p, false);
                var t = snap.tech;
                if (!t.hasSfzhSearch() && !t.hasSearchPerm()) {
                    p.sendMessage("§c你没有使用科技搜索的权限。");
                    return;
                }
                Component msg = Component.text("§e【科技搜索】§f检索 Slimefun 物品：");
                if (t.hasSfzhSearch()) {
                    msg = msg.append(Component.text(" [中文搜索 /sfzh ]").clickEvent(ClickEvent.suggestCommand("/sfzh ")));
                }
                if (t.hasSearchPerm()) {
                    msg = msg.append(Component.text(" [搜索 /sf search ]").clickEvent(ClickEvent.suggestCommand("/sf search ")));
                }
                msg = msg.append(Component.text(" [网页科技索引]").clickEvent(ClickEvent.openUrl(AllowedUrl.TECH.fullUrl())))
                        .append(backToMenuBtn());
                p.sendMessage(msg);
            }
            case CHAT_WEB_HUB -> openMenu(p, Page.WEB, 0, "", false);
        }
    }
}
