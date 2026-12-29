package io.wasteland.progression;
import io.wasteland.progression.season.*;
import java.util.*;
public final class DefenseDamageRev4Test {
 static UUID id(int n){return new UUID(0,n);}
 static void check(boolean b,String msg){if(!b)throw new AssertionError(msg);}
 public static void main(String[] args){
  UUID a=id(1),b=id(2),c=id(3);
  var p=new DefensePlan.Plan(0,3,2,2,Map.of());
  var round=new DefensePlan.Round(p,Set.of(a,b,c));
  int mob=100;
  for(int wave=0;wave<2;wave++){
   var m1=id(mob++);var m2=id(mob++);
   check(round.next(List.of(m1,m2)),"wave");
   for(var m:List.of(m1,m2)){
    round.recordDamage(m,id(99),999); // nonparticipant
    round.recordDamage(id(999),a,999); // no spawned mob
    round.recordDamage(m,a,18);
    round.recordDamage(m,b,2);
    check(round.killed(m,b),"valid final hit");
    round.recordDamage(m,c,99); // after death
   }
  }
  check(round.complete(),"complete");
  var r=SeasonDefenseCompletions.build(id(200),SeasonDefensePolicy.DEFENSE_GOAL_C4,"public","wasteland","lease",1,100,round,false);
  check(r.effectiveDamageUnits().equals(Map.of(a,7200,b,800)),"actual damage, bystander and dead mob excluded");
  check(r.contributionWeights().equals(Map.of(a,7200,b,1600)),"damage dominates finishing bonus");
  check(!r.contributionWeights().containsKey(c),"no free participation award");
  var legacy=new SeasonDefenseReceipt(r.eventId(),r.chapterGoalId(),r.siteId(),r.world(),r.leaseId(),1,100,r.participants(),r.mobKills(),2,2,false);
  check(legacy.contributionWeights().equals(Map.of(b,4)),"legacy fixture unchanged");
  try{new SeasonDefenseReceipt(r.eventId(),r.chapterGoalId(),r.siteId(),r.world(),r.leaseId(),1,100,r.participants(),r.mobKills(),2,2,false,Map.of(id(99),1));throw new AssertionError("bystander receipt accepted");}catch(IllegalArgumentException expected){}
  System.out.println("DEFENSE_DAMAGE_REV4_PASS 9");
 }
}
