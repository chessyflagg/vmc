package io.wasteland.progression;
import java.util.*;
import java.time.*;
import me.pikamug.quests.player.Quester;

/** Each original native daily slot has one alternate route. Native quest progress and payout remain authoritative. */
final class DailyChoicePolicy {
    static final Map<String,String> ALTERNATIVES=load();
    static final Map<String,String> FAMILIES=families();
    private static Map<String,String> load(){
        Properties p=new Properties();
        try(var in=DailyChoicePolicy.class.getResourceAsStream("/daily-choice.properties")){
            if(in==null)throw new IllegalStateException("daily choice policy missing");
            p.load(in);
        }catch(java.io.IOException ex){throw new IllegalStateException(ex);}
        Map<String,String> m=new TreeMap<>();
        for(String id:p.stringPropertyNames()){
            String template=p.getProperty(id);
            if(!id.matches("daily_[1-7]_[a-z]+")||!template.matches("daily_[1-7]_[a-z]+")||id.substring(8).equals(template.substring(8)))throw new IllegalStateException("invalid daily choice");
            m.put(id,id+"_alt_"+template.substring(8));
        }
        if(m.size()!=21||new HashSet<>(m.values()).size()!=21)throw new IllegalStateException("invalid daily choice count");
        return Map.copyOf(m);
    }
    private static Map<String,String> families(){
        Map<String,String> m=new HashMap<>();
        ALTERNATIVES.forEach((base,alt)->{m.put(base,base);m.put(alt,base);});
        return Map.copyOf(m);
    }
    static String family(String id){return id==null?null:FAMILIES.get(id);}
    static boolean alternate(String id){String f=family(id);return f!=null&&!f.equals(id);}
    static boolean catalogReady(Collection<String> ids){return ids.containsAll(FAMILIES.keySet());}
    static String block(String id,Collection<String> active,Map<String,Long> completed,long dayStart){
        String f=family(id);if(f==null)return "";
        if(active.stream().anyMatch(x->f.equals(family(x))&&!id.equals(x)))return "同组另一条委托正在进行，不能同时接取。";
        if(completed.entrySet().stream().anyMatch(e->f.equals(family(e.getKey()))&&e.getValue()!=null&&e.getValue()>=dayStart))return "今天这组委托已结算，请选择其他组。";
        return "";
    }
    static String block(Quester q,String id,long now){
        String f=family(id);if(f==null)return "";
        long midnight=Instant.ofEpochMilli(now).atZone(Expansion.ZONE).toLocalDate().atStartOfDay(Expansion.ZONE).toInstant().toEpochMilli();
        var active=q.getCurrentQuests().keySet().stream().filter(Objects::nonNull).map(x->x.getId()).toList();
        Map<String,Long> done=new HashMap<>();
        q.getCompletedTimes().forEach((quest,time)->{if(quest!=null&&time!=null)done.merge(quest.getId(),time,Math::max);});
        String why=block(id,active,done,midnight);
        if(!why.isBlank())return why;
        for(var quest:q.getCompletedQuests())if(quest!=null&&f.equals(family(quest.getId()))&&!id.equals(quest.getId())&&quest.getPlanner().hasCooldown()&&q.getRemainingCooldown(quest)>0)
            return "同组委托仍在冷却。";
        return "";
    }
}
