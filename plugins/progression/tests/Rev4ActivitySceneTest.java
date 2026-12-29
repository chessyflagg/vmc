package io.wasteland.progression;
import java.util.*;
import java.nio.file.*;
import org.bukkit.configuration.file.YamlConfiguration;
public class Rev4ActivitySceneTest {
 static void ok(boolean v,String m){if(!v)throw new AssertionError(m);}
 public static void main(String[] args)throws Exception {
  var cfg=YamlConfiguration.loadConfiguration(Path.of("resources/calendar.yml").toFile());
  var f=cfg.getConfigurationSection("festivals");ok(f!=null&&f.getKeys(false).size()==8,"eight dates");
  Set<String> kinds=new HashSet<>();for(var k:f.getKeys(false)){var gs=f.getConfigurationSection(k+".goals");ok(gs!=null,"goals");
    for(var g:gs.getKeys(false)){var s=gs.getConfigurationSection(g);var v=new ExpansionLedger.Goal(g,s.getString("type"),s.getString("arg"),s.getInt("target"));kinds.add(v.type());}}
  ok(kinds.containsAll(Set.of("visit","donate","kill","harvest","boat")),"distinct actual native types");
  ok(cfg.getString("festivals.dragonboat2027.goals.voyage.type").equals("boat"),"dragon boat voyage");
  var db=new ExpansionLedger(Path.of(args[0]).toAbsolutePath());UUID p=UUID.randomUUID();
  long now=1000000;var c=new ExpansionLedger.Cycle("qa_festival","QA","festival",now,now+200000,0,"GREEN_BANNER",1,List.of(new ExpansionLedger.Goal("harvest","harvest","WHEAT",2),new ExpansionLedger.Goal("voyage","boat","water_chunks",2)),Map.of(),Map.of("GREEN_BANNER",1),6,"GREEN_BANNER");
  ok(db.create(c),"snapshot"); var list=List.of(new ExpansionLedger.Credit(c.key(),"harvest",p.toString(),"harvest-1_70_1",1),new ExpansionLedger.Credit(c.key(),"harvest",p.toString(),"harvest-1_70_1",1),new ExpansionLedger.Credit(c.key(),"voyage",p.toString(),"voyage-1_1",1));
  ok(db.creditBatch(list,now+1,0)==2,"dedup actual proof");
  db=new ExpansionLedger(Path.of(args[0]).toAbsolutePath());ok(db.creditBatch(list,now+2,0)==0,"no repeat across restart");
  ok(db.creditBatch(List.of(new ExpansionLedger.Credit(c.key(),"harvest",p.toString(),"harvest-2_70_1",1),new ExpansionLedger.Credit(c.key(),"voyage",p.toString(),"voyage-2_2",1)),now+3,0)==2&&db.complete(c),"distinct completion");
  ok(Expansion.routeCouponQuantity(c,now)==6,"route equal to six TPA");
  ok(ChapterFieldPolicy.c7(59,43,59,43)&&!ChapterFieldPolicy.c7(200,43,59,43),"camp");
  ok(ChapterFieldPolicy.c12(100,100,88,204,60,140)&&!ChapterFieldPolicy.c12(500,100,88,204,60,140),"escort");
  ok(ChapterFieldPolicy.c14(900,900,-53,34,"NURSE")&&!ChapterFieldPolicy.c14(900,900,-53,34,"NORMAL")&&ChapterFieldPolicy.c14(-53,34,-53,34,"NORMAL"),"specimens and laboratory");
  System.out.println("REV4_FESTIVAL_AND_FIELD_POLICY_PASS");
 }
}
