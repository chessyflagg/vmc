package io.wasteland.progression;
import java.math.BigInteger;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/** Pure allocator for a completed immutable activity snapshot; never touches receipt or player state. */
final class EventRewardPool {
    static final int MAX_GOALS=16, MAX_PLAYERS=512, MAX_MATERIALS=16, MAX_UNITS=512;
    enum Tier { BASE, STANDARD, DISTINGUISHED }
    record GoalShare(String id,int target,Map<UUID,Integer> contributions){
        GoalShare{if(id==null||!id.matches("[A-Za-z0-9_-]{1,128}")||target<1||target>4096||contributions==null)throw new IllegalArgumentException("goal");contributions=Map.copyOf(contributions);}
    }
    record Share(UUID player,BigInteger numerator,BigInteger denominator,Map<String,Integer> pool,int fallbackBread,Tier tier,int rank){
        Share{pool=Collections.unmodifiableMap(new TreeMap<>(pool));}
        BigDecimal score(){return new BigDecimal(numerator.multiply(BigInteger.valueOf(100))).divide(new BigDecimal(denominator),8,RoundingMode.HALF_EVEN);}
        Map<String,Integer> items(){TreeMap<String,Integer> m=new TreeMap<>(pool);if(fallbackBread>0)m.merge("BREAD",fallbackBread,Math::addExact);return Collections.unmodifiableMap(m);}
    }
    record Settlement(List<Share> shares,int fallbackCount){Settlement{shares=List.copyOf(shares);} Optional<Share> forPlayer(UUID id){return shares.stream().filter(s->s.player().equals(id)).findFirst();}}
    private record Portion(UUID id,int floor,BigInteger remainder){}
    private static final BigInteger HUNDRED=BigInteger.valueOf(100);
    private static BigInteger lcm(BigInteger a,BigInteger b){return a.divide(a.gcd(b)).multiply(b);}
    static Settlement allocate(List<GoalShare> goals,Map<String,Integer> materials){return allocate(goals,materials,Map.of());}
    static Settlement allocate(List<GoalShare> goals,Map<String,Integer> materials,Map<String,Integer> weights){
        if(goals==null||goals.isEmpty()||goals.size()>MAX_GOALS||materials==null||materials.isEmpty()||materials.size()>MAX_MATERIALS)throw new IllegalArgumentException("bounds");
        TreeMap<String,Integer> pool=new TreeMap<>();for(var e:materials.entrySet()){if(e.getKey()==null||!e.getKey().matches("[A-Z0-9_]{1,80}")||e.getValue()==null||e.getValue()<1||e.getValue()>MAX_UNITS)throw new IllegalArgumentException("pool material");pool.put(e.getKey(),e.getValue());}
        Set<String> ids=new HashSet<>();Set<UUID> players=new TreeSet<>();BigInteger d=BigInteger.ONE;
        for(var g:goals){if(!ids.add(g.id()))throw new IllegalArgumentException("duplicate goal");long n=0;for(var c:g.contributions().entrySet()){if(c.getValue()==null||c.getValue()<1||c.getValue()>g.target())throw new IllegalArgumentException("contribution");n+=c.getValue();players.add(c.getKey());if(players.size()>MAX_PLAYERS)throw new IllegalArgumentException("participant limit");}if(n!=g.target())throw new IllegalArgumentException("goal not complete or inconsistent");d=lcm(d,BigInteger.valueOf(g.target()));}
        if(players.isEmpty())throw new IllegalArgumentException("empty");
        boolean weighted=!weights.isEmpty();int weightTotal=goals.size();
        if(weighted){if(!weights.keySet().equals(ids)||weights.values().stream().anyMatch(w->w==null||w<1||w>100))throw new IllegalArgumentException("weights");weightTotal=weights.values().stream().mapToInt(Integer::intValue).sum();if(weightTotal!=100)throw new IllegalArgumentException("weight total");}
        BigInteger denominator=d.multiply(BigInteger.valueOf(weightTotal));
        Map<UUID,BigInteger> scores=new TreeMap<>();for(UUID id:players)scores.put(id,BigInteger.ZERO);
        for(var g:goals){BigInteger unit=d.divide(BigInteger.valueOf(g.target())).multiply(BigInteger.valueOf(weighted?weights.get(g.id()):1));for(var c:g.contributions().entrySet())scores.merge(c.getKey(),unit.multiply(BigInteger.valueOf(c.getValue())),BigInteger::add);}
        if(!scores.values().stream().reduce(BigInteger.ZERO,BigInteger::add).equals(denominator))throw new IllegalStateException("score conservation");
        Map<UUID,TreeMap<String,Integer>> allocated=new TreeMap<>();for(UUID id:players)allocated.put(id,new TreeMap<>());
        for(var m:pool.entrySet()){
            List<Portion> portions=new ArrayList<>();int left=m.getValue();for(UUID id:players){BigInteger[] qr=scores.get(id).multiply(BigInteger.valueOf(m.getValue())).divideAndRemainder(denominator);int floor=qr[0].intValueExact();left-=floor;portions.add(new Portion(id,floor,qr[1]));}
            portions.sort(Comparator.comparing(Portion::remainder).reversed().thenComparing(Portion::id));if(left<0||left>portions.size())throw new IllegalStateException("allocation conservation");
            for(int i=0;i<portions.size();i++){Portion p=portions.get(i);int n=p.floor()+(i<left?1:0);if(n>0)allocated.get(p.id()).put(m.getKey(),n);}
        }
        List<UUID> order=new ArrayList<>(players);order.sort(Comparator.comparing((UUID i)->scores.get(i)).reversed().thenComparing(Comparator.naturalOrder()));List<Share> out=new ArrayList<>();int fallback=0,rank=0,index=0;BigInteger last=null;
        for(UUID id:order){BigInteger n=scores.get(id);index++;if(!n.equals(last))rank=index;last=n;BigInteger pct=n.multiply(HUNDRED);Tier tier=pct.compareTo(denominator.multiply(BigInteger.valueOf(35)))>=0?Tier.DISTINGUISHED:pct.compareTo(denominator.multiply(BigInteger.TEN))>=0?Tier.STANDARD:Tier.BASE;int extra=allocated.get(id).isEmpty()&&pct.compareTo(denominator)>=0?1:0;fallback+=extra;out.add(new Share(id,n,denominator,allocated.get(id),extra,tier,rank));}
        if(fallback>100)throw new IllegalStateException("fallback budget");return new Settlement(out,fallback);
    }
}