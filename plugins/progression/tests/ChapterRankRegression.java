package io.wasteland.progression.season;
import java.nio.file.*;
import java.util.*;
import static io.wasteland.progression.season.SeasonModels.*;
public final class ChapterRankRegression{
 static void ok(boolean condition,String desc){if(!condition)throw new AssertionError(desc);}
 public static void main(String[] args)throws Exception{
  Path p=Path.of(args[0]);Files.createDirectories(p.getParent());
  var a=QaSeasonFixtureBuilder.SYNTH_ALICE;var b=QaSeasonFixtureBuilder.SYNTH_BOB;var c=QaSeasonFixtureBuilder.SYNTH_CAROL;
  var rules=FrozenChapterRules.freeze("qa-rank",1,1,0,List.of(),List.of(new GoalSpec("main",1,true,"kill",10,100),new GoalSpec("optional",1,false,"kill",1,0)),Map.of("COAL",10));
  try(var sl=SeasonLedger.createNew(p,"qa-rank",rules)){
   sl.creditObservation(1,"optional",c,"a",1);sl.creditObservation(1,"main",a,"b",3);
   byte[] before=Files.readAllBytes(p);var now=sl.previewChapterContributions(1).orElseThrow();
   ok(now.size()==2&&now.get(a).score().num().divide(now.get(a).score().den()).intValue()==30&&now.get(c).score().num().signum()==0,"live exact and optional zero");
   ok(Arrays.equals(before,Files.readAllBytes(p)),"read only");sl.creditObservation(1,"main",b,"c",7);
   var done=sl.previewChapterContributions(1).orElseThrow();ok(done.size()==3&&done.get(a).settled(),"all including optional participant and settled");
   ok(done.get(b).score().compareTo(done.get(a).score())>0,"order");
  }
  try(var sl=SeasonLedger.openExisting(p,"qa-rank")){ok(sl.previewChapterContributions(1).orElseThrow().size()==3,"cold restart");}
  System.out.println("CHAPTER_RANK_PASS 5");
 }
}
