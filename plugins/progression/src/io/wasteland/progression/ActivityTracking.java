package io.wasteland.progression;

import io.wasteland.progression.api.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;

/** Pure presentation on the existing frozen cycle; no entity/block access, teleport or chunk loads. */
final class ActivityTracking {
    static final String PREFIX="activity:";
    static final String TRACK_KEY="survivor_handbook_track_v1";
    static String trackedCycle(String value){
        if(value==null||!value.startsWith(PREFIX))return "";
        String key=value.substring(PREFIX.length());
        return MenuPolicy.isValidToken(key)?key:"";
    }
    static ExpansionLedger.Goal trackedVisit(ExpansionLedger.Cycle c,java.util.function.ToIntFunction<ExpansionLedger.Goal> count){
        if(!"incident".equals(c.category()))return null;
        var next=c.goals().stream().filter(g->count.applyAsInt(g)<g.target()).findFirst().orElse(null);
        return next!=null&&"visit".equals(next.type())&&!finalCheckpoint(c,next)?next:null;
    }
    static double distanceSquared(int[] a,double x,double y,double z){
        double dx=x-a[0]-.5,dy=y-a[1],dz=z-a[2]-.5;
        return dx*dx+dy*dy+dz*dz;
    }
    static boolean inRange(int[] a,double x,double y,double z){
        return distanceSquared(a,x,y,z)<=a[3]*a[3];
    }
    static String visitLabel(String pos){
        int[] a=Expansion.position(pos);
        if(a[0]==10&&a[2]==12)return "复兴纪念碑";
        if(a[0]==36&&a[2]==36)return "旧信号站";
        if(a[0]==13&&a[2]==12)return "联络员附近";
        if(a[0]==544&&a[2]==-1168)return "冰原调查点";
        if(a[0]==-53&&a[2]==34)return "西部复兴工坊";
        if(a[0]==-168&&a[2]==-172)return "北部矿区前哨";
        if(a[0]==-174&&a[2]==-176)return "北部样本点";
        if(a[0]==190&&a[2]==158)return "东南应急哨站";
        return "任务调查点";
    }
    static String visitLocation(String pos){
        int[] a=Expansion.position(pos);
        return visitLabel(pos)+" ("+a[0]+","+a[1]+","+a[2]+") · "+a[3]+"格内";
    }
    static String visitDistance(String title,int[] a,double x,double y,double z){
        if(inRange(a,x,y,z))return title+" · 已到登记范围";
        long distance=(long)Math.ceil(Math.sqrt(distanceSquared(a,x,y,z)));
        double dx=a[0]+.5-x,dz=a[2]+.5-z,dy=a[1]-y;
        String vertical=Math.abs(dy)>3?" · "+(dy>0?"上":"下")+Math.round(Math.abs(dy))+"格":"";
        String heading=Math.hypot(dx,dz)>=8?direction(dx,dz)+"方 · ":"";
        return title+" · "+heading+"距离"+distance+"格（"+a[3]+"格内登记）"+vertical;
    }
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
        return switch(plain){case "rescue_return_v3"->"返回联络员附近 · 撤离登记";case "repair_confirm_v3"->"旧信号站 · 复核应急修复";case "patrol_recover_v3"->"巡逻点 · 回收物资登记";default->"";};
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
                case NewYear2027.LIAISON->describe("联络员",11.5,13.5,here.getX(),here.getZ());
                case NewYear2027.LANTERN->describe("联络员附近",13,12,here.getX(),here.getZ());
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
                var r=query.getRegion(a[0]).orElse(null);if(!publicReady(r,world)){if(publicWaiting(r,world))return describe(r.title(),r.centerX(),r.centerZ(),here.getX(),here.getZ())+" · 到场加载后寻找旅人";return "旅人区域暂未开放或暂停";}
                if(Math.hypot(r.centerX()-here.getX(),r.centerZ()-here.getZ())>48)return describe(r.title(),r.centerX(),r.centerZ(),here.getX(),here.getZ());
                int x=Integer.parseInt(a[1]),y=Integer.parseInt(a[2]),z=Integer.parseInt(a[3]);
                var loc=new Location(p.getWorld(),x+.5,y,z+.5);
                if(!p.getWorld().isChunkLoaded(x>>4,z>>4)||query.getRegionAt(loc).filter(rr->rr.id().equals(r.id())&&publicReady(rr,world)).isEmpty())return "已到"+r.title()+"附近，寻找旅人";
                return describe("旅人所在区域",loc.getX(),loc.getZ(),here.getX(),here.getZ());
            }
            String donationSite=PreparedScenePolicy.localDonation(c);
            if(goal.type().equals("donate")&&donationSite.isBlank())return describe("联络员附近",13,12,here.getX(),here.getZ());
            String pos=goal.type().equals("donate")?donationSite:Set.of("visit","action","combat").contains(goal.type())?goal.arg():goal.type().equals("kill")&&goal.arg().endsWith("_local")?c.goals().stream().filter(g->g.type().equals("visit")&&!finalCheckpoint(c,g)).map(ExpansionLedger.Goal::arg).findFirst().orElse(""):"";
            if(pos.isBlank())return "";
            if(query==null||!query.isBusinessAvailable())return "公共区域状态暂不可用";
            int[] a=Expansion.position(pos);var loc=new Location(p.getWorld(),a[0]+.5,a[1],a[2]+.5);
            var r=query.getRegionAt(loc).orElse(null);
            if(r!=null&&!publicReady(r,world)){if(!roam&&publicWaiting(r,world))return (goal.type().equals("visit")?visitDistance(visitLabel(pos),a,here.getX(),here.getY(),here.getZ()):describe(r.title(),loc.getX(),loc.getZ(),here.getX(),here.getZ()))+" · 到场后加载验证";return "调查地点未开放或暂不可用";}
            if(roam&&r==null)return "公共调查地点暂不可用";
            // Non-roaming visit coordinates are already disclosed in the authored public activity.
            return goal.type().equals("visit")?visitDistance(visitLabel(pos),a,here.getX(),here.getY(),here.getZ()):describe(r==null?visitLabel(pos):r.title(),loc.getX(),loc.getZ(),here.getX(),here.getZ());
        }catch(RuntimeException|LinkageError ex){return "目标方向暂不可读取";}
    }
}
