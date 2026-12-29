package io.wasteland.progression;
import io.wasteland.progression.season.SeasonCompletionSource;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import java.lang.reflect.Proxy;
import java.util.*;
public class MenuProductionViewsRegression {
 static void ok(boolean b,String m){if(!b)throw new AssertionError(m);}
 public static void main(String[] args){
  UUID id=UUID.randomUUID();Set<String> nav=new HashSet<>();List<String> opened=new ArrayList<>();List<String> executed=new ArrayList<>();
  Player player=(Player)Proxy.newProxyInstance(Player.class.getClassLoader(),new Class[]{Player.class},(p,m,a)->{
   switch(m.getName()){
    case "getUniqueId": return id;
    case "getName":return "MenuRegression";
    case "hasPermission":return true;
    case "isOp":return false;
    case "sendMessage":if(a!=null&&a.length>0&&a[0] instanceof Component c&&c.clickEvent()!=null&&c.clickEvent().action()==ClickEvent.Action.RUN_COMMAND)nav.add(((ClickEvent.Payload.Text)c.clickEvent().payload()).value());return null;
    case "performCommand":executed.add(String.valueOf(a[0]));return true;
    case "toString":return "fake";
    case "hashCode":return System.identityHashCode(p);
    case "equals":return p==a[0];
    default:
     if(m.getReturnType()==boolean.class)return false;
     if(m.getReturnType()==int.class)return 0;
     if(m.getReturnType()==long.class)return 0L;
     if(m.getReturnType()==double.class)return 0.0;
     if(m.getReturnType()==float.class)return 0f;
     return null;
   }
  });
  SeasonCompletionSource comp=new SeasonCompletionSource(){
   public String activeSeasonId(){return "test";}public int currentEra(){return 0;}public int currentDifficulty(){return 0;}
   public boolean isChapterCompleted(int c){return c==1||c==2||c==3;}public boolean isChapterOpen(int c){return c==4;}
   public boolean isEraReadyToAdvance(){return false;}public int currentActiveStage(int c){return c==4?3:-1;}
   public List<Integer> trackedChapters(){return List.of(1,2,3,4);}public EraTransitionState eraTransitionState(){return EraTransitionState.NONE;}
   public boolean isPaused(){return false;}public int nextChapterToOpen(){return -1;}
  };
  var menu=new SeasonEntryMenu(comp,true,true,true,true,true,u->u.equals(id),true,true)
   .actionProviders(p->opened.add("next"),u->2,p->opened.add("land"),p->opened.add("guide"))
   .productionViews(p->opened.add("activities"),p->opened.add("rewards"),p->opened.add("travel")).regionView(p->opened.add("regions"));
  ok(menu.handle(player,new String[0]),"main menu");
  ok(nav.containsAll(Set.of("/menu activities","/menu guide","/menu land","/menu travel","/menu rewards","/menu more","/wq defense status","/wq status","/menu regions","/cmd")),"all production nav "+nav);
  ok(executed.isEmpty(),"render did not dispatch commands"); for(String x:List.of("activities","land","guide","travel","rewards","regions"))ok(menu.handle(player,new String[]{x}),x);
  ok(opened.containsAll(List.of("next","activities","land","guide","travel","rewards","regions")),"all registered providers"); ok(menu.handle(player,new String[]{"world"})&&executed.equals(List.of("wq status")),"explicit world read-only route");ok(menu.tab(player,new String[]{""}).containsAll(List.of("world","regions","text")),"new entry tabs");
  ok(nav.stream().noneMatch(x->x.startsWith("/wq claim")||x.startsWith("/op")),"no mutation/admin clicks");
  List<ActionDashboard.Page> pages=new ArrayList<>();menu.dashboardProvider((p,page)->pages.add(page));
  for(String sub:List.of("start","tasks","today","events","tech"))ok(menu.handle(player,new String[]{sub}),sub);
  ok(pages.equals(List.of(ActionDashboard.Page.HOME,ActionDashboard.Page.TASKS,ActionDashboard.Page.DAILY,ActionDashboard.Page.EVENTS,ActionDashboard.Page.TECH)),"dashboard routing "+pages);
  ok(menu.handle(player,new String[]{"text"})&&pages.size()==5,"text fallback remains text");
  ok(menu.tab(player,new String[]{""}).containsAll(List.of("tasks","today","events","tech")),"dashboard tabs");
  System.out.println("MENU_PRODUCTION_ALL_VIEWS_PASS "+nav.size());
 }
}
