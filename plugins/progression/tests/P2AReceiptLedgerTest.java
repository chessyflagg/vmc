package io.wasteland.progression;
import java.nio.file.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.math.*;
import java.util.*;
import java.util.concurrent.*;
public class P2AReceiptLedgerTest {
 static int n;
 static void ok(boolean p,String m){n++;if(!p)throw new AssertionError(m);}
 interface X{void run() throws Exception;}
 static void rejects(Class<? extends Throwable> c,X x,String msg){try{x.run();}catch(Throwable e){ok(c.isInstance(e),"expected "+c+" but "+e.getClass()+" on "+msg);return;}throw new AssertionError("accepted "+msg);}
 static UUID id(int n){return new UUID(1,n);}
 static Map<UUID,Integer> m(int... a){var x=new LinkedHashMap<UUID,Integer>();for(int i=0;i<a.length;i+=2)x.put(id(a[i]),a[i+1]);return x;}
 static P2APlan load(Path d)throws Exception{try(var a=Files.newInputStream(d.resolve("campaign-sanitized.tsv"));var b=Files.newInputStream(d.resolve("p2a-weights.tsv"));var c=Files.newInputStream(d.resolve("p2a-pools.tsv"));var e=Files.newInputStream(d.resolve("p2a-choices.tsv"))){return P2APlan.read(a,b,c,e);}}
 static P2AAllocation.Settlement s1(P2APlan p){var m=new LinkedHashMap<String,Map<UUID,Integer>>();m.put("c1_wood",m(1,37,2,179,5,40));m.put("c1_stone",m(1,384));m.put("c1_coal",m(1,64));m.put("c1_torch",m(1,80,4,16));m.put("c1_camp",m(3,1));return P2AAllocation.settle(p,1,m);}
 static P2AAllocation.Settlement solo(P2APlan p,int ch){var m=new LinkedHashMap<String,Map<UUID,Integer>>();for(var g:p.chapter(ch).goals())m.put(g.id(),m(1,g.target()));return P2AAllocation.settle(p,ch,m);}
 static void state(P2AReceiptLedger l,int ch,int player,P2AReceiptLedger.Status status){ok(l.receipt(ch,id(player)).orElseThrow().status()==status,"state "+ch+"/"+player+" "+status);}
 public static void main(String[] a)throws Exception{
  Path root=Path.of(a[0]).toRealPath(), dir=Files.createTempDirectory(root,"receipt-QA-");P2APlan p=load(Path.of(a[1]));var s=s1(p);Path f=dir.resolve("receipts.dat");boolean success=false;
  try {
  rejects(P2AReceiptLedger.LedgerException.class,()->P2AReceiptLedger.openExisting(f),"missing");
  ok(!Files.exists(f),"missing not recreated");
  try(var l=P2AReceiptLedger.createNew(f)){
   ok(l.chapterCount()==0,"empty");rejects(P2AReceiptLedger.LedgerException.class,()->P2AReceiptLedger.createNew(f),"already exists");
   rejects(P2AReceiptLedger.LedgerException.class,()->P2AReceiptLedger.openExisting(f),"lock");
   ok(l.commitSettlement(s),"commit");byte[] before=Files.readAllBytes(f);ok(!l.commitSettlement(s),"idempotent");ok(Arrays.equals(before,Files.readAllBytes(f)),"no rewrite identical");rejects(IllegalArgumentException.class,()->l.commitSettlement(solo(p,1)),"reprice");
   for(int i=1;i<=5;i++)state(l,1,i,P2AReceiptLedger.Status.AVAILABLE);
   ok(l.beginClaim(1,id(1),null).isEmpty(),"choice required");ok(l.beginClaim(1,id(3),"equipment").isEmpty(),"choice forbidden");
   ok(l.beginClaim(1,id(999),"engineering").isEmpty(),"unknown");ok(l.beginClaim(1,id(1),"invalid").isEmpty(),"unknown choice");
   var claim=l.beginClaim(1,id(1),"equipment").orElseThrow();ok(claim.delivery().get("IRON_CHESTPLATE")==1,"actual equipment");state(l,1,1,P2AReceiptLedger.Status.IN_FLIGHT);
   ok(l.beginClaim(1,id(1),"equipment").isEmpty(),"duplicate blocked");ok(l.inFlight().size()==1,"pending only");ok(l.available(id(1)).isEmpty(),"pending not available");ok(l.commitSettlement(solo(p,2)),"second chapter while inflight");
  }
  try(var l=P2AReceiptLedger.openExisting(f)){
   state(l,1,1,P2AReceiptLedger.Status.IN_FLIGHT);ok(l.inFlight().size()==1,"survives restart");ok(l.beginClaim(1,id(1),"equipment").isEmpty(),"no auto resend");
   ok(l.resolveClaim(1,id(1),false),"manual not delivered");state(l,1,1,P2AReceiptLedger.Status.AVAILABLE);ok(l.beginClaim(1,id(1),"engineering").isEmpty(),"locked choice");
   var c=l.beginClaim(1,id(1),"equipment").orElseThrow();ok(c.delivery().get("IRON_CHESTPLATE")==1,"locked delivery");ok(l.resolveClaim(1,id(1),true),"manual delivered");state(l,1,1,P2AReceiptLedger.Status.DONE);ok(!l.resolveClaim(1,id(1),false),"done immutable");ok(l.beginClaim(1,id(1),"equipment").isEmpty(),"done no duplicate");
   ok(l.beginClaim(1,id(3),null).isPresent(),"low contribution basic claim");ok(l.resolveClaim(1,id(3),true),"low complete");
   ExecutorService e=Executors.newFixedThreadPool(8);try{List<Future<Boolean>> w=new ArrayList<>();for(int i=0;i<32;i++)w.add(e.submit(()->l.beginClaim(1,id(2),"engineering").isPresent()));int wins=0;for(var v:w)if(v.get())wins++;ok(wins==1,"concurrent claim one winner");}finally{e.shutdownNow();}
   state(l,1,2,P2AReceiptLedger.Status.IN_FLIGHT);
   ok(l.resolveClaim(1,id(2),true),"resolve concurrent");
  }
  try(var l=P2AReceiptLedger.openExisting(f)){state(l,1,1,P2AReceiptLedger.Status.DONE);state(l,1,2,P2AReceiptLedger.Status.DONE);state(l,1,3,P2AReceiptLedger.Status.DONE);ok(l.settlement(1).orElseThrow().snapshotSha256().equals(s.snapshotSha256()),"exact roundtrip");ok(!l.commitSettlement(s),"no repricing after recovery");for(int i=3;i<=16;i++)ok(l.commitSettlement(solo(p,i)),"all chapters");ok(l.chapterCount()==16,"16 chapters");}
  byte[] clean=Files.readAllBytes(f);
  byte[] tamper=clean.clone();tamper[10]^=1;Files.write(f,tamper);rejects(P2AReceiptLedger.LedgerException.class,()->P2AReceiptLedger.openExisting(f),"tampered sha");ok(Arrays.equals(tamper,Files.readAllBytes(f)),"tamper unmodified");
  Files.write(f,Arrays.copyOf(clean,clean.length-3));rejects(P2AReceiptLedger.LedgerException.class,()->P2AReceiptLedger.openExisting(f),"truncate");Files.write(f,clean);
  try(var l=P2AReceiptLedger.openExisting(f)){Files.createDirectory(dir.resolve("receipts.dat.tmp"));rejects(P2AReceiptLedger.LedgerFaultException.class,()->l.beginClaim(1,id(4),null),"blocked temp IO");ok(l.fault().isPresent(),"fault sticky");ok(Arrays.equals(clean,Files.readAllBytes(f)),"old disk intact");rejects(P2AReceiptLedger.LedgerFaultException.class,()->l.beginClaim(1,id(5),null),"sticky");}
  Files.delete(dir.resolve("receipts.dat.tmp"));
  try(var l=P2AReceiptLedger.openExisting(f)){state(l,1,4,P2AReceiptLedger.Status.AVAILABLE);Files.delete(f);rejects(P2AReceiptLedger.LedgerFaultException.class,()->l.beginClaim(1,id(4),null),"external removal");ok(!Files.exists(f),"must not recreate");}
  Files.write(f,clean);
  try(var l=P2AReceiptLedger.openExisting(f)){Files.write(f,tamper);rejects(P2AReceiptLedger.LedgerFaultException.class,()->l.beginClaim(1,id(4),null),"external corrupt edit");ok(Arrays.equals(tamper,Files.readAllBytes(f)),"must not overwrite corrupted edit");}
  Files.write(f,clean);
  long st=System.nanoTime();try(var l=P2AReceiptLedger.openExisting(f)){ok(l.chapterCount()==16,"all reopen");ok(l.beginClaim(1,id(4),null).isPresent(),"healthy reopen");ok(l.resolveClaim(1,id(4),true),"done");}
  System.out.println("P2A_RECEIPTS_QA_OK assertions="+n+" fileBytes="+Files.size(f)+" readAndTwoWritesMs="+(System.nanoTime()-st)/1e6);
  success=true;
  }finally{if(success&&dir.getParent().equals(root)&&dir.getFileName().toString().startsWith("receipt-QA-")){try(var files=Files.walk(dir)){for(var x:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(x);}}else System.out.println("fixture preserved for review");}
 }
}