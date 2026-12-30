package io.wasteland.progression;
import java.lang.reflect.*;
public class ResourceUxCheck {
 static int n;
 static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);n++;}
 public static void main(String[] args)throws Exception{
  check(ResourceWorldService.resumeCombat(1L,1,"OPEN",true),"combat reconnect same epoch");
  check(ResourceWorldService.resumeCombat(1L,1,"CLOSING",true),"closing before regen");
  check(!ResourceWorldService.resumeCombat(1L,2,"OPEN",true),"regenerated");
  check(!ResourceWorldService.resumeCombat(null,1,"OPEN",true),"ordinary logout");
  check(!ResourceWorldService.resumeCombat(1L,1,"FAILED",true),"failed");
  check(!ResourceWorldService.resumeCombat(1L,1,"OPEN",false),"world unavailable");
  Method m=ActionDashboard.class.getDeclaredMethod("resourceReadAction",ActionDashboard.Action.class);m.setAccessible(true);
  for(var p:ActionDashboard.Page.values()){boolean want=p!=ActionDashboard.Page.AIRDROP;check((Boolean)m.invoke(null,new ActionDashboard.Action(ActionDashboard.Kind.PAGE,p.name(),0))==want,"page "+p);}
  for(var k:new ActionDashboard.Kind[]{ActionDashboard.Kind.QUEST,ActionDashboard.Kind.EVENT,ActionDashboard.Kind.LINK})check((Boolean)m.invoke(null,new ActionDashboard.Action(k,"",0)),"read "+k);
  for(var k:new ActionDashboard.Kind[]{ActionDashboard.Kind.NEWYEAR_SIGNIN,ActionDashboard.Kind.WORLD_TRACK,ActionDashboard.Kind.INDUSTRY_CLAIM,ActionDashboard.Kind.INDUSTRY_REGISTER,ActionDashboard.Kind.INDUSTRY_CARGO})check(!(Boolean)m.invoke(null,new ActionDashboard.Action(k,"",0)),"mutation "+k);
  for(String v:new String[]{"sf guide","sfzh","cmd","defcorelib catalog","menu text"})check((Boolean)m.invoke(null,new ActionDashboard.Action(ActionDashboard.Kind.NAV,v,0)),"nav "+v);
  for(String v:new String[]{"wq titles","wq activities claim","menu travel","menu book","pets","ns"})check(!(Boolean)m.invoke(null,new ActionDashboard.Action(ActionDashboard.Kind.NAV,v,0)),"blocked nav "+v);
  for(String v:new String[]{"feedback","sf_search","nick_lookup"})check((Boolean)m.invoke(null,new ActionDashboard.Action(ActionDashboard.Kind.FEATURE,v,0)),"safe feature "+v);
  check(!(Boolean)m.invoke(null,new ActionDashboard.Action(ActionDashboard.Kind.FEATURE,"claim_warps",0)),"block claim");
  System.out.println("RESOURCE_UX_POLICY_PASS "+n);
 }
}
