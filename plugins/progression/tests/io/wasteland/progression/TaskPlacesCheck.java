package io.wasteland.progression;
import java.nio.file.*;
public class TaskPlacesCheck {
 static int count;
 static void ok(boolean b){if(!b)throw new AssertionError("case "+count);count++;}
 public static void main(String[] args)throws Exception{
  String body=args.length>0?Files.readString(Path.of(args[0])):"{\"relevantSites\":{\"candidate_s1_se_relay\":{\"displayName\":\"东南应急哨站\",\"status\":\"READ_ONLY_LANDMARK\",\"worldName\":\"wasteland\",\"x\":190.0,\"y\":64.0,\"z\":158.0},\"landmark_p1_dock_barrel\":{\"displayName\":\"既有P1码头木桶\",\"status\":\"READ_ONLY_LANDMARK\",\"worldName\":\"wasteland\",\"x\":84.0,\"y\":64.0,\"z\":39.0},\"landmark_p1_east_camp_a\":{\"displayName\":\"既有P1东营地A\",\"status\":\"READ_ONLY_LANDMARK\",\"worldName\":\"wasteland\",\"x\":59.0,\"y\":62.0,\"z\":43.0},\"landmark_p1_east_camp_b\":{\"displayName\":\"既有P1东营地B\",\"status\":\"READ_ONLY_LANDMARK\",\"worldName\":\"wasteland\",\"x\":77.0,\"y\":64.0,\"z\":39.0},\"npc_signal_terminal\":{\"displayName\":\"信号站终端\",\"status\":\"FIXED_NPC\",\"worldName\":\"wasteland\",\"x\":36.5,\"y\":72.0,\"z\":36.5}},\"chapter\":{\"goals\":[{\"goalId\":\"c4_npc_start\",\"siteRefs\":[\"npc_signal_terminal\"]},{\"goalId\":\"c4_recon_nodes\",\"siteRefs\":[\"landmark_p1_dock_barrel\",\"landmark_p1_east_camp_a\",\"landmark_p1_east_camp_b\"]},{\"goalId\":\"c4_deliver_parts_copper_ingot\",\"siteRefs\":[]},{\"goalId\":\"c4_deliver_parts_redstone\",\"siteRefs\":[]},{\"goalId\":\"c4_deliver_parts_iron_ingot\",\"siteRefs\":[]},{\"goalId\":\"c4_deliver_parts_glass\",\"siteRefs\":[]},{\"goalId\":\"c4_deliver_parts_torch\",\"siteRefs\":[]},{\"goalId\":\"c4_verify_relay_facility\",\"siteRefs\":[\"candidate_s1_se_relay\"]},{\"goalId\":\"c4_team_furnace_order\",\"siteRefs\":[]},{\"goalId\":\"c4_defense_hold\",\"siteRefs\":[\"candidate_s1_se_relay\"]},{\"goalId\":\"c4_confirm_outpost\",\"siteRefs\":[\"npc_signal_terminal\"]},{\"goalId\":\"c4_opt_zero_core_damage\",\"siteRefs\":[]}]}}";
  var n=TaskPlaces.parse(body,"c4_npc_start");
  ok(n.size()==1);ok(n.getFirst().place().coords().equals("36, 72, 36"));
  ok(n.getFirst().ref().equals("npc_signal_terminal"));
  ok(TaskPlaces.parse(body,"c4_recon_nodes").size()==3);
  ok(TaskPlaces.parse(body,"c4_verify_relay_facility").getFirst().place().coords().equals("190, 64, 158"));
  ok(TaskPlaces.parse(body,"c4_confirm_outpost").equals(n));
  ok(TaskPlaces.parse(body,"c4_deliver_parts_copper_ingot").isEmpty());
  ok(TaskPlaces.parse(body,"does_not_exist").isEmpty());
  var test="{\"sites\":{\"p\":{\"displayName\":\"公开站点\",\"worldName\":\"wasteland\",\"x\":-53.5,\"y\":76,\"z\":34.5,\"npcId\":\"test\"}},\"goals\":[{\"goalId\":\"late\",\"siteRefs\":[\"p\"]}]}";
  var l=TaskPlaces.parse(test,"late");
  ok(l.size()==1);ok(l.getFirst().place().coords().equals("-54, 76, 34"));ok(l.getFirst().npc().equals("test"));
  ok(l.getFirst().place().publicRow().keySet().equals(java.util.Set.of("label","world","x","y","z")));
  ok(!l.getFirst().place().publicRow().toString().contains("test"));
  ok(!new TaskPlaces.Place("a","wasteland",0,-100,0).valid());
  System.out.println("TASK_PLACES_PASS "+count);
 }
}
