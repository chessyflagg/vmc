package io.wasteland.progression;

import java.util.*;

/**
 * Optional B1 core-defense policy. No Bukkit, scheduler, world edits, storage or rewards.
 * The scene runtime provides only authenticated own-mob deaths, local actor observations,
 * and actual combat points from all waves. The existing DefensePlan freezes scale and pool.
 */
final class B1DefenseState {
    static final int MAX_INTEGRITY=3, MAX_CHARGES_PER_BREACHER=2, SCORE=1000, REPAIR_SHARE=50;
    static final long CHARGE_MS=3000L, ATTACK_COOLDOWN_MS=6000L, REPAIR_MS=3000L, MAX_SAMPLE_GAP_MS=2000L;
    enum Phase { ENROLLMENT, ACTIVE, INTERMISSION, CLEARED, FAILED }
    enum Observation { NONE, CHARGING, CHARGE_CANCELLED, CORE_HIT, REPAIRING, REPAIR_CANCELLED, REPAIRED, FAILED }
    record Repair(UUID actor,long started,long completed,int before,int after) {}
    record Settlement(Map<UUID,Integer> points,Repair repair) {
        Settlement { points=Map.copyOf(points); }
    }
    private final DefensePlan.Plan plan;
    private final Set<UUID> members;
    private final long openedAt,deadline;
    private Phase phase=Phase.ENROLLMENT;
    private long lastNow, nextWaveAt, nextChargeAt;
    private int wave, integrity=MAX_INTEGRITY, charges;
    private final Set<UUID> alive=new LinkedHashSet<>(), seen=new LinkedHashSet<>();
    private UUID breacher;
    private long chargeSince=-1, chargeObserved=-1;
    private UUID repairActor;
    private long repairStarted=-1, repairObserved=-1;
    private Repair repair;

    B1DefenseState(DefensePlan.Plan plan,Collection<UUID> roster,long openedAt) {
        this.plan=Objects.requireNonNull(plan);
        this.members=Set.copyOf(roster);
        if(plan.era()!=0||plan.players()!=members.size()||members.size()!=roster.size()
                ||!plan.equals(DefensePlan.of(0,members.size())))throw new IllegalArgumentException("not a frozen B1 era-I plan");
        if(openedAt<0||openedAt>Long.MAX_VALUE-DefensePlan.TTL_MS)throw new IllegalArgumentException("clock");
        this.openedAt=openedAt;this.lastNow=openedAt;this.deadline=openedAt+DefensePlan.TTL_MS;
        this.nextWaveAt=openedAt+DefensePlan.JOIN_MS;
    }
    DefensePlan.Plan plan(){return plan;}
    Set<UUID> members(){return members;}
    long openedAt(){return openedAt;}
    long deadline(){return deadline;}
    long nextWaveAt(){return nextWaveAt;}
    int wave(){return wave;}
    int integrity(){return integrity;}
    int charges(){return charges;}
    Phase phase(){return phase;}
    Set<UUID> alive(){return Set.copyOf(alive);}
    Set<UUID> seen(){return Set.copyOf(seen);}
    Optional<UUID> breacher(){return Optional.ofNullable(breacher);}
    Optional<Repair> repair(){return Optional.ofNullable(repair);}
    boolean terminal(){return phase==Phase.CLEARED||phase==Phase.FAILED;}
    private boolean advance(long now){
        if(now<lastNow||terminal())return false;
        lastNow=now;
        if(now>=deadline){fail();return false;}
        return true;
    }
    void tick(long now){advance(now);}
    /** Called only after a matching lease and exact legal scene spawn have been authenticated. */
    boolean startWave(long now,Collection<UUID> mobIds,UUID newBreacher){
        if(!advance(now)||(phase!=Phase.ENROLLMENT&&phase!=Phase.INTERMISSION)||now<nextWaveAt
                ||wave>=plan.waves()||!alive.isEmpty()||mobIds==null||mobIds.size()!=plan.perWave()
                ||mobIds.stream().anyMatch(Objects::isNull)||newBreacher==null||!mobIds.contains(newBreacher))return false;
        var unique=new LinkedHashSet<>(mobIds);
        if(unique.size()!=mobIds.size()||unique.stream().anyMatch(seen::contains))return false;
        alive.addAll(unique);seen.addAll(unique);breacher=newBreacher;wave++;charges=0;
        resetCharge();nextChargeAt=now;phase=Phase.ACTIVE;return true;
    }
    /** Never interprets an invalid/missing death as a kill; native scene must check actual player proof. */
    boolean verifiedKill(long now,UUID mob){
        if(!advance(now)||phase!=Phase.ACTIVE||!alive.remove(mob))return false;
        if(Objects.equals(mob,breacher)){resetCharge();breacher=null;}
        if(alive.isEmpty()){
            resetCharge();breacher=null;
            if(wave==plan.waves()){phase=Phase.CLEARED;cancelRepair();}
            else{phase=Phase.INTERMISSION;nextWaveAt=now+DefensePlan.NEXT_WAVE_MS;}
        }
        return true;
    }
    /** Only the designated own breacher may hurt the virtual core. A continuous observed 3-second
     * charge is required; an unloaded/invalid observation fails closed instead of guessing. */
    Observation observeBreacher(long now,UUID mob,boolean coreObservable,boolean insideCore){
        if(!advance(now))return phase==Phase.FAILED?Observation.FAILED:Observation.NONE;
        if(phase!=Phase.ACTIVE||!Objects.equals(mob,breacher)||!alive.contains(mob))return Observation.NONE;
        if(!coreObservable){fail();return Observation.FAILED;}
        if(charges>=MAX_CHARGES_PER_BREACHER||now<nextChargeAt||!insideCore){
            boolean charging=chargeSince>=0;resetCharge();return charging?Observation.CHARGE_CANCELLED:Observation.NONE;
        }
        if(chargeSince<0||now-chargeObserved>MAX_SAMPLE_GAP_MS){chargeSince=now;chargeObserved=now;return Observation.CHARGING;}
        chargeObserved=now;
        if(now-chargeSince<CHARGE_MS)return Observation.CHARGING;
        resetCharge();charges++;integrity--;nextChargeAt=now+ATTACK_COOLDOWN_MS;
        if(integrity<=0){fail();return Observation.FAILED;}
        return Observation.CORE_HIT;
    }
    private void resetCharge(){chargeSince=-1;chargeObserved=-1;}
    /** Repair is optional. Starting on an undamaged core, repeating, or activating remotely is rejected. */
    boolean beginRepair(long now,UUID actor,boolean localAndEligible){
        if(!advance(now)||(phase!=Phase.ACTIVE&&phase!=Phase.INTERMISSION)||integrity==MAX_INTEGRITY
                ||repair!=null||repairActor!=null||actor==null||!members.contains(actor)||!localAndEligible)return false;
        repairActor=actor;repairStarted=repairObserved=now;return true;
    }
    /** Called every common tick for the exact actor; damage listener also calls interruption immediately. */
    Observation observeRepair(long now,UUID actor,boolean localAndEligible,boolean interrupted){
        if(!advance(now))return phase==Phase.FAILED?Observation.FAILED:Observation.NONE;
        if(repairActor==null||!repairActor.equals(actor))return Observation.NONE;
        if(!localAndEligible||interrupted||now-repairObserved>MAX_SAMPLE_GAP_MS){
            cancelRepair();return Observation.REPAIR_CANCELLED;
        }
        repairObserved=now;
        if(now-repairStarted<REPAIR_MS)return Observation.REPAIRING;
        int before=integrity;integrity=Math.min(MAX_INTEGRITY,integrity+1);
        repair=new Repair(actor,repairStarted,now,before,integrity);cancelRepair();return Observation.REPAIRED;
    }
    void interruptRepair(UUID actor){if(Objects.equals(actor,repairActor))cancelRepair();}
    Optional<UUID> repairing(){return Optional.ofNullable(repairActor);}
    private void cancelRepair(){repairActor=null;repairStarted=repairObserved=-1;}
    void fail(){
        if(terminal())return;
        phase=Phase.FAILED;resetCharge();cancelRepair();alive.clear();breacher=null;
    }
    /**
     * Deterministic, immutable settlement: exactly 1000 shared units. A single completed repair
     * may receive 50 of them; the real all-wave 70/30 combat map receives the remaining 950.
     * No second reward grant and no repair-only personal threshold (existing 100-point policy).
     * Caller must atomically persist this proof under the one event/cycle identifier.
     */
    Settlement settle(Map<UUID,Integer> combatPoints){
        if(phase!=Phase.CLEARED||integrity<=0||combatPoints==null||combatPoints.isEmpty()
                ||combatPoints.entrySet().stream().anyMatch(e->e.getKey()==null||!members.contains(e.getKey())
                        ||e.getValue()==null||e.getValue()<=0||e.getValue()>SCORE)
                ||combatPoints.values().stream().mapToLong(Integer::longValue).sum()!=SCORE)
            throw new IllegalArgumentException("missing real combat settlement");
        if(repair==null)return new Settlement(combatPoints,null);
        var out=new TreeMap<UUID,Integer>();var fractions=new TreeMap<UUID,Integer>();int remaining=SCORE-REPAIR_SHARE;
        for(var e:combatPoints.entrySet()){
            int numerator=e.getValue()*(SCORE-REPAIR_SHARE);
            int points=numerator/SCORE;
            out.put(e.getKey(),points);fractions.put(e.getKey(),numerator%SCORE);remaining-=points;
        }
        var order=new ArrayList<>(out.keySet());
        order.sort(Comparator.comparingInt((UUID id)->fractions.get(id)).reversed().thenComparing(Comparator.naturalOrder()));
        if(remaining<0||remaining>order.size())throw new IllegalStateException("score conservation");
        for(int i=0;i<remaining;i++)out.merge(order.get(i),1,Integer::sum);
        out.merge(repair.actor(),REPAIR_SHARE,Integer::sum);out.values().removeIf(n->n==0);
        if(out.values().stream().mapToInt(Integer::intValue).sum()!=SCORE)throw new IllegalStateException("score conservation");
        return new Settlement(out,repair);
    }
}

