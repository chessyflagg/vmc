package io.wasteland.progression;

import java.util.*;

/** One real boss then two real guard identities: 700 + 150 + 150 contribution units.
 * No virtual kills, no healing inflation, no rewards for an incomplete encounter. */
final class BossCombatRound extends SceneCombatRound {
    private UUID boss;
    private final Map<UUID,Map<UUID,Integer>> perMob=new LinkedHashMap<>();
    BossCombatRound(Set<UUID> members){super(members,3);}
    @Override boolean add(UUID mob,double maxHp){
        if(mob==null||!Double.isFinite(maxHp)||maxHp<=0||maxHp>(boss==null?120:40)
                ||health.size()>=expectedMobs||health.containsKey(mob))return false;
        int hp=(int)Math.round(maxHp*100);
        if(hp<1)return false;
        health.put(mob,hp);perMob.put(mob,new TreeMap<>());
        if(boss==null)boss=mob;
        return true;
    }
    UUID bossId(){return boss;}
    boolean guardsRegistered(){return health.size()==3;}
    int guardsAlive(){return (int)health.keySet().stream().filter(m->!m.equals(boss)&&!kills.containsKey(m)).count();}
    @Override void hit(UUID mob,UUID player,double hp){
        if(!players.contains(player)||!health.containsKey(mob)||kills.containsKey(mob)||!Double.isFinite(hp)||hp<=0)return;
        int n=(int)Math.min(health.get(mob)-dealt.getOrDefault(mob,0),Math.max(1L,Math.round(hp*100)));
        if(n<=0)return;
        dealt.merge(mob,n,Integer::sum);damage.merge(player,n,Integer::sum);
        perMob.get(mob).merge(player,n,Integer::sum);
    }
    @Override boolean kill(UUID mob,UUID player){
        return players.contains(player)&&health.containsKey(mob)&&dealt.getOrDefault(mob,0)>0
            &&kills.putIfAbsent(mob,player)==null;
    }
    @Override boolean complete(){
        return boss!=null&&guardsRegistered()&&kills.size()==health.size()&&!damage.isEmpty()
            &&health.keySet().stream().allMatch(m->dealt.getOrDefault(m,0)>0);
    }
    @Override Map<UUID,Integer> points(){
        if(!complete())throw new IllegalStateException("incomplete boss evidence");
        Map<UUID,Integer> out=new TreeMap<>();
        for(UUID mob:health.keySet()){
            int totalUnits=mob.equals(boss)?700:150;
            int hitUnits=totalUnits*70/100,killUnits=totalUnits-hitUnits;
            Map<UUID,Integer> contributions=perMob.get(mob);
            long total=contributions.values().stream().mapToLong(Integer::longValue).sum();
            if(total<=0||!players.contains(kills.get(mob)))throw new IllegalStateException("invalid boss evidence");
            int left=hitUnits;
            for(var e:contributions.entrySet()){
                int units=(int)(hitUnits*(long)e.getValue()/total);
                if(units>0)out.merge(e.getKey(),units,Integer::sum);
                left-=units;
            }
            List<UUID> order=new ArrayList<>(contributions.keySet());
            order.sort(Comparator.comparingLong((UUID p)->(hitUnits*(long)contributions.get(p))%total)
                .reversed().thenComparing(Comparator.naturalOrder()));
            if(left<0||left>order.size())throw new IllegalStateException("boss rounding");
            for(int i=0;i<left;i++)out.merge(order.get(i),1,Integer::sum);
            out.merge(kills.get(mob),killUnits,Integer::sum);
        }
        if(out.values().stream().mapToInt(Integer::intValue).sum()!=1000)throw new IllegalStateException("boss score conservation");
        return Map.copyOf(out);
    }
    @Override Map<UUID,Integer> partialPoints(){return Map.of();}
}
