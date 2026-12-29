package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.hydrazz.airdrop.AirdropProPlugin;
import io.github.thebusybiscuit.slimefun4.api.events.SlimefunGuideOpenEvent;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerProfile;
import io.github.thebusybiscuit.slimefun4.core.guide.SlimefunGuide;
import io.github.thebusybiscuit.slimefun4.core.guide.SlimefunGuideMode;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.utils.SlimefunUtils;
import me.pikamug.quests.BukkitQuestsPlugin;
import me.pikamug.quests.quests.Quest;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import java.time.LocalDate;
import java.util.*;
import java.util.logging.Level;

/**
 * Fail-soft on-demand read adapter for the Survivor Handbook.
 * - Zero background timers, zero entity scans, zero extra business state.
 * - Any external plugin failure degrades only that button/card and never calls problem().
 */
final class HandbookCollector {
    private final WastelandProgression plugin;
    private final Set<String> warnedHooks = new HashSet<>();

    HandbookCollector(WastelandProgression plugin) {
        this.plugin = plugin;
    }

    private void warnOnce(String hook, Throwable ex) {
        if (warnedHooks.add(hook)) {
            plugin.getLogger().log(Level.WARNING, "Handbook hook degraded [" + hook + "]: " + ex.getClass().getSimpleName() + " " + ex.getMessage());
        }
    }

    HandbookSnapshot collect(
            Player p,
            CampaignLedger ledger,
            xApocalypse xa,
            BukkitQuestsPlugin quests,
            Expansion expansion,
            SupplyEvents supplies,
            NoticeFeed notices,
            RegionManager regions,
            String worldName,
            boolean campaignActive,
            boolean feedbackAvailable,
            boolean p2aRewardsAvailable,
            boolean forceRefresh) {
        String uid = p.getUniqueId().toString();
        int doneChapters = 0;
        for (var c : ledger.plan.chapters) {
            if (ledger.done(c.id())) doneChapters++;
        }
        String selectedTitle = "";
        String titleIdx = ledger.title(uid);
        if (!titleIdx.isBlank()) {
            try {
                int idx = Integer.parseInt(titleIdx);
                if (idx >= 0 && idx < WastelandProgression.TITLES.length) selectedTitle = WastelandProgression.TITLES[idx];
            } catch (NumberFormatException ignored) {}
        }
        var campaign = new HandbookSnapshot.CampaignSummary(
                ledger.era(),
                ledger.difficulty(),
                campaignActive,
                ledger.paused(),
                ledger.ready(),
                ledger.transition(),
                doneChapters,
                ledger.plan.chapters.size(),
                ledger.hasAnyHonor(),
                ledger.hasContribution(uid),
                selectedTitle,
                ledger.available(uid)
        );

        var questsSummary = readQuests(p, quests);
        var techSummary = readTech(p);
        var intelSummary = readIntel(p, xa, supplies, ledger.difficulty(), worldName);
        NoticeFeed.Snapshot noticeSnap = readNotices(notices, forceRefresh);

        boolean expAvailable = false;
        List<Expansion.ActivityView> activities = List.of();
        List<Expansion.ActivityView> claimableActivities = List.of();
        if (expansion != null) {
            try {
                expAvailable = expansion.isAvailable();
                activities = expansion.visibleActivities(p.getUniqueId());
                claimableActivities = expansion.claimableActivities(p.getUniqueId());
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("Expansion", ex);
            }
        }

        boolean landClaimEnabled = isPluginEnabled("LandClaimPlugin");
        boolean landClaimMenuPerm = landClaimEnabled && hasLandClaimCommandPermission(p, MenuPolicy.AllowedCommand.CLAIM_MENU.permission());
        boolean landClaimInfoPerm = landClaimEnabled && hasLandClaimCommandPermission(p, MenuPolicy.AllowedCommand.CLAIM_INFO.permission());
        boolean tpaEnabled = readTpaAvailable(p);
        boolean tpaAcceptPerm = tpaEnabled && p.hasPermission("tphandler.tpaccept");
        boolean tpaDenyPerm = tpaEnabled && p.hasPermission("tphandler.tpdeny");
        boolean campReady = readCampAvailable(p);
        boolean campHomePerm = campReady && p.hasPermission("tphandler.home");
        boolean campSetPerm = campReady && p.hasPermission("tphandler.sethome");
        var tools = new HandbookSnapshot.ToolsSummary(
                landClaimEnabled,
                landClaimMenuPerm,
                landClaimInfoPerm,
                tpaEnabled,
                tpaAcceptPerm,
                tpaDenyPerm,
                feedbackAvailable,
                campReady,
                campHomePerm,
                campSetPerm,
                p2aRewardsAvailable);

        HandbookSnapshot.RegionMenuSummary regionSummary = HandbookSnapshot.RegionMenuSummary.disabled();
        if (regions != null) {
            try {
                regionSummary = regions.buildMenuSummary(p);
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("Regions", ex);
            }
        }

        return new HandbookSnapshot(
                campaign,
                questsSummary,
                techSummary,
                intelSummary,
                noticeSnap,
                expAvailable,
                activities,
                claimableActivities,
                tools,
                regionSummary
        );
    }

    private boolean isPluginEnabled(String name) {
        try {
            Plugin pl = plugin.getServer().getPluginManager().getPlugin(name);
            return pl != null && pl.isEnabled();
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private HandbookSnapshot.QuestsSummary readQuests(Player p, BukkitQuestsPlugin quests) {
        if (quests == null || !quests.isEnabled()) return HandbookSnapshot.QuestsSummary.unavailable();
        try {
            var quester = quests.getQuester(p.getUniqueId());
            if (quester == null) return HandbookSnapshot.QuestsSummary.unavailable();
            Set<String> completed = new HashSet<>();
            for (Quest q : quester.getCompletedQuests()) {
                if (q != null && q.getId() != null) completed.add(q.getId());
            }

            Map<String, Quest> byId = new HashMap<>();
            List<Quest> loaded = new ArrayList<>();
            for (Quest q : quests.getLoadedQuests()) {
                if (q != null && q.getId() != null) {
                    byId.put(q.getId(), q);
                    loaded.add(q);
                }
            }

            Set<String> activeIds = new HashSet<>();
            List<HandbookSnapshot.QuestCard> activeCards = new ArrayList<>();
            for (var entry : quester.getCurrentQuests().entrySet()) {
                Quest q = entry.getKey();
                if (q == null || q.getId() == null) continue;
                activeIds.add(q.getId());
                int stageNum = (entry.getValue() == null ? 0 : entry.getValue()) + 1;
                int totalStages = Math.max(1, q.getStages() == null ? 1 : q.getStages().size());
                activeCards.add(new HandbookSnapshot.QuestCard(
                        q.getId(),
                        q.getName(),
                        "进行中（阶段 " + stageNum + "/" + totalStages + "）",
                        "点击查看此任务的当前目标与进度",
                        true,
                        false
                ));
            }
            activeCards.sort(Comparator.comparing(HandbookSnapshot.QuestCard::name));

            int day = LocalDate.now(Expansion.ZONE).getDayOfWeek().getValue();
            String prefix = "daily_" + day + "_";
            List<HandbookSnapshot.QuestCard> dailyCards = new ArrayList<>();
            for (Quest q : loaded) {
                if (!q.getId().startsWith(prefix)) continue;
                boolean isActive = activeIds.contains(q.getId());
                long cooldown = 0L;
                try { cooldown = quester.getRemainingCooldown(q); } catch (RuntimeException ignored) {}
                boolean doneToday = !isActive && cooldown > 0;
                String status = isActive ? "进行中" : doneToday ? "今日已完成" : "可接取";
                String hint = isActive ? "点击查看此任务进度" : doneToday ? "冷却中，明天北京时间刷新" : "点击接取，按任务插件提示确认";
                dailyCards.add(new HandbookSnapshot.QuestCard(q.getId(), q.getName(), status, hint, isActive, doneToday));
            }
            dailyCards.sort(Comparator.comparing(HandbookSnapshot.QuestCard::id));

            String[][] storySteps = {
                    {"vol01", "前往营地联络员 (13,72,12) 报到，领取第一夜补给"},
                    {"vol16", "建立安全屋与领地，保护储物箱和初期物资"},
                    {"vol17", "学习感染机制与急救药品制作"},
                    {"vol04", "开始科技入门，熟悉 Slimefun 基础研究"}
            };
            HandbookSnapshot.QuestCard nextStory = null;
            String nextHint = "基础个人引导已完成，可继续推进日常委托与世界复兴。";
            for (String[] step : storySteps) {
                if (!completed.contains(step[0])) {
                    nextHint = step[1];
                    Quest q = byId.get(step[0]);
                    if (q != null) {
                        boolean isActive = activeIds.contains(q.getId());
                        nextStory = new HandbookSnapshot.QuestCard(
                                q.getId(), q.getName(),
                                isActive ? "进行中" : "推荐接取",
                                step[1], isActive, false
                        );
                    }
                    break;
                }
            }

            boolean doneAnyDaily = completed.stream().anyMatch(id -> id.startsWith("daily_"));
            return new HandbookSnapshot.QuestsSummary(
                    true,
                    completed.contains("vol01"),
                    completed.contains("vol16"),
                    completed.contains("vol17"),
                    completed.contains("vol04"),
                    doneAnyDaily,
                    nextStory,
                    nextHint,
                    List.copyOf(activeCards),
                    List.copyOf(dailyCards),
                    p.hasPermission("quests.take"),
                    p.hasPermission("quests.list"),
                    p.hasPermission("quests.stats"),
                    p.hasPermission("quests.quest")
            );
        } catch (RuntimeException | LinkageError ex) {
            warnOnce("Quests", ex);
            return HandbookSnapshot.QuestsSummary.unavailable();
        }
    }

    private HandbookSnapshot.TechSummary readTech(Player p) {
        if (!isPluginEnabled("Slimefun")) return HandbookSnapshot.TechSummary.unavailable();
        try {
            boolean worldEnabled = SlimefunHook.isWorldEnabled(p.getWorld());
            Plugin jeg = plugin.getServer().getPluginManager().getPlugin("JustEnoughGuide");
            boolean jegPresent = jeg != null && jeg.isEnabled();
            boolean jegCompatible = !jegPresent || SlimefunHook.isJegCompatible(jeg);
            boolean hasOpenPerm = p.hasPermission(MenuPolicy.PERM_SF_OPEN_GUIDE);
            boolean hasGuidePerm = p.hasPermission(MenuPolicy.PERM_SF_GUIDE);
            boolean hasSearchPerm = p.hasPermission(MenuPolicy.PERM_SF_SEARCH);
            boolean hasSfzh = readSfzhAvailable(p);
            boolean hasBook = worldEnabled && SlimefunHook.findSurvivalGuideBook(p) != null;
            return new HandbookSnapshot.TechSummary(true, worldEnabled, jegPresent, jegCompatible, hasOpenPerm, hasBook, hasGuidePerm, hasSearchPerm, hasSfzh);
        } catch (RuntimeException | LinkageError ex) {
            warnOnce("Slimefun", ex);
            return HandbookSnapshot.TechSummary.unavailable();
        }
    }

    private boolean readSfzhAvailable(Player p) {
        try {
            Command cmd = plugin.getServer().getCommandMap().getCommand("sfzh");
            if (cmd == null) cmd = plugin.getServer().getPluginCommand("sfzh");
            if (cmd == null) return false;
            String perm = cmd.getPermission();
            return perm == null || perm.isBlank() || p.hasPermission(perm);
        } catch (RuntimeException | LinkageError ex) {
            warnOnce("sfzh", ex);
            return false;
        }
    }

    /**
     * Opens Slimefun/JEG survival guide strictly respecting real survival guide book ownership,
     * native permissions, per-world settings, and research locks.
     * Returns false when JEG cannot be reliably adapted or opening is cancelled, so caller falls back cleanly.
     */
    boolean tryOpenOwnedGuideBook(Player p) {
        if (!isPluginEnabled("Slimefun")) return false;
        try {
            Plugin jeg = plugin.getServer().getPluginManager().getPlugin("JustEnoughGuide");
            boolean jegPresent = jeg != null && jeg.isEnabled();
            return SlimefunHook.openWithOwnedBook(p, jegPresent ? jeg : null);
        } catch (RuntimeException | LinkageError ex) {
            warnOnce("SlimefunGuideOpen", ex);
            return false;
        }
    }

    private HandbookSnapshot.IntelSummary readIntel(Player p, xApocalypse xa, SupplyEvents supplies, int difficulty, String worldName) {
        boolean xaAvail = false, bmEnabled = difficulty > 0, bmActive = false, bmForced = false, infected = false;
        int daysUntilBm = -1;
        long infRemain = 0L;

        if (xa != null && xa.isEnabled()) {
            try {
                xaAvail = true;
                World w = plugin.getServer().getWorld(worldName);
                if (w == null) w = p.getWorld();
                if (w != null) {
                    bmActive = xa.isBloodMoonActive(w);
                }
                var bm = xa.getBloodMoon();
                if (bm != null) {
                    bmForced = bm.isForced();
                    daysUntilBm = bm.getCachedDaysUntilNextBloodMoon();
                }
                var inf = xa.getInfectionManager();
                if (inf != null) {
                    infected = inf.isInfected(p.getUniqueId());
                    if (infected) infRemain = Math.max(0L, inf.getRemainingSeconds(p.getUniqueId()));
                }
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("xApocalypse", ex);
                xaAvail = false;
            }
        }

        boolean adAvail = false, adUser = false;
        int activeDrops = 0;
        String nearestDrop = "";
        long nextSupplySec = -1L;
        if (isPluginEnabled("AirdropPro")) {
            try {
                var res = AirdropHook.read(plugin, p);
                adAvail = res.available();
                adUser = p.hasPermission("airdrop.user");
                activeDrops = res.activeCount();
                nearestDrop = res.nearestSummary();
            } catch (RuntimeException | LinkageError ex) {
                warnOnce("AirdropPro", ex);
            }
        }
        if (supplies != null) {
            try { nextSupplySec = supplies.secondsUntil(difficulty); }
            catch (RuntimeException ex) { warnOnce("SupplyEvents", ex); }
        }

        String claimLabel = "";
        if (isPluginEnabled("LandClaimPlugin")) {
            try { claimLabel = LandClaimHook.claimLabelAt(p.getLocation()); }
            catch (RuntimeException | LinkageError ex) { warnOnce("LandClaimPlugin", ex); }
        }

        return new HandbookSnapshot.IntelSummary(
                xaAvail, bmEnabled, bmActive, bmForced, daysUntilBm,
                infected, infRemain, adAvail, adUser, activeDrops, nearestDrop, nextSupplySec, claimLabel
        );
    }

    private NoticeFeed.Snapshot readNotices(NoticeFeed notices, boolean forceRefresh) {
        if (notices == null) return null;
        try { return notices.snapshot(forceRefresh); }
        catch (RuntimeException ex) { warnOnce("NoticeFeed", ex); return null; }
    }

    private boolean readTpaAvailable(Player p) {
        try {
            Plugin tp = plugin.getServer().getPluginManager().getPlugin("TPHandler");
            return tp != null && tp.isEnabled() && tp.getConfig().getBoolean("tpa.enabled", true) && p.hasPermission("tphandler.tpa");
        } catch (RuntimeException ex) {
            warnOnce("TPHandler", ex);
            return false;
        }
    }

    /**
     * Verifies via public PluginCommand.getExecutor() API (zero private reflection) that
     * WastelandTPGuard's Camp actually took over /camp, /home, and /sethome.
     * When Guard logs CAMP_DISABLED and runs camp.close(), home/sethome revert to TPHandler's
     * executors (or camp reverts to Guard itself), so this returns false fail-closed.
     */
    static boolean isCampExecutorActive(
            Plugin guard,
            PluginCommand campCmd,
            PluginCommand homeCmd,
            PluginCommand setHomeCmd) {
        if (guard == null || !guard.isEnabled()) return false;
        if (campCmd == null || homeCmd == null || setHomeCmd == null) return false;
        return isCampExecutorActive(
                true, guard, guard.getClass().getClassLoader(),
                campCmd.getExecutor(), homeCmd.getExecutor(), setHomeCmd.getExecutor());
    }

    static boolean isCampExecutorActive(
            boolean guardEnabled,
            Object guardInstance,
            ClassLoader guardLoader,
            CommandExecutor campExec,
            CommandExecutor homeExec,
            CommandExecutor setExec) {
        if (!guardEnabled || guardInstance == null || guardLoader == null) return false;
        if (campExec == null || campExec == guardInstance) return false;
        return campExec == homeExec
                && campExec == setExec
                && campExec.getClass().getClassLoader() == guardLoader;
    }

    private boolean readCampAvailable(Player p) {
        if (!p.hasPermission("wasteland.camp")) return false;
        try {
            Plugin guard = plugin.getServer().getPluginManager().getPlugin("WastelandTPGuard");
            Plugin tp = plugin.getServer().getPluginManager().getPlugin("TPHandler");
            if (guard == null || !guard.isEnabled() || tp == null || !tp.isEnabled()) return false;
            if (tp.getConfig().getBoolean("home.enabled", true)) return false;
            if (!(guard instanceof JavaPlugin guardPlugin) || !(tp instanceof JavaPlugin tpPlugin)) return false;
            return isCampExecutorActive(
                    guardPlugin,
                    guardPlugin.getCommand("camp"),
                    tpPlugin.getCommand("home"),
                    tpPlugin.getCommand("sethome"));
        } catch (RuntimeException | LinkageError ex) {
            warnOnce("CampAvailability", ex);
            return false;
        }
    }

    /** Isolated Slimefun hook so class loading never occurs if Slimefun is disabled. */
    private static final class SlimefunHook {
        static boolean isWorldEnabled(World w) {
            return w != null && Slimefun.getWorldSettingsService().isWorldEnabled(w);
        }

        static boolean isJegCompatible(Plugin jegPlugin) {
            try {
                var guide = Slimefun.getRegistry().getSlimefunGuide(SlimefunGuideMode.SURVIVAL_MODE);
                if (guide == null || SlimefunGuide.getItem(SlimefunGuideMode.SURVIVAL_MODE) == null) return false;
                if (jegPlugin == null) return true;
                try {
                    var rejected = jegPlugin.getClass().getMethod("isRejectedIncompleteRuntime").invoke(jegPlugin);
                    if (Boolean.TRUE.equals(rejected)) return false;
                } catch (ReflectiveOperationException ignored) {
                    // Older/newer JEG without this diagnostic method still checked by installed guide class below.
                }
                return guide.getClass().getName().startsWith("com.balugaq.jeg.");
            } catch (RuntimeException | LinkageError ex) {
                return false;
            }
        }

        private static boolean isRealSurvivalGuideBook(ItemStack item, ItemStack survivalTemplate, ItemStack cheatTemplate) {
            if (item == null || item.getType() != Material.ENCHANTED_BOOK || survivalTemplate == null) return false;
            if (cheatTemplate != null && SlimefunUtils.isItemSimilar(item, cheatTemplate, true, false)) return false;
            return SlimefunUtils.isItemSimilar(item, survivalTemplate, false, false);
        }

        static ItemStack findSurvivalGuideBook(Player p) {
            ItemStack survivalTemplate = SlimefunGuide.getItem(SlimefunGuideMode.SURVIVAL_MODE);
            if (survivalTemplate == null) return null;
            ItemStack cheatTemplate = null;
            try { cheatTemplate = SlimefunGuide.getItem(SlimefunGuideMode.CHEAT_MODE); } catch (RuntimeException ignored) {}
            for (ItemStack item : p.getInventory().getStorageContents()) {
                if (isRealSurvivalGuideBook(item, survivalTemplate, cheatTemplate)) return item;
            }
            ItemStack offhand = p.getInventory().getItemInOffHand();
            if (isRealSurvivalGuideBook(offhand, survivalTemplate, cheatTemplate)) return offhand;
            return null;
        }

        static boolean openWithOwnedBook(Player p, Plugin jegPlugin) {
            if (!isWorldEnabled(p.getWorld())) return false;
            if (jegPlugin != null && !isJegCompatible(jegPlugin)) return false;
            ItemStack book = findSurvivalGuideBook(p);
            if (book == null) return false;
            boolean profileLoaded = PlayerProfile.find(p).isPresent();
            // Mirror native SlimefunGuideListener.onInteract path:
            // JEG listens on SlimefunGuideOpenEvent, cancels it, and opens its SurvivalGuideImplementation.
            // If JEG is not installed, SlimefunGuide.openGuide(p, SURVIVAL_MODE) opens vanilla Slimefun survival guide.
            SlimefunGuideOpenEvent event = new SlimefunGuideOpenEvent(p, book, SlimefunGuideMode.SURVIVAL_MODE);
            Bukkit.getPluginManager().callEvent(event);
            if (!event.isCancelled()) {
                if (jegPlugin != null) return false; // JEG enabled yet did not handle event reliably -> fallback hint
                SlimefunGuide.openGuide(p, SlimefunGuideMode.SURVIVAL_MODE);
                return true;
            }
            if (jegPlugin == null) return false; // Cancelled by another plugin when JEG absent
            // When PlayerProfile is already loaded, JEG opens a chest menu synchronously;
            // if no chest inventory opened, JEG failed internally -> fall back cleanly to native hint.
            if (profileLoaded) {
                var top = p.getOpenInventory().getTopInventory();
                if (top == null || top.getType() == InventoryType.CRAFTING || top.getType() == InventoryType.PLAYER) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Isolated soft hook for AirdropPro. Never loaded if AirdropPro is absent. */
    private static final class AirdropHook {
        record Result(boolean available, int activeCount, String nearestSummary) {}

        static Result read(WastelandProgression wp, Player p) {
            Plugin raw = wp.getServer().getPluginManager().getPlugin("AirdropPro");
            if (!(raw instanceof AirdropProPlugin ap) || !ap.isEnabled()) return new Result(false, 0, "");
            var mgr = ap.getAirdropManager();
            if (mgr == null) return new Result(false, 0, "");
            var drops = mgr.getActiveDrops();
            int count = drops == null ? 0 : drops.size();
            String summary = "";
            if (count > 0) {
                var nearest = mgr.findNearestDrop(p);
                if (nearest != null) {
                    String coords = nearest.getFormattedCoords();
                    String state = nearest.isUnlocked() ? "已解锁" : "解锁剩余 " + Math.max(0, nearest.getRemainingLockSeconds()) + " 秒";
                    summary = nearest.getTier().name() + " · " + coords + "（" + state + "）";
                }
            }
            return new Result(true, count, summary);
        }
    }

    /**
     * Evaluates LandClaimPlugin's native permission gate without sending any chat message:
     * mirrors GuiHelper.checkPermission() by checking ConfigManager.useSeparatePremission() first;
     * when false, native LandClaimPlugin allows the command (still enforcing its own combat/role checks);
     * when true, requires landclaim.admin or the specific permission node.
     * Fail-closed (returns false) if LandClaimPlugin is disabled, config unavailable, or any error occurs.
     */
    static boolean allowsLandClaimPermission(boolean separatePermissions, boolean hasAdmin, boolean hasNode) {
        return !separatePermissions || hasAdmin || hasNode;
    }

    boolean hasLandClaimCommandPermission(Player p, String node) {
        if (p == null || node == null || node.isBlank() || !isPluginEnabled("LandClaimPlugin")) return false;
        try {
            return LandClaimHook.hasCommandPermission(plugin, p, node);
        } catch (RuntimeException | LinkageError ex) {
            warnOnce("LandClaimPerm", ex);
            return false;
        }
    }

    /** Isolated soft hook for LandClaimPlugin. Never loaded if LandClaimPlugin is absent. */
    private static final class LandClaimHook {
        static boolean hasCommandPermission(WastelandProgression wp, Player p, String node) {
            Plugin raw = wp.getServer().getPluginManager().getPlugin("LandClaimPlugin");
            if (!(raw instanceof org.ayosynk.landClaimPlugin.LandClaimPlugin lc) || !lc.isEnabled()) return false;
            var cm = lc.getConfigManager();
            if (cm == null) return false;
            boolean separate = cm.useSeparatePremission();
            return allowsLandClaimPermission(separate, p.hasPermission("landclaim.admin"), p.hasPermission(node));
        }

        static String claimLabelAt(Location loc) {
            if (loc == null) return "";
            LandClaimAPI api = LandClaimAPI.getInstance();
            if (api == null) return "";
            var claim = api.getClaimAt(loc);
            if (claim == null) return "荒野（未认领）";
            if (claim.isAdminClaim()) return "公共保护区";
            String name = claim.getName();
            return (name == null || name.isBlank()) ? "已认领领地" : "领地 · " + name;
        }
    }
}
