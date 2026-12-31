package io.wasteland.progression;
import java.util.*;
/** Pure bounded evidence; fixed three mobs, score 70% effective HP + 30% actual kills. */
final class SupplyInvestigationRound {
    final Set<UUID> players;
    final Map<UUID,Integer> health=new LinkedHashMap<>(), dealt=new LinkedHashMap<>(), damage=new LinkedHashMap<>();
    final Map<UUID,UUID> kills=new LinkedHashMap<>();
    SupplyInvestigationRound(Set<UUID> members){players=Set.copyOf(members);if(players.isEmpty()||players.size()>4)throw new IllegalArgumentException("members");}
    boolean add(UUID mob,double maxHp){if(mob==null||!Double.isFinite(maxHp)||maxHp<=0||maxHp>40||health.size()>=SupplyInvestigationPolicy.MOB_COUNT)return false;return health.putIfAbsent(mob,(int)Math.round(maxHp*100))==null;}
    void hit(UUID mob,UUID player,double hp){
        if(!players.contains(player)||!health.containsKey(mob)||kills.containsKey(mob)||!Double.isFinite(hp)||hp<=0)return;
        int n=(int)Math.min(health.get(mob)-dealt.getOrDefault(mob,0),Math.max(1L,Math.round(hp*100)));
        if(n>0){dealt.merge(mob,n,Integer::sum);damage.merge(player,n,Integer::sum);}
    }
    boolean kill(UUID mob,UUID player){return players.contains(player)&&health.containsKey(mob)&&dealt.getOrDefault(mob,0)>0&&kills.putIfAbsent(mob,player)==null;}
    boolean complete(){return health.size()==SupplyInvestigationPolicy.MOB_COUNT&&kills.size()==health.size()&&!damage.isEmpty();}
    Map<UUID,Integer> points(){
        if(!complete())throw new IllegalStateException("incomplete");
        long total=damage.values().stream().mapToLong(Integer::longValue).sum();long den=total*kills.size();
        Map<UUID,Long> num=new TreeMap<>();for(UUID p:players){long kc=kills.values().stream().filter(p::equals).count();long n=700L*damage.getOrDefault(p,0)*kills.size()+300L*kc*total;if(n>0)num.put(p,n);}
        return allocate(num,den,SupplyInvestigationPolicy.SCORE);
    }
    Map<UUID,Integer> partialPoints(){
        if(health.size()!=SupplyInvestigationPolicy.MOB_COUNT||complete())return Map.of();
        long total=health.values().stream().mapToLong(Integer::longValue).sum(),den=total*SupplyInvestigationPolicy.MOB_COUNT;
        if(den<=0)return Map.of();
        Map<UUID,Long> num=new TreeMap<>();for(UUID p:players){long kc=kills.values().stream().filter(p::equals).count();long n=700L*damage.getOrDefault(p,0)*SupplyInvestigationPolicy.MOB_COUNT+300L*kc*total;if(n>0)num.put(p,n);}
        int target=(int)Math.min(999,num.values().stream().mapToLong(Long::longValue).sum()/den);return allocate(num,den,target);
    }
    private Map<UUID,Integer> allocate(Map<UUID,Long> num,long den,int target){
        Map<UUID,Integer> points=new TreeMap<>();int left=target;
        for(var e:num.entrySet()){int n=(int)(e.getValue()/den);points.put(e.getKey(),n);left-=n;}
        var order=new ArrayList<>(points.keySet());order.sort(Comparator.comparingLong((UUID p)->num.get(p)%den).reversed().thenComparing(Comparator.naturalOrder()));
        if(left<0||left>order.size())throw new IllegalStateException("score conservation");
        for(int i=0;i<left;i++)points.merge(order.get(i),1,Integer::sum);
        points.values().removeIf(n->n==0);return Map.copyOf(points);
    }
}
