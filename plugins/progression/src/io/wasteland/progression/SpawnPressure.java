package io.wasteland.progression;

import java.util.ArrayDeque;
import java.util.Iterator;

/** Bounded recent-death pressure; monotonic time, active only in eras I/II. */
final class SpawnPressure {
    record Point(double x,double y,double z) {
        boolean nearby(Point b) {
            double dx=x-b.x,dz=z-b.z;
            return dx*dx+dz*dz<=32*32 && Math.abs(y-b.y)<=16;
        }
    }
    record Entry(Point p,long expires){}
    private final ArrayDeque<Entry> deaths=new ArrayDeque<>(), quiet=new ArrayDeque<>();
    private int era=0;
    void setEra(int value){if(value!=era){era=value;deaths.clear();quiet.clear();}}
    void prune(long now){while(!deaths.isEmpty()&&deaths.peekFirst().expires()<=now)deaths.removeFirst();while(!quiet.isEmpty()&&quiet.peekFirst().expires()<=now)quiet.removeFirst();}
    boolean sheltered(Point p,long now){if(era>=2)return false;prune(now);for(var e:quiet)if(e.p().nearby(p))return true;return false;}
    boolean death(Point p,long now){
        if(era>=2||sheltered(p,now))return false;
        if(deaths.size()>=256)deaths.removeFirst();
        deaths.addLast(new Entry(p,now+60_000));
        int n=0;for(var e:deaths)if(e.p().nearby(p))n++;
        if(n<(era==0?3:4))return false;
        // No perpetual extension; consume the recent-death window in this vicinity.
        deaths.removeIf(e->e.p().nearby(p));
        if(quiet.size()>=128)quiet.removeFirst();
        quiet.addLast(new Entry(p,now+(era==0?60_000:30_000)));
        return true;
    }
    int activeZones(long now){prune(now);return quiet.size();}
}
