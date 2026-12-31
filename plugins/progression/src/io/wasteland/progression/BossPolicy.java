package io.wasteland.progression;

import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

/** Immutable entry/window and receipt identity for the optional foreman challenge.
 * The configured production payout is frozen by Expansion; these values also describe the approved initial fixture. */
final class BossPolicy {
    static final String TITLE="失控的工坊监工", FLAG="special-foreman-boss-enabled";
    static final String SITE="candidate_w1_west_hub", GOAL="i2_boss_defeat", CATEGORY="boss",
            PREFIX="boss-foreman-", MODEL="volcano:foreman_badge_v1";
    static final long JOIN_MS=20_000L,BATTLE_MS=360_000L,RETRY_MS=900_000L;
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private static final List<ExpansionLedger.Goal> GOALS=List.of(new ExpansionLedger.Goal(GOAL,"kill","boss-event",1000));
    private static final Map<String,Integer> WEIGHTS=Map.of(GOAL,100);
    private static final Map<String,Integer> PACK=Map.of(
        "IRON_INGOT",16,"COPPER_INGOT",12,"COAL",8,"ARROW",24,"STRING",8,
        "GUNPOWDER",6,"COOKED_BEEF",8,"EXPERIENCE_BOTTLE",10,"IRON_NUGGET",1);
    private static final Map<String,Integer> BONUS=Map.of(
        "IRON_INGOT",32,"COPPER_INGOT",24,"REDSTONE",12,"BONE",12,
        "GUNPOWDER",12,"STRING",12,"EXPERIENCE_BOTTLE",14);
    private BossPolicy(){}
    private static LocalDate date(long now){return Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate();}
    private static LocalDate startDate(long now){
        LocalDate d=date(now), mon=d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate fri=mon.plusDays(4);
        return d.isBefore(fri)?mon:fri;
    }
    static String key(long now){return PREFIX+startDate(now);}
    static long windowStart(long now){return startDate(now).atStartOfDay(ZONE).toInstant().toEpochMilli();}
    static long windowEnd(long now){
        LocalDate start=startDate(now);
        return start.plusDays(start.getDayOfWeek()==DayOfWeek.MONDAY?4:3).atStartOfDay(ZONE).toInstant().toEpochMilli();
    }
    static boolean validKey(String key,long start){return key!=null&&key.equals(key(start));}
    static int health(int players,int era){
        if(players<1||players>4||era<0||era>3)throw new IllegalArgumentException("boss roster/era");
        // Frozen roster only; each later era adds ten percent of the original base, cap120.
        return Math.min(120,(int)Math.round((56+12*(players-1))*(1+0.1*era)));
    }
    static List<ExpansionLedger.Goal> goals(){return GOALS;}
    static Map<String,Integer> weights(){return WEIGHTS;}
    static Map<String,Integer> pack(){return PACK;}
    static Map<String,Integer> bonus(){return BONUS;}
    static long coupons(){return 8L;}
    static String display(){return "IRON_NUGGET";}
    static boolean validGoals(List<ExpansionLedger.Goal> goals,Map<String,Integer> weights){
        return GOALS.equals(goals)&&WEIGHTS.equals(weights);
    }
    static boolean validIdentity(String category,String title,List<ExpansionLedger.Goal> goals,Map<String,Integer> weights){
        return CATEGORY.equals(category)&&TITLE.equals(title)&&validGoals(goals,weights);
    }
    static boolean isCycle(ExpansionLedger.Cycle c){
        return c!=null&&"activity-v2".equals(c.policy())&&validIdentity(c.category(),c.title(),c.goals(),c.weights())
            &&validKey(c.key(),c.start())&&c.end()>c.start()&&c.end()<=windowEnd(c.start());
    }
    /** Test fixture using the approved initial payout; production uses YAML and freezes actual values. */
    static ExpansionLedger.Cycle cycle(long now,int era){
        return new ExpansionLedger.Cycle(key(now),TITLE,CATEGORY,windowStart(now),windowEnd(now),era,
            "IRON_INGOT",16,GOALS,BONUS,PACK,coupons(),display(),"activity-v2",WEIGHTS);
    }
}
