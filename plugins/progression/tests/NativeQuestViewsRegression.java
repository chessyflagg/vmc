package io.wasteland.progression;
public class NativeQuestViewsRegression{
    static void eq(NativeQuestViews.State expected, boolean active, boolean done, boolean repeat, long cooldown, boolean open, boolean can){
        var actual=NativeQuestViews.state(active,done,repeat,cooldown,open,can);
        if(expected!=actual)throw new AssertionError(expected+" != "+actual);
    }
    static void check(String expected,java.util.List<String> active,java.util.List<String> available){
        if(!java.util.Objects.equals(expected,NativeQuestViews.suggestedQuestId(active,available)))throw new AssertionError("suggestion "+expected);
    }
    public static void main(String[] args){
        eq(NativeQuestViews.State.ACTIVE,true,false,true,0,false,false);
        eq(NativeQuestViews.State.DONE,false,true,false,0,true,false);
        eq(NativeQuestViews.State.COOLDOWN,false,true,true,100,true,true);
        eq(NativeQuestViews.State.AVAILABLE,false,true,true,0,true,true);
        eq(NativeQuestViews.State.CLOSED,false,false,true,0,false,true);
        eq(NativeQuestViews.State.LOCKED,false,false,false,0,true,false);
        eq(NativeQuestViews.State.AVAILABLE,false,false,false,0,true,true);
        check("vol16",java.util.List.of("daily_1_patrol","vol16"),java.util.List.of("vol17"));
        check("vol16",java.util.List.of("daily_1_patrol"),java.util.List.of("vol04","vol16"));
        check("convoy_a",java.util.List.of("convoy_a","daily_1_patrol"),java.util.List.of("vol01"));
        check("daily_1_patrol",java.util.List.of("daily_1_patrol"),java.util.List.of());
        check(null,java.util.List.of(),java.util.List.of());
        if(NativeQuestViews.isPersonal("daily_1_patrol")||!NativeQuestViews.isPersonal("vol01"))throw new AssertionError("personal type");
        System.out.println("NATIVE_QUEST_STATES_AND_RECOMMENDATIONS_PASS 13");
    }
}