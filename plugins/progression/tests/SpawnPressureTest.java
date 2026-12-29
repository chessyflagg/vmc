package io.wasteland.progression;
public class SpawnPressureTest {
 static int n=0;
 static void check(boolean v,String s){if(!v)throw new AssertionError(s);n++;System.out.println("PASS "+s);}
 public static void main(String[] args){
  var p=new SpawnPressure();var a=new SpawnPressure.Point(31,20,31);var b=new SpawnPressure.Point(33,20,33);var far=new SpawnPressure.Point(70,20,31);var up=new SpawnPressure.Point(31,45,31);
  check(!p.death(a,0),"first");check(!p.death(b,1000),"second across cell");check(p.death(a,2000),"third era I");
  check(p.sheltered(b,2001),"nearby sheltered");check(!p.sheltered(far,2001),"other mine independent");check(!p.sheltered(up,2001),"different height independent");
  check(!p.death(a,5000),"no extension");check(p.sheltered(a,61999),"quiet lasts full 60s");check(!p.sheltered(a,62000),"expires");
  check(!p.death(a,65000),"previous kills consumed");check(!p.death(a,126000),"first aged out");p.setEra(1);for(int i=0;i<3;i++)check(!p.death(a,200000+i),"era II pre-threshold "+i);check(p.death(a,200003),"era II fourth");check(p.sheltered(a,230002),"30s");check(!p.sheltered(a,230003),"era II expiry");p.setEra(2);for(int i=0;i<20;i++)check(!p.death(a,240000+i),"era III no quiet "+i);p.setEra(3);check(!p.death(a,250000),"era IV no quiet");p.setEra(0);check(!p.sheltered(a,250001),"era change clears");
  System.out.println("TOTAL "+n);
 }
}