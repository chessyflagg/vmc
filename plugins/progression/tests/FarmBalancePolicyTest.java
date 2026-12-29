package io.wasteland.progression;
public final class FarmBalancePolicyTest{
 static int n;static void ok(boolean b){n++;if(!b)throw new AssertionError();}
 public static void main(String[] args){for(int global=0;global<=100;global++)for(int limit=0;limit<=100;limit++){int v=FarmBalancePolicy.naturalAllowance(limit,global);ok(v>=0&&v<=limit&&v<=global);if(global>0)ok(v<global);}
 ok(FarmBalancePolicy.naturalAllowance(12,20)==12);ok(FarmBalancePolicy.naturalAllowance(12,10)==8);ok(FarmBalancePolicy.naturalAllowance(16,30)==16);ok(FarmBalancePolicy.naturalAllowance(24,42)==24);ok(FarmBalancePolicy.naturalAllowance(32,55)==32);ok(FarmBalancePolicy.countsAsNatural(null));ok(FarmBalancePolicy.countsAsNatural((byte)1));ok(!FarmBalancePolicy.countsAsNatural((byte)2));ok(FarmBalancePolicy.countsAsNatural((byte)3));
 for(String c:new String[]{"FALL","CRAMMING","SUFFOCATION","DROWNING","VOID","CONTACT"})ok(!FarmBalancePolicy.threatDeath(c));for(String c:new String[]{"LAVA","FIRE","FIRE_TICK","ENTITY_ATTACK","PROJECTILE","MAGIC"})ok(FarmBalancePolicy.threatDeath(c));ok(FarmBalancePolicy.threatDeath(null));System.out.println("FARM_BALANCE_POLICY_QA_OK assertions="+n);}
}