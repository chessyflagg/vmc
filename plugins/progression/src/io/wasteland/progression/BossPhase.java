package io.wasteland.progression;

/** Pure, single-attempt state machine. Runtime must spawn both real guards immediately
 * upon spawnGuards(), or abort; no virtual guard completion is permitted. */
final class BossPhase {
    static final long SHIELD_MS=15_000L, BREAK_MS=5_000L;
    static final double GUARD_FRACTION=.65, BREAK_FRACTION=.25;
    private static final double HP_EPS=.01;
    private int stage=1;
    private boolean shieldEnded,breakEnded;
    private long shieldUntil,breakUntil;
    record Step(boolean spawnGuards,boolean shieldEnded,boolean breakOpened,boolean breakEnded){
        private static final Step NONE=new Step(false,false,false,false);
    }
    int phase(){return stage;}
    int stage(){return stage;}
    boolean shielded(long now){return stage==2&&!shieldEnded&&now<shieldUntil;}
    boolean mitigated(long now,int guardsAlive){return guardsAlive>0&&shielded(now);}
    boolean exposed(long now){return stage==3&&!breakEnded&&now<breakUntil;}
    boolean weakness(long now){return exposed(now);}
    private static boolean valid(double hp,double max){return Double.isFinite(hp)&&Double.isFinite(max)&&hp>=0&&max>0&&hp<=max+HP_EPS;}
    Step observe(long now,double health,double maxHealth,int guardsAlive){
        if(!valid(health,maxHealth)||guardsAlive<0||guardsAlive>2)return Step.NONE;
        if(stage==1&&health<=maxHealth*GUARD_FRACTION+HP_EPS){
            stage=2;shieldUntil=now+SHIELD_MS;
            return new Step(true,false,false,false);
        }
        boolean endedShield=false,openedBreak=false,endedBreak=false;
        // Strong players may reach the next threshold through mitigation; no waiting at 25%.
        // Both real guards remain required by BossCombatRound even if the shield ends early.
        if(stage==2&&!shieldEnded&&(guardsAlive==0||now>=shieldUntil||health<=maxHealth*BREAK_FRACTION+HP_EPS)){
            shieldEnded=true;endedShield=true;
        }
        if(stage==2&&shieldEnded&&health<=maxHealth*BREAK_FRACTION+HP_EPS){
            stage=3;breakUntil=now+BREAK_MS;
            openedBreak=true;
        }else if(stage==3&&!breakEnded&&now>=breakUntil){
            breakEnded=true;endedBreak=true;
        }
        return new Step(false,endedShield,openedBreak,endedBreak);
    }
    /** Accept proposed post-mitigation effective HP damage. Apply stage multiplier and clamp
     * precisely at the next threshold until it has actually been observed. This prevents a
     * single strong hit from skipping the guard stage or the guaranteed final break window. */
    double limitDamage(long now,double health,double maxHealth,double proposed){
        if(!valid(health,maxHealth)||!Double.isFinite(proposed)||proposed<=0)return 0;
        double effective=proposed*(shielded(now)?.5:exposed(now)?1.25:1.0);
        double next=stage==1?maxHealth*GUARD_FRACTION:stage==2?maxHealth*BREAK_FRACTION:0;
        return Math.min(health,Math.min(effective,Math.max(0,health-next)));
    }
}
