package io.wasteland.progression;

import io.wasteland.progression.season.SeasonCompletionSource;
import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;

/** Production-only on-demand action dashboard. Native handlers own all actual game actions. */
final class ActionDashboard implements Listener {
    enum Page { HOME,TASKS,TASK_RECORDS,DAILY,EVENTS,TECH,EQUIPMENT,INDUSTRIAL_ROUTES,AIRDROP,INFO }
    enum Kind { PAGE,NAV,QUEST,EVENT,WORKSHOP_DEFENSE,BOSS_CHALLENGE,NEWYEAR_SIGNIN,INCIDENT_DISPATCH,WORLD_TRACK,FEATURE,LINK,INDUSTRY_CLAIM,INDUSTRY_REGISTER,INDUSTRY_CARGO }
    record Action(Kind kind,String key,int page) {}
    record WorldSummary(String title,String detail,boolean paused) {}
    record Snapshot(NativeQuestViews.View quests,List<Expansion.ActivityView> activities,
                    WorldSummary world,int pending,boolean ready,boolean land,boolean regions,boolean travel) {}
    private static final Set<String> NAV=Set.of("menu text","menu world","wq next","menu guide","menu land","menu regions",
        "menu activities","menu rewards","menu travel","menu help","menu contribution","menu chapterrewards","menu collection","menu book","cmd","sfzh","sf guide","defcorelib catalog","wq titles","pets","ns","wq resource return","wq resource return-contact","wq resource");
    private static final int[] CARDS={10,11,12,13,14,15,16,19,20,21,22,23,24,25,28,29,30,31,32,33,34};
    private final WastelandProgression plugin;
    private final NamespacedKey bookKey,bookIssued,trackKey;
    private final ChapterHandbook worldMenu;
    ActionDashboard(WastelandProgression p){
        plugin=p;bookKey=new NamespacedKey(p,"survivor_handbook_v1");bookIssued=new NamespacedKey(p,"survivor_handbook_issued_v1");
        trackKey=new NamespacedKey(p,ActivityTracking.TRACK_KEY);
        worldMenu=new ChapterHandbook(p);Bukkit.getPluginManager().registerEvents(worldMenu,p);
    }
    boolean handleMenuShortcut(Player p,String raw){
        String sub=raw.toLowerCase(Locale.ROOT);
        if(Set.of("airdrop","info").contains(sub)&&p.hasPermission(MenuPolicy.PERM_MENU)&&plugin.dashboardPlayerAllowed(p)){open(p,sub.equals("airdrop")?Page.AIRDROP:Page.INFO,0);return true;}
        if(!Set.of("book","world","chapters","ranks","contribution","chapterrewards","rewards","travel","collection","land","regions","activities").contains(sub))return false;
        if(!p.hasPermission(MenuPolicy.PERM_MENU)||!plugin.dashboardPlayerAllowed(p))return false;
        if(sub.equals("book")){giveBook(p,true);return true;}
        if(plugin.chapterDashboardData()==null)return false;
        worldMenu.openShortcut(p,sub);return true;
    }
    boolean isBook(ItemStack i){
        return i!=null&&i.getType()==Material.KNOWLEDGE_BOOK&&i.hasItemMeta()&&Byte.valueOf((byte)1).equals(i.getItemMeta().getPersistentDataContainer().get(bookKey,PersistentDataType.BYTE));
    }
    private boolean hasBook(Player p){for(var item:p.getInventory().getContents())if(isBook(item))return true;return false;}
    private void giveBook(Player p,boolean tell){
        if(!p.isOnline()||p.isDead()||!p.hasPermission(MenuPolicy.PERM_MENU)||!plugin.dashboardPlayerAllowed(p)||p.isOp()||p.getGameMode()!=GameMode.SURVIVAL)return;
        if(hasBook(p)){p.getPersistentDataContainer().set(bookIssued,PersistentDataType.BYTE,(byte)1);if(tell)p.sendMessage("§a你已经拥有幸存者手册。");return;}
        if(p.getInventory().firstEmpty()<0){if(tell)p.sendMessage("§e背包已满，腾出一格后输入 /menu book 免费领取。");return;}
        ItemStack item=new ItemStack(Material.KNOWLEDGE_BOOK);var meta=item.getItemMeta();
        meta.displayName(t("幸存者手册",NamedTextColor.GOLD));meta.lore(lines("手持右键打开行动面板","箱子等交互方块：蹲下右键打开手册","也可使用 /menu 打开","遗失后 /menu book 免费补领"));
        meta.getPersistentDataContainer().set(bookKey,PersistentDataType.BYTE,(byte)1);item.setItemMeta(meta);
        if(p.getInventory().addItem(item).isEmpty()){
            p.getPersistentDataContainer().set(bookIssued,PersistentDataType.BYTE,(byte)1);p.saveData();
            p.sendMessage("§a已领取幸存者手册，手持右键打开。");
        }
    }
    @EventHandler(priority=EventPriority.MONITOR) public void bookJoin(PlayerJoinEvent e){
        Player p=e.getPlayer();Bukkit.getScheduler().runTaskLater(plugin,()->{if(p.isOnline()&&!p.getPersistentDataContainer().has(bookIssued,PersistentDataType.BYTE))giveBook(p,false);},20L);
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void bookInteract(PlayerInteractEvent e){
        // Keep the existing item-use denial for both hands, preventing vanilla consumption.
        if(!isBook(e.getItem()))return;
        var action=e.getAction();
        if(action!=org.bukkit.event.block.Action.RIGHT_CLICK_AIR&&action!=org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK)return;
        e.setUseItemInHand(org.bukkit.event.Event.Result.DENY);
        Player p=e.getPlayer();
        var block=e.getClickedBlock();
        boolean interactive=block!=null&&block.getType().isInteractable();
        if(!opensHandbook(action,e.getHand(),interactive,e.useInteractedBlock()==org.bukkit.event.Event.Result.DENY,p.isSneaking()))return;
        if(!p.hasPermission(MenuPolicy.PERM_MENU)||!plugin.dashboardPlayerAllowed(p))return;
        // Normal chest/workbench etc. interactions retain priority; sneaking explicitly selects the book.
        if(interactive&&p.isSneaking())e.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
        Bukkit.getScheduler().runTask(plugin,()->{
            if(!p.isOnline()||p.isDead())return;
            var type=p.getOpenInventory().getType();
            if(type==org.bukkit.event.inventory.InventoryType.CRAFTING||type==org.bukkit.event.inventory.InventoryType.CREATIVE)open(p,Page.HOME,0);
        });
    }
    static boolean opensHandbook(org.bukkit.event.block.Action action,EquipmentSlot hand,boolean interactive,boolean blockDenied,boolean sneaking){
        if(hand!=EquipmentSlot.HAND)return false;
        if(action==org.bukkit.event.block.Action.RIGHT_CLICK_AIR)return true;
        return action==org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK&&!blockDenied&&(!interactive||sneaking);
    }
    String trackedId(Player p){return p.getPersistentDataContainer().get(trackKey,PersistentDataType.STRING);}
    private void clearTrack(Player p){p.getPersistentDataContainer().remove(trackKey);}

    static boolean safeNav(String cmd){return NAV.contains(cmd);}
    static boolean simpleClick(ClickType c){return c==ClickType.LEFT;}
    private static final class Holder implements InventoryHolder {
        final UUID owner;final Page page;final int index;final Map<Integer,Action> actions=new HashMap<>();final Inventory inv;boolean busy;
        Holder(Player p,Page page,int index){this.owner=p.getUniqueId();this.page=page;this.index=index;
            inv=Bukkit.createInventory(this,45,Component.text(switch(page){
                case HOME->"幸存者手册 · 行动面板";case TASKS->"幸存者手册 · 个人任务";case TASK_RECORDS->"幸存者手册 · 任务记录";case DAILY->"幸存者手册 · 今日委托";
                case EVENTS->"幸存者手册 · 活动与远征";case TECH->"幸存者手册 · 科技指南";case EQUIPMENT->"幸存者手册 · 装备推荐";case INDUSTRIAL_ROUTES->"幸存者手册 · 工业发展路线";case AIRDROP->"空投补给";case INFO->"帮助与资讯";
            }));}
        @Override public Inventory getInventory(){return inv;}
    }
    private static Component t(String s,NamedTextColor c){return Component.text(s,c).decoration(TextDecoration.ITALIC,false);}
    private static List<Component> lines(String... s){return Arrays.stream(s).filter(Objects::nonNull).flatMap(x->wrapLore(x).stream()).map(x->t(x,NamedTextColor.GRAY)).toList();}
    private static Action page(Page p,int i){return new Action(Kind.PAGE,p.name(),i);}
    private static Action nav(String s){if(!safeNav(s))throw new IllegalArgumentException("invalid native navigation");return new Action(Kind.NAV,s,0);}
    private static void put(Holder h,int slot,Material icon,String title,List<Component> lore,Action action){
        ItemStack item=new ItemStack(icon);ItemMeta m=item.getItemMeta();
        m.displayName(t(title,icon==Material.LIME_DYE?NamedTextColor.GREEN:icon==Material.GRAY_DYE?NamedTextColor.GRAY:icon==Material.BARRIER?NamedTextColor.RED:NamedTextColor.GOLD));m.lore(lore.stream().map(x->x.decoration(TextDecoration.ITALIC,false)).toList());
        item.setItemMeta(m);h.inv.setItem(slot,item);if(action!=null)h.actions.put(slot,action);
    }
    private static void card(Holder h,int slot,Material i,String name,Action a,String... l){put(h,slot,i,name,lines(l),a);}
    private static void footer(Holder h,int total,int pages){
        if(h.page==Page.EQUIPMENT||h.page==Page.INDUSTRIAL_ROUTES)card(h,36,Material.ARROW,"返回科技与配方",page(Page.TECH,0));
        else if(h.page==Page.TASK_RECORDS)card(h,36,Material.ARROW,"返回个人任务",page(Page.TASKS,0));
        else if(h.page!=Page.HOME)card(h,36,Material.ARROW,"返回手册首页",page(Page.HOME,0));
        if(h.page==Page.TASKS)card(h,42,Material.BOOK,"任务记录与未开放",page(Page.TASK_RECORDS,0),"查看已完成、冷却及尚未解锁的任务");
        if(h.index>0)card(h,37,Material.ARROW,"上一页",page(h.page,h.index-1),"第 "+(h.index+1)+"/"+pages+" 页");
        if(h.index+1<pages)card(h,43,Material.ARROW,"下一页",page(h.page,h.index+1),"第 "+(h.index+1)+"/"+pages+" 页");
        card(h,40,Material.PAPER,"刷新",page(h.page,h.index),h.page==Page.HOME?"重新读取世界与个人进度":"重新读取当前状态，"+total+" 项");
        card(h,44,Material.BOOK,"文字版手册",nav("menu text"),"不使用物品栏菜单");
    }
    static <T> List<T> window(List<T> entries,int i){
        int start=Math.min(Math.max(0,i)*CARDS.length,entries.size());return List.copyOf(entries.subList(start,Math.min(entries.size(),start+CARDS.length)));
    }
    static boolean resourceReadPage(Page page){return Set.of(Page.HOME,Page.TASKS,Page.TASK_RECORDS,Page.DAILY,Page.EVENTS,Page.TECH,Page.EQUIPMENT,Page.INDUSTRIAL_ROUTES,Page.INFO).contains(page);}
    private static boolean resourceReadAction(Action a){return switch(a.kind()){
        case PAGE->Page.valueOf(a.key())==Page.HOME||resourceReadPage(Page.valueOf(a.key()));
        case QUEST,EVENT,LINK->true;
        case NAV->Set.of("menu text","menu world","cmd","sfzh","sf guide","defcorelib catalog","wq resource return","wq resource return-contact").contains(a.key());
        case FEATURE->Set.of("feedback","sf_search","nick_lookup","tracker_toggle").contains(a.key());
        default->false;
    };}
    static int pageCount(int n){return Math.max(1,(n+CARDS.length-1)/CARDS.length);}
    void open(Player p,Page page,int index){
        if(plugin.inResourceWorld(p)&&!resourceReadPage(page)){plugin.resourceWorldMenu(p);return;}
        if(!p.isOnline()||p.isDead()||!p.hasPermission(MenuPolicy.PERM_MENU))return;
        if(!plugin.dashboardPlayerAllowed(p)){p.sendMessage("§e行动面板暂不可用，请使用 /menu text。");return;}
        try{
        Snapshot data=plugin.dashboardSnapshot(p);
        int size=switch(page){case TASKS->personalCards(data.quests(),false).size();case TASK_RECORDS->personalCards(data.quests(),true).size();case DAILY->dailyCards(data.quests()).size();case EVENTS->publicEvents(data.activities()).size();default->0;};
        int pages=pageCount(size),i=Math.max(0,Math.min(index,pages-1));
        Holder h=new Holder(p,page,i);
        switch(page){
            case HOME->{if(plugin.inResourceWorld(p))resourceHome(h);else home(h,p,data);}
            case TASKS->quests(h,personalCards(data.quests(),false),data.quests().ready());
            case TASK_RECORDS->quests(h,personalCards(data.quests(),true),data.quests().ready());
            case DAILY->{quests(h,dailyCards(data.quests()),data.quests().ready());card(h,4,Material.CLOCK,"按今天的计划选委托",null,"每日三组，每组二选一，同组同奖","旧委托仍可继续；完成后返回联络员附近交班");}
            case EVENTS->events(h,data,p);
            case TECH->tech(h,p,data.quests());case EQUIPMENT->equipment(h,p);case INDUSTRIAL_ROUTES->industrialRoutes(h,p);case AIRDROP->airdrop(h,p);case INFO->info(h,p);
        }
        footer(h,size,pages);
        if(plugin.inResourceWorld(p)){
            card(h,0,Material.PAPER,"资源世界",null,"普通日常目标可累计；任务交接请返回主世界");
            h.actions.entrySet().removeIf(e->{if(resourceReadAction(e.getValue()))return false;h.inv.setItem(e.getKey(),null);return true;});
        }
        p.openInventory(h.inv);
        }catch(RuntimeException|LinkageError e){p.sendMessage("§e行动面板暂不可用，请使用 /menu text。");}
    }
    private static List<NativeQuestViews.Card> dailyCards(NativeQuestViews.View v){
        List<NativeQuestViews.Card> result=new ArrayList<>(v.today());
        for(var c:v.active())if(NativeDailyCouponService.isDaily(c.quest().getId())&&!c.today())result.add(c);
        return List.copyOf(result);
    }
    static boolean actionableQuest(NativeQuestViews.State s){return s==NativeQuestViews.State.ACTIVE||s==NativeQuestViews.State.AVAILABLE;}
    private static List<NativeQuestViews.Card> personalCards(NativeQuestViews.View v,boolean history){
        List<NativeQuestViews.Card> result=new ArrayList<>(v.story());
        for(var c:v.active())if(NativeDailyCouponService.isDaily(c.quest().getId()))result.add(c);
        result.removeIf(c->history==actionableQuest(c.state()));
        result.sort(Comparator.comparingInt((NativeQuestViews.Card c)->switch(c.state()){
            case ACTIVE->0;case AVAILABLE->1;case LOCKED->2;case COOLDOWN->3;case CLOSED->4;case DONE->5;
        }).thenComparing(c->c.quest().getId()));return List.copyOf(result);
    }
    private void resourceHome(Holder h){
        card(h,4,Material.CLOCK,"资源世界 · "+plugin.resourceWorldStatus(),null,"采集、挖矿、探索","地图会定期重置，请带走物资");
        card(h,10,Material.OAK_DOOR,"返回出发地点",nav("wq resource return"),"免费 · 5秒","位置不安全则返回联络员附近");
        card(h,12,Material.COMPASS,"返回联络员附近",nav("wq resource return-contact"),"免费 · 5秒");
        card(h,14,Material.BOOK,"当前世界任务",nav("menu world"),"查询进度；主世界完成");
        card(h,16,Material.CHEST,"今日委托",page(Page.DAILY,0),"已接受的普通目标可在这里推进");
        card(h,20,Material.WRITABLE_BOOK,"个人任务",page(Page.TASKS,0),"查看目标");
        card(h,22,Material.REDSTONE,"活动与远征",page(Page.EVENTS,0),"查询活动；回主世界参与");
        card(h,24,Material.IRON_PICKAXE,"科技指南",page(Page.TECH,0),"可查询科技及配方");
        card(h,31,Material.PAPER,"帮助与反馈",page(Page.INFO,0),"规则与常用帮助");
    }
    private void home(Holder h,Player p,Snapshot d){
        var v=d.quests();
        var next=trackedCard(p,v);
        if(next==null)next=v.active().stream().findFirst().orElse(null);
        if(next==null){
            for(String id:List.of("vol01","vol16","vol17","vol04","vol22")){
                next=v.story().stream().filter(c->id.equals(c.quest().getId())&&c.state()==NativeQuestViews.State.AVAILABLE).findFirst().orElse(null);
                if(next!=null)break;
            }
        }
        if(next==null)next=v.story().stream().filter(c->c.state()==NativeQuestViews.State.AVAILABLE).findFirst().orElse(null);
        var worldTrack=worldMenu.trackedWorld(p);
        var activityTrack=trackedActivity(p,d.activities());
        if(activityTrack!=null){var g=ActivityTracking.next(activityTrack.goals());card(h,10,Material.COMPASS,"追踪 · "+activityTrack.title(),new Action(Kind.EVENT,activityTrack.key(),0),g==null?"查看活动状态":g.label()+" "+g.count()+"/"+g.target(),activityClock(activityTrack,System.currentTimeMillis()),activityTrack.navigationHint().isBlank()?"点击查看参与方式":activityTrack.navigationHint(),"点击查看活动、奖励或取消追踪");}
        else if(worldTrack.isPresent()){var w=worldTrack.get();card(h,10,Material.COMPASS,"固定 · "+w.goal().title(),new Action(Kind.WORLD_TRACK,"",0),"第"+w.chapter()+"章 · "+w.count()+"/"+w.goal().target(),"点击查看详细目标或取消追踪");}
        else if(next!=null)put(h,10,Material.WRITABLE_BOOK,"下一步 · "+next.quest().getName(),
            taskHomeLore(p,next),
            new Action(Kind.QUEST,next.quest().getId(),0));
        else card(h,10,Material.WRITABLE_BOOK,"下一步个人行动",nav("menu guide"),v.ready()?"查看生存、领地、科技的下一步":"任务状态暂不可读取");
        card(h,12,Material.COMPASS,"世界主线 · "+d.world().title(),nav("menu world"),d.world().detail(),d.world().paused()?"暂时暂停":"目标、贡献、章节奖池与历史");
        card(h,14,Material.BOOK,"我的任务",page(Page.TASKS,0),"已接 "+v.active().size()+" 项","查看当前目标、前置、奖励");
        long daily=v.today().stream().filter(c->c.state()==NativeQuestViews.State.AVAILABLE).map(c->DailyChoicePolicy.family(c.quest().getId())).distinct().count();
        card(h,16,Material.CLOCK,"今日委托 · "+daily+" 组可接",page(Page.DAILY,0),"当天最多完成三组，每组二选一","北京时间轮换");
        long claims=d.activities().stream().filter(Expansion.ActivityView::claimable).count();
        card(h,20,Material.MAP,"活动与远征 · "+d.activities().size()+" 项",page(Page.EVENTS,0),"可领奖活动 "+claims+" 项","查看截止时间、奖励及追踪入口");
        card(h,22,Material.CHEST,"待领奖励 · "+(d.pending()<0?"待查询":d.pending()+" 项待领"),nav("menu rewards"),"查看本人回执与奖励","不会自动领取");
        if(d.regions())card(h,21,Material.COPPER_BULB,"区域复兴",nav("menu regions"),"共同修复区域，解锁公共设施和航线","查看区域目标与奖励 · 独立于世界主线");
        else card(h,21,Material.GRAY_DYE,"区域复兴 · 暂不可用",null,"稍后重试");
        card(h,29,Material.NAME_TAG,"我的收藏",nav("menu collection"),"称号、纪念物、宠物与坐骑");
        if(d.land())card(h,30,Material.OAK_FENCE,"领地与营地",nav("menu land"),"领地管理、传送点、安全屋");
        if(d.travel())card(h,31,Material.ENDER_PEARL,"出行与权益券",nav("menu travel"),"队友定位与传送、公共航线、权益券");
        card(h,32,Material.REDSTONE,"科技与配方",page(Page.TECH,0),"粘液科技、机械配方、中文搜索");
        card(h,33,Material.KNOWLEDGE_BOOK,"帮助与资讯",page(Page.INFO,0),"地图、公告、反馈、指令和补领手册");
        var drop=HandbookFeatures.drop(p);
        if(drop.available())card(h,23,Material.CHEST,drop.count()>0?"空投已出现":"空投补给",page(Page.AIRDROP,0),drop.summary(),"查看落点、解锁条件和奖池");
        else card(h,23,Material.GRAY_DYE,"空投补给 · 暂不可用",null,"稍后重试");
        card(h,24,Material.IRON_PICKAXE,"资源世界",nav("wq resource"),plugin.resourceWorldStatus(),"查看入口、开放条件与返程方式");
    }
    private List<Component> taskHomeLore(Player p,NativeQuestViews.Card c){
        List<Component> out=new ArrayList<>();out.add(t(c.status(),NamedTextColor.GREEN));
        boolean pinned=c.quest().getId().equals(trackedId(p));
        if(pinned){out.add(t("已固定 · 点击查看或取消",NamedTextColor.GRAY));
            plugin.dashboardQuestProgress(p,c.quest().getId()).stream().limit(3).forEach(v->out.add(v.color(NamedTextColor.GRAY).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false)));
        }else out.add(t("点击查看内容",NamedTextColor.GRAY));
        return out;
    }
    private void feature(Holder h,Player p,int slot,Material m,String id){
        var a=HandbookFeatures.entry(id);if(a!=null&&HandbookFeatures.access(p,id))card(h,slot,m,a.title(),new Action(Kind.FEATURE,id,0),a.description(),"快捷指令："+HandbookFeatures.hint(id));
    }
    private void airdrop(Holder h,Player p){
        var drop=HandbookFeatures.drop(p);
        if(!drop.available()){card(h,13,Material.BARRIER,"空投暂不可用",null);return;}
        card(h,4,Material.CHEST,drop.count()>0?"空投已出现 · "+HandbookFeatures.tierName(drop.tier()):"暂无空投",null,drop.summary(),plugin.dashboardSupplyStatus());
        feature(h,p,11,Material.COMPASS,"airdrop_status");feature(h,p,15,Material.RECOVERY_COMPASS,"airdrop_compass");
        if(drop.count()>0&&!drop.tier().isBlank())card(h,13,Material.COMPASS,"前往当前空投",new Action(Kind.FEATURE,"airdrop_compass",0),drop.summary(),"点击设置原生指南针；到场等待解锁并打开补给箱");
        feature(h,p,19,Material.CHEST,"airdrop_common");feature(h,p,21,Material.BARREL,"airdrop_rare");feature(h,p,23,Material.RESPAWN_ANCHOR,"airdrop_mythic");feature(h,p,25,Material.ENDER_CHEST,"airdrop_legendary");
        card(h,31,Material.PAPER,"投放规则",null,"品质随时代解锁；至少一名生存玩家在线。","血月、有空投或低TPS时暂停自动投放。");
    }
    private void info(Holder h,Player p){
        card(h,10,Material.MAP,"网页地图",new Action(Kind.LINK,"/",0),"查看已探索的地形及公开地点");
        card(h,19,Material.COMPASS,"游戏内队友定位",new Action(Kind.LINK,"/guide/tools.html#player-locator",0),"M打开大地图；同世界在线玩家位置","查看地图设置与隐私说明");
        if(Bukkit.getPluginManager().isPluginEnabled("XaeroTracker"))feature(h,p,20,Material.ENDER_EYE,"tracker_toggle");
        card(h,12,Material.PAPER,"最新公告与更新",new Action(Kind.LINK,"/guide/changelog.html",0),"点击获取可打开的网页链接");
        feature(h,p,14,Material.WRITABLE_BOOK,"feedback");
        card(h,16,Material.BOOK,"公开反馈记录",new Action(Kind.LINK,"/guide/feedback.html",0),"查看处理状态");
        card(h,21,Material.KNOWLEDGE_BOOK,"中文指令速查",nav("cmd"),"按需求查找指令");
        feature(h,p,23,Material.NAME_TAG,"nick_lookup");
        card(h,31,Material.BOOK,"补领幸存者手册",nav("menu book"),"免费补领");
    }
    private void quests(Holder h,List<NativeQuestViews.Card> entries,boolean ready){
        if(!ready){card(h,13,Material.BARRIER,"任务状态暂不可读取",null,"请稍后重试，或使用原生任务日志");return;}
        if(entries.isEmpty()){card(h,13,Material.PAPER,"当前没有此类任务",null,"可以返回行动面板");return;}
        int j=0;
        for(var c:window(entries,h.index)){
            Material icon=switch(c.state()){case ACTIVE->Material.WRITABLE_BOOK;case AVAILABLE->Material.BOOK;case DONE->Material.LIME_DYE;case COOLDOWN->Material.CLOCK;default->Material.GRAY_DYE;};
            List<Component> lore=new ArrayList<>();lore.add(t(c.status(),c.state()==NativeQuestViews.State.AVAILABLE||c.state()==NativeQuestViews.State.ACTIVE?NamedTextColor.GREEN:NamedTextColor.GRAY));
            if(!c.hint().isBlank())lore.add(t(c.hint(),NamedTextColor.GRAY));
            lore.add(t("点击查看任务与奖励",NamedTextColor.AQUA));
            // Keep reward details short on hover, full native rewards in the selected task card.
            lore.add(t("经验 "+c.quest().getRewards().getExp()+" 点",NamedTextColor.GOLD));
            for(var obj:c.quest().getRewards().getItems())if(obj instanceof ItemStack i&&i.getAmount()>0)
                lore.add(Component.translatable(i.getType().translationKey()).append(Component.text(" ×"+i.getAmount())).color(NamedTextColor.GRAY));
            if(NativeDailyCouponService.isDaily(c.quest().getId())){lore.add(t("类型："+NativeQuestViews.dailyCategory(c.quest().getId())+(DailyChoicePolicy.alternate(c.quest().getId())?" · 备选路线":" · 原路线"),NamedTextColor.AQUA));lore.add(t("每日附加权益见任务详情",NamedTextColor.GRAY));}
            put(h,CARDS[j++],icon,c.quest().getName(),lore,new Action(Kind.QUEST,c.quest().getId(),0));
        }
    }
    static String activityStatus(Expansion.ActivityView a){
        if(a.claimable())return a.complete()?"可领奖":"可领未完成补偿";
        if("DONE".equals(a.receipt()))return "已领取";
        if("IN_FLIGHT".equals(a.receipt()))return "领奖待核对";
        if(a.complete())return a.qualified()?"已完成（领取期或状态限制）":"已完成，未达到个人领取条件";
        return a.open()?"开放中":"已关闭或暂停";
    }
    static String activityCategory(Expansion.ActivityView a){return switch(a.category()){case "incident"->"突发事件";case "roam"->"流动旅人";case "defense"->"据点防守";case "boss"->"首领挑战";case "weekly"->"每周委托";case "festival"->"节日活动";case "festival_personal"->"元旦签到";case "expedition"->"探索远征";case "exploration"->"探索";default->"世界活动";};}
    static String activityClock(Expansion.ActivityView a,long now){
        String end="结束："+NativeQuestViews.at(a.end());if(!a.open())return end;
        long minutes=Math.max(0,(a.end()-now+59_999)/60_000);
        return end+" · 剩余 "+minutes+" 分钟";
    }
    static String activityPersonalHint(Expansion.ActivityView a){
        if(NewYear2027.isView(a)&&a.open())return a.qualified()?"个人礼包资格已达标 · 完成后领取":"交付4份、击杀2只或两项现场登记可获个人礼包";
        if(a.goals().isEmpty()||(!a.goals().getFirst().id().startsWith("i2_")&&a.goals().stream().noneMatch(g->g.label().contains(" · 权重 ")))||!a.open())return "";
        if((WirelessRescuePolicy.isView(a)||PreparedScenePolicy.of(a)!=null)&&!a.qualified())return "战斗贡献≥100/1000或实际交付4份可获个人礼包；其他真实贡献参与共享池";
        return a.qualified()?"个人礼包资格已达标，完成活动后领取":"个人礼包尚未达标；有效贡献仍按共享池结算";
    }
    static boolean activityDonateActionable(Expansion.ActivityView a,Expansion.GoalView g){var p=PreparedScenePolicy.of(a);if(p!=null)return g.type().equals("donate")&&p.actionable(a,g);return a.open()&&!a.complete()&&!g.done()&&g.type().equals("donate")&&!a.category().equals("roam")&&(!WirelessRescuePolicy.isView(a)||a.goals().stream().anyMatch(x->x.id().equals(WirelessRescuePolicy.COMBAT)&&x.done()));}
    static String activityGoalHint(Expansion.ActivityView a,Expansion.GoalView g){
        if(NewYear2027.isView(a)){
            String weight=" · 共享权重 "+NewYear2027.WEIGHTS.getOrDefault(g.id(),0)+"%";
            if(g.done())return "已完成"+weight;
            if(!a.open()||a.complete())return "当前目标未开放"+weight;
            return switch(g.id()){
                case NewYear2027.LIAISON->"到联络员附近 (11,72,13) 登记"+weight;
                case NewYear2027.LANTERN->"联络员附近 (13,72,12) 提交普通灯笼"+weight;
                case NewYear2027.PATROL->"主世界实际击杀受管感染者"+weight;
                case NewYear2027.DAWN->"完成其余共享目标后到纪念碑登记"+weight;
                default->"";
            };
        }
        if(g.done())return "已完成";
        if(!a.open()||a.complete())return "当前目标未开放";
        var prepared=PreparedScenePolicy.of(a);if(prepared!=null)return prepared.hint(g);
        if(WirelessRescuePolicy.isView(a)){
            if(g.id().equals(WirelessRescuePolicy.SIGNAL))return "旧信号站8格内点击接通广播";
            if(g.id().equals(WirelessRescuePolicy.COMBAT))return "20秒报名；优先击退能少量治疗同场敌人的医护感染者";
            if(g.type().equals("donate"))return "清怪后在旧信号站8格内提交实物，可由同伴分担";
            if(g.id().equals(WirelessRescuePolicy.EVAC))return "战斗与两类物资均完成后，有实际贡献者现场确认撤离";
        }
        if(g.type().equals("donate"))return a.category().equals("roam")?"请在已知公共区域寻找旅人，交谈确认实物交付":"到联络员附近 (13,72,12) 实物提交";
        if(g.type().equals("npc"))return "寻找已知公共区域的流动旅人并交谈";
        if(g.type().equals("visit")){
            if(!ActivityTracking.checkpointLabel(g.id()).isEmpty())return "完成其余目标后，到现场点击登记";
            return a.category().equals("incident")?"实际抵达指定地点，点击登记；追踪后到场自动登记":"实际抵达指定地点，点击登记";
        }
        if(g.type().equals("action"))return g.id().equals(SupplyInvestigationPolicy.CLUE)?"到旧信号站8格内点击调查":"先击退本场敌人，有战斗贡献后在现场点击回收";
        if(g.type().equals("combat"))return "现场点击开始或加入20秒报名；有效伤害70%、击杀30%";
        if(g.type().equals("research"))return "完成实际研究并遵守地点要求，再点击登记";
        if(g.id().equals("i2_defend")&&g.type().equals("kill")&&g.arg().equals("defense-event")&&g.target()==1000)return "防守完成时按有效伤害70%、击杀30%结算";
        if(g.type().equals("kill")&&g.arg().endsWith("_local"))return "调查点64格内亲手击杀，由真实最后命中计入";
        if(g.type().equals("kill")&&a.category().equals("roam"))return "旅人附近64格内亲手击杀，由真实最后命中计入";
        return "实际完成后自动记录";
    }
    static String activityNext(Expansion.ActivityView a){
        if(!a.open()||a.complete())return a.claimable()?"前往联络员附近领取":"";
        var g=ActivityTracking.next(a.goals());
        if(g==null)return "";
        return "下一步："+g.label()+" "+g.count()+"/"+g.target()+" · "+activityGoalHint(a,g);
    }
    private static List<Expansion.ActivityView> publicEvents(List<Expansion.ActivityView> events){return events.stream().filter(a->!a.category().equals(NewYear2027.PERSONAL)).toList();}
    private void events(Holder h,Snapshot d,Player p){
        long now=System.currentTimeMillis();
        var own=d.activities().stream().filter(a->a.key().equals(NewYear2027.personalKey(p.getUniqueId()))&&a.category().equals(NewYear2027.PERSONAL)).findFirst().orElse(null);
        boolean window=NewYear2027.within(now)&&d.activities().stream().anyMatch(NewYear2027::isView);
        if(window||own!=null&&own.claimable()){
            boolean claimed=own!=null&&own.receipt().equals("DONE");
            card(h,3,Material.CLOCK,"元旦个人签到 · "+(claimed?"已领取":own==null?"未签到":"待领奖"),claimed?null:new Action(Kind.NEWYEAR_SIGNIN,"",0),"到联络员附近签到 · 共享活动完成后也可参与","纪念钟×1、烟花×"+NewYear2027.SIGN_PACK.get("FIREWORK_ROCKET")+" · 一人一份","1月4日0点前签到；1月11日0点前领取");
        }
        var spring=d.activities().stream().filter(a->a.key().equals(Spring2027.personalKey(p.getUniqueId()))&&a.category().equals(NewYear2027.PERSONAL)).findFirst().orElse(null);
        boolean springWindow=Spring2027.within(now)&&d.activities().stream().anyMatch(Spring2027::isView);
        if(springWindow||spring!=null&&spring.claimable()){
            boolean claimed=spring!=null&&spring.receipt().equals("DONE");
            card(h,3,Material.LANTERN,"春节个人签到 · "+(claimed?"已领取":spring==null?"未签到":"待领奖"),claimed?null:new Action(Kind.NEWYEAR_SIGNIN,"spring",0),"到联络员附近签到 · 共享完成后也可参与",FestivalSignIn.SPRING.award()+" · 一人一份","2月14日0点前签到；2月21日0点前领取");
        }
        var drop=HandbookFeatures.drop(p);
        if(drop.available())card(h,4,Material.CHEST,drop.count()>0?"空投已出现":"空投补给",page(Page.AIRDROP,0),drop.summary(),"状态、追踪及奖励预览");
        var workshop=plugin.dashboardWorkshopDefense(p).orElse(null);
        if(workshop!=null)card(h,5,Material.SHIELD,workshop.title(),new Action(Kind.WORKSHOP_DEFENSE,"",0),workshop.state(),workshop.location(),workshop.objective(),"独立活动，不是主线站防");
        var boss=plugin.dashboardBoss(p).orElse(null);if(boss!=null)card(h,6,Material.IRON_SWORD,boss.title(),new Action(Kind.BOSS_CHALLENGE,"",0),boss.state(),boss.location(),boss.objective(),"独立可选挑战，每周两窗口");
        var dispatch=plugin.dashboardIncidentDispatch(p);
        if(dispatch!=null)card(h,7,Material.BELL,"自主出勤",dispatch.canStart()?new Action(Kind.INCIDENT_DISPATCH,"",0):null,dispatch.title(),dispatch.hint());
        if(publicEvents(d.activities()).isEmpty()){card(h,13,Material.PAPER,workshop==null&&boss==null?"暂无开放或可领奖活动":"暂无其他开放或可领奖活动",null,"后续活动将自动出现");return;}
        int j=0;
        for(var a:window(publicEvents(d.activities()),h.index)){
            String state=activityStatus(a);
            Material icon=a.claimable()?Material.CHEST:switch(a.category()){case "incident"->Material.BELL;case "roam"->Material.SPYGLASS;case "defense"->Material.SHIELD;case "boss"->Material.IRON_SWORD;case "festival"->Material.WHITE_BANNER;default->Material.MAP;};
            put(h,CARDS[j++],icon,a.title(),lines(activityCategory(a)+" · "+state,activityClock(a,System.currentTimeMillis()),
                "领奖截止："+NativeQuestViews.at(a.end()+ExpansionLedger.GRACE),activityPersonalHint(a),activityNext(a), a.navigationHint(), "点击查看目标、奖励和参与方式"),new Action(Kind.EVENT,a.key(),0));
        }
    }
    private void tech(Holder h,Player p,NativeQuestViews.View quests){
        feature(h,p,12,Material.BOOK,"sf_search");
        card(h,14,Material.REDSTONE,"粘液科技指南",nav("sf guide"),"打开原生科技指南");
        if(p.hasPermission("corelib.catalog")&&Bukkit.getPluginManager().isPluginEnabled("DefCoreLib"))
            card(h,22,Material.CRAFTING_TABLE,"动力机械配方",nav("defcorelib catalog"),"中文目录支持中文和英文查询","不改变原版配方书和真实物品");
        var intro=IndustrialGuide.data();
        if(intro!=null&&Bukkit.getPluginManager().isPluginEnabled("Slimefun")){
            var commission=quests.story().stream().filter(c->intro.questId().equals(c.quest().getId())).findFirst().orElse(null);
            if(commission!=null){
                List<Component> lore=new ArrayList<>();lore.add(t(commission.status(),NamedTextColor.GREEN));
                if(!commission.hint().isBlank())lore.add(t(commission.hint(),NamedTextColor.GRAY));
                lore.add(t("点击查看一次性工程补给",NamedTextColor.AQUA));
                lore.add(commission.reward());
                put(h,10,Material.WRITABLE_BOOK,"工程师委托（可选）",lore,new Action(Kind.QUEST,commission.quest().getId(),0));
            }
            if(intro.routes()!=null)card(h,21,Material.FURNACE,"中高级工业路线",page(Page.INDUSTRIAL_ROUTES,0),"金属再生、农业燃料、仓储和自动化");
            for(var item:intro.cards()){
                if(item.requiresFastMachines()&&!Bukkit.getPluginManager().isPluginEnabled("FastMachines"))continue;
                card(h,item.slot(),Material.valueOf(item.material()),item.title(),null,item.lines().toArray(String[]::new));
            }
        }
        if(plugin.p4SupplementRuntimeActive()&&P4SupplementData.data()!=null&&Bukkit.getPluginManager().isPluginEnabled("Slimefun"))
            card(h,16,Material.IRON_SWORD,"实用装备推荐",page(Page.EQUIPMENT,0),"按用途选择科技装备","研究减负与装备增强");
        industryCards(h,p);
    }
    // Only server-owned, typed milestone actions are attached to this inventory.
    private void industryCards(Holder h,Player p){
        var industry=plugin.industryMilestones();
        if(industry==null||!industry.enabled()){
            if(plugin.p4SupplementRuntimeActive()&&P4SupplementData.data()!=null)card(h,31,Material.BARRIER,"工业里程碑暂不可用",null,"原工业任务与科技指南不受影响");
            return;
        }
        if(p.isOp()||p.getGameMode()!=GameMode.SURVIVAL){
            card(h,31,Material.BARRIER,"工业里程碑仅供生存玩家",null);
            return;
        }
        List<P4IndustryMilestones.MilestoneView> views;
        try{views=industry.views(p);}catch(RuntimeException|LinkageError e){
            card(h,31,Material.BARRIER,"个人工业进度暂不可读",null,"原工业任务与科技指南仍可使用");return;
        }
        if(!views.isEmpty()){
            long done=views.stream().filter(v->v.state()==P4IndustryMilestones.State.DONE).count();
            var next=P4IndustryMilestones.recommended(views);
            List<Component> summary=new ArrayList<>();
            summary.add(t("已领取 "+done+"/"+views.size(),NamedTextColor.GREEN));
            if(next==null)summary.add(t("全部工业里程碑已领取",NamedTextColor.GREEN));
            else{
                summary.add(t("下一步："+next.milestone().title(),NamedTextColor.AQUA));
                summary.add(t("研究 → 制作 → 登记 → 真实生产 → 领取",NamedTextColor.GRAY));
                wrapLore(next.statusText()).forEach(part->summary.add(t(part,NamedTextColor.GRAY)));
                next.lines().stream().filter(x->x.startsWith("缺：")).findFirst().ifPresent(x->wrapLore(x).forEach(part->summary.add(t(part,NamedTextColor.GRAY))));
            }
            Action nextAction=next!=null&&next.claimable()?new Action(Kind.INDUSTRY_CLAIM,next.milestone().id(),0):null;
            if(nextAction!=null)summary.add(t("点击领取当前补给（每项仅一次）",NamedTextColor.GREEN));
            put(h,4,Material.COMPASS,"个人工业进度",summary,nextAction);
            var costs=new ArrayList<String>();
            for(String key:List.of("copper_wire","gilded_iron","electric_motor","cargo_basics","cargo_nodes")){
                Integer cost=P4IndustryMilestones.actualResearchCost(key);
                costs.add(industry.data().researchName(key)+"："+(cost==null?"以原生指南为准":cost+"级"));
            }
            card(h,6,Material.EXPERIENCE_BOTTLE,"当前入门研究费用",null,costs.toArray(String[]::new));
        }
        int slot=28;
        for(var view:views){
            if(slot>33)break;
            var m=view.milestone();
            Material icon=Material.matchMaterial(m.icon());
            if(icon==null||icon.isAir())icon=Material.PAPER;
            NamedTextColor color=switch(view.state()){
                case AVAILABLE->NamedTextColor.GREEN;case DONE->NamedTextColor.DARK_GREEN;
                case IN_FLIGHT->NamedTextColor.YELLOW;case LOCKED->NamedTextColor.GRAY;
            };
            List<Component> lore=new ArrayList<>();
            lore.add(t(view.statusText(),color));
            for(String line:view.lines()){
                if(line.startsWith("状态："))continue;
                wrapLore(line).forEach(part->lore.add(t(part,NamedTextColor.GRAY)));
            }
            Action action=view.claimable()?new Action(Kind.INDUSTRY_CLAIM,m.id(),0):null;
            put(h,slot++,icon,m.title(),lore,action);
        }
        card(h,34,Material.COMPASS,"登记当前工坊",new Action(Kind.INDUSTRY_REGISTER,"",0),
            "站在本人或可信领地内（水平8格、高低6格）","靠近合法机器点击登记；随后亲自放入原料");
        card(h,35,Material.CHEST,"核验首次自动取料",new Action(Kind.INDUSTRY_CARGO,"",0),
            "先登记含管理器、同频输入/输出节点的工坊","输入节点贴机器，输出节点贴箱，避免漏斗","核验60秒内不要手动操作机器或箱子");
    }
    private void industrialRoutes(Holder h,Player p){
        card(h,4,Material.ARROW,"返回科技指南",page(Page.TECH,0));
        feature(h,p,6,Material.BOOK,"sf_search");
        var guide=IndustrialGuide.data();
        if(guide==null||guide.routes()==null||!Bukkit.getPluginManager().isPluginEnabled("Slimefun")){
            card(h,13,Material.BARRIER,"工业路线暂不可用",null);return;
        }
        for(var c:guide.routes()){
            List<Component> lore=new ArrayList<>();
            for(String line:c.lines())wrapLore(line).forEach(part->lore.add(t(part,NamedTextColor.GRAY)));
            put(h,c.slot(),Material.valueOf(c.material()),c.title(),lore,null);
        }
        card(h,22,Material.BOOK,"原生科技指南",nav("sf guide"),"查看实际配方、研究和机器操作");
    }
    private void equipment(Holder h,Player p){
        card(h,4,Material.ARROW,"返回科技指南",page(Page.TECH,0));
        feature(h,p,6,Material.BOOK,"sf_search");
        var spec=P4SupplementData.data();
        if(!plugin.p4SupplementRuntimeActive()||spec==null||!Bukkit.getPluginManager().isPluginEnabled("Slimefun")){
            card(h,13,Material.BARRIER,"科技装备推荐暂不可用",null);return;
        }
        int slot=0;
        for(var tip:spec.equipmentTips()){
            if(slot>=CARDS.length)break;
            Material icon=tip.itemId().contains("SWORD")||tip.itemId().contains("BLADE")?Material.IRON_SWORD:
                tip.itemId().contains("PICKAXE")?Material.IRON_PICKAXE:
                tip.itemId().contains("AXE")?Material.IRON_AXE:Material.IRON_CHESTPLATE;
            List<Component> lore=new ArrayList<>();
            lore.add(t(tip.scenario(),NamedTextColor.AQUA));
            String note=tip.note();
            if(tip.itemId().equals("PICKAXE_OF_VEIN_MINING")){
                var setting=spec.itemSettings().stream().filter(c->c.item().equals(tip.itemId())).findFirst().orElse(null);
                Integer actual=setting==null?null:actualItemSetting(setting);
                note="连采上限："+(actual==null?"以实际游戏配置为准":actual+" 块")+"；领地保护验收前不承诺提升，请仅在授权区域使用。";
            }
            wrapLore(note).forEach(part->lore.add(t(part,NamedTextColor.GRAY)));
            lore.add(t("搜索：/sfzh "+tip.search(),NamedTextColor.GRAY));
            put(h,CARDS[slot++],icon,tip.name(),lore,null);
        }
        var costs=spec.researchCosts().stream()
            .map(c->c.name()+"："+c.from()+" → "+c.to()+" 级").toArray(String[]::new);
        card(h,24,Material.EXPERIENCE_BOTTLE,"研究减负",null,costs);
        List<String> params=new ArrayList<>();
        for(var c:spec.itemSettings()){
            Integer actual=actualItemSetting(c);
            params.add(c.name()+"："+(actual==null?"以当前游戏配置为准":actual+"（当前值）"));
        }
        params.add("工具增量须通过领地保护验收");
        card(h,25,Material.IRON_PICKAXE,"实用工具参数",null,params.toArray(String[]::new));
        List<Component> combat=new ArrayList<>();
        wrapLore(spec.vampireBlade().description()).forEach(part->combat.add(t(part,NamedTextColor.GRAY)));
        wrapLore(spec.slimeSteel().description()).forEach(part->combat.add(t(part,NamedTextColor.GRAY)));
        put(h,31,Material.SHIELD,"战斗增强适用范围",combat,null);
    }
    // Show the actual native runtime ItemSetting, never an unapplied target value.
    private static Integer actualItemSetting(P4SupplementData.ItemSetting setting){
        try{
            var item=io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem.getById(setting.item());
            if(item==null||item.isDisabled())return null;
            return item.getItemSetting(setting.setting(),Integer.class).map(x->x.getValue())
                .filter(v->v>0).orElse(null);
        }catch(RuntimeException|LinkageError e){return null;}
    }
    // Minecraft lore has no automatic wrapping. Keep mixed Chinese/ASCII readable.
    static List<String> wrapLore(String line){
        List<String> result=new ArrayList<>();
        if(line==null||line.isEmpty())return List.of("");
        StringBuilder current=new StringBuilder();int width=0;
        for(int cp:line.codePoints().toArray()){
            int w=cp<128?1:2;
            if(width+w>56&&current.length()>0){result.add(current.toString());current.setLength(0);width=0;}
            current.appendCodePoint(cp);width+=w;
        }
        if(current.length()>0)result.add(current.toString());
        return List.copyOf(result);
    }
    private void industryAction(Player p,Action action){
        var industry=plugin.industryMilestones();
        if(industry==null||!industry.enabled()||p.isOp()||p.getGameMode()!=GameMode.SURVIVAL)return;
        // Claim and both proof actions revalidate all permissions/state in the native service.
        try{switch(action.kind()){
            case INDUSTRY_CLAIM->{
                if(!P4SupplementData.EXPECTED_MILESTONES.contains(action.key()))return;
                industry.claim(p,action.key());open(p,Page.TECH,0);
            }
            case INDUSTRY_REGISTER->{p.sendMessage("§6"+industry.registerWorkshop(p));open(p,Page.TECH,0);}
            case INDUSTRY_CARGO->p.sendMessage("§6"+industry.startCargoVerification(p));
            default->{}
        }}catch(RuntimeException|LinkageError e){p.sendMessage("§e工业入口暂不可用，请稍后重试。");}
    }
    private static NativeQuestViews.Card findTrack(NativeQuestViews.View v,String id){
        return java.util.stream.Stream.of(v.active(),v.story(),v.today()).flatMap(List::stream)
            .filter(c->c.quest().getId().equals(id)&&(c.state()==NativeQuestViews.State.ACTIVE||c.state()==NativeQuestViews.State.AVAILABLE)).findFirst().orElse(null);
    }
    private NativeQuestViews.Card trackedCard(Player p,NativeQuestViews.View v){
        String id=trackedId(p);if(id==null||id.startsWith("world:")||id.startsWith(ActivityTracking.PREFIX))return null;
        var c=findTrack(v,id);if(c==null&&v.ready()){
            var done=v.story().stream().filter(x->x.quest().getId().equals(id)&&x.state()==NativeQuestViews.State.DONE).findFirst();
            clearTrack(p);p.saveData();done.ifPresent(x->p.sendMessage("§a已完成固定任务："+x.quest().getName()));
        }return c;
    }
    private Expansion.ActivityView trackedActivity(Player p,List<Expansion.ActivityView> activities){
        String raw=trackedId(p);if(raw==null||!raw.startsWith(ActivityTracking.PREFIX))return null;
        String key=raw.substring(ActivityTracking.PREFIX.length());
        var a=activities.stream().filter(v->v.key().equals(key)).findFirst().orElse(null);
        if(a!=null&&a.open()&&!a.complete())return a;
        if(a!=null&&!a.complete()&&System.currentTimeMillis()<a.end())return null; // pause is temporary
        clearTrack(p);p.saveData();return null;
    }
    @EventHandler(priority=EventPriority.MONITOR) public void questDone(me.pikamug.quests.events.quester.BukkitQuesterPostCompleteQuestEvent e){
        if(!Bukkit.isPrimaryThread()||e.getQuester()==null||e.getQuest()==null)return;
        Player p=Bukkit.getPlayer(e.getQuester().getUUID());
        if(p!=null&&e.getQuest().getId().equals(trackedId(p))){clearTrack(p);p.saveData();p.sendMessage("§a已完成固定任务："+e.getQuest().getName());}
        if(p!=null&&"vol22".equals(e.getQuest().getId())&&!p.isOp()&&p.getGameMode()==GameMode.SURVIVAL&&p.hasPermission(MenuPolicy.PERM_MENU)){
            var industry=plugin.industryMilestones();
            if(industry!=null&&industry.enabled())p.sendMessage(Component.text("工程师：本次委托完成，别忘了领取工业里程碑补给。 ")
                .append(Component.text("[打开科技指南]").color(NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/menu tech"))));
        }
    }
    void refreshPinnedWorld(){
        for(Player p:Bukkit.getOnlinePlayers()){
            String key=trackedId(p);if(key!=null&&key.startsWith("world:")&&plugin.dashboardPlayerAllowed(p))try{worldMenu.trackedWorld(p);}catch(RuntimeException|LinkageError ignored){}
        }
    }
    void track(Player p,String id){
        if(!p.isOnline()||!p.hasPermission(MenuPolicy.PERM_MENU)||!plugin.dashboardPlayerAllowed(p))return;
        if("off".equalsIgnoreCase(id)){clearTrack(p);p.saveData();p.sendMessage("§7已取消固定任务。");return;}
        if(id==null||!id.matches("[a-z0-9_]{1,48}")){p.sendMessage("§e从任务详情点击追踪，或 /menu track off 取消。");return;}
        var c=findTrack(plugin.personalQuestView(p),id);if(c==null){p.sendMessage("§e该任务目前无法追踪；请返回任务列表。");return;}
        p.getPersistentDataContainer().set(trackKey,PersistentDataType.STRING,id);p.saveData();p.sendMessage("§a已固定："+c.quest().getName()+"。/menu 查看。");
    }
    void onQuest(Player p,String id){
        var v=plugin.personalQuestView(p);if(!v.ready()){p.sendMessage("§e任务状态暂不可读取。");return;}
        var card=java.util.stream.Stream.of(v.active(),v.story(),v.today()).flatMap(List::stream)
            .filter(c->c.quest().getId().equals(id)).findFirst().orElse(null);
        if(card==null){p.sendMessage("§e该任务已不在当前列表，请重新打开手册。");return;}
        NativeQuestViews.sendCard(p,card);
        if(card.state()==NativeQuestViews.State.ACTIVE)plugin.dashboardQuestObjectives(p,id);
        if(card.state()==NativeQuestViews.State.ACTIVE||card.state()==NativeQuestViews.State.AVAILABLE){
            boolean selected=id.equals(trackedId(p));
            p.sendMessage(Component.text(selected?"[取消追踪]":"[追踪本任务]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand(selected?"/menu track off":"/menu track "+id)));
        }

        p.sendMessage(Component.text("[返回任务列表]").clickEvent(ClickEvent.runCommand(NativeDailyCouponService.isDaily(id)?"/menu today":"/menu tasks")));
    }
    void onActivity(Player p,String id){
        var opt=plugin.dashboardActivity(p,id);if(opt.isEmpty()){p.sendMessage("§e活动已不在当前列表，请重新打开手册。");return;}
        var a=opt.get();
        p.sendMessage("§6【"+a.title()+"】 "+activityCategory(a)+" · "+activityStatus(a));
        p.sendMessage("§7"+activityClock(a,System.currentTimeMillis())+"；领取截止："+NativeQuestViews.at(a.end()+ExpansionLedger.GRACE));
        String personal=activityPersonalHint(a);if(!personal.isBlank())p.sendMessage("§7"+personal);
        for(var g:a.goals())p.sendMessage("§7"+g.label()+" "+g.count()+"/"+g.target()+" · "+activityGoalHint(a,g));
        p.sendMessage("§a奖励："+a.rewardDisplay());
        if(a.open()&&!a.navigationHint().isBlank())p.sendMessage("§7"+a.navigationHint());
        if(a.claimable())p.sendMessage(Component.text("[填写领奖命令]").clickEvent(ClickEvent.suggestCommand("/wq activities claim "+a.key())));
        p.sendMessage(Component.text("[活动操作与参与方式]").clickEvent(ClickEvent.runCommand("/menu activities")));
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void click(InventoryClickEvent e){
        if(!(e.getView().getTopInventory().getHolder() instanceof Holder h))return;
        e.setCancelled(true);
        if(!(e.getWhoClicked() instanceof Player p)||!p.getUniqueId().equals(h.owner)||h.busy||!simpleClick(e.getClick()))return;
        Action a=h.actions.get(e.getRawSlot());if(a==null||e.getRawSlot()<0||e.getRawSlot()>=h.inv.getSize())return;
        if(plugin.inResourceWorld(p)&&!resourceReadAction(a)){p.sendMessage("此操作请返回主世界完成。");return;}
        h.busy=true;
        Bukkit.getScheduler().runTask(plugin,()->{
            if(!p.isOnline()||p.isDead()||p.getOpenInventory().getTopInventory().getHolder()!=h||!p.hasPermission(MenuPolicy.PERM_MENU)||!plugin.dashboardPlayerAllowed(p))return;
            if(a.kind()==Kind.PAGE){open(p,Page.valueOf(a.key()),a.page());return;}
            p.closeInventory();
            switch(a.kind()){
                case NAV->{if(safeNav(a.key()))p.performCommand(a.key());}
                case FEATURE->HandbookFeatures.run(plugin,p,a.key());
                case LINK->{if(Set.of("/","/guide/changelog.html","/guide/feedback.html","/guide/tools.html#player-locator").contains(a.key()))p.sendMessage(Component.text("点击打开网页").clickEvent(ClickEvent.openUrl(MenuPolicy.GUIDE_HOST+a.key())));}
                case QUEST->{if(plugin.chapterDashboardData()!=null)worldMenu.quest(p,a.key(),x->open(x,h.page,h.index));else onQuest(p,a.key());}
                case EVENT->{if(plugin.chapterDashboardData()!=null)worldMenu.activity(p,a.key());else onActivity(p,a.key());}
                case WORKSHOP_DEFENSE->worldMenu.workshopDefense(p);
                case BOSS_CHALLENGE->worldMenu.bossChallenge(p);
                case INCIDENT_DISPATCH->{plugin.dashboardStartIncident(p);open(p,Page.EVENTS,0);}
                case NEWYEAR_SIGNIN->p.performCommand("wq activities "+("spring".equals(a.key())?"spring":"newyear"));
                case WORLD_TRACK->worldMenu.openTrackedWorld(p);
                case INDUSTRY_CLAIM,INDUSTRY_REGISTER,INDUSTRY_CARGO->industryAction(p,a);
                default->{}
            }
        });
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void drag(InventoryDragEvent e){
        if(e.getView().getTopInventory().getHolder() instanceof Holder)e.setCancelled(true);
    }
}