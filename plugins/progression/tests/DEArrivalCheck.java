package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;
public final class DEArrivalCheck{
 static int n;
 static void check(boolean x,String name){n++;if(!x)throw new AssertionError(name);}
 static ExpansionLedger.Cycle cycle(String cat,List<ExpansionLedger.Goal> gs){return new ExpansionLedger.Cycle("incident-qa","QA",cat,1000,5000,0,"BREAD",1,gs);}
 public static void main(String[] args)throws Exception{
   int[] m=Expansion.position("10,73,12,6"),s=Expansion.position("36,72,36,8");
   check(ActivityTracking.inRange(m,10.5,73,12.5),"memorial center");
   check(ActivityTracking.inRange(m,16.5,73,12.5),"memorial 6 boundary");
   check(!ActivityTracking.inRange(m,16.51,73,12.5),"memorial radius");
   check(!ActivityTracking.inRange(m,10.5,80,12.5),"height");
   check(ActivityTracking.inRange(s,44.5,72,36.5),"signal 8 boundary");
   check(!ActivityTracking.inRange(s,44.51,72,36.5),"signal outer");
   check(ActivityTracking.visitDistance("点",m,10.5,80,12.5).contains("距离7格"),"real 3D display");
   check(ActivityTracking.visitDistance("点",m,10.5,73,12.5).contains("已到登记范围"),"actual range display");
   check(ActivityTracking.trackedCycle("activity:incident-qa").equals("incident-qa"),"valid active tracker");
   check(ActivityTracking.trackedCycle("world:4").isEmpty(),"world track excluded");
   check(ActivityTracking.trackedCycle(null).isEmpty(),"untracked excluded");
   check(ActivityTracking.trackedCycle("activity:../x").isEmpty(),"invalid tracker");
   var visit=new ExpansionLedger.Goal("i2_visit","visit","36,72,36,8",1);
   var kill=new ExpansionLedger.Goal("i2_rescue","kill","managed_local",3);
   var finish=new ExpansionLedger.Goal("i2_rescue_return_v3","visit","13,72,12,10",1);
   var c=cycle("incident",List.of(visit,kill,finish));
   check(ActivityTracking.trackedVisit(c,g->0).equals(visit),"first incident arrival");
   check(ActivityTracking.trackedVisit(c,g->g.equals(visit)?1:0)==null,"no automatic combat");
   check(ActivityTracking.trackedVisit(c,g->g.equals(visit)?1:g.equals(kill)?3:0)==null,"no final auto");
   check(ActivityTracking.trackedVisit(c,g->g.target())==null,"already complete");
   for(String cat:List.of("roam","festival","expedition","weekly","defense"))check(ActivityTracking.trackedVisit(cycle(cat,List.of(visit)),g->0)==null,"excluded "+cat);
   var db=new ExpansionLedger(Path.of(args[0]).resolve("arrival.properties"));
   check(db.create(c),"new synthetic ledger");
   String uid=new UUID(0,1).toString();
   var ev=new ExpansionLedger.Credit(c.key(),visit.id(),uid,"report-"+visit.id()+"-"+uid,1);
   check(db.creditBatch(List.of(ev),1001,0)==1,"native credit once");
   check(db.creditBatch(List.of(ev),1002,0)==0,"no duplicate");
   var late=new ExpansionLedger.Credit(c.key(),finish.id(),uid,"late",1);
   check(db.creditBatch(List.of(late),5001,0)==0,"expired no credit");
   System.out.println("DE_ARRIVAL_PASS checks="+n);
 }
}
