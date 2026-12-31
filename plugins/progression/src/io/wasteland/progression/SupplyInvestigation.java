package io.wasteland.progression;
import com.deleted.xapocalypse.xApocalypse;
import io.wasteland.progression.api.*;
import java.io.IOException;
import java.util.function.*;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.*;
import org.bukkit.plugin.java.JavaPlugin;
/** Compatibility facade for A1 and A2 phase-specific operations; combat runtime exists exactly once. */
final class SupplyInvestigation {
    static final NamespacedKey KEY=SceneKind.SUPPLY.tag;
    static boolean owned(Entity e){return SceneCombat.owned(e);}
    private final JavaPlugin plugin;private final ExpansionLedger db;private final IntSupplier era;private final SceneCombat combat;
    SupplyInvestigation(JavaPlugin plugin,xApocalypse xa,String world,RegionQueryService regions,RegionSpawnBudget budget,
                        ExpansionLedger db,IntSupplier era,BooleanSupplier allowed,BooleanSupplier safe,SceneCombat.WorkshopCompletion workshopCompletion)throws IOException{
        this.plugin=plugin;this.db=db;this.era=era;combat=new SceneCombat(plugin,xa,world,regions,budget,db,era,allowed,safe,workshopCompletion);
    }
    boolean running(){return combat.running();}
    void frostGate(BooleanSupplier gate){combat.frostGate(gate);}
    boolean canOffer(){return combat.canOffer(SceneKind.SUPPLY);}
    boolean canOffer(SceneKind kind){return combat.canOffer(kind);}
    boolean canOfferRelay(){return combat.canOfferRelay();}
    void bossCompletion(SceneCombat.BossCompletion c){combat.bossCompletion(c);}
    WorkshopDefensePolicy.View bossView(Player p,String reward){return combat.bossView(p,reward);}
    void bossAction(Player p,String action,long now)throws IOException{combat.bossAction(p,action,now);}
    String status(ExpansionLedger.Cycle c){return combat.status(c);}
    void tick(long now){combat.tick(now);}
    void close(){combat.close();}
    int workshopMembers(){return combat.workshopMembers();}
    WorkshopDefensePolicy.View workshopView(Player p,String reward){return combat.workshopView(p,reward);}
    void workshopAction(Player p,String action,long now)throws IOException{combat.workshopAction(p,action,now);}
    private boolean current(Player p,ExpansionLedger.Cycle c,SceneKind k,int radius,long now){
        if(k==null||!k.matches(c)||!db.open(c,now,era.getAsInt())||db.pending().isPresent()||!combat.healthy()){
            p.sendMessage("§e行动暂不可用：请等待服务器恢复安全条件。");return false;}
        if(combat.currentSite(k)==null||!combat.local(k,p,radius)){
            p.sendMessage("§e请到已核验开放的"+k.locationName()+"公共区域内操作。");return false;}
        return true;
    }
    boolean canDonate(Player p,ExpansionLedger.Cycle c,ExpansionLedger.Goal g,long now){
        var prepared=PreparedScenePolicy.of(c);
        if(prepared!=null){var k=SceneKind.of(c);if(!prepared.donationGoal(g)||!current(p,c,k,8,now)||!combat.enabled(k))return false;
            if(!db.preparedDonationAllowed(c,g)){p.sendMessage("§e先完成现场调查，再交付所需物资（战斗开始后不能交付）。");return false;}return true;
        }
        if(!WirelessRescuePolicy.donationGoal(g)||!current(p,c,SceneKind.RESCUE,8,now))return false;
        if(!db.rescueState(c).equals("CLEARED")){p.sendMessage("§e先击退本场感染者，再在旧信号站交付急救补给。");return false;}
        return true;
    }
    void act(Player p,ExpansionLedger.Cycle c,ExpansionLedger.Goal g,long now)throws IOException{
        var k=SceneKind.of(c);
        if(k==SceneKind.RELAY&&g.id().equals(PreparedScenePolicy.RELAY.inspect)){
            if(!combat.enabled(k)||!combat.healthy()||!combat.relayStartLocal(p)||!db.open(c,now,era.getAsInt())||db.pending().isPresent()){p.sendMessage("§e到公开核验的西部复兴工坊现场；路线尚未开放时不能进入。");return;}
            if(db.preparedInspect(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage("§a运输记录已登记。下一步：赴东南应急哨站核对路标。");else p.sendMessage("§7已登记或暂不可用。");return;
        }
        if(!current(p,c,k,k!=null&&(g.id().equals(k.combatGoal)||k.prepared()!=null)?12:8,now))return;
        if(k==SceneKind.RELAY&&g.id().equals("i2_relay_route")){
            if(combat.enabled(k)&&combat.localAt(k,p,PreparedScenePolicy.RELAY.last)&&db.relayRouteCredit(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage("§a路标核对完成。请现场交付红石12、铜锭8。");else p.sendMessage("§e须先在西工坊登记，再赴哨站核对。");return;
        }
        if(g.id().equals(k.combatGoal)){combat.startOrJoin(k,p,c,now);return;}
        var prepared=k.prepared();
        if(prepared!=null){
            if(g.id().equals(prepared.inspect)){
                if(!combat.enabled(k)||!combat.localAt(k,p,prepared.near)){p.sendMessage("§e请在现场调查点范围内操作。");return;}
                if(db.preparedInspect(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage(k==SceneKind.GRID?"§a检查完成。请在现场交付红石×6和铜锭×4。":"§a调查完成。请在现场交付煤炭×12以稳定取样装置。");else p.sendMessage("§7已调查或暂不可用。");return;
            }
            if(g.id().equals(prepared.finish)){
                if(!combat.localAt(k,p,prepared.last)||!db.preparedCanRecover(c,p.getUniqueId(),now,era.getAsInt())){p.sendMessage("§e须清场并交齐材料，实际贡献者到最终操作点才可完成。");return;}
                if(k==SceneKind.GRID){if(!combat.startCalibration(c,p,now,Expansion.hasPowerResearch(p)))p.sendMessage("§e校准已进行、时间不足或现场暂不可用。");return;}
                if(db.preparedRecover(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage(k==SceneKind.RELAY?"§a运输线记录已交接。返回联络员附近领取奖励。":"§a样本已密封。返回联络员附近领取奖励。");return;
            }
            p.sendMessage("§e未知操作");return;
        }
        switch(g.id()){
            case SupplyInvestigationPolicy.CLUE -> {
                if(!combat.enabled(k)){p.sendMessage("§7现场行动已暂停新开。");return;}
                if(db.supplyClue(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage("§a找到遗失运输记录。下一步：在信号站点击「拦截感染者」开始报名。");
                else p.sendMessage("§7线索已调查或当前不可操作。");
            }
            case SupplyInvestigationPolicy.RECOVER -> {
                if(db.supplyRecover(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage("§a遗失补给已回收，本次现场行动完成。返回联络员附近领取奖励。");
                else p.sendMessage("§e须完成本场拦截且有有效战斗贡献的玩家，才能在现场回收。");
            }
            case WirelessRescuePolicy.SIGNAL -> {
                if(!combat.enabled(k)){p.sendMessage("§7现场行动已暂停新开。");return;}
                if(db.rescueSignal(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage("§a求救广播已接通。需要烤马铃薯×8、玻璃瓶×4。清理感染者后到站提交；可由同伴分担。");
                else p.sendMessage("§7广播已接通或当前不可操作。");
            }
            case WirelessRescuePolicy.EVAC -> {
                if(db.rescueEvacuate(c,p.getUniqueId(),now,era.getAsInt()))p.sendMessage("§a救援物资已到位，幸存者撤离确认完成。返回联络员附近领取活动奖励。");
                else p.sendMessage("§e须先完成清理感染者和两种现场物资提交，有实际战斗或捐献贡献者才能确认撤离。");
            }
            default -> p.sendMessage("§e未知操作");
        }
    }
}
