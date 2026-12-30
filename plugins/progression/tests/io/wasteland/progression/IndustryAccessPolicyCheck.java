package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;
public class IndustryAccessPolicyCheck {
 static int n;
 static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);n++;}
 static P4IndustryMilestones.MilestoneView v(P4SupplementData.Spec d,String id,P4IndustryMilestones.State st){return new P4IndustryMilestones.MilestoneView(d.milestone(id),st,st.name(),List.of(),st==P4IndustryMilestones.State.AVAILABLE);}
 public static void main(String[] args)throws Exception{
  var d=P4SupplementData.data();check(d!=null,"valid embedded spec");check(d.milestones().size()==6,"six stable receipts");
  check(d.milestones().stream().mapToInt(m->m.rewards().xp()).sum()==945,"XP conserved");
  check(d.milestone("workshop_prep_2").rewards().xp()==210,"XP moved earlier");check(d.milestone("auto_processing_4").rewards().xp()==105,"later XP remains");
  check(d.milestone("workshop_prep_2").rewards().items().stream().filter(i->i.id().equals("ELECTRIC_MOTOR")).findFirst().orElseThrow().amount()==4,"motor four");
  check(d.milestone("workshop_prep_2").rewards().items().stream().filter(i->i.id().equals("HEATING_COIL")).findFirst().orElseThrow().amount()==5,"coils five");
  check(d.milestone("workshop_prep_1").questId().equals("vol22"),"optional quest receipt preserved");
  check(d.milestone("workshop_prep_2").research().equals(List.of("copper_wire","electric_motor","gilded_iron")),"core research");
  check(d.milestone("cargo_starter").research().equals(List.of("cargo_basics","cargo_nodes")),"cargo research");
  for(String id:List.of("workshop_prep_1","workshop_prep_2","cargo_starter"))check(P4IndustryMilestones.prerequisiteResearchSource(id).isEmpty(),"no hidden prerequisite "+id);
  check(P4IndustryMilestones.prerequisiteResearchSource("first_power").equals("workshop_prep_2"),"native power core");
  check(P4IndustryMilestones.prerequisiteResearchSource("auto_processing_4").equals("workshop_prep_2"),"native batch core");
  check(P4IndustryMilestones.prerequisiteResearchSource("first_cargo_transfer").equals("cargo_starter"),"only cargo research");
  var locked=List.of(v(d,"workshop_prep_1",P4IndustryMilestones.State.LOCKED),v(d,"workshop_prep_2",P4IndustryMilestones.State.LOCKED),v(d,"cargo_starter",P4IndustryMilestones.State.AVAILABLE));
  check(P4IndustryMilestones.recommended(locked).milestone().id().equals("cargo_starter"),"available cargo suggested even without quest");
  check(P4IndustryMilestones.recommended(locked.subList(0,2)).milestone().id().equals("workshop_prep_2"),"optional quest not a mandatory next step");
  Path p=Files.createTempDirectory("vmc-industrial-policy").resolve("ledger");String key="player.402ccf6f-19ad-35cc-8e79-12d40a4079f5.cargo_starter.status";
  try(var l=P4IndustryLedger.open(p)){l.put(key,P4IndustryLedger.STATUS_IN_FLIGHT);l.put(key,P4IndustryLedger.STATUS_DONE);}
  try(var l=P4IndustryLedger.open(p)){check(P4IndustryLedger.STATUS_DONE.equals(l.get(key)),"same receipt survives cold reopen");}
  System.out.println("INDUSTRIAL_ACCESS_POLICY_PASS "+n);
 }
}
