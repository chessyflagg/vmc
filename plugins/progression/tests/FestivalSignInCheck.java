package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
public class FestivalSignInCheck {
 static int count;
 static void check(boolean v,String msg){if(!v)throw new AssertionError(msg);count++;}
 public static void main(String[] args)throws Exception{
  Path dir=Files.createTempDirectory("vmc-festival-test"),file=dir.resolve("test.properties");
  UUID a=UUID.fromString("00000000-0000-0000-0000-000000000001"),b=UUID.fromString("00000000-0000-0000-0000-000000000002");
  ExpansionLedger db=new ExpansionLedger(file);
  var spring=ActivityPolicy.freeze(new ExpansionLedger.Cycle(Spring2027.KEY,"春节 · 团圆营地","festival",Spring2027.START,Spring2027.END,0,"RED_BANNER",1,Spring2027.GOALS,Map.of("BREAD",48),Map.of("BREAD",24),20,"RED_BANNER"),"spring2027");
  var ny=new ExpansionLedger.Cycle(NewYear2027.KEY,NewYear2027.TITLE,"festival",NewYear2027.START,NewYear2027.END,0,"YELLOW_BANNER",1,NewYear2027.GOALS,Map.of("STRING",32),Map.of("STRING",16),18,"YELLOW_BANNER");
  check(spring.weights().equals(Map.of("wheat",30,"carrots",20,"feast",25,"lanterns",20,"home",5)),"weights");
  check(db.create(ny)&&db.create(spring),"create");
  check(!db.createCompletedFestivalSignIn(FestivalSignIn.SPRING,spring,a,Spring2027.START-1,0),"early");
  check(!db.createCompletedFestivalSignIn(FestivalSignIn.SPRING,ny,a,Spring2027.START,0),"wrong festival");
  check(!db.createCompletedFestivalSignIn(FestivalSignIn.SPRING,spring,a,Spring2027.END,0),"late");
  check(db.createCompletedNewYearSignIn(ny,a,NewYear2027.START,0),"newyear legacy");
  var nyOwn=db.cycle(NewYear2027.personalKey(a)).orElseThrow();
  check(nyOwn.equals(NewYear2027.personalCycle(a))&&db.complete(nyOwn),"newyear frozen");
  check(db.createCompletedFestivalSignIn(FestivalSignIn.SPRING,spring,a,Spring2027.START,0),"spring create independently");
  check(!db.complete(spring),"shared unchanged");
  var own=db.cycle(Spring2027.personalKey(a)).orElseThrow();
  check(own.equals(Spring2027.personalCycle(a))&&db.complete(own),"personal complete");
  check(NewYear2027.visibleTo(own,a)&&!NewYear2027.visibleTo(own,b)&&!NewYear2027.visibleTo(own,null),"private");
  check(!db.createCompletedFestivalSignIn(FestivalSignIn.SPRING,spring,a,Spring2027.START+1,0),"dedupe");
  check(db.rewardDelivery(own,a.toString()).pack().equals(Map.of("LANTERN",1,"FIREWORK_ROCKET",16))&&db.rewardDelivery(own,b.toString()).pack().isEmpty(),"scope");
  var tx=db.beginClaim(own,a.toString(),Spring2027.END+1000).orElseThrow();
  check(db.resolve(tx.id(),true)&&db.receipt(own,a.toString()).equals("DONE"),"claim in grace");
  check(db.beginClaim(own,a.toString(),Spring2027.END+2000).isEmpty(),"no duplicate claim");
  db=new ExpansionLedger(file);
  check(db.cycle(Spring2027.KEY).orElseThrow().equals(spring)&&db.cycle(NewYear2027.KEY).orElseThrow().equals(ny),"restart snapshots");
  check(db.receipt(own,a.toString()).equals("DONE")&&db.complete(nyOwn),"restart receipts");
  check(db.createCompletedFestivalSignIn(FestivalSignIn.SPRING,spring,b,Spring2027.START+2,0),"second owner");
  var bOwn=db.cycle(Spring2027.personalKey(b)).orElseThrow();
  check(db.beginClaim(bOwn,b.toString(),Spring2027.END+ExpansionLedger.GRACE).isEmpty(),"expired grace");
  check(Spring2027.personalStyle(own)&&!Spring2027.personalStyle(nyOwn)&&NewYear2027.personalStyle(nyOwn),"exact style scope");
  Files.delete(file);Files.delete(dir);
  System.out.println("FESTIVAL_SIGNIN_OK "+count);
 }
}
