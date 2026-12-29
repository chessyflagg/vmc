package io.wasteland.progression;
import java.nio.file.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.math.*;
import java.util.*;
import java.util.function.Predicate;

public final class P2AAllocationTest {
 static int n=0;
 static void ok(boolean b,String s){n++;if(!b)throw new AssertionError(s);}
 static void reject(Runnable r,String s){try{r.run();}catch(IllegalArgumentException e){n++;return;}throw new AssertionError("accepted invalid: "+s);}
 static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
 static P2APlan load(String[] a,Predicate<String> f){try{return P2APlan.read(new ByteArrayInputStream(bytes(a[0])),new ByteArrayInputStream(bytes(a[1])),new ByteArrayInputStream(bytes(a[2])),new ByteArrayInputStream(bytes(a[3])),f);}catch(IOException e){throw new RuntimeException(e);}}
 static UUID id(int i){return new UUID(1,i);}
 static Map<UUID,Integer> m(int... pairs){var a=new LinkedHashMap<UUID,Integer>();for(int i=0;i<pairs.length;i+=2)a.put(id(pairs[i]),pairs[i+1]);return a;}
 static Map<String,Map<UUID,Integer>> chapter1(){var c=new LinkedHashMap<String,Map<UUID,Integer>>();c.put("c1_wood",m(1,37,2,179,5,40));c.put("c1_stone",m(1,384));c.put("c1_coal",m(1,64));c.put("c1_torch",m(1,80,4,16));c.put("c1_camp",m(3,1));return c;}
 static void conservation(P2AAllocation.Settlement s){
  var expected=s.poolTotals();var actual=new HashMap<String,Integer>();int fallback=0;
  for(var p:s.players()){for(var kv:p.poolMaterials().entrySet())actual.merge(kv.getKey(),kv.getValue(),Integer::sum);fallback+=p.fallbackBread();ok(p.materials().values().stream().allMatch(q->q>0),"positive materials");ok(p.choiceOptions().size()==(p.tier()==ChoiceTier.NONE?0:3),"choice size");}
  ok(actual.equals(expected),"pool conservation");ok(fallback==s.fallbackCount()&&fallback<=100,"bounded fallback");
 }
 public static void main(String[] args)throws Exception {
  Path d=Path.of(args[0]);String[] a={Files.readString(d.resolve("campaign-sanitized.tsv")),Files.readString(d.resolve("p2a-weights.tsv")),Files.readString(d.resolve("p2a-pools.tsv")),Files.readString(d.resolve("p2a-choices.tsv"))};
  P2APlan p=load(a,null);ok(p.chapters().size()==16&&p.goalCount()==85,"coverage");
  for(var c:p.chapters())ok(c.goals().stream().mapToInt(P2APlan.Goal::weightPct).sum()==100,"chapter weights "+c.number());
  var s=P2AAllocation.settle(p,1,chapter1());
  String[] exact={"66.8359375","20.9765625","5","2.5","4.6875"};
  for(int i=1;i<=5;i++)ok(s.player(id(i)).score().compareTo(new BigDecimal(exact[i-1]))==0,"exact score "+i);
  ok(s.player(id(1)).tier()==ChoiceTier.MAJOR&&s.player(id(2)).tier()==ChoiceTier.STANDARD&&s.player(id(3)).tier()==ChoiceTier.NONE,"tiers");
  conservation(s);for(var r:s.players())System.out.println("sample "+r.player()+" score="+r.score()+" "+r.materials()+" "+r.tier());
  var swap=new LinkedHashMap<String,Map<UUID,Integer>>();var c1=chapter1();var rev=new ArrayList<>(c1.keySet());Collections.reverse(rev);
  for(var k:rev){var mm=new ArrayList<>(c1.get(k).entrySet());Collections.reverse(mm);var d1=new LinkedHashMap<UUID,Integer>();mm.forEach(x->d1.put(x.getKey(),x.getValue()));swap.put(k,d1);}
  ok(s.snapshotSha256().equals(P2AAllocation.settle(p,1,swap).snapshotSha256()),"order independent");
  ok(ChoiceTier.classify(BigInteger.valueOf(10),BigInteger.ONE)==ChoiceTier.STANDARD,"10");
  ok(ChoiceTier.classify(BigInteger.valueOf(9999999),BigInteger.valueOf(1000000))==ChoiceTier.NONE,"just below10");
  ok(ChoiceTier.classify(BigInteger.valueOf(35),BigInteger.ONE)==ChoiceTier.MAJOR,"35");
  ok(ChoiceTier.classify(BigInteger.valueOf(34999999),BigInteger.valueOf(1000000))==ChoiceTier.STANDARD,"just below35");
  var random=new Random(20261226);
  for(int k=0;k<128;k++){var chapter=p.chapter(k%16+1);int players=1+(k%4==0?0:k%4==1?4:k%4==2?9:99);var cm=new LinkedHashMap<String,Map<UUID,Integer>>();for(var g:chapter.goals()){var arr=new int[players];for(int z=0;z<g.target();z++)arr[random.nextInt(players)]++;var gs=new HashMap<UUID,Integer>();for(int z=0;z<players;z++)if(arr[z]>0)gs.put(id(z+1),arr[z]);cm.put(g.id(),gs);}
  var q=P2AAllocation.settle(p,chapter.number(),cm);conservation(q);ok(q.snapshotSha256().equals(P2AAllocation.settle(p,chapter.number(),cm).snapshotSha256()),"stable random");}
  var bad=chapter1();bad.remove("c1_coal");reject(()->P2AAllocation.settle(p,1,bad),"missing");
  var over=chapter1();over.put("c1_coal",m(1,65));reject(()->P2AAllocation.settle(p,1,over),"over");
  var under=chapter1();under.put("c1_coal",m(1,63));reject(()->P2AAllocation.settle(p,1,under),"under");
  var zero=chapter1();zero.put("c1_coal",m(1,64,2,0));reject(()->P2AAllocation.settle(p,1,zero),"zero");
  var extra=chapter1();extra.put("c2_bread",m(1,64));reject(()->P2AAllocation.settle(p,1,extra),"extra");
  String[] b=a.clone();b[1]=b[1].replace("c1_wood\t1\tdonate\t256\t30","c1_wood\t1\tdonate\t256\t29");reject(()->load(b,null),"weight sum");
  String[] d1=a.clone();d1[1]=d1[1].replace("c1_wood\t1\tdonate\t256","c1_wood\t1\tdonate\t255");reject(()->load(d1,null),"target mismatch");
  String[] d2=a.clone();d2[2]+="1\tIRON_INGOT\t1\n";reject(()->load(d2,null),"dup material");
  String[] d3=a.clone();d3[3]=d3[3].replaceFirst("STANDARD\tengineering","STANDARD\tbogus");reject(()->load(d3,null),"choice");
  reject(()->load(a,x->!x.equals("IRON_INGOT")),"external predicate");
  String[] real=a.clone();real[0]=real[0].replace("SURVEY_LOCATION","544,-5,-1168,32");ok(load(real,null).goalCount()==85,"signed visit coords");
  String[] wrongEra=a.clone();wrongEra[0]=wrongEra[0].replace("C|1|1|","C|1|5|");reject(()->load(wrongEra,null),"era type");
  String[] wrongKind=a.clone();wrongKind[0]=wrongKind[0].replace("|donate|_PLANKS","|unknown|_PLANKS");wrongKind[1]=wrongKind[1].replace("c1_wood\t1\tdonate","c1_wood\t1\tunknown");reject(()->load(wrongKind,null),"unknown kind");
  try{s.player(id(1)).materials().put("BREAD",999);throw new AssertionError("mutable result");}catch(UnsupportedOperationException e){n++;}
  try{p.chapter(1).pool().clear();throw new AssertionError("mutable plan");}catch(UnsupportedOperationException e){n++;}
  System.out.println("P2A_REVIEW_OK assertions="+n+" hash="+p.rulesHash()+" goals="+p.goalCount()+" materials="+p.referencedMaterials().size());
 }
}