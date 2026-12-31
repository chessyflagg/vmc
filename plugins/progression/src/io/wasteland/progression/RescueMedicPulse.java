package io.wasteland.progression;
import java.util.*;
/** Pure A2 pulse schedule. Inputs are only valid, loaded, owned live mobs supplied by SceneCombat. */
final class RescueMedicPulse {
    static final long INTERVAL_MS=6000L;static final int MAX_PULSES=3, MAX_TARGETS=2;static final double RADIUS_SQ=36, AMOUNT=1.0;
    record Sample(UUID id,boolean medic,double x,double y,double z,double hp,double maxHp){
        Sample{Objects.requireNonNull(id);if(!Double.isFinite(x)||!Double.isFinite(y)||!Double.isFinite(z)||!Double.isFinite(hp)||!Double.isFinite(maxHp)||hp<0||maxHp<=0||hp>maxHp)throw new IllegalArgumentException("invalid healer sample");}
        double dist(Sample o){double a=x-o.x,b=y-o.y,c=z-o.z;return a*a+b*b+c*c;}
    }
    private long next;private int pulses;
    RescueMedicPulse(long startedAt){next=startedAt+INTERVAL_MS;}
    List<UUID> due(long now,List<Sample> samples){
        if(pulses>=MAX_PULSES||now<next)return List.of();next=now+INTERVAL_MS;
        var medic=samples.stream().filter(m->m.medic&&m.hp>0).findFirst().orElse(null);if(medic==null)return List.of();
        // No catch-up bursts; one deterministic pulse for at most two injured, distinct nonmedic allies.
        var targets=samples.stream().filter(x->!x.medic&&x.hp>0&&x.hp<x.maxHp&&x.dist(medic)<=RADIUS_SQ)
                .sorted(Comparator.comparingDouble((Sample x)->x.dist(medic)).thenComparing(Sample::id)).map(Sample::id).distinct().limit(MAX_TARGETS).toList();
        if(!targets.isEmpty())pulses++;return targets;
    }
    int pulses(){return pulses;}
}
