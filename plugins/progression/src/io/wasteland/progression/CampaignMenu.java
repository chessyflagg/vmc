package io.wasteland.progression;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import io.wasteland.progression.MenuPolicy.*;

/**
 * Reused vanilla chest InventoryHolder for the unified Survivor Handbook (/menu & /wq).
 * Strictly read-only presentation backed by existing authoritative sources;
 * all click targets use fixed MenuPolicy.MenuAction records.
 */
final class CampaignMenu implements InventoryHolder {
    private static final DateTimeFormatter SHORT_TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(Expansion.ZONE);
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacySection();

    private static Component text(String legacy) {
        return LEGACY.deserialize(legacy).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }

    interface UiBackend {
        Inventory createInventory(InventoryHolder holder, int size, String title);
        void setSlot(Inventory inv, int slot, Material mat, String name, List<String> lore);

        UiBackend BUKKIT = new UiBackend() {
            @Override
            public Inventory createInventory(InventoryHolder holder, int size, String title) {
                return Bukkit.createInventory(holder, size, Component.text(title));
            }

            @Override
            public void setSlot(Inventory inv, int slot, Material mat, String name, List<String> lore) {
                ItemStack item = new ItemStack(mat);
                ItemMeta meta = item.getItemMeta();
                if (meta != null) {
                    meta.displayName(text(name));
                    if (lore != null && !lore.isEmpty()) {
                        meta.lore(lore.stream().map(CampaignMenu::text).toList());
                    }
                    item.setItemMeta(meta);
                }
                inv.setItem(slot, item);
            }
        };
    }

    final UUID owner;
    final int era;
    final int chapter;
    final Page page;
    final String activityKey;
    final String regionId;
    final Map<Integer, MenuAction> actions = new HashMap<>();
    final Inventory inventory;
    private final UiBackend ui;
    private final java.util.function.BiFunction<String,String,String> displayPlayer;
    boolean busy;

    CampaignMenu(Player p, CampaignLedger ledger, HandbookSnapshot snap, Page page, int selectedChapter, String selectedActivity) {
        this(p, ledger, snap, page, selectedChapter, selectedActivity, "", UiBackend.BUKKIT);
    }

    CampaignMenu(Player p, CampaignLedger ledger, HandbookSnapshot snap, Page page, int selectedChapter, String selectedActivity, UiBackend ui) {
        this(p, ledger, snap, page, selectedChapter, selectedActivity, "", ui);
    }

    CampaignMenu(Player p, CampaignLedger ledger, HandbookSnapshot snap, Page page, int selectedChapter, String selectedActivity, String selectedRegionId, UiBackend ui) {
        this(p,ledger,snap,page,selectedChapter,selectedActivity,selectedRegionId,ui,(uuid,raw)->raw);
    }
    CampaignMenu(Player p, CampaignLedger ledger, HandbookSnapshot snap, Page page, int selectedChapter, String selectedActivity, String selectedRegionId, UiBackend ui, java.util.function.BiFunction<String,String,String> displayPlayer) {
        this.displayPlayer=Objects.requireNonNull(displayPlayer);
        this.owner = p.getUniqueId();
        this.era = ledger.era();
        this.chapter = selectedChapter;
        this.page = page;
        this.activityKey = selectedActivity == null ? "" : selectedActivity;
        this.regionId = selectedRegionId == null ? "" : selectedRegionId;
        this.ui = Objects.requireNonNull(ui);

        int size = (page == Page.NOTICES) ? 36 : 54;
        this.inventory = ui.createInventory(this, size, titleFor(ledger, snap, page, selectedChapter, this.activityKey, this.regionId));
        fillBorder(size);

        switch (page) {
            case HOME -> buildHome(snap);
            case TASKS -> buildTasks(snap);
            case WORLD -> buildWorld(ledger, snap);
            case CHAPTER -> buildChapter(ledger, selectedChapter);
            case REGIONS -> buildRegions(snap);
            case REGION_DETAIL -> buildRegionDetail(snap, this.regionId);
            case ACTIVITIES -> buildActivities(snap);
            case ACTIVITY_DETAIL -> buildActivityDetail(snap, this.activityKey);
            case HONORS -> buildHonors(ledger, snap);
            case CLAIM -> buildClaim(ledger, snap);
            case NOTICES -> buildNotices(snap);
            case TOOLS -> buildTools(snap);
            case WEB -> buildWeb();
        }
    }

    private static String titleFor(CampaignLedger l, HandbookSnapshot snap, Page page, int chapter, String activityKey, String regionId) {
        return switch (page) {
            case HOME -> "幸存者手册";
            case TASKS -> "幸存者手册 · 任务与委托";
            case WORLD -> "世界复兴 · 战役地图";
            case CHAPTER -> "世界复兴 · " + l.plan.chapter(chapter).title();
            case REGIONS -> "区域复兴 · 总览";
            case REGION_DETAIL -> {
                String title = snap.regions.regions().stream()
                        .filter(r -> r.id().equals(regionId) && !r.hiddenUndiscovered())
                        .map(HandbookSnapshot.RegionCard::title).findFirst().orElse("区域详情");
                yield "区域 · " + (title.length() > 14 ? title.substring(0, 14) : title);
            }
            case ACTIVITIES -> "幸存者手册 · 情报与活动";
            case ACTIVITY_DETAIL -> {
                String title = snap.activities.stream().filter(a -> a.key().equals(activityKey)).map(Expansion.ActivityView::title).findFirst().orElse("活动详情");
                yield "活动 · " + (title.length() > 14 ? title.substring(0, 14) : title);
            }
            case HONORS -> "复兴纪念碑 · 荣誉册";
            case CLAIM -> "复兴补给 · 待领取";
            case NOTICES -> "幸存者手册 · 公告与维护";
            case TOOLS -> "幸存者手册 · 常用工具";
            case WEB -> "幸存者手册 · 网页资料";
        };
    }

    private void fillBorder(int size) {
        int rows = size / 9;
        for (int i = 0; i < size; i++) {
            int r = i / 9, c = i % 9;
            if (r == 0 || r == rows - 1 || c == 0 || c == 8) {
                ui.setSlot(inventory, i, Material.GRAY_STAINED_GLASS_PANE, " ", List.of());
            }
        }
    }

    private void buildHome(HandbookSnapshot snap) {
        var c = snap.campaign;
        List<String> headLore = new ArrayList<>();
        headLore.add("§f当前时代：" + WastelandProgression.eraName(c.era()));
        headLore.add("§7世界篇章：" + c.doneChapters() + "/" + c.totalChapters() + (c.active() ? "" : "（暂未启用或已暂停）"));
        if (!c.selectedTitle().isBlank()) headLore.add("§6佩戴称号：" + c.selectedTitle());
        if (!snap.intel.claimLocationLabel().isBlank()) headLore.add("§7所在位置：" + snap.intel.claimLocationLabel());
        if (snap.intel.infected()) headLore.add("§c感染提醒：剩余 " + formatSeconds(snap.intel.infectionRemainingSeconds()) + "，请尽快使用药品");
        if (snap.isOnboarding()) headLore.add("§a刚到营地？先点左侧「个人任务与委托」开始。");
        put(4, Material.COMPASS, "§6幸存者手册", headLore, null);
        put(8, Material.CLOCK, "§f刷新状态", List.of("§7重新读取当前任务、情报与公告", "§7手动刷新有 3 秒冷却节流"), MenuAction.refresh());

        Map<Integer, HomeEntry> layout = MenuPolicy.planHome(snap.featureFlags());
        for (var e : layout.entrySet()) {
            int slot = e.getKey();
            switch (e.getValue()) {
                case TASKS -> putHomeTasks(slot, snap);
                case WORLD -> putHomeWorld(slot, snap);
                case REGIONS -> putHomeRegions(slot, snap);
                case TECH -> putHomeTech(slot, snap);
                case ACTIVITIES -> putHomeActivities(slot, snap);
                case HONORS -> putHomeHonors(slot, snap);
                case NOTICES -> putHomeNotices(slot, snap);
                case TOOLS -> putHomeTools(slot, snap);
                case CLAIM -> putHomeClaim(slot, snap);
            }
        }

        put(45, Material.BARRIER, "§c关闭手册", List.of("§7随时输入 /menu 重新打开"), MenuAction.close());
        put(47, Material.MAP, "§b网页地图 ↗", List.of("§7查看已探索的地形和地标", "§e点击后按 T 打开聊天，再点击地图链接"), MenuAction.url(AllowedUrl.MAP));
        put(49, Material.BOOK, "§b网页资料 ↗", List.of("§7新手入门、任务图鉴、科技索引和命令速查", "§e点击选择要打开的资料"), MenuAction.openPage(Page.WEB));
        if (snap.tools.feedbackAvailable()) {
            put(50, Material.NAME_TAG, "§e公开反馈", List.of("§7提交问题或建议（匿名公示）", "§7也可直接使用 /feedback <内容>"), new MenuAction(ActionKind.CHAT_FEEDBACK, ""));
        }
    }

    private void putHomeTasks(int slot, HandbookSnapshot snap) {
        var q = snap.quests;
        List<String> lore = new ArrayList<>();
        if (snap.isOnboarding()) lore.add("§a新手推荐 · 先看这里");
        lore.add("§7进行中任务：" + q.activeQuests().size() + "/3");
        lore.add("§7今日委托：" + q.todayDailies().size() + " 项（北京时间刷新）");
        if (q.nextStory() != null) lore.add("§f建议下一步：" + q.nextStory().name());
        lore.add("§e左键打开任务页 · 右键运行 /wq next");
        put(slot, Material.WRITABLE_BOOK, snap.isOnboarding() ? "§a个人任务与委托（推荐）" : "§a个人任务与委托", lore, MenuAction.openPage(Page.TASKS));
    }

    private void putHomeWorld(int slot, HandbookSnapshot snap) {
        var c = snap.campaign;
        List<String> lore = new ArrayList<>();
        lore.add("§7全服共享四时代主线：" + c.doneChapters() + "/" + c.totalChapters() + " 章");
        if (!c.active() || c.paused()) lore.add("§e当前暂未启用或已暂停");
        else if (c.readyToAdvance()) lore.add("§a本时代目标已完成，可申请推进");
        else lore.add("§f查看开放篇章、提交物资与登记进度");
        lore.add("§e点击打开战役地图");
        put(slot, Material.FILLED_MAP, "§6世界复兴", lore, MenuAction.openPage(Page.WORLD));
    }

    private void putHomeRegions(int slot, HandbookSnapshot snap) {
        var rs = snap.regions;
        long discovered = rs.regions().stream().filter(r -> !"UNDISCOVERED".equals(r.stateCode())).count();
        long restored = rs.regions().stream().filter(r -> "RESTORED".equals(r.stateCode())).count();
        List<String> lore = new ArrayList<>();
        lore.add("§7永久区域探索与设施恢复（独立于四时代）");
        lore.add("§f已发现：" + discovered + "/" + rs.regions().size() + " · 已恢复：" + restored);
        if (rs.totalClaimable() > 0) lore.add("§a有 " + rs.totalClaimable() + " 项区域奖励可领取");
        lore.add("§e点击查看区域复兴总览");
        put(slot, Material.COPPER_BULB, "§6区域复兴", lore, MenuAction.openPage(Page.REGIONS));
    }

    private void putHomeTech(int slot, HandbookSnapshot snap) {
        var t = snap.tech;
        TechOpenMode mode = MenuPolicy.decideTechOpen(
                t.slimefunEnabled(), t.worldEnabled(), t.jegPresent(), t.jegCompatible(),
                t.hasOpenGuidePerm(), t.hasSurvivalBook(), t.hasGuidePerm(), false);
        List<String> lore = new ArrayList<>();
        if (t.jegPresent() && t.jegCompatible()) lore.add("§7Slimefun 科技指南（已接入 JEG 视图）");
        else if (t.jegPresent()) lore.add("§eJEG 适配暂不可用，将退回原生指引");
        else lore.add("§7Slimefun 科技指南");
        lore.add("§7遵循真实科技书、权限与研究解锁");
        switch (mode) {
            case OPEN_VIA_PERMISSION -> lore.add("§e左键打开科技指南 · 右键领取实体书");
            case OPEN_WITH_OWNED_BOOK -> lore.add("§e背包已带真实指南书：左键直接打开 · 右键补领");
            case GIVE_BOOK_VIA_CMD -> lore.add("§e点击通过 /sf guide 领取科技指南书");
            default -> lore.add("§7点击查看原生指南提示与网页索引");
        }
        if (t.hasSfzhSearch()) lore.add("§7支持在工具页使用 /sfzh 中文搜索");
        put(slot, Material.REDSTONE_LAMP, "§e科技工坊", lore, MenuAction.techGuide());
    }

    private void putHomeActivities(int slot, HandbookSnapshot snap) {
        List<String> lore = new ArrayList<>();
        if (snap.intel.xApocalypseAvailable()) {
            if (snap.intel.bloodMoonActive()) lore.add("§c血月正在进行中！");
            else if (!snap.intel.bloodMoonEnabled()) lore.add("§7血月：当前时代暂不自动触发");
            else if (snap.intel.daysUntilBloodMoon() >= 0) lore.add("§7下次血月：约 " + snap.intel.daysUntilBloodMoon() + " 游戏日");
        }
        if (snap.intel.airdropAvailable()) {
            lore.add(snap.intel.activeDropsCount() > 0 ? "§a活跃空投：" + snap.intel.activeDropsCount() + " 处" : "§7当前暂无活跃空投");
        }
        if (snap.expansionAvailable || !snap.activities.isEmpty()) {
            lore.add("§f进行中共享活动：" + snap.activities.size() + " 项");
        }
        lore.add("§e点击查看实时情报与活动详情");
        Material icon = snap.intel.bloodMoonActive() ? Material.SOUL_CAMPFIRE : Material.CAMPFIRE;
        put(slot, icon, "§b情报与活动", lore, MenuAction.openPage(Page.ACTIVITIES));
    }

    private void putHomeHonors(int slot, HandbookSnapshot snap) {
        int claimable = snap.totalClaimable();
        List<String> lore = new ArrayList<>();
        lore.add("§7查看时代推动者、贡献榜与荣誉称号");
        if (claimable > 0) lore.add("§a当前有 " + claimable + " 项待领补给");
        lore.add("§e左键荣誉册 · 右键待领补给");
        put(slot, Material.WHITE_BANNER, "§6荣誉与待领", lore, MenuAction.openPage(Page.HONORS));
    }

    private void putHomeNotices(int slot, HandbookSnapshot snap) {
        var n = snap.notices;
        List<String> lore = new ArrayList<>();
        if (n == null || !n.statusFresh()) {
            lore.add("§e状态暂不可确认");
            lore.add("§7公告/维护快照超时或无法读取");
            if (n != null && !n.changelog().isEmpty()) lore.add("§7最近更新：" + n.changelog().getFirst().title());
        } else {
            if (n.maintenance() != null) lore.add("§c维护：" + n.maintenance().message());
            if (n.announcement() != null) lore.add("§e公告：" + n.announcement().title());
            if (!n.hasActiveAlert()) lore.add("§7当前无新公告或计划维护");
            if (!n.changelog().isEmpty()) lore.add("§7最近更新：" + n.changelog().getFirst().title());
        }
        lore.add("§e点击查看公告、维护与近期更新");
        String title = (n == null || !n.statusFresh()) ? "§e公告与维护（状态暂不可确认）"
                : n.hasActiveAlert() ? "§e公告与维护（有新通知）" : "§f公告与维护";
        put(slot, Material.BELL, title, lore, MenuAction.openPage(Page.NOTICES));
    }

    private void putHomeTools(int slot, HandbookSnapshot snap) {
        List<String> lore = new ArrayList<>();
        List<String> items = new ArrayList<>();
        if (snap.tools.landClaimAvailable()) items.add("领地");
        if (snap.tools.campAvailable()) items.add("营地");
        if (snap.tools.tpaAvailable()) items.add("队友传送");
        if (snap.tech.available() && snap.tech.hasAnySearch()) items.add(snap.tech.hasSfzhSearch() ? "科技搜索(/sfzh)" : "科技搜索");
        items.add("网页指南与反馈");
        lore.add("§7聚合入口：" + String.join(" / ", items));
        lore.add("§e点击打开指南与工具");
        put(slot, Material.CRAFTING_TABLE, "§f指南与工具", lore, MenuAction.openPage(Page.TOOLS));
    }

    private void putHomeClaim(int slot, HandbookSnapshot snap) {
        int n = snap.totalClaimable();
        List<String> lore = new ArrayList<>();
        lore.add("§7主线补给：" + snap.campaign.claimableIds().size() + " 项");
        if (snap.expansionAvailable || !snap.claimableActivities.isEmpty()) {
            lore.add("§7活动奖励：" + snap.claimableActivities.size() + " 项");
        }
        if (snap.regions.enabled()) {
            lore.add("§7区域奖励：" + snap.regions.totalClaimable() + " 项");
        }
        lore.add(n > 0 ? "§a点击前往领取" : "§7当前暂无可领补给");
        put(slot, Material.CHEST, n > 0 ? "§a待领补给（" + n + "）" : "§e待领补给", lore, MenuAction.openPage(Page.CLAIM));
    }

    private void buildTasks(HandbookSnapshot snap) {
        var q = snap.quests;
        List<String> head = new ArrayList<>();
        head.add("§7个人剧情与每日委托独立于世界主线");
        if (q.available()) {
            head.add("§f进行中：" + q.activeQuests().size() + "/3 · 今日委托：" + q.todayDailies().size() + " 项");
        } else {
            head.add("§e个人任务系统暂不可用");
        }
        put(4, Material.WRITABLE_BOOK, "§a个人任务与委托", head, null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新读取当前任务进度"), MenuAction.refresh());

        if (q.available()) {
            List<String> nextLore = new ArrayList<>(MenuPolicy.wrapLore("§7", q.nextStoryHint(), 20));
            if (q.nextStory() != null) {
                nextLore.add("§f目标任务：" + q.nextStory().name() + "（" + q.nextStory().status() + "）");
                boolean allowed = q.nextStory().active() ? q.canViewCurrent() : q.canTake();
                if (allowed) {
                    nextLore.add(q.nextStory().active() ? "§e点击查看此任务目标" : "§e点击接取，按提示确认");
                } else {
                    nextLore.add("§7当前账号无该任务快捷操作权限");
                }
                MenuAction act = !allowed ? null
                        : (q.nextStory().active()
                                ? MenuAction.questDetail(q.nextStory().id())
                                : MenuAction.suggestQuest(q.nextStory().id()));
                put(10, Material.ENCHANTED_BOOK, "§a个人剧情 · 下一步", nextLore, act);
            } else {
                nextLore.add("§e点击查看联络员引导 (/wq next)");
                put(10, Material.BOOK, "§a个人剧情 · 引导", nextLore, MenuAction.command(AllowedCommand.WQ_NEXT));
            }

            int activeSlot = 11;
            for (var card : q.activeQuests()) {
                if (activeSlot > 13) break;
                put(activeSlot++, Material.BOOK, "§e" + card.name(),
                        List.of("§f" + card.status(), "§7" + card.hint()),
                        q.canViewCurrent() ? MenuAction.questDetail(card.id()) : null);
            }
            if (q.canViewCurrent()) {
                put(15, Material.COMPASS, "§f查看当前目标", List.of("§7运行 /quest 查看进行中的任务详情"), MenuAction.command(AllowedCommand.QUEST_CURRENT));
            }
            if (q.canStats()) {
                put(16, Material.PAPER, "§f任务统计", List.of("§7运行 /quests stats 查看已完成统计"), MenuAction.command(AllowedCommand.QUESTS_STATS));
            }

            int dailySlot = 28;
            for (var d : q.todayDailies()) {
                if (dailySlot > 31) break;
                Material mat = d.completed() ? Material.LIME_DYE : d.active() ? Material.YELLOW_DYE : Material.PAPER;
                MenuAction act = d.active()
                        ? (q.canViewCurrent() ? MenuAction.questDetail(d.id()) : null)
                        : (d.completed() ? null : (q.canTake() ? MenuAction.suggestQuest(d.id()) : null));
                put(dailySlot++, mat, (d.completed() ? "§a" : "§b") + d.name(),
                        List.of("§f状态：" + d.status(), "§7" + d.hint()), act);
            }
            if (q.todayDailies().isEmpty()) {
                put(28, Material.GRAY_DYE, "§7今日委托暂不可读取", List.of("§7可使用 /wq daily 查看"), MenuAction.command(AllowedCommand.WQ_DAILY));
            }

            if (q.canList()) {
                put(33, Material.BOOKSHELF, "§f全部可接任务", List.of("§7运行 /quests list 浏览全部个人任务"), MenuAction.command(AllowedCommand.QUESTS_LIST));
            }
            put(34, Material.FILLED_MAP, "§6前往世界复兴", List.of("§7查看全服共享的四时代战役"), MenuAction.openPage(Page.WORLD));
        }

        put(45, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(49, Material.BOOK, "§b网页任务图鉴 ↗", List.of("§7点击后按 T，再点击聊天中的链接"), MenuAction.url(AllowedUrl.QUESTS));
        put(53, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private void buildWorld(CampaignLedger l, HandbookSnapshot snap) {
        put(4, Material.COMPASS, "§6" + WastelandProgression.eraName(era),
                List.of("§7全服共同建设，完成四个篇章才能推进。", snap.campaign.active() ? "§f点击篇章查看详情与提交物资" : "§e世界任务暂未启用或暂停"), null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新读取世界进度"), MenuAction.refresh());

        for (var c : l.plan.chapters) {
            int slot = 10 + (c.id() - 1) % 4 * 2 + ((c.id() - 1) / 4) * 9;
            boolean done = l.done(c.id()), open = l.chapterOpen(c.id());
            long n = c.goals().stream().filter(g -> l.count(g.key()) >= g.target()).count();
            put(slot, done ? Material.EMERALD_BLOCK : open ? Material.WRITABLE_BOOK : Material.GRAY_DYE,
                    (done ? "§a" : open ? "§e" : "§7") + c.id() + ". " + c.title(),
                    List.of("§7时代 " + (c.era() + 1), "§f目标 " + n + "/" + c.goals().size(),
                            done ? "§a已完成" : open ? "§e建设中" : "§7前置篇章：" + c.prerequisites()),
                    MenuAction.openChapter(c.id()));
        }

        put(45, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(49, Material.CLOCK, l.ready() ? "§a申请推进" : "§7时代推进",
                List.of("§7完成本时代所有篇章，安全黎明生效。"), new MenuAction(ActionKind.CAMPAIGN_ADVANCE, ""));
        put(53, Material.CHEST, "§e待领奖励",
                List.of("§7主线可领取：" + l.available(owner.toString()).size()), MenuAction.openPage(Page.CLAIM));
    }

    private void buildChapter(CampaignLedger l, int selected) {
        var c = l.plan.chapter(selected);
        boolean open = l.chapterOpen(selected);
        put(4, Material.BOOK, "§6" + c.id() + ". " + c.title(),
                List.of(l.done(selected) ? "§a已完成" : open ? "§e当前可参与" : "§7前置尚未完成"), null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新读取篇章目标"), MenuAction.refresh());

        int slot = 10;
        for (var g : c.goals()) {
            if (slot % 9 == 8) slot += 2;
            if (slot >= 44) break;
            boolean done = l.count(g.key()) >= g.target(), available = l.open(g);
            List<String> lore = new ArrayList<>(List.of(
                    "§e全服 " + l.count(g.key()) + "/" + g.target(),
                    "§7你的贡献 " + l.contribution(g.key(), owner.toString()),
                    "§f" + WastelandProgression.goalHint(g)
            ));
            if (done) lore.add("§a已完成");
            else if (!open) lore.add("§7暂未开放");
            else if (g.donation()) lore.add("§e左键交16个，右键交全部可接受数量");
            MenuAction a = available && g.donation() ? new MenuAction(ActionKind.CAMPAIGN_DONATE, g.key())
                    : available && g.kind().equals("visit") ? new MenuAction(ActionKind.CAMPAIGN_REPORT, g.key()) : null;
            put(slot++, done ? Material.LIME_DYE : materialForCampaignGoal(g), (done ? "§a" : "§f") + g.title(), lore, a);
        }

        put(45, Material.ARROW, "§f返回战役地图", List.of(), MenuAction.back());
        put(46, Material.COMPASS, "§f返回主页", List.of(), MenuAction.openPage(Page.HOME));
        String receipt = l.receipt("c" + selected, owner.toString());
        put(53, Material.CHEST, "§e领取篇章奖励", List.of("§7状态：" + receiptLabel(receipt)),
                new MenuAction(ActionKind.CAMPAIGN_CLAIM, "c" + selected));
    }

    private void buildRegions(HandbookSnapshot snap) {
        var rs = snap.regions;
        put(4, Material.COPPER_BULB, "§6区域复兴 · 总览", List.of(
                rs.enabled() ? "§f已登记公开区域：" + rs.regions().size() : "§7区域复兴框架当前未启用",
                "§7状态独立演进：未发现 → 调查中 → 修复中 → 已恢复"
        ), null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新读取区域状态与贡献"), MenuAction.refresh());

        if (!rs.enabled() || rs.regions().isEmpty()) {
            put(22, Material.GRAY_DYE, "§7当前暂无可查看区域", List.of("§7区域框架尚未启用或未配置公开区域"), null);
        } else {
            int[] slots = {10, 12, 14, 16, 19, 21, 23, 25, 28, 30, 32, 34, 37, 39, 41, 43};
            int idx = 0;
            for (var r : rs.regions()) {
                if (idx >= slots.length) break;
                if (r.hiddenUndiscovered()) {
                    put(slots[idx++], Material.GRAY_DYE, "§7未知失联区域",
                            List.of("§7状态：未发现", "§7坐标与详情待探索发现后解锁"), null);
                    continue;
                }
                List<String> lore = new ArrayList<>();
                lore.add("§f当前状态：" + r.stateLabel() + (r.paused() ? " §c（已暂停）" : ""));
                if (r.unverifiedPending()) {
                    lore.add("§e核实状态：" + (r.verificationLabel().isBlank() ? "等待区块/设施核实" : r.verificationLabel()));
                    lore.add("§7恢复功能、奖励领取与每日补给暂挂起（保护生效）");
                }
                if (!r.coordsText().isBlank()) lore.add("§7地标坐标：" + r.coordsText());
                lore.addAll(MenuPolicy.wrapLore("§7", r.summary(), 22));
                if (r.waitingNextEra()) lore.add("§e调查已完成，等待下一时代开放抢修");
                lore.add(String.format(Locale.ROOT, "§7你的区域贡献：%.1f 分%s", r.myTotalScore(), r.myDistinguished() ? " §6★杰出贡献者" : ""));
                if (!r.unverifiedPending() && !r.claimableReceipts().isEmpty()) lore.add("§a有 " + r.claimableReceipts().size() + " 项奖励可领取");
                if (!r.unverifiedPending() && r.dailySupplyAvailableToday()) lore.add("§a今日站点补给可领取");
                lore.add("§e点击查看区域任务与贡献");
                Material icon = r.unverifiedPending() ? Material.YELLOW_DYE : switch (r.stateCode()) {
                    case "RESTORED" -> Material.EMERALD_BLOCK;
                    case "REPAIRING" -> Material.COPPER_BULB;
                    case "INVESTIGATING" -> Material.COMPASS;
                    default -> Material.GRAY_DYE;
                };
                put(slots[idx++], icon, ("RESTORED".equals(r.stateCode()) && !r.unverifiedPending() ? "§a" : "§e") + r.title(), lore, MenuAction.openRegion(r.id()));
            }
        }

        put(45, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(49, Material.BOOK, "§b网页实时进度", List.of("§7查看公开脱敏区域与世界进度"), MenuAction.url(AllowedUrl.WORLD));
        put(53, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private void buildRegionDetail(HandbookSnapshot snap, String selectedRegionId) {
        var opt = snap.regions.regions().stream()
                .filter(r -> r.id().equals(selectedRegionId) && !r.hiddenUndiscovered())
                .findFirst();
        if (!snap.regions.enabled() || opt.isEmpty()) {
            put(22, Material.GRAY_DYE, "§7该区域不可查看或尚未发现", List.of("§7请返回区域总览"), null);
            put(45, Material.ARROW, "§f返回区域总览", List.of(), MenuAction.back());
            put(46, Material.COMPASS, "§f返回主页", List.of(), MenuAction.openPage(Page.HOME));
            return;
        }
        var r = opt.get();
        List<String> head = new ArrayList<>();
        head.add("§f状态：" + r.stateLabel() + (r.paused() ? " §c（已暂停）" : ""));
        if (r.unverifiedPending()) {
            head.add("§e核实状态：" + (r.verificationLabel().isBlank() ? "等待区块/设施核实" : r.verificationLabel()));
            head.add("§7恢复功能、奖励领取与每日补给暂挂起；设施保护保持生效");
        }
        if (!r.coordsText().isBlank()) head.add("§7坐标：" + r.coordsText());
        head.addAll(MenuPolicy.wrapLore("§7", r.summary(), 22));
        head.add(String.format(Locale.ROOT, "§e你的贡献：%.1f 分%s", r.myTotalScore(), r.myDistinguished() ? " §6★杰出贡献者" : ""));
        if (r.waitingNextEra()) head.add("§e调查阶段已完成，待更高时代开放抢修");
        put(4, r.unverifiedPending() ? Material.YELLOW_DYE : Material.COPPER_BULB, "§6" + r.title(), head, null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新读取区域进度"), MenuAction.refresh());

        int slot = 10;
        for (var g : r.stageGoals()) {
            if (slot % 9 == 8) slot += 2;
            if (slot >= 35) break;
            List<String> lore = new ArrayList<>();
            if ("sfplace".equals(g.kind())) {
                lore.add("§e设施当前就绪：" + g.readyCount() + "/" + g.target());
                lore.add("§7历史贡献进度：" + g.count() + "/" + g.target() + " · 你的历史贡献：" + g.myContribution());
                if (g.count() >= g.target() && g.readyCount() < g.target()) {
                    lore.add("§c已安装机器被拆除或失效，需重新安装到位");
                }
            } else {
                lore.add("§e进度：" + g.count() + "/" + g.target());
                lore.add("§7你的贡献：" + g.myContribution());
            }
            lore.add("§7类型：" + regionGoalKindLabel(g.kind()));
            MenuAction act = null;
            if (g.done()) {
                lore.add("§a已完成");
            } else if (!g.open()) {
                lore.add("§7当前暂未开放或已暂停");
            } else if (g.donation()) {
                lore.add("§e左键提交 16 份 · 右键提交背包全部");
                act = MenuAction.regionGoal(ActionKind.REGION_DONATE, r.id(), g.key());
            } else if ("visit".equals(g.kind())) {
                lore.add("§e抵达指定地点后点击登记现场调查");
                act = MenuAction.regionGoal(ActionKind.REGION_REPORT, r.id(), g.key());
            } else if ("boat_route".equals(g.kind())) {
                lore.add("§7乘原版船依序经过受控检查点并抵达自动登记");
            } else {
                lore.add("§7在主世界生存模式完成对应行为自动登记");
            }
            Material mat = g.done() ? Material.LIME_DYE : materialForRegionGoal(g.kind());
            put(slot++, mat, (g.done() ? "§a" : "§f") + g.title(), lore, act);
        }

        // Row 4: Honors, Rewards, Daily Supply, Story Replay
        List<String> honorLore = new ArrayList<>();
        if (r.topContributors().isEmpty()) honorLore.add("§7暂无贡献记录");
        else {
            honorLore.add("§f主要贡献者：");
            for (String top : r.topContributors()) honorLore.add("§7• " + top);
        }
        honorLore.add("§e点击在聊天栏查看完整区域贡献榜");
        put(37, Material.WHITE_BANNER, "§6区域贡献与荣誉榜", honorLore, MenuAction.regionHonors(r.id()));

        if (r.unverifiedPending()) {
            put(39, Material.GRAY_DYE, "§7奖励领取暂挂起（设施核实中）",
                    List.of("§7必需区块加载并完成核验后自动恢复发放", "§7锚点与核心区块保护保持生效"), null);
        } else if (!r.claimableReceipts().isEmpty()) {
            String firstReceipt = r.claimableReceipts().getFirst();
            put(39, Material.CHEST, "§a领取区域功勋奖励（" + r.claimableReceipts().size() + "）",
                    List.of("§f可领：" + RegionManager.receiptDisplayName(firstReceipt), "§e点击直接领取（需留空背包格）"),
                    MenuAction.regionClaim(r.id(), firstReceipt));
        }

        if (r.dailySupplyFeature()) {
            if (r.unverifiedPending()) {
                put(41, Material.GRAY_DYE, "§7站点补给暂挂起（设施核实中）",
                        List.of("§7待必需区块加载与核验通过后恢复发放", "§7锚点与核心区块保护保持生效"), null);
            } else {
                put(41, r.dailySupplyAvailableToday() ? Material.BREAD : Material.GRAY_DYE,
                        r.dailySupplyAvailableToday() ? "§a领取今日站点公共补给" : "§7今日站点补给已领取",
                        List.of("§7已恢复区域每日限领 1 次（按北京时间刷新）", "§7需在站点范围内留空背包格"),
                        r.dailySupplyAvailableToday() ? MenuAction.regionSupply(r.id()) : null);
            }
        }

        if (r.storyReplayAvailable()) {
            put(43, Material.WRITABLE_BOOK, "§b个人故事档案复玩",
                    List.of("§7迟到玩家可完整回顾该区域故事与个人线索", "§7仅复玩叙事，不重复发放区域共享贡献奖励"),
                    MenuAction.regionReplay(r.id()));
        }

        put(45, Material.ARROW, "§f返回区域总览", List.of(), MenuAction.back());
        put(46, Material.COMPASS, "§f返回主页", List.of(), MenuAction.openPage(Page.HOME));
        put(53, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private void buildActivities(HandbookSnapshot snap) {
        var in = snap.intel;
        List<String> head = new ArrayList<>();
        head.add("§f当前时代：" + WastelandProgression.eraName(snap.campaign.era()));
        if (!in.claimLocationLabel().isBlank()) head.add("§7所在位置：" + in.claimLocationLabel());
        head.add("§7以下为实时内存状态，点右上角手动刷新");
        put(4, Material.CAMPFIRE, "§b废土情报与活动", head, null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新读取血月、空投与活动"), MenuAction.refresh());

        if (in.xApocalypseAvailable()) {
            List<String> bmLore = new ArrayList<>();
            if (in.bloodMoonActive()) {
                bmLore.add(in.bloodMoonForced() ? "§c当前处于手动血月！" : "§c血月正在进行中！");
                bmLore.add("§7请备好盾牌、照明与医疗药品");
            } else if (!in.bloodMoonEnabled()) {
                bmLore.add("§a第一时代暂不自动触发血月");
                bmLore.add("§7时代 II 起按周期开启");
            } else if (in.daysUntilBloodMoon() >= 0) {
                bmLore.add("§e预计 " + in.daysUntilBloodMoon() + " 游戏日后出现血月");
                bmLore.add("§7提前 3 游戏日会有预警提示");
            } else {
                bmLore.add("§7暂无血月倒计时数据");
            }
            put(10, in.bloodMoonActive() ? Material.REDSTONE : Material.RED_DYE, "§c血月情报", bmLore, null);

            List<String> infLore = new ArrayList<>();
            if (in.infected()) {
                infLore.add("§c你当前已被感染！");
                infLore.add("§e剩余时间：" + formatSeconds(in.infectionRemainingSeconds()));
                infLore.add("§7请尽快使用绷带、抗生素或解毒剂");
            } else {
                infLore.add("§a当前未感染");
                infLore.add("§7盾牌有效格挡可防咬伤感染");
            }
            put(11, in.infected() ? Material.ROTTEN_FLESH : Material.GOLDEN_APPLE, "§f个人健康与感染", infLore, null);
        }

        if (in.airdropAvailable()) {
            List<String> adLore = new ArrayList<>();
            if (in.activeDropsCount() > 0) {
                adLore.add("§a活跃空投：" + in.activeDropsCount() + " 处");
                if (!in.nearestDropSummary().isBlank()) adLore.add("§f最近：" + in.nearestDropSummary());
            } else {
                adLore.add("§7当前无活跃空投");
                if (in.nextSupplySeconds() == 0) adLore.add("§f下一次补给窗口已就绪（需满足安全条件）");
                else if (in.nextSupplySeconds() > 0) adLore.add("§7距下次补给窗口约：" + formatSeconds(in.nextSupplySeconds()));
            }
            if (in.airdropUserPerm()) adLore.add("§e左键查看状态 · 右键指南针追踪");
            put(13, Material.CHEST_MINECART, "§e空投补给状态", adLore,
                    in.airdropUserPerm() ? MenuAction.command(AllowedCommand.AIRDROP_STATUS) : null);

            if (in.airdropUserPerm()) {
                AllowedCommand previewCmd = AllowedCommand.airdropPreviewForDifficulty(snap.campaign.difficulty());
                put(14, Material.ENDER_CHEST, "§e预览当前时代空投",
                        List.of("§7打开 AirdropPro 战利品预览", "§7品质档位随时代逐步解锁"),
                        MenuAction.command(previewCmd));
            }
        }

        if (snap.expansionAvailable || !snap.activities.isEmpty()) {
            int[] slots = {28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43};
            int idx = 0;
            for (var act : snap.activities) {
                if (idx >= slots.length) break;
                List<String> lore = new ArrayList<>();
                lore.add("§7分类：" + categoryLabel(act.category()) + " · 截止 " + SHORT_TIME.format(Instant.ofEpochMilli(act.end())) + (act.open()?"（剩余 "+Math.max(1,(act.end()-System.currentTimeMillis()+59999)/60000)+" 分钟）":""));
                for (var g : act.goals()) {
                    lore.add((g.done() ? "§a✔ " : "§f• ") + g.label() + " " + g.count() + "/" + g.target());
                }
                lore.add("§7奖励：" + act.rewardDisplay());
                if (act.claimable()) lore.add("§a已完成且达标，点击进入领取奖励");
                else if (act.complete()) lore.add("§a已完成（状态：" + receiptLabel(act.receipt()) + "）");
                else lore.add("§e点击查看详情、捐献或登记");
                Material icon = act.claimable() ? Material.CHEST : switch (act.category()) {
                    case "festival" -> Material.LANTERN;
                    case "expedition" -> Material.MAP;
                    case "incident" -> Material.BELL;
                    case "roam" -> Material.SPYGLASS;
                    case "defense" -> Material.SHIELD;
                    default -> Material.PAPER;
                };
                put(slots[idx++], icon, (act.claimable() ? "§a" : "§e") + act.title(), lore, MenuAction.openActivity(act.key()));
            }
            if (snap.activities.isEmpty()) {
                put(28, Material.GRAY_DYE, "§7当前暂无开放共享活动",
                        List.of("§7世界事件、旅人、远征与节日开启后会显示在这里"),
                        snap.expansionAvailable ? MenuAction.command(AllowedCommand.WQ_ACTIVITIES) : null);
            }
        }

        put(45, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(49, Material.BOOK, "§b网页事件日历", List.of("§7在聊天栏发送事件日历链接"), MenuAction.url(AllowedUrl.EVENTS));
        put(53, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private void buildActivityDetail(HandbookSnapshot snap, String key) {
        var opt = snap.activities.stream().filter(a -> a.key().equals(key)).findFirst();
        if (opt.isEmpty()) {
            put(22, Material.GRAY_DYE, "§7该活动已结束或不可查看", List.of("§7请返回情报与活动页刷新"), null);
            put(45, Material.ARROW, "§f返回情报与活动", List.of(), MenuAction.back());
            put(46, Material.COMPASS, "§f返回主页", List.of(), MenuAction.openPage(Page.HOME));
            return;
        }
        var act = opt.get();
        put(4, Material.MAP, "§6" + act.title(), List.of(
                "§7分类：" + categoryLabel(act.category()) + " · 截止 " + SHORT_TIME.format(Instant.ofEpochMilli(act.end())) + (act.open()?"（剩余 "+Math.max(1,(act.end()-System.currentTimeMillis()+59999)/60000)+" 分钟）":""),
                "§7奖励：" + act.rewardDisplay(),
                act.category().equals("roam")?"§7先找到公共区域的旅人；交付请与他交谈，领奖返回补给站":"§7捐献与领奖需前往补给站 (13,72,12)"
        ), null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新读取活动进度"), MenuAction.refresh());

        int slot = 10;
        for (var g : act.goals()) {
            if (slot % 9 == 8) slot += 2;
            if (slot >= 44) break;
            List<String> lore = new ArrayList<>();
            lore.add("§e进度：" + g.count() + "/" + g.target());
            MenuAction action = null;
            if (g.done()) {
                lore.add("§a已完成");
            } else if (!act.open()) {
                lore.add("§7当前未开放操作");
            } else if (g.type().equals("donate")) {
                if(act.category().equals("roam")) lore.add("§e请找到旅人并交谈确认交付");
                else {lore.add("§7需在补给站 (13,72,12) 提交");
                    lore.add("§e左键提交 4 份 · 右键提交背包全部");
                    action = MenuAction.activityGoal(ActionKind.ACTIVITY_DONATE, act.key(), g.id());}
            } else if (g.type().equals("visit") || g.type().equals("research")) {
                lore.add("§e抵达指定地点或完成研究后点击登记");
                action = MenuAction.activityGoal(ActionKind.ACTIVITY_REPORT, act.key(), g.id());
            } else {
                lore.add(g.type().equals("npc")?"§7在已知公共区域寻找流动旅人并交谈":g.id().equals("i2_defend")&&g.type().equals("kill")&&g.arg().equals("defense-event")&&g.target()==1000?"§7防守完成时按70%有效伤害、30%击杀结算":"§7在主世界生存模式完成对应目标自动计入");
            }
            Material mat = g.done() ? Material.LIME_DYE : materialForExpansionGoal(g);
            put(slot++, mat, (g.done() ? "§a" : "§f") + g.label(), lore, action);
        }

        put(45, Material.ARROW, "§f返回情报与活动", List.of(), MenuAction.back());
        put(46, Material.COMPASS, "§f返回主页", List.of(), MenuAction.openPage(Page.HOME));
        put(53, Material.CHEST, act.claimable() ? "§a领取活动奖励" : "§7活动奖励",
                List.of("§7奖励：" + act.rewardDisplay(),
                        "§7状态：" + (act.claimable() ? "§a可领取（需在补给站留空位）" : receiptLabel(act.receipt()))),
                act.claimable() ? new MenuAction(ActionKind.ACTIVITY_CLAIM, act.key()) : null);
    }

    private void buildHonors(CampaignLedger l, HandbookSnapshot snap) {
        put(4, Material.WHITE_BANNER, "§6复兴纪念碑 · 荣誉册",
                List.of("§7记录四时代推动者、杰出贡献者与永久称号"), null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新读取荣誉记录"), MenuAction.refresh());

        for (int i = 0; i < 4; i++) {
            String n = displayPlayer.apply(l.pioneer(i),l.pioneerName(i));
            List<String> lore = new ArrayList<>();
            lore.add(n.isBlank() ? "§7尚未完成" : "§f推动者：" + n);
            if (!n.isBlank()) lore.add("§7" + l.completedAt(i));
            lore.add("§e点击在聊天栏查看完整贡献册");
            put(10 + i * 2, Material.WHITE_BANNER, "§6时代 " + (i + 1) + " · " + WastelandProgression.ERAS[i],
                    lore, new MenuAction(ActionKind.CAMPAIGN_HISTORY_TEXT, Integer.toString(i + 1)));
        }

        put(29, Material.NAME_TAG, "§e荣誉称号",
                List.of("§7当前佩戴：" + (snap.campaign.selectedTitle().isBlank() ? "无" : snap.campaign.selectedTitle()),
                        "§e点击查看 /wq titles 切换称号"),
                MenuAction.command(AllowedCommand.WQ_TITLES));
        put(33, Material.CHEST, "§e待领补给（" + snap.totalClaimable() + "）",
                List.of("§7前往领取主线与共享活动奖励"),
                MenuAction.openPage(Page.CLAIM));

        put(45, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(53, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private void buildClaim(CampaignLedger l, HandbookSnapshot snap) {
        int total = snap.totalClaimable();
        put(4, Material.CHEST, "§6可领取补给：" + total,
                List.of("§7聚合主线补给与已完成共享活动奖励", "§7领取前请留出足够空背包格"), null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新检查待领列表"), MenuAction.refresh());

        int slot = 10;
        for (String id : l.available(owner.toString())) {
            if (slot % 9 == 8) slot += 2;
            if (slot >= 44) break;
            put(slot++, Material.CHEST, "§e[主线] " + WastelandProgression.receiptName(id),
                    List.of("§7点击直接领取，需在主世界生存模式"),
                    new MenuAction(ActionKind.CAMPAIGN_CLAIM, id));
        }
        for (var act : snap.claimableActivities) {
            if (slot % 9 == 8) slot += 2;
            if (slot >= 44) break;
            put(slot++, Material.ENDER_CHEST, "§a[活动] " + act.title(),
                    List.of("§7奖励：" + act.rewardDisplay(),
                            "§7需在补给站 (13,72,12) 留出空位",
                            "§e点击直接领取"),
                    new MenuAction(ActionKind.ACTIVITY_CLAIM, act.key()));
        }
        if (snap.regions.enabled()) {
            for (var r : snap.regions.regions()) {
                if (r.unverifiedPending()) continue;
                for (String rk : r.claimableReceipts()) {
                    if (slot % 9 == 8) slot += 2;
                    if (slot >= 44) break;
                    put(slot++, Material.COPPER_BULB, "§a[区域] " + r.title() + " · " + RegionManager.receiptDisplayName(rk),
                            List.of("§7点击直接领取，需在主世界生存模式留出空位"),
                            MenuAction.regionClaim(r.id(), rk));
                }
            }
        }
        if (total == 0) {
            put(22, Material.GRAY_DYE, "§7当前暂无待领取补给", List.of("§7参与世界复兴或共享活动达标后可领"), null);
        }

        put(45, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(46, Material.WHITE_BANNER, "§6荣誉册", List.of("§7查看时代推动者与称号"), MenuAction.openPage(Page.HONORS));
        if (snap.tools.p2aRewardsAvailable()) {
            put(47, Material.BARREL, "§6世界贡献回馈", List.of("§7按实际贡献领取追加补给与主题奖励"), MenuAction.command(AllowedCommand.WQ_REWARDS));
        }
        put(53, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private void buildNotices(HandbookSnapshot snap) {
        var n = snap.notices;
        boolean fresh = n != null && n.statusFresh();
        put(4, Material.BELL, "§6公告、维护与更新",
                List.of(fresh ? "§a状态快照正常" : "§e状态暂不可确认（快照超时或无法读取）",
                        "§7数据源：网页公告与维护通知（只读缓存）"), null);
        put(8, Material.CLOCK, "§f手动刷新", List.of("§7重新检查 status.json 与更新日志", "§7含 3 秒防刷冷却节流"), MenuAction.refresh());

        if (!fresh) {
            put(10, Material.GRAY_DYE, "§e公告：状态暂不可确认",
                    List.of("§7公告快照超时或无法读取", "§7请稍后点击右上角刷新或查看网页指南"), null);
            put(12, Material.GRAY_DYE, "§e维护：状态暂不可确认",
                    List.of("§7维护快照超时或无法读取", "§7请稍后点击右上角刷新或查看网页状态"), null);
        } else {
            if (n.announcement() != null) {
                var a = n.announcement();
                List<String> lore = new ArrayList<>(MenuPolicy.wrapLore("§f", a.message(), 22));
                lore.add("§e点击在聊天栏打开详情链接");
                AllowedUrl link = AllowedUrl.byPath(a.url()).orElse(AllowedUrl.CHANGELOG);
                put(10, Material.PAPER, "§e【公告】" + a.title(), lore, MenuAction.url(link));
            } else {
                put(10, Material.GRAY_DYE, "§7当前暂无有效公告", List.of("§7有新公告时会在此展示"), null);
            }

            if (n.maintenance() != null) {
                var m = n.maintenance();
                List<String> lore = new ArrayList<>();
                lore.add("§c阶段：" + maintenancePhaseLabel(m.phase()));
                if (m.phase().equals("countdown")) {
                    long left = m.deadline() - Instant.now().getEpochSecond();
                    if (left > 0) lore.add("§e预计剩余：" + formatSeconds(left));
                }
                lore.addAll(MenuPolicy.wrapLore("§f", m.message(), 22));
                put(12, Material.REDSTONE_TORCH, "§c【维护通知】", lore, null);
            } else {
                put(12, Material.LIME_DYE, "§a当前无计划维护", List.of("§7服务器正常运行中"), null);
            }
        }

        if (n != null && !n.changelog().isEmpty()) {
            int slot = 14;
            for (var item : n.changelog()) {
                if (slot > 16) break;
                List<String> lore = new ArrayList<>();
                lore.add("§7日期：" + item.date());
                for (String line : item.changes()) {
                    lore.addAll(MenuPolicy.wrapLore("§f• ", line, 20));
                }
                put(slot++, Material.BOOK, "§b" + item.title(), lore, MenuAction.url(AllowedUrl.CHANGELOG));
            }
        } else {
            put(14, Material.BOOK, "§f查看完整更新日志", List.of("§7点击在聊天栏获取网页链接"), MenuAction.url(AllowedUrl.CHANGELOG));
        }

        put(27, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(31, Material.WRITABLE_BOOK, "§b网页更新日志", List.of("§7在聊天栏发送更新日志链接"), MenuAction.url(AllowedUrl.CHANGELOG));
        if (snap.tools.feedbackAvailable()) {
            put(32, Material.NAME_TAG, "§e公开反馈", List.of("§7提交问题或查看反馈公示"), new MenuAction(ActionKind.CHAT_FEEDBACK, ""));
        }
        put(35, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private void buildTools(HandbookSnapshot snap) {
        put(4, Material.CRAFTING_TABLE, "§f指南与常用工具",
                List.of("§7领地、营地、队友传送与快捷操作"), null);
        put(8, Material.CLOCK, "§f刷新", List.of("§7重新检查可用工具"), MenuAction.refresh());

        int toolSlot = 10;
        if (snap.tools.landClaimAvailable() && (snap.tools.landClaimMenuPerm() || snap.tools.landClaimInfoPerm())) {
            List<String> lcLore = new ArrayList<>();
            if (!snap.intel.claimLocationLabel().isBlank()) lcLore.add("§7当前：" + snap.intel.claimLocationLabel());
            if (snap.tools.landClaimMenuPerm()) {
                lcLore.add("§e左键打开领地菜单 (/claim menu)");
                if (snap.tools.landClaimInfoPerm()) lcLore.add("§7右键查看当前区块 (/claim info)");
                put(toolSlot++, Material.SHIELD, "§a领地管理", lcLore, MenuAction.command(AllowedCommand.CLAIM_MENU));
            } else {
                lcLore.add("§e点击查看当前区块 (/claim info)");
                put(toolSlot++, Material.SHIELD, "§a领地信息", lcLore, MenuAction.command(AllowedCommand.CLAIM_INFO));
            }
        }
        if (snap.tools.tpaAvailable()) {
            put(toolSlot++, Material.ENDER_PEARL, "§b队友传送",
                    List.of("§7同维度请求传送，站稳 5 秒生效", "§7冷却 180 秒，可转动视角；离开原方块或受伤取消", "§e点击在聊天栏获取 /tpa 快捷按钮"),
                    new MenuAction(ActionKind.CHAT_TPA, ""));
        }
        if (snap.tech.available() && snap.tech.hasAnySearch()) {
            List<String> searchLore = new ArrayList<>();
            if (snap.tech.hasSfzhSearch()) searchLore.add("§a支持 /sfzh 中文搜索科技物品");
            if (snap.tech.hasSearchPerm()) searchLore.add("§7支持 /sf search 搜索科技物品");
            searchLore.add("§e点击在聊天栏预填搜索命令");
            put(toolSlot++, Material.SPYGLASS, "§e科技物品搜索", searchLore, new MenuAction(ActionKind.CHAT_TECH_SEARCH, ""));
        }
        if (snap.intel.airdropAvailable() && snap.intel.airdropUserPerm()) {
            put(toolSlot++, Material.COMPASS, "§e空投指南针",
                    List.of("§7导航至附近活跃空投 (/airdrop compass)", "§e点击执行"),
                    MenuAction.command(AllowedCommand.AIRDROP_COMPASS));
        }
        if (snap.tools.feedbackAvailable()) {
            put(toolSlot++, Material.NAME_TAG, "§e提交匿名反馈",
                    List.of("§7直接匿名公示，请勿填写隐私或链接", "§e点击在聊天栏预填 /feedback "),
                    new MenuAction(ActionKind.CHAT_FEEDBACK, ""));
        }

        if (snap.tools.campAvailable()) {
            put(28, Material.OAK_DOOR, "§a个人营地", List.of("§7/home 回家，冷却5分钟", "§7/sethome 在自己主世界领地设点", "§7前5次免费，第6次起55点经验"), MenuAction.command(AllowedCommand.CAMP_STATUS));
            if (snap.tools.campHomePerm()) {
                put(29, Material.RED_BED, "§a返回营地", List.of("§7回家免费；同维度，可转动视角；移动或战斗取消"), MenuAction.command(AllowedCommand.CAMP_HOME));
            }
            if (snap.tools.campSetPerm()) {
                put(30, Material.COMPASS, "§a设置营地", List.of("§7覆盖原位置；前5次免费，之后55点经验"), MenuAction.command(AllowedCommand.CAMP_SET));
            }
        }
        put(32, Material.BOOK, "§b网页资料 ↗", List.of("§7打开网页资料目录"), MenuAction.openPage(Page.WEB));
        put(33, Material.MAP, "§b网页地图 ↗", List.of("§7按 T 打开聊天，再点击地图链接"), MenuAction.url(AllowedUrl.MAP));

        put(45, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(53, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private void buildWeb() {
        put(4, Material.BOOK, "§b网页资料 ↗", List.of("§7选择一项后，按 T 打开聊天并点击链接"), null);
        put(10, Material.BOOK, "§b玩家手册首页", List.of("§7服务器状态与入口"), MenuAction.url(AllowedUrl.HOME));
        put(11, Material.OAK_DOOR, "§b新手入门", List.of("§7第一天生存与客户端"), MenuAction.url(AllowedUrl.START));
        put(12, Material.WRITABLE_BOOK, "§b任务图鉴", List.of("§7个人任务与世界目标"), MenuAction.url(AllowedUrl.QUESTS));
        put(13, Material.FILLED_MAP, "§b世界进度", List.of("§7四时代篇章与贡献"), MenuAction.url(AllowedUrl.WORLD));
        put(14, Material.REDSTONE_LAMP, "§b科技索引", List.of("§7物品中英文名称与 ID"), MenuAction.url(AllowedUrl.TECH));
        put(15, Material.PAPER, "§b命令速查", List.of("§7常用指令与使用示例"), MenuAction.url(AllowedUrl.COMMANDS));
        put(16, Material.MAP, "§b网页地图", List.of("§7已探索地形与地标"), MenuAction.url(AllowedUrl.MAP));
        put(28, Material.CLOCK, "§b事件与活动", List.of("§7节日、轮值、远征"), MenuAction.url(AllowedUrl.EVENTS));
        put(29, Material.NAME_TAG, "§b反馈公示", List.of("§7查看问题与处理进度"), MenuAction.url(AllowedUrl.FEEDBACK));
        put(30, Material.BOOK, "§b更新日志", List.of("§7最新上线内容"), MenuAction.url(AllowedUrl.CHANGELOG));
        put(45, Material.ARROW, "§f返回主页", List.of(), MenuAction.back());
        put(53, Material.BARRIER, "§c关闭手册", List.of(), MenuAction.close());
    }

    private static Material materialForCampaignGoal(CampaignPlan.Goal g) {
        if (g.kind().equals("donate")) {
            Material m = Material.matchMaterial(g.arg());
            if (m != null) return m;
        }
        return switch (g.kind()) {
            case "kill" -> Material.IRON_SWORD;
            case "visit", "airdrop" -> Material.COMPASS;
            case "sf", "sfplace" -> Material.REDSTONE_LAMP;
            case "medicine" -> Material.POTION;
            case "harvest" -> Material.WHEAT;
            case "place" -> Material.CRAFTING_TABLE;
            default -> Material.PAPER;
        };
    }

    private static Material materialForExpansionGoal(Expansion.GoalView g) {
        if (g.type().equals("donate")) {
            if (g.arg().startsWith("sf:")) return Material.REDSTONE_LAMP;
            Material m = Material.matchMaterial(g.arg());
            if (m != null) return m;
        }
        return switch (g.type()) {
            case "kill" -> Material.IRON_SWORD;
            case "visit" -> Material.COMPASS;
            case "research" -> Material.ENCHANTED_BOOK;
            default -> Material.PAPER;
        };
    }

    private static Material materialForRegionGoal(String kind) {
        return switch (kind) {
            case "kill" -> Material.IRON_SWORD;
            case "visit" -> Material.COMPASS;
            case "sf", "sfplace" -> Material.REDSTONE_LAMP;
            case "boat_route", "voyage" -> Material.OAK_BOAT;
            case "donate" -> Material.CHEST;
            default -> Material.PAPER;
        };
    }

    private static String regionGoalKindLabel(String kind) {
        return switch (kind) {
            case "visit" -> "真实位置调查";
            case "kill" -> "区域管理怪击杀";
            case "donate" -> "普通材料提交";
            case "sf" -> "Slimefun 物品提交";
            case "sfplace" -> "指定科技机器安装验证";
            case "boat_route" -> "原版船受控检查点航线";
            case "voyage" -> "船舶航行探索";
            default -> kind;
        };
    }

    private static String categoryLabel(String category) {
        return switch (category) {
            case "weekly" -> "世界周常";
            case "festival" -> "节日活动";
            case "expedition" -> "区域远征";
            case "incident" -> "突发事件";
            case "roam" -> "流动旅人";
            case "defense" -> "据点防守";
            case "exploration" -> "探索";
            default -> category;
        };
    }

    private static String receiptLabel(String r) {
        return switch (r) {
            case "AVAILABLE" -> "可领取";
            case "DONE" -> "已领取";
            case "IN_FLIGHT" -> "待核对";
            default -> "未达标或不可领";
        };
    }

    private static String maintenancePhaseLabel(String phase) {
        return switch (phase) {
            case "countdown" -> "即将维护（倒计时）";
            case "restarting" -> "正在重启维护";
            case "restored" -> "维护已恢复";
            default -> phase;
        };
    }

    private static String formatSeconds(long sec) {
        if (sec <= 0) return "0 秒";
        long min = sec / 60, rem = sec % 60;
        if (min <= 0) return rem + " 秒";
        return rem == 0 ? min + " 分钟" : min + " 分 " + rem + " 秒";
    }

    void put(int slot, Material mat, String name, List<String> lore, MenuAction action) {
        ui.setSlot(inventory, slot, mat, name, lore == null ? List.of() : lore);
        if (action != null) actions.put(slot, action);
        else actions.remove(slot);
    }

    @Override
    public Inventory getInventory() { return inventory; }
}
