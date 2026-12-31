package io.wasteland.progression;
import java.io.IOException;
import java.util.*;
import org.bukkit.NamespacedKey;
import org.bukkit.plugin.java.JavaPlugin;
/** Two immutable scene definitions sharing one physical runtime. Future scene families register explicit ports. */
enum SceneKind {
    SUPPLY(SupplyInvestigationPolicy.TEMPLATE,SupplyInvestigationPolicy.TITLE,"special-supply-investigation-enabled",
           NamespacedKey.fromString("wastelandprogression:supply_investigation"),SupplyInvestigationPolicy.COMBAT,
           SupplyInvestigationPolicy.START_MIN_MS,List.of(Role.SENTINEL,Role.NORMAL,Role.NORMAL),SupplyInvestigationPolicy.SITE,36,72,36,8,12,20000L,240000L),
    RESCUE(WirelessRescuePolicy.TEMPLATE,WirelessRescuePolicy.TITLE,"special-wireless-rescue-enabled",
           NamespacedKey.fromString("wastelandprogression:wireless_rescue"),WirelessRescuePolicy.COMBAT,
           WirelessRescuePolicy.START_MIN_MS,List.of(Role.MEDIC,Role.NORMAL,Role.NORMAL),SupplyInvestigationPolicy.SITE,36,72,36,8,12,20000L,240000L),
    GRID(PreparedScenePolicy.GRID.template,PreparedScenePolicy.GRID.title,"special-blackout-stabilization-enabled",
           NamespacedKey.fromString("wastelandprogression:blackout_stabilization"),PreparedScenePolicy.GRID.combat,360000L,List.of(Role.SURGE,Role.NORMAL,Role.NORMAL),
           B1SceneAdapter.SITE,B1SceneAdapter.X,B1SceneAdapter.Y,B1SceneAdapter.Z,8,12,20000L,240000L),
    FROST(PreparedScenePolicy.FROST.template,PreparedScenePolicy.FROST.title,"special-frost-sample-enabled",
           NamespacedKey.fromString("wastelandprogression:frost_sample"),PreparedScenePolicy.FROST.combat,360000L,List.of(Role.FROST_GUARD,Role.NORMAL,Role.NORMAL),
           "p3_north_mine_entry",-168,107,-172,8,12,20000L,240000L),
    RELAY(PreparedScenePolicy.RELAY.template,PreparedScenePolicy.RELAY.title,"special-deep-relay-enabled",
           NamespacedKey.fromString("wastelandprogression:deep_relay"),PreparedScenePolicy.RELAY.combat,300000L,List.of(Role.SENTINEL,Role.NORMAL,Role.NORMAL),
           "candidate_s1_se_relay",190,64,158,8,12,20000L,240000L),
    BOSS("foreman_boss","失控的工坊监工","special-foreman-boss-enabled",
           NamespacedKey.fromString("wastelandprogression:foreman_boss"),"i2_boss_defeat",0,List.of(Role.BOSS,Role.GUARD,Role.GUARD),
           B1SceneAdapter.SITE,B1SceneAdapter.X,B1SceneAdapter.Y,B1SceneAdapter.Z,8,12,20000L,360000L),
    WORKSHOP("workshop_defense",WorkshopDefensePolicy.TITLE,WorkshopDefensePolicy.FLAG,
           NamespacedKey.fromString("wastelandprogression:workshop_defense"),"i2_defend",0,List.of(),B1SceneAdapter.SITE,B1SceneAdapter.X,B1SceneAdapter.Y,B1SceneAdapter.Z,8,B1SceneAdapter.ARENA_RADIUS,DefensePlan.JOIN_MS,DefensePlan.TTL_MS-DefensePlan.JOIN_MS);
    enum Role { NORMAL, SENTINEL, MEDIC, BREACHER, SURGE, FROST_GUARD, BOSS, GUARD }
    final String template,title,flag,combatGoal;final NamespacedKey tag;final long startMinMs;final List<Role> roles;
    final String site;final int x,y,z,nearRadius,arenaRadius;final long joinMs,battleMs;
    SceneKind(String template,String title,String flag,NamespacedKey tag,String combatGoal,long startMinMs,List<Role> roles,String site,int x,int y,int z,int nearRadius,int arenaRadius,long joinMs,long battleMs){this.template=template;this.title=title;this.flag=flag;this.tag=Objects.requireNonNull(tag);this.combatGoal=combatGoal;this.startMinMs=startMinMs;this.roles=List.copyOf(roles);this.site=site;this.x=x;this.y=y;this.z=z;this.nearRadius=nearRadius;this.arenaRadius=arenaRadius;this.joinMs=joinMs;this.battleMs=battleMs;}
    int count(){return roles.size();}
    boolean enabled(JavaPlugin plugin){return plugin.getConfig().getBoolean(flag,false);}
    PreparedScenePolicy prepared(){return this==GRID?PreparedScenePolicy.GRID:this==FROST?PreparedScenePolicy.FROST:this==RELAY?PreparedScenePolicy.RELAY:null;}
    String locationName(){return prepared()!=null?prepared().siteName:(this==WORKSHOP||this==BOSS)?"西部复兴工坊":"旧信号站";}
    boolean eraAllowed(int era){return this==BOSS||prepared()!=null?this==BOSS||era>=prepared().era:era==0;}
    String baseTemplate(){return switch(this){case SUPPLY->"roadwatch";case RESCUE->"sos";case GRID->"blackout";case FROST->"frost_alert";case RELAY->"relay";default->"";};}
    static SceneKind forBase(String base){return Arrays.stream(values()).filter(k->k!=WORKSHOP&&k!=BOSS&&k.baseTemplate().equals(base)).findFirst().orElse(null);}
    String intro(){return switch(this){case SUPPLY->" 旧信号站现场行动，单人可做，最多4人，约8–10分钟。";case RESCUE->" 旧信号站救援，需烤马铃薯×8、玻璃瓶×4；单人或2–4人协作。";case GRID->" 西部复兴工坊现场行动，需红石×6、铜锭×4，普通玩家也能修复。";case FROST->" 北部矿区前哨现场行动，需煤炭×12；单人或2–4人协作。";case RELAY->" 本周远征可分日完成，需红石×12、铜锭×8。";default->"";};}
    boolean matches(ExpansionLedger.Cycle c){return this==SUPPLY?SupplyInvestigationPolicy.isCycle(c):this==RESCUE?WirelessRescuePolicy.isCycle(c):prepared()!=null&&prepared()==PreparedScenePolicy.of(c);}
    static SceneKind of(ExpansionLedger.Cycle c){for(var k:values())if(k.matches(c))return k;return null;}
    static boolean specialTemplate(String template){return Arrays.stream(values()).anyMatch(k->k!=WORKSHOP&&k!=BOSS&&k.template.equals(template));}
    String state(ExpansionLedger db,ExpansionLedger.Cycle c){if(this==WORKSHOP)throw new IllegalStateException("workshop has separate attempt");return prepared()!=null?db.preparedState(c):this==SUPPLY?db.supplyState(c):db.rescueState(c);}
    int points(ExpansionLedger db,ExpansionLedger.Cycle c,UUID p){if(this==WORKSHOP)throw new IllegalStateException("workshop has separate attempt");return prepared()!=null?db.preparedPlayerPoints(c,p):this==SUPPLY?db.supplyPlayerPoints(c,p):db.rescuePlayerPoints(c,p);}
    UUID event(ExpansionLedger db,ExpansionLedger.Cycle c){if(this==WORKSHOP)throw new IllegalStateException("workshop has separate attempt");return prepared()!=null?db.preparedEvent(c):this==SUPPLY?db.supplyEvent(c):db.rescueEvent(c);}
    boolean start(ExpansionLedger db,ExpansionLedger.Cycle c,UUID id,long now,int era)throws IOException{
        if(this==WORKSHOP)throw new IllegalStateException("workshop has separate attempt");return prepared()!=null?db.preparedStart(c,id,now,era):this==SUPPLY?db.supplyStart(c,id,now,era):db.rescueStart(c,id,now,era);}
    boolean complete(ExpansionLedger db,ExpansionLedger.Cycle c,UUID id,String lease,SceneCombatRound round,long now,int era)throws IOException{
        if(this==WORKSHOP)throw new IllegalStateException("workshop has separate attempt");return prepared()!=null?db.preparedCombat(c,id,lease,round,now,era):this==SUPPLY?db.supplyCombat(c,id,lease,round,now,era):db.rescueCombat(c,id,lease,round,now,era);}
    void abort(ExpansionLedger db,ExpansionLedger.Cycle c,UUID id,boolean natural,SceneCombatRound round,long now)throws IOException{
        if(this==WORKSHOP)throw new IllegalStateException("workshop has separate attempt");if(prepared()!=null)db.preparedAbort(c,id,natural,round,now);else if(this==SUPPLY)db.supplyAbort(c,id,natural,round,now);else db.rescueAbort(c,id,natural,round,now);}
    String normalName(){return switch(this){case SUPPLY->"补给拦截者";case RESCUE->"救援拦截者";case GRID->"电网袭击者";case FROST->"北境感染者";case RELAY->"运输线拦截者";case BOSS->"工坊护卫";case WORKSHOP->"工坊袭击者";};}
    String startText(){if(this==RELAY)return "§6运输线拦截：2只普通感染者、1只装甲巡卫。";if(this==GRID)return "§6稳压战斗：2只感染者和1只电网畸变感染者；特殊敌人3秒预警，及时离开电弧范围。";if(this==FROST)return "§6北境战斗：2只感染者和1只寒霜守卫；特殊敌人3秒霜雾预警，及时离开范围。";return this==SUPPLY?"§6拦截开始：2只感染者和1只装甲巡卫。击退全部后，在现场点击「回收补给」。":"§6救援开始：2只感染者和1只医护感染者。医护会为同场感染者少量恢复，优先击退它！";}
    String clearText(){if(this==RELAY)return "§a已清场！实际贡献者可在哨站完成运输记录交接。";if(this==GRID)return "§a已清场！实际贡献者可开始现场校准（6秒；基础能源科技3秒）。";if(this==FROST)return "§a已清场！实际贡献者到第二采样点收集并密封样本。";return this==SUPPLY?"§a已击退拦截敌人！请在8格内点击「回收补给」，完成现场行动。":"§a已清理感染者！请在8格内提交烤马铃薯×8、玻璃瓶×4，随后确认撤离。";}
    String logPrefix(){return switch(this){case SUPPLY->"SUPPLY_INVESTIGATION";case RESCUE->"WIRELESS_RESCUE";case GRID->"BLACKOUT_STABILIZATION";case FROST->"FROST_SAMPLE";case RELAY->"DEEP_RELAY";case BOSS->"FOREMAN_BOSS";case WORKSHOP->"WORKSHOP_DEFENSE";};}
}
