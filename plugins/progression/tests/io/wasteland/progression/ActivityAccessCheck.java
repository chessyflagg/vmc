package io.wasteland.progression;
import java.util.*;
public final class ActivityAccessCheck{
 static int checks=0;
 static void ok(boolean v,String msg){checks++;if(!v)throw new AssertionError(msg);}
 public static void main(String[] args){
  long m=60000L;
  ok(Expansion.manualIncidentEnd(0)==45*m,"normal duration");
  ok(Expansion.manualIncidentEnd(45*m)==90*m,"second half slot");
  ok(Expansion.manualIncidentEnd(60*m)==90*m,"minimum window");
  ok(Expansion.manualIncidentEnd(61*m)==0,"late no reroll");
  ok(Expansion.manualIncidentEnd(90*m)==135*m,"next slot");
  ok(DailyChoicePolicy.ALTERNATIVES.size()==21,"21 slots");
  ok(DailyChoicePolicy.FAMILIES.size()==42,"42 routes");
  ok(DailyChoicePolicy.ALTERNATIVES.keySet().equals(NativeDailyCouponService.DAILY),"native IDs preserved");
  String base="daily_1_torch",alt=DailyChoicePolicy.ALTERNATIVES.get(base),other="daily_1_iron";
  ok(DailyChoicePolicy.family(alt).equals(base),"same family");
  ok(!DailyChoicePolicy.block(alt,List.of(base),Map.of(),100).isEmpty(),"active original blocks alt");
  ok(!DailyChoicePolicy.block(base,List.of(alt),Map.of(),100).isEmpty(),"active alt blocks original");
  ok(!DailyChoicePolicy.block(alt,List.of(),Map.of(base,200L),100).isEmpty(),"already completed");
  ok(DailyChoicePolicy.block(alt,List.of(),Map.of(base,99L),100).isEmpty(),"past completion");
  ok(DailyChoicePolicy.block(other,List.of(base),Map.of(base,200L),100).isEmpty(),"different slot independent");
  UUID id=UUID.randomUUID();long now=1798760000000L;
  ok(NativeDailyCouponService.verifiedReceiptKey(base,id,now,1,now).equals(NativeDailyCouponService.verifiedReceiptKey(alt,id,now,1,now)),"same reward coupon receipt");
  ok(NativeQuestViews.dailyCategory("daily_1_relay_alt_patrol").equals("战斗"),"alternate categorization");
  var goal=new Expansion.GoalView("i2_parts","donate","交付铜锭","COPPER_INGOT",2,8,false);
  var view=new Expansion.ActivityView("test","测试","incident",1000,2710000,0,"BREAD","面包",1,false,true,false,false,"NONE",List.of(goal),"奖池");
  ok(ActionDashboard.activityNext(view).contains("2/8")&&ActionDashboard.activityNext(view).contains("联络员附近"),"next meaningful and location");
  System.out.println("ACTIVITY_ACCESS_PASS "+checks);
 }
}
