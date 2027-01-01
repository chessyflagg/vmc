package io.wasteland.progression.season;
import java.util.*;
import com.google.gson.JsonParser;
public final class MidgameRewardRevisionTest {
 static void ck(boolean b,String m){if(!b)throw new AssertionError(m);}
 static void open(TreeMap<String,String>s,int n){s.put("chapter."+n+".state","OPEN");P4WorldRewardState.bindAtOpen(s,n);}
 public static void main(String[]args)throws Exception{
  var b=P4WorldRewardPolicy.load();var v4=P4WorldRewardPolicy.loadRevision();var m=P4WorldRewardPolicy.loadMidgameRevision();
  var s=new TreeMap<String,String>();for(int n=1;n<=3;n++)s.put("chapter."+n+".state","COMPLETED");
  P4WorldRewardState.activate(s,b,4,b.seasonId());P4WorldRewardState.activateRevision(s,v4,4,b.seasonId());open(s,4);
  var old=new TreeMap<>(s);ck(P4WorldRewardState.activateRevision(s,m,5,b.seasonId())==5,"first unopened");
  P4WorldRewardState.validate(s,b.seasonId());ck(P4WorldRewardState.policyForChapter(s,4).hash().equals(v4.hash()),"C4 frozen");
  ck(P4WorldRewardState.policyForChapter(s,6).hash().equals(m.hash()),"C6 future");ck(s.get("p4w.revision."+v4.hash()+".bytes").equals(old.get("p4w.revision."+v4.hash()+".bytes")),"old revision stored");
  for(int n=1;n<=16;n++)if(n!=6)ck(v4.chapterJson(n).equals(m.chapterJson(n)),"other chapter "+n);
  var raw=JsonParser.parseString(m.chapterJson(6)).getAsJsonObject().getAsJsonObject("shared");
  ck(raw.get("HONEY_BOTTLE").getAsInt()==4&&raw.get("GLISTERING_MELON_SLICE").getAsInt()==6,"C6 items");
  open(s,5);open(s,6);ck(P4WorldRewardState.policyForChapter(s,6).hash().equals(m.hash()),"C6 bound");
  P4WorldRewardState.validate(CanonicalKV.decode("P4-MIDGAME|1",CanonicalKV.encode("P4-MIDGAME|1",s)),b.seasonId());
  System.out.println("MIDGAME_REWARD_REVISION_PASS");
 }
}
