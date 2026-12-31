package io.wasteland.progression;
import java.io.*;
import java.math.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.ToIntFunction;
/** Immutable per-cycle weights and bounded expiry compensation. Existing cycles without policy are unchanged. */
final class ActivityPolicy {
 static final String VERSION="activity-v1", V2="activity-v2", COMP="activity_compensation";
 private static final Properties TABLE=table(VERSION), TABLE_V2=table(V2);
 private static final Set<String> BASIC=Set.of("BREAD","COOKED_BEEF","BAKED_POTATO","TORCH","COAL","IRON_INGOT","COPPER_INGOT","STRING","BONE","ARROW","GUNPOWDER","GLASS_BOTTLE","REDSTONE","EXPERIENCE_BOTTLE","SPIDER_EYE","BONE_MEAL","LEATHER","LANTERN");
 private static Properties table(String version){Properties p=new Properties();try(var in=ActivityPolicy.class.getResourceAsStream("/"+version.replace("activity-","activity-policy-")+".properties")){if(in==null)throw new IllegalStateException("policy missing");p.load(in);}catch(IOException e){throw new IllegalStateException(e);}if(!version.equals(p.getProperty("policy")))throw new IllegalStateException("version");for(String key:p.stringPropertyNames())if(!key.equals("policy")&&parse(p.getProperty(key)).values().stream().mapToInt(Integer::intValue).sum()!=100)throw new IllegalStateException("invalid policy "+key);return p;}
 static Map<String,Integer> parse(String input){if(input==null||input.isBlank())throw new IllegalArgumentException("empty weights");Map<String,Integer> out=new TreeMap<>();for(String part:input.split(",",-1)){String[] f=part.split(":",-1);if(f.length!=2||!f[0].matches("[A-Za-z0-9_-]{1,128}"))throw new IllegalArgumentException("weight key");int n=Integer.parseInt(f[1]);if(n<1||n>100||out.putIfAbsent(f[0],n)!=null)throw new IllegalArgumentException("weight");}return Map.copyOf(out);}
 static String encode(Map<String,Integer> weights){return String.join(",",new TreeMap<>(weights).entrySet().stream().map(e->e.getKey()+":"+e.getValue()).toList());}
 static boolean active(ExpansionLedger.Cycle c){return VERSION.equals(c.policy())||V2.equals(c.policy());}
 static boolean synthetic(ExpansionLedger.Cycle c){return COMP.equals(c.category());}
 static String privateKey(ExpansionLedger.Cycle c,UUID owner){return "comp-v1-"+UUID.nameUUIDFromBytes((c.key()+"|"+owner).getBytes(StandardCharsets.UTF_8)).toString().replace("-","");}
 static Map<String,Integer> validate(List<ExpansionLedger.Goal> goals,String policy,Map<String,Integer> weights){if(policy.isEmpty()&&weights.isEmpty())return Map.of();if((!VERSION.equals(policy)&&!V2.equals(policy))||!weights.keySet().equals(goals.stream().map(ExpansionLedger.Goal::id).collect(java.util.stream.Collectors.toSet()))||weights.values().stream().anyMatch(n->n==null||n<1||n>100)||weights.values().stream().mapToInt(Integer::intValue).sum()!=100)throw new IllegalArgumentException("invalid frozen activity policy");if(V2.equals(policy)&&!SupplyInvestigationPolicy.validGoals(goals,weights))throw new IllegalArgumentException("invalid supply policy");if(VERSION.equals(policy)&&goals.stream().anyMatch(g->Set.of("action","combat").contains(g.type())))throw new IllegalArgumentException("action goals require v2");return Map.copyOf(weights);}
 static ExpansionLedger.Cycle freeze(ExpansionLedger.Cycle c,String template){
  boolean supply=SupplyInvestigationPolicy.TEMPLATE.equals(template);var raw=(supply?TABLE_V2:TABLE).getProperty(c.category()+"."+template);if(raw==null)return c;
  Map<String,Integer> configured=parse(raw);Map<String,Integer> actual=new LinkedHashMap<>();for(var g:c.goals()){String plain=g.id().startsWith("i2_")?g.id().substring(3):g.id();Integer n=configured.get(plain);if(n==null)throw new IllegalArgumentException("missing goal weight "+plain);actual.put(g.id(),n);}
  int total=actual.values().stream().mapToInt(Integer::intValue).sum();if(total!=100){Map<String,Integer> normalized=new LinkedHashMap<>();for(var e:actual.entrySet())normalized.put(e.getKey(),e.getValue()*100/total);int remain=100-normalized.values().stream().mapToInt(Integer::intValue).sum();Map<String,Integer> source=actual;var keys=new ArrayList<>(actual.keySet());keys.sort(Comparator.comparingInt((String k)->source.get(k)*100%total).reversed().thenComparing(k->k));for(int i=0;i<remain;i++)normalized.merge(keys.get(i),1,Integer::sum);actual=normalized;}
  return new ExpansionLedger.Cycle(c.key(),c.title(),c.category(),c.start(),c.end(),c.era(),c.reward(),c.amount(),c.goals(),c.bonusPool(),c.pack(),c.coupons(),c.display(),supply?V2:VERSION,actual);
 }
 static boolean qualified(ExpansionLedger.Cycle c,ToIntFunction<ExpansionLedger.Goal> count){if(V2.equals(c.policy()))return SupplyInvestigationPolicy.qualified(c,count);int visits=0,work=0;for(var g:c.goals()){int n=count.applyAsInt(g);if(n<=0)continue;switch(g.type()){case "donate"->{if(n>=Math.min(4,g.target()))return true;work+=n;}case "kill","harvest","boat"->{if(n>=Math.min(2,g.target()))return true;work+=n;}case "research"->{if(n>=g.target())return true;}case "visit","npc"->{if(n>=g.target()){visits++;if(c.category().equals("expedition")&&c.key().startsWith("exp-frozen-")&&g.id().equals("locate"))return true;}}default->{}}}return visits>=2||work>=4;}
 // Weight already represents fraction of the full activity, so floor(pool*20%*score/100) cannot exceed 20% summed over all players.
 static Map<String,Integer> compensation(ExpansionLedger.Cycle c,ToIntFunction<ExpansionLedger.Goal> count){
  if(!active(c))return Map.of();TreeMap<String,Integer> out=new TreeMap<>();BigDecimal score=BigDecimal.ZERO;int combat=0,visits=0,work=0;
  for(var g:c.goals()){int n=count.applyAsInt(g);if(n<0||n>g.target())throw new IllegalArgumentException("detail");if(n==0)continue;score=score.add(BigDecimal.valueOf((long)c.weights().get(g.id())*n).divide(BigDecimal.valueOf(g.target()),12,RoundingMode.DOWN));
   if(g.type().equals("donate")&&g.arg().matches("[A-Z0-9_]{1,80}")){int refund=Math.min(128,n/2);if(refund>0)out.merge(g.arg(),refund,(x,y)->Math.min(128,Math.addExact(x,y)));}
   if(g.type().equals("kill"))combat+=n;if(V2.equals(c.policy())&&g.type().equals("combat")&&n>=SupplyInvestigationPolicy.PERSONAL_MIN)combat+=2;if(Set.of("visit","research","npc","action").contains(g.type())&&n>=g.target())visits++;if(Set.of("harvest","boat").contains(g.type()))work+=n;
  }
  if(combat>=2||visits>=2||work>=2){for(var e:c.bonusPool().entrySet())if(BASIC.contains(e.getKey())){int q=BigDecimal.valueOf(e.getValue()).multiply(score).divide(BigDecimal.valueOf(500),0,RoundingMode.DOWN).intValueExact();if(q>0)out.merge(e.getKey(),q,(x,y)->Math.min(128,Math.addExact(x,y)));}if(out.isEmpty())out.put("BREAD",1);}
  return Map.copyOf(out);
 }
 static ExpansionLedger.Cycle compensationCycle(ExpansionLedger.Cycle c,UUID owner,Map<String,Integer> items){return new ExpansionLedger.Cycle(privateKey(c,owner),c.title()+" · 未完成补偿",COMP,c.start(),c.end(),c.era(),"BREAD",1,List.of(new ExpansionLedger.Goal("received","visit","13,72,12,10",1)),Map.of(),items,0L,"");}
}
