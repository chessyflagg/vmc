package io.wasteland.progression;

import java.util.*;

/**
 * P3-E combat loot: deterministic per-kill random rolls, no Bukkit dependencies.
 *
 * <p>The production overloads preserve the original common/rare rolls and persistent per-variant
 * pity, and add one themed salvage bundle using a separate salted roll and the same eligible-kill
 * ordinal. No extra counter, reroll, task, storage or daily allowance. The two-argument overloads
 * remain the legacy fixed tables for compatibility tests.
 * - Controlled elite/boss mobs retain their original bundle and add one thematic material where
 *   the existing six-stack allowance permits. C16 dawn boss uses the boss bundle; C11/C15 elite.
 * - Eligibility facts reject non-player/fall/environmental kills, creative/spectator/offline/wrong
 *   world, defense-event mobs, spawner/egg/reinforcement spawns and low player damage share.
 */
final class CombatLootPolicy {
    private CombatLootPolicy(){}

    static final String BOSS_GOAL = "c16_dawn_boss_phase";
    static final double MIN_PLAYER_DAMAGE_SHARE = 0.6;
    static final int MAX_DROPS_PER_KILL = 6;
    static final int MAX_AMOUNT_PER_DROP = 64;
    static final int MAX_ADDED_STACKS = 6;
    static final int DAILY_CAP_DEFAULT = 40;
    static final int ELITE_DAILY_CAP_DEFAULT = 12;
    static final int ORDINARY_POINT_COST = 1;
    static final int ELITE_POINT_COST = 2;
    static final int BOSS_POINT_COST = 4;

    enum Category { ORDINARY, ELITE, BOSS }
    record Drop(String material,int amount){
        Drop{
            if(material==null||!material.matches("[A-Z0-9_]{1,64}"))throw new IllegalArgumentException("material");
            if(amount<1||amount>MAX_AMOUNT_PER_DROP)throw new IllegalArgumentException("amount");
        }
    }
    record Profile(String common,int commonAmount,String rare,int rareAmount,int pityEvery){
        Profile{
            if(common==null||!common.matches("[A-Z0-9_]{1,64}")||commonAmount<1||commonAmount>MAX_AMOUNT_PER_DROP)throw new IllegalArgumentException("common");
            if(rare==null||!rare.matches("[A-Z0-9_]{1,64}")||rareAmount<1||rareAmount>MAX_AMOUNT_PER_DROP||pityEvery<1||pityEvery>1000)throw new IllegalArgumentException("rare");
        }
    }

    private static final Profile DEFAULT=new Profile("BONE",1,"IRON_NUGGET",3,12);
    private static final Map<String,Profile> PROFILES;
    static{
        Map<String,Profile> m=new HashMap<>();
        m.put("FROST",new Profile("PACKED_ICE",1,"AMETHYST_SHARD",1,10));
        m.put("MINER",new Profile("COAL",2,"IRON_INGOT",1,8));
        m.put("VETERAN",new Profile("IRON_NUGGET",2,"IRON_INGOT",1,8));
        m.put("TANK",new Profile("IRON_NUGGET",2,"COPPER_INGOT",2,10));
        m.put("NURSE",new Profile("GLASS_BOTTLE",1,"GOLDEN_CARROT",1,12));
        m.put("SPITTER",new Profile("SLIME_BALL",1,"HONEY_BOTTLE",1,12));
        m.put("RUNNER",new Profile("BONE",1,"GOLD_NUGGET",2,10));
        m.put("SWARMER",new Profile("BONE",1,"GUNPOWDER",1,10));
        m.put("SCORCHED",new Profile("CHARCOAL",1,"COAL",2,10));
        m.put("PSYCHOPATH",new Profile("IRON_NUGGET",2,"GOLD_NUGGET",3,12));
        m.put("WEBBER",new Profile("STRING",2,"LEATHER",1,10));
        m.put("BURSTER",new Profile("GUNPOWDER",1,"COAL",2,10));
        PROFILES=Collections.unmodifiableMap(m);
    }

    // One approved vanilla material per qualified kill; never construct IDs from player input.
    private static final Set<String> SALVAGE_MATERIALS=Set.of(
            "STRING","BONE","ARROW","GUNPOWDER","SPIDER_EYE","FERMENTED_SPIDER_EYE");
    record SalvageOption(String material,int weight,int min,int max){
        SalvageOption{
            if(!SALVAGE_MATERIALS.contains(material)||weight<1||weight>100||min<1||max<min||max>MAX_AMOUNT_PER_DROP)
                throw new IllegalArgumentException("salvage option");
        }
    }
    record SalvageProfile(int chancePercent,int pityEvery,List<SalvageOption> options){
        SalvageProfile{
            options=List.copyOf(options);
            if(chancePercent<1||chancePercent>100||pityEvery<1||options.isEmpty()||
                    options.stream().mapToInt(SalvageOption::weight).sum()!=100)
                throw new IllegalArgumentException("salvage profile");
        }
    }
    private static SalvageOption so(String material,int weight,int min,int max){
        return new SalvageOption(material,weight,min,max);
    }
    private static SalvageProfile sp(int chance,int pity,SalvageOption...options){
        return new SalvageProfile(chance,pity,List.of(options));
    }
    private static final Map<String,SalvageProfile> SALVAGE=Map.ofEntries(
            Map.entry("SWARMER",sp(35,8,so("STRING",30,1,2),so("BONE",25,1,2),so("ARROW",20,1,3),so("GUNPOWDER",15,1,2),so("SPIDER_EYE",10,1,1))),
            Map.entry("FROST",sp(70,4,so("BONE",45,2,4),so("ARROW",30,2,4),so("SPIDER_EYE",25,1,2))),
            Map.entry("RUNNER",sp(65,4,so("ARROW",60,2,4),so("STRING",40,2,3))),
            Map.entry("TANK",sp(75,3,so("BONE",40,2,4),so("GUNPOWDER",40,2,4),so("ARROW",20,2,4))),
            Map.entry("NURSE",sp(75,3,so("STRING",45,2,4),so("SPIDER_EYE",40,1,2),so("FERMENTED_SPIDER_EYE",15,1,1))),
            Map.entry("SPITTER",sp(75,3,so("SPIDER_EYE",65,1,3),so("FERMENTED_SPIDER_EYE",35,1,2))),
            Map.entry("WEBBER",sp(85,2,so("STRING",70,4,6),so("SPIDER_EYE",30,2,3))),
            Map.entry("BURSTER",sp(85,2,so("GUNPOWDER",80,3,5),so("ARROW",20,3,5))),
            Map.entry("MINER",sp(70,4,so("GUNPOWDER",70,2,4),so("BONE",30,2,3))),
            Map.entry("SCORCHED",sp(70,4,so("GUNPOWDER",70,2,3),so("BONE",30,2,3))),
            Map.entry("PSYCHOPATH",sp(75,3,so("ARROW",60,3,6),so("BONE",40,2,4))));
    // VETERAN and unknown types retain original drops only; no verified natural profile for them.
    static Optional<SalvageProfile> salvageProfile(String variant){
        return Optional.ofNullable(variant==null?null:SALVAGE.get(variant));
    }
    private static SalvageOption choose(SalvageProfile p,SplittableRandom rng){
        int n=rng.nextInt(100);
        for(var option:p.options()){
            n-=option.weight();if(n<0)return option;
        }
        throw new IllegalStateException("salvage weights");
    }
    private static int between(SplittableRandom rng,int min,int max){return rng.nextInt(min,max+1);}
    /** Merge identical raw material into an existing native stack, without another slot/ID. */
    private static boolean mergeBounded(List<Drop> out,Drop extra){
        for(int i=0;i<out.size();i++){
            Drop old=out.get(i);
            if(old.material().equals(extra.material())){
                int sum=old.amount()+extra.amount();
                if(sum>MAX_AMOUNT_PER_DROP)return false;
                out.set(i,new Drop(old.material(),sum));return true;
            }
        }
        if(out.size()>=MAX_DROPS_PER_KILL)return false;
        out.add(extra);return true;
    }
    static final int ELITE_SALVAGE_DOUBLE_CHANCE=20;
    private static final long ORDINARY_SALVAGE_SALT=0x52AD7C81B20F93E5L;
    private static final long EVENT_SALVAGE_SALT=0x1973A09C8CB742F1L;
    private static void ordinarySalvage(List<Drop> out,String variant,long killNumber,UUID mob,UUID player){
        var p=salvageProfile(variant).orElse(null);if(p==null)return;
        var rng=roll(mob,player,killNumber^ORDINARY_SALVAGE_SALT);
        if(rng.nextInt(100)>=p.chancePercent()&&killNumber%p.pityEvery()!=0)return;
        var o=choose(p,rng);
        if(!mergeBounded(out,new Drop(o.material(),between(rng,o.min(),o.max()))))
            throw new IllegalStateException("approved ordinary salvage exceeded bounds");
    }
    private static void eventSalvage(List<Drop> out,boolean boss,String variant,UUID mob,UUID player){
        var p=salvageProfile(variant).orElse(null);if(p==null||mob==null||player==null)return;
        var rng=roll(mob,player,EVENT_SALVAGE_SALT^(boss?4L:2L));
        var o=choose(p,rng);
        int qty=switch(o.material()){
            case "ARROW" -> boss?between(rng,12,20):between(rng,8,16);
            case "SPIDER_EYE" -> boss?between(rng,4,6):between(rng,3,5);
            case "FERMENTED_SPIDER_EYE" -> boss?between(rng,2,4):between(rng,1,3);
            default -> boss?between(rng,10,16):between(rng,6,10);
        };
        if(rng.nextInt(100)<ELITE_SALVAGE_DOUBLE_CHANCE)qty*=2;
        // Existing base and optional rare win slot six. A full boss receipt can still merge
        // matching material; otherwise skip salvage, never discard an old reward.
        boolean granted=mergeBounded(out,new Drop(o.material(),qty));
        if(!boss&&!granted)throw new IllegalStateException("approved elite salvage exceeded bounds");
    }

    static Set<String> knownVariants(){return Collections.unmodifiableSet(new TreeSet<>(PROFILES.keySet()));}
    static Profile profile(String variant){return variant==null?DEFAULT:PROFILES.getOrDefault(variant,DEFAULT);}
    static long pityEvery(String variant){return profile(variant).pityEvery();}

    /** Fixed deterministic ordinary drops for the Nth eligible kill (N starts at 1) of this player+variant. */
    static List<Drop> forOrdinary(String variant,long killNumber){
        if(killNumber<=0L)return List.of();
        Profile p=profile(variant);
        List<Drop> out=new ArrayList<>(2);
        out.add(new Drop(p.common(),p.commonAmount()));
        if(killNumber%p.pityEvery()==0L)out.add(new Drop(p.rare(),p.rareAmount()));
        return List.copyOf(out);
    }

    /** Fixed deterministic elite/boss bundle; bounded, no RNG, no per-kill scaling beyond category. */
    static List<Drop> forElite(boolean boss,String variant){
        Profile p=profile(variant);
        int base=profile("FROST").commonAmount(); // 1; avoids magic numbers tied to the variant's own amount
        Map<String,Integer> merged=new TreeMap<>();
        int commonAmt=Math.min(MAX_AMOUNT_PER_DROP,p.commonAmount()*base+(boss?3:2));
        merged.merge(p.common(),commonAmt,Integer::sum);
        int rareAmt=Math.min(MAX_AMOUNT_PER_DROP,p.rareAmount()+(boss?1:0));
        merged.merge(p.rare(),rareAmt,Integer::sum);
        if(boss){
            merged.merge("DIAMOND",1,Integer::sum);
            merged.merge("EXPERIENCE_BOTTLE",4,Integer::sum);
        }else{
            merged.merge("EXPERIENCE_BOTTLE",2,Integer::sum);
        }
        List<Drop> out=new ArrayList<>();
        for(var e:merged.entrySet())out.add(new Drop(e.getKey(),e.getValue()));
        if(out.size()>MAX_DROPS_PER_KILL)throw new IllegalStateException("elite drop bound");
        return List.copyOf(out);
    }

    // Real kill identity fixes a pseudo-random roll once. Counters guarantee periodic rare finds even on bad luck.
    private static SplittableRandom roll(UUID mob,UUID player,long ordinal){return new SplittableRandom(mob.getMostSignificantBits()^Long.rotateLeft(mob.getLeastSignificantBits(),17)^player.getMostSignificantBits()^Long.rotateLeft(player.getLeastSignificantBits(),31)^ordinal*0x9E3779B97F4A7C15L);}
    static List<Drop> forOrdinary(String variant,long killNumber,UUID mob,UUID player){
        if(killNumber<=0||mob==null||player==null)return List.of();Profile p=profile(variant);var rng=roll(mob,player,killNumber);List<Drop> out=new ArrayList<>(2);
        if(rng.nextDouble()<0.15)out.add(new Drop(p.common(),p.commonAmount()));
        if(killNumber%p.pityEvery()==0||rng.nextDouble()<0.05)out.add(new Drop(p.rare(),p.rareAmount()));
        ordinarySalvage(out,variant,killNumber,mob,player);
        return List.copyOf(out);
    }
    static List<Drop> forElite(boolean boss,String variant,UUID mob,UUID player){
        List<Drop> base=new ArrayList<>();
        for(Drop d:forElite(boss,variant)){
            if(d.material().equals("EXPERIENCE_BOTTLE"))base.add(new Drop(boss?"REFINED_XP_BOTTLE":"RESEARCH_XP_BOTTLE",boss?4:3));
            else if(boss&&d.material().equals("DIAMOND"))base.add(new Drop("DIAMOND",3));
            else base.add(d);
        }
        base.add(new Drop(boss?"GOLDEN_APPLE":"COOKED_BEEF",boss?1:6));
        if(mob!=null&&player!=null&&roll(mob,player,1).nextDouble()<0.25&&base.size()<MAX_DROPS_PER_KILL)mergeBounded(base,new Drop(boss?"GOLD_INGOT":"AMETHYST_SHARD",boss?3:2));
        eventSalvage(base,boss,variant,mob,player);
        return List.copyOf(base);
    }
    static Category classify(boolean eventMob,String eventGoalId){
        if(eventMob&&BOSS_GOAL.equals(eventGoalId))return Category.BOSS;
        return eventMob?Category.ELITE:Category.ORDINARY;
    }

    /** True for spawn reasons that must never feed new special loot (native drops remain untouched). */
    static boolean isSpawnerReason(String reasonName){
        return reasonName!=null&&Set.of("SPAWNER","SPAWNER_EGG","DISPENSE_EGG","TRIAL_SPAWNER","REINFORCEMENTS","TRAP","BREEDING").contains(reasonName);
    }

    /** Pure player/damage eligibility for ordinary managed mobs (requires majority real player damage). */
    static boolean allowedPlayerKill(String gameMode,boolean online,boolean sameWorld,boolean lastDamageByPlayer,
                                     boolean lastDamagerIsKiller,boolean spawnerExcluded,double playerDamageShare){
        return basePlayerKill(gameMode,online,sameWorld,lastDamageByPlayer,lastDamagerIsKiller,spawnerExcluded,playerDamageShare)
                && playerDamageShare>=MIN_PLAYER_DAMAGE_SHARE;
    }

    /**
     * Controlled elite/boss mobs can only be damaged by enrolled event participants (enforced by
     * LaterEliteEvent), so any real player damage qualifies while the killing blow must still be the
     * same real survival player; no 60% solo-share requirement for team play.
     */
    static boolean allowedEventKill(String gameMode,boolean online,boolean sameWorld,boolean lastDamageByPlayer,
                                    boolean lastDamagerIsKiller,boolean spawnerExcluded,double playerDamageShare){
        return basePlayerKill(gameMode,online,sameWorld,lastDamageByPlayer,lastDamagerIsKiller,spawnerExcluded,playerDamageShare);
    }
    private static boolean basePlayerKill(String gameMode,boolean online,boolean sameWorld,boolean lastDamageByPlayer,
                                          boolean lastDamagerIsKiller,boolean spawnerExcluded,double playerDamageShare){
        if(!"SURVIVAL".equals(gameMode))return false;
        if(!online||!sameWorld||spawnerExcluded)return false;
        if(!lastDamageByPlayer||!lastDamagerIsKiller)return false;
        if(!(playerDamageShare>0.0)||Double.isNaN(playerDamageShare))return false;
        return true;
    }

    static boolean eligibleEventParticipant(double damage,double total){return Double.isFinite(damage)&&damage>=2.0&&share(damage,total)>=0.10;}
    static double share(double playerDamage,double totalDamage){
        if(!(totalDamage>0.0)||!(playerDamage>0.0)||Double.isNaN(playerDamage)||Double.isNaN(totalDamage))return 0.0;
        return Math.min(1.0,playerDamage/totalDamage);
    }

    /** Total item stacks a drop list will add (independent of material max stack; conservative upper bound). */
    static int stackBound(List<Drop> drops){
        if(drops==null)return 0;
        int stacks=0;
        for(Drop d:drops){
            if(d==null)continue;
            stacks+=(d.amount()+63)/64;
        }
        return stacks;
    }
}
