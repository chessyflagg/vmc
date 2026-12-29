package io.wasteland.progression;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.file.StandardCopyOption.*;

/**
 * Small durable counter store for P3-E combat loot (single properties file, atomic temp+fsync+rename,
 * sticky fault on write failure). Stores:
 * - kill.<uuid>.<VARIANT> = lifetime eligible-kill count for fixed deterministic per-type pity.
 * - daily.<uuid>.ordinary / daily.<uuid>.event = bounded per-Beijing-day loot counters.
 * Old-day counters are dropped on day rollover; per-variant pity counts persist across restarts/days.
 * Writes occur only on eligible loot-bearing kills (bounded by daily caps), never per tick.
 */
final class CombatLootLedger {
    static final int MAX_KEYS = 20000;
    record OrdinaryStep(long killCount,int dailyUsed){}
    private final Path file;private Properties p=new Properties();private boolean fault;
    CombatLootLedger(Path file)throws IOException{
        this.file=file;
        if(Files.exists(file))try(InputStream in=Files.newInputStream(file)){p.load(in);if(!"1".equals(p.getProperty("schema")))throw new IOException("invalid combat loot schema");}
        else{p.setProperty("schema","1");save(p);}
    }
    boolean fault(){return fault;}
    private void save(Properties s)throws IOException{
        Path t=Files.createTempFile(file.getParent(),"combat-loot-",".tmp");
        try{try(FileOutputStream out=new FileOutputStream(t.toFile())){s.store(out,"Wasteland combat loot schema 1");out.getFD().sync();}Files.move(t,file,ATOMIC_MOVE,REPLACE_EXISTING);}
        finally{Files.deleteIfExists(t);}
    }
    private void rollover(Map<String,String> q,String day){
        if(day.equals(q.getOrDefault("day","")))return;
        q.keySet().removeIf(k->k.startsWith("daily."));
        q.put("day",day);
    }
    private static String uuid(UUID id){return Objects.requireNonNull(id,"player").toString();}
    private static String variant(String v){if(v==null||!v.matches("[A-Z0-9_]{1,32}"))return "UNKNOWN";return v;}
    private static String validDay(String d){if(d==null||!d.matches("\\d{4}-\\d{2}-\\d{2}"))throw new IllegalArgumentException("day");return d;}
    private static int todayCount(Properties q,String day,String player,String bucket){
        if(!day.equals(q.getProperty("day","")))return 0;
        return Integer.parseInt(q.getProperty("daily."+player+"."+bucket,"0"));
    }
    /** Atomically counts one eligible ordinary loot-bearing kill, or returns null at the daily cap. */
    synchronized OrdinaryStep recordOrdinary(UUID player,String variantName,String day,int dailyCap)throws IOException{
        if(fault)throw new IOException("combat loot storage fault");
        if(dailyCap<1||dailyCap>1000)return null;
        String u=uuid(player),v=variant(variantName),d=validDay(day);
        int used=todayCount(p,d,u,"ordinary");
        if(used>=dailyCap)return null;
        String kk="kill."+u+"."+v;
        if(!p.containsKey(kk)&&p.size()>=MAX_KEYS)return null;
        TreeMap<String,String> q=new TreeMap<>();for(String k:p.stringPropertyNames())q.put(k,p.getProperty(k));
        rollover(q,d);
        int nextUsed=used+1;
        long prior;try{prior=Long.parseLong(q.getOrDefault(kk,"0"));}catch(NumberFormatException ex){prior=0L;}
        if(prior>=1_000_000L)return null;
        long next=prior+1L;
        q.put(kk,Long.toString(next));q.put("daily."+u+".ordinary",Integer.toString(nextUsed));
        persist(q);return new OrdinaryStep(next,nextUsed);
    }
    /** Atomically counts one elite/boss loot-bearing kill (weighted cost 2/4), false at daily cap. */
    synchronized boolean recordElite(UUID player,String category,String day,int dailyCap)throws IOException{
        if(fault)throw new IOException("combat loot storage fault");
        if(dailyCap<1||dailyCap>1000)return false;
        int cost=switch(category==null?"":category){case "BOSS"->CombatLootPolicy.BOSS_POINT_COST;case "ELITE"->CombatLootPolicy.ELITE_POINT_COST;default->Integer.MAX_VALUE;};
        if(cost==Integer.MAX_VALUE)return false;
        String u=uuid(player),d=validDay(day);
        int used=todayCount(p,d,u,"event");
        if(used+cost>dailyCap)return false;
        TreeMap<String,String> q=new TreeMap<>();for(String k:p.stringPropertyNames())q.put(k,p.getProperty(k));
        rollover(q,d);
        q.put("daily."+u+".event",Integer.toString(used+cost));
        persist(q);return true;
    }
    record Personal(UUID mob,String status,String day,List<CombatLootPolicy.Drop> drops){}
    private static String personalKey(UUID player,UUID mob){return "personal."+uuid(player)+"."+uuid(mob);}
    private static String encodePersonal(Personal r){
        return r.status()+"|"+r.day()+"|"+String.join(",",r.drops().stream().map(d->d.material()+":"+d.amount()).toList());
    }
    private static Personal decodePersonal(UUID mob,String raw){
        String[] f=raw.split("\\|",-1);
        if(f.length!=3||!Set.of("AVAILABLE","IN_FLIGHT","DONE").contains(f[0]))throw new IllegalArgumentException("bad personal loot state");
        var ds=new ArrayList<CombatLootPolicy.Drop>();
        for(String x:f[2].split(",")){String[] d=x.split(":",-1);if(d.length!=2)throw new IllegalArgumentException("bad loot");ds.add(new CombatLootPolicy.Drop(d[0],Integer.parseInt(d[1])));}
        if(ds.isEmpty()||ds.size()>CombatLootPolicy.MAX_DROPS_PER_KILL)throw new IllegalArgumentException("bad personal loot bounds");
        return new Personal(mob,f[0],validDay(f[1]),List.copyOf(ds));
    }
    private TreeMap<String,String> snapshot(){TreeMap<String,String> q=new TreeMap<>();for(String k:p.stringPropertyNames())q.put(k,p.getProperty(k));return q;}
    /** Real elite combat evidence only. Atomic daily cap + personal delivery receipt; no repeat on mob UUID. */
    synchronized boolean recordPersonalEvent(UUID player,UUID mob,String category,String day,int cap,List<CombatLootPolicy.Drop> drops)throws IOException{
        if(fault)throw new IOException("combat loot storage fault");
        int cost=switch(category){case "BOSS"->CombatLootPolicy.BOSS_POINT_COST;case "ELITE"->CombatLootPolicy.ELITE_POINT_COST;default->0;};
        String u=uuid(player),d=validDay(day),key=personalKey(player,mob);
        if(cap<=0||cap>1000||cost==0||drops==null||drops.isEmpty()||drops.size()>CombatLootPolicy.MAX_DROPS_PER_KILL||p.containsKey(key))return false;
        int used=todayCount(p,d,u,"event");if(used+cost>cap)return false;
        var q=snapshot();rollover(q,d);
        String cutoff=java.time.LocalDate.parse(d).minusDays(30).toString();
        q.entrySet().removeIf(e->e.getKey().startsWith("personal.")&&e.getValue().startsWith("DONE|")&&e.getValue().substring(5,15).compareTo(cutoff)<0);
        if(q.size()>=MAX_KEYS)return false;
        q.put("daily."+u+".event",Integer.toString(used+cost));
        q.put(key,encodePersonal(new Personal(mob,"AVAILABLE",d,List.copyOf(drops))));
        persist(q);return true;
    }
    synchronized List<Personal> personal(UUID player){
        String prefix="personal."+uuid(player)+".";
        var list=new ArrayList<Personal>();
        for(String k:p.stringPropertyNames())if(k.startsWith(prefix)){
            Personal r=decodePersonal(UUID.fromString(k.substring(prefix.length())),p.getProperty(k));
            if(!r.status().equals("DONE"))list.add(r);
        }
        list.sort(Comparator.comparing(Personal::day).thenComparing(r->r.mob().toString()));return List.copyOf(list);
    }
    synchronized boolean changePersonal(UUID player,UUID mob,String expected,String next)throws IOException{
        if(fault)throw new IOException("combat loot storage fault");
        if(!Set.of("AVAILABLE:IN_FLIGHT","IN_FLIGHT:AVAILABLE","IN_FLIGHT:DONE").contains(expected+":"+next))return false;
        String key=personalKey(player,mob),raw=p.getProperty(key);if(raw==null)return false;
        var record=decodePersonal(mob,raw);if(!expected.equals(record.status()))return false;
        var q=snapshot();q.put(key,encodePersonal(new Personal(mob,next,record.day(),record.drops())));persist(q);return true;
    }
    private void persist(TreeMap<String,String> q)throws IOException{
        Properties next=new Properties();next.putAll(q);
        try{save(next);p=next;}catch(IOException ex){fault=true;throw ex;}
    }
    synchronized long killCount(UUID player,String variantName){
        return Long.parseLong(p.getProperty("kill."+uuid(player)+"."+variant(variantName),"0"));
    }
    synchronized int dailyUsed(UUID player,String day,String bucket){
        return todayCount(p,validDay(day),uuid(player),bucket);
    }
}
