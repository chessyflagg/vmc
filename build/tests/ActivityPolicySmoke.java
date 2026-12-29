package io.wasteland.progression;

import java.nio.file.*;
import java.util.*;

/** Synthetic-only latest weighted activity policy and expiry compensation; no Bukkit or live world. */
public final class ActivityPolicySmoke {
  private static void check(boolean ok, String message) {
    if (!ok) throw new AssertionError(message);
  }
  public static void main(String[] args) throws Exception {
    Path db=Path.of(args[0]).resolve("synthetic-weighted.properties");
    if (Files.exists(db)) throw new IllegalArgumentException("fresh QA only");
    UUID player=new UUID(0,1), other=new UUID(0,2);
    long start=1000, end=5000;
    var infected=new ExpansionLedger.Goal("infected","kill","managed",10);
    var food=new ExpansionLedger.Goal("food","donate","BREAD",20);
    var raw=new ExpansionLedger.Cycle("synthetic-activity","Synthetic activity","weekly",start,end,0,
        "BREAD",1,List.of(infected,food),Map.of("IRON_INGOT",100),Map.of(),0,"");
    var c=ActivityPolicy.freeze(raw,"perimeter");
    check(c.weights().equals(Map.of("infected",75,"food",25)),"freeze weights");
    var ledger=new ExpansionLedger(db);
    check(ledger.create(c),"create");
    check(ledger.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),"infected",player.toString(),"kill-a",4)),start+1,0)==4,"synthetic kill proof");
    check(ledger.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),"infected",player.toString(),"kill-a",4)),start+2,0)==0,"duplicate proof denied");
    var donate=ledger.reserve(c,food,player.toString(),8,start+3,0).orElseThrow();
    check(ledger.resolve(donate.id(),true),"confirmed synthetic donation");
    check(ledger.failurePack(c,player,end-1).isEmpty(),"no compensation before expiry");
    check(ledger.failurePack(c,other,end+1).isEmpty(),"no unrelated recipient");
    var expected=Map.of("BREAD",4,"IRON_INGOT",8); // floor(20% * 40% * 100)=8
    check(ledger.failurePack(c,player,end+1).equals(expected),"bounded compensation");
    var f=ledger.createFailure(c,player,end+1).orElseThrow();
    check(f.pack().equals(expected),"compensation snapshot");
    var claim=ledger.beginClaim(f,player.toString(),end+2).orElseThrow();
    ledger=new ExpansionLedger(db);
    check(ledger.cycle(c.key()).orElseThrow().equals(c),"cold frozen policy");
    check(ledger.pending().orElseThrow().id().equals(claim.id()),"cold pending receipt");
    check(ledger.resolve(claim.id(),false),"failed delivery releases");
    var retry=ledger.beginClaim(f,player.toString(),end+3).orElseThrow();
    check(ledger.resolve(retry.id(),true),"complete compensation retry");
    check(!ledger.claimableFailure(c,player,end+4),"no duplicate compensation");
    check(ledger.beginClaim(f,player.toString(),end+4).isEmpty(),"duplicate claim denied");
    System.out.println("ACTIVITY_POLICY_SMOKE_PASS weighted freeze, bounded compensation, cold retry, duplicate denied");
  }
}
