package io.wasteland.progression;

import java.util.*;

public final class B1DefenseStateTest {
    static final UUID A=new UUID(0,1), B=new UUID(0,2), C=new UUID(0,3), D=new UUID(0,4);
    static int checks;
    static void ck(boolean value,String description){checks++;if(!value)throw new AssertionError(description);}
    static UUID mob(int n){return new UUID(1,n);}
    static B1DefenseState make(UUID... ps){return new B1DefenseState(DefensePlan.of(0,ps.length),List.of(ps),0);}
    static List<UUID> mobs(int start,int count){var l=new ArrayList<UUID>();for(int i=0;i<count;i++)l.add(mob(start+i));return l;}
    static void kills(B1DefenseState s,int start,int count,long now){for(UUID id:mobs(start,count))ck(s.verifiedKill(now,id),"valid death");}
    static void charge(B1DefenseState s,UUID id,long now){
        ck(s.observeBreacher(now,id,true,true)==B1DefenseState.Observation.CHARGING,"charge starts");
        ck(s.observeBreacher(now+1000,id,true,true)==B1DefenseState.Observation.CHARGING,"charge continues");
        ck(s.observeBreacher(now+2000,id,true,true)==B1DefenseState.Observation.CHARGING,"charge continues");
    }
    static boolean rejected(Runnable action){try{action.run();return false;}catch(IllegalArgumentException expected){return true;}}
    public static void main(String[] ignored){
        var planSizes=List.of(2,3,4,4);
        for(int n=1;n<=4;n++){var s=make(List.of(A,B,C,D).subList(0,n).toArray(UUID[]::new));ck(s.plan().waves()==2&&s.plan().perWave()==planSizes.get(n-1),"era-I native scale");}
        ck(rejected(()->new B1DefenseState(DefensePlan.of(1,1),List.of(A),0)),"no premature later era");
        var s=make(A);
        ck(!s.startWave(19999,mobs(1,2),mob(1)),"no early spawn");
        ck(!s.startWave(20000,Arrays.asList(mob(1),mob(1)),mob(1)),"no duplicate identities");
        ck(s.startWave(20000,mobs(1,2),mob(1)),"wave 1 begins");
        ck(s.observeBreacher(21000,mob(2),true,true)==B1DefenseState.Observation.NONE,"ordinary zombie cannot harm core");
        ck(!s.beginRepair(21000,A,true),"pristine repair rejected");
        charge(s,mob(1),21000);
        ck(s.observeBreacher(24000,mob(1),true,true)==B1DefenseState.Observation.CORE_HIT&&s.integrity()==2,"observed charge causes single virtual damage");
        ck(s.observeBreacher(29000,mob(1),true,true)==B1DefenseState.Observation.NONE,"cooldown");
        ck(!s.beginRepair(29000,B,true)&&!s.beginRepair(29000,A,false),"remote/unjoined repair rejected");
        ck(s.beginRepair(29000,A,true),"repair starts");
        ck(s.observeRepair(30000,A,true,true)==B1DefenseState.Observation.REPAIR_CANCELLED&&s.integrity()==2,"damage cancels actual repair");
        ck(s.beginRepair(30000,A,true),"cancelled attempt does not consume repair");
        ck(s.observeRepair(31000,A,true,false)==B1DefenseState.Observation.REPAIRING,"repair requires time");
        ck(s.observeRepair(32000,A,true,false)==B1DefenseState.Observation.REPAIRING,"repair requires time");
        ck(s.observeRepair(33000,A,true,false)==B1DefenseState.Observation.REPAIRED&&s.integrity()==3,"one real repair");
        ck(!s.beginRepair(33000,A,true),"duplicate repair rejected");
        kills(s,1,2,34000);
        ck(s.phase()==B1DefenseState.Phase.INTERMISSION&&s.nextWaveAt()==42000,"intermission");
        ck(!s.startWave(41000,mobs(3,2),mob(3)),"gap honored");
        ck(!s.startWave(42000,mobs(1,2),mob(1)),"old mob IDs cannot reenter");
        ck(s.startWave(42000,mobs(3,2),mob(3)),"wave 2");
        kills(s,3,2,43000);
        ck(s.phase()==B1DefenseState.Phase.CLEARED,"solo complete");
        var one=s.settle(Map.of(A,1000));
        ck(one.points().get(A)==1000&&one.repair().actor().equals(A),"solo score conserved");
        ck(s.settle(Map.of(A,1000)).equals(one),"settlement deterministic for idempotent native storage");
        ck(rejected(()->s.settle(Map.of(A,999)))&&rejected(()->s.settle(Map.of(B,1000))),"fake points rejected");
        var team=make(A,B);
        ck(team.startWave(20000,mobs(10,3),mob(10)),"team wave");
        charge(team,mob(10),20000);ck(team.observeBreacher(23000,mob(10),true,true)==B1DefenseState.Observation.CORE_HIT,"team takes damage");
        ck(team.beginRepair(23000,B,true),"teammate repairs");
        ck(team.observeRepair(24000,B,true,false)==B1DefenseState.Observation.REPAIRING,"repair");
        ck(team.observeRepair(25000,B,true,false)==B1DefenseState.Observation.REPAIRING,"repair");
        ck(team.observeRepair(26000,B,true,false)==B1DefenseState.Observation.REPAIRED,"repair complete");
        kills(team,10,3,27000);
        ck(team.startWave(35000,mobs(20,3),mob(20)),"team second wave");kills(team,20,3,36000);
        var support=team.settle(Map.of(A,1000));
        ck(support.points().equals(Map.of(A,950,B,50)),"repair-only share capped below personal 100");
        var split=team.settle(Map.of(A,501,B,499));
        ck(split.points().values().stream().mapToInt(Integer::intValue).sum()==1000&&split.points().get(B)>499,"largest remainder score conserved");
        var dead=make(A);ck(dead.startWave(20000,mobs(30,2),mob(30)),"loss setup");
        charge(dead,mob(30),20000);ck(dead.observeBreacher(23000,mob(30),true,true)==B1DefenseState.Observation.CORE_HIT,"first hit");
        charge(dead,mob(30),29000);ck(dead.observeBreacher(32000,mob(30),true,true)==B1DefenseState.Observation.CORE_HIT&&dead.integrity()==1,"second hit");
        ck(dead.observeBreacher(50000,mob(30),true,true)==B1DefenseState.Observation.NONE,"one breacher cap");
        kills(dead,30,2,51000);ck(dead.startWave(59000,mobs(40,2),mob(40)),"fresh breacher");
        charge(dead,mob(40),59000);ck(dead.observeBreacher(62000,mob(40),true,true)==B1DefenseState.Observation.FAILED&&dead.integrity()==0,"third core damage fails");
        ck(rejected(()->dead.settle(Map.of(A,1000))),"failure cannot settle");
        var lost=make(A);ck(lost.startWave(20000,mobs(50,2),mob(50)),"observation setup");
        ck(lost.observeBreacher(20000,mob(50),true,true)==B1DefenseState.Observation.CHARGING,"initial charge");
        ck(lost.observeBreacher(24000,mob(50),true,true)==B1DefenseState.Observation.CHARGING&&lost.integrity()==3,"gap does not manufacture charge");
        ck(lost.observeBreacher(25000,mob(50),false,true)==B1DefenseState.Observation.FAILED,"unobservable core fails closed");
        var expiry=make(A);expiry.tick(240000);ck(expiry.phase()==B1DefenseState.Phase.FAILED,"4 minute expiry includes enrollment");
        var perfect=make(A);ck(perfect.startWave(20000,mobs(60,2),mob(60)),"perfect wave1");kills(perfect,60,2,21000);ck(perfect.startWave(29000,mobs(70,2),mob(70)),"perfect wave2");kills(perfect,70,2,30000);
        ck(perfect.settle(Map.of(A,1000)).points().equals(Map.of(A,1000))&&perfect.repair().isEmpty(),"no fabricated repair reward");
        System.out.println("B1 defense pure checks passed: "+checks);
    }
}

