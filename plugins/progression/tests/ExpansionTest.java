package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
import java.time.*;
public class ExpansionTest{
 static int count=0; static void ok(boolean b){if(!b)throw new AssertionError("test "+(count+1));count++;}
 public static void main(String[] a)throws Exception{
  Path dir=Files.createTempDirectory("expansion-test-");Path f=dir.resolve("expansion.properties");
  String p=UUID.randomUUID().toString(),p2=UUID.randomUUID().toString();
  long now=10000000;
  var g1=new ExpansionLedger.Goal("iron","donate","IRON_INGOT",4);
  var g2=new ExpansionLedger.Goal("visit","visit","36,72,36,8",1);
  var cycle=new ExpansionLedger.Cycle("week-test","Test","weekly",now-100,now+100,1,"BREAD",4,List.of(g1,g2));
  var db=new ExpansionLedger(f);ok(db.create(cycle));ok(!db.create(cycle));ok(!db.open(cycle,now,0));ok(db.open(cycle,now,1));
  ok(db.reserve(cycle,g1,p,8,now,0).isEmpty());var t=db.reserve(cycle,g1,p,8,now,1).orElseThrow();ok(t.amount()==4);ok(db.reserve(cycle,g1,p2,1,now,1).isEmpty());ok(db.count(cycle,g1)==0);
  db=new ExpansionLedger(f);ok(db.pending().orElseThrow().equals(t));ok(db.resolve(t.id(),true));ok(!db.resolve(t.id(),true));ok(db.count(cycle,g1)==4);ok(db.contribution(cycle,p)==4);
  var credit=new ExpansionLedger.Credit(cycle.key(),g2.id(),p2,"visit-one",1);ok(db.creditBatch(List.of(credit,credit),now,1)==1);ok(db.creditBatch(List.of(credit),now,1)==0);ok(db.complete(cycle));ok(db.contribution(cycle,p2)==1);
  ok(db.beginClaim(cycle,UUID.randomUUID().toString(),now).isEmpty());var r=db.beginClaim(cycle,p,now).orElseThrow();ok(db.receipt(cycle,p).equals("IN_FLIGHT"));ok(db.beginClaim(cycle,p2,now).isEmpty());
  db=new ExpansionLedger(f);ok(db.pending().orElseThrow().equals(r));ok(db.resolve(r.id(),true));ok(db.receipt(cycle,p).equals("DONE"));ok(db.beginClaim(cycle,p,now).isEmpty());var r2=db.beginClaim(cycle,p2,now).orElseThrow();ok(db.resolve(r2.id(),false));ok(db.receipt(cycle,p2).equals("NONE"));ok(db.beginClaim(cycle,p2,now+101+ExpansionLedger.GRACE).isEmpty());
  db.pause(true);ok(db.paused());ok(db.beginClaim(cycle,p2,now).isEmpty());db.pause(false);ok(!db.paused());db.prune(now+30L*86400000);ok(db.cycles().isEmpty());
  Files.delete(f);Files.delete(dir);System.out.println("ExpansionTest PASS "+count);
 }
}