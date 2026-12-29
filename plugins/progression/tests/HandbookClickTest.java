package io.wasteland.progression;
import org.bukkit.event.block.Action;
import org.bukkit.inventory.EquipmentSlot;
public final class HandbookClickTest {
 static void check(boolean b){if(!b)throw new AssertionError();}
 public static void main(String[] a){
  check(ActionDashboard.opensHandbook(Action.RIGHT_CLICK_AIR,EquipmentSlot.HAND,false,true,false));
  check(ActionDashboard.opensHandbook(Action.RIGHT_CLICK_BLOCK,EquipmentSlot.HAND,false,false,false));
  check(!ActionDashboard.opensHandbook(Action.RIGHT_CLICK_BLOCK,EquipmentSlot.HAND,true,false,false));
  check(ActionDashboard.opensHandbook(Action.RIGHT_CLICK_BLOCK,EquipmentSlot.HAND,true,false,true));
  check(!ActionDashboard.opensHandbook(Action.RIGHT_CLICK_BLOCK,EquipmentSlot.HAND,false,true,true));
  check(!ActionDashboard.opensHandbook(Action.RIGHT_CLICK_BLOCK,EquipmentSlot.OFF_HAND,false,false,false));
  check(!ActionDashboard.opensHandbook(Action.LEFT_CLICK_BLOCK,EquipmentSlot.HAND,false,false,false));
  System.out.println("HANDBOOK_INTERACT_PASS 7");
 }
}