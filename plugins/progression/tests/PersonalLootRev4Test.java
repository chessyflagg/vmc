package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;
public final class PersonalLootRev4Test{
 static UUID id(int n){return new UUID(0,n);}
 static void ok(boolean b,String m){if(!b)throw new AssertionError(m);}
 public static void main(String[] args)throws Exception{
  Path f=Path.of(args[0]);ok(!Files.exists(f),"fresh QA ledger");
  UUID a=id(1),b=id(2),mob=id(11);
  var loot=CombatLootPolicy.forElite(true,"TANK",mob,a);
  ok(CombatLootPolicy.eligibleEventParticipant(18,20)&&CombatLootPolicy.eligibleEventParticipant(2,20)&&!CombatLootPolicy.eligibleEventParticipant(1,20),"participation threshold");
  var l=new CombatLootLedger(f);String day="2026-12-27";
  ok(l.recordPersonalEvent(a,mob,"BOSS",day,12,loot),"A personal loot");
  ok(l.recordPersonalEvent(b,mob,"BOSS",day,12,loot),"B personal loot");
  ok(!l.recordPersonalEvent(a,mob,"BOSS",day,12,loot),"mob replay");
  ok(l.personal(a).size()==1&&l.personal(b).size()==1,"own receipts");
  ok(l.changePersonal(a,mob,"AVAILABLE","IN_FLIGHT"),"reserve");
  l=new CombatLootLedger(f);
  ok(l.personal(a).getFirst().status().equals("IN_FLIGHT"),"cold pending stays");
  ok(!l.changePersonal(a,mob,"AVAILABLE","IN_FLIGHT"),"can't replay uncertain inventory");
  ok(l.changePersonal(a,mob,"IN_FLIGHT","DONE"),"confirmed");
  ok(l.personal(a).isEmpty()&&l.personal(b).size()==1,"recipient separation");
  ok(l.recordPersonalEvent(a,id(12),"BOSS",day,12,loot)&&l.recordPersonalEvent(a,id(13),"BOSS",day,12,loot),"cap exact 12");
  ok(!l.recordPersonalEvent(a,id(14),"ELITE",day,12,loot),"cap");
  ok(l.recordOrdinary(a,"TANK",day,40)!=null,"ordinary unchanged");
  ok(l.dailyUsed(a,day,"event")==12&&l.dailyUsed(a,day,"ordinary")==1,"separate caps");
  System.out.println("PERSONAL_LOOT_REV4_LEDGER_PASS");
 }
}
