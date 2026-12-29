package io.wasteland.progression.season;
import java.util.*;
import java.math.BigInteger;
import static io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
public final class P4WorldRewardPolicyTest {
  static void ck(boolean b,String m){if(!b)throw new AssertionError(m);}
  static RationalScore s(int n){return new RationalScore(BigInteger.valueOf(n),BigInteger.ONE);}
  static UUID u(int n){return new UUID(0,n);}
  public static void main(String[]a)throws Exception{
    var p=P4WorldRewardPolicy.load();
    ck(p.firstFullTierChapter()==4,"fresh profile first full tier; early chapters use historical branch");
    var scores=Map.of(u(1),s(45),u(2),s(35),u(3),s(20));
    for(int c=4;c<=16;c++){
      var q=p.plan(c,scores,Set.of(u(4)),false);
      ck(q.thresholds().equals(new P4WorldRewardPolicy.Threshold(10,20,30)),"threshold");
      ck(q.players().get(u(1)).tier()==30&&q.players().get(u(3)).tier()==20,"tier map");
      ck(q.players().get(u(1)).rankChoices().size()==3&&!q.players().get(u(1)).tierChoices().isEmpty(),"two choices");
      ck(q.players().get(u(4)).rank()==0&&!q.players().get(u(4)).memento(),"ordinary");
      ck(q.players().get(u(1)).coupons().get("TPA_COOLDOWN_COUPON")==18,"attached");
    }
    var r=p.plan(4,scores,Set.of(),false);
    int add=0;for(var e:r.players().values())add+=e.automatic().getOrDefault("RAW_COPPER",0);
    ck(add>=32,"shared plus rank/tier");
    var hist=p.plan(2,Map.of(u(1),RationalScore.parse("3058/100"),u(2),s(23),u(3),RationalScore.parse("2268/100"),u(4),RationalScore.parse("1589/100"),u(5),s(5),u(6),RationalScore.parse("285/100")),Set.of(),true);
    ck(hist.players().get(u(1)).tier()==30&&hist.players().get(u(4)).tier()==20,"historical thresholds");
    ck(hist.players().get(u(5)).rankChoices().size()==3&&!hist.players().containsKey(u(6)),"rank effective only");
    ck(hist.players().get(u(1)).coupons().get("TPA_COOLDOWN_COUPON")==9,"only voucher difference");
    Map<UUID,RationalScore> tied=new LinkedHashMap<>();for(int i=1;i<=10;i++)tied.put(u(i),s(10));
    var q=p.plan(4,tied,Set.of(),false);
    ck(q.thresholds().equals(new P4WorldRewardPolicy.Threshold(5,6,10)),"ten ties thresholds");
    ck(q.players().get(u(1)).automatic().get("P4_XP_RESEARCH").equals(q.players().get(u(10)).automatic().get("P4_XP_RESEARCH")),"fair tie");
    var sh=P4WorldRewardPolicy.distribute(Map.of("RAW_COPPER",32,"RAW_GOLD",24),scores);
    ck(sh.values().stream().mapToInt(x->x.getOrDefault("RAW_COPPER",0)).sum()==32,"exact material conservation");
    Map<UUID,RationalScore> eleven=new LinkedHashMap<>();eleven.put(u(1),RationalScore.parse("910/100"));for(int i=2;i<=11;i++)eleven.put(u(i),RationalScore.parse("909/100"));
    var cross=p.plan(4,eleven,Set.of(),false);ck(cross.players().size()==11,"cross-session players");ck(cross.players().get(u(11)).rankChoices().size()==3,"all rank options");
    Map<UUID,RationalScore> twenty=new LinkedHashMap<>();for(int i=1;i<=20;i++)twenty.put(u(i),s(5));var max=p.plan(4,twenty,Set.of(),false);
    ck(max.players().size()==20&&max.players().get(u(20)).tier()==20,"all 5-point contributors retain tier and rank without forced highest tier");
    System.out.println("P4_WORLD_POLICY_PASS 13 future chapters, historic correction, 10 ties, shared conservation");
  }
}