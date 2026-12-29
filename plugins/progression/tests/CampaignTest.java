package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
public final class CampaignTest{
 static int tests=0;static void check(boolean b,String m){if(!b)throw new AssertionError(m);tests++;System.out.println("PASS "+m);}
 static String A="11111111-1111-4111-8111-111111111111",B="22222222-2222-4222-8222-222222222222",C="33333333-3333-4333-8333-333333333333";
 static String event(){return UUID.randomUUID().toString();}
 static void fill(CampaignLedger l,CampaignPlan.Goal g,String p,String n)throws Exception{
  if(g.donation()&&!g.kind().equals("airdrop")){var d=l.reserve(event(),p,n,g.key(),Integer.MAX_VALUE).orElseThrow();check(l.resolveDonation(d.tx(),true),"donation "+g.key());}
  else check(l.credit(new CampaignLedger.Credit(p,n,g.key(),event(),g.target()))>0,"credit "+g.key());
 }
 public static void main(String[] args)throws Exception{
  Path planFile=Path.of(args[0]),state=Path.of(args[1]);CampaignPlan plan=CampaignPlan.read(Files.newInputStream(planFile));
  check(plan.chapters.size()==16&&plan.goals.size()>=60,"16 chapters and long campaign");
  CampaignLedger l=new CampaignLedger(state,plan);
  check(l.era()==0&&l.difficulty()==0&&!l.ready(),"fresh era I");
  var g=plan.goals.get("c1_wood");check(l.open(g)&&!l.open(plan.goals.get("c2_bread")),"chapter dependency");
  check(l.reserve(event(),A,"Alpha","c2_bread",1).isEmpty(),"locked donation rejected");
  check(l.credit(new CampaignLedger.Credit(A,"Alpha",g.key(),event(),1))==0,"raw material cannot use event credit");
  var d=l.reserve(event(),A,"Alpha",g.key(),10).orElseThrow();check(l.pending().isPresent(),"reservation durable");
  check(l.reserve(event(),B,"Beta",g.key(),10).isEmpty(),"pending blocks second donation");
  l.close();l=new CampaignLedger(state,plan);check(l.pending().orElseThrow().tx().equals(d.tx()),"pending survives restart");
  check(l.resolveDonation(d.tx(),false)&&l.count(g.key())==0,"cancel before debit");
  var d2=l.reserve(event(),C,"Charlie",g.key(),1).orElseThrow();check(l.resolveDonation(d2.tx(),true),"tiny contribution");
  var d3=l.reserve(event(),A,"Alpha",g.key(),Integer.MAX_VALUE).orElseThrow();check(d3.amount()==255,"overcap trimmed");
  check(l.resolveDonation(d3.tx(),true)&&l.count(g.key())==256,"exact cap and contribution");
  check(!l.resolveDonation(d3.tx(),true),"duplicate transaction rejected");
  l.pause(true);check(l.reserve(event(),A,"Alpha","c1_stone",10).isEmpty(),"pause blocks mutation");l.pause(false);
  for(int era=0;era<4;era++){
   for(var ch:plan.era(era)){
    check(l.chapterOpen(ch.id()),"chapter "+ch.id()+" opened after prereqs");
    int i=0;
    for(var goal:ch.goals()){
     if(l.count(goal.key())==goal.target())continue;
     String p=i++%3==0?B:A,n=p.equals(B)?"Beta":"Alpha";
     fill(l,goal,p,n);
    }
    check(l.done(ch.id()),"chapter "+ch.id()+" complete");
    if(ch.id()==1){
      check(l.receipt("c1",C).equals("NONE"),"tiny contribution not rewarded");
      check(l.receipt("c1",A).equals("AVAILABLE"),"eligible chapter reward");
      check(l.beginClaim("c1",A),"claim reserved");l.close();l=new CampaignLedger(state,plan);
      check(!l.beginClaim("c1",A),"uncertain receipt not duplicated");
      check(l.resolveClaim("c1",A,true)&&!l.beginClaim("c1",A),"settled receipt not duplicated");
    }
   }
   check(l.ready(),"era "+(era+1)+" ready");
   check(!l.request(C,"Charlie"),"insufficient contribution cannot advance");
   check(l.request(A,"Alpha"),"valid player applies");
   check(!l.request(B,"Beta"),"second request rejected");
   l.close();l=new CampaignLedger(state,plan);
   check(l.transition().equals("REQUESTED"),"request persisted");
   check(l.beginApply(),"apply reserved");
   check(!l.confirm(era,false),"unverified profile not committed");
   l.close();l=new CampaignLedger(state,plan);
   check(l.transition().equals("APPLYING"),"applying survives restart");
   check(l.abort(true)&&l.beginApply(),"rollback to requested and retry");
   check(l.confirm(era,true),"commit transition");
   check(l.era()==era+1&&l.difficulty()==Math.min(era+1,3),"difficulty clamp");
   check(l.pioneer(era).equals(A)&&l.pioneerName(era).equals("Alpha"),"pioneer name and ID retained");
   check(l.receipt("p"+(era+1),A).equals("AVAILABLE"),"pioneer reward");
   check(l.receipt("d"+(era+1),A).equals("AVAILABLE"),"distinguished contributor");
   check(l.selectTitle(A,era)&&!l.selectTitle(B,era),"title ownership");
   check(!l.confirm(era,true),"duplicate transition refused");
  }
  check(l.completed()&&!l.ready()&&l.difficulty()==3,"final era no fifth difficulty");
  check(l.available(A).stream().anyMatch(x->x.equals("p4")),"final reward");
  l.close();l=new CampaignLedger(state,plan);check(l.completed()&&l.title(A).equals("3"),"final cold start");
  l.close();
  boolean mismatch=false;try(var x=new CampaignLedger(state,new CampaignPlan(Files.readString(planFile).replace("256","257")))){}catch(java.io.IOException expected){mismatch=true;}
  check(mismatch,"definition drift rejected");
  System.out.println("TOTAL "+tests);
 }
}
