package io.wasteland.progression;
import java.util.*;
import static io.wasteland.progression.Era2C8RouteBridge.*;
public final class MidgameRouteTest{
 static void ck(boolean b,String m){if(!b)throw new AssertionError(m);}
 static Era2C8RouteBridge make(String key){
  return new Era2C8RouteBridge("qa-region",key,"water","qa-world",
   List.of(new CheckpointInput(0,64,0,3),new CheckpointInput(10,64,0,3),new CheckpointInput(20,64,0,3)),
   true,true,false,false,true,300,1000,50,10,32,40,8,10,64,0,-32,64,-32,32,55,72);
 }
 static RouteSample s(UUID p,UUID b,int x,long t){return new RouteSample(p,"Synthetic","qa-world",x,64,0,true,true,false,b,true,t);}
 public static void main(String[] a){
  UUID p=new UUID(0,1),boat=new UUID(0,2),other=new UUID(0,3);var chapter=make("chapter");var region=make("region");
  ck(chapter.nextCheckpoint(p).orElseThrow().x()==0,"initial start");
  for(var bridge:List.of(chapter,region)){ck(bridge.sampleRoute(s(p,boat,0,1000)).outcome()==Outcome.STARTED,"start");ck(bridge.nextCheckpoint(p).orElseThrow().x()==10,"next 1");ck(bridge.sampleRoute(s(p,boat,10,2500)).outcome()==Outcome.CHECKPOINT_ADVANCED,"checkpoint");ck(bridge.nextCheckpoint(p).orElseThrow().x()==20,"next 2");}
  ck(chapter.sampleRoute(s(p,boat,20,4000)).outcome()==Outcome.COMPLETED,"chapter completion");ck(region.sampleRoute(s(p,boat,20,4000)).outcome()==Outcome.COMPLETED,"separate region completion");
  chapter=make("reset");chapter.sampleRoute(s(p,boat,0,1000));ck(chapter.sampleRoute(s(p,other,10,2500)).outcome()==Outcome.RESET,"boat swap");ck(chapter.nextCheckpoint(p).orElseThrow().x()==0,"after swap guide reset");
  chapter.sampleRoute(s(p,boat,0,3000));chapter.clearPlayer(p);ck(chapter.nextCheckpoint(p).orElseThrow().x()==0,"disconnect reset");
  System.out.println("MIDGAME_ROUTE_PASS");
 }
}
