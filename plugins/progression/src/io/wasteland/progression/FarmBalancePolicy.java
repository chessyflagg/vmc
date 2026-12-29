package io.wasteland.progression;
import java.util.Set;
/** Separate natural managed admissions from the shared total; preserve existing threat respite. */
final class FarmBalancePolicy {
    private static final Set<String> AUTOMATED_DEATHS=Set.of("FALL","CRAMMING","SUFFOCATION","DROWNING","VOID","STARVATION","FLY_INTO_WALL","CONTACT","FREEZE");
    static int naturalAllowance(int naturalLimit,int ordinaryCap){if(naturalLimit<0||ordinaryCap<0)throw new IllegalArgumentException("budget");if(ordinaryCap==0)return 0;int hordeReserve=Math.max(1,ordinaryCap/4);return Math.min(naturalLimit,Math.max(0,ordinaryCap-hordeReserve));}
    static boolean countsAsNatural(Byte origin){return origin==null||origin.byteValue()!=2;}
    static boolean threatDeath(String cause){return cause==null||!AUTOMATED_DEATHS.contains(cause);}
}