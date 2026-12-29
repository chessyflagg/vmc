package io.wasteland.progression;
public class NicknameCommandRouteTest{
 public static void main(String[] a){
  if(NicknameService.claimTarget(new String[]{"/claim","member","invite","demo"})!=3)throw new AssertionError("invite");
  for(String[] x:new String[][]{{"/claim","accept"},{"","claim","member","invite","demo"},{"/claim","member","remove","demo"},{"/op","demo"},{"/claim","member","invite","demo","extra"}})if(NicknameService.claimTarget(x)!=-1)throw new AssertionError("unsafe rewrite");
  System.out.println("NICKNAME_CLAIM_ROUTE_PASS");
 }
}
