package io.wasteland.progression;
import java.util.*;
import java.util.function.ToIntFunction;
/** Exact, frozen A2 rule family. No broad action/donation credit is permitted. */
final class WirelessRescuePolicy {
    static final String TEMPLATE="wireless_rescue", TITLE="无线电求救 · 紧急救援行动";
    static final String SIGNAL="i2_rescue_signal", COMBAT="i2_rescue_battle", FOOD="i2_rescue_food", MEDICINE="i2_rescue_medicine", EVAC="i2_rescue_evac";
    static final String NEAR=SupplyInvestigationPolicy.NEAR, ARENA=SupplyInvestigationPolicy.ARENA;
    static final int SCORE=1000, PERSONAL_MIN=100, FOOD_COUNT=8, MEDICINE_COUNT=4;
    static final long START_MIN_MS=480000L;
    static List<ExpansionLedger.Goal> goals(){return List.of(new ExpansionLedger.Goal(SIGNAL,"action",NEAR,1),
        new ExpansionLedger.Goal(COMBAT,"combat",ARENA,SCORE),new ExpansionLedger.Goal(FOOD,"donate","BAKED_POTATO",FOOD_COUNT),
        new ExpansionLedger.Goal(MEDICINE,"donate","GLASS_BOTTLE",MEDICINE_COUNT),new ExpansionLedger.Goal(EVAC,"action",NEAR,1));}
    static Map<String,Integer> weights(){return Map.of(SIGNAL,15,COMBAT,45,FOOD,12,MEDICINE,13,EVAC,15);}
    static boolean validGoals(List<ExpansionLedger.Goal> goals,Map<String,Integer> weights){return goals.equals(goals())&&weights.equals(weights());}
    static boolean isCycle(ExpansionLedger.Cycle c){return c!=null&&"incident".equals(c.category())&&TITLE.equals(c.title())&&ActivityPolicy.V2.equals(c.policy())&&validGoals(c.goals(),c.weights());}
    static boolean donationGoal(ExpansionLedger.Goal g){return g!=null&&(g.equals(goals().get(2))||g.equals(goals().get(3)));}
    static boolean qualified(ExpansionLedger.Cycle c,ToIntFunction<ExpansionLedger.Goal> n){
        if(!isCycle(c))return false;var g=c.goals();
        int battle=n.applyAsInt(g.get(1)),donated=n.applyAsInt(g.get(2))+n.applyAsInt(g.get(3));
        return battle>=PERSONAL_MIN||donated>=4||n.applyAsInt(g.get(0))==1&&n.applyAsInt(g.get(4))==1&&battle+donated>0;
    }
    static String label(String id){return switch(id){case SIGNAL->"接通求救广播";case COMBAT->"清理感染者 · 现场报名";case EVAC->"现场撤离确认";default->"";};}
    static boolean isView(Expansion.ActivityView a){return a!=null&&a.title().equals(TITLE)&&a.goals().stream().anyMatch(g->g.id().equals(SIGNAL));}
    static boolean chosen(long slot,int regularCount){return SupplyInvestigationPolicy.chosen(slot,regularCount);}
}
