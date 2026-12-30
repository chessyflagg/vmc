package io.wasteland.progression;
import java.util.*;
import org.bukkit.event.inventory.ClickType;
public class ActionDashboardRegression{
    static void ok(boolean b,String m){if(!b)throw new AssertionError(m);}
    public static void main(String[] args){
        List<Integer> v=new ArrayList<>();for(int i=0;i<45;i++)v.add(i);
        ok(ActionDashboard.pageCount(0)==1&&ActionDashboard.pageCount(21)==1&&ActionDashboard.pageCount(22)==2&&ActionDashboard.pageCount(45)==3,"page size");
        ok(ActionDashboard.window(v,0).size()==21&&ActionDashboard.window(v,1).getFirst()==21&&ActionDashboard.window(v,2).equals(List.of(42,43,44)),"pagination");
        ok(ActionDashboard.simpleClick(ClickType.LEFT)&&!ActionDashboard.simpleClick(ClickType.SHIFT_LEFT)&&!ActionDashboard.simpleClick(ClickType.NUMBER_KEY)&&!ActionDashboard.simpleClick(ClickType.DOUBLE_CLICK)&&!ActionDashboard.simpleClick(ClickType.DROP),"click policy");
        ok(ActionDashboard.safeNav("menu regions")&&ActionDashboard.safeNav("wq next")&&ActionDashboard.safeNav("menu text")&&!ActionDashboard.safeNav("give @s diamond")&&!ActionDashboard.safeNav("wq claim")&&!ActionDashboard.safeNav("op player"),"read only native route");
        System.out.println("DASHBOARD_POLICY_PASS 4");
    }
}