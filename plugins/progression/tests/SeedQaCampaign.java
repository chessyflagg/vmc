package io.wasteland.progression;
import java.nio.file.*;
public class SeedQaCampaign {
 public static void main(String[] args)throws Exception{
  Path path=Path.of(args[0]).toAbsolutePath().normalize();
  if(!path.toString().endsWith("wasteland-progression-dev/sandbox/plugins/WastelandProgression/world.properties"))throw new IllegalArgumentException("QA path only");
  if(!Files.exists(path))throw new IllegalArgumentException("state not found");
  int era=Integer.parseInt(args[1]);String a="00000000-0000-0000-0000-000000000001",b="00000000-0000-0000-0000-000000000002";
  try(Ledger l=new Ledger(path,Ledger.DEFAULT_ERAS)){
   if(l.view().era()!=era||!l.view().transition().equals("NONE"))throw new IllegalStateException("unexpected era/transition");
   int i=0;for(Ledger.Goal goal:Ledger.DEFAULT_ERAS.get(era).goals()){
    if(goal.donation()){int n=goal.target()/2;var d=l.reserveDonation(era,"qa-"+era+"-"+i+"a",a,goal.key(),n).orElseThrow();l.resolveDonation(d.id(),true);d=l.reserveDonation(era,"qa-"+era+"-"+i+"b",b,goal.key(),goal.target()).orElseThrow();l.resolveDonation(d.id(),true);}
    else l.credit(era,"qa-"+era+"-"+i,b,goal.key(),goal.target());
    i++;
   }
   if(!l.requestAdvance())throw new IllegalStateException("could not request next era");
   System.out.println(l.view());
  }
 }
}