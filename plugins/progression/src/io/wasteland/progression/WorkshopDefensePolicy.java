package io.wasteland.progression;
import java.time.*;
/** Independent daily first-era workshop operation; old mainline /wq defense stays separate. */
final class WorkshopDefensePolicy {
    static final String TITLE="工坊守备 · 紧急稳压", FLAG="special-workshop-defense-enabled";
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");static final String SITE=B1SceneAdapter.SITE;
    static String key(long now){return DefensePlan.cycle(SITE,Instant.ofEpochMilli(now).atZone(ZONE).toLocalDate());}
    static boolean validKey(String key,long start){return key!=null&&key.equals(key(start));}
    static int durationSeconds(){return (int)(DefensePlan.TTL_MS/1000);}
    record View(boolean visible,String title,String state,String location,String objective,String reward,
                boolean start,boolean join,boolean repair,boolean leave){}
}
