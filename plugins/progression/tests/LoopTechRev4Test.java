package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;
import com.google.gson.*;
import io.wasteland.progression.season.*;
import io.wasteland.progression.season.TechBoxRewardModels.*;
public class LoopTechRev4Test {
 static void ok(boolean x,String m){if(!x)throw new AssertionError(m);}
 public static void main(String[] a)throws Exception{
  var root=JsonParser.parseString(Files.readString(Path.of("p3-season/approved-rewards.json"))).getAsJsonObject();
  FrozenTechBox box=null;
  for(var e: root.getAsJsonArray("chapters")){
   var sp=TypedChapterRewardModels.parseFrozenRewardSpec(e.getAsJsonObject().get("overlay").getAsString()).orElseThrow();
   for(var c:sp.tier35Choices())if(c.techBox()!=null){box=c.techBox();break;}
   if(box!=null)break;
  }
  ok(box!=null,"actual frozen catalog");
  Path f=Path.of(a[0]);ok(!Files.exists(f),"new synthetic file");var db=new ExpansionLedger(f);
  UUID uid=UUID.randomUUID(), stranger=UUID.randomUUID();long now=1000000;
  var items=new ArrayList<BoxItem>();for(Category c:Category.values())items.addAll(box.items(c));
  ok(!items.isEmpty(),"approved items");var components=box.items(Category.COMPONENT);
  ok(!components.isEmpty(),"component pool");ok(items.stream().anyMatch(x->x.category()!=Category.COMPONENT),"advanced pool");
  for(int i=0;i<3;i++){
    var c=new ExpansionLedger.Cycle("weekly_"+i,"QA","weekly",now,now+100000,0,"BREAD",2,List.of(new ExpansionLedger.Goal("k","kill","ZOMBIE",2)),Map.of(),Map.of("BREAD",2),2,"");
    ok(db.create(c),"cycle");
    ok(!db.issueLoopBox(c,uid,now,0,box.specSha256()),"not completed");
    ok(db.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),"k",uid.toString(),"evt_"+i,2)),now+1,0)==2,"actual contribution");
    var txn=db.beginClaim(c,uid.toString(),now+2).orElseThrow();ok(db.resolve(txn.id(),true),"actual DONE");
    ok(!db.issueLoopBox(c,stranger,now,0,box.specSha256()),"no stranger");
    ok(!db.issueLoopBox(c,uid,now+1,0,box.specSha256()),"preactivation");
    ok(db.issueLoopBox(c,uid,now,0,box.specSha256()),"issue after own DONE");
    ok(!db.issueLoopBox(c,uid,now,0,box.specSha256()),"no duplicate");
    ok(Expansion.routeCouponQuantity(c,now)==2,"weekly two routes");
    var rec=db.loopBoxes(uid).getFirst();
    int pity=db.loopBoxPity(uid);ok(pity==i,"persist pity");
    var s=TechBoxRewardModels.select(box,i<2?components:items,pity,0);
    ok(i<2?s.category()==Category.COMPONENT:s.guaranteed()&&s.category()!=Category.COMPONENT,"third guarantee");
    ok(LoopTechBoxService.validResult(box,s.lines()),"real frozen pool");
    String line=String.join(",",s.lines().stream().map(x->x.kind().name()+":"+x.id()+":"+x.qty()).toList());
    ok(db.lockLoopBox(uid,rec,line,pity,s.pityAfter()),"lock roll");
    ok(!db.lockLoopBox(uid,rec,line,pity,s.pityAfter()),"no reroll");
    rec=db.loopBoxes(uid).getFirst();ok(db.changeLoopBox(uid,rec,"IN_FLIGHT"),"reserve");
    db=new ExpansionLedger(f);rec=db.loopBoxes(uid).getFirst();ok(rec.status().equals("IN_FLIGHT")&&rec.lines().equals(line),"cold result");
    ok(db.changeLoopBox(uid,rec,"DONE"),"finish");
    ok(db.loopBoxes(uid).isEmpty(),"no replay");
  }
  ok(db.loopBoxPity(uid)==0,"pity reset");
  ok(TechBoxRewardModels.select(box,List.of(),2,0).pityAfter()==2,"empty eligible preserves pity");
  System.out.println("LOOP_TECH_REV4_RECEIPT_PITY_PASS actual approved catalog, 3 own weekly receipts");
 }
}
