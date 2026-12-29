package io.wasteland.progression;
import com.deleted.xapocalypse.xApocalypse;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import java.io.*;
import java.nio.file.*;
import java.util.*;

final class DifficultyProfiles {
    final xApocalypse xa; final SpawnBalance spawn;
    final Path main, infection; final List<Profile> profiles;
    record Profile(Map<String,Object> main,Map<String,Object> infection){}
    DifficultyProfiles(xApocalypse xa,Path settings,SpawnBalance spawn)throws Exception{
        this.xa=xa; this.spawn=spawn; main=xa.getDataFolder().toPath().resolve("config.yml"); infection=xa.getDataFolder().toPath().resolve("infection.yml");
        if(!Files.exists(settings)){
            var y=new YamlConfiguration();y.set("schema",1);
            for(int i=0;i<4;i++){Profile p=profile(i);String root="era-"+(i+1)+".";
                for(var e:p.main.entrySet())y.set(root+"apocalypse."+e.getKey(),e.getValue());
                for(var e:p.infection.entrySet())y.set(root+"infection."+e.getKey(),e.getValue());
            }
            atomic(settings,y.saveToString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        var y=load(settings);if(y.getInt("schema")!=1)throw new IllegalArgumentException("difficulty profiles schema");
        List<Profile> list=new ArrayList<>();
        for(int i=0;i<4;i++){
            Profile defaults=profile(i);String root="era-"+(i+1)+".";
            Map<String,Object> m=readValues(y,root+"apocalypse.",defaults.main),n=readValues(y,root+"infection.",defaults.infection);
            validateProfile(m,n);list.add(new Profile(Map.copyOf(m),Map.copyOf(n)));
        }
        profiles=List.copyOf(list);
    }
    static Map<String,Object> readValues(YamlConfiguration y,String root,Map<String,Object> defaults){
        Map<String,Object> result=new LinkedHashMap<>();
        for(var e:defaults.entrySet()){
            Object v=y.get(root+e.getKey()),d=e.getValue();
            if(d instanceof Integer){if(!(v instanceof Number n)||!Double.isFinite(n.doubleValue())||n.doubleValue()!=n.intValue())throw new IllegalArgumentException("integer required "+root+e.getKey());result.put(e.getKey(),n.intValue());}
            else if(d instanceof Double){if(!(v instanceof Number n)||!Double.isFinite(n.doubleValue()))throw new IllegalArgumentException("number required "+root+e.getKey());result.put(e.getKey(),n.doubleValue());}
            else if(d instanceof Boolean){if(!(v instanceof Boolean))throw new IllegalArgumentException("boolean required "+root+e.getKey());result.put(e.getKey(),v);}
            else throw new IllegalArgumentException("unknown profile type");
        }return result;
    }
    static double number(Map<String,Object> m,String k){return ((Number)m.get(k)).doubleValue();}
    static void range(Map<String,Object> m,String k,double min,double max){double n=number(m,k);if(n<min||n>max)throw new IllegalArgumentException("unsafe difficulty: "+k+"="+n);}
    static void validateProfile(Map<String,Object> a,Map<String,Object> b){
        range(a,"performance.max-total-zombies",1,80);range(a,"apocalypse-settings.spawn-rate",600,72000);
        range(a,"apocalypse-settings.max-single-horde-size",1,12);range(a,"apocalypse-settings.base-horde-size",1,12);range(a,"apocalypse-settings.horde-variance",0,12);
        if(number(a,"apocalypse-settings.base-horde-size")>number(a,"apocalypse-settings.max-single-horde-size"))throw new IllegalArgumentException("base horde exceeds maximum");
        if(number(a,"apocalypse-settings.max-single-horde-size")>number(a,"performance.max-total-zombies"))throw new IllegalArgumentException("horde exceeds world cap");
        range(a,"zombie-settings.health",1,100);range(a,"zombie-settings.damage",0,20);range(a,"zombie-settings.speed",.05,.5);
        range(a,"zombie-classes.tank.health",1,100);range(a,"zombie-classes.runner.speed",.05,.5);
        range(a,"zombie-classes.psychopath.attack-bonus",0,10);range(a,"zombie-classes.psychopath.speed-bonus",0,.15);range(a,"zombie-classes.veteran.attack-bonus",0,10);
        range(a,"bloodmoon.interval-days",1,365);double sum=0;
        for(String k:a.keySet())if(k.startsWith("zombie-classes.weights.")){range(a,k,0,1);sum+=number(a,k);}else if(k.startsWith("bloodmoon.multipliers.")){range(a,k,.5,3);}
        if(Math.abs(sum-1)>.00001)throw new IllegalArgumentException("zombie class weights must sum to 1");
        for(String k:b.keySet())range(b,k,0,1);
    }
    static Profile profile(int i){
        if(i<0||i>3)throw new IllegalArgumentException("era");
        Map<String,Object> a=new LinkedHashMap<>(), b=new LinkedHashMap<>();
        a.put("performance.max-total-zombies",new int[]{20,30,42,55}[i]);
        a.put("apocalypse-settings.spawn-rate", new int[]{4800,3600,3000,2400}[i]);
        a.put("apocalypse-settings.max-single-horde-size",new int[]{2,3,4,6}[i]);
        a.put("apocalypse-settings.base-horde-size",new int[]{1,2,3,3}[i]);
        a.put("apocalypse-settings.horde-variance",new int[]{1,1,1,2}[i]);
        a.put("zombie-settings.health",new double[]{18,21,23,25}[i]);
        a.put("zombie-settings.damage",new double[]{2,4,5,6}[i]);
        a.put("zombie-settings.speed",new double[]{.23,.27,.30,.32}[i]);
        a.put("zombie-classes.tank.health",new double[]{24,32,42,50}[i]);
        a.put("zombie-classes.runner.speed",new double[]{.25,.30,.34,.38}[i]);
        a.put("zombie-classes.psychopath.attack-bonus",new double[]{0,1,1.5,2}[i]);
        a.put("zombie-classes.psychopath.speed-bonus",new double[]{0,.03,.05,.08}[i]);
        a.put("zombie-classes.veteran.attack-bonus",new double[]{0,1,2,4}[i]);
        String[] keys={"SWARMER","TANK","RUNNER","NURSE","SPITTER","SCORCHED","PSYCHOPATH","FROST","WEBBER","BURSTER","MINER"};
        double[][] weights={{.96,0,0,0,0,0,0,.04,0,0,0},{.78,.02,.05,.03,.03,.01,.01,.04,.01,0,.02},{.61,.03,.10,.05,.05,.03,.02,.04,.03,.01,.03},{.46,.03,.18,.07,.07,.04,.03,.04,.03,.02,.03}};
        for(int n=0;n<keys.length;n++)a.put("zombie-classes.weights."+keys[n],weights[i][n]);
        a.put("bloodmoon.enabled",i>0);
        a.put("bloodmoon.interval-days",30);
        a.put("bloodmoon.multipliers.health",new double[]{1,1.15,1.30,1.5}[i]);
        a.put("bloodmoon.multipliers.damage",new double[]{1,1.05,1.15,1.3}[i]);
        a.put("bloodmoon.multipliers.speed",new double[]{1,1.00,1.05,1.1}[i]);
        a.put("bloodmoon.multipliers.horde-size",new double[]{1,1.0,1.1,1.25}[i]);
        String[] types={"ZOMBIE","HUSK","DROWNED","RUNNER","MUTANT","FROSTBITE"};
        double[][] bites={{.03,.05,.04,.06,.08,.04},{.06,.10,.08,.12,.16,.08},{.10,.16,.13,.20,.28,.14},{.15,.25,.20,.30,.40,.20}};
        for(int n=0;n<types.length;n++)b.put("bite-chances."+types[n],bites[i][n]);
        return new Profile(Map.copyOf(a),Map.copyOf(b));
    }
    static YamlConfiguration load(Path p)throws Exception{
        if(!Files.isRegularFile(p))throw new IOException("missing "+p);
        var yaml=new YamlConfiguration();yaml.load(p.toFile());return yaml;
    }
    static boolean equalsValues(YamlConfiguration y,Map<String,Object> expected){
        for(var e:expected.entrySet()){
            Object v=y.get(e.getKey()),w=e.getValue();
            if(v instanceof Number n && w instanceof Number m){if(Math.abs(n.doubleValue()-m.doubleValue())>1e-8)return false;}
            else if(!Objects.equals(v,w))return false;
        }return true;
    }
    boolean matchesDisk(int era)throws Exception{
        var p=profiles.get(era);return equalsValues(load(main),p.main)&&equalsValues(load(infection),p.infection);
    }
    boolean matches(int era)throws Exception{return matchesDisk(era)&&spawn.era()==era&&spawn.runtimeMatches(era);}
    static void atomic(Path path,byte[] data)throws IOException{
        Path tmp=Files.createTempFile(path.getParent(),path.getFileName().toString(),".tmp");
        try{try(var out=new FileOutputStream(tmp.toFile())){out.write(data);out.getFD().sync();}
            Files.move(tmp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp);}
    }
    static byte[] patch(Path file,Map<String,Object> expected)throws Exception{
        var y=load(file);for(var e:expected.entrySet())y.set(e.getKey(),e.getValue());
        return y.saveToString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    boolean noBloodMoon(){for(World w:xa.getServer().getWorlds())if(xa.isBloodMoonActive(w))return false;return true;}
    /** Applies only owned keys, preserving unrelated settings. Caller owns durable APPLYING and safe dawn. */
    void apply(int era)throws Exception{
        if(!noBloodMoon())throw new IllegalStateException("active Blood Moon");
        byte[] originalMain=Files.readAllBytes(main), originalInfection=Files.readAllBytes(infection);
        int oldEra=spawn.era(); Profile p=profiles.get(era);byte[] nextMain=patch(main,p.main),nextInfection=patch(infection,p.infection);
        try{
            atomic(main,nextMain);atomic(infection,nextInfection);xa.reloadAll();spawn.apply(era);
            if(!matches(era))throw new IOException("profile disk readback failed");
            // reloadAll reloads plugin config; runtime Blood Moon multipliers are public.
            if(Math.abs(xa.getBloodMoon().getHealthMult()-((Number)p.main.get("bloodmoon.multipliers.health")).doubleValue())>1e-8
                || Math.abs(xa.getBloodMoon().getDamageMult()-((Number)p.main.get("bloodmoon.multipliers.damage")).doubleValue())>1e-8)
                throw new IllegalStateException("runtime Blood Moon multiplier mismatch");
        }catch(Exception e){
            try{atomic(main,originalMain);atomic(infection,originalInfection);xa.reloadAll();spawn.apply(oldEra);}
            catch(Exception rollback){e.addSuppressed(rollback);}
            throw e;
        }
    }
}
