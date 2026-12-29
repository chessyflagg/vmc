package io.wasteland.progression;

import io.wasteland.progression.season.SeasonCompletionSource;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/**
 * Lightweight stateless clickable text menu used only while SEASON_ACTIVE is booted.
 * Never reads/writes CampaignLedger, never opens legacy HandbookController/CampaignMenu
 * inventory state, never exposes console/admin commands or internal QA IDs. All buttons
 * are SUGGEST-only so a player must review/confirm before any real command executes as
 * their own identity.
 */
final class SeasonEntryMenu {
    private final SeasonCompletionSource completion;
    private final boolean rewardsServiceReady;
    private final boolean typedServiceReady;
    private final boolean c4SupportReady;
    private final boolean nativeC1Ready;
    private final boolean mutationsAuthorized;
    private final Predicate<UUID> whitelisted;
    private final boolean claimIndependentOfTasks;
    private final boolean taskActionsReady;
    private Consumer<Player> nextView; private ToIntFunction<UUID> pendingCount; private Consumer<Player> landView, guideView, activityView, rewardView, travelView, regionView;

    /** Existing QA-compatible constructor: behavior is preserved exactly. */
    SeasonEntryMenu(
            SeasonCompletionSource completion,
            boolean rewardsServiceReady,
            boolean typedServiceReady,
            boolean c4SupportReady,
            boolean nativeC1Ready,
            boolean mutationsAuthorized,
            Predicate<UUID> whitelisted) {
        this(completion, rewardsServiceReady, typedServiceReady, c4SupportReady, nativeC1Ready,
                mutationsAuthorized, whitelisted, false, nativeC1Ready);
    }

    /**
     * P3-103 explicit menu policy. QA keeps the 7-arg constructor above. Production passes
     * {@code mutationsAuthorized=true}, the real-player predicate from {@code SeasonActivationContext},
     * {@code claimIndependentOfTasks=true} (rewards work before the production task engines are wired) and
     * {@code taskActionsReady=false} until real production task actions exist (no fake buttons).
     */
    SeasonEntryMenu(
            SeasonCompletionSource completion,
            boolean rewardsServiceReady,
            boolean typedServiceReady,
            boolean c4SupportReady,
            boolean nativeC1Ready,
            boolean mutationsAuthorized,
            Predicate<UUID> whitelisted,
            boolean claimIndependentOfTasks,
            boolean taskActionsReady) {
        this.completion = completion;
        this.rewardsServiceReady = rewardsServiceReady;
        this.typedServiceReady = typedServiceReady;
        this.c4SupportReady = c4SupportReady;
        this.nativeC1Ready = nativeC1Ready;
        this.mutationsAuthorized = mutationsAuthorized;
        this.whitelisted = whitelisted == null ? id -> false : whitelisted;
        this.claimIndependentOfTasks = claimIndependentOfTasks;
        this.taskActionsReady = taskActionsReady;
    }

    SeasonEntryMenu actionProviders(Consumer<Player> nextView, ToIntFunction<UUID> pendingCount,
            Consumer<Player> landView, Consumer<Player> guideView) {
        this.nextView=nextView; this.pendingCount=pendingCount; this.landView=landView; this.guideView=guideView;
        return this;
    }
    SeasonEntryMenu productionViews(Consumer<Player> activity,Consumer<Player> rewards,Consumer<Player> travel){
        this.activityView=activity;this.rewardView=rewards;this.travelView=travel;return this;
    }
    private java.util.function.BiConsumer<Player,ActionDashboard.Page> dashboard;
    private Consumer<Player> contributionView,chapterRewardView,collectionView;
    private java.util.function.BiConsumer<Player,String> trackProvider;
    SeasonEntryMenu trackingProvider(java.util.function.BiConsumer<Player,String> v){trackProvider=v;return this;}
    SeasonEntryMenu detailProviders(Consumer<Player> c,Consumer<Player> r,Consumer<Player> x){contributionView=c;chapterRewardView=r;collectionView=x;return this;}
    SeasonEntryMenu dashboardProvider(java.util.function.BiConsumer<Player,ActionDashboard.Page> d){dashboard=d;return this;}
    SeasonEntryMenu regionView(Consumer<Player> view){this.regionView=view;return this;} private static final List<String> ALL_SUBS = List.of("start", "world", "regions", "rewards", "help", "more", "land", "guide","activities","travel","text","tasks","today","events","tech","contribution","chapterrewards","collection","track","book","ranks","chapters");
    private static final List<String> MORE_SUBS = List.of("next", "donate", "deliver", "verify", "report", "defense", "back");

    boolean playerAuthorized(Player p) {
        return p != null && mutationsAuthorized && whitelisted.test(p.getUniqueId());
    }

    boolean playerMayUseMore(Player p) {
        return playerAuthorized(p) && taskActionsReady && completion.trackedChapters().stream().anyMatch(completion::isChapterOpen);
    }

    boolean playerMayClaim(Player p) {
        return (claimIndependentOfTasks ? playerAuthorized(p) : playerMayUseMore(p)) && rewardsServiceReady;
    }

    boolean playerMayCoupons(Player p) {
        return playerMayClaim(p) && typedServiceReady;
    }

    boolean playerMayDefense(Player p) {
        boolean authorizedBase = claimIndependentOfTasks ? playerAuthorized(p) : playerMayUseMore(p);
        return authorizedBase && c4SupportReady && completion.isChapterOpen(4) && completion.currentActiveStage(4)==3;
    }

    List<String> tab(CommandSender s, String[] args) {
        if (!(s instanceof Player) || !s.hasPermission(MenuPolicy.PERM_MENU) || args == null || args.length == 0) return List.of();
        String root = args[0] == null ? "" : args[0].toLowerCase(Locale.ROOT);
        if (args.length == 1) {
            String pfx = root;
            boolean player = s instanceof Player;
            boolean more = player && playerMayUseMore((Player) s);
            return ALL_SUBS.stream()
                    .filter(x -> !x.equals("more") || more)
                    .filter(x -> !x.equals("land") || landView != null)
                    .filter(x -> !x.equals("guide") || guideView != null)
                    .filter(x -> !x.equals("activities") || activityView != null)
                    .filter(x -> !Set.of("tasks","today","events","tech","book","ranks","chapters").contains(x)||dashboard!=null)
                    .filter(x -> !x.equals("contribution")||contributionView!=null)
                    .filter(x -> !x.equals("chapterrewards")||chapterRewardView!=null)
                    .filter(x -> !x.equals("collection")||collectionView!=null)
                    .filter(x -> !x.equals("track")||trackProvider!=null)
                    .filter(x -> !x.equals("travel") || travelView != null).filter(x -> !x.equals("regions") || regionView != null)
                    .filter(x -> x.startsWith(pfx))
                    .toList();
        }
        if (args.length == 2) {
            String pfx = args[1] == null ? "" : args[1].toLowerCase(Locale.ROOT);
            switch (root) {
                case "more": {
                    if (!(s instanceof Player p) || !playerMayUseMore(p)) return List.of();
                    boolean def = playerMayDefense(p);
                    return MORE_SUBS.stream()
                            .filter(x -> !x.equals("defense") || def)
                            .filter(x -> x.startsWith(pfx))
                            .toList();
                }
                case "rewards": {
                    List<String> base = new ArrayList<>(List.of("list"));
                    if (typedServiceReady) base.add("coupons");
                    if (s instanceof Player p && playerMayClaim(p)) base.add("claim");
                    return base.stream().filter(x -> x.startsWith(pfx)).toList();
                }
                case "track": return trackProvider==null?List.of():List.of("off").stream().filter(x->x.startsWith(pfx)).toList();
                case "help":
                    return List.of("core","common","full").stream().filter(x -> x.startsWith(pfx)).toList();
                default:
                    return List.of();
            }
        }
        return List.of();
    }

    boolean handle(CommandSender s, String[] a) {
        if (!s.hasPermission(MenuPolicy.PERM_MENU)) {
            send(s, "§c你没有权限使用幸存者手册。");
            return true;
        }
        if (a != null && a.length > 2) {
            send(s, "§e参数无效；" + menuUsage(s));
            return true;
        }
        String sub = (a == null || a.length == 0 || a[0] == null || a[0].isBlank()) ? "start" : a[0].toLowerCase(Locale.ROOT);
        boolean textOnly=sub.equals("text")&&a!=null&&a.length==1;
        if(textOnly)sub="start";
        if(!textOnly&&dashboard!=null&&s instanceof Player p&&(a==null||a.length<=1)){
            ActionDashboard.Page page=switch(sub){case "start"->ActionDashboard.Page.HOME;case "tasks"->ActionDashboard.Page.TASKS;
                case "today"->ActionDashboard.Page.DAILY;case "events"->ActionDashboard.Page.EVENTS;case "tech"->ActionDashboard.Page.TECH;default->null;};
            if(page!=null){dashboard.accept(p,page);return true;}
        }
        if(Set.of("tasks","today","events","tech").contains(sub)){send(s,"§e请在游戏内通过 /menu 打开该入口。");return true;}
        if(sub.equals("track")){
            if(s instanceof Player p&&trackProvider!=null)trackProvider.accept(p,a!=null&&a.length==2?a[1]:"");
            else send(s,"§e此入口仅限在线玩家。");return true;
        }
        if(Set.of("contribution","chapterrewards","collection").contains(sub)){
            Consumer<Player> provider=switch(sub){case "contribution"->contributionView;case "chapterrewards"->chapterRewardView;default->collectionView;};
            if(s instanceof Player p&&provider!=null&&a!=null&&a.length==1)provider.accept(p);else send(s,"§e该入口仅限在线玩家。");
            return true;
        }
        if (!ALL_SUBS.contains(sub)) {
            send(s, "§e" + menuUsage(s));
            return true;
        }
        if (sub.equals("more")) {
            if (!(s instanceof Player p)) {
                send(s, "§e/menu more 仅限在线玩家；控制台请使用 /wq status 或 /wq rewards 汇总。");
                return true;
            }
            if (!playerMayUseMore(p)) {
                send(p, "§7当前没有可用的更多操作入口。");
                return true;
            }
            String action = a.length >= 2 && a[1] != null ? a[1].toLowerCase(Locale.ROOT) : "";
            return renderMore(p, action);
        }
        if(sub.equals("world")){if(s instanceof Player p&&a.length==1){p.performCommand("wq status");return true;}send(s,"§e请使用 /wq status 查看世界进度。");return true;} if(sub.equals("regions")){if(s instanceof Player p&&a.length==1&&regionView!=null){regionView.accept(p);return true;}send(s,"§e区域入口暂不可用，请查看 /wq regions。");return true;} if(sub.equals("activities")||sub.equals("travel")){
            if(!(s instanceof Player p)||!playerAuthorized(p)){send(s,"§e此入口仅限已授权的玩家。");return true;}
            var view=sub.equals("activities")?activityView:travelView;if(view!=null)view.accept(p);else send(p,"§7当前入口尚未开放。");return true;
        }
        if(sub.equals("land")||sub.equals("guide")){
            if(!(s instanceof Player p)){send(s,"§e此入口仅限玩家。");return true;}
            var view=sub.equals("land")?landView:guideView; if(view!=null)view.accept(p);else send(p,"§7当前入口无可用内容。");return true;
        }
        if (sub.equals("start")) return renderStart(s);
        if (sub.equals("help")) return renderHelp(s);
        return renderRewards(s, a);
    }

    private String menuUsage(CommandSender s) {
        List<String> options = new ArrayList<>(List.of("start", "world", "rewards", "help", "text"));
        if(dashboard!=null&&s instanceof Player)options.addAll(List.of("tasks","today","events","tech","contribution","chapterrewards","collection"));
        if (s instanceof Player p) {
            if (playerMayUseMore(p)) options.add("more");
            if (landView != null) options.add("land");
            if (guideView != null) options.add("guide"); if(regionView!=null)options.add("regions");
            if(activityView!=null)options.add("activities");if(travelView!=null)options.add("travel");
        }
        return "用法：/menu [" + String.join("|", options) + "]";
    }

    private boolean renderStart(CommandSender s) {
        int era = completion.currentEra();
        int done = 0;
        int activeCh = -1;
        for (Integer ch : completion.trackedChapters()) {
            if (completion.isChapterCompleted(ch)) done++;
            else if (activeCh < 0 && completion.isChapterOpen(ch)) activeCh = ch;
        }
        int nextCh = completion.nextChapterToOpen();
        StringBuilder head = new StringBuilder("§6【废土复兴 · 新赛季】§f 第 " + Math.min(4, era + 1) + "/4 时代 · 已完成篇章 " + done);
        if (activeCh > 0) head.append(" · 当前篇章 ").append(activeCh);
        else if (nextCh > 0) head.append(" · 待开放篇章 ").append(nextCh);
        if (completion.isEraReadyToAdvance()) head.append(" §a本时代目标已完成");
        s.sendMessage(head.toString());
        if (s instanceof Player p && playerMayUseMore(p) && nextView != null && activeCh > 0) {
            p.sendMessage("§6当前行动"); nextView.accept(p);
        } else if (s instanceof Player p && nativeC1Ready && activeCh > 0) {
            navigate(p,"当前任务下一步 /wq next","查看实际开放目标","/wq next");
        }
        navigate(s, "世界进度总览", "查看全部时代与章节", "/wq status"); if(s instanceof Player p&&regionView!=null)navigate(p,"区域复兴","查看已探明区域及目标","/menu regions");
        if (s instanceof Player p && rewardsServiceReady) {
            int pending=pendingCount==null?-1:pendingCount.applyAsInt(p.getUniqueId());
            String rewardLabel=pending>=0?"待领奖励："+pending+" 项":"本人奖励";
            navigate(p,rewardLabel+" /menu rewards","查看本人实际回执与权益，不自动领取","/menu rewards");
        }
        if(s instanceof Player p && playerMayDefense(p) && completion.isChapterOpen(4) && completion.currentActiveStage(4)==3)
            navigate(p,"当前据点防守","查看已开放防守入口和战况","/wq defense status");
        if(s instanceof Player p && activityView!=null && playerAuthorized(p))navigate(p,"今日行动","查看个人委托、当前可参与活动","/menu activities");
        if(s instanceof Player p && guideView!=null)navigate(p,"新手行动引导","按个人进度找到下一项操作","/menu guide");
        if(s instanceof Player p && landView!=null)navigate(p,"我的领地","剩余额度、成员和传送点管理","/menu land");
        if(s instanceof Player p && travelView!=null && playerAuthorized(p))navigate(p,"交通权益券 /menu travel","查看本人券余额、可达公共站点、锁定原因与坐标券用法","/menu travel");
        navigate(s,"中文指令查询 /cmd","常用与完整索引","/cmd");
        if(s instanceof Player p && playerMayUseMore(p))navigate(p,"更多操作","查看当前已开放的操作入口","/menu more");
        return true;
    }

    private boolean renderHelp(CommandSender s) {
        s.sendMessage("§6【玩法与指令】§7输入 /cmd 或点击下方查询，不会自动执行玩法命令。");
        suggest(s, "/cmd 入门", "§7常用入口与常用指令", "/cmd ");
        suggest(s, "世界与任务", "§7查看 /wq status、/wq next、/wq rewards 等用法", "/cmd common");
        suggest(s, "完整玩家指令", "§7查看全部中文分类", "/cmd full");
        if(s instanceof Player p&&p.hasPermission("corelib.catalog")&&org.bukkit.Bukkit.getPluginManager().isPluginEnabled("DefCoreLib"))
            suggest(p,"动力机械配方目录","§7查看真实原生机械配方；中文或英文搜索","/defcorelib catalog");
        if (travelView != null && s instanceof Player p && playerAuthorized(p)) {
            suggest(p, "交通权益 /menu travel", "§7查看航线/坐标券余额、可达站点与直接确认方式", "/menu travel");
        }
        return true;
    }

    private boolean renderRewards(CommandSender s, String[] a) {
        if(s instanceof Player p&&rewardView!=null&&playerMayClaim(p)&&(a==null||a.length<=1||"list".equalsIgnoreCase(a[1]))){rewardView.accept(p);if(travelView!=null)navigate(p,"使用交通权益券","查看当前可达公共站点及券余额","/menu travel");return true;}
        if (!(s instanceof Player)) {
            send(s, "§e/menu rewards 仅供玩家查看；控制台请使用 /wq rewards 汇总。");
            return true;
        }
        String action = a != null && a.length >= 2 && a[1] != null ? a[1].toLowerCase(Locale.ROOT) : "";
        if (action.isBlank()) {
            s.sendMessage("§6【奖励与权益】§7仅显示本人可用入口；不会自动领取或发放。");
            if (rewardsServiceReady) navigate(s, "查看本人奖励记录", "查看本人回执", "/wq rewards");
            else s.sendMessage("§8当前奖励记录入口未接入。");
            if (typedServiceReady && s instanceof Player p && playerMayClaim(p)) {
                navigate(p, "本人账户权益券", "查看余额", "/wq coupons");
                suggest(p, "领奖入口（需确认）", "§7填入 /wq claim 后自行补全并确认", "/wq claim ");
            } else if (!typedServiceReady) {
                s.sendMessage("§8账户权益券入口当前未启用。");
            } else if (s instanceof Player) {
                s.sendMessage("§8账户权益券与领奖入口需满足当前领取条件后开放。");
            }
            return true;
        }
        if (action.equals("coupons")) {
            if (!typedServiceReady) { send(s, "§7账户权益券入口当前未开放。"); return true; }
            if (s instanceof Player p && !playerMayClaim(p)) { send(p, "§7账户权益券需要满足当前领取条件后开放。"); return true; }
            send(s, "§e请点击填入或手动输入后确认；菜单不会自动查询或写入：");
            suggest(s, "填入 /wq coupons", "§7只填入指令名，不会自动执行", "/wq coupons");
            return true;
        }
        if (action.equals("claim")) {
            if (!(s instanceof Player p)) { send(s, "§e该入口仅限在线玩家；控制台请使用 /wq rewards 汇总。"); return true; }
            if (!playerMayClaim(p)) { send(p, "§7领奖入口当前未开放，可先 /wq rewards 查看本人记录。"); return true; }
            send(p, "§e领奖属于敏感操作，菜单不会自动提交；请手动输入或点击填入后再确认：");
            suggest(p, "填入 /wq claim", "§7只填入指令名，不会自动领取", "/wq claim ");
            return true;
        }
        if (action.equals("list")) {
            if (!rewardsServiceReady) { send(s, "§7当前奖励记录入口未接入。"); return true; }
            send(s, "§e请点击填入或手动输入后确认；菜单不会自动查询或写入：");
            suggest(s, "填入 /wq rewards", "§7只填入指令名，不会自动执行", "/wq rewards");
            return true;
        }
        send(s, "§e未知奖励子入口。用法：/menu rewards [list|claim]");
        return true;
    }

    private boolean renderMore(Player p, String action) {
        if (action.isBlank()) {
            send(p, "§6【更多操作】§7以下入口仅按当前身份权限展示，均不会自动执行。");
            suggest(p, "查看下一步 /wq next", "§7点击填入后自行确认", "/wq next");
            suggest(p, "提交物资 donate", "§7点击填入 /wq donate 并补全参数", "/wq donate ");
            suggest(p, "交付物资 deliver", "§7点击填入 /wq deliver 并补全参数", "/wq deliver ");
            suggest(p, "实地核验 verify", "§7点击填入 /wq verify 并补全参数", "/wq verify ");
            suggest(p, "调查登记 report", "§7点击填入 /wq report 并补全参数", "/wq report ");
            if (playerMayDefense(p)) suggest(p, "防守入口", "§7查看当前可用的防守入口", "/menu more defense");
            suggest(p, "返回主菜单", "§7回到 /menu", "/menu start");
            return true;
        }
        switch (action) {
            case "defense":
                if (!playerMayDefense(p)) { send(p, "§7防守入口当前未开放。"); return true; }
                send(p, "§e防守入口不会自动进入；请点击填入或手动输入后确认：");
                suggest(p, "填入 /wq defense", "§7只填入指令，不自动执行", "/wq defense ");
                return true;
            case "next":
                send(p, "§e下一步入口不会自动执行；请点击填入或手动输入后确认：");
                suggest(p, "填入 /wq next", "§7只填入指令，不自动执行", "/wq next");
                return true;
            case "donate":
            case "deliver":
            case "verify":
            case "report":
                send(p, "§e该操作需要你补充目标并确认，菜单不会自动提交：");
                suggest(p, "填入 /wq " + action, "§7只填入指令，不自动执行", "/wq " + action + " ");
                return true;
            case "back":
                return renderStart(p);
            default:
                send(p, "§e未知入口。用法：/menu more");
                return true;
        }
    }

    /** Only constant, read-only/navigation commands may run on click; all mutations remain suggestions. */
    private static void navigate(CommandSender s,String label,String hover,String command){
        if(!Set.of("/wq next","/wq status","/wq rewards","/wq coupons","/wq defense status","/menu rewards","/menu more","/menu guide","/menu land","/menu travel","/menu activities","/menu regions","/menu start","/cmd","/cmd common","/cmd full","/claim menu","/claim info").contains(command))throw new IllegalArgumentException("not navigation");
        s.sendMessage(Component.text("["+label+"]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(command)).hoverEvent(HoverEvent.showText(Component.text(hover))));
    }
    private static void suggest(CommandSender s, String label, String hover, String command) {
        s.sendMessage(Component.text("[" + label + "] ", NamedTextColor.AQUA)
                .clickEvent(ClickEvent.suggestCommand(command))
                .hoverEvent(HoverEvent.showText(Component.text(hover))));
    }

    private static void send(CommandSender s, String text) {
        s.sendMessage(text);
    }

}
