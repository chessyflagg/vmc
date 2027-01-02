package io.wasteland.progression.season;
import java.util.*;
import org.bukkit.Material;
import com.google.gson.JsonParser;
public final class ScarcityRewardRevisionTest {
 static void ck(boolean b,String m){if(!b)throw new AssertionError(m);}
 static void open(TreeMap<String,String>s,int n){s.put("chapter."+n+".state","OPEN");P4WorldRewardState.bindAtOpen(s,n);}
 public static void main(String[]args)throws Exception{
  var b=P4WorldRewardPolicy.load();var mid=P4WorldRewardPolicy.loadMidgameRevision();var n=P4WorldRewardPolicy.loadScarcityRevision();
  var s=new TreeMap<String,String>();for(int i=1;i<=3;i++)s.put("chapter."+i+".state","COMPLETED");
  P4WorldRewardState.activate(s,b,4,b.seasonId());
  P4WorldRewardState.activateRevision(s,P4WorldRewardPolicy.loadRevision(),4,b.seasonId());open(s,4);
  P4WorldRewardState.activateRevision(s,mid,5,b.seasonId());open(s,5);
  var old=new TreeMap<>(s);
  ck(P4WorldRewardState.activateRevision(s,n,6,b.seasonId())==6,"next unopened");
  P4WorldRewardState.validate(s,b.seasonId());
  for(int i=1;i<=5;i++)ck(P4WorldRewardState.policyForChapter(s,i).hash().equals(P4WorldRewardState.policyForChapter(old,i).hash()),"frozen "+i);
  for(int i=1;i<=16;i++){
   if(!Set.of(7,12,14).contains(i))ck(n.chapterJson(i).equals(mid.chapterJson(i)),"untouched chapter "+i);
   else {
    var a=JsonParser.parseString(mid.chapterJson(i)).getAsJsonObject();
    var c=JsonParser.parseString(n.chapterJson(i)).getAsJsonObject();
    var ar=a.remove("shared").getAsJsonObject();var cr=c.remove("shared").getAsJsonObject();
    ck(a.equals(c),"only shared pool "+i);
    for(var e:ar.entrySet())ck(cr.get(e.getKey()).getAsInt()>=e.getValue().getAsInt(),"no reduction");
   }
  }
  for(String k:List.of("GUNPOWDER","FEATHER","INK_SAC","HONEY_BOTTLE","FERMENTED_SPIDER_EYE","AMETHYST_SHARD","GHAST_TEAR","PRISMARINE_SHARD","PRISMARINE_CRYSTALS"))ck(Material.matchMaterial(k)!=null,"native material "+k);
  open(s,6);open(s,7);ck(P4WorldRewardState.policyForChapter(s,7).hash().equals(n.hash()),"new C7 bound");
  P4WorldRewardState.validate(CanonicalKV.decode("P4-SCARCITY|1",CanonicalKV.encode("P4-SCARCITY|1",s)),b.seasonId());
  System.out.println("SCARCITY_REWARD_REVISION_PASS: preserves existing chapter binds, validates new shared pool and serialization");
 }
}
