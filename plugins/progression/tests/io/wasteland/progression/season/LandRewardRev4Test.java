package io.wasteland.progression.season;
import java.util.*;
import java.math.BigInteger;
import io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
import io.wasteland.progression.season.LandRewardAllocator.Candidate;
public final class LandRewardRev4Test {
 static UUID id(int n){return new UUID(0,n);}
 static Candidate c(int n,int score,int base,long pending){return new Candidate(id(n),new RationalScore(BigInteger.valueOf(score),BigInteger.ONE),0,base,pending);}
 static void check(boolean ok,String msg){if(!ok) throw new AssertionError(msg);}
 public static void main(String[] args){
  var equal=List.of(c(1,20,9,0),c(2,20,9,0),c(3,20,9,0),c(4,20,9,0),c(5,20,9,0));
  var a=LandRewardAllocator.compute(0,equal);
  check(a.total()==5 && a.unallocated()==0 && a.units().values().stream().allMatch(x->x==1),"all five early contributors");
  var b=LandRewardAllocator.compute(1,List.of(c(1,35,9,0),c(2,25,9,0),c(3,20,9,0),c(4,10,9,0),c(5,10,9,0)));
  check(b.units().equals(Map.of(id(1),2,id(2),1,id(3),1,id(4),1,id(5),1)),"decaying rank awards");
  var solo=LandRewardAllocator.compute(0,List.of(c(1,100,9,0)));
  check(solo.total()==1 && solo.unallocated()==4,"no inflation in solo");
  var capped=LandRewardAllocator.compute(3,List.of(c(1,25,24,0),c(2,20,9,0),c(3,15,9,0),c(4,10,9,0),c(5,10,9,0),c(6,10,9,0),c(7,10,9,0)));
  check(capped.total()==8 && capped.units().get(id(1))==1 && capped.units().containsKey(id(5)),"partial cap redistribution");
  var full=LandRewardAllocator.compute(2,List.of(c(1,40,25,0),c(2,20,9,0),c(3,10,9,0),c(4,10,9,0),c(5,10,9,0),c(6,10,9,0)));
  check(!full.units().containsKey(id(1))&&full.units().containsKey(id(6)),"skip full cap and honor later rank");
  var low=LandRewardAllocator.compute(0,List.of(c(1,91,9,0),c(2,9,9,0)));
  check(!low.units().containsKey(id(2)),"exact ten point gate");
  var pending=LandRewardAllocator.compute(0,List.of(c(1,100,9,16)));
  check(pending.total()==0,"unreflected headroom at cap");
  System.out.println("LAND_REV4_POLICY_PASS 7");
 }
}
