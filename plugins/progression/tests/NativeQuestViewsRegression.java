package io.wasteland.progression;
public class NativeQuestViewsRegression{
    static void eq(NativeQuestViews.State expected, boolean active, boolean done, boolean repeat, long cooldown, boolean open, boolean can){
        var actual=NativeQuestViews.state(active,done,repeat,cooldown,open,can);
        if(expected!=actual)throw new AssertionError(expected+" != "+actual);
    }
    public static void main(String[] args){
        eq(NativeQuestViews.State.ACTIVE,true,false,true,0,false,false);
        eq(NativeQuestViews.State.DONE,false,true,false,0,true,false);
        eq(NativeQuestViews.State.COOLDOWN,false,true,true,100,true,true);
        eq(NativeQuestViews.State.AVAILABLE,false,true,true,0,true,true);
        eq(NativeQuestViews.State.CLOSED,false,false,true,0,false,true);
        eq(NativeQuestViews.State.LOCKED,false,false,false,0,true,false);
        eq(NativeQuestViews.State.AVAILABLE,false,false,false,0,true,true);
        System.out.println("NATIVE_QUEST_STATES_PASS 7");
    }
}