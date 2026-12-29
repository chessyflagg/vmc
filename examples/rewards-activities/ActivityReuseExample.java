package io.wasteland.progression;

import io.wasteland.progression.season.P4WorldRewardPolicy;
import io.wasteland.progression.season.TypedChapterRewardModels.RationalScore;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.ConfigurationSection;
import java.io.Reader;
import java.math.BigInteger;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;

/**
 * Walkthrough over real package-private pure policy/ledger classes; no Bukkit server,
 * players, inventories, world loading or live runtime storage. Never a plugin entrypoint.
 */
public final class ActivityReuseExample {
    private static final int KILLS=10, DONATIONS=20;
    private static final long START=1000L, END=5000L;
    private static void check(boolean b,String message){if(!b)throw new AssertionError(message);}
    private static Properties props(Path file)throws Exception {
        Properties p=new Properties();try(Reader r=Files.newBufferedReader(file)){p.load(r);}return p;
    }
    record Person(String alias,UUID id,int kills,int donation){}
    private static List<Person> people(String row){
        List<Person> list=new ArrayList<>();Set<String> labels=new HashSet<>();
        for(String entry:row.split(",",-1)){
            String[] s=entry.split(":",-1);
            check(s.length==3&&s[0].matches("[A-Z]{1,4}")&&labels.add(s[0]),"synthetic row");
            int k=Integer.parseInt(s[1]),d=Integer.parseInt(s[2]);
            check(k>=0&&d>=0&&k+d>0,"positive synthetic contribution");
            list.add(new Person(s[0],new UUID(0,list.size()+1),k,d));
        }
        check(list.size()>=2&&list.size()<=12,"example participant range");
        check(list.stream().mapToInt(Person::kills).sum()==KILLS,"completed kill total");
        check(list.stream().mapToInt(Person::donation).sum()==DONATIONS,"completed donation total");
        return List.copyOf(list);
    }
    private static void demonstrate(Path dir,String id,List<Person> people)throws Exception {
        var kill=new ExpansionLedger.Goal("infected","kill","managed",KILLS);
        var donate=new ExpansionLedger.Goal("food","donate","BREAD",DONATIONS);
        var raw=new ExpansionLedger.Cycle("example-"+id,"Synthetic allocation","weekly",START,END,0,
            "BREAD",1,List.of(kill,donate),Map.of("IRON_INGOT",100,"BREAD",7),Map.of("TORCH",2),0,"");
        var frozen=ActivityPolicy.freeze(raw,"perimeter");
        check(frozen.weights().equals(Map.of("infected",75,"food",25)),"actual pinned existing perimeter weights");
        Path db=dir.resolve("example-"+id+".properties");
        check(!Files.exists(db),"fresh synthetic ledger only");
        var ledger=new ExpansionLedger(db);
        check(ledger.create(frozen),"new frozen cycle");
        for(Person p:people){
            String uid=p.id.toString();
            if(p.kills>0){
                var proof=new ExpansionLedger.Credit(frozen.key(),kill.id(),uid,"proof-"+p.alias,p.kills);
                check(ledger.creditBatch(List.of(proof),START+1,0)==p.kills,"synthetic evidence accepted");
                check(ledger.creditBatch(List.of(proof),START+2,0)==0,"duplicate event ID refused");
            }
            if(p.donation>0){
                var tx=ledger.reserve(frozen,donate,uid,p.donation,START+3,0).orElseThrow();
                check(tx.amount()==p.donation&&ledger.resolve(tx.id(),true),"simulated successful material debit");
            }
        }
        check(ledger.complete(frozen),"fully completed cycle");
        Map<UUID,RationalScore> chapterSample=new LinkedHashMap<>();
        int iron=0,bread=0;BigInteger numerators=BigInteger.ZERO;BigInteger denominator=null;
        System.out.println("SCENARIO "+id+" participants="+people.size()+" frozen="+frozen.weights());
        for(Person p:people){
            var payout=ledger.rewardDelivery(frozen,p.id.toString());
            var share=payout.share();
            check(share!=null&&payout.eligible(),"effective credited share");
            if(denominator==null)denominator=share.denominator();
            check(denominator.equals(share.denominator()),"common denominator");
            numerators=numerators.add(share.numerator());
            iron+=share.pool().getOrDefault("IRON_INGOT",0);
            bread+=share.pool().getOrDefault("BREAD",0);
            chapterSample.put(p.id,new RationalScore(share.numerator().multiply(BigInteger.valueOf(100)),share.denominator()));
            System.out.println(p.alias+" score="+share.score()+" rank="+share.rank()+" base="+payout.base()+" shared="+share.pool()+" qualifiedPack="+payout.pack());
        }
        check(numerators.equals(denominator)&&iron==100&&bread==7,"exact score and fixed pool conservation");
        Person first=people.getFirst();String uid=first.id.toString();
        var before=ledger.rewardDelivery(frozen,uid);
        var pending=ledger.beginClaim(frozen,uid,START+4).orElseThrow();
        ledger=new ExpansionLedger(db);
        check(ledger.pending().orElseThrow().id().equals(pending.id()),"pending receipt survived cold reopen");
        check(ledger.resolve(pending.id(),false),"delivery unsuccessful -> safe retry");
        var retry=ledger.beginClaim(frozen,uid,START+5).orElseThrow();
        check(retry.amount()==pending.amount()&&ledger.resolve(retry.id(),true),"one successful synthetic delivery");
        check(ledger.beginClaim(frozen,uid,START+6).isEmpty(),"duplicate claim refused");
        var changed=new ExpansionLedger.Cycle(frozen.key(),frozen.title(),frozen.category(),frozen.start(),frozen.end(),frozen.era(),
            frozen.reward(),frozen.amount(),frozen.goals(),Map.of("IRON_INGOT",512),frozen.pack(),0,"",frozen.policy(),frozen.weights());
        check(!ledger.create(changed),"cannot reprice existing frozen identity");
        check(ledger.cycle(frozen.key()).orElseThrow().equals(frozen),"cold original freeze preserved");
        check(ledger.rewardDelivery(frozen,uid).equals(before),"settlement stable");
        // Same synthetic 100-point fractions are independently fed to the chapter planner.
        // This is a comparison, NOT a production activity-to-chapter credit path.
        var chapter=P4WorldRewardPolicy.loadRevision().plan(4,chapterSample,Set.of(new UUID(0,999)),false);
        int effective=chapter.players().values().stream().mapToInt(x->x.rank()>0?1:0).sum();
        System.out.println("CHAPTER_PLANNER_ONLY thresholds="+chapter.thresholds()+" effectiveRanked="+effective);
        if(id.equals("two"))check(chapter.thresholds().equals(new P4WorldRewardPolicy.Threshold(12,24,36)),"two-participant example thresholds");
        if(id.equals("four"))check(chapter.thresholds().equals(new P4WorldRewardPolicy.Threshold(8,16,24)),"four-participant example thresholds");
        System.out.println("COLD_RETRY_AND_DUPLICATE_REFUSAL_PASS "+id);
    }
    private static YamlConfiguration yaml(Path p)throws Exception{var y=new YamlConfiguration();y.load(p.toFile());return y;}
    private static void templateExamples(Path dir)throws Exception {
        var desired=props(dir.resolve("desired-weights.properties"));
        var overlays=yaml(dir.resolve("loop-rewards.yml"));
        for(String category:List.of("weekly","festival")){
            String file=category.equals("weekly")?"rotation.yml":"calendar.yml";
            String group=category.equals("weekly")?"weekly":"festivals";
            var y=yaml(dir.resolve(file));
            var list=Expansion.templates(y,group); // actual runtime parser
            check(list.size()==1,"one proposed template per sample");
            var t=list.getFirst();String key=category+"."+t.id();
            if(category.equals("festival")){
                ConfigurationSection s=y.getConfigurationSection("festivals."+t.id());
                var start=LocalDate.parse(s.getString("start"));var end=LocalDate.parse(s.getString("end"));
                check(end.isAfter(start)&&!end.isAfter(start.plusDays(31)),"example date window");
            }
            // Parse companion overlay's real reward fields into Cycle's own structural checks,
            // without constructing Expansion (which requires plugin/world).
            var o=Objects.requireNonNull(overlays.getConfigurationSection(group+"."+t.id()));
            Map<String,Integer> pack=intMap(o.getConfigurationSection("pack"));
            Map<String,Integer> pool=intMap(o.getConfigurationSection("bonus-pool"));
            var raw=new ExpansionLedger.Cycle("future-"+t.id(),t.title(),category,START,END,t.era(),
                o.getString("reward",t.reward()),o.getInt("amount",t.amount()),t.goals(),pool,pack,o.getLong("coupons"),o.getString("display",""));
            var weights=ActivityPolicy.parse(desired.getProperty(key));
            check(ActivityPolicy.validate(raw.goals(),ActivityPolicy.VERSION,weights).equals(weights),"desired weights structural check");
            check(ActivityPolicy.freeze(raw,t.id()).equals(raw),"future ID does not silently activate pinned policy");
            System.out.println("FUTURE_TEMPLATE_STRUCTURAL_ONLY "+key+" goals="+raw.goals().size()+" weights="+weights);
        }
        var role=props(dir.resolve("roam-example.properties"));
        String id=role.getProperty("role");
        var c=NativeRoamingEncounter.roleCycle(START,Integer.parseInt(role.getProperty("era")),id,
            role.getProperty("site"),role.getProperty("meet"),role.getProperty("survey"));
        var f=ActivityPolicy.freeze(c,id);
        check(f.weights().values().stream().mapToInt(Integer::intValue).sum()==100,"existing native role weights");
        System.out.println("NATIVE_ROAM_ROLE_EXAMPLE "+id+" goals="+f.goals().stream().map(ExpansionLedger.Goal::id).toList()+" weights="+f.weights());
        // No call to native spawn, world, inventory, NPC click, or full plugin validate.
    }
    private static Map<String,Integer> intMap(ConfigurationSection s){
        Objects.requireNonNull(s);Map<String,Integer> m=new TreeMap<>();
        for(String k:s.getKeys(false)){Object v=s.get(k);check(v instanceof Integer,"overlay integer");m.put(k,(Integer)v);}return m;
    }
    public static void main(String[] args)throws Exception {
        Path input=Path.of(args[0]), templates=Path.of(args[1]), state=Path.of(args[2]);
        // Runner allocates a disposable directory outside production. This executable does
        // not accept a pre-existing ledger; use the runner, do not pass a production path.
        check(Files.isDirectory(state),"existing scratch dir");
        try(var files=Files.list(state)){check(files.findAny().isEmpty(),"fresh empty scratch directory");}
        var p=props(input);
        for(String id:p.getProperty("scenarios").split(",",-1)){
            check(id.matches("[a-z]{1,12}"),"synthetic scenario ID");
            demonstrate(state,id,people(p.getProperty(id)));
        }
        templateExamples(templates);
        System.out.println("REWARD_ACTIVITY_REUSE_EXAMPLE_PASS");
    }
}
