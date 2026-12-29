package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;
public final class RoamRev4Test {
 static void ok(boolean cond,String msg){if(!cond)throw new AssertionError(msg);}
 public static void main(String[] args)throws Exception{
 long now=1000000;
 var roles=List.of("merchant","medic","engineer","explorer");
 var expected=List.of(Set.of("npc","donate"),Set.of("npc","donate","kill"),Set.of("npc","donate","research"),Set.of("npc","visit"));
 Path f=Path.of(args[0]);ok(!Files.exists(f),"new synthetic file");var ledger=new ExpansionLedger(f);
 for(int i=0;i<roles.size();i++){
  var c=NativeRoamingEncounter.roleCycle(now+i,1,roles.get(i),"QA","s,1,72,1","100,72,100,12");
  ok(c.goals().stream().map(ExpansionLedger.Goal::type).collect(java.util.stream.Collectors.toSet()).equals(expected.get(i)),roles.get(i)+" actual goal types");
  ok(c.end()-c.start()==2700000&&c.pack().getOrDefault("EXPERIENCE_BOTTLE",0)>=4&&c.pack().containsKey(c.display())&&c.coupons()==6,"duration and real collectible");
  ok(ledger.create(c),"persist cycle");
  ok(new ExpansionLedger(f).cycle(c.key()).orElseThrow().equals(c),"frozen reopen");
  ok(Expansion.routeCouponQuantity(c,now)==6,"new roam route coupon");
  ok(Expansion.routeCouponQuantity(c,now+100)==0,"pre-activation no retroactive");
  ok(!Expansion.catchupEligible(c,now),"roam not catchup");
 }
 try{NativeRoamingEncounter.roleCycle(now,0,"engineer","QA","s,1,72,1",null);throw new AssertionError("era I engineer");}catch(IllegalArgumentException expectedException){}
 try{NativeRoamingEncounter.roleCycle(now,1,"explorer","QA","s,1,72,1",null);throw new AssertionError("no public site");}catch(IllegalArgumentException expectedException){}
 System.out.println("ROAM_REV4_POLICY_PERSIST_PASS roles=4");
 }
}
