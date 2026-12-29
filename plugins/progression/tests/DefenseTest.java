package io.wasteland.progression;
import java.nio.file.*;
import java.time.*;
import java.util.*;

public final class DefenseTest {
 static int checks;
 static void ok(boolean v){checks++;if(!v)throw new AssertionError("check "+checks);}
 public static void main(String[] args)throws Exception{
  int combos=0;
  for(int e=0;e<4;e++)for(int n=1;n<=4;n++){
   var p=DefensePlan.of(e,n);ok(p.total()<=24&&p.perWave()<=6);
   Set<UUID> users=new LinkedHashSet<>();for(int i=0;i<n;i++)users.add(UUID.randomUUID());
   var round=new DefensePlan.Round(p,users);
   for(int w=0;w<p.waves();w++){
    var ids=new ArrayList<UUID>();for(int i=0;i<p.perWave();i++)ids.add(UUID.randomUUID());
    ok(round.next(ids));ok(!round.next(ids));for(UUID id:ids){ok(round.killed(id,users.iterator().next()));ok(!round.killed(id,users.iterator().next()));}
   }
   ok(round.complete());ok(!round.next(List.of()));combos++;
  }
  for(int bits=0;bits<128;bits++){
   boolean[] b=new boolean[7];for(int i=0;i<7;i++)b[i]=(bits&(1<<i))!=0;
   ok(DefensePlan.canStart(b[0],b[1],b[2],b[3],b[4],b[5],b[6])==(bits==119));
  }
  var p=DefensePlan.of(0,1);UUID u=UUID.randomUUID();var failed=new DefensePlan.Round(p,Set.of(u));
  var a=UUID.randomUUID();var b=UUID.randomUUID();ok(failed.next(List.of(a,b)));ok(!failed.killed(a,UUID.randomUUID()));ok(failed.aborted&&!failed.complete());ok(!failed.killed(b,u));
  Path dir=Files.createTempDirectory("defense-test");Path file=dir.resolve("expansion.properties");
  try{
   var l=new ExpansionLedger(file);var c=new ExpansionLedger.Cycle("defense-test","Test","defense",1,2,0,"GRAY_BANNER",1,List.of(new ExpansionLedger.Goal("defend","kill","defense-event",4)),Map.of("IRON_INGOT",10));
   Map<UUID,UUID> kills=new LinkedHashMap<>();for(int i=0;i<4;i++)kills.put(UUID.randomUUID(),u);
   ok(l.createCompletedDefense(c,kills));ok(l.complete(c));ok(l.contribution(c,u.toString())==4);ok(!l.createCompletedDefense(c,kills));
   var restored=new ExpansionLedger(file);var r=restored.cycle(c.key()).orElseThrow();ok(restored.complete(r));ok(restored.rewardDelivery(r,u.toString()).bonus().get("IRON_INGOT")==10);
   var receipt=restored.beginClaim(r,u.toString(),3).orElseThrow();ok(receipt.amount()==11);ok(restored.resolve(receipt.id(),true));ok(restored.beginClaim(r,u.toString(),4).isEmpty());
   var bad=new ExpansionLedger.Cycle("defense-bad","Test","defense",1,2,0,"GRAY_BANNER",1,c.goals(),c.bonusPool());byte[] before=Files.readAllBytes(file);
   try{restored.createCompletedDefense(bad,Map.of(UUID.randomUUID(),u));throw new AssertionError("partial accepted");}catch(IllegalArgumentException expected){ok(Arrays.equals(before,Files.readAllBytes(file)));ok(restored.cycle(bad.key()).isEmpty());}
  } finally {Files.deleteIfExists(file);Files.deleteIfExists(dir);}
  System.out.println("DEFENSE_TEST_PASS checks="+checks+" combinations="+combos);
 }
}

