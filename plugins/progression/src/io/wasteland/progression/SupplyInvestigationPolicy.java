package io.wasteland.progression;
import java.util.*;
import java.util.function.ToIntFunction;
/** Frozen v2 contract: only new roadwatch action slots; all earlier snapshots use their original rules. */
final class SupplyInvestigationPolicy {
    static final String TEMPLATE="supply_investigation", TITLE="失联补给调查", SITE="old_signal_station";
    static final String CLUE="i2_clue", COMBAT="i2_intercept", RECOVER="i2_recover", NEAR="36,72,36,8", ARENA="36,72,36,12";
    static final int SCORE=1000, PERSONAL_MIN=100, MOB_COUNT=3;
    static final long JOIN_MS=20000L, BATTLE_MS=240000L, START_MIN_MS=JOIN_MS+BATTLE_MS+60000L;
    static boolean validGoals(List<ExpansionLedger.Goal> g,Map<String,Integer> weights){
        return g.equals(List.of(new ExpansionLedger.Goal(CLUE,"action",NEAR,1),new ExpansionLedger.Goal(COMBAT,"combat",ARENA,SCORE),new ExpansionLedger.Goal(RECOVER,"action",NEAR,1)))&&weights.equals(Map.of(CLUE,20,COMBAT,60,RECOVER,20));
    }
    static boolean isCycle(ExpansionLedger.Cycle c){return c!=null&&"incident".equals(c.category())&&TITLE.equals(c.title())&&ActivityPolicy.V2.equals(c.policy())&&validGoals(c.goals(),c.weights());}
    static boolean qualified(ExpansionLedger.Cycle c,ToIntFunction<ExpansionLedger.Goal> n){return isCycle(c)&&(n.applyAsInt(c.goals().get(1))>=PERSONAL_MIN||n.applyAsInt(c.goals().get(0))==1&&n.applyAsInt(c.goals().get(2))==1);}
    static boolean chosen(long slot,int regularCount){return regularCount>0&&Math.floorMod(Math.floorDiv(slot,regularCount),2)==0;}
    static String label(String id){return switch(id){case CLUE->"调查失联线索";case COMBAT->"拦截感染者 · 现场报名";case RECOVER->"回收补给 · 战斗后登记";default->"";};}
}
