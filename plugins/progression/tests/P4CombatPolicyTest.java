package io.wasteland.progression;
public final class P4CombatPolicyTest {
 static void eq(double a,double b){if(Math.abs(a-b)>1e-9) throw new AssertionError(a+" != "+b);}
 public static void main(String[] args){
   eq(P4CombatPolicy.vampireBladeDamage(5.5,.30,2),7.15);
   eq(P4CombatPolicy.vampireBladeDamage(10,.30,2),12);
   eq(P4CombatPolicy.vampireBladeDamage(0,.30,2),0);
   for(int i=0;i<=4;i++) eq(P4CombatPolicy.slimeSteelMultiplier(i,.03,4),1-i*.03);
   eq(P4CombatPolicy.slimeSteelMultiplier(5,.03,4),.88);
   System.out.println("P4_COMBAT_POLICY_PASS");
 }
}
