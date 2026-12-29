package io.wasteland.progression;
import java.util.Objects;
import java.util.function.IntPredicate;
/** Chapter-level ordinary-horde admission only. No entity deletion, disk state, rewards or native spawning. */
final class ChapterPressure {
    private static final int[][] HORDE_CAP={{12,15,18,20},{20,23,26,30},{30,34,38,42},{42,46,50,55}};
    private static final int[][] WAVE_CAP={{1,1,2,2},{2,2,3,3},{3,3,4,4},{4,5,5,6}};
    private static final int[][] ACTIVITY_CAP={{2,3,3,4},{4,5,6,7},{6,7,8,9},{8,9,10,12}};
    record Stage(int era,int step,int ordinaryHordeCap,int sameTickHordeCap,int eventBudget) {
        Stage {if(era<0||era>3||step<0||step>3||ordinaryHordeCap<1||sameTickHordeCap<1||eventBudget<1)throw new IllegalArgumentException("stage");}
    }
    static Stage of(int era,int step) {
        if(era<0||era>3||step<0||step>3)throw new IllegalArgumentException("stage range");
        return new Stage(era,step,HORDE_CAP[era][step],WAVE_CAP[era][step],ACTIVITY_CAP[era][step]);
    }
    static Stage desired(int campaignEra,IntPredicate completed) {
        Objects.requireNonNull(completed);
        if(campaignEra==4)return of(3,3);
        if(campaignEra<0||campaignEra>3)throw new IllegalArgumentException("era");
        int n=0;while(n<4&&completed.test(campaignEra*4+n+1))n++;
        return of(campaignEra,Math.min(3,n));
    }
    /** The season transition itself never implies that a new chapter is actually open. */
    static java.util.Optional<Stage> desiredOpen(int era,IntPredicate completed,IntPredicate open){
        if(era<0||era>3)return java.util.Optional.empty();
        Stage stage=desired(era,completed);
        return open.test(era*4+stage.step()+1)?java.util.Optional.of(stage):java.util.Optional.empty();
    }
    static int effectiveHordeCap(Stage stage,int global,int reserved){
        if(global<0||reserved<0)throw new IllegalArgumentException("invalid budget");
        return Math.max(0,(stage==null?global:Math.min(stage.ordinaryHordeCap(),global))-reserved);
    }
    /** Active encounter/transaction never permits stage change; only fresh spawning uses the policy. */
    static boolean safeToApply(boolean verified,boolean paused,boolean transitionNone,boolean pendingDonation,
                               boolean bloodMoon,boolean regionalLease,boolean physicalEvent,boolean healthy,
                               boolean dawn,boolean emptyServer) {
        return verified&&!paused&&transitionNone&&!pendingDonation&&!bloodMoon&&!regionalLease&&!physicalEvent&&healthy&&(dawn||emptyServer);
    }
    /** Main-thread only: count accepted ordinary-horde events within the same server tick. */
    static final class Gate {
        private Stage applied;
        private long tick=Long.MIN_VALUE;
        private int accepted;
        void apply(Stage stage){ applied=Objects.requireNonNull(stage);tick=Long.MIN_VALUE;accepted=0; }
        void clear(){applied=null;tick=Long.MIN_VALUE;accepted=0;}
        Stage active(){return applied;}
        private void roll(long t){if(tick!=t){tick=t;accepted=0;}}
        boolean allow(boolean ordinaryHorde,boolean bloodMoon,long currentTick,int managed,int globalOrdinaryCap,int configuredWaveCap){
            if(applied==null||!ordinaryHorde||bloodMoon)return true;
            if(managed<0||globalOrdinaryCap<0||configuredWaveCap<1)throw new IllegalArgumentException("invalid budget");
            roll(currentTick);
            return managed<Math.min(applied.ordinaryHordeCap(),globalOrdinaryCap)&&accepted<Math.min(applied.sameTickHordeCap(),configuredWaveCap);
        }
        void accepted(boolean ordinaryHorde,boolean bloodMoon,long currentTick){if(applied!=null&&ordinaryHorde&&!bloodMoon){roll(currentTick);accepted++;}}
        int proposedEventBudget(int globalCap,int requested){
            if(globalCap<1||requested<0)throw new IllegalArgumentException("invalid budget");
            int existingLimit=Math.max(1,globalCap/2);
            return Math.min(requested,applied==null?existingLimit:Math.min(existingLimit,applied.eventBudget()));
        }
    }
}