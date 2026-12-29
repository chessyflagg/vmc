package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;
public class PersonalLootSixDropTest {
 static void ok(boolean b,String m){if(!b)throw new AssertionError(m);}
 public static void main(String[] args)throws Exception {
  Path f=Path.of(args[0]); UUID u=new UUID(0,1),mob=null;
  List<CombatLootPolicy.Drop> drops=null;
  for(int i=1;i<=10000;i++){var id=new UUID(0,i);var d=CombatLootPolicy.forElite(true,"TANK",id,u);if(d.size()==6){mob=id;drops=d;break;}}
  ok(drops!=null,"six-drop boss roll");
  var l=new CombatLootLedger(f);
  ok(l.recordPersonalEvent(u,mob,"BOSS","2026-12-27",12,drops),"six-drop personal record");
  l=new CombatLootLedger(f);
  ok(l.personal(u).getFirst().drops().size()==6,"six drop reload");
  ok(l.changePersonal(u,mob,"AVAILABLE","IN_FLIGHT"),"reserve");
  ok(l.changePersonal(u,mob,"IN_FLIGHT","DONE"),"confirm");
  ok(l.personal(u).isEmpty(),"no double claim");
  ok(!l.recordPersonalEvent(u,mob,"BOSS","2026-12-27",12,drops),"no duplicate");
  var over=new ArrayList<>(drops);over.add(drops.getFirst());
  ok(!l.recordPersonalEvent(u,new UUID(1,1),"BOSS","2026-12-27",12,over),"seven blocked");
  System.out.println("SIX_DROP_COLD_READ_CLAIM_REPLAY_PASS");
 }
}
