package io.wasteland.progression;
import java.util.*;
import java.util.function.ToIntFunction;
/** Two material-first scenes. Each immutable descriptor also defines its exact persisted version. */
enum PreparedScenePolicy {
    GRID("blackout_stabilization","电网故障 · 紧急稳压","grid","西部复兴工坊",1,
         "-53,76,34,8","-53,76,34,12","-53,76,34,8",
         "grid_inspect","grid_defend","grid_calibrate",List.of("grid_wire","grid_copper"),List.of("REDSTONE","COPPER_INGOT"),List.of(6,4),List.of(20,15),10,40,15),
    FROST("frost_sample","北境告警 · 冻尸样本","frost","北部矿区前哨",2,
         "-168,107,-172,4","-168,107,-172,12","-174,107,-176,3",
         "frost_inspect","frost_battle","frost_sample",List.of("frost_fuel"),List.of("COAL"),List.of(12),List.of(20),15,50,15),
    RELAY("deep_relay","重返失联运输线","relay","东南应急哨站",1,
         "-53,76,34,8","190,64,158,12","190,64,158,8",
         "relay_records","relay_intercept","relay_recover",List.of("relay_wire","relay_copper"),List.of("REDSTONE","COPPER_INGOT"),List.of(12,8),List.of(20,15),10,30,10);
    final String template,title,prefix,siteName,near,arena,last,inspect,combat,finish;
    final int era;final List<ExpansionLedger.Goal> goals;final Map<String,Integer> weights;
    PreparedScenePolicy(String template,String title,String prefix,String siteName,int era,String near,String arena,String last,
                        String inspect,String combat,String finish,List<String> ids,List<String> material,List<Integer> quantity,List<Integer> values,int inspectWeight,int combatWeight,int finishWeight){
        this.template=template;this.title=title;this.prefix=prefix;this.siteName=siteName;this.era=era;this.near=near;this.arena=arena;this.last=last;
        this.inspect="i2_"+inspect;this.combat="i2_"+combat;this.finish="i2_"+finish;
        var gs=new ArrayList<ExpansionLedger.Goal>();var ws=new LinkedHashMap<String,Integer>();
        gs.add(new ExpansionLedger.Goal(this.inspect,"action",near,1));ws.put(this.inspect,inspectWeight);
        for(int i=0;i<ids.size();i++){String id="i2_"+ids.get(i);gs.add(new ExpansionLedger.Goal(id,"donate",material.get(i),quantity.get(i)));ws.put(id,values.get(i));}
        gs.add(new ExpansionLedger.Goal(this.combat,"combat",arena,1000));ws.put(this.combat,combatWeight);
        gs.add(new ExpansionLedger.Goal(this.finish,"action",last,1));ws.put(this.finish,finishWeight);
        if("relay".equals(prefix)){gs.add(1,new ExpansionLedger.Goal("i2_relay_route","action","190,64,158,8",1));ws.put("i2_relay_route",15);}
        this.goals=List.copyOf(gs);this.weights=Map.copyOf(ws);
    }
    static PreparedScenePolicy of(ExpansionLedger.Cycle c){if(c==null||!ActivityPolicy.V2.equals(c.policy()))return null;for(var k:values())if(k.category().equals(c.category())&&k.title.equals(c.title())&&c.era()==k.era&&k.valid(c.goals(),c.weights()))return k;return null;}
    static PreparedScenePolicy of(Expansion.ActivityView a){if(a==null)return null;for(var p:values())if(p.title.equals(a.title())&&a.goals().stream().anyMatch(g->p.inspect.equals(g.id())))return p;return null;}
    String category(){return this==RELAY?"expedition":"incident";}
    boolean valid(List<ExpansionLedger.Goal> gs,Map<String,Integer> ws){return goals.equals(gs)&&weights.equals(ws);}
    static boolean validGoals(List<ExpansionLedger.Goal> gs,Map<String,Integer> ws){return Arrays.stream(values()).anyMatch(p->p.valid(gs,ws));}
    static boolean validIdentity(String category,String title,int era,List<ExpansionLedger.Goal> gs,Map<String,Integer> ws){return Arrays.stream(values()).anyMatch(p->p.category().equals(category)&&p.title.equals(title)&&p.era==era&&p.valid(gs,ws));}
    boolean donationGoal(ExpansionLedger.Goal g){return g!=null&&"donate".equals(g.type())&&goals.contains(g);}
    ExpansionLedger.Goal battle(){return goals.get(goals.size()-2);}
    ExpansionLedger.Goal finalGoal(){return goals.getLast();}
    boolean prepared(ToIntFunction<ExpansionLedger.Goal> n){return goals.subList(0,goals.size()-2).stream().allMatch(g->n.applyAsInt(g)>=g.target());}
    int donated(ToIntFunction<ExpansionLedger.Goal> n){return goals.stream().filter(g->g.type().equals("donate")).mapToInt(n).sum();}
    boolean qualified(ToIntFunction<ExpansionLedger.Goal> n){return n.applyAsInt(battle())>=100||donated(n)>=4;}
    boolean actionable(Expansion.ActivityView a,Expansion.GoalView g){
        if(!a.open()||a.complete()||g.done())return false;
        if(g.id().equals(inspect))return true;
        if(this==RELAY&&g.id().equals("i2_relay_route"))return a.goals().getFirst().done();
        if(g.type().equals("donate"))return a.goals().stream().filter(x->x.id().equals(inspect)||x.id().equals("i2_relay_route")).allMatch(Expansion.GoalView::done)&&a.goals().stream().filter(x->x.id().equals(combat)).noneMatch(Expansion.GoalView::done);
        if(g.id().equals(combat))return a.goals().stream().filter(x->x.id().equals(inspect)||x.id().equals("i2_relay_route")||x.type().equals("donate")).allMatch(Expansion.GoalView::done);
        return g.id().equals(finish)&&a.goals().stream().filter(x->!x.id().equals(finish)).allMatch(Expansion.GoalView::done);
    }
    String donationLocation(){return this==RELAY?last:this==GRID?near:"-168,107,-172,8";}
    static String localDonation(ExpansionLedger.Cycle c){if(WirelessRescuePolicy.isCycle(c))return WirelessRescuePolicy.NEAR;var p=of(c);return p==null?"":p.donationLocation();}
    static String localDonation(Expansion.ActivityView a){if(WirelessRescuePolicy.isView(a))return WirelessRescuePolicy.NEAR;var p=of(a);return p==null?"":p.donationLocation();}
    static String label(String id){return switch(id){case "i2_grid_inspect"->"检查稳压设施";case "i2_grid_defend"->"守住校准点 · 现场报名";case "i2_grid_calibrate"->"校准并确认恢复";case "i2_frost_inspect"->"核对异常踪迹";case "i2_frost_battle"->"击退冻尸巡群 · 现场报名";case "i2_frost_sample"->"收集并密封样本";case "i2_relay_records"->"西工坊检查运输记录";case "i2_relay_route"->"哨站核对路标";case "i2_relay_intercept"->"拦截感染者 · 现场报名";case "i2_relay_recover"->"现场交接运输记录";default->"";};}
    String hint(Expansion.GoalView g){if(this==RELAY){if(g.id().equals(inspect))return "西部复兴工坊8格内检查记录；可分日继续";if(g.id().equals("i2_relay_route"))return "实地到达东南应急哨站核对路标";if(g.type().equals("donate"))return "两处调查完成后在哨站8格内交付；可分工";if(g.id().equals(combat))return "物资齐备后20秒报名；失败15分钟后可重试，最多3次";return "清场后实际战斗或交付者在哨站交接";}
        if(g.id().equals(inspect))return "到"+siteName+"现场点击调查";
        if(g.type().equals("donate"))return "调查后在"+siteName+"8格内交付实物，可由同伴分担";
        if(g.id().equals(combat))return "物资齐备后20秒报名；躲开特殊感染者3秒预警范围";
        return this==GRID?"清场后实际贡献者现场静止校准6秒；已解锁基础能源研究仅3秒":"清场后实际贡献者到第二采样点点击密封";}
}
