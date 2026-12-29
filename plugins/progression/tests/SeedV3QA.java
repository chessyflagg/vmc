package io.wasteland.progression;
import java.nio.file.*;
import java.util.*;
public final class SeedV3QA{
 static String A="0cde60b6-c250-3ea3-ac06-96f762cddea0",B="86aba9fa-89e1-3921-862e-8f661287e8ef";
 static String event(){return UUID.randomUUID().toString();}
 static void fill(CampaignLedger l,CampaignPlan.Goal g,int n,String u,String name)throws Exception{
  if(n<=0)return;
  if(g.donation()&&!g.kind().equals("airdrop")){var d=l.reserve(event(),u,name,g.key(),n).orElseThrow();if(!l.resolveDonation(d.tx(),true))throw new IllegalStateException();}
  else if(l.credit(new CampaignLedger.Credit(u,name,g.key(),event(),n))!=n)throw new IllegalStateException("seed "+g.key());
 }
 static void make(CampaignPlan p,Path file,int to,Map<String,Integer> remainder)throws Exception{
  try(var l=new CampaignLedger(file,p)){
   for(int e=0;e<=to;e++){
    int i=0;
    for(var c:p.era(e))for(var g:c.goals()){
     if(!l.open(g))continue;
     int rem=e==to?remainder.getOrDefault(g.key(),0):0;
     String u=(i++%4==0)?B:A;fill(l,g,g.target()-rem,u,u.equals(A)?"V3QA_A":"V3QA_B");
    }
    if(e<to){if(!l.ready()||!l.request(A,"V3QA_A")||!l.beginApply()||!l.confirm(e,true))throw new IllegalStateException("seed advance");}
   }
   System.out.println(file.getFileName()+" era="+l.era()+" ready="+l.ready());
  }
 }
 public static void main(String[] a)throws Exception{
  CampaignPlan p=CampaignPlan.read(Files.newInputStream(Path.of(a[0])));Path dir=Path.of(a[1]);Files.createDirectories(dir);
  make(p,dir.resolve("stage1.properties"),0,Map.of("c4_compass",1));
  make(p,dir.resolve("tech.properties"),1,Map.of("c5_machine",1,"c5_board",2));
  make(p,dir.resolve("stage2.properties"),1,Map.of("c8_airdrop",1,"c8_voyage",1));
  make(p,dir.resolve("frost.properties"),2,Map.of("c11_frost",1));
  make(p,dir.resolve("stage3.properties"),2,Map.of("c12_patrol",1));
  make(p,dir.resolve("stage4.properties"),3,Map.of("c16_defense",1));
 }
}
