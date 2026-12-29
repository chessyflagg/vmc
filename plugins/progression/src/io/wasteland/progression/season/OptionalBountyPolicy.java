package io.wasteland.progression.season;

import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;

/** Additive optional bounties; v1 immutable across future revisions. No main-score changes. */
public final class OptionalBountyPolicy {
    public record Spec(int chapter,String goal,String title,int target,String teamGoal,Map<String,Integer> items,int routeCoupons){}
    public record Goods(Map<String,Integer> items,long routeCoupons){}
    private static final List<Spec> SPECS=load();
    private static List<Spec> load(){
        try(var stream=OptionalBountyPolicy.class.getResourceAsStream("/optional-bounties-v1.json")){
            if(stream==null)throw new IllegalStateException("missing optional bounty v1");
            var root=JsonParser.parseReader(new InputStreamReader(stream,StandardCharsets.UTF_8)).getAsJsonObject();
            if(!"p3-optional-bounties-v1".equals(root.get("schema").getAsString())||root.get("startChapter").getAsInt()!=3)throw new IllegalStateException("optional bounty schema");
            List<Spec> list=new ArrayList<>();
            for(var e:root.getAsJsonArray("bounties")){
                var v=e.getAsJsonObject();int ch=v.get("chapter").getAsInt(),n=v.get("target").getAsInt();String goal=v.get("goal").getAsString(),team=v.get("teamGoal").getAsString();
                int route=v.get("routeCoupons").getAsInt();
                Map<String,Integer> goods=new TreeMap<>();
                v.getAsJsonObject("items").entrySet().forEach(x->{int q=x.getValue().getAsInt();if(!x.getKey().matches("[A-Z0-9_]{2,64}")||q<1||q>128)throw new IllegalStateException("bounty item");goods.put(x.getKey(),q);});
                if(ch!=list.size()+3||n<1||n>4||route<1||route>16||goods.isEmpty()||!goal.matches("c"+ch+"_[a-z0-9_]+")||(!team.isEmpty()&&!team.matches("c"+ch+"_[a-z0-9_]+")))throw new IllegalStateException("bounty row");
                list.add(new Spec(ch,goal,v.get("title").getAsString(),n,team,Map.copyOf(goods),route));
            }
            if(list.size()!=14)throw new IllegalStateException("bounty row count");return List.copyOf(list);
        }catch(IOException|RuntimeException ex){throw new IllegalStateException("optional reward table invalid",ex);}
    }
    public static List<Spec> specs(){return SPECS;}
    static String hash(){
        try(var in=OptionalBountyPolicy.class.getResourceAsStream("/optional-bounties-v1.json")){
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(in.readAllBytes()));
        }catch(Exception ex){throw new IllegalStateException("optional bounty hash",ex);}
    }
    public static Optional<Spec> spec(int ch){return ch>=3&&ch<=16?Optional.of(SPECS.get(ch-3)):Optional.empty();}
    /** Validate against real frozen gameplay, never infer eligibility from a menu or score. */
    static boolean binds(Spec spec,FrozenChapterRules rules){
        if(rules.chapterId()!=spec.chapter())return false;
        GoalSpec goal=rules.goals().stream().filter(g->g.goalId().equals(spec.goal())).findFirst().orElse(null);
        if(goal==null||goal.mandatory()||goal.weightPct()!=0||goal.target()!=spec.target())return false;
        return spec.teamGoal().isEmpty()||rules.goals().stream().anyMatch(g->g.goalId().equals(spec.teamGoal())&&g.mandatory()&&g.target()==1);
    }
    /** Normal goals: per verified unit. Defense: one bounded pool with exact largest remainder. */
    static Map<UUID,Goods> allocate(Spec spec,Map<UUID,Integer> optional,Map<UUID,Integer> team){
        int total=optional.values().stream().mapToInt(Integer::intValue).sum();
        if(total<=0)return Map.of();
        if(total>spec.target()||optional.values().stream().anyMatch(n->n<=0))throw new IllegalArgumentException("invalid optional contribution");
        Map<UUID,Goods> out=new HashMap<>();
        if(spec.teamGoal().isEmpty()){
            optional.forEach((id,n)->{Map<String,Integer> items=new TreeMap<>();spec.items().forEach((k,q)->items.put(k,Math.multiplyExact(q,n)));out.put(id,new Goods(Map.copyOf(items),Math.multiplyExact(spec.routeCoupons(),n)));});
        }else{
            if(total!=spec.target()||team.isEmpty()||team.values().stream().anyMatch(n->n<=0)||!team.keySet().containsAll(optional.keySet()))return Map.of();
            Map<UUID,Map<String,Integer>> items=new HashMap<>();for(var id:team.keySet())items.put(id,new TreeMap<>());
            spec.items().forEach((k,q)->{
                int guarantee=k.equals(ApprovedRewardRevision.RESEARCH_BOTTLE)&&q>=team.size()?1:0;
                share(team,q-guarantee*team.size()).forEach((id,n)->{if(n+guarantee>0)items.get(id).put(k,n+guarantee);});
            });
            var routes=share(team,spec.routeCoupons());for(var id:team.keySet())if(!items.get(id).isEmpty())out.put(id,new Goods(Map.copyOf(items.get(id)),routes.getOrDefault(id,0)));
        }
        return Map.copyOf(out);
    }
    static Map<UUID,Integer> share(Map<UUID,Integer> weights,int amount){
        long total=weights.values().stream().mapToLong(Integer::longValue).sum();if(total<=0)throw new IllegalArgumentException("invalid weights");
        Map<UUID,Integer> n=new HashMap<>();Map<UUID,Long> remainder=new HashMap<>();int used=0;
        for(var e:weights.entrySet()){long numerator=Math.multiplyExact((long)e.getValue(),amount);int floor=(int)(numerator/total);n.put(e.getKey(),floor);remainder.put(e.getKey(),numerator%total);used+=floor;}
        List<UUID> sorted=new ArrayList<>(weights.keySet());sorted.sort(Comparator.comparing((UUID id)->remainder.get(id)).reversed().thenComparing(UUID::toString));
        for(int i=0;i<amount-used;i++)n.merge(sorted.get(i),1,Integer::sum);return Map.copyOf(n);
    }
}
