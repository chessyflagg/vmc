package io.wasteland.tpguard;
import java.util.UUID;
public class CampStateTest {
    static void check(boolean b,String s){if(!b)throw new AssertionError(s);}
    public static void main(String[] args){
        UUID w=UUID.randomUUID();
        CampState s=new CampState(w,1.5,65,2.5,0,0,1,0);
        check(s.freeLeft()==4&&s.resetCost()==0,"first placement consumes one free set");
        for(int i=1;i<=5;i++){s=new CampState(w,1.5,65,2.5,0,0,i,0); check(s.resetCost()==(i<5?0:55),"free boundary "+i);}
        check(s.sameBlock(w,1.8,65.1,2.9),"same block");check(!s.sameBlock(w,2.0,65,2.5),"new block");check(!s.sameBlock(UUID.randomUUID(),1.5,65,2.5),"different world");
        CampState c=s.cooldown(1000);check(c.ready()==301000&&c.cooldownSeconds(1000)==300,"5m cooldown");
        check(c.cooldownSeconds(300999)==1&&c.cooldownSeconds(301000)==0,"cooldown exact boundary");
        check(CampState.decode(c.encode()).equals(c),"persistent record roundtrip");
        check(CampState.decode(null)==null,"new player");try{CampState.decode("invalid");throw new AssertionError("invalid state accepted");}catch(IllegalArgumentException expected){}
        System.out.println("CAMP_STATE_TEST_OK");
    }
}
