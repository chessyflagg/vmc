package io.wasteland.progression;
import io.wasteland.progression.season.*;
import java.util.*;
import java.time.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import me.pikamug.quests.BukkitQuestsPlugin;
import me.pikamug.quests.quests.Quest;
import me.pikamug.quests.player.BukkitQuester;
import me.pikamug.quests.events.quester.BukkitQuesterPostCompleteQuestEvent;
/** Native personal daily completion. Quests remains authoritative; one persisted account receipt/date/quest/player. */
final class NativeDailyCouponService implements Listener,AutoCloseable{
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    static final Set<String> DAILY=Set.of("daily_1_torch","daily_1_iron","daily_1_relay","daily_2_bread","daily_2_copper","daily_2_patrol","daily_3_bottle","daily_3_fish","daily_3_coal","daily_4_chest","daily_4_boat","daily_4_relay","daily_5_torch","daily_5_iron","daily_5_patrol","daily_6_bread","daily_6_coal","daily_6_furnace","daily_7_bottle","daily_7_fish","daily_7_copper");
    static boolean isDaily(String id){return DAILY.contains(id)||DailyChoicePolicy.alternate(id);}
    static final java.util.Map<AccountEntitlementLedger.EntitlementKind,Long> GRANTS=loadGrantPolicy();
    private static java.util.Map<AccountEntitlementLedger.EntitlementKind,Long> loadGrantPolicy(){
        var props=new java.util.Properties();
        try(var in=NativeDailyCouponService.class.getResourceAsStream("/daily-coupon-policy.properties")){
            if(in==null)throw new IllegalStateException("missing daily coupon policy");props.load(in);
            if(!"1".equals(props.getProperty("policy-version"))||props.size()!=3)throw new IllegalStateException("unknown daily coupon policy");
            var t=AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON;
            var r=AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON;
            long a=Long.parseLong(props.getProperty(t.name())),b=Long.parseLong(props.getProperty(r.name()));
            if(a<1||a>64||b<1||b>64)throw new IllegalStateException("daily coupon quantity");
            return java.util.Map.of(t,a,r,b);
        }catch(java.io.IOException e){throw new IllegalStateException("daily coupon policy unavailable",e);}
    }
    static String grantLabel(){return GRANTS.entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
        .map(e->e.getKey().displayNameZh()+"×"+e.getValue()).collect(java.util.stream.Collectors.joining("、"));}
    final JavaPlugin plugin;final BukkitQuestsPlugin quests;final AccountEntitlementLedger account;final SeasonActorPolicy actors;final long start;
    NativeDailyCouponService(JavaPlugin p, BukkitQuestsPlugin q,AccountEntitlementLedger a,SeasonActorPolicy actors,long start){
        if(start<=0)throw new IllegalArgumentException("daily coupon activation cutoff required");plugin=p;quests=q;account=a;this.actors=actors;this.start=start;
        if(!q.getLoadedQuests().stream().map(Quest::getId).collect(java.util.stream.Collectors.toSet()).containsAll(DAILY))throw new IllegalStateException("native daily catalog mismatch");
        Bukkit.getPluginManager().registerEvents(this,plugin);
    }
    static String verifiedReceiptKey(String id,UUID user,long at,long start,long now){
        if(!isDaily(id)||user==null||at<start||at>now+3000L||now-at>90L*86400000L)return null;
        LocalDate date=Instant.ofEpochMilli(at).atZone(ZONE).toLocalDate();
        // Day restriction is enforced by the native PreStart event. Valid accepted quests may be completed later.
        // Receipt keyed by actual completion date, so a delayed completion earns its original attached coupon.
        return "daily-"+DailyChoicePolicy.family(id)+"-"+date+"-"+user;
    }
    private boolean allowed(Player p){return p!=null&&p.isOnline()&&p.getGameMode()==GameMode.SURVIVAL&&actors.allowsPlayerAction(p.getUniqueId(),p.isOp())&&account.fault().isEmpty();}
    private void apply(BukkitQuester q,Quest quest,boolean live){
        if(!Bukkit.isPrimaryThread()||q==null||quest==null)return;UUID uid=q.getUUID();Player p=Bukkit.getPlayer(uid);
        if(!allowed(p)||!quests.getLoadedQuests().stream().anyMatch(v->v==quest))return;
        Long at=q.getCompletedTimes().get(quest);if(at==null||q.getAmountsCompleted().getOrDefault(quest,0)<1||!q.getCompletedQuests().contains(quest))return;
        long now=System.currentTimeMillis();String receipt=verifiedReceiptKey(quest.getId(),uid,at,start,now);
        if(receipt==null||(live&&now-at>120000L))return;
        var grant=GRANTS;
        try{
            if(account.hasAppliedGrant(receipt,uid,grant))return;
            if(!q.saveData())return; // native completion must persist before coupon is credited
            var result=account.grantFromVerifiedReceipt(receipt,uid,grant);
            if(result.outcome()==AccountEntitlementLedger.GrantOutcome.APPLIED)p.sendMessage("§a个人日常委托完成，获赠"+grantLabel()+"。");
        }catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("Daily coupon reconciliation unavailable: "+ex.getClass().getSimpleName());}
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void complete(BukkitQuesterPostCompleteQuestEvent e){
        if(!Bukkit.isPrimaryThread())return;
        var q=e.getQuester();var quest=e.getQuest();if(q==null||quest==null||!isDaily(quest.getId()))return;
        Bukkit.getScheduler().runTask(plugin,()->apply(q,quest,true));
    }
    @EventHandler(priority=EventPriority.MONITOR) public void join(PlayerJoinEvent e){
        UUID id=e.getPlayer().getUniqueId();Bukkit.getScheduler().runTaskLater(plugin,()->{
            Player p=Bukkit.getPlayer(id);if(!allowed(p))return;var q=quests.getQuester(id);
            if(q!=null)for(Quest quest:quests.getLoadedQuests())if(isDaily(quest.getId()))apply(q,quest,false);
        },20L);
    }
    @Override public void close(){HandlerList.unregisterAll(this);}
}