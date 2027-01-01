package io.wasteland.progression;
import io.wasteland.progression.api.*;
import org.bukkit.configuration.file.YamlConfiguration;
import java.nio.file.*;
import java.util.*;
public class RegionalWeeklyQA {
 static int n=0;
 static void ck(boolean b,String m){if(!b)throw new AssertionError(m);n++;}
 static RegionSnapshot region(String id,RegionState state,RegionOperationalState op,String tr,boolean pub,String world,int x,int y,int z,boolean ready,String verification){
  return new RegionSnapshot(id,"station",state,op,tr,"",pub,true,world,x,y,z,20,24,0,false,ready,verification);
 }
 static RegionSnapshot r(String id,int[] p,RegionState state,RegionOperationalState op,String tr,boolean pub,String world,boolean ready,String verification){return region(id,state,op,tr,pub,world,p[0],p[1],p[2],ready,verification);}
 public static void main(String[] args)throws Exception{
  Path root=Path.of(args[0]);YamlConfiguration cfg=new YamlConfiguration();cfg.load(root.resolve("rotation.yml").toFile());
  YamlConfiguration reward=new YamlConfiguration();reward.load(root.resolve("loop-rewards.yml").toFile());
  var all=Expansion.templates(cfg,"weekly");
  var gates=RegionalWeeklyPolicy.gates(cfg,all);
  ck(gates.size()==3&&all.size()==9,"normal six plus three gates");
  ck(all.stream().filter(t->!gates.containsKey(t.id())).count()==6,"normal weeklies unaffected");
  for(var t:all){
   String id=gates.get(t.id());if(id==null)continue;
   var survey=t.goals().stream().filter(g->g.id().equals(RegionalWeeklyPolicy.SURVEY)).findFirst().orElseThrow();
   int[] pos=Expansion.position(survey.arg());var normal=RegionOperationalState.ACTIVE;var restored=RegionState.RESTORED;
   ck(RegionalWeeklyPolicy.ready(r(id,pos,restored,normal,"NONE",true,"wasteland",true,"VERIFIED"),id,"wasteland",t),"restored ready");
   ck(RegionalWeeklyPolicy.ready(r(id,pos,restored,normal,"NONE",true,"wasteland",false,"WAITING_UNLOADED"),id,"wasteland",t),"unloaded no force load");
   ck(!RegionalWeeklyPolicy.ready(r(id,pos,RegionState.INVESTIGATING,normal,"NONE",true,"wasteland",true,"VERIFIED"),id,"wasteland",t),"not restored");
   ck(!RegionalWeeklyPolicy.ready(r(id,pos,restored,RegionOperationalState.FAULT_PAUSED,"NONE",true,"wasteland",true,"VERIFIED"),id,"wasteland",t),"fault");
   ck(!RegionalWeeklyPolicy.ready(r(id,pos,restored,normal,"REQUESTED",true,"wasteland",true,"VERIFIED"),id,"wasteland",t),"transition");
   ck(!RegionalWeeklyPolicy.ready(r(id,pos,restored,normal,"NONE",false,"wasteland",true,"VERIFIED"),id,"wasteland",t),"hidden");
   ck(!RegionalWeeklyPolicy.ready(r(id,pos,restored,normal,"NONE",true,"other",true,"VERIFIED"),id,"wasteland",t),"world");
   ck(!RegionalWeeklyPolicy.ready(r(id,pos,restored,normal,"NONE",true,"wasteland",false,"FAULT_MISMATCH"),id,"wasteland",t),"mismatch");
   ck(!RegionalWeeklyPolicy.ready(r(id,pos,restored,normal,"NONE",true,"wasteland",false,"UNVERIFIED_STARTUP"),id,"wasteland",t),"unverified");
   int[] other=pos.clone();other[0]++;
   ck(!RegionalWeeklyPolicy.ready(r(id,other,restored,normal,"NONE",true,"wasteland",true,"VERIFIED"),id,"wasteland",t),"misbound");
   var rw=reward.getConfigurationSection("weekly."+t.id());
   Map<String,Integer> pack=new TreeMap<>(),bonus=new TreeMap<>();
   for(String k:rw.getConfigurationSection("pack").getKeys(false))pack.put(k,rw.getInt("pack."+k));
   for(String k:rw.getConfigurationSection("bonus-pool").getKeys(false))bonus.put(k,rw.getInt("bonus-pool."+k));
   long now=System.currentTimeMillis();
   var c=ActivityPolicy.freeze(new ExpansionLedger.Cycle("week-qa-"+t.id(),t.title(),"weekly",now-10,now+30000,t.era(),"BREAD",4,t.goals(),bonus,pack,rw.getLong("coupons"),""),t.id());
   ck(RegionalWeeklyPolicy.isRegional(c)&&ActivityPolicy.active(c)&&c.weights().values().stream().mapToInt(Integer::intValue).sum()==100,"frozen policy");
   ck(c.goals().stream().anyMatch(g->g.type().equals("kill")&&g.arg().equals("managed_local")),"local kill");
   Path f=Files.createTempFile("region-weekly-qa-",".properties");Files.delete(f);
   try{
    ExpansionLedger ledger=new ExpansionLedger(f);
    ck(ledger.create(c)&&!ledger.create(c),"one cycle");
    var p=UUID.randomUUID().toString();int count=0;
    for(var g:c.goals()){
      if(g.type().equals("donate")){
        var tx=ledger.reserve(c,g,p,g.target(),now,t.era()).orElseThrow();
        ck(ledger.resolve(tx.id(),true),"donation");
      }else{
        var credit=new ExpansionLedger.Credit(c.key(),g.id(),p,"qa-"+g.id(),g.target());
        ck(ledger.creditBatch(List.of(credit),now,t.era())==g.target(),"actual goal progress");
        ck(ledger.creditBatch(List.of(credit),now,t.era())==0,"no repeated credit");
      }
      count++;
    }
    ck(ledger.complete(c)&&ledger.qualified(c,p),"solo completable");
    var delivery=ledger.rewardDelivery(c,p);
    ck(delivery.pack().equals(pack)&&delivery.bonus().equals(bonus),"all earned solo");
    var tx=ledger.beginClaim(c,p,now).orElseThrow();
    ck(ledger.resolve(tx.id(),true),"receipt");
    var reopened=new ExpansionLedger(f);ck(reopened.cycle(c.key()).orElseThrow().equals(c)&&reopened.receipt(c,p).equals("DONE")&&reopened.beginClaim(c,p,now).isEmpty(),"existing frozen claim preserved");
   }finally{Files.deleteIfExists(f);}
  }
  // Missing gate must not accidentally expose a location or create an ungated regional cycle.
  cfg.set("weekly.region_signal_patrol.requires-region",null);
  try{RegionalWeeklyPolicy.gates(cfg,all);throw new AssertionError("missing gate accepted");}catch(IllegalArgumentException expected){n++;}
  System.out.println("RegionalWeeklyQA PASS "+n);
 }
}
