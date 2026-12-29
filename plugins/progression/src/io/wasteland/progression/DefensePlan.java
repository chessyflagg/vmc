package io.wasteland.progression;

import java.time.LocalDate;
import java.util.*;
/** One opt-in site operation per day; immutable bounded waves and reward pool. */
final class DefensePlan {
    static final int JOIN_LIMIT=4, SCORE_TOTAL=1000;
    static final long JOIN_MS=20_000L, TTL_MS=240_000L, RETRY_MS=15*60_000L, NEXT_WAVE_MS=8_000L;
    record Plan(int era,int players,int waves,int perWave,Map<String,Integer> pool){
        Plan{if(era<0||era>3||players<1||players>JOIN_LIMIT||waves<2||waves>4||perWave<2||perWave>6)throw new IllegalArgumentException("defense plan");pool=Map.copyOf(pool);}
        int total(){return waves*perWave;}
    }
    static Plan of(int era,int players){
        if(era<0||era>3||players<1||players>JOIN_LIMIT)throw new IllegalArgumentException("defense bounds");
        int waves=new int[]{2,3,3,4}[era], perWave=Math.min(6,2+era+Math.min(2,players-1));
        return new Plan(era,players,waves,perWave,Map.of("IRON_INGOT",8+era*6+players*2,"TORCH",16+era*8,"COOKED_BEEF",8+era*4,"EXPERIENCE_BOTTLE",4+era*3));
    }
    static String cycle(String region,LocalDate date){return ExpansionLedger.token("defense-"+ExpansionLedger.token(region)+"-"+date);}
    static boolean canStart(boolean available,boolean ready,boolean safe,boolean privateClaim,boolean mode,boolean quota,boolean local){
        return available&&ready&&safe&&!privateClaim&&mode&&quota&&local;
    }
    static final class Round {
        final Plan plan; final Set<UUID> players; final Set<UUID> alive=new HashSet<>();
        final Map<UUID,UUID> kills=new LinkedHashMap<>(); int wave; boolean aborted;
        final Map<UUID,Integer> damageUnits=new LinkedHashMap<>(), mobDamageUnits=new HashMap<>();
        void recordDamage(UUID mob,UUID player,double effectiveHp){
            if(aborted||!alive.contains(mob)||!players.contains(player)||!Double.isFinite(effectiveHp)||effectiveHp<=0)return;
            int remaining=io.wasteland.progression.season.SeasonDefenseReceipt.MAX_DAMAGE_PER_MOB-mobDamageUnits.getOrDefault(mob,0);
            int units=(int)Math.min(remaining,Math.max(1L,Math.round(effectiveHp*100)));
            if(units<=0)return;
            mobDamageUnits.merge(mob,units,Integer::sum);
            damageUnits.merge(player,units,Integer::sum);
        }
        Round(Plan p,Set<UUID> members){plan=Objects.requireNonNull(p);players=Set.copyOf(members);if(players.size()!=p.players)throw new IllegalArgumentException("membership");}
        boolean next(Collection<UUID> entities){
            if(aborted||!alive.isEmpty()||wave>=plan.waves||entities.size()!=plan.perWave||new HashSet<>(entities).size()!=entities.size()||entities.stream().anyMatch(u->u==null||kills.containsKey(u)))return false;
            alive.addAll(entities);wave++;return true;
        }
        boolean killed(UUID mob,UUID player){
            if(aborted||!alive.remove(mob))return false;
            if(!players.contains(player)){aborted=true;return false;}
            kills.put(mob,player);return true;
        }
        boolean complete(){return !aborted&&wave==plan.waves&&alive.isEmpty()&&kills.size()==plan.total();}
        // Durable deterministic 70% real HP damage + 30% kills, exactly 1000 units.
        Map<UUID,Integer> rewardPoints(){
            if(!complete()||damageUnits.isEmpty())throw new IllegalArgumentException("defense contribution evidence");
            long totalDamage=damageUnits.values().stream().mapToLong(Integer::longValue).sum();
            if(totalDamage<=0||!players.containsAll(damageUnits.keySet()))throw new IllegalArgumentException("defense contribution bounds");
            Map<UUID,Integer> killCounts=new TreeMap<>();kills.values().forEach(p->killCounts.merge(p,1,Integer::sum));
            long denom=totalDamage*kills.size();Map<UUID,Long> remainder=new TreeMap<>();Map<UUID,Integer> points=new TreeMap<>();int left=SCORE_TOTAL;
            for(UUID p:players){
                long n=700L*damageUnits.getOrDefault(p,0)*kills.size()+300L*killCounts.getOrDefault(p,0)*totalDamage;
                if(n==0)continue;
                int base=(int)(n/denom);points.put(p,base);remainder.put(p,n%denom);left-=base;
            }
            List<UUID> ordered=new ArrayList<>(points.keySet());ordered.sort(Comparator.comparingLong((UUID p)->remainder.get(p)).reversed().thenComparing(Comparator.naturalOrder()));
            if(left<0||left>ordered.size())throw new IllegalArgumentException("defense contribution conservation");
            for(int i=0;i<left;i++)points.merge(ordered.get(i),1,Integer::sum);
            points.values().removeIf(v->v<=0);return Map.copyOf(points);
        }
    }
}

