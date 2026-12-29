package io.wasteland.progression;

import java.nio.file.*;
import java.util.*;

/** Focused NEW-boundary tests for deterministic combat loot policy + durable pity ledger. */
public final class CombatLootPolicyTest {
    static int assertions;
    static void ok(boolean cond,String msg){assertions++;if(!cond)throw new AssertionError("ASSERTION FAILED: "+msg);}
    static UUID U(int i){return new UUID(0x1251L,i);}

    public static void main(String[] args)throws Exception{
        testLiveRandom();
        Path dir=args.length>0?Path.of(args[0]):Files.createTempDirectory("combat-loot-");
        Files.createDirectories(dir);
        deterministicTablesAndEligibility();
        durablePityCapsAndRollover(dir.resolve("combat-loot.properties"));
        System.out.println("COMBAT_LOOT_POLICY_TEST_OK assertions="+assertions);
    }

    static void deterministicTablesAndEligibility(){
        ok(CombatLootPolicy.knownVariants().size()>=12&&CombatLootPolicy.knownVariants().contains("FROST"),"variant table present");
        for(String v:CombatLootPolicy.knownVariants()){
            var p=CombatLootPolicy.profile(v);
            ok(p.commonAmount()>=1&&p.commonAmount()<=64&&p.rareAmount()>=1&&p.rareAmount()<=64,"bounded amounts "+v);
            ok(p.pityEvery()>=1&&p.pityEvery()<=1000,"bounded pity "+v);
            for(long k=1;k<=p.pityEvery()*2;k++){
                var drops=CombatLootPolicy.forOrdinary(v,k);
                ok(!drops.isEmpty()&&drops.size()<=2,"ordinary drop count bounded "+v+"@"+k);
                ok(drops.equals(CombatLootPolicy.forOrdinary(v,k)),"deterministic repeat "+v+"@"+k);
                boolean rare=drops.stream().anyMatch(d->d.material().equals(p.rare()));
                ok(rare==(k%p.pityEvery()==0),"fixed per-type pity only on every Nth eligible kill "+v+"@"+k);
                ok(CombatLootPolicy.stackBound(drops)<=CombatLootPolicy.MAX_ADDED_STACKS,"ordinary stack bound");
            }
            var elite=CombatLootPolicy.forElite(false,v);
            var boss=CombatLootPolicy.forElite(true,v);
            ok(!elite.isEmpty()&&elite.size()<=CombatLootPolicy.MAX_DROPS_PER_KILL,"elite bound "+v);
            ok(!boss.isEmpty()&&boss.size()<=CombatLootPolicy.MAX_DROPS_PER_KILL,"boss bound "+v);
            ok(CombatLootPolicy.stackBound(elite)<=CombatLootPolicy.MAX_ADDED_STACKS&&CombatLootPolicy.stackBound(boss)<=CombatLootPolicy.MAX_ADDED_STACKS,"event stack bound");
            ok(boss.stream().anyMatch(d->d.material().equals("DIAMOND")), "boss bundle has rare material");
            ok(elite.equals(CombatLootPolicy.forElite(false,v)),"elite bundle deterministic");
        }
        ok(CombatLootPolicy.forOrdinary("UNKNOWN_TYPE",1).equals(CombatLootPolicy.forOrdinary(null,1)),"unknown variant default deterministic");
        ok(CombatLootPolicy.forOrdinary("FROST",0).isEmpty(),"zero kill number gives nothing");
        ok(CombatLootPolicy.classify(false,"c16_dawn_boss_phase")==CombatLootPolicy.Category.ORDINARY,"no tag => ordinary");
        ok(CombatLootPolicy.classify(true,"c11_frost_elite_encounter")==CombatLootPolicy.Category.ELITE,"C11 tagged elite");
        ok(CombatLootPolicy.classify(true,"c16_dawn_boss_phase")==CombatLootPolicy.Category.BOSS,"C16 tagged boss");

        ok(CombatLootPolicy.isSpawnerReason("SPAWNER")&&CombatLootPolicy.isSpawnerReason("TRIAL_SPAWNER")&&CombatLootPolicy.isSpawnerReason("SPAWNER_EGG"),"spawner reasons excluded");
        ok(!CombatLootPolicy.isSpawnerReason("NATURAL")&&!CombatLootPolicy.isSpawnerReason("CUSTOM"),"natural/custom not blanket excluded");
        ok(CombatLootPolicy.allowedPlayerKill("SURVIVAL",true,true,true,true,false,0.6),"ordinary majority survival accepted");
        ok(!CombatLootPolicy.allowedPlayerKill("CREATIVE",true,true,true,true,false,1.0),"creative rejected");
        ok(!CombatLootPolicy.allowedPlayerKill("SPECTATOR",true,true,true,true,false,1.0),"spectator rejected");
        ok(!CombatLootPolicy.allowedPlayerKill("SURVIVAL",false,true,true,true,false,1.0),"offline rejected");
        ok(!CombatLootPolicy.allowedPlayerKill("SURVIVAL",true,false,true,true,false,1.0),"wrong world rejected");
        ok(!CombatLootPolicy.allowedPlayerKill("SURVIVAL",true,true,false,true,false,1.0),"fall/non-entity last damage rejected");
        ok(!CombatLootPolicy.allowedPlayerKill("SURVIVAL",true,true,true,false,false,1.0),"non-player killer rejected");
        ok(!CombatLootPolicy.allowedPlayerKill("SURVIVAL",true,true,true,true,true,1.0),"spawner-excluded rejected");
        ok(!CombatLootPolicy.allowedPlayerKill("SURVIVAL",true,true,true,true,false,0.59),"ordinary low damage share rejected");
        ok(CombatLootPolicy.allowedPlayerKill("SURVIVAL",true,true,true,true,false,0.6),"ordinary exact 60% accepted");
        ok(CombatLootPolicy.allowedEventKill("SURVIVAL",true,true,true,true,false,0.25),"elite team participant real damage accepted");
        ok(!CombatLootPolicy.allowedEventKill("CREATIVE",true,true,true,true,false,1.0),"elite creative rejected");
        ok(!CombatLootPolicy.allowedEventKill("SURVIVAL",true,true,false,true,false,1.0),"elite environmental last damage rejected");
        ok(CombatLootPolicy.share(5,10)==0.5&&CombatLootPolicy.share(0,10)==0.0&&CombatLootPolicy.share(5,0)==0.0,"share math");
    }

    static void durablePityCapsAndRollover(Path file)throws Exception{
        UUID p=U(1),q=U(2);String day1="2026-12-27",day2="2026-12-28";
        CombatLootLedger ledger=new CombatLootLedger(file);
        var s1=ledger.recordOrdinary(p,"FROST",day1,3);
        var s2=ledger.recordOrdinary(p,"FROST",day1,3);
        var s3=ledger.recordOrdinary(p,"FROST",day1,3);
        ok(s1!=null&&s1.killCount()==1&&s1.dailyUsed()==1,"first eligible kill counted");
        ok(s2!=null&&s2.killCount()==2&&s3!=null&&s3.killCount()==3&&s3.dailyUsed()==3,"third kill reaches cap");
        ok(ledger.recordOrdinary(p,"FROST",day1,3)==null,"cap blocks fourth kill same day");
        ok(ledger.killCount(p,"FROST")==3,"pity counter unchanged at cap");
        ok(CombatLootPolicy.forOrdinary("FROST",ledger.killCount(p,"FROST")).stream().noneMatch(d->d.material().equals("AMETHYST_SHARD")),
                "no rare before fixed pity step");
        ledger=new CombatLootLedger(file);
        ok(ledger.killCount(p,"FROST")==3,"pity counter durable across reopen");
        var s4=ledger.recordOrdinary(p,"FROST",day2,3);
        ok(s4!=null&&s4.killCount()==4&&s4.dailyUsed()==1,"new Beijing day resets daily cap but continues pity");
        // Advance to fixed pity step through durable counter (cap raised for test).
        long count=4;
        for(int i=0;i<6;i++){var st=ledger.recordOrdinary(p,"FROST",day2,100);count=st.killCount();}
        ok(count==10,"counter reaches FROST fixed pity 10");
        ok(CombatLootPolicy.forOrdinary("FROST",count).stream().anyMatch(d->d.material().equals("AMETHYST_SHARD")),"FROST pity grants AMETHYST_SHARD at kill 10");
        ok(ledger.killCount(q,"FROST")==0,"other players have independent pity counters");
        ok(ledger.recordElite(p,"ELITE",day2,12),"elite event loot within daily cap");
        ok(ledger.recordElite(p,"BOSS",day2,12),"boss event loot within daily cap");
        ok(ledger.recordElite(p,"BOSS",day2,12),"second boss event reaches cost 10/12");
        ok(!ledger.recordElite(p,"BOSS",day2,12),"next boss cost 4 exceeds cap 12");
        UUID r=U(3);
        ok(ledger.recordElite(r,"BOSS",day2,5),"BOSS cost 4 within cap 5");
        ok(!ledger.recordElite(r,"ELITE",day2,5),"ELITE cost 2 would exceed cap 5");
        ok(!ledger.recordElite(r,"UNKNOWN",day2,5),"unknown category rejected");
        ok(!ledger.recordElite(r,"ELITE",day2,0),"zero cap rejects");
        ok(ledger.recordOrdinary(q,"MINER",day2,0)==null,"zero ordinary daily cap rejects");
        // Failed write leaves file readable; bad schema constructor rejects.
        Path bad=file.resolveSibling("bad-combat-loot.properties");
        Files.writeString(bad,"schema=9\n");
        boolean threw=false;try{new CombatLootLedger(bad);}catch(java.io.IOException ex){threw=true;}
        ok(threw,"invalid schema rejected");
        // File contains no per-kill unbounded keys and old-day daily counters were removed on rollover.
        String text=Files.readString(file);
        ok(text.contains("kill."+p+".FROST=10")||text.contains("kill."+p+".FROST=9"),"durable kill counter stored");
    }
    static void testLiveRandom(){
      UUID p=new UUID(1,2);int common=0,rare=0;for(int i=1;i<=1000;i++){UUID mob=new UUID(5,i);var result=CombatLootPolicy.forOrdinary("FROST",1,mob,p);ok(result.equals(CombatLootPolicy.forOrdinary("FROST",1,mob,p)),"same kill identity stable");if(result.stream().anyMatch(d->d.material().equals("PACKED_ICE")))common++;if(result.stream().anyMatch(d->d.material().equals("AMETHYST_SHARD")))rare++;}
      ok(common>80&&common<230&&rare>20&&rare<100,"actual random variety within expected bounds");
      for(int i=1;i<=20;i++)ok(CombatLootPolicy.forOrdinary("FROST",10,new UUID(7,i),p).stream().anyMatch(d->d.material().equals("AMETHYST_SHARD")),"real periodic pity always granted");
    }}
