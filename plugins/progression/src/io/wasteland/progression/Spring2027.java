package io.wasteland.progression;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
/** Explicit, one-off Spring Festival scope. Existing and future unrelated cycles are untouched. */
final class Spring2027 {
    static final String KEY="festival-spring2027-2027-02-05", PERSONAL_TITLE="2027 · 春节个人签到", SIGN="sp27_personal_v1";
    static final long START=LocalDate.of(2027,2,5).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
    static final long END=LocalDate.of(2027,2,14).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
    private static final Properties POLICY=policy();
    static final Map<String,Integer> SIGN_PACK=Map.of("LANTERN",Integer.parseInt(POLICY.getProperty("pack.LANTERN")),"FIREWORK_ROCKET",Integer.parseInt(POLICY.getProperty("pack.FIREWORK_ROCKET")));
    static {if(SIGN_PACK.get("LANTERN")!=1||SIGN_PACK.get("FIREWORK_ROCKET")<1||SIGN_PACK.get("FIREWORK_ROCKET")>64)throw new IllegalStateException("invalid spring policy");}
    private static Properties policy(){Properties p=new Properties();try(var in=Spring2027.class.getResourceAsStream("/spring-2027-v1.properties")){if(in==null)throw new IllegalStateException("spring policy missing");p.load(in);if(p.size()!=2)throw new IllegalStateException("spring policy size");return p;}catch(java.io.IOException e){throw new IllegalStateException(e);}}
    static final List<ExpansionLedger.Goal> GOALS=List.of(new ExpansionLedger.Goal("wheat","harvest","WHEAT",32),new ExpansionLedger.Goal("carrots","harvest","CARROTS",16),new ExpansionLedger.Goal("feast","donate","BREAD",16),new ExpansionLedger.Goal("lanterns","donate","LANTERN",6),new ExpansionLedger.Goal("home","visit","11,72,13,8",1));
    static boolean within(long now){return now>=START&&now<END;}
    static boolean isCycle(ExpansionLedger.Cycle c){return c!=null&&KEY.equals(c.key())&&"festival".equals(c.category())&&c.start()==START&&c.end()==END&&c.era()==0&&c.goals().equals(GOALS)&&ActivityPolicy.active(c);}
    static boolean isView(Expansion.ActivityView a){return a!=null&&KEY.equals(a.key())&&"festival".equals(a.category())&&a.start()==START&&a.end()==END&&a.era()==0&&a.goals().stream().map(g->new ExpansionLedger.Goal(g.id(),g.type(),g.arg(),g.target())).toList().equals(GOALS);}
    static String personalKey(UUID owner){return "sp27-signin-"+UUID.nameUUIDFromBytes(("wasteland-spring2027-signin-v1|"+owner).getBytes(StandardCharsets.UTF_8));}
    static ExpansionLedger.Cycle personalCycle(UUID owner){return new ExpansionLedger.Cycle(personalKey(owner),PERSONAL_TITLE,NewYear2027.PERSONAL,START,END,0,"LANTERN",1,List.of(new ExpansionLedger.Goal(SIGN,"visit",NewYear2027.HUB,1)),Map.of(),SIGN_PACK,0,"LANTERN");}
    static boolean personalStyle(ExpansionLedger.Cycle c){return NewYear2027.privateCategory(c)&&c.start()==START&&c.end()==END&&c.goals().equals(List.of(new ExpansionLedger.Goal(SIGN,"visit",NewYear2027.HUB,1)))&&c.display().equals("LANTERN")&&c.pack().equals(SIGN_PACK);}
}
