package io.wasteland.progression;
import java.util.*;
public final class ActionDashboardActivityUiTest {
 static int n; static void ok(boolean b){n++;if(!b)throw new AssertionError("UI check "+n);}
 static Expansion.ActivityView view(String category,boolean open,boolean complete,boolean qualified,Expansion.GoalView g){
  return new Expansion.ActivityView("qa-ui","QA",category,1000,2710000,0,"BREAD","面包",1,complete,open,qualified,complete,"NONE",List.of(g),"奖池");
 }
 public static void main(String[] args){
  var donate=new Expansion.GoalView("i2_parts","donate","交付铜锭","COPPER_INGOT",0,8,false);
  var roam=view("roam",true,false,false,donate);
  ok(ActionDashboard.activityCategory(roam).equals("流动旅人"));ok(!ActionDashboard.activityDonateActionable(roam,donate));ok(ActionDashboard.activityGoalHint(roam,donate).contains("交谈"));ok(ActionDashboard.activityPersonalHint(roam).contains("尚未达标"));
  var incident=view("incident",true,false,true,donate);ok(ActionDashboard.activityDonateActionable(incident,donate));ok(ActionDashboard.activityGoalHint(incident,donate).contains("联络员附近"));ok(ActionDashboard.activityClock(incident,10000).contains("剩余 45 分钟"));ok(ActionDashboard.activityPersonalHint(incident).contains("已达标"));
  var closed=view("incident",false,true,true,donate);ok(!ActionDashboard.activityDonateActionable(closed,donate));ok(!ActionDashboard.activityClock(closed,10000).contains("剩余"));ok(ActionDashboard.activityPersonalHint(closed).isEmpty());
  var kill=new Expansion.GoalView("i2_infected","kill","击败感染者","managed_local",0,4,false);ok(ActionDashboard.activityGoalHint(view("incident",true,false,true,kill),kill).contains("64格"));
  var npc=new Expansion.GoalView("i2_meet","npc","旅人","已知公共区域",0,1,false);ok(ActionDashboard.activityGoalHint(view("roam",true,false,true,npc),npc).contains("交谈"));
  var old=new Expansion.GoalView("visit","visit","调查","36,72,36,8",0,1,false);ok(ActionDashboard.activityPersonalHint(view("incident",true,false,false,old)).isEmpty());ok(ActionDashboard.activityGoalHint(view("incident",true,false,false,old),old).contains("点击登记"));
  var c=new ExpansionLedger.Cycle("q","q","incident",1,2,0,"BREAD",1,List.of(new ExpansionLedger.Goal("i2_visit","visit","36,72,36,8",1)),Map.of("IRON_INGOT",5),Map.of("BREAD",2),6L,"");
  var d=new ExpansionLedger.RewardDelivery(false,Map.of("IRON_INGOT",2),null,Map.of(),6L,"");ok(Expansion.deliveryText(c,d).contains("仅共享贡献奖励"));ok(Expansion.deliveryText(c,d).contains("附赠券未达标"));
  System.out.println("ACTION_DASHBOARD_ACTIVITY_UI_PASS checks="+n);
 }
}
