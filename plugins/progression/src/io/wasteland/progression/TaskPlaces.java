package io.wasteland.progression;

import com.google.gson.*;
import io.wasteland.progression.api.*;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import de.oliver.fancynpcs.api.FancyNpcsPlugin;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;

/** Presentation-only: resolve locations from already-open frozen chapter content and live public bindings.
 * No chunks loaded, items granted, teleports, or objective credit. Never reveal locked stages. */
final class TaskPlaces {
    record Place(String label,String world,double x,double y,double z) {
        boolean valid(){return !label.isBlank()&&!world.isBlank()&&Double.isFinite(x)&&Double.isFinite(y)&&Double.isFinite(z)&&Math.abs(x)<30000000&&Math.abs(z)<30000000&&y>=-64&&y<=320;}
        String coords(){return (int)Math.floor(x)+", "+(int)Math.floor(y)+", "+(int)Math.floor(z);}
        String text(){return label+" · 主世界 ("+coords()+")";}
        JsonObject publicRow(){var j=new JsonObject();j.addProperty("label",label);j.addProperty("world","主世界");j.addProperty("x",(int)Math.floor(x));j.addProperty("y",(int)Math.floor(y));j.addProperty("z",(int)Math.floor(z));return j;}
        void navigate(Player p){
            if(!p.getWorld().getName().equals(world)){p.sendMessage("§e请先返回主世界。目标："+text());return;}
            p.closeInventory();p.setCompassTarget(new Location(p.getWorld(),x,y,z));
            p.sendMessage("§a指南针已指向 "+text()+"。手持普通指南针查看红针方向；不传送。");
        }
    }
    record Raw(String ref,Place place,String npc){}
    private static String str(JsonObject o,String k){var v=o.get(k);return v==null||v.isJsonNull()?"":v.getAsString();}
    private static String label(String s){return s.replaceAll("<[^>]*>","").replaceAll("[\\p{Cntrl}§]","").trim();}
    private static String friendly(String ref,String fallback){
        return switch(ref){
            case "npc_survivor_liaison"->"幸存者联络员";
            case "npc_signal_terminal"->"旧信号站";
            case "landmark_p1_dock_barrel"->"东岸货桶遗迹";
            case "landmark_p1_east_camp_a"->"东营地 A";
            case "landmark_p1_east_camp_b"->"东营地 B";
            case "candidate_w1_west_hub","TBD_FIELD_SURVEY_C10_NETWORK_HUB"->"西部复兴工坊";
            case "candidate_s1_se_relay"->"东南应急哨站";
            case "p1_generator_slot_39_72_36"->"旧信号站发电机槽位";
            case "p1_boat_route_5cp"->"东岸航道（按原生航线说明）";
            case "TBD_FIELD_SURVEY_FROZEN_MINE_SITE","TBD_FIELD_SURVEY_FROZEN_MINE_NODES"->"北部矿区前哨（区域入口）";
            default->label(fallback);
        };
    }
    static List<Raw> parse(String payload,String goalId){
        var root=JsonParser.parseString(payload).getAsJsonObject();
        boolean first=root.has("relevantSites");
        var sites=root.getAsJsonObject(first?"relevantSites":"sites");
        var goals=(first?root.getAsJsonObject("chapter"):root).getAsJsonArray("goals");
        if(sites==null||goals==null)return List.of();
        for(var v:goals){
            var g=v.getAsJsonObject();if(!goalId.equals(str(g,"goalId")))continue;
            var refs=g.getAsJsonArray("siteRefs");if(refs==null)return List.of();
            var result=new ArrayList<Raw>();
            for(var e:refs){
                var k=e.getAsString();var s=sites.getAsJsonObject(k);if(s==null)continue;
                if(first&&!Set.of("FIXED_NPC","READ_ONLY_LANDMARK").contains(str(s,"status")))continue;
                var p=new Place(friendly(k,str(s,"displayName")),str(s,"worldName"),s.get("x").getAsDouble(),s.get("y").getAsDouble(),s.get("z").getAsDouble());
                if(p.valid())result.add(new Raw(k,p,str(s,"npcId")));
            }
            return List.copyOf(result);
        }
        return List.of();
    }
    private static String npcId(JavaPlugin plugin,int ch,Raw raw,JsonObject root){
        if(!raw.npc().isBlank())return raw.npc();
        if(ch<=4){
            String k=switch(raw.ref()){
                case "npc_survivor_liaison"->"season-production-c1-npc-id";
                case "npc_signal_terminal"->"season-production-c4-terminal-npc-id";
                case "candidate_w1_west_hub","TBD_FIELD_SURVEY_MEDIC_NPC"->"season-production-c3-medic-npc-id";
                default->"";};
            return k.isEmpty()?"":plugin.getConfig().getString(k,"");
        }
        for(String k:List.of("engineerNpcId","medicNpcId","terminalNpcId")){String id=str(root,k);if(!id.isEmpty())return id;}
        return "";
    }
    /** Exact public frozen NPC binding for routing a shared click, never for awarding progress. */
    static boolean matchesNpc(JavaPlugin plugin,FrozenChapterRules rules,String goalId,String id,Location location){
        try{
            if(id==null||id.isBlank()||location==null||location.getWorld()==null||rules==null||!rules.hasContentBinding())return false;
            String body=rules.contentBinding().canonicalPayloadUtf8();
            var root=JsonParser.parseString(body).getAsJsonObject();
            var goals=(root.has("relevantSites")?root.getAsJsonObject("chapter"):root).getAsJsonArray("goals");
            boolean npcGoal=false;
            for(var entry:goals){var goal=entry.getAsJsonObject();if(goalId.equals(str(goal,"goalId"))){
                npcGoal="NPC_INTERACT".equals(str(goal,"operationKind"));break;}}
            if(!npcGoal)return false;
            for(var raw:parse(body,goalId)){
                var p=raw.place();
                if(id.equals(npcId(plugin,rules.chapterId(),raw,root))&&p.world().equals(location.getWorld().getName())
                   &&Math.abs(p.x()-location.getX())<=3&&Math.abs(p.y()-location.getY())<=3&&Math.abs(p.z()-location.getZ())<=3)return true;
            }
            return false;
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    private static Optional<Place> liveNpc(String id,Place expected){
        try{
            var api=FancyNpcsPlugin.get();if(api==null||api.getNpcManager()==null||id.isBlank())return Optional.empty();
            var npc=api.getNpcManager().getNpcById(id);if(npc==null||npc.getData()==null)return Optional.empty();
            var data=npc.getData();var l=data.getLocation();
            if(l==null||l.getWorld()==null||!expected.world().equals(l.getWorld().getName())||
               Math.abs(l.getX()-expected.x())>3||Math.abs(l.getY()-expected.y())>3||Math.abs(l.getZ()-expected.z())>3)return Optional.empty();
            var p=new Place(label(data.getDisplayName()),l.getWorld().getName(),l.getX(),l.getY(),l.getZ());
            return p.valid()?Optional.of(p):Optional.empty();
        }catch(RuntimeException|LinkageError ex){return Optional.empty();}
    }
    static List<Place> world(JavaPlugin plugin,FrozenChapterRules rules,P3PublicStatusWriter.Goal goal){
        try{
            if(rules==null||!rules.hasContentBinding())return List.of();
            String body=rules.contentBinding().canonicalPayloadUtf8();
            var list=parse(body,goal.id());
            var root=JsonParser.parseString(body).getAsJsonObject();
            var out=new ArrayList<Place>();
            for(var r:list){
                if(!r.place().world().equals(plugin.getConfig().getString("world","wasteland")))continue;
                if(goal.operation().equals("NPC_INTERACT")){
                    liveNpc(npcId(plugin,rules.chapterId(),r,root),r.place()).ifPresent(out::add);
                }else out.add(r.place());
            }
            // Native public furnace has its own binding, not a draft siteRef.
            if(out.isEmpty()&&goal.id().equals("c4_team_furnace_order")&&plugin.getConfig().getBoolean("season-production-c4-vanilla-route")){
                for(String row:plugin.getConfig().getStringList("season-production-c4-vanilla-furnaces")){
                    String[] a=row.split("\\|");if(a.length<2)continue;String[] v=a[1].split(",");
                    if(v.length==4&&v[0].equals(plugin.getConfig().getString("world","wasteland"))){
                        var p=new Place("东南应急哨站 · 公共熔炉",v[0],Double.parseDouble(v[1]),Double.parseDouble(v[2]),Double.parseDouble(v[3]));if(p.valid())out.add(p);
                    }
                }
            }
            return List.copyOf(out);
        }catch(RuntimeException|LinkageError ex){return List.of();}
    }
    static Optional<Place> fixedCamp(JavaPlugin plugin){
        try{var cfg=plugin.getConfig();var p=new Place("联络员附近",cfg.getString("world","wasteland"),cfg.getDouble("resource-world.camp-x",13.5),cfg.getDouble("resource-world.camp-y",72),cfg.getDouble("resource-world.camp-z",12.5));return p.valid()?Optional.of(p):Optional.empty();}catch(RuntimeException ex){return Optional.empty();}
    }
    static List<Place> personal(JavaPlugin plugin,Player p,String questId){
        try{
            if(!p.hasPermission("quests.quest"))return List.of();
            var qplugin=Bukkit.getPluginManager().getPlugin("Quests");
            if(!(qplugin instanceof me.pikamug.quests.BukkitQuestsPlugin quests)||!quests.isEnabled())return List.of();
            var quester=quests.getQuester(p.getUniqueId());if(quester==null)return List.of();
            var query=Bukkit.getServicesManager().load(RegionQueryService.class);
            for(var q:quester.getCurrentQuests().keySet())if(q!=null&&questId.equals(q.getId())){
                var st=quester.getCurrentStage(q);if(st==null||st.getLocationsToReach()==null)return List.of();
                var out=new ArrayList<Place>();
                for(Object raw:st.getLocationsToReach())if(raw instanceof Location l&&l.getWorld()!=null){
                    String world=l.getWorld().getName();if(!world.equals(plugin.getConfig().getString("world","wasteland")))continue;
                    var camp=fixedCamp(plugin).orElse(null);
                    if(camp!=null&&Math.abs(l.getX()-camp.x())<=1&&Math.abs(l.getY()-camp.y())<=1&&Math.abs(l.getZ()-camp.z())<=1){out.add(camp);continue;}
                    if(query==null)continue;
                    var region=query.getRegionAt(l).orElse(null);
                    if(region!=null&&region.publicVisible()&&region.state()!=RegionState.UNDISCOVERED)out.add(new Place(region.title(),world,l.getX(),l.getY(),l.getZ()));
                }return List.copyOf(out);
            }
        }catch(RuntimeException|LinkageError ex){/* leave native clues visible */}
        return List.of();
    }
    static List<Place> region(String id,String goal){
        try{
            var query=Bukkit.getServicesManager().load(RegionQueryService.class);
            if(!(query instanceof RegionManager mgr)||!mgr.isBusinessAvailable())return List.of();
            var state=mgr.getRegion(id).orElse(null);
            if(state==null||!state.publicVisible()||state.state()==RegionState.UNDISCOVERED)return List.of();
            var def=mgr.plan().regions.stream().filter(r->r.id().equals(id)).findFirst().orElse(null);if(def==null)return List.of();
            var center=new Place(def.title(),state.world(),state.centerX()+.5,state.centerY(),state.centerZ()+.5);
            if(goal==null)return List.of(center);
            var active=def.stageSpec(state.state());if(active==null)return List.of();
            var g=active.goals().stream().filter(x->x.key().equals(goal)).findFirst().orElse(null);if(g==null)return List.of();
            var a=new ArrayList<Place>();
            if(g.kind().equals("visit")){
                String[] s=g.arg().split(",");if(s.length==4)a.add(new Place(g.title(),state.world(),Integer.parseInt(s[0])+.5,Integer.parseInt(s[1]),Integer.parseInt(s[2])+.5));
            }else if(g.hasInstallSlots())for(var x:g.installSlots())a.add(new Place("指定安装槽位",state.world(),x.x()+.5,x.y(),x.z()+.5));
            else if(g.boatRoute()!=null&&!g.boatRoute().checkpoints().isEmpty()){var x=g.boatRoute().checkpoints().getFirst();a.add(new Place("航线起点",state.world(),x.x()+.5,x.y(),x.z()+.5));}
            else if(g.inRegion()||g.isDonation()||g.kind().equals("npc"))a.add(center);
            return a.stream().filter(Place::valid).toList();
        }catch(RuntimeException|LinkageError ex){return List.of();}
    }
    static List<Place> activity(JavaPlugin plugin,Expansion.ActivityView a){
        try{
            if(!a.open()||a.complete())return List.of();
            var g=ActivityTracking.next(a.goals());if(g==null)return List.of();
            String donationSite=PreparedScenePolicy.localDonation(a);
            if(a.category().equals("roam")&&!g.type().equals("visit")){
                String world=plugin.getConfig().getString("world","wasteland");
                var q=Bukkit.getServicesManager().load(RegionQueryService.class);
                if(q==null||!q.isBusinessAvailable())return List.of();
                // Roaming cycle title ends in the public authored region name. Never expose actual NPC coordinates.
                var matches=q.getAllRegions().stream().filter(r->a.title().endsWith("·"+r.title())&&(ActivityTracking.publicReady(r,world)||ActivityTracking.publicWaiting(r,world))).toList();
                if(matches.size()!=1)return List.of();
                var r=matches.getFirst();var loc=new Place(r.title()+"（寻找旅人）",world,r.centerX()+.5,r.centerY(),r.centerZ()+.5);
                return loc.valid()?List.of(loc):List.of();
            }
            if(g.type().equals("npc"))return List.of();
            if(g.type().equals("donate")&&donationSite.isBlank())return fixedCamp(plugin).stream().toList();
            String world=plugin.getConfig().getString("world","wasteland");
            String pos=g.type().equals("donate")?donationSite:Set.of("visit","action","combat").contains(g.type())?g.arg():g.type().equals("kill")&&g.arg().endsWith("_local")?a.goals().stream().filter(x->x.type().equals("visit")&&ActivityTracking.checkpointLabel(x.id()).isEmpty()).map(Expansion.GoalView::arg).findFirst().orElse(""):"";
            if(pos.isBlank())return List.of();
            int[] xyz=Expansion.position(pos);var w=Bukkit.getWorld(world);if(w==null)return List.of();
            var query=Bukkit.getServicesManager().load(RegionQueryService.class);if(query==null||!query.isBusinessAvailable())return List.of();
            var at=query.getRegionAt(new Location(w,xyz[0]+.5,xyz[1],xyz[2]+.5)).orElse(null);
            if(a.category().equals("roam")&&(at==null||!(ActivityTracking.publicReady(at,world)||ActivityTracking.publicWaiting(at,world))))return List.of();
            if(at!=null&&(!at.publicVisible()||at.state()==RegionState.UNDISCOVERED))return List.of();
            var result=new Place(ActivityTracking.visitLabel(pos),world,xyz[0]+.5,xyz[1],xyz[2]+.5);
            return result.valid()?List.of(result):List.of();
        }catch(RuntimeException|LinkageError ex){return List.of();}
    }
}
