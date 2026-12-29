package io.wasteland.progression;
import java.nio.file.*;import java.io.*;import java.util.*;
public final class P2ACampaignBridgeTest{
 static int n;static void ok(boolean a,String s){n++;if(!a)throw new AssertionError(s);}
 public static void main(String[] a)throws Exception{
  Path root=Path.of(a[0]);Path cfg=Path.of(a[1]);Path legacy=root.resolve("legacy.properties"),reward=root.resolve("p2a.ledger");
  CampaignPlan old=CampaignPlan.read(Files.newInputStream(cfg.resolve("campaign.tsv")));
  P2APlan plan;try(var c=Files.newInputStream(cfg.resolve("campaign.tsv"));var w=Files.newInputStream(cfg.resolve("p2a-weights.tsv"));var p=Files.newInputStream(cfg.resolve("p2a-pools.tsv"));var h=Files.newInputStream(cfg.resolve("p2a-choices.tsv"))){plan=P2APlan.read(c,w,p,h);}
  String u=new UUID(1,1).toString(),v=new UUID(1,2).toString();
  try(var l=new CampaignLedger(legacy,old)){
   try{l.chapterContributions(1);throw new AssertionError("open chapter");}catch(IllegalArgumentException e){n++;}
   int i=0;for(var g:old.chapter(1).goals()){
    if(g.donation()){var who=g.key().equals("c1_wood")?v:u;var d=l.reserve("tx"+(++i),who,"QA_Test",g.key(),g.target()+5).orElseThrow();ok(d.amount()==g.target(),"clamp");ok(l.resolveDonation(d.tx(),true),"commit old");}
    else ok(l.credit(new CampaignLedger.Credit(u,"QA_Test",g.key(),"event"+(++i),g.target()))==g.target(),"credit");
   }
   ok(l.done(1),"done1");ok(l.receipt("c1",u).equals("AVAILABLE")&&l.receipt("c1",v).equals("AVAILABLE"),"legacy rewards intact");
   byte[] legacyBytes=Files.readAllBytes(legacy);var c=l.chapterContributions(1);ok(Arrays.equals(legacyBytes,Files.readAllBytes(legacy)),"read-only snapshot");
   var s=P2AAllocation.settle(plan,1,c);try(var r=P2AReceiptLedger.createNew(reward)){ok(r.commitSettlement(s),"new independent");ok(!r.commitSettlement(s),"no twice");}
   ok(Arrays.equals(legacyBytes,Files.readAllBytes(legacy)),"old untouched");
   ok(l.beginClaim("c1",u),"legacy begin");ok(l.resolveClaim("c1",u,true),"legacy done");
   byte[] oldClaimed=Files.readAllBytes(legacy);try(var r=P2AReceiptLedger.openExisting(reward)){ok(r.receipt(1,UUID.fromString(u)).orElseThrow().status()==P2AReceiptLedger.Status.AVAILABLE,"new remains distinct");ok(!r.commitSettlement(P2AAllocation.settle(plan,1,l.chapterContributions(1))),"history independent of old claim");}
   ok(Arrays.equals(oldClaimed,Files.readAllBytes(legacy)),"new read does not alter old claimed status");
  }
  System.out.println("P2A_CAMPAIGN_BRIDGE_OK assertions="+n);
 }
}