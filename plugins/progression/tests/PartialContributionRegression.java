package io.wasteland.progression.season;
import java.util.*;
import java.math.BigInteger;
import static io.wasteland.progression.season.SeasonModels.*;
import static io.wasteland.progression.season.TypedChapterRewardModels.*;
public class PartialContributionRegression{
    static void ok(boolean b,String m){if(!b)throw new AssertionError(m);}
    static RationalScore sum(List<ContributionLine> lines){return lines.stream().map(ContributionLine::score).reduce(new RationalScore(BigInteger.ZERO,BigInteger.ONE),RationalScore::add);}
    static RationalScore of(long n,long d){return new RationalScore(BigInteger.valueOf(n),BigInteger.valueOf(d));}
    public static void main(String[] args){
        UUID a=UUID.randomUUID(),b=UUID.randomUUID();
        var rules=FrozenChapterRules.freeze("preview",1,1,0,List.of(),List.of(
            new GoalSpec("kill",1,true,"kill",12,40),new GoalSpec("defend",2,true,"visit",1,60),
            new GoalSpec("optional",1,false,"visit",1,0)),Map.of("COAL",64));
        var partial=Map.of("kill",Map.of(a,3),"optional",Map.of(a,1));
        var pa=partialContributionLines(rules,partial,Map.of(),a);
        ok(sum(pa).equals(of(10,1))&&qualifyTier(sum(pa).num(),sum(pa).den())==TierQualification.TIER_10,"exact 10 and optional zero");
        ok(sum(partialContributionLines(rules,partial,Map.of(),b)).equals(of(0,1)),"no fabricated contribution");
        var full=Map.of("kill",Map.of(a,3,b,9),"optional",Map.of(a,1));var shared=Map.of("defend",Map.of(a,1,b,2));
        var settled=settleChapterExactWithSharedWeights(rules,full,shared);
        for(UUID id:List.of(a,b)){
            var expected=settled.get(id);var prospective=sum(partialContributionLines(rules,full,shared,id));
            ok(prospective.equals(new RationalScore(expected.scoreNum(),expected.scoreDen())),"same as actual settlement");
        }
        var near=FrozenChapterRules.freeze("preview",1,1,0,List.of(),List.of(new GoalSpec("many",1,true,"kill",100000,100)),Map.of("COAL",1));
        var x=sum(partialContributionLines(near,Map.of("many",Map.of(a,34999)),Map.of(),a));
        ok(x.equals(of(34999,1000))&&qualifyTier(x.num(),x.den())==TierQualification.TIER_10,"not rounded to 35");
        var y=sum(partialContributionLines(near,Map.of("many",Map.of(a,35000)),Map.of(),a));
        ok(qualifyTier(y.num(),y.den())==TierQualification.TIER_35,"exact 35");
        System.out.println("PARTIAL_SCORE_PASS 6");
    }
}