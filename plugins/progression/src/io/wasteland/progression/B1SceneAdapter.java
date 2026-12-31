package io.wasteland.progression;

import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.season.SeasonDefensePolicy;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import java.util.*;
import java.util.function.*;

/**
 * B1-only adapter; the single shared SceneCombat owns membership, spawn tags, lease, event
 * listeners, scheduling, and durable receipt. This adapter has no hooks registered by itself.
 */
final class B1SceneAdapter {
    static final String SITE="candidate_w1_west_hub";
    static final int X=-53,Y=76,Z=34,ARENA_RADIUS=12;
    static final long PATH_INTERVAL_MS=2000L;
    private final B1DefenseState state;
    private final SceneCombatRound evidence;
    private long nextPathAt;
    private int pathFailures;
    private B1DefenseState.Observation lastBreacherObservation=B1DefenseState.Observation.NONE;

    B1SceneAdapter(Set<UUID> frozenRoster,long openedAt){
        var plan=DefensePlan.of(0,frozenRoster.size());
        state=new B1DefenseState(plan,frozenRoster,openedAt);
        evidence=new SceneCombatRound(frozenRoster,plan.total());
    }
    static boolean siteMatches(RegionSnapshot site,String world){
        return DefenseEvent.ready(site)&&SITE.equals(site.id())&&world.equals(site.world())
                &&site.centerX()==X&&site.centerY()==Y&&site.centerZ()==Z&&site.safeRadius()==0
                &&!site.isRestoredSafeZoneActive();
    }
    B1DefenseState state(){return state;}
    SceneCombatRound evidence(){return evidence;}
    int maxLive(){return state.plan().perWave();}
    int expectedTotal(){return state.plan().total();}
    boolean waveReady(long now){
        state.tick(now);
        return (state.phase()==B1DefenseState.Phase.ENROLLMENT||state.phase()==B1DefenseState.Phase.INTERMISSION)
                &&now>=state.nextWaveAt();
    }
    /** Caller spawns exactly plan.perWave own entities; first ID is the explicitly declared breacher. */
    boolean bindWave(long now,List<UUID> newlySpawned){
        if(newlySpawned==null||newlySpawned.size()!=maxLive()||newlySpawned.stream().anyMatch(Objects::isNull)
                ||evidence.health.size()!=(state.wave()+1)*maxLive()
                ||newlySpawned.stream().anyMatch(id->!evidence.health.containsKey(id)||evidence.kills.containsKey(id)))return false;
        if(!state.startWave(now,newlySpawned,newlySpawned.getFirst()))return false;
        pathFailures=0;nextPathAt=now;
        lastBreacherObservation=B1DefenseState.Observation.NONE;
        return true;
    }
    /** Called only after shared SceneCombat validated real participant final-damager and recorded kill. */
    boolean verifiedKill(long now,UUID mob){
        return evidence.kills.containsKey(mob)&&state.verifiedKill(now,mob);
    }
    boolean controlsBreacher(UUID id){
        return state.phase()==B1DefenseState.Phase.ACTIVE&&state.breacher().filter(id::equals).isPresent()
                &&state.charges()<B1DefenseState.MAX_CHARGES_PER_BREACHER;
    }
    boolean beginRepair(long now,Player actor,Predicate<Player> allowed,Predicate<Location> guard){
        return actor!=null&&allowed.test(actor)&&insideCore(actor.getLocation(),guard)
                &&state.beginRepair(now,actor.getUniqueId(),true);
    }
    void interruptRepair(UUID who){state.interruptRepair(who);}
    boolean failed(){return state.phase()==B1DefenseState.Phase.FAILED;}
    boolean complete(){return state.phase()==B1DefenseState.Phase.CLEARED&&evidence.complete();}
    B1DefenseState.Settlement settle(){
        if(!complete())throw new IllegalStateException("B1 not complete");
        return state.settle(evidence.points());
    }
    /** Guard must include exact live site, arena, loaded chunks, protected core, and no private claim. */
    static boolean insideCore(Location loc,Predicate<Location> guard){
        return loc!=null&&loc.getWorld()!=null&&guard.test(loc)
                &&SeasonDefensePolicy.insideCore(loc.getWorld().getName(),X,Y,Z,loc.getWorld().getName(),loc.getX(),loc.getY(),loc.getZ());
    }
    private static Location center(World world){return new Location(world,X+.5,Y,Z+.5);}
    /** Bounded path work: do not force/load a chunk, survey at most a small loaded local ring. */
    private static boolean surroundingsLoaded(World w){
        for(int x=(X-ARENA_RADIUS)>>4;x<=((X+ARENA_RADIUS)>>4);x++)
            for(int z=(Z-ARENA_RADIUS)>>4;z<=((Z+ARENA_RADIUS)>>4);z++)
                if(!w.isChunkLoaded(x,z))return false;
        return true;
    }
    private static List<Location> approachTargets(World world,Zombie breacher,Predicate<Location> guard){
        var candidates=new ArrayList<Location>();
        for(int dx=-2;dx<=2;dx++)for(int dz=-2;dz<=2;dz++)if(dx*dx+dz*dz<=4)
            for(int dy=-1;dy<=1;dy++){
                var loc=new Location(world,X+.5+dx,Y+dy,Z+.5+dz);
                var floor=loc.clone().add(0,-1,0);var head=loc.clone().add(0,1,0);
                if(!insideCore(loc,guard)||!guard.test(floor)||!guard.test(head)
                        ||!floor.getBlock().getType().isSolid()||!loc.getBlock().isPassable()
                        ||!head.getBlock().isPassable()||loc.getBlock().isLiquid()||head.getBlock().isLiquid())continue;
                candidates.add(loc);break;
            }
        candidates.sort(Comparator.comparingDouble(l->l.distanceSquared(breacher.getLocation())));
        return candidates;
    }
    private boolean proposePath(long now,World world,Zombie breacher,Predicate<Location> guard){
        if(now<nextPathAt)return true;
        nextPathAt=now+PATH_INTERVAL_MS;
        if(!surroundingsLoaded(world))return false;
        var pathfinder=breacher.getPathfinder();int attempts=0;
        for(Location target:approachTargets(world,breacher,guard)){
            if(++attempts>2)break;
            var path=pathfinder.findPath(target);
            if(path==null||!path.canReachFinalPoint()||!insideCore(path.getFinalPoint(),guard)
                    ||path.getPoints().isEmpty()||path.getPoints().stream().anyMatch(p->!guard.test(p)))continue;
            if(pathfinder.moveTo(path,.95)){pathFailures=0;return true;}
        }
        // A short local retry handles transient mob collision without an endless or forced route.
        pathFailures++;
        return pathFailures<3;
    }
    /**
     * Invoked only in B1 by the existing scene tick. No new timer, no targeting outside the roster.
     * Caller should cancel automatic target events when controlsBreacher() is true; after two charges
     * the breacher resumes normal participant-targeting. Real scene health/ownership checked first.
     */
    void observe(long now,World world,Map<UUID,Zombie> live,Function<UUID,Player> lookup,
                 Predicate<Player> member,Predicate<Location> guard,Consumer<String> messages){
        state.tick(now);
        if(state.terminal())return;
        if(world==null||!guard.test(center(world))){state.fail();return;}
        if(state.phase()==B1DefenseState.Phase.ACTIVE&&state.breacher().isPresent()){
            UUID id=state.breacher().orElseThrow();Zombie z=live.get(id);
            if(z==null||!z.isValid()||z.isDead()||!guard.test(z.getLocation())){state.fail();return;}
            boolean in=insideCore(z.getLocation(),guard);
            if(controlsBreacher(id)){
                if(z.getTarget()!=null)z.setTarget(null);
                if(in){z.getPathfinder().stopPathfinding();pathFailures=0;}
                else if(!proposePath(now,world,z,guard)){state.fail();return;}
                var result=state.observeBreacher(now,id,true,in);
                if(result==B1DefenseState.Observation.CHARGING&&lastBreacherObservation!=result)
                    messages.accept("§c破坏者正在蓄力！立即拦截，核心将在3秒后受损。");
                else if(result==B1DefenseState.Observation.CORE_HIT)
                    messages.accept("§e核心受损：剩余 "+state.integrity()+"/3 耐久。");
                else if(result==B1DefenseState.Observation.FAILED)
                    messages.accept("§c核心失守，防守失败。");
                lastBreacherObservation=result;
            }else if(z.getTarget()==null){
                // Two successful virtual strikes exhausted: remain a normal combat threat.
                state.members().stream().map(lookup).filter(Objects::nonNull).filter(member)
                        .min(Comparator.comparingDouble(p->p.getLocation().distanceSquared(z.getLocation())))
                        .ifPresent(z::setTarget);
            }
        }
        if(state.terminal())return;
        state.repairing().ifPresent(id->{
            Player player=lookup.apply(id);
            boolean local=player!=null&&member.test(player)&&insideCore(player.getLocation(),guard);
            var result=state.observeRepair(now,id,local,false);
            if(result==B1DefenseState.Observation.REPAIRED)
                messages.accept("§a核心已紧急维修：耐久恢复到 "+state.integrity()+"/3（本场仅一次）。");
            else if(result==B1DefenseState.Observation.REPAIR_CANCELLED)
                messages.accept("§7维修已中断。");
        });
    }
}

