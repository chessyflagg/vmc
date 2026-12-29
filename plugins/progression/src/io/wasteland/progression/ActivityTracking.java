package io.wasteland.progression;

import io.wasteland.progression.api.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;

/** Pure presentation on the existing frozen cycle; no entity/block access, teleport or chunk loads. */
final class ActivityTracking {
    static final String PREFIX="activity:";
    static Expansion.GoalView next(List<Expansion.GoalView> goals){return goals.stream().filter(g->!g.done()).findFirst().orElse(null);}
    static String direction(double dx,double dz){
        if(Math.hypot(dx,dz)<8)return "已到附近";
        String[] dirs={"北","东北","东","东南","南","西南","西","西北"};
        return dirs[Math.floorMod((int)Math.round(Math.atan2(dx,-dz)*4/Math.PI),8)];
    }
    static String describe(String title,double x,double z,double px,double pz){
        long distance=Math.round(Math.hypot(x-px,z-pz));
        return title+" · "+(distance<8?"已到附近":direction(x-px,z-pz)+"方约"+distance+"格");
    }
    static String checkpointLabel(String id){
        String plain=id.startsWith("i2_")?id.substring(3):id;
        return switch(plain){case "rescue_return_v3"->"返回营地 · 撤离登记";case "repair_confirm_v3"->"旧信号站 · 复核应急修复";case "patrol_recover_v3"->"巡逻点 · 回收物资登记";default->"";};
    }
    static boolean finalCheckpoint(ExpansionLedger.Cycle c,ExpansionLedger.Goal g){return NewYear2027.isFinal(c,g)||"incident".equals(c.category())&&"visit".equals(g.type())&&!checkpointLabel(g.id()).isEmpty();}
    static boolean priorDone(List<ExpansionLedger.Goal> goals,ExpansionLedger.Goal finalGoal,java.util.function.ToIntFunction<ExpansionLedger.Goal> count){return goals.stream().filter(g->!g.id().equals(finalGoal.id())).allMatch(g->count.applyAsInt(g)>=g.target());}
    static boolean publicReady(RegionSnapshot r,String world){return r!=null&&r.publicVisible()&&world.equals(r.world())&&r.state()!=RegionState.UNDISCOVERED&&!r.isPaused()&&r.verifiedReady()&&"NONE".equals(r.transitionState());}
    static boolean publicWaiting(RegionSnapshot r,String world){return r!=null&&r.publicVisible()&&world.equals(r.world())&&r.state()!=RegionState.UNDISCOVERED&&r.operationalState()==RegionOperationalState.ACTIVE&&"NONE".equals(r.transitionState())&&"waiting_unloaded".equalsIgnoreCase(r.verificationState());}
    static String hint(ExpansionLedger.Cycle c,List<Expansion.GoalView> goals,Player p,String world){
        if(p==null||!p.isOnline()||p.isDead()||p.isOp()||p.getGameMode()!=GameMode.SURVIVAL)return "";
        var goal=next(goals);if(goal==null)return "";
        if(!world.equals(p.getWorld().getName()))return "返回主世界继续活动";
        var here=p.getLocation();
        try{
            if(NewYear2027.isCycle(c))return switch(goal.id()){
                case NewYear2027.LIAISON->describe("营地联络员",11.5,13.5,here.getX(),here.getZ());
                case NewYear2027.LANTERN->describe("补给站",13,12,here.getX(),here.getZ());
                case NewYear2027.DAWN->describe("复兴纪念碑",10.5,12.5,here.getX(),here.getZ());
                case NewYear2027.PATROL->"在主世界寻找并清理感染者";
                default->"";
            };
            boolean roam="roam".equals(c.category());
            var query=Bukkit.getServicesManager().load(RegionQueryService.class);
            if(roam&&!goal.type().equals("visit")){
                if(query==null||!query.isBusinessAvailable())return "公共区域状态暂不可用";
                var meet=c.goals().stream().filter(g->g.type().equals("npc")).findFirst().orElse(null);
                if(meet==null)return "";
                String[] a=meet.arg().split(",",-1);if(a.length!=4)return "";
                var r=query.getRegion(a[0]).orElse(null);if(!publicReady(r,world))return "旅人区域暂未开放或暂停";
                if(Math.hypot(r.centerX()-here.getX(),r.centerZ()-here.getZ())>48)return describe(r.title(),r.centerX(),r.centerZ(),here.getX(),here.getZ());
                int x=Integer.parseInt(a[1]),y=Integer.parseInt(a[2]),z=Integer.parseInt(a[3]);
                var loc=new Location(p.getWorld(),x+.5,y,z+.5);
                if(!p.getWorld().isChunkLoaded(x>>4,z>>4)||query.getRegionAt(loc).filter(rr->rr.id().equals(r.id())&&publicReady(rr,world)).isEmpty())return "已到"+r.title()+"附近，寻找旅人";
                return describe("旅人所在区域",loc.getX(),loc.getZ(),here.getX(),here.getZ());
            }
            if(goal.type().equals("donate"))return describe("补给站",13,12,here.getX(),here.getZ());
            String pos=goal.type().equals("visit")?goal.arg():goal.type().equals("kill")&&goal.arg().endsWith("_local")?c.goals().stream().filter(g->g.type().equals("visit")&&!finalCheckpoint(c,g)).map(ExpansionLedger.Goal::arg).findFirst().orElse(""):"";
            if(pos.isBlank())return "";
            if(query==null||!query.isBusinessAvailable())return "公共区域状态暂不可用";
            int[] a=Expansion.position(pos);var loc=new Location(p.getWorld(),a[0]+.5,a[1],a[2]+.5);
            var r=query.getRegionAt(loc).orElse(null);
            if(r!=null&&!publicReady(r,world)){if(!roam&&publicWaiting(r,world))return describe(r.title(),loc.getX(),loc.getZ(),here.getX(),here.getZ())+" · 到场后加载验证";return "调查地点未开放或暂不可用";}
            if(roam&&r==null)return "公共调查地点暂不可用";
            // Non-roaming visit coordinates are already disclosed in the authored public activity.
            return describe(r==null?"任务指定地点":r.title(),loc.getX(),loc.getZ(),here.getX(),here.getZ());
        }catch(RuntimeException|LinkageError ex){return "目标方向暂不可读取";}
    }
}
