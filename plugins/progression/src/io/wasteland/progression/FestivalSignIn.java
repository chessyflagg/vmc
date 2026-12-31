package io.wasteland.progression;
import java.util.UUID;
/** Reuses the original native per-player completed-cycle transaction for both explicitly frozen festivals. */
enum FestivalSignIn {
    NEWYEAR, SPRING;
    String command(){return this==NEWYEAR?"newyear":"spring";}
    String sharedKey(){return this==NEWYEAR?NewYear2027.KEY:Spring2027.KEY;}
    String personalKey(UUID owner){return this==NEWYEAR?NewYear2027.personalKey(owner):Spring2027.personalKey(owner);}
    ExpansionLedger.Cycle personalCycle(UUID owner){return this==NEWYEAR?NewYear2027.personalCycle(owner):Spring2027.personalCycle(owner);}
    boolean valid(ExpansionLedger.Cycle c){return this==NEWYEAR?NewYear2027.isCycle(c):Spring2027.isCycle(c);}
    boolean within(long now){return this==NEWYEAR?NewYear2027.within(now):Spring2027.within(now);}
    String proof(){return this==NEWYEAR?"newyear-signin-v1":"spring-signin-v1";}
    String title(){return this==NEWYEAR?"元旦":"春节";}
    String award(){return this==NEWYEAR?"纪念钟×1、烟花×"+NewYear2027.SIGN_PACK.get("FIREWORK_ROCKET"):"团圆纪念灯×1、烟花×"+Spring2027.SIGN_PACK.get("FIREWORK_ROCKET");}
}
