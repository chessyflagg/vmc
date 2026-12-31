package io.wasteland.progression;
import java.time.*;
import java.util.*;

/** Pure representative rules checks; does not launch Bukkit or touch player files. */
public final class BossRulesCheck {
    private static int checked;
    private static void ok(boolean value,String label){
        if(!value)throw new AssertionError(label);checked++;System.out.println("PASS "+label);
    }
    private static long at(String v){
        return LocalDateTime.parse(v).atZone(BossPolicy.ZONE).toInstant().toEpochMilli();
    }
    private static boolean eq(double a,double b){return Math.abs(a-b)<.000001;}
    private static UUID id(int n){return new UUID(0,n);}
    public static void main(String[] args){
        long mon=at("2026-12-28T00:00:00"),thu=at("2026-12-31T23:59:59"),fri=at("2027-01-01T00:00:00"),sun=at("2027-01-03T23:59:59"),next=at("2027-01-04T00:00:00");
        ok(BossPolicy.key(mon).equals("boss-foreman-2026-12-28"),"Monday window key");
        ok(BossPolicy.key(thu).equals(BossPolicy.key(mon))&&BossPolicy.windowEnd(thu)==fri,"Thursday belongs to Monday window");
        ok(BossPolicy.key(fri).equals("boss-foreman-2027-01-01")&&BossPolicy.windowStart(sun)==fri&&BossPolicy.windowEnd(sun)==next,"Friday/New Year weekend window");
        ok(BossPolicy.key(next).equals("boss-foreman-2027-01-04")&&!BossPolicy.validKey(BossPolicy.key(fri),next),"new week and old key rejected");
        ok(BossPolicy.health(1,0)==56&&BossPolicy.health(2,0)==68&&BossPolicy.health(3,0)==80&&BossPolicy.health(4,0)==92,"era I frozen roster HP");
        ok(BossPolicy.health(4,3)<=120&&BossPolicy.health(1,3)>56,"later era bounded");
        try{BossPolicy.health(5,0);throw new AssertionError("oversized roster");}catch(IllegalArgumentException expected){ok(true,"oversized roster rejected");}
        ok(BossPolicy.validIdentity("boss",BossPolicy.TITLE,BossPolicy.goals(),BossPolicy.weights()),"exact frozen identity");
        ok(!BossPolicy.validIdentity("incident",BossPolicy.TITLE,BossPolicy.goals(),BossPolicy.weights())&&!BossPolicy.validIdentity("boss","other",BossPolicy.goals(),BossPolicy.weights()),"wrong category/title rejected");
        ok(!BossPolicy.validGoals(List.of(new ExpansionLedger.Goal(BossPolicy.GOAL,"kill","boss-event",999)),BossPolicy.weights()),"forged target rejected");
        ok(!BossPolicy.validGoals(BossPolicy.goals(),Map.of(BossPolicy.GOAL,99))&&BossPolicy.weights().get(BossPolicy.GOAL)==100,"forged weights rejected");
        ok(BossPolicy.pack().get("IRON_NUGGET")==1&&BossPolicy.pack().get("EXPERIENCE_BOTTLE")==10&&BossPolicy.coupons()==8&&BossPolicy.bonus().get("IRON_INGOT")==32,"approved pack fixture");
        BossPhase p=new BossPhase();
        ok(p.stage()==1&&eq(p.limitDamage(0,100,100,100),35),"large hit clamped at 65%");
        ok(!p.observe(0,66,100,0).spawnGuards(),"above threshold no guard");
        var first=p.observe(1000,65,100,0);
        ok(first.spawnGuards()&&p.phase()==2&&!first.shieldEnded()&&p.shielded(1000),"guard phase triggers once and shield starts");
        ok(!p.observe(2000,65,100,2).spawnGuards()&&eq(p.limitDamage(2000,65,100,20),10),"no respawn / 50% mitigation");
        ok(eq(p.limitDamage(2000,30,100,100),5),"guard stage cannot skip final threshold");
        ok(p.observe(3000,30,100,0).shieldEnded()&&!p.shielded(3000),"all guards dead ends mitigation early");
        var third=p.observe(4000,25,100,0);
        ok(third.breakOpened()&&p.stage()==3&&p.exposed(4000)&&eq(p.limitDamage(4000,25,100,8),10),"one final 5s +25% damage window");
        ok(!p.observe(8000,15,100,0).breakOpened()&&p.exposed(8999),"break not repeated");
        ok(p.observe(9000,15,100,0).breakEnded()&&!p.exposed(9000)&&eq(p.limitDamage(9000,15,100,8),8),"break expires once");
        ok(!p.observe(10000,5,100,0).breakEnded()&&!p.observe(10001,5,100,0).spawnGuards(),"terminal phase never repeats");
        BossPhase fast=new BossPhase();fast.observe(100,65,100,0);
        var early=fast.observe(200,25,100,2);
        ok(early.shieldEnded()&&early.breakOpened()&&!fast.shielded(200)&&fast.exposed(200),"high damage reaches final break without shield waiting; real guards still required");
        BossPhase timed=new BossPhase();timed.observe(100,65,100,0);
        ok(timed.shielded(15099)&&!timed.shielded(15100),"shield max15s");
        var both=timed.observe(15100,25,100,2);
        ok(both.shieldEnded()&&both.breakOpened()&&timed.exposed(15100),"timeout and low HP open final break even if guards survive");
        ok(!timed.observe(15200,25,100,2).spawnGuards(),"no recursively spawning guards");
        UUID a=id(1),b=id(2),outsider=id(3),boss=id(10),g1=id(11),g2=id(12),extra=id(13);
        BossCombatRound r=new BossCombatRound(Set.of(a,b));
        ok(!r.add(boss,121)&&r.add(boss,56)&&r.bossId().equals(boss),"boss HP cap and first identity");
        ok(!r.add(boss,20)&&!r.add(g1,41)&&r.add(g1,20)&&r.add(g2,20)&&!r.add(extra,20),"two real unique guards only");
        ok(r.guardsRegistered()&&r.guardsAlive()==2,"guard registration");
        ok(!r.kill(g1,a)&&!r.kill(extra,a),"no kill without real evidence");
        r.hit(boss,outsider,1000);r.hit(boss,a,40);r.hit(boss,b,16);r.hit(boss,b,200);
        ok(!r.damage.containsKey(outsider)&&r.dealt.get(boss)==5600,"outsider rejected and health cap");
        ok(r.kill(boss,b)&&!r.kill(boss,a),"actual kill receipt once");
        r.hit(g1,a,20);ok(r.kill(g1,a)&&r.guardsAlive()==1,"first guard killed");
        ok(!r.complete()&&r.partialPoints().isEmpty(),"failed/incomplete round no payout");
        try{r.points();throw new AssertionError("incomplete settlement");}catch(IllegalStateException expected){ok(true,"cannot settle incomplete round");}
        r.hit(g2,b,20);ok(r.kill(g2,b)&&r.guardsAlive()==0&&r.complete(),"all three evidence receipts");
        ok(r.points().equals(Map.of(a,500,b,500))&&r.points().values().stream().mapToInt(Integer::intValue).sum()==1000,"70/15/15 targets and 70/30 damage/kill conserve 1000");
        BossCombatRound noGuards=new BossCombatRound(Set.of(a));
        noGuards.add(boss,56);noGuards.hit(boss,a,56);noGuards.kill(boss,a);
        ok(!noGuards.complete()&&noGuards.partialPoints().isEmpty(),"guard spawn failure cannot fabricate completion");
        BossCombatRound uneven=new BossCombatRound(Set.of(a,b,outsider));
        uneven.add(boss,56);uneven.add(g1,20);uneven.add(g2,20);
        for(UUID mob:List.of(boss,g1,g2)){
            uneven.hit(mob,a,1);uneven.hit(mob,b,1);uneven.hit(mob,outsider,1);uneven.kill(mob,b);
        }
        ok(uneven.complete()&&uneven.points().values().stream().mapToInt(Integer::intValue).sum()==1000,"deterministic remainder conservation");
        ok(uneven.points().equals(uneven.points())&&uneven.points().get(b)>uneven.points().get(a),"stable rounding / last hit limited");
        System.out.println("BOSS_RULES_CHECK_PASS "+checked);
    }
}
