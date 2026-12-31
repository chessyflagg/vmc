package io.wasteland.progression;
import org.bukkit.Location;
/** Bounded shared role warning; never damage blocks and never move the warned target. */
final class PreparedScenePulse {
    static final long WARNING_MS=3000,INTERVAL_MS=8000;
    static final int MAX=3; private final int max;private long next;private int fired;private Location center;private long due;
    record Decision(Location center,boolean warning,boolean fire){}
    PreparedScenePulse(long now){this(now,MAX);}
    PreparedScenePulse(long now,int max){this.max=Math.max(1,Math.min(MAX,max));next=now+INTERVAL_MS;}
    int firedCount(){return fired;}
    Decision advance(long now,Location source){
        if(source==null){center=null;return null;}
        if(center!=null){if(now>=due){var at=center;center=null;fired++;return new Decision(at,false,true);}return new Decision(center,false,false);}
        if(fired>=max||now<next)return null;center=source.clone();due=now+WARNING_MS;next=due+INTERVAL_MS;return new Decision(center,true,false);
    }
    static boolean stationary(Location from,Location to){return from!=null&&to!=null&&from.getWorld()==to.getWorld()&&from.distanceSquared(to)<=0.04;}
    static boolean inRadius(Location from,Location to){return from!=null&&to!=null&&from.getWorld()==to.getWorld()&&from.distanceSquared(to)<=16;}
    static long calibrationMs(boolean technology){return technology?3000L:6000L;}
}
