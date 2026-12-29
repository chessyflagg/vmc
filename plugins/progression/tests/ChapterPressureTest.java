package io.wasteland.progression;
public final class ChapterPressureTest {
 static int n;static void ok(boolean b,String msg){n++;if(!b)throw new AssertionError(msg);}
 public static void main(String[] a){
  int[] global={20,30,42,55},maxWave={2,3,4,6};
  var g=new ChapterPressure.Gate();
  for(int e=0;e<4;e++){int before=0,waveBefore=0,eventBefore=0;
   for(int completed=0;completed<=4;completed++){final int era=e,k=completed;var p=ChapterPressure.desired(e,id->id<=era*4+k);
    ok(p.step()==Math.min(3,completed),"completed/terminal");ok(p.era()==e,"era");ok(p.ordinaryHordeCap()>=before&&p.ordinaryHordeCap()<=global[e],"bounded monotonic horde");ok(p.sameTickHordeCap()>=waveBefore&&p.sameTickHordeCap()<=maxWave[e],"bounded monotonic wave");ok(p.eventBudget()>=eventBefore&&p.eventBudget()<=global[e]/2,"bounded event");before=p.ordinaryHordeCap();waveBefore=p.sameTickHordeCap();eventBefore=p.eventBudget();
    g.apply(p);ok(g.allow(false,false,1,1000,0,1),"never restrict natural, spawner or infection");ok(g.allow(true,true,1,1000,0,1),"existing BloodMoon path unchanged");ok(!g.allow(true,false,2,p.ordinaryHordeCap(),global[e],maxWave[e]),"chapter admission cap");ok(!g.allow(true,false,2,0,0,maxWave[e]),"existing region reservation respected");
    for(int i=0;i<p.sameTickHordeCap();i++){ok(g.allow(true,false,3,0,global[e],maxWave[e]),"wave accept");g.accepted(true,false,3);}
    ok(!g.allow(true,false,3,0,global[e],maxWave[e]),"same-tick bound");ok(g.allow(true,false,4,0,global[e],maxWave[e]),"next tick resets");ok(g.proposedEventBudget(global[e],100)==p.eventBudget(),"future activity budget");ok(g.proposedEventBudget(global[e],0)==0,"zero request");
    g.clear();ok(g.allow(true,false,3,1000,0,1),"disabled passthrough");
   }
  }
  ok(ChapterPressure.desired(4,id->false).equals(ChapterPressure.of(3,3)),"all eras terminal doesn't reset");ok(ChapterPressure.desired(0,id->id==2).step()==0,"later chapter cannot jump stage");
  for(int mask=0;mask<1024;mask++){boolean v=(mask&1)!=0,p=(mask&2)!=0,t=(mask&4)!=0,d=(mask&8)!=0,b=(mask&16)!=0,r=(mask&32)!=0,x=(mask&64)!=0,h=(mask&128)!=0,day=(mask&256)!=0,empty=(mask&512)!=0;ok(ChapterPressure.safeToApply(v,p,t,d,b,r,x,h,day,empty)==(v&&!p&&t&&!d&&!b&&!r&&!x&&h&&(day||empty)),"safe stage state matrix");}
  ok(ChapterPressure.desiredOpen(0,id->false,id->id==1).orElseThrow().ordinaryHordeCap()==12,"real C1 open");
  ok(ChapterPressure.desiredOpen(0,id->id<=1,id->id==2).orElseThrow().ordinaryHordeCap()==15,"real C2 open");
  ok(ChapterPressure.desiredOpen(0,id->id<=2,id->id==3).orElseThrow().ordinaryHordeCap()==18,"real C3 open");
  ok(ChapterPressure.desiredOpen(0,id->id<=3,id->id==4).orElseThrow().ordinaryHordeCap()==20,"real C4 open");
  ok(ChapterPressure.desiredOpen(1,id->id<=4,id->false).isEmpty(),"era II advance alone not C5 open");
  ok(ChapterPressure.desiredOpen(0,id->false,id->id==2).isEmpty(),"no skipped opening");
  ok(ChapterPressure.effectiveHordeCap(ChapterPressure.of(0,0),20,2)==10,"C1 event shares horde budget");
  ok(ChapterPressure.effectiveHordeCap(ChapterPressure.of(0,3),20,4)==16,"C4 event shares horde budget");
  ok(ChapterPressure.effectiveHordeCap(null,20,4)==16,"base old reservation unchanged");
  ok(ChapterPressure.effectiveHordeCap(ChapterPressure.of(0,0),20,99)==0,"never negative");
  System.out.println("CHAPTER_PRESSURE_QA_OK assertions="+n);
 }
}