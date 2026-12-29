package io.wasteland.progression;
import de.oliver.fancynpcs.api.*;
import io.wasteland.progression.api.*;
import java.util.*;
import java.util.function.*;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.plugin.java.JavaPlugin;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
/** One ephemeral NPC; persistence/rewards reuse Expansion, no new storage or scheduler. */
final class NativeRoamingEncounter implements AutoCloseable {
    static final String NAME="p3_roaming_traveler";
    static final UUID OWNER=UUID.fromString("00000000-0000-4000-8000-000000000002");
    static final long DURATION=45*60000L,COOLDOWN=6*3600000L;
    private final JavaPlugin plugin; private final Expansion expansion; private final String world; private final IntSupplier era; private final BooleanSupplier safe;
    private Npc active; private String cycleKey; private long nextTick; private final Map<UUID,Long> confirmUntil=new HashMap<>();
    NativeRoamingEncounter(JavaPlugin p,Expansion e,String w,IntSupplier era,BooleanSupplier safe){plugin=p;expansion=e;world=w;this.era=era;this.safe=safe;}
    void tick(){
        long now=System.currentTimeMillis();if(now<nextTick||!Bukkit.isPrimaryThread())return;nextTick=now+15000L;
        try{
            var old=expansion.latestRoamingCycle().orElse(null);
            if(old!=null&&expansion.roamingOpen(old,now)){
                Location loc=location(old);
                if(!safe.getAsBoolean()||!safePlace(loc)){remove();return;}
                if(active==null||!old.key().equals(cycleKey)){remove();spawn(old,loc,false);}return;
            }
            remove();if((old!=null&&now<old.end()+COOLDOWN)||!safe.getAsBoolean())return;
            var viable=pick();if(viable==null)return;
            Location loc=viable.getValue();RegionSnapshot site=viable.getKey();int current=Math.max(0,Math.min(3,era.getAsInt()));
            String arg=site.id()+","+loc.getBlockX()+","+loc.getBlockY()+","+loc.getBlockZ();
            var other=surveySite(site,loc);
            List<String> roles=new ArrayList<>(List.of("merchant","medic"));
            if(current>=1&&expansion.hasEligiblePowerPlayer())roles.add("engineer");
            if(other!=null)roles.add("explorer");
            String type=roles.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(roles.size()));
            var c=roleCycle(now,current,type,site.title(),arg,other);
            if(expansion.activityPolicyEnabled()&&EventUpgradePolicy.createV2())c=ActivityPolicy.freeze(c,type);
            if(expansion.createRoamingCycle(c,now))spawn(c,loc,true);
        }catch(Exception|LinkageError ex){plugin.getLogger().warning("Roaming encounter unavailable: "+ex.getClass().getSimpleName());remove();}
    }
    /** Role templates are immutable per cycle; ordinary merchant exchange, doctor rescue, engineer proof and explorer survey have different actual goal kinds. */
    static ExpansionLedger.Cycle roleCycle(long now,int era,String role,String site,String meet,String survey){
        List<ExpansionLedger.Goal> goals=new ArrayList<>();
        goals.add(new ExpansionLedger.Goal("meet","npc",meet,1));
        String title,display,reward; Map<String,Integer> pool,pack;
        switch(role){
            case "merchant" -> {title="远行商人·物资交换";display="EMERALD";reward="BREAD";
                String material=era<2?"COAL":"GOLD_INGOT";
                goals.add(new ExpansionLedger.Goal("supplies","donate",material,era<2?12:8));
                pack=Map.of("BREAD",8,"IRON_INGOT",4,"EMERALD",1,"STRING",4,"BONE",4,"EXPERIENCE_BOTTLE",4);
                pool=Map.of("IRON_INGOT",12+era*6,"COOKED_BEEF",16+era*4,"EXPERIENCE_BOTTLE",8+era*4,"ARROW",8);}
            case "medic" -> {title="巡回军医·战地救援";display="HONEY_BOTTLE";reward="COOKED_BEEF";
                goals.add(new ExpansionLedger.Goal("medical_supplies","donate","GLASS_BOTTLE",4+era*2));
                goals.add(new ExpansionLedger.Goal("clear","kill","managed",4+era*2));
                pack=Map.of("COOKED_BEEF",8,"HONEY_BOTTLE",2,"STRING",6,"SPIDER_EYE",2,"EXPERIENCE_BOTTLE",5);
                pool=Map.of("GOLDEN_APPLE",2+era,"EXPERIENCE_BOTTLE",10+era*4,"IRON_INGOT",12+era*4,"FERMENTED_SPIDER_EYE",4);}
            case "engineer" -> {if(era<1)throw new IllegalArgumentException("engineering era");title="流动工程师·设备修复";display="COMPASS";reward="IRON_INGOT";
                goals.add(new ExpansionLedger.Goal("parts","donate","COPPER_INGOT",8+era*4));
                goals.add(new ExpansionLedger.Goal("power","research","power",1));
                pack=Map.of("REDSTONE",8,"IRON_INGOT",6,"COMPASS",1,"STRING",6,"GUNPOWDER",3,"EXPERIENCE_BOTTLE",6);
                pool=Map.of("COPPER_INGOT",16+era*4,"REDSTONE",12+era*4,"EXPERIENCE_BOTTLE",8+era*4,"GOLD_INGOT",4+era,"STRING",16);}
            case "explorer" -> {if(survey==null)throw new IllegalArgumentException("no public survey site");title="废土探险家·现场勘察";display="SPYGLASS";reward="COOKED_BEEF";
                goals.add(new ExpansionLedger.Goal("survey","visit",survey,1));
                pack=Map.of("COOKED_BEEF",8,"TORCH",12,"SPYGLASS",1,"ARROW",8,"STRING",4,"EXPERIENCE_BOTTLE",5);
                pool=Map.of("DIAMOND",1+era,"IRON_INGOT",12+era*4,"EXPERIENCE_BOTTLE",10+era*4,"GUNPOWDER",4);}
            default -> throw new IllegalArgumentException("unknown roaming role");
        }
        boolean v2=EventUpgradePolicy.createV2();
        if(!v2){Map<String,Integer> legacyPack=new HashMap<>(pack);legacyPack.remove("EXPERIENCE_BOTTLE");pack=Map.copyOf(legacyPack);}
        return new ExpansionLedger.Cycle("roam-"+now,title+"·"+site,"roam",now,now+(v2?DURATION:30*60000L),era,reward,4,v2?goals.stream().map(g->new ExpansionLedger.Goal("i2_"+g.id(),g.type(),g.arg(),g.target())).toList():goals,pool,pack,era<=1?6L:8L,display);
    }
    private String surveySite(RegionSnapshot origin,Location l){
        var q=query();if(q==null||!q.isBusinessAvailable())return null;
        return q.getAllRegions().stream().filter(r->!r.id().equals(origin.id())&&r.publicVisible()&&world.equals(r.world())&&r.state()!=RegionState.UNDISCOVERED&&!r.isPaused()&&r.verifiedReady()&&"NONE".equals(r.transitionState()))
                .filter(r->{double dx=r.centerX()-l.getX(),dz=r.centerZ()-l.getZ();return dx*dx+dz*dz>=64*64&&dx*dx+dz*dz<=480*480;})
                .sorted(Comparator.comparingDouble(r->{double dx=r.centerX()-l.getX(),dz=r.centerZ()-l.getZ();return dx*dx+dz*dz;}))
                .map(r->r.centerX()+","+r.centerY()+","+r.centerZ()+",12").findFirst().orElse(null);
    }
    private RegionQueryService query(){return Bukkit.getServicesManager().load(RegionQueryService.class);}
    private Map.Entry<RegionSnapshot,Location> pick(){
        var q=query();World w=Bukkit.getWorld(world);
        if(q==null||!q.isBusinessAvailable()||w==null||w.getPlayers().stream().noneMatch(p->p.isOnline()&&!p.isOp()&&p.getGameMode()==GameMode.SURVIVAL))return null;
        List<RegionSnapshot> regions=new ArrayList<>(q.getAllRegions());Collections.shuffle(regions);
        for(var r:regions){
            if(!r.publicVisible()||!world.equals(r.world())||r.state()==RegionState.UNDISCOVERED||r.isPaused()||!r.verifiedReady()||!"NONE".equals(r.transitionState()))continue;
            int max=Math.min(16,r.activeRadius()-2);if(max<4)continue;
            List<int[]> offsets=new ArrayList<>();for(int dx=-max;dx<=max;dx+=4)for(int dz=-max;dz<=max;dz+=4)if(dx*dx+dz*dz<=max*max)offsets.add(new int[]{dx,dz});Collections.shuffle(offsets);
            for(int[] o:offsets){
                int x=r.centerX()+o[0],z=r.centerZ()+o[1];if(!w.isChunkLoaded(x>>4,z>>4)||!w.isChunkGenerated(x>>4,z>>4))continue;
                int y=w.getHighestBlockYAt(x,z)+1;if(Math.abs(y-r.centerY())>10)continue;
                Location loc=new Location(w,x+.5,y,z+.5);if(safePlace(loc)&&q.getRegionAt(loc).map(v->v.id().equals(r.id())).orElse(false))return Map.entry(r,loc);
            }
        }return null;
    }
    private Location location(ExpansionLedger.Cycle c){
        String[] a=c.goals().stream().filter(g->g.type().equals("npc")).findFirst().orElseThrow().arg().split(",",-1);
        if(a.length!=4)return null;World w=Bukkit.getWorld(world);if(w==null)return null;
        Location l=new Location(w,Integer.parseInt(a[1])+.5,Integer.parseInt(a[2]),Integer.parseInt(a[3])+.5);
        var q=query();return q!=null&&q.getRegionAt(l).map(r->r.id().equals(a[0])&&r.publicVisible()&&!r.isPaused()&&r.verifiedReady()&&r.state()!=RegionState.UNDISCOVERED&&"NONE".equals(r.transitionState())).orElse(false)?l:null;
    }
    private boolean safePlace(Location l){
        if(l==null||l.getWorld()==null)return false;World w=l.getWorld();int x=l.getBlockX(),y=l.getBlockY(),z=l.getBlockZ();
        if(!w.isChunkLoaded(x>>4,z>>4)||!w.isChunkGenerated(x>>4,z>>4)||y<=w.getMinHeight()||y+1>=w.getMaxHeight()||!w.getWorldBorder().isInside(l))return false;
        var q=query();var lc=LandClaimAPI.getInstance();if(q==null||!q.isBusinessAvailable()||lc==null||lc.isChunkClaimed(world,x>>4,z>>4)||q.isProtectedCoreChunk(world,x>>4,z>>4)||q.isProtectedAnchor(l))return false;
        var a=w.getBlockAt(x,y,z);var b=w.getBlockAt(x,y+1,z);var f=w.getBlockAt(x,y-1,z);
        return a.getType().isAir()&&b.getType().isAir()&&!f.isLiquid()&&f.getType().isSolid()&&f.getBoundingBox().getHeight()>=.98&&!Set.of(Material.MAGMA_BLOCK,Material.CACTUS,Material.CAMPFIRE,Material.SOUL_CAMPFIRE).contains(f.getType());
    }
    private void spawn(ExpansionLedger.Cycle c,Location loc,boolean announce){
        if(!safePlace(loc)||active!=null)return;var api=FancyNpcsPlugin.get();if(api==null||api.getNpcManager()==null||api.getNpcAdapter()==null)return;
        var mgr=api.getNpcManager();if(mgr.getNpc(NAME)!=null)return;
        var data=new NpcData(NAME,OWNER,loc).setDisplayName(c.title()).setType(EntityType.VILLAGER).setCollidable(false).setInteractionCooldown(2).setVisibilityDistance(32);
        data.setOnClick(p->{
            if(!Bukkit.isPrimaryThread()||active==null||p==null||!p.isOnline()||p.isOp()||p.getGameMode()!=GameMode.SURVIVAL||p.getWorld()!=loc.getWorld()||
                p.getLocation().distanceSquared(loc)>36||!c.key().equals(cycleKey)||mgr.getNpcById(active.getData().getId())!=active||!safePlace(loc)||!safe.getAsBoolean())return;
            long now=System.currentTimeMillis();confirmUntil.entrySet().removeIf(e->e.getValue()<now);Long previous=confirmUntil.remove(p.getUniqueId());boolean confirm=previous!=null&&previous>=now; if(!confirm)confirmUntil.put(p.getUniqueId(),now+15000L);
            expansion.onVerifiedRoamingNpc(p,c,now,confirm);
            if(!expansion.roamingOpen(c,System.currentTimeMillis()))remove();
        });
        Npc n=api.getNpcAdapter().apply(data);n.setSaveToFile(false);n.create();mgr.registerNpc(n);active=n;cycleKey=c.key();n.spawnForAll();
        if(announce)Bukkit.broadcastMessage("§6[废土线索] §f"+c.title()+"附近出现了一位旅人。请在"+((c.end()-c.start())/60000)+"分钟内找到他。/menu events 查看及追踪。");
    }
    private void remove(){Npc n=active;confirmUntil.clear();if(n==null)return;try{n.removeForAll();var mgr=FancyNpcsPlugin.get().getNpcManager();if(mgr.getNpcById(n.getData().getId())==n)mgr.removeNpc(n);active=null;cycleKey=null;}catch(RuntimeException|LinkageError e){plugin.getLogger().warning("Roaming NPC cleanup pending");}}
    @Override public void close(){remove();}
}