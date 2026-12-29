package io.wasteland.progression.season;
import java.util.*;
import java.nio.file.*;
import com.google.gson.*;
import static io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
public final class P4ScarcityBoostTest{
 static void ck(boolean b,String m){if(!b)throw new AssertionError(m);}
 static Map<UUID,RationalScore> scores(String... ss){var m=new TreeMap<UUID,RationalScore>();for(int i=0;i<ss.length;i++)m.put(new UUID(0,i+1),RationalScore.parse(ss[i]));return m;}
 static Map<String,Integer> pool(P4WorldRewardPolicy p,int ch,String key){var m=new TreeMap<String,Integer>();JsonParser.parseString(p.chapterJson(ch)).getAsJsonObject().getAsJsonObject(key).entrySet().forEach(e->m.put(e.getKey(),e.getValue().getAsInt()));return m;}
 static Map<String,Integer> totals(P4WorldRewardPolicy.ChapterPlan p){var m=new TreeMap<String,Integer>();p.players().values().forEach(x->x.automatic().forEach((k,v)->m.merge(k,v,Integer::sum)));return m;}
 static final Set<String> KEYS=Set.of("STRING","BONE","GUNPOWDER","SPIDER_EYE","ARROW");
 public static void main(String[] args)throws Exception{
 var b=P4WorldRewardPolicy.load();var r=P4WorldRewardPolicy.loadRevision();var prev=P4WorldRewardPolicy.parse(Files.readAllBytes(Path.of(args[0])),"8ba734900f2b073eca332cddceffabe0b4fb000bbbc78b63899ef43df68d62cb");
 r.verifyRevisionOf(b);for(int c=1;c<=3;c++)ck(b.chapterJson(c).equals(r.chapterJson(c)),"C1-3 freeze");
 var scenarios=List.of(scores("100/1"),scores("60/1","40/1"),scores("40/1","35/1","25/1"),scores("25/1","25/1","25/1","25/1"),scores("40/1","35/1","20/1","3/1","2/1"),scores(Collections.nCopies(10,"10/1").toArray(String[]::new)),scores(Collections.nCopies(20,"5/1").toArray(String[]::new)));
 var totals=new TreeMap<String,Integer>();int maxSlots=0;
 for(int ch=4;ch<=16;ch++){
  ck(pool(prev,ch,"legacyShared").equals(pool(r,ch,"legacyShared")),"legacy pool changed");
  var a=pool(prev,ch,"shared");var z=pool(r,ch,"shared");var all=new TreeSet<String>(a.keySet());all.addAll(z.keySet());var delta=new TreeMap<String,Integer>();
  for(var k:all){int diff=z.getOrDefault(k,0)-a.getOrDefault(k,0);ck(diff>=0&& (diff==0||KEYS.contains(k)),"scope");if(diff>0){delta.put(k,diff);totals.merge(k,diff,Integer::sum);}}
  JsonObject j=JsonParser.parseString(prev.chapterJson(ch)).getAsJsonObject(),j2=JsonParser.parseString(r.chapterJson(ch)).getAsJsonObject();j2.add("shared",j.get("shared"));ck(j.equals(j2),"non-shared drift");
  for(var s:scenarios){
   var p=prev.plan(ch,s,Set.of(),false);var n=r.plan(ch,s,Set.of(),false);var pa=totals(p);var na=totals(n);
   var ks=new TreeSet<String>(pa.keySet());ks.addAll(na.keySet());ks.addAll(delta.keySet());for(String k:ks)ck(na.getOrDefault(k,0)-pa.getOrDefault(k,0)==delta.getOrDefault(k,0),"shared sum "+ch+"/"+k);
   ck(prev.plan(ch,s,Set.of(),true).equals(r.plan(ch,s,Set.of(),true)),"historic old receipts unchanged");
   ck(p.players().keySet().equals(n.players().keySet())||n.players().keySet().containsAll(p.players().keySet()),"low-score added only");
   for(var e:n.players().entrySet()){var x=p.players().get(e.getKey());var y=e.getValue();if(x!=null){ck(x.coupons().equals(y.coupons())&&x.rankChoices().equals(y.rankChoices())&&x.tierChoices().equals(y.tierChoices()),"nonshared rewards");}int slots=y.automatic().entrySet().stream().filter(it->!it.getKey().endsWith("COUPON")).mapToInt(it->(it.getValue()+63)/64).sum();maxSlots=Math.max(maxSlots,slots);}
  }
 }
 ck(totals.equals(Map.of("STRING",288,"BONE",104,"GUNPOWDER",84,"SPIDER_EYE",48,"ARROW",120)),"totals");
 System.out.println("P4_SCARCITY_BOOST_PASS 13 chapters x 7 scenarios; exact additional conservation, old legacy/historic unchanged, nonshared unchanged, ceil64 slot lower bound="+maxSlots);
 }
}

