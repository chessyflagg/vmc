package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.deleted.xapocalypse.xApocalypseUtils.ZombieType;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerProfile;
import io.wasteland.progression.season.AccountEntitlementLedger;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.block.data.Ageable;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.function.*;
import java.util.logging.Level;

final class Expansion implements Listener {
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    static final long DAY=86400000L;
    record Template(String id,String title,int era,String reward,int amount,List<ExpansionLedger.Goal> goals,Map<String,Integer> bonusPool,Map<String,Integer> pack,long coupons,String display){
        Template(String id,String title,int era,String reward,int amount,List<ExpansionLedger.Goal> goals){this(id,title,era,reward,amount,goals,Map.of(),Map.of(),0L,"");}
        Template(String id,String title,int era,String reward,int amount,List<ExpansionLedger.Goal> goals,Map<String,Integer> bonusPool){this(id,title,era,reward,amount,goals,bonusPool,Map.of(),0L,"");}
        Template{goals=List.copyOf(goals);bonusPool=ExpansionLedger.validatedBonus(bonusPool);pack=ExpansionLedger.validatedBonus(pack);if(coupons<0L||coupons>64L)throw new IllegalArgumentException("bad coupons "+id);display=display==null?"":display;if(!display.isEmpty()&&!display.matches("[A-Z0-9_]{1,80}"))throw new IllegalArgumentException("bad display "+id);}
    }
    record Festival(Template template,LocalDate start,LocalDate end){}
    record GoalView(String id,String type,String label,String arg,int count,int target,boolean done){}
    record ActivityView(String key,String title,String category,long start,long end,int era,String rewardMaterial,String rewardName,int rewardAmount,boolean complete,boolean open,boolean qualified,boolean claimable,String receipt,List<GoalView> goals,String bonusDisplay,String navigationHint){
        ActivityView(String key,String title,String category,long start,long end,int era,String rewardMaterial,String rewardName,int rewardAmount,boolean complete,boolean open,boolean qualified,boolean claimable,String receipt,List<GoalView> goals,String bonusDisplay){this(key,title,category,start,end,era,rewardMaterial,rewardName,rewardAmount,complete,open,qualified,claimable,receipt,goals,bonusDisplay,"");}
        ActivityView(String key,String title,String category,long start,long end,int era,String rewardMaterial,String rewardName,int rewardAmount,boolean complete,boolean open,boolean qualified,boolean claimable,String receipt,List<GoalView> goals){this(key,title,category,start,end,era,rewardMaterial,rewardName,rewardAmount,complete,open,qualified,claimable,receipt,goals,"");}
        String rewardDisplay(){return bonusDisplay.isBlank()?rewardName+" ×"+rewardAmount:bonusDisplay;}
    }
    private final JavaPlugin plugin;private final xApocalypse xa;private final String world;
    private final IntSupplier era;private final BooleanSupplier allowed,safeEvent;
    private final ExpansionLedger db;private final List<Template> weekly,expeditions,incidents;
    private final Map<String,String> weeklyRegionGates;
    private final List<Festival> festivals;private final List<ExpansionLedger.Credit> queue=new ArrayList<>();
    private SupplyInvestigation supplyInvestigation;
    private boolean fault;private long nextRefresh, nextPrune, nextTrackedVisit;private final Set<String> queued=new HashSet<>();
    private final boolean loopRewardsEnabled,couponGate;
    private final Map<String,Integer> defensePack;private final Map<String,Integer> defenseBonus;private final long defenseCoupons;private final String defenseDisplay;
    private final Map<String,Integer> bossPack,bossBonus;private final long bossCoupons;private final String bossDisplay;
    private LoopRewardCoupons couponCoord;
    private Supplier<AccountEntitlementLedger> rescueAccounts;
    private BooleanSupplier rescueGate=()->false;
    private BooleanSupplier routeRewardGate=()->false;
    private LoopTechBoxService loopTechBoxes;
    Expansion loopBoxSpec(java.util.function.BiFunction<Integer,String,Optional<io.wasteland.progression.season.TechBoxRewardModels.FrozenTechBox>> spec){loopTechBoxes=new LoopTechBoxService(plugin,db,spec);return this;}
    List<ExpansionLedger.LoopBox> handbookBoxes(UUID id){return loopTechBoxes==null?List.of():db.loopBoxes(id);}
    void showLoopBoxes(Player p){if(loopTechBoxes!=null)loopTechBoxes.show(p);}
    boolean loopBoxCommand(CommandSender sender,String[] args){if(loopTechBoxes==null){sender.sendMessage("活动科技箱尚未开放。");return true;}if(sender instanceof Player p&&args.length==1)return loopTechBoxes.claim(p);return loopTechBoxes.reconcile(sender,args);}
    private boolean grantBoxAfterDone(Player p,ExpansionLedger.Cycle c){return loopTechBoxes!=null&&loopTechBoxes.issue(p,c,era.getAsInt(),plugin.getConfig().getLong("season-production-daily-coupons-start-ms",0L));}
    private java.util.function.ToIntBiFunction<UUID,String> catchupGrant;
    Expansion catchupGrant(java.util.function.ToIntBiFunction<UUID,String> grant){catchupGrant=Objects.requireNonNull(grant);return this;}
    static boolean catchupEligible(ExpansionLedger.Cycle c,long activation){
        return c!=null&&c.rich()&&activation>0&&c.start()>=activation&&Set.of("weekly","expedition","exploration").contains(c.category());
    }
    private boolean grantCatchupAfterDone(Player p,ExpansionLedger.Cycle c){
        if(catchupGrant==null||p.isOp()||!eligible(p)||db.paused()||
                !catchupEligible(c,plugin.getConfig().getLong("season-production-daily-coupons-start-ms",0L))||
                !db.cycle(c.key()).filter(c::equals).isPresent()||!db.receipt(c,p.getUniqueId().toString()).equals("DONE"))return false;
        String source=UUID.nameUUIDFromBytes(("catchup|"+c.key()+"|"+p.getUniqueId()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString().replace("-","");
        try{int chapter=catchupGrant.applyAsInt(p.getUniqueId(),source);
            if(chapter>0){p.sendMessage("§a个人补完：第 "+chapter+" 章普通纪念品资格已恢复。通过奖励页领取；不追加世界贡献和排名。");return true;}
        }catch(RuntimeException ex){plugin.getLogger().warning("Verified personal catchup pending; retry same activity");p.sendMessage("§e个人补完暂待核对，可稍后重试领取同一活动。");}
        return false;
    }
    Expansion routeRewardGate(BooleanSupplier gate){routeRewardGate=Objects.requireNonNull(gate);return this;}
    static long routeCouponQuantity(ExpansionLedger.Cycle c,long activation){
        if(c==null||activation<=0||c.start()<activation||!c.rich())return 0;
        return c.coupons();
    }
    private long routeCouponQuantity(ExpansionLedger.Cycle c){
        return routeRewardGate.getAsBoolean()?routeCouponQuantity(c,plugin.getConfig().getLong("season-production-daily-coupons-start-ms",0L)):0;
    }
    Expansion mountRescueGate(Supplier<AccountEntitlementLedger> accounts, BooleanSupplier gate){
        rescueAccounts=accounts;rescueGate=gate;return this;
    }
    Expansion(JavaPlugin plugin,xApocalypse xa,String world,IntSupplier era,BooleanSupplier allowed,BooleanSupplier safeEvent)throws Exception{
        this(plugin,xa,world,era,allowed,safeEvent,null);
    }
    Expansion(JavaPlugin plugin,xApocalypse xa,String world,IntSupplier era,BooleanSupplier allowed,BooleanSupplier safeEvent,Supplier<AccountEntitlementLedger> accountLedger)throws Exception{
        this.plugin=plugin;this.xa=xa;this.world=world;this.era=era;this.allowed=allowed;this.safeEvent=safeEvent;
        for(String name:List.of("rotation.yml","calendar.yml","expeditions.yml","event-rules.yml"))if(!Files.exists(plugin.getDataFolder().toPath().resolve(name)))plugin.saveResource(name,false);
        YamlConfiguration rotation=load("rotation.yml");
        List<Template> w=templates(rotation,"weekly");
        weeklyRegionGates=RegionalWeeklyPolicy.gates(rotation,w);
        List<Template> e=templates(load("expeditions.yml"),"expeditions");
        List<Template> i=templates(load("event-rules.yml"),"incidents");
        YamlConfiguration cal=load("calendar.yml");List<Festival> f=new ArrayList<>();
        ConfigurationSection fest=Objects.requireNonNull(cal.getConfigurationSection("festivals"));
        for(String id:fest.getKeys(false)){ConfigurationSection s=Objects.requireNonNull(fest.getConfigurationSection(id));
            LocalDate start=LocalDate.parse(s.getString("start")),end=LocalDate.parse(s.getString("end"));
            if(!end.isAfter(start)||end.isAfter(start.plusDays(31)))throw new IllegalArgumentException("festival date "+id);
            f.add(new Festival(template(id,s),start,end));}
        loopRewardsEnabled=plugin.getConfig().getBoolean("loop-rewards-enabled",false);
        couponGate=plugin.getConfig().getBoolean("loop-reward-coupons-enabled",false);
        Map<String,Integer> dPack=Map.of(),dBonus=Map.of(),bPack=Map.of(),bBonus=Map.of();long dCoupons=0L,bCoupons=0L;String dDisplay="",bDisplay="";
        if(loopRewardsEnabled){
            if(!Files.exists(plugin.getDataFolder().toPath().resolve("loop-rewards.yml")))plugin.saveResource("loop-rewards.yml",false);
            YamlConfiguration lr=load("loop-rewards.yml");
            w=overrideTemplates(w,"weekly",lr);
            e=overrideTemplates(e,"expeditions",lr);
            i=overrideTemplates(i,"incidents",lr);
            List<Festival> v2f=new ArrayList<>();
            for(Festival x:f){ConfigurationSection o=lr.getConfigurationSection("festivals."+x.template.id);v2f.add(o==null?x:new Festival(override(x.template,o),x.start,x.end));}
            f=v2f;
            ConfigurationSection d=lr.getConfigurationSection("defense");
            if(d!=null){dPack=readIntMap(d,"pack");dBonus=readIntMap(d,"bonus-pool");dCoupons=d.getLong("coupons",0L);dDisplay=d.getString("display","");validateRewardFields("defense",dPack,dCoupons,dDisplay);}
            ConfigurationSection b=lr.getConfigurationSection("boss");if(b!=null){bPack=readIntMap(b,"pack");bBonus=readIntMap(b,"bonus-pool");bCoupons=b.getLong("coupons",0L);bDisplay=b.getString("display","");validateRewardFields("boss",bPack,bCoupons,bDisplay);if(!bDisplay.equals("IRON_NUGGET")||bPack.getOrDefault("IRON_NUGGET",0)!=1)throw new IllegalArgumentException("boss collectible must be one iron nugget");}
        }
        var baseById=i.stream().collect(java.util.stream.Collectors.toMap(t->t.id,t->t));
        i=i.stream().map(t->{SceneKind kind=Arrays.stream(SceneKind.values()).filter(k->k!=SceneKind.WORKSHOP&&k.template.equals(t.id)).findFirst().orElse(null);Template base=kind==null?null:baseById.get(kind.baseTemplate());
            return base==null?t:new Template(t.id,t.title,t.era,base.reward,base.amount,t.goals,base.bonusPool,base.pack,base.coupons,base.display);}).toList();
        var relay=e.stream().filter(x->x.id.equals("relay")).findFirst().orElse(null);
        if(relay!=null)e=e.stream().map(t->t.id.equals(SceneKind.RELAY.template)?new Template(t.id,t.title,t.era,relay.reward,relay.amount,t.goals,relay.bonusPool,relay.pack,relay.coupons,relay.pack.getOrDefault("COMPASS",0)==1?"COMPASS":""):t).toList();
        weekly=List.copyOf(w);expeditions=List.copyOf(e);incidents=List.copyOf(i);festivals=List.copyOf(f);
        bossPack=bPack;bossBonus=bBonus;bossCoupons=bCoupons;bossDisplay=bDisplay==null?"":bDisplay;
        defensePack=dPack;defenseBonus=dBonus;defenseCoupons=dCoupons;defenseDisplay=dDisplay==null?"":dDisplay;
        db=new ExpansionLedger(plugin.getDataFolder().toPath().resolve("expansion.properties"));
        // Force config validation before any scheduling.
        for(Template t:weekly)validate(t);for(Template t:expeditions)validate(t);for(Template t:incidents)validate(t);for(Festival f0:festivals)validate(f0.template);
        if(loopRewardsEnabled)couponCoord=new LoopRewardCoupons(db,accountLedger,couponGate);
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        plugin.getServer().getScheduler().runTaskTimer(plugin,this::tick,20,20);
        plugin.getLogger().info("Expansion V2 loaded; event-upgrade-create="+EventUpgradePolicy.createV2()+"; "+weekly.size()+" weeklies, "+festivals.size()+" festivals, "+expeditions.size()+" expeditions, "+incidents.size()+" incidents"
                +(loopRewardsEnabled?" [loop-rewards-v2 ON, coupons="+couponGate+"]":" [loop-rewards-v2 OFF]"));
    }
    void initializeSupplyInvestigation(io.wasteland.progression.api.RegionQueryService regions,io.wasteland.progression.api.RegionSpawnBudget budget,BooleanSupplier safety){
        try{supplyInvestigation=new SupplyInvestigation(plugin,xa,world,regions,budget,db,era,this::available,safety,this::completeWorkshopDefense);supplyInvestigation.bossCompletion(this::completeBoss);}
        catch(Exception|LinkageError ex){plugin.getLogger().warning("Supply investigation unavailable; old activities unchanged: "+ex.getClass().getSimpleName());}
    }
    void frostChapterGate(BooleanSupplier gate){if(supplyInvestigation!=null)supplyInvestigation.frostGate(gate);}
    void closeSupplyInvestigation(){if(supplyInvestigation!=null){supplyInvestigation.close();supplyInvestigation=null;}}
    boolean supplyInvestigationRunning(){return supplyInvestigation!=null&&supplyInvestigation.running();}
    private YamlConfiguration load(String name)throws Exception{YamlConfiguration y=new YamlConfiguration();y.load(plugin.getDataFolder().toPath().resolve(name).toFile());return y;}
    private static Map<String,Integer> readIntMap(ConfigurationSection s,String key){
        TreeMap<String,Integer> out=new TreeMap<>();if(!s.contains(key))return out;
        ConfigurationSection p=Objects.requireNonNull(s.getConfigurationSection(key),"section "+key);
        for(String k:p.getKeys(false)){Object value=p.get(k);if(!(value instanceof Integer n))throw new IllegalArgumentException("integer map "+key);out.put(k,n);}
        return out;
    }
    private static List<Template> overrideTemplates(List<Template> base,String section,YamlConfiguration lr){
        ConfigurationSection s=lr.getConfigurationSection(section);if(s==null)return base;
        List<Template> out=new ArrayList<>();
        for(Template t:base){ConfigurationSection o=s.getConfigurationSection(t.id);out.add(o==null?t:override(t,o));}
        return out;
    }
    private static Template override(Template base,ConfigurationSection o){
        String reward=o.getString("reward",base.reward);int amount=o.getInt("amount",base.amount);
        Map<String,Integer> pack=readIntMap(o,"pack");
        Map<String,Integer> bonus=o.contains("bonus-pool")?readIntMap(o,"bonus-pool"):base.bonusPool;
        return new Template(base.id,base.title,base.era,reward,amount,base.goals,bonus,pack,o.getLong("coupons",0L),o.getString("display",""));
    }
    static List<Template> templates(YamlConfiguration y,String key){
        ConfigurationSection s=Objects.requireNonNull(y.getConfigurationSection(key));List<Template> out=new ArrayList<>();
        for(String id:s.getKeys(false))out.add(template(id,Objects.requireNonNull(s.getConfigurationSection(id))));
        if(out.isEmpty())throw new IllegalArgumentException("empty "+key);return List.copyOf(out);
    }
    static Template template(String id,ConfigurationSection s){
        ExpansionLedger.token(id);var goals=new ArrayList<ExpansionLedger.Goal>();
        ConfigurationSection g=Objects.requireNonNull(s.getConfigurationSection("goals"));
        for(String k:g.getKeys(false)){var v=Objects.requireNonNull(g.getConfigurationSection(k));goals.add(new ExpansionLedger.Goal(k,v.getString("type"),v.getString("arg"),v.getInt("target")));}
        TreeMap<String,Integer> bonus=new TreeMap<>();if(s.contains("bonus-pool")){var pool=Objects.requireNonNull(s.getConfigurationSection("bonus-pool"));for(String k:pool.getKeys(false)){Object value=pool.get(k);if(!(value instanceof Integer n))throw new IllegalArgumentException("bonus pool integer "+id);bonus.put(k,n);}}
        return new Template(id,s.getString("title"),s.getInt("era",0),s.getString("reward"),s.getInt("amount"),List.copyOf(goals),bonus,readIntMap(s,"pack"),s.getLong("coupons",0L),s.getString("display",""));
    }
    private static void validateRewardFields(String id,Map<String,Integer> pack,long coupons,String display){
        if(coupons<0L||coupons>64L)throw new IllegalArgumentException("coupons "+id);
        if(display!=null&&!display.isBlank()){Material m=Material.matchMaterial(display);if(m==null||!m.isItem()||m.isAir()||m.isLegacy()||!m.name().equals(display))throw new IllegalArgumentException("display "+id);}
        int slots=0;for(var e:pack.entrySet()){Material m=Material.matchMaterial(e.getKey());if(m==null||!m.isItem()||m.isAir()||m.isLegacy()||!m.name().equals(e.getKey())||e.getValue()==null||e.getValue()<1||e.getValue()>EventRewardPool.MAX_UNITS)throw new IllegalArgumentException("pack material "+id);slots+=(e.getValue()+m.getMaxStackSize()-1)/m.getMaxStackSize();}
        if(slots>35)throw new IllegalArgumentException("pack slots "+id);
        if(pack.isEmpty()&&coupons>0L)throw new IllegalArgumentException("coupons without pack "+id);
    }
    void validate(Template t){
        if(t.title==null||t.title.isBlank()||t.era<0||t.era>3||t.amount<1||t.amount>64||Material.matchMaterial(t.reward)==null||t.goals.isEmpty())throw new IllegalArgumentException("bad template "+t.id);
        Material reward=Material.matchMaterial(t.reward);if(reward.isAir()||!reward.isItem()||t.amount>reward.getMaxStackSize())throw new IllegalArgumentException("reward stack "+t.id);
        int slots=1;for(var e:t.bonusPool.entrySet()){Material m=Material.matchMaterial(e.getKey());if(m==null||!m.isItem()||m.isAir()||!m.name().equals(e.getKey()))throw new IllegalArgumentException("bad bonus material "+t.id);slots+=(e.getValue()+m.getMaxStackSize()-1)/m.getMaxStackSize();}if(slots>35)throw new IllegalArgumentException("bonus pack slots "+t.id);
        validateRewardFields(t.id,t.pack,t.coupons,t.display);
        for(var g:t.goals){switch(g.type()){
            case "donate"->{if(g.arg().startsWith("sf:")){if(SlimefunItem.getById(g.arg().substring(3))==null)throw new IllegalArgumentException("missing sf item "+g.arg());}else if(Material.matchMaterial(g.arg())==null||!Material.matchMaterial(g.arg()).isItem()||Material.matchMaterial(g.arg()).isAir())throw new IllegalArgumentException("material "+g.arg());}
            case "visit"->{position(g.arg());if(g.target()!=1)throw new IllegalArgumentException("visit target");}
            case "action","combat"->{if(!SceneKind.specialTemplate(t.id))throw new IllegalArgumentException("special event template");position(g.arg());}
            case "kill"->{if(!Set.of("managed","frost","managed_local","frost_local").contains(g.arg()))throw new IllegalArgumentException("kill type");}
            case "research"->{if(!Set.of("power").contains(g.arg())||g.target()!=1)throw new IllegalArgumentException("research type");}
            case "harvest"->{if(!Set.of("WHEAT","CARROTS","POTATOES","BEETROOTS").contains(g.arg())||g.target()>128)throw new IllegalArgumentException("harvest type");}
            case "boat"->{if(!g.arg().equals("water_chunks")||g.target()>24)throw new IllegalArgumentException("boat range");}
        }}
    }
    static int[] position(String s){String[] a=s.split(",");if(a.length!=4)throw new IllegalArgumentException("position");int[] p=Arrays.stream(a).mapToInt(Integer::parseInt).toArray();if(p[3]<1||p[3]>40)throw new IllegalArgumentException("radius");return p;}
    boolean near(Player p,String pos){var l=p.getLocation();return ActivityTracking.inRange(position(pos),l.getX(),l.getY(),l.getZ());}
    static long start(LocalDate d){return d.atStartOfDay(ZONE).toInstant().toEpochMilli();}
    static LocalDate monday(LocalDate d){return d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));}
    boolean dailyAllowed(){return available();}
    boolean isAvailable(){return available();}
    private String couponStatusText(ExpansionLedger.Cycle c,String uid){
        if(c.coupons()<=0L||!db.couponEligible(c,uid))return "";
        String st=db.couponStatus(c,uid);
        return " · 附赠TPA免冷却券×"+c.coupons()+(st.equals("DONE")?"（已入账）":st.equals("IN_FLIGHT")?"（待核对）":"");
    }
    private static boolean visibleCycle(ExpansionLedger.Cycle c,UUID owner){return !ActivityPolicy.synthetic(c)&&NewYear2027.visibleTo(c,owner);}
    boolean activityPolicyEnabled(){return plugin.getConfig().getBoolean("activity-policy-v1-enabled",false);}
    private ActivityView toView(ExpansionLedger.Cycle c,UUID playerId,long now){
        String uid=playerId.toString();
        boolean complete=db.complete(c);
        var scene=SceneKind.of(c);boolean open=available()&&db.open(c,now,era.getAsInt())&&(scene==null||!scene.state(db,c).equals("ABORTED"));
        boolean qualified=db.qualified(c,uid);
        String receipt=db.receipt(c,uid);
        boolean failed=!complete&&db.claimableFailure(c,playerId,now);
        boolean claimable=failed||complete&&qualified&&receipt.equals("NONE")&&now<c.end()+ExpansionLedger.GRACE;
        if(failed){qualified=true;receipt=db.failureCycle(c,playerId).map(x->db.receipt(x,uid)).orElse("NONE");}
        List<GoalView> goals=c.goals().stream().map(g->{int cnt=db.count(c,g);return new GoalView(g.id(),g.type(),goalText(g)+(ActivityPolicy.active(c)?" · 权重 "+c.weights().get(g.id())+"%":""),g.type().equals("npc")?"已知公共区域":g.arg(),(g.type().equals("combat")||BossPolicy.isCycle(c)||WorkshopDefensePolicy.TITLE.equals(c.title())&&ExpansionLedger.defenseScoreGoal(g))?(cnt>=g.target()?1:0):cnt,(g.type().equals("combat")||BossPolicy.isCycle(c)||WorkshopDefensePolicy.TITLE.equals(c.title())&&ExpansionLedger.defenseScoreGoal(g))?1:g.target(),cnt>=g.target());}).toList();
        String bonusDisplay="";
        if(c.rich()){
            if(complete){var d=db.rewardDelivery(c,uid);bonusDisplay=deliveryText(c,d)+couponStatusText(c,uid);}
            else bonusDisplay="贡献礼包："+materialList(c,c.pack())+(c.display().isEmpty()?"":" · 纪念展示")+(c.coupons()>0?" · 达个人保底后附赠TPA券×"+c.coupons():"")+(c.bonusPool().isEmpty()?"":" · 全体共享池（按贡献分配）："+materialList(c,c.bonusPool()));
        }else if(!c.bonusPool().isEmpty()){
            if(complete){var d=db.rewardDelivery(c,uid);bonusDisplay=deliveryText(c,d);}
            else bonusDisplay=materialName(c.reward())+" ×"+c.amount()+" · 按贡献分配额外物资";
        }
        if(failed)bonusDisplay="活动已结束 · 有限失败补偿："+materialList(db.failurePack(c,playerId,now))+"；不含权益券、完整礼包或纪念品";
        if(NewYear2027.isCycle(c)&&rescueGate.getAsBoolean()&&(!complete||qualified))bonusDisplay+=" · 实际领取共享或个人物资后另附坐骑救援券×1";
        if(!failed&&routeCouponQuantity(c)>0&&(!complete||db.couponEligible(c,uid)))bonusDisplay+=" · 达个人保底后领奖附赠公共航线券×"+routeCouponQuantity(c); return new ActivityView(c.key(),c.title(),c.category(),c.start(),c.end(),c.era(),c.reward(),materialName(c.reward()),c.amount(),complete,open,qualified,claimable,receipt,goals,bonusDisplay,open&&available()?activityNavigation(c,goals,playerId):"");
    }
    private String activityNavigation(ExpansionLedger.Cycle c,List<GoalView> goals,UUID owner){
        String hint=ActivityTracking.hint(c,goals,Bukkit.getPlayer(owner),world);
        var scene=SceneKind.of(c);if(scene!=null&&supplyInvestigation!=null){String state=supplyInvestigation.status(c);int points=scene.points(db,c,owner);if(points>0)state+=(state.isBlank()?"":" · ")+"个人战斗贡献 "+points+"/1000";
            int donated=scene==SceneKind.RESCUE?db.rescueDonationCount(c,owner):scene.prepared()!=null?db.preparedDonationCount(c,owner):0;
            if(donated>0)state+=(state.isBlank()?"":" · ")+"个人已提交 "+donated+" 份物资";
            if(!state.isBlank())return hint.isBlank()?state:hint+" · "+state;}
        return hint;
    }
    List<ActivityView> visibleActivities(UUID playerId){
        long now=System.currentTimeMillis();int curEra=era.getAsInt();
        List<ActivityView> out=new ArrayList<>();
        for(var c:db.cycles()){
            if(!visibleCycle(c,playerId))continue;
            ActivityView v=toView(c,playerId,now);
            if(!(now>=c.start()&&now<c.end())&&!v.claimable())continue;
            if(curEra<c.era())continue;
            out.add(v);
        }
        out.sort(Comparator.comparingInt((ActivityView v)->v.open()&&Set.of("incident","roam").contains(v.category())?0:v.open()?1:v.claimable()?2:3).thenComparingLong(ActivityView::end).thenComparing(ActivityView::key));
        return List.copyOf(out);
    }
    List<ActivityView> claimableActivities(UUID playerId){
        long now=System.currentTimeMillis();int curEra=era.getAsInt();
        List<ActivityView> out=new ArrayList<>();
        for(var c:db.cycles()){
            if(!visibleCycle(c,playerId)||curEra<c.era())continue;
            ActivityView v=toView(c,playerId,now);
            if(v.claimable())out.add(v);
        }
        return List.copyOf(out);
    }
    Optional<ActivityView> activityView(String key,UUID playerId){
        if(!MenuPolicy.isValidToken(key))return Optional.empty();
        long now=System.currentTimeMillis();
        return db.cycle(key).filter(c->visibleCycle(c,playerId)).map(c->toView(c,playerId,now));
    }
    void donateFromMenu(Player p,String cycleKey,String goalId,int offered){
        try{
            if(!available()||!eligible(p)){p.sendMessage("§c当前无法参与。请在主世界使用生存模式，确认活动已开启。");return;}
            if(!MenuPolicy.isValidToken(cycleKey)||!MenuPolicy.isValidToken(goalId)||offered<1){p.sendMessage("§e无效的活动目标。");return;}
            var c=db.cycle(cycleKey).filter(v->visibleCycle(v,p.getUniqueId())).orElse(null);if(c==null){p.sendMessage("§e该活动已结束或不存在。");return;}
            var g=c.goals().stream().filter(x->x.id().equals(goalId)).findFirst().orElse(null);
            if(g==null||!g.type().equals("donate")){p.sendMessage("§e该目标不支持物资提交。");return;}
            donate(p,c,g,offered,System.currentTimeMillis());
        }catch(IllegalArgumentException e){p.sendMessage("§e"+e.getMessage());}
        catch(Exception e){fail(e);p.sendMessage("§c委托与远征异常，已暂停。");}
    }
    void reportFromMenu(Player p,String cycleKey,String goalId){
        try{
            if(!available()||!eligible(p)){p.sendMessage("§c当前无法参与。请在主世界使用生存模式，确认活动已开启。");return;}
            if(!MenuPolicy.isValidToken(cycleKey)||!MenuPolicy.isValidToken(goalId)){p.sendMessage("§e无效的活动目标。");return;}
            var c=db.cycle(cycleKey).filter(v->visibleCycle(v,p.getUniqueId())).orElse(null);if(c==null){p.sendMessage("§e该活动已结束或不存在。");return;}
            var g=c.goals().stream().filter(x->x.id().equals(goalId)).findFirst().orElse(null);
            if(g==null||!Set.of("visit","research","action","combat").contains(g.type())){p.sendMessage("§e该目标无需手动登记。");return;}
            report(p,c,g,System.currentTimeMillis());
        }catch(IllegalArgumentException e){p.sendMessage("§e"+e.getMessage());}
        catch(Exception e){fail(e);p.sendMessage("§c委托与远征异常，已暂停。");}
    }
    void claimFromMenu(Player p,String cycleKey){
        try{
            if(!available()||!eligible(p)){p.sendMessage("§c当前无法领取。请在主世界使用生存模式，确认活动已开启。");return;}
            if(!MenuPolicy.isValidToken(cycleKey)){p.sendMessage("§e无效的活动编号。");return;}
            var c=db.cycle(cycleKey).filter(v->visibleCycle(v,p.getUniqueId())).orElse(null);if(c==null){p.sendMessage("§e该活动不存在。");return;}
            claim(p,c,System.currentTimeMillis());
        }catch(IllegalArgumentException e){p.sendMessage("§e"+e.getMessage());}
        catch(Exception e){fail(e);p.sendMessage("§c委托与远征异常，已暂停。");}
    }
    boolean defenseAvailable(String key){return available()&&db.pending().isEmpty()&&db.cycle(key).isEmpty();}
    boolean completeDefense(String key,String title,long started,long ended,DefensePlan.Round round){
        if(!round.complete()||!defenseAvailable(key)||round.plan.era()!=era.getAsInt())return false;
        try{
            boolean rich=loopRewardsEnabled&&!defensePack.isEmpty();
            Map<String,Integer> bonus=rich&&!defenseBonus.isEmpty()?defenseBonus:round.plan.pool();
            boolean v2=EventUpgradePolicy.createV2();
            var c=new ExpansionLedger.Cycle(key,title,"defense",started,Math.max(started+1,ended),round.plan.era(),"GRAY_BANNER",1,List.of(new ExpansionLedger.Goal(v2?"i2_defend":"defend","kill","defense-event",v2?DefensePlan.SCORE_TOTAL:round.plan.total())),bonus,rich?defensePack:Map.of(),rich?defenseCoupons:0L,rich?defenseDisplay:"");
            if(!(v2?db.createCompletedDefensePoints(c,round):db.createCompletedDefense(c,round.kills)))return false;
            announce(c);return true;
        }catch(Exception e){fail(e);return false;}
    }
    private boolean completeWorkshopDefense(String key,long opened,long ended,UUID event,String lease,B1SceneAdapter defense){
        if(defense==null||!defense.complete()||!defenseAvailable(key)||era.getAsInt()!=0)return false;
        try{
            boolean rich=loopRewardsEnabled&&!defensePack.isEmpty();
            Map<String,Integer> bonus=rich&&!defenseBonus.isEmpty()?defenseBonus:defense.state().plan().pool();
            var c=new ExpansionLedger.Cycle(key,WorkshopDefensePolicy.TITLE,"defense",opened,Math.max(opened+1,ended),0,"GRAY_BANNER",1,
                    List.of(new ExpansionLedger.Goal("i2_defend","kill","defense-event",DefensePlan.SCORE_TOTAL)),bonus,rich?defensePack:Map.of(),rich?defenseCoupons:0L,rich?defenseDisplay:"");
            if(!db.createCompletedWorkshopDefense(c,event,lease,defense.state(),defense.evidence()))return false;
            announce(c);return true;
        }catch(Exception e){fail(e);return false;}
    }
    private boolean bossRewardsReady(){return loopRewardsEnabled&&!bossPack.isEmpty()&&!bossBonus.isEmpty()&&"IRON_NUGGET".equals(bossDisplay)&&bossPack.getOrDefault("IRON_NUGGET",0)==1;}
    private boolean completeBoss(String key,long opened,long ended,UUID event,String lease,BossCombatRound round){
        if(!bossRewardsReady())return false;
        try{var c=new ExpansionLedger.Cycle(key,BossPolicy.TITLE,"boss",opened,Math.max(opened+1,ended),era.getAsInt(),"IRON_INGOT",16,BossPolicy.goals(),bossBonus,bossPack,bossCoupons,bossDisplay,ActivityPolicy.V2,BossPolicy.weights());
            if(!db.createCompletedBoss(c,event,lease,round,opened,ended))return false;announce(c);return true;
        }catch(Exception e){fail(e);return false;}
    }
    WorkshopDefensePolicy.View bossView(Player p){
        if(supplyInvestigation==null||!bossRewardsReady())return new WorkshopDefensePolicy.View(false,BossPolicy.TITLE,"","","","",false,false,false,false);
        String reward="个人礼包（贡献≥100/1000）："+materialList(bossPack)+"（铁粒为铁甲监工铭牌） · TPA券×"+bossCoupons+"；共享池（按贡献分配）："+materialList(bossBonus);
        return supplyInvestigation.bossView(p,reward);
    }
    private void bossStatus(Player p){
        var v=bossView(p);if(!v.visible()){p.sendMessage("§e首领挑战尚未开放。");return;}
        p.sendMessage("§6【"+v.title()+"】 "+v.state());p.sendMessage("§7"+v.location()+" · "+v.objective());p.sendMessage("§7"+v.reward());
        if(v.start())bossButton(p,"开始报名","start");if(v.join())bossButton(p,"加入报名","join");if(v.repair())bossButton(p,"回收战利品","recover");if(v.leave())bossButton(p,"退出挑战","leave");
        p.sendMessage("§7每周一/五0点换窗口，最多1次成功；失败15分钟后重试、不发战利品。");
    }
    private static void bossButton(Player p,String text,String op){p.sendMessage(net.kyori.adventure.text.Component.text("["+text+"]").clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/wq activities boss "+op)));}
    WorkshopDefensePolicy.View workshopView(Player p){
        if(supplyInvestigation==null)return new WorkshopDefensePolicy.View(false,WorkshopDefensePolicy.TITLE,"","","","",false,false,false,false);
        boolean rich=loopRewardsEnabled&&!defensePack.isEmpty();int members=supplyInvestigation.workshopMembers();
        String pool;
        if(rich&&!defenseBonus.isEmpty())pool=materialList(defenseBonus);
        else if(members>0)pool=materialList(DefensePlan.of(0,Math.min(4,members)).pool());
        else{
            var low=DefensePlan.of(0,1).pool();var high=DefensePlan.of(0,4).pool();var rest=new TreeMap<>(low);rest.remove("IRON_INGOT");
            pool=materialName("IRON_INGOT")+" ×"+low.get("IRON_INGOT")+"–"+high.get("IRON_INGOT")+"、"+materialList(rest);
        }
        String reward="个人礼包（贡献≥100/1000）："+(rich?materialList(defensePack)+(defenseCoupons>0?" · TPA券×"+defenseCoupons:""):"灰色旗帜×1")+"；共享池（按实际贡献分配）："+pool;
        return supplyInvestigation.workshopView(p,reward);
    }
    private void workshopStatus(Player p){
        var v=workshopView(p);if(!v.visible()){p.sendMessage("§e工坊守备暂未开放。");return;}
        p.sendMessage("§6【"+v.title()+"】 "+v.state());p.sendMessage("§7"+v.location()+" · "+v.objective());p.sendMessage("§7"+v.reward()+"；有维修证明时从同一1000贡献中保留50分，不额外发奖励。");
        if(v.start())workshopButton(p,"开始报名","start");if(v.join())workshopButton(p,"加入报名","join");if(v.repair())workshopButton(p,"开始紧急维修","repair");if(v.leave())workshopButton(p,"退出守备","leave");
        p.sendMessage("§7成功奖励在联络员附近领取；失败冷却15分钟。");
    }
    private static void workshopButton(Player p,String title,String op){p.sendMessage(net.kyori.adventure.text.Component.text("["+title+"]").clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/wq activities defense "+op)));}
    private boolean available(){return !fault&&allowed.getAsBoolean()&&!db.paused();}
    static boolean hasPowerResearch(Player p){try{return PlayerProfile.find(p).map(profile->profile.getResearches().stream().anyMatch(r->WastelandProgression.POWER.contains(r.getKey().getKey()))).orElse(false);}catch(RuntimeException|LinkageError ex){return false;}}
    boolean hasEligiblePowerPlayer(){return plugin.getServer().getOnlinePlayers().stream().filter(p->p.isOnline()&&!p.isDead()&&eligible(p)).anyMatch(Expansion::hasPowerResearch);}
    private boolean eligible(Player p){return p.getWorld().getName().equals(world)&&p.getGameMode()==GameMode.SURVIVAL&&!p.isOp();}
    private boolean hub(Player p){return near(p,"13,72,12,10");}
    private ExpansionLedger.Cycle make(String key,String category,Template t,long start,long end,int scale){
        boolean special=SceneKind.specialTemplate(t.id);boolean incident=EventUpgradePolicy.createV2()&&category.equals("incident");
        boolean powerAvailable=!incident||hasEligiblePowerPlayer();
        List<ExpansionLedger.Goal> goals=t.goals.stream().filter(g->powerAvailable||!g.type().equals("research")).map(g->new ExpansionLedger.Goal((incident||special)?"i2_"+g.id():g.id(),g.type(),g.arg(),Set.of("donate","kill").contains(g.type())?g.target()*scale:g.target())).toList();
        boolean v2=loopRewardsEnabled&&!t.pack.isEmpty();
        Map<String,Integer> bonus=v2?t.bonusPool:(plugin.getConfig().getBoolean("activity-bonus-enabled",false)?t.bonusPool:Map.of());
        var c=new ExpansionLedger.Cycle(key,t.title,category,start,end,t.era,t.reward,t.amount,goals,bonus,v2?t.pack:Map.of(),v2?t.coupons:0L,v2?t.display:"");var frozen=(special||activityPolicyEnabled()&&v2)?ActivityPolicy.freeze(c,t.id):c;if(special&&SceneKind.of(frozen)==null)throw new IllegalArgumentException("invalid frozen scene "+t.id);return frozen;
    }
    private Template select(List<Template> ts,long i){var a=ts.stream().filter(t->era.getAsInt()>=t.era).toList();return a.isEmpty()?null:a.get(Math.floorMod(i,a.size()));}
    private boolean regionalWeeklyEligible(Template t){
        String rid=weeklyRegionGates.get(t.id);
        if(rid==null)return true;
        if(!loopRewardsEnabled||!activityPolicyEnabled()||t.pack.isEmpty())return false;
        try{
            var query=Bukkit.getServicesManager().load(io.wasteland.progression.api.RegionQueryService.class);
            return query!=null&&query.isBusinessAvailable()&&RegionalWeeklyPolicy.ready(query.getRegion(rid).orElse(null),rid,world,t);
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    private static final long INCIDENT_SLOT=90*60000L;
    record DispatchView(boolean canStart,String title,String hint){}
    static long manualIncidentEnd(long now){
        long end=(Math.floorDiv(now,INCIDENT_SLOT)+1)*INCIDENT_SLOT;
        return end-now<30*60000L?0:Math.min(end,now+45*60000L);
    }
    private Template incidentTemplate(long slot){
    var regular=incidents.stream().filter(x->!SceneKind.specialTemplate(x.id)).filter(x->era.getAsInt()>=x.era).toList();
    Template t=select(regular,slot);
    SceneKind selected=t==null?null:SceneKind.forBase(t.id);
    boolean sceneOffer=selected!=null&&selected.eraAllowed(era.getAsInt())&&loopRewardsEnabled&&activityPolicyEnabled()
            &&supplyInvestigation!=null&&supplyInvestigation.canOffer(selected);
    if(sceneOffer&&SupplyInvestigationPolicy.chosen(slot,regular.size()))
        t=incidents.stream().filter(x->x.id.equals(selected.template)).findFirst().orElse(t);
    else if(selected==SceneKind.FROST&&plugin.getConfig().getBoolean(selected.flag,false))
        t=regular.stream().filter(x->x.id.equals("patrol")).findFirst().orElse(t);
        return t;
    }
    private boolean offerIncident(long slot,long start,long end)throws Exception{
        if(db.cycle("incident-"+slot).isPresent())return false;
        Template t=incidentTemplate(slot);if(t==null)return false;
        SceneKind offered=null;for(var k:SceneKind.values())if(k!=SceneKind.WORKSHOP&&k.template.equals(t.id))offered=k;
        if(!db.create(make("incident-"+slot,"incident",t,start,end,1)))return false;
        plugin.getServer().broadcastMessage("§6【废土联络】§f"+t.title+" 开启，/menu events 查看及追踪（限时"+((end-start)/60000L)+"分钟）。"+(offered==null?"":offered.intro()));
        return true;
    }
    DispatchView incidentDispatch(Player p,long now){
        if(!EventUpgradePolicy.createV2()||!activityPolicyEnabled()||!available()||!eligible(p)||p.isDead())return null;
        long slot=Math.floorDiv(now,INCIDENT_SLOT);
        var already=db.cycle("incident-"+slot).orElse(null);
        if(already!=null)return new DispatchView(false,already.title(),db.open(already,now,era.getAsInt())?"本时段已有活动；从下方选择参与":"本时段已出勤，下一轮再接取");
        if(manualIncidentEnd(now)==0)return new DispatchView(false,"等待下一轮","本轮剩余不足30分钟，不再开启");
        if(!safeEvent.getAsBoolean()||db.pending().isPresent())return new DispatchView(false,"暂不可出勤","等待安全条件或已有结算完成");
        if(!hub(p))return new DispatchView(false,"到联络员附近 (13,72,12)","可在当前无事件的时段主动开启一次出勤");
        Template t=incidentTemplate(slot);
        return t==null?new DispatchView(false,"暂无适合的出勤","等待下一个轮换时段"):
            new DispatchView(true,t.title,"点击开启当前轮次 · 与自动事件共用一次额度和原奖池");
    }
    void startIncident(Player p){
        long now=System.currentTimeMillis();
        var view=incidentDispatch(p,now);
        if(view==null||!view.canStart()){p.sendMessage("§e"+(view==null?"自主出勤暂不可用。":view.hint()));return;}
        long end=manualIncidentEnd(now);
        try{
            if(end>0&&offerIncident(Math.floorDiv(now,INCIDENT_SLOT),now,end))p.sendMessage("§a出勤已开启，点击活动卡查看下一步。");
            else p.sendMessage("§e本时段无法重复开启出勤。");
        }catch(Exception e){fail(e);p.sendMessage("§c活动状态异常，已暂停。");}
    }
    private void refresh(long now)throws Exception{
        LocalDate date=Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate(), mon=monday(date);
        long week=Math.floorDiv(mon.toEpochDay(),7);
        String key="week-"+mon;
        if(db.cycle(key).isEmpty()){
            List<Template> availableWeekly=weekly.stream().filter(this::regionalWeeklyEligible).toList();
            Template t=select(availableWeekly,week);
            if(activityPolicyEnabled()&&t!=null&&t.goals.stream().anyMatch(g->g.type().equals("research"))&&!hasEligiblePowerPlayer()){
                if(plugin.getServer().getOnlinePlayers().stream().noneMatch(p->p.isOnline()&&!p.isDead()&&eligible(p)))t=null;
                else t=select(availableWeekly.stream().filter(x->x.goals.stream().noneMatch(g->g.type().equals("research"))).toList(),week);
            }
            int previous=db.activePlayers("week-"+mon.minusWeeks(1));
            int scale=Math.max(1,Math.min(3,(previous+1)/2));
            if(t!=null)db.create(make(key,"weekly",t,start(mon),start(mon.plusWeeks(1)),scale));
        }
        for(Festival f:festivals)if(!date.isBefore(f.start)&&date.isBefore(f.end)&&era.getAsInt()>=f.template.era){
            var festive=make("festival-"+f.template.id+"-"+f.start,"festival",f.template,start(f.start),start(f.end),1);
            if(db.create(festive)){if(NewYear2027.isCycle(festive))plugin.getServer().broadcastMessage("§6【迎新广播】§f元旦·废土第一束光已开启！/menu events 查看共享活动或到联络员附近领取个人签到纪念。北京时间1月4日0点截止。");
                else if(Spring2027.isCycle(festive))plugin.getServer().broadcastMessage("§6【春节】§f团圆营地已开启！/menu events 可查看共享活动，联络员附近可个人签到。北京时间2月14日0点截止。");}
        }
        for(Template t:expeditions)if(era.getAsInt()>=t.era&&!t.id.equals(SceneKind.RELAY.template)){
            String expKey="exp-"+t.id+"-"+mon;if(db.cycle(expKey).isPresent())continue;
            boolean gated=t.goals.stream().anyMatch(g->g.type().equals("research"));
            if(activityPolicyEnabled()&&gated&&(!hasEligiblePowerPlayer()||start(mon.plusWeeks(1))-now<2*DAY))continue;
            Template chosen=t;
            if("relay".equals(t.id)&&loopRewardsEnabled&&activityPolicyEnabled()&&supplyInvestigation!=null&&supplyInvestigation.canOfferRelay())
                chosen=expeditions.stream().filter(x->x.id.equals(SceneKind.RELAY.template)&&"COMPASS".equals(x.display)).findFirst().orElse(t);
            db.create(make(expKey,"expedition",chosen,start(mon),start(mon.plusWeeks(1)),1));
        }
        long slot=Math.floorDiv(now,90*60000L);long slotStart=slot*90*60000L;
        boolean v2=EventUpgradePolicy.createV2();long incidentStart=v2?now:slotStart;int duration=v2?45:30;
        if(now-slotStart<duration*60000L&&safeEvent.getAsBoolean()&&plugin.getServer().getOnlinePlayers().stream().anyMatch(this::eligible)){
            offerIncident(slot,incidentStart,incidentStart+duration*60000L);

        }
        if(now>=nextPrune){db.prune(now);nextPrune=now+DAY;}
        if(couponCoord!=null&&couponGate)couponCoord.reconcilePending();
    }
    private void fail(Exception e){if(!fault)plugin.getLogger().log(Level.SEVERE,"Expansion paused; eras untouched",e);fault=true;queue.clear();queued.clear();}
    /** Opt-in only: one ordinary incident and its next unfinished arrival per player.
     * No chunk loads, no additional scheduler, no passive or final checkpoint credit. */
    private void trackedVisits(long now)throws Exception{
        if(now<nextTrackedVisit)return;
        nextTrackedVisit=now+5000L;
        var key=new NamespacedKey(plugin,ActivityTracking.TRACK_KEY);
        for(Player p:plugin.getServer().getOnlinePlayers()){
            if(!p.isOnline()||p.isDead()||!eligible(p))continue;
            String tracked=ActivityTracking.trackedCycle(p.getPersistentDataContainer().get(key,org.bukkit.persistence.PersistentDataType.STRING));
            if(tracked.isEmpty())continue;
            var c=db.cycle(tracked).filter(v->visibleCycle(v,p.getUniqueId())&&db.open(v,now,era.getAsInt())).orElse(null);
            if(c==null)continue;
            var g=ActivityTracking.trackedVisit(c,goal->db.count(c,goal));
            if(g==null||!near(p,g.arg()))continue;
            // Existing report reuses the exact current-cycle, time, eligibility and dedup checks.
            report(p,c,g,now);
        }
    }
    private void tick(){
        if(supplyInvestigation!=null)supplyInvestigation.tick(System.currentTimeMillis());
        if(!available()){queue.clear();queued.clear();return;}
        try {long now=System.currentTimeMillis();if(now>=nextRefresh){nextRefresh=now+60000L;refresh(now);}trackedVisits(now);
            if(!queue.isEmpty()){var copy=List.copyOf(queue);queue.clear();queued.clear();var before=db.cycles().stream().filter(db::complete).map(ExpansionLedger.Cycle::key).collect(java.util.stream.Collectors.toSet());int n=db.creditBatch(copy,now,era.getAsInt());if(n>0)for(var c:db.cycles())if(db.complete(c)&&!before.contains(c.key()))announce(c);}
        }catch(Exception e){fail(e);}
    }
    private void announce(ExpansionLedger.Cycle c){plugin.getServer().broadcastMessage("§6【废土联络】§a"+c.title()+" 已完成！符合领取条件的玩家可用 /wq activities claim "+c.key()+" 领奖。");}
    private void list(CommandSender s){
        long now=System.currentTimeMillis();s.sendMessage("§6══ 废土指挥部 · 委托与远征 ══");
        if(s instanceof Player p&&plugin instanceof WastelandProgression wp)wp.daily(p);
        if(fault||db.paused())s.sendMessage("§c委托与远征已暂停。");
        if(s instanceof Player)for(var festival:FestivalSignIn.values())if(festival.within(now)&&db.cycle(festival.sharedKey()).filter(festival::valid).isPresent())s.sendMessage("§6"+festival.title()+"个人签到：到联络员附近 /wq activities "+festival.command()+"（共享完成后也可签到）");
        for(var c:db.cycles()){
            if(!visibleCycle(c,s instanceof Player player?player.getUniqueId():null))continue;
            boolean failed=s instanceof Player p&&db.claimableFailure(c,p.getUniqueId(),now);
            if(failed&&s instanceof Player p){s.sendMessage("§e"+c.title()+" · 活动已结束，有限补偿："+materialList(db.failurePack(c,p.getUniqueId(),now)));s.sendMessage(net.kyori.adventure.text.Component.text("[领取补偿]").clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand("/wq activities claim "+c.key())));continue;}
            boolean claimable=s instanceof Player p&&db.complete(c)&&db.qualified(c,p.getUniqueId().toString())&&db.receipt(c,p.getUniqueId().toString()).equals("NONE")&&now<c.end()+ExpansionLedger.GRACE;
            if(!(now>=c.start()&&now<c.end())&&!claimable)continue;
            if(era.getAsInt()<c.era())continue;
            s.sendMessage("§e"+c.title()+" §7["+c.key()+"] "+(db.complete(c)?"§a已完成":SceneKind.of(c)!=null&&SceneKind.of(c).state(db,c).equals("ABORTED")?"§7已中止":"§f进行中"));
            for(var g:c.goals()){String line=" - "+g.id()+" "+goalText(g)+" "+((g.type().equals("combat")||BossPolicy.isCycle(c))?(db.count(c,g)>=g.target()?"1/1":"0/1"):db.count(c,g)+"/"+g.target())+(NewYear2027.isCycle(c)?" · 共享权重"+NewYear2027.WEIGHTS.get(g.id())+"%":ActivityPolicy.active(c)?" · 共享权重"+c.weights().get(g.id())+"%":"");if(s instanceof Player && !db.complete(c)&&!Set.of("kill","npc","harvest","boat").contains(g.type())&&(!c.category().equals("roam")||Set.of("visit","research").contains(g.type()))){String command="/wq activities "+(g.type().equals("donate")?"donate "+c.key()+" "+g.id()+" 4":"report "+c.key()+" "+g.id());s.sendMessage(net.kyori.adventure.text.Component.text(line+" [点击填写命令]").clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand(command)));}else s.sendMessage("§7"+line);}
            if(c.rich()){if(db.complete(c)&&s instanceof Player pp)s.sendMessage("§b个人分配："+deliveryText(c,db.rewardDelivery(c,pp.getUniqueId().toString()))+couponStatusText(c,pp.getUniqueId().toString()));else s.sendMessage("§7贡献礼包：保底物资"+(c.display().isEmpty()?"":"+纪念展示")+materialList(c,c.pack())+(c.coupons()>0?(ExpansionLedger.newContributionRules(c)?" · 达个人保底后附赠TPA券×":" · 附赠TPA券×")+c.coupons():""));}
            else if(!c.bonusPool().isEmpty()){if(db.complete(c)&&s instanceof Player pp)s.sendMessage("§b个人分配："+deliveryText(c,db.rewardDelivery(c,pp.getUniqueId().toString())));else s.sendMessage("§7共享额外奖励池："+materialList(c.bonusPool()));}
            s.sendMessage("§7活动截止："+NativeQuestViews.at(c.end())+" · 领奖截止："+NativeQuestViews.at(c.end()+ExpansionLedger.GRACE));
            if(routeCouponQuantity(c)>0&&(!(s instanceof Player player)||!db.complete(c)||db.couponEligible(c,player.getUniqueId().toString())))s.sendMessage("§7"+(ExpansionLedger.newContributionRules(c)?"达到个人保底后":"完成领取")+"另附公共航线券×"+routeCouponQuantity(c));
            if(claimable)s.sendMessage(net.kyori.adventure.text.Component.text("领取 "+c.title()+" 奖励 [点击填写命令]").clickEvent(net.kyori.adventure.text.event.ClickEvent.suggestCommand("/wq activities claim "+c.key())));
        }
        s.sendMessage("§7基础领奖资格：普通活动按有效贡献分配；新世界事件/流动旅人/本期新版元旦交付4份、击杀2只、或完成两项不同调查/登记才有个人礼包及附赠券；据点防守、失联补给调查战斗贡献达到10%获个人礼包。");s.sendMessage("§7返回联络员附近 (13,72,12) 捐献/领取。/wq activities donate <活动ID> <目标> <数量>");
        s.sendMessage("§7抵达指定地点或研究完成：/wq activities report <活动ID> <目标>");if(db.cycles().stream().anyMatch(c->WirelessRescuePolicy.isCycle(c)&&db.open(c,now,era.getAsInt())))s.sendMessage("§7紧急救援行动的物资需清怪后到旧信号站现场提交；领奖仍在联络员附近。");
    }
    static String materialName(String key){return switch(key){case "COBBLESTONE"->"圆石";case "BAKED_POTATO"->"烤马铃薯";case "GLASS_BOTTLE"->"玻璃瓶";case "IRON_INGOT"->"铁锭";case "COPPER_INGOT"->"铜锭";case "COAL"->"煤炭";case "OAK_PLANKS"->"橡木木板";case "REDSTONE"->"红石";case "BREAD"->"面包";case "TORCH"->"火把";case "LANTERN"->"灯笼";case "STONE_BRICKS"->"石砖";case "OAK_BOAT"->"橡木船";case "COOKED_BEEF"->"熟牛肉";case "CARVED_PUMPKIN"->"雕刻南瓜";case "BONE"->"骨头";case "GUNPOWDER"->"火药";case "ARROW"->"箭";case "STRING"->"线";case "EXPERIENCE_BOTTLE"->"经验瓶";case "GOLDEN_CARROT"->"金胡萝卜";case "IRON_PICKAXE"->"铁镐";case "IRON_AXE"->"铁斧";case "SHIELD"->"盾牌";case "FIREWORK_ROCKET"->"烟花火箭";case "ITEM_FRAME"->"物品展示框";case "LEATHER_CHESTPLATE"->"皮革外套";case "CAMPFIRE"->"营火";case "WHITE_BANNER"->"白色旗帜";case "YELLOW_BANNER"->"黄色旗帜";case "RED_BANNER"->"红色旗帜";case "GRAY_BANNER"->"灰色旗帜";case "GREEN_BANNER"->"绿色旗帜";case "ORANGE_BANNER"->"橙色旗帜";case "PURPLE_BANNER"->"紫色旗帜";case "COMPASS"->"指南针";case "CLOCK"->"时钟";case "LAPIS_LAZULI"->"青金石";case "AMETHYST_SHARD"->"紫水晶碎片";case "DIAMOND"->"钻石";case "sf:BASIC_CIRCUIT_BOARD"->"基础电路板 (Slimefun)";case "RAW_COPPER"->"粗铜";case "RAW_GOLD"->"粗金";case "HONEY_BOTTLE"->"蜂蜜瓶";case "SPIDER_EYE"->"蜘蛛眼";case "FERMENTED_SPIDER_EYE"->"发酵蜘蛛眼";case "GOLDEN_APPLE"->"金苹果";case "EMERALD"->"绿宝石";case "GOLD_INGOT"->"金锭";case "SPYGLASS"->"望远镜";default->key;};}
    static String goalText(ExpansionLedger.Goal g){String action=SupplyInvestigationPolicy.label(g.id());if(action.isEmpty())action=WirelessRescuePolicy.label(g.id());if(action.isEmpty())action=PreparedScenePolicy.label(g.id());if(!action.isEmpty()&&Set.of("action","combat").contains(g.type()))return action+" · "+ActivityTracking.visitLocation(g.arg());String festive=NewYear2027.goalLabel(g.id());if(!festive.isEmpty())return festive+(g.type().equals("visit")?" ("+g.arg()+")":"");return switch(g.type()){case "donate"->"交付 "+materialName(g.arg());case "visit"->(ActivityTracking.checkpointLabel(g.id()).isEmpty()?"调查":ActivityTracking.checkpointLabel(g.id()))+" · "+ActivityTracking.visitLocation(g.arg());case "kill"->g.id().equals(BossPolicy.GOAL)&&g.arg().equals("boss-event")?"击退监工及两名护卫":ExpansionLedger.defenseScoreGoal(g)?"防守战斗贡献（击杀+有效伤害）":g.arg().equals("defense-event")?"击退防守事件感染者":g.arg().startsWith("frost")?"击败冻尸"+(g.arg().endsWith("_local")?"（调查地点附近）":""):"击败感染者"+(g.arg().endsWith("_local")?"（调查地点附近）":"");case "research"->"登记基础能源研究";case "npc"->"寻找流动旅人并交谈";case "harvest"->"收割成熟作物 · "+materialName(g.arg());case "boat"->"驾驶船只经过不同水域区块（自动记录）";default->g.type();};}
    private boolean accepts(ItemStack i,ExpansionLedger.Goal g){
        if(i==null||i.getType().isAir())return false;
        if(g.arg().startsWith("sf:")){SlimefunItem sf=SlimefunItem.getByItem(i);return sf!=null&&sf.getId().equals(g.arg().substring(3));}
        return !i.hasItemMeta()&&i.getType()==Material.matchMaterial(g.arg());
    }
    Optional<ExpansionLedger.Cycle> latestRoamingCycle(){return db.cycles().stream().filter(c->"roam".equals(c.category())).max(Comparator.comparingLong(ExpansionLedger.Cycle::start));}
    boolean roamingOpen(ExpansionLedger.Cycle c,long now){return available()&&db.cycle(c.key()).filter(c::equals).isPresent()&&db.open(c,now,era.getAsInt());}
    boolean createRoamingCycle(ExpansionLedger.Cycle c,long now)throws Exception{
        if(!available()||db.pending().isPresent()||!"roam".equals(c.category())||latestRoamingCycle().filter(x->now<x.end()+6*3600000L).isPresent())return false;
        return db.create(c);
    }
    void onVerifiedRoamingNpc(Player p,ExpansionLedger.Cycle c,long now,boolean confirm){
        if(p==null||p.isOp()||!p.isOnline()||!eligible(p)||!roamingOpen(c,now))return;
        try{
            var find=c.goals().stream().filter(x->"npc".equals(x.type())).findFirst().orElseThrow();
            if(db.count(c,find)<find.target())db.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),find.id(),p.getUniqueId().toString(),"roam-npc-"+c.key(),1)),now,era.getAsInt());
            if(!roamingOpen(c,now))return;
            for(var g:c.goals()){
                if(g==find||db.count(c,g)>=g.target())continue;
                int remain=g.target()-db.count(c,g);
                switch(g.type()){
                    case "donate" -> {int have=0;for(ItemStack item:p.getInventory().getStorageContents())if(accepts(item,g))have+=item.getAmount();
                        p.sendMessage("§6["+c.title()+"] §f需要 "+materialName(g.arg())+" "+remain+" 个。再次交谈确认交付。");
                        if(confirm&&have>0)donate(p,c,g,Math.min(remain,have),now,true);}
                    case "kill" -> p.sendMessage("§6[战地救援] §f在旅人附近64格清理真实感染者，还需 "+remain+" 只。");
                    case "research","visit" -> p.sendMessage(net.kyori.adventure.text.Component.text("["+goalText(g)+"] 点击登记（必须满足实际条件）").clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/wq activities report "+c.key()+" "+g.id())));
                    default -> {}
                }
            }
        }catch(Exception|LinkageError ex){plugin.getLogger().warning("Roaming encounter delivery unavailable: "+ex.getClass().getSimpleName());}
    }
    private void donate(Player p,ExpansionLedger.Cycle c,ExpansionLedger.Goal g,int offered,long now)throws Exception{donate(p,c,g,offered,now,false);}
    private void donate(Player p,ExpansionLedger.Cycle c,ExpansionLedger.Goal g,int offered,long now,boolean nativeRoaming)throws Exception{
        if("roam".equals(c.category())&&!nativeRoaming){p.sendMessage("§e请找到流动旅人并交谈提交材料。");return;}
        boolean rescue=WirelessRescuePolicy.isCycle(c);var prepared=PreparedScenePolicy.of(c);
        if(rescue||prepared!=null){if(supplyInvestigation==null||!supplyInvestigation.canDonate(p,c,g,now))return;}
        else if(!nativeRoaming&&!hub(p)){p.sendMessage("§e请到联络员附近 (13,72,12) 提交物资。");return;}
        var inventory=p.getInventory().getStorageContents();int have=0;for(ItemStack i:inventory)if(accepts(i,g))have+=i.getAmount();
        var res=db.reserve(c,g,p.getUniqueId().toString(),Math.min(have,offered),now,era.getAsInt());if(res.isEmpty()){p.sendMessage("§e当前无法交付：缺少材料、已完成或正等待核对。");return;}
        var t=res.get();int left=t.amount();
        for(int k=0;k<inventory.length&&left>0;k++){ItemStack i=inventory[k];if(!accepts(i,g))continue;int n=Math.min(left,i.getAmount());left-=n;if(n==i.getAmount())inventory[k]=null;else{ItemStack copy=i.clone();copy.setAmount(i.getAmount()-n);inventory[k]=copy;}}
        if(left!=0){db.resolve(t.id(),false);throw new IllegalStateException("inventory mismatch");}
        p.getInventory().setStorageContents(inventory);p.saveData();if(!db.resolve(t.id(),true))throw new IllegalStateException("donate commit");
        p.sendMessage("§a已交付 "+t.amount()+" "+materialName(g.arg()));if(rescue&&db.rescueState(c).equals("STABILIZED"))p.sendMessage("§a救援物资已齐备。有实际战斗或捐献贡献的玩家，请现场确认撤离。");if(prepared!=null&&prepared.prepared(x->db.count(c,x)))p.sendMessage("§a所需物资齐备，请在现场开始战斗。");if(db.complete(c))announce(c);
    }
    static String materialList(Map<String,Integer> m){return String.join("、",m.entrySet().stream().map(e->materialName(e.getKey())+" ×"+e.getValue()).toList());}
    private static String materialList(ExpansionLedger.Cycle c,Map<String,Integer> m){
        if(Spring2027.personalStyle(c))return String.join("、",m.entrySet().stream().map(e->(e.getKey().equals("LANTERN")?"团圆纪念灯":materialName(e.getKey()))+" ×"+e.getValue()).toList());
        if(!NewYear2027.isCycle(c)&&!NewYear2027.personalStyle(c))return materialList(m);
        return String.join("、",m.entrySet().stream().map(e->(e.getKey().equals("EXPERIENCE_BOTTLE")?"研究经验瓶（21点）":e.getKey().equals("YELLOW_BANNER")?"2027曙光旗":e.getKey().equals("CLOCK")?"2027曙光纪念钟":materialName(e.getKey()))+" ×"+e.getValue()).toList());
    }
    static String deliveryText(ExpansionLedger.Cycle c,ExpansionLedger.RewardDelivery d){
        List<String> parts=new ArrayList<>();if(!d.pack().isEmpty())parts.add(materialList(c,d.pack()));if(!d.bonus().isEmpty())parts.add(materialList(c,d.bonus()));
        if(parts.isEmpty())return "暂无奖励";
        String qualification=ExpansionLedger.newContributionRules(c)?(d.base()?"个人礼包已达标；":NewYear2027.isCycle(c)?"仅共享贡献奖励（个人礼包、TPA/航线券未达标）；":"仅共享贡献奖励（个人礼包及附赠券未达标）；"):"";
        return qualification+String.join("；",parts)+(d.share()==null?"":"（贡献 "+d.share().score().stripTrailingZeros().toPlainString()+"分，排名 "+d.share().rank()+"）");
    }
    private void claimPack(Player p,ExpansionLedger.Cycle c,long now)throws Exception{
        if(!hub(p)){p.sendMessage("§e请到联络员附近 (13,72,12) 领奖。");return;}
        String id=p.getUniqueId().toString();if(db.paused()||db.pending().isPresent()||!db.complete(c)||now>=c.end()+ExpansionLedger.GRACE||!db.receipt(c,id).equals("NONE")){p.sendMessage("§e暂无可领、已领、已过期或等待核对。");return;}
        var d=db.rewardDelivery(c,id);if(!d.eligible()){p.sendMessage("§e暂无可领的贡献奖励。");return;}
        List<ItemStack> items=new ArrayList<>();
        if(d.base()){
            Material m=Material.matchMaterial(c.reward());if(m==null||!m.isItem()||m.isAir()||c.amount()>m.getMaxStackSize())throw new IllegalStateException("base reward material");
            ItemStack item=new ItemStack(m,c.amount());if(Set.of("festival","defense").contains(c.category())&&m.name().endsWith("_BANNER")){var meta=item.getItemMeta();if(meta!=null){meta.displayName(net.kyori.adventure.text.Component.text(c.title(),net.kyori.adventure.text.format.NamedTextColor.GOLD));meta.lore(List.of(net.kyori.adventure.text.Component.text((c.category().equals("defense")?"荒原防守纪念 · ":"荒原节日纪念 · ")+LocalDate.ofInstant(Instant.ofEpochMilli(c.start()),ZONE))));item.setItemMeta(meta);}} 
            items.add(item);
        }
        for(var e:d.bonus().entrySet()){Material m=Material.matchMaterial(e.getKey());if(m==null||!m.isItem()||m.isAir())throw new IllegalStateException("bonus reward material");int left=e.getValue();while(left>0){int a=Math.min(left,m.getMaxStackSize());items.add(new ItemStack(m,a));left-=a;if(items.size()>36)throw new IllegalStateException("reward pack too large");}}
        ItemStack[] before=p.getInventory().getStorageContents(),next=new ItemStack[before.length];for(int i=0;i<before.length;i++)next[i]=before[i]==null?null:before[i].clone();
        int at=0;for(ItemStack item:items){while(at<next.length&&next[at]!=null&&!next[at].getType().isAir())at++;if(at>=next.length){p.sendMessage("§e背包空位不足，需要至少 "+items.size()+" 个空格。");return;}next[at++]=item;}
        var tx=db.beginClaim(c,id,now);if(tx.isEmpty()){p.sendMessage("§e暂无可领、已领、已过期或等待核对。");return;}
        if(tx.get().amount()!=items.stream().mapToInt(ItemStack::getAmount).sum()||!Arrays.equals(before,p.getInventory().getStorageContents())||!p.isOnline()||!eligible(p)||!hub(p)){
            if(!db.resolve(tx.get().id(),false))throw new IllegalStateException("reward abort uncertain");p.sendMessage("§e领奖条件已变化，请重试。");return;
        }
        p.getInventory().setStorageContents(next);p.saveData();if(!db.resolve(tx.get().id(),true))throw new IllegalStateException("reward commit uncertain");p.sendMessage("§a已领取 "+c.title()+"："+deliveryText(c,d));
    }
    private List<ItemStack> buildRichItems(ExpansionLedger.Cycle c,ExpansionLedger.RewardDelivery d){
        List<ItemStack> items=new ArrayList<>();boolean styled=false;
        for(var e:d.pack().entrySet()){
            Material m=Material.matchMaterial(e.getKey());if(m==null||!m.isItem()||m.isAir()||m.isLegacy())throw new IllegalStateException("pack reward material");
            int left=e.getValue();while(left>0){int a=Math.min(left,m.getMaxStackSize());
                boolean taskBottle=m==Material.EXPERIENCE_BOTTLE;
                ItemStack stack=taskBottle?TaskExperienceBottle.research(a):new ItemStack(m,a);
                if(!taskBottle&&!styled&&!c.display().isEmpty()&&e.getKey().equals(c.display())){styleDisplay(stack,c);styled=true;}
                items.add(stack);left-=a;if(items.size()>36)throw new IllegalStateException("reward pack too large");}
        }
        for(var e:d.bonus().entrySet()){Material m=Material.matchMaterial(e.getKey());if(m==null||!m.isItem()||m.isAir()||m.isLegacy())throw new IllegalStateException("bonus reward material");int left=e.getValue();while(left>0){int a=Math.min(left,m.getMaxStackSize());items.add(m==Material.EXPERIENCE_BOTTLE?TaskExperienceBottle.research(a):new ItemStack(m,a));left-=a;if(items.size()>36)throw new IllegalStateException("reward pack too large");}}
        return items;
    }
    private void styleDisplay(ItemStack item,ExpansionLedger.Cycle c){
        var meta=item.getItemMeta();if(meta==null)return;
        if(BossPolicy.isCycle(c)&&item.getType()==Material.IRON_NUGGET&&"IRON_NUGGET".equals(c.display())&&c.pack().getOrDefault("IRON_NUGGET",0)==1){
            meta.displayName(net.kyori.adventure.text.Component.text("铁甲监工铭牌",net.kyori.adventure.text.format.NamedTextColor.GOLD).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false));
            meta.lore(List.of(net.kyori.adventure.text.Component.text("工坊监工挑战 · "+LocalDate.ofInstant(Instant.ofEpochMilli(c.start()),ZONE)),net.kyori.adventure.text.Component.text("真实挑战贡献纪念 · 无属性提升")));CollectibleVisuals.foremanBadge(item.getType(),meta);item.setItemMeta(meta);return;
        }
        if(PreparedScenePolicy.of(c)==PreparedScenePolicy.RELAY&&item.getType()==Material.COMPASS&&"COMPASS".equals(c.display())&&c.pack().getOrDefault("COMPASS",0)==1){
            meta.displayName(net.kyori.adventure.text.Component.text("运输线调查罗盘",net.kyori.adventure.text.format.NamedTextColor.GOLD).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false));
            meta.lore(List.of(net.kyori.adventure.text.Component.text("失联运输线 · "+LocalDate.ofInstant(Instant.ofEpochMilli(c.start()),ZONE)),net.kyori.adventure.text.Component.text("真实远征贡献纪念 · 原版指南针，无传送权限")));CollectibleVisuals.relayCompass(item.getType(),meta);item.setItemMeta(meta);return;
        }
        if(NewYear2027.isCycle(c)&&item.getType()==Material.YELLOW_BANNER&&meta instanceof org.bukkit.inventory.meta.BannerMeta banner){
            banner.addPattern(new org.bukkit.block.banner.Pattern(DyeColor.GRAY,org.bukkit.block.banner.PatternType.STRIPE_BOTTOM));
            banner.addPattern(new org.bukkit.block.banner.Pattern(DyeColor.WHITE,org.bukkit.block.banner.PatternType.RHOMBUS));
            banner.addPattern(new org.bukkit.block.banner.Pattern(DyeColor.ORANGE,org.bukkit.block.banner.PatternType.BORDER));
            banner.displayName(net.kyori.adventure.text.Component.text("2027 · 曙光旗",net.kyori.adventure.text.format.NamedTextColor.GOLD).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false));
            banner.lore(List.of(net.kyori.adventure.text.Component.text("废土第一束光 · 2027元旦贡献纪念"),net.kyori.adventure.text.Component.text("限本期获得 · 无管理权限")));
            item.setItemMeta(banner);return;
        }
        if(Spring2027.personalStyle(c)&&item.getType()==Material.LANTERN){
            meta.displayName(net.kyori.adventure.text.Component.text("2027 · 团圆纪念灯",net.kyori.adventure.text.format.NamedTextColor.GOLD).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false));
            meta.lore(List.of(net.kyori.adventure.text.Component.text("春节 · 团圆营地"),net.kyori.adventure.text.Component.text("签到纪念藏品 · 建议置于展示框展示")));
            CollectibleVisuals.springLantern(item.getType(),meta);item.setItemMeta(meta);return;
        }
        if(NewYear2027.personalStyle(c)&&item.getType()==Material.CLOCK){
            meta.displayName(net.kyori.adventure.text.Component.text("2027 · 曙光纪念钟",net.kyori.adventure.text.format.NamedTextColor.GOLD).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false));
            meta.lore(List.of(net.kyori.adventure.text.Component.text("荒原的第一声迎新广播 · 2027元旦"),net.kyori.adventure.text.Component.text("签到纪念藏品 · 无管理权限")));
            meta.setEnchantmentGlintOverride(true);CollectibleVisuals.dawnClock(item.getType(),meta);item.setItemMeta(meta);return;
        }
        meta.displayName(net.kyori.adventure.text.Component.text(c.title()+(c.category().equals("defense")?" · 防守纪念":" · 活动纪念"),net.kyori.adventure.text.format.NamedTextColor.GOLD).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false));
        String date=LocalDate.ofInstant(Instant.ofEpochMilli(c.start()),ZONE).toString();
        meta.lore(List.of(
                net.kyori.adventure.text.Component.text((c.category().equals("defense")?"荒原防守纪念":"荒原活动纪念")+" · "+date,net.kyori.adventure.text.format.NamedTextColor.GRAY).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false),
                net.kyori.adventure.text.Component.text("纪念展示藏品（无管理权限）",net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC,false)));
        item.setItemMeta(meta);
    }
    private void claimRich(Player p,ExpansionLedger.Cycle c,long now)throws Exception{
        boolean hubRequired=!c.category().equals("daily");
        if(hubRequired&&!hub(p)){p.sendMessage("§e请到联络员附近 (13,72,12) 领奖。");return;}
        String id=p.getUniqueId().toString();
        if(db.paused()||db.pending().isPresent()||!db.complete(c)||now>=c.end()+ExpansionLedger.GRACE||!db.receipt(c,id).equals("NONE")){p.sendMessage("§e暂无可领、已领、已过期或等待核对。");return;}
        var d=db.rewardDelivery(c,id);if(!d.eligible()||(d.pack().isEmpty()&&d.bonus().isEmpty())){p.sendMessage("§e暂无可领的贡献奖励。");return;}
        List<ItemStack> items=buildRichItems(c,d);
        ItemStack[] before=p.getInventory().getStorageContents(),next=new ItemStack[before.length];for(int k=0;k<before.length;k++)next[k]=before[k]==null?null:before[k].clone();
        int at=0;for(ItemStack item:items){while(at<next.length&&next[at]!=null&&!next[at].getType().isAir())at++;if(at>=next.length){p.sendMessage("§e背包空位不足，需要至少 "+items.size()+" 个空格。");return;}next[at++]=item;}
        var tx=db.beginClaim(c,id,now);if(tx.isEmpty()){p.sendMessage("§e暂无可领、已领、已过期或等待核对。");return;}
        if(tx.get().amount()!=items.stream().mapToInt(ItemStack::getAmount).sum()||!Arrays.equals(before,p.getInventory().getStorageContents())||!p.isOnline()||!eligible(p)||(hubRequired&&!hub(p))){
            if(!db.resolve(tx.get().id(),false))throw new IllegalStateException("reward abort uncertain");p.sendMessage("§e领奖条件已变化，请重试。");return;
        }
        p.getInventory().setStorageContents(next);p.saveData();if(!db.resolve(tx.get().id(),true))throw new IllegalStateException("reward commit uncertain");
        p.sendMessage("§a已领取 "+c.title()+"："+deliveryText(c,d));
        grantCouponsAfterDone(p,c);
        grantRescueAfterDone(p,c);
        grantRouteAfterDone(p,c);
        grantCatchupAfterDone(p,c);
        grantBoxAfterDone(p,c);
    }
    private boolean grantRouteAfterDone(Player p,ExpansionLedger.Cycle c){
        long quantity=routeCouponQuantity(c);
        if(quantity<=0||!db.couponEligible(c,p.getUniqueId().toString())||rescueAccounts==null||db.paused()||!eligible(p)||p.isOp()||!db.receipt(c,p.getUniqueId().toString()).equals("DONE"))return false;
        var acct=rescueAccounts.get(); if(acct==null||acct.fault().isPresent())return false;
        var grants=Map.of(AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON,quantity);
        String src="loop-route-"+UUID.nameUUIDFromBytes(("loop-route|"+c.key()+"|"+p.getUniqueId()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if(acct.hasAppliedGrant(src,p.getUniqueId(),grants))return false;
        try{
            acct.grantFromVerifiedReceipt(src,p.getUniqueId(),grants);
            if(acct.hasAppliedGrant(src,p.getUniqueId(),grants)){p.sendMessage("§a附赠公共航线券 ×"+quantity+" 已入账。/menu travel 查看可用站点。");return true;}
        }catch(RuntimeException ex){plugin.getLogger().warning("Route coupon delivery pending for actual completed cycle");}
        p.sendMessage("§e公共航线券待核对，稍后重新领取同一活动可补领，不重复发放。");return false;
    }
    private boolean grantRescueAfterDone(Player p,ExpansionLedger.Cycle c){
        if(!rescueGate.getAsBoolean()||rescueAccounts==null||db.paused()||!c.rich()||!Set.of("weekly","expedition","exploration","festival").contains(c.category())||!db.receipt(c,p.getUniqueId().toString()).equals("DONE"))return false;
        var acct=rescueAccounts.get();if(acct==null||acct.fault().isPresent())return false;
        var grants=Map.of(AccountEntitlementLedger.EntitlementKind.MOUNT_RESCUE_COUPON,1L);
        String src=NativeMountRecovery.loopRescueSourceId(c.key(),c.category(),p.getUniqueId());
        if(acct.hasAppliedGrant(src,p.getUniqueId(),grants))return false;
        if(NativeMountRecovery.issueLoopRescueVoucher(acct,true,c.key(),c.category(),c.rich(),true,p.getUniqueId())&&acct.hasAppliedGrant(src,p.getUniqueId(),grants)){
            p.sendMessage("§a附赠坐骑救援券 ×1 已入账。");return true;
        }
        p.sendMessage("§e坐骑救援券入账待核对，再次领取此活动可安全补领。");return false;
    }
    private void grantCouponsAfterDone(Player p,ExpansionLedger.Cycle c){
        if(c.coupons()<=0L||!db.couponEligible(c,p.getUniqueId().toString()))return;
        if(couponCoord==null){p.sendMessage("§7本次贡献奖励含附赠TPA免冷却券×"+c.coupons()+"，但券发放开关未开启，未发放。");return;}
        messageCoupon(p,couponCoord.claim(c.key(),p.getUniqueId()));
    }
    private void messageCoupon(Player p,LoopRewardCoupons.Outcome o){
        switch(o.code()){
            case COMPLETED->p.sendMessage("§a附赠 TPA免冷却券 ×"+o.coupons()+" 已入账（账户绑定，无持有上限）。");
            case ALREADY_DONE->p.sendMessage("§7附赠 TPA免冷却券此前已入账，不会重复发放。");
            case NOT_APPLICABLE->{}
            case DISABLED->p.sendMessage("§7附赠免冷却券发放开关未开启，未发放。");
            case ACCOUNT_INACTIVE->p.sendMessage("§e账户券账本未启用，附赠免冷却券暂未发放，请稍后再试。");
            case NOT_DONE,NOT_AVAILABLE->p.sendMessage("§e附赠免冷却券当前不可领取（请先完成并领取奖励回执）。");
            case LEDGER_UNAVAILABLE,LEDGER_ERROR->p.sendMessage("§e活动奖励账本暂不可用，附赠免冷却券未发放，请稍后再试。");
            case ACCOUNT_FAULT,GRANT_FAILED_IN_FLIGHT,DONE_COMMIT_PENDING->p.sendMessage("§e附赠免冷却券入账待核对（回执已保留），稍后再次 /wq activities claim "+o.cycleKey()+" 可安全补领，不会重复。");
        }
    }
    private boolean tryCouponRetry(Player p,ExpansionLedger.Cycle c)throws Exception{
        if(c.coupons()<=0L||couponCoord==null||!db.couponEligible(c,p.getUniqueId().toString()))return false;
        String id=p.getUniqueId().toString();if(!db.receipt(c,id).equals("DONE"))return false;
        String st=db.couponStatus(c,id);if(st.equals("DONE"))return false;
        if(!c.category().equals("daily")&&!hub(p)){p.sendMessage("§e请到联络员附近 (13,72,12) 领取附赠免冷却券。");return true;}
        messageCoupon(p,couponCoord.claim(c.key(),p.getUniqueId()));return true;
    }
    private void claim(Player p,ExpansionLedger.Cycle c,long now)throws Exception{
        if(ActivityPolicy.active(c)&&!db.complete(c)&&now>=c.end()){
            if(!available()||!eligible(p)||!hub(p)){p.sendMessage("§e请前往联络员附近，普通生存玩家可领补偿。");return;}
            var own=db.createFailure(c,p.getUniqueId(),now).orElse(null);
            if(own==null){p.sendMessage("§e暂无可领的失败补偿，或已超过领取时间。");return;}
            claimRich(p,own,now);return;
        }
        if(c.rich()){boolean rescueRetry=(!c.category().equals("daily")&&hub(p))&&grantRescueAfterDone(p,c);boolean routeRetry=hub(p)&&grantRouteAfterDone(p,c);boolean catchupRetry=hub(p)&&grantCatchupAfterDone(p,c);boolean boxRetry=hub(p)&&grantBoxAfterDone(p,c);if(tryCouponRetry(p,c)||rescueRetry||routeRetry||catchupRetry||boxRetry)return;claimRich(p,c,now);return;}
        if(!c.bonusPool().isEmpty()){claimPack(p,c,now);return;}
        if(!hub(p)||p.getInventory().firstEmpty()<0){p.sendMessage("§e请到联络员附近，预留至少一个空背包格。");return;}
        Material mat=Material.matchMaterial(c.reward());if(mat==null||!mat.isItem()||mat.isAir()||c.amount()>mat.getMaxStackSize())throw new IllegalStateException("invalid reward");
        var t=db.beginClaim(c,p.getUniqueId().toString(),now);if(t.isEmpty()){p.sendMessage("§e暂无可领、已领、已过期或等待核对。");return;}
        if(!p.getInventory().addItem(new ItemStack(mat,c.amount())).isEmpty())throw new IllegalStateException("reward delivery uncertain");
        p.saveData();if(!db.resolve(t.get().id(),true))throw new IllegalStateException("reward commit");p.sendMessage("§a已领取 "+c.title()+" 的贡献奖励。");
    }
    private void report(Player p,ExpansionLedger.Cycle c,ExpansionLedger.Goal g,long now)throws Exception{
        if(Set.of("action","combat").contains(g.type())){
            if(supplyInvestigation==null||SceneKind.of(c)==null){p.sendMessage("§e现场行动暂不可用。");return;}
            boolean completed=db.complete(c);supplyInvestigation.act(p,c,g,now);
            if(!completed&&db.complete(c))announce(c);return;
        }
        if("roam".equals(c.category())){
            if(p.isOp()||!Set.of("visit","research").contains(g.type())||!roamFound(c)){p.sendMessage("§e请先找到流动旅人接取任务。");return;}
            if(g.type().equals("research")&&!nearRoam(p.getLocation(),c,6)){p.sendMessage("§e请在流动工程师身旁登记科技。");return;}
            if(g.type().equals("visit")){
                try{var q=org.bukkit.Bukkit.getServicesManager().load(io.wasteland.progression.api.RegionQueryService.class);
                    if(q==null||!q.isBusinessAvailable()||q.getRegionAt(p.getLocation()).filter(r->r.publicVisible()&&r.state()!=io.wasteland.progression.api.RegionState.UNDISCOVERED&&!r.isPaused()).isEmpty()){
                        p.sendMessage("§e请在已开放公共调查地点登记。");return;}
                }catch(RuntimeException ex){return;}
            }
        }
        if(ActivityTracking.finalCheckpoint(c,g)&&!ActivityTracking.priorDone(c.goals(),g,other->db.count(c,other))){p.sendMessage("§e先完成活动的其余目标，再到现场登记。");return;}
        boolean ok=switch(g.type()){case "visit"->near(p,g.arg());case "research"->PlayerProfile.find(p).map(profile->profile.getResearches().stream().anyMatch(r->WastelandProgression.POWER.contains(r.getKey().getKey()))).orElse(false);default->false;};
        if(!ok){
            if(g.type().equals("visit")){var l=p.getLocation();p.sendMessage("§e"+ActivityTracking.visitLocation(g.arg())+"；"+ActivityTracking.visitDistance("当前位置",position(g.arg()),l.getX(),l.getY(),l.getZ()));}
            else p.sendMessage("§e尚未完成所需基础能源研究，请在科技指南查看。");
            return;
        }
        int n=db.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),g.id(),p.getUniqueId().toString(),"report-"+g.id()+"-"+p.getUniqueId(),1)),now,era.getAsInt());
        if(n>0){
            p.sendMessage("§a已登记："+goalText(g));
            var next=c.goals().stream().filter(other->db.count(c,other)<other.target()).findFirst().orElse(null);
            if(next!=null)p.sendMessage(net.kyori.adventure.text.Component.text("下一目标："+goalText(next)+" · "+db.count(c,next)+"/"+next.target()+" [打开活动]").clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/menu events")));
        }else p.sendMessage("§e已登记、已完成或活动不可用。");
        if(n>0&&db.complete(c)){
            if(NewYear2027.isFinal(c,g))try{p.getWorld().spawnParticle(Particle.END_ROD,p.getLocation().add(0,1.5,0),24,1.3,0.8,1.3,0.02);}catch(RuntimeException|LinkageError ignored){}
            announce(c);
        }
    }
    private void festivalSignIn(Player p,long now,FestivalSignIn festival)throws Exception{
        if(!p.isOnline()||p.isDead()||!eligible(p)||!hub(p)){p.sendMessage("§e请在主世界生存模式前往联络员附近 (13,72,12) 签到。");return;}
        UUID owner=p.getUniqueId();var own=db.cycle(festival.personalKey(owner)).orElse(null);
        if(own==null){
            var shared=db.cycle(festival.sharedKey()).orElse(null);
            if(!festival.valid(shared)||!festival.within(now)){p.sendMessage("§e"+festival.title()+"签到窗口未开启或已经结束。");return;}
            if(!db.createCompletedFestivalSignIn(festival,shared,owner,now,era.getAsInt())){p.sendMessage("§e签到暂不可用，请稍后重试。");return;}
            own=db.cycle(festival.personalKey(owner)).orElseThrow();p.sendMessage("§a已完成"+festival.title()+"个人签到，"+festival.award()+"可领取；共享活动结束后也能签到。");
        }
        if(!own.equals(festival.personalCycle(owner))){p.sendMessage("§e签到记录不一致，请联系管理核对。");return;}
        if(db.receipt(own,owner.toString()).equals("DONE")){p.sendMessage("§a你已领取"+festival.title()+"签到纪念物。");return;}
        claim(p,own,now);
    }
    boolean command(CommandSender s,String[] a){
        try{
            if(a.length==1||a[1].equals("status")){list(s);return true;}
            if(Set.of("pause","resume","resolve","admin").contains(a[1])){
                if(!(s instanceof ConsoleCommandSender)){s.sendMessage("§c仅控制台。");return true;}
                switch(a[1]){case "pause"->db.pause(true);case "resume"->{if(fault)throw new IllegalArgumentException("storage fault: restart after reconciliation");db.pause(false);}case "resolve"->{if(a.length!=4||!Set.of("applied","not-applied").contains(a[3]))throw new IllegalArgumentException("resolve <id> applied|not-applied");s.sendMessage("resolved="+db.resolve(a[2],a[3].equals("applied")));}case "admin"->{list(s);s.sendMessage("fault="+fault+" paused="+db.paused()+" loopRewards="+loopRewardsEnabled+" couponGate="+couponGate);db.pending().ifPresent(t->s.sendMessage(t.toString()));for(var cp:db.pendingCoupons())s.sendMessage("couponPending="+cp);}}
                return true;
            }
            if(!available()||!(s instanceof Player p)||!eligible(p)){s.sendMessage("§c当前无法参与。请在主世界使用生存模式，确认活动已开启。");return true;}
            long now=System.currentTimeMillis();
            if(a[1].equals("boss")){
                String op=a.length==2?"status":a[2];if(a.length>3||!Set.of("status","start","join","recover","leave").contains(op)){p.sendMessage("§e用法：/wq activities boss status|start|join|recover|leave");return true;}
                if(op.equals("status"))bossStatus(p);else if(supplyInvestigation!=null&&bossRewardsReady())supplyInvestigation.bossAction(p,op,now);else p.sendMessage("§e首领挑战暂不可用。");return true;
            }
            if(a[1].equals("defense")){
                String op=a.length==2?"status":a[2];
                if(a.length>3||!Set.of("status","start","join","repair","leave").contains(op)){p.sendMessage("§e用法：/wq activities defense status|start|join|repair|leave");return true;}
                if(op.equals("status"))workshopStatus(p);else if(supplyInvestigation!=null)supplyInvestigation.workshopAction(p,op,now);else p.sendMessage("§e工坊守备暂未开放。");return true;
            }
            if(a.length==2)for(var festival:FestivalSignIn.values())if(a[1].equals(festival.command())){festivalSignIn(p,now,festival);return true;}
            if(a.length<3)throw new IllegalArgumentException("缺少活动ID");
            var c=db.cycle(a[2]).filter(v->visibleCycle(v,p.getUniqueId())).orElseThrow(()->new IllegalArgumentException("活动不存在"));
            if(a[1].equals("claim")){claim(p,c,now);return true;}
            if(a.length<4)throw new IllegalArgumentException("缺少目标ID");
            var g=c.goals().stream().filter(x->x.id().equals(a[3])).findFirst().orElseThrow(()->new IllegalArgumentException("目标不存在"));
            if(a[1].equals("donate")&&a.length==5){if(!g.type().equals("donate"))throw new IllegalArgumentException("不是捐献目标");donate(p,c,g,Integer.parseInt(a[4]),now);}
            else if(a[1].equals("report"))report(p,c,g,now);else throw new IllegalArgumentException("未知操作");
        }catch(IllegalArgumentException e){s.sendMessage("§e"+e.getMessage());}catch(Exception e){fail(e);s.sendMessage("§c委托与远征异常，已暂停。");}
        return true;
    }
    private boolean roamFound(ExpansionLedger.Cycle c){
        return c.goals().stream().filter(g->g.type().equals("npc")).anyMatch(g->db.count(c,g)>=g.target());
    }
    private boolean nearRoam(Location l,ExpansionLedger.Cycle c,int radius){
        if(l==null||l.getWorld()==null||!world.equals(l.getWorld().getName()))return false;
        try{var meet=c.goals().stream().filter(g->g.type().equals("npc")).findFirst().orElseThrow();var a=meet.arg().split(",",-1);
            var pos=new Location(l.getWorld(),Integer.parseInt(a[1])+.5,Integer.parseInt(a[2]),Integer.parseInt(a[3])+.5);
            return l.distanceSquared(pos)<=radius*radius;
        }catch(RuntimeException ex){return false;}
    }
    private boolean roamingKillAllowed(ExpansionLedger.Cycle c,Player p,org.bukkit.entity.Entity mob){
        if(!"roam".equals(c.category()))return true;
        if(p.isOp()||!roamFound(c)||!nearRoam(p.getLocation(),c,64)||!nearRoam(mob.getLocation(),c,64))return false;
        if(!(mob.getLastDamageCause() instanceof org.bukkit.event.entity.EntityDamageByEntityEvent hit))return false;
        Entity damager=hit.getDamager();if(damager instanceof Projectile projectile&&projectile.getShooter() instanceof Entity shooter)damager=shooter;
        return damager instanceof Player killer&&killer.getUniqueId().equals(p.getUniqueId());
    }
    private void festivalObservation(Player p,String kind,String arg,String proof){
        if(!available()||!eligible(p))return;long now=System.currentTimeMillis();
        for(var c:db.cycles())if(c.category().equals("festival")&&db.open(c,now,era.getAsInt()))for(var g:c.goals())
            if(g.type().equals(kind)&&g.arg().equals(arg)){
                String event=g.id()+"-"+proof, qid=c.key()+"-"+event;
                if(queue.size()<256&&queued.add(qid))queue.add(new ExpansionLedger.Credit(c.key(),g.id(),p.getUniqueId().toString(),event,1));
            }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void festivalHarvest(BlockBreakEvent e){
        if(!available()||!eligible(e.getPlayer()))return;
        var b=e.getBlock();if(!(b.getBlockData() instanceof Ageable age)||age.getAge()!=age.getMaximumAge())return;
        if(!Set.of(Material.WHEAT,Material.CARROTS,Material.POTATOES,Material.BEETROOTS).contains(b.getType()))return;
        festivalObservation(e.getPlayer(),"harvest",b.getType().name(),b.getX()+"_"+b.getY()+"_"+b.getZ());
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void festivalSailing(VehicleMoveEvent e){
        if(!available()||!(e.getVehicle() instanceof Boat boat)||!boat.getWorld().getName().equals(world))return;
        var from=e.getFrom();var to=e.getTo();
        int x=to.getBlockX()>>4,z=to.getBlockZ()>>4;
        if(x==(from.getBlockX()>>4)&&z==(from.getBlockZ()>>4))return;
        // Only real boat travel in already loaded water; no chunk generation, timers or scans.
        if(!boat.getWorld().isChunkLoaded(x,z)||!boat.isInWater())return;
        if(boat.getPassengers().isEmpty()||!(boat.getPassengers().getFirst() instanceof Player pilot)||!eligible(pilot))return;
        festivalObservation(pilot,"boat","water_chunks",x+"_"+z);
    }
    private boolean incidentNear(ExpansionLedger.Cycle c,Player p,Entity mob){
        if(!(c.category().equals("incident")||RegionalWeeklyPolicy.isRegional(c))||!(mob.getLastDamageCause() instanceof org.bukkit.event.entity.EntityDamageByEntityEvent hit))return false;
        Entity damager=hit.getDamager();if(damager instanceof Projectile projectile&&projectile.getShooter() instanceof Entity shooter)damager=shooter;
        if(!(damager instanceof Player killer)||!killer.getUniqueId().equals(p.getUniqueId()))return false;
        return c.goals().stream().filter(g->g.type().equals("visit")&&!ActivityTracking.finalCheckpoint(c,g)).anyMatch(g->{
            int[] a=position(g.arg());Location loc=new Location(p.getWorld(),a[0]+.5,a[1],a[2]+.5);
            return p.getLocation().distanceSquared(loc)<=64*64 && mob.getLocation().distanceSquared(loc)<=64*64;
        });
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void kill(EntityDeathEvent e){
        if(!available()||DefenseEvent.owned(e.getEntity()))return;var mob=e.getEntity();Player p=mob.getKiller();
        if(p==null||!eligible(p)||!mob.getWorld().getName().equals(world))return;
        boolean managed=mob instanceof Zombie z&&xa.getUtils().isManagedZombie(z);
        boolean frost=mob.getType().name().equals("FROSTBITE")||(managed&&xa.getUtils().getZombieType((Zombie)mob)==ZombieType.FROST);
        if(!managed&&!frost)return;long now=System.currentTimeMillis();
        for(var c:db.cycles())if(db.open(c,now,era.getAsInt())&&roamingKillAllowed(c,p,mob))for(var g:c.goals())if(g.type().equals("kill")&&(g.arg().equals("managed")&&managed||g.arg().equals("frost")&&frost&&(!c.key().startsWith("exp-frozen-")||p.getLocation().distanceSquared(new Location(p.getWorld(),544,-5,-1168))<=4096)||g.arg().equals("managed_local")&&managed&&incidentNear(c,p,mob)||g.arg().equals("frost_local")&&frost&&incidentNear(c,p,mob))){
            String id=c.key()+"-"+g.id()+"-"+mob.getUniqueId();if(queue.size()<256&&queued.add(id))queue.add(new ExpansionLedger.Credit(c.key(),g.id(),p.getUniqueId().toString(),g.id()+"-"+mob.getUniqueId(),1));
        }
    }
    List<String> complete(CommandSender s,String[] a){
        if(a.length==2){var x=new ArrayList<>(List.of("status","donate","report","claim"));if(s instanceof Player pp&&workshopView(pp).visible())x.add("defense");if(s instanceof Player pp&&bossView(pp).visible())x.add("boss");if(s instanceof Player player)for(var festival:FestivalSignIn.values())if(festival.within(System.currentTimeMillis())||db.cycle(festival.personalKey(player.getUniqueId())).filter(c->System.currentTimeMillis()<c.end()+ExpansionLedger.GRACE).isPresent())x.add(festival.command());if(s instanceof ConsoleCommandSender)x.addAll(List.of("admin","pause","resume","resolve"));return x.stream().filter(v->v.startsWith(a[1])).toList();}
        if(a.length==3&&a[1].equals("boss"))return s instanceof Player pp&&bossView(pp).visible()?List.of("status","start","join","recover","leave").stream().filter(x->x.startsWith(a[2])).toList():List.of();
        if(a.length==3&&a[1].equals("defense"))return s instanceof Player pp&&workshopView(pp).visible()?List.of("status","start","join","repair","leave").stream().filter(x->x.startsWith(a[2])).toList():List.of();
        if(a.length==3)return db.cycles().stream().filter(c->visibleCycle(c,s instanceof Player player?player.getUniqueId():null)).filter(c->(System.currentTimeMillis()<c.end()||a[1].equals("claim")&&System.currentTimeMillis()<c.end()+ExpansionLedger.GRACE)&&c.key().startsWith(a[2])).map(ExpansionLedger.Cycle::key).toList();
        if(a.length==4)return db.cycle(a[2]).filter(c->visibleCycle(c,s instanceof Player player?player.getUniqueId():null)).map(c->c.goals().stream().filter(g->g.id().startsWith(a[3])).map(ExpansionLedger.Goal::id).toList()).orElse(List.of());return List.of();
    }
}
