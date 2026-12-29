package io.wasteland.progression;
import java.nio.file.*;import java.util.*;import java.io.*;
public class LedgerTest {
 static int passed=0;
 static void ok(boolean result,String name){if(!result)throw new AssertionError(name);passed++;System.out.println("PASS "+name);}
 static final String A="00000000-0000-0000-0000-000000000001", B="00000000-0000-0000-0000-000000000002", C="00000000-0000-0000-0000-000000000003";
 static Ledger l(Path p)throws IOException{return new Ledger(p,Ledger.DEFAULT_ERAS);}
 static void donate(Ledger x,int era,String id,String who,String kind,int count)throws IOException{var d=x.reserveDonation(era,id,who,kind,count).orElseThrow();ok(x.resolveDonation(d.id(),true),"commit "+id);}
 public static void main(String[] args)throws Exception{
  Path p=Path.of(args[0]); if(Files.exists(p))throw new IllegalArgumentException("test state already exists");
  try(Ledger x=l(p)){
   ok(x.view().era()==0&&x.view().counts().get("planks")==0,"fresh campaign");
   try{l(p);throw new AssertionError("two writers");}catch(IOException e){ok(true,"single writer lock");}
   donate(x,0,"d1",A,"planks",40);
   ok(x.reserveDonation(0,"d1",A,"planks",40).isEmpty(),"duplicate donation");
   var held=x.reserveDonation(0,"d2",B,"planks",50).orElseThrow();
   ok(held.quantity()==24&&x.view().counts().get("planks")==40,"clamp and no pre-debit credit");
   ok(x.reserveDonation(0,"d3",A,"stone",64).isEmpty(),"pending blocks subsequent donation");
  }
  try(Ledger x=l(p)){
   ok(x.view().pendingDonation().orElseThrow().quantity()==24,"restart mid donation");
   ok(x.resolveDonation("d2",false),"reconcile not debited");
   donate(x,0,"d2",B,"planks",24);
   ok(x.view().counts().get("planks")==64&&x.contributions(0,A).get("planks")==40,"shared late join");
   ok(!x.requestAdvance(),"missing objectives");
   donate(x,0,"d3",A,"stone",64);donate(x,0,"d4",B,"iron",12);
   ok(x.requestAdvance()&&!x.requestAdvance(),"request once");
   ok(!x.beginApply(true,true,true),"blood moon block");
   ok(!x.beginApply(false,false,true),"not dawn block");
   ok(!x.beginApply(true,false,false),"bad profile block");
   x.pause(true);ok(!x.beginApply(true,false,true),"manual pause");x.pause(false);
   ok(x.beginApply(true,false,true),"begin applying");
   ok(!x.confirmApply(0,false),"failed profile readback");
  }
  try(Ledger x=l(p)){
   ok(x.view().transition().equals("APPLYING"),"recovery during profile update");
   ok(!x.abortApply(false)&&x.abortApply(true),"require old profile verification to retry");
   ok(x.beginApply(true,false,true)&&x.confirmApply(0,true)&&!x.confirmApply(0,true),"apply once");
   ok(x.view().era()==1&&x.view().counts().values().stream().allMatch(i->i==0),"no cross-era counters");
   ok(x.reserveDonation(0,"late",A,"iron",1).isEmpty(),"old era denied");
   ok(x.receipt(0,C).isEmpty(),"non contributor no reward");
   ok(x.beginClaim(0,A).isPresent()&&x.beginClaim(0,A).isEmpty(),"claim once");
  }
  try(Ledger x=l(p)){
   ok(x.receipt(0,A).orElseThrow().status().equals("IN_FLIGHT"),"crash during reward claim");
   ok(x.resolveClaim(0,A,true)&&x.beginClaim(0,A).isEmpty(),"confirmed delivery never reissued");
   ok(x.beginClaim(0,B).isPresent()&&x.resolveClaim(0,B,false)&&x.beginClaim(0,B).isPresent()&&x.resolveClaim(0,B,true),"reconcile not delivered");
   ok(x.credit(1,"researchA",A,"power",1)==1&&x.credit(1,"researchA",A,"power",1)==0,"milestone dedup");
   ok(x.credit(1,"irons",A,"iron",64)==0,"no credit without donation");
   donate(x,1,"iron2",A,"iron",64); donate(x,1,"red2",B,"redstone",32); donate(x,1,"copper2",A,"copper",16);
   ok(x.requestAdvance()&&x.beginApply(true,false,true)&&x.confirmApply(1,true),"era II -> III");
   ok(x.credit(2,"frost1",A,"cold_sample",1)==1&&x.credit(2,"frost1",B,"cold_sample",1)==0,"entity dedup");
   ok(x.credit(2,"frost2",B,"cold_sample",50)==7,"goal cap");
   ok(x.credit(2,"ship1",B,"shipment",1)==1&&x.credit(2,"relay1",A,"relay",1)==1,"cross-plugin milestones");
   ok(x.requestAdvance()&&x.beginApply(true,false,true)&&x.confirmApply(2,true)&&!x.requestAdvance(),"final era no endless scaling");
  }
  try(Ledger x=l(p)){ok(x.view().era()==3,"persist final era");}
  // corrupt only separate synthetic copy, never the valid ledger
  Path broken=p.resolveSibling("malformed.properties");Files.writeString(broken,"schema=999\nera=0\n");
  try{l(broken);throw new AssertionError("bad state accepted");}catch(IOException e){ok(Files.readString(broken).startsWith("schema=999"),"refuse corrupt state without resetting");}
  System.out.println("TOTAL "+passed+" passed");
 }
}