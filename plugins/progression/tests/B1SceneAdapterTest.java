package io.wasteland.progression;
import java.util.*;

public final class B1SceneAdapterTest {
    static int checks; static final UUID A=new UUID(0,1),B=new UUID(0,2);
    static UUID m(int i){return new UUID(2,i);}
    static void ck(boolean b,String name){checks++;if(!b)throw new AssertionError(name);}
    static void spawn(B1SceneAdapter scene,int first,int count,long now){
        var ids=new ArrayList<UUID>();
        for(int i=first;i<first+count;i++){ids.add(m(i));ck(scene.evidence().add(m(i),20),"actual seeded HP");}
        ck(scene.bindWave(now,List.copyOf(ids)),"verified wave registration");
        ck(scene.controlsBreacher(m(first)),"one explicit breacher");
    }
    static void kill(B1SceneAdapter scene,int mob,UUID actor,long now){
        scene.evidence().hit(m(mob),actor,20);
        ck(scene.evidence().kill(m(mob),actor),"actual killed mob included in shared round");
        ck(scene.verifiedKill(now,m(mob)),"actual kill advances wave");
    }
    public static void main(String[] args){
        var scene=new B1SceneAdapter(Set.of(A,B),0);
        ck(scene.maxLive()==3&&scene.expectedTotal()==6,"max live not total");
        ck(!scene.waveReady(19999)&&scene.waveReady(20000),"native enrollment");
        ck(!scene.bindWave(20000,List.of(m(1),m(2),m(3))),"reject unregistered mobs");
        spawn(scene,1,3,20000);
        ck(!scene.verifiedKill(20000,m(1)),"fake kill does not advance wave");
        kill(scene,1,A,22000);kill(scene,2,A,23000);kill(scene,3,A,24000);
        ck(!scene.complete()&&scene.state().phase()==B1DefenseState.Phase.INTERMISSION,"first wave is not a reward");
        ck(!scene.waveReady(31999)&&scene.waveReady(32000),"real gap");
        spawn(scene,4,3,32000);
        kill(scene,4,B,33000);kill(scene,5,B,34000);kill(scene,6,A,35000);
        ck(scene.complete(),"both real wave receipts required");
        var points=scene.settle().points();
        ck(points.equals(Map.of(A,667,B,333)),"combined actual HP/kills weighted once, not two normalized reward pools");
        ck(scene.settle().repair()==null,"no fabricated repair");
        System.out.println("B1 adapter pure seam checks passed: "+checks);
    }
}

