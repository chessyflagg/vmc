package io.wasteland.progression;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

/** Frozen one-off holiday scope; all other activities retain their previous rules. */
final class NewYear2027 {
    static final String KEY="festival-newyear2027-2026-12-31";
    static final String TITLE="元旦 · 废土第一束光", PERSONAL_TITLE="2027 · 新年个人签到";
    static final String LIAISON="ny27_v1_liaison", LANTERN="ny27_v1_lantern", PATROL="ny27_v1_patrol", DAWN="ny27_v1_dawn";
    static final String PERSONAL="festival_personal", SIGN="ny27_personal_v1", HUB="13,72,12,10";
    static final long START=LocalDate.of(2026,12,31).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
    static final long END=LocalDate.of(2027,1,4).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
    static final List<ExpansionLedger.Goal> GOALS=List.of(new ExpansionLedger.Goal(LIAISON,"visit","11,72,13,4",1),new ExpansionLedger.Goal(LANTERN,"donate","LANTERN",6),new ExpansionLedger.Goal(PATROL,"kill","managed",8),new ExpansionLedger.Goal(DAWN,"visit","10,73,12,4",1));
    private static final Properties POLICY=policy();
    static final Map<String,Integer> WEIGHTS=section("weight.",Set.of(LIAISON,LANTERN,PATROL,DAWN));
    static final Map<String,Integer> SIGN_PACK=section("pack.",Set.of("CLOCK","FIREWORK_ROCKET"));
    static {if(WEIGHTS.values().stream().mapToInt(Integer::intValue).sum()!=100||SIGN_PACK.get("CLOCK")!=1||SIGN_PACK.get("FIREWORK_ROCKET")>64)throw new IllegalStateException("invalid newyear policy");}
    private static Properties policy(){
        Properties result=new Properties();try(var in=NewYear2027.class.getResourceAsStream("/newyear-2027-v1.properties")){
            if(in==null)throw new IllegalStateException("newyear policy missing");result.load(in);if(result.size()!=6)throw new IllegalStateException("newyear policy size");return result;
        }catch(java.io.IOException ex){throw new IllegalStateException("newyear policy read",ex);}
    }
    private static Map<String,Integer> section(String prefix,Set<String> keys){
        Map<String,Integer> result=new TreeMap<>();for(String key:keys){int value=Integer.parseInt(POLICY.getProperty(prefix+key,"0"));if(value<1||value>100)throw new IllegalStateException("newyear policy value");result.put(key,value);}return Map.copyOf(result);
    }
    static boolean within(long now){return now>=START&&now<END;}
    static boolean isCycle(ExpansionLedger.Cycle c){return c!=null&&c.key().equals(KEY)&&c.category().equals("festival")&&c.start()==START&&c.end()==END&&c.era()==0&&c.goals().equals(GOALS);}
    static boolean isView(Expansion.ActivityView a){return a!=null&&a.key().equals(KEY)&&a.category().equals("festival")&&a.start()==START&&a.end()==END&&a.era()==0&&a.goals().stream().map(g->new ExpansionLedger.Goal(g.id(),g.type(),g.arg(),g.target())).toList().equals(GOALS);}
    static boolean isFinal(ExpansionLedger.Cycle c,ExpansionLedger.Goal g){return isCycle(c)&&GOALS.getLast().equals(g);}
    static String personalKey(UUID owner){return "ny27-signin-"+UUID.nameUUIDFromBytes(("wasteland-newyear2027-signin-v1|"+owner).getBytes(StandardCharsets.UTF_8));}
    static boolean privateCategory(ExpansionLedger.Cycle c){return PERSONAL.equals(c.category());}
    static boolean visibleTo(ExpansionLedger.Cycle c,UUID owner){return !privateCategory(c)||(owner!=null&&(c.key().equals(personalKey(owner))||c.key().equals(Spring2027.personalKey(owner))));}
    static ExpansionLedger.Cycle personalCycle(UUID owner){return new ExpansionLedger.Cycle(personalKey(owner),PERSONAL_TITLE,PERSONAL,START,END,0,"CLOCK",1,List.of(new ExpansionLedger.Goal(SIGN,"visit",HUB,1)),Map.of(),SIGN_PACK,0,"CLOCK");}
    static boolean personalStyle(ExpansionLedger.Cycle c){return privateCategory(c)&&c.start()==START&&c.end()==END&&c.goals().equals(List.of(new ExpansionLedger.Goal(SIGN,"visit",HUB,1)))&&c.display().equals("CLOCK")&&c.pack().equals(SIGN_PACK);}
    static String goalLabel(String key){return switch(key){case LIAISON->"接收迎新广播（联络员）";case LANTERN->"点亮营地 · 提交灯笼";case PATROL->"巡夜守护 · 击败感染者";case DAWN->"纪念碑 · 曙光宣告";case SIGN->"联络员附近新年签到";default->"";};}
}
