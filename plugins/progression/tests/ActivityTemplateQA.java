package io.wasteland.progression;
import org.bukkit.Material;import org.bukkit.configuration.file.YamlConfiguration;import org.bukkit.configuration.ConfigurationSection;import java.nio.file.*;import java.util.*;
public final class ActivityTemplateQA {
 static int n;static void ok(boolean x,String msg){n++;if(!x)throw new AssertionError(msg);}
 public static void main(String[] args)throws Exception{
  Path old=Path.of(args[0]),next=Path.of(args[1]);Map<String,String> fs=Map.of("rotation.yml","weekly","calendar.yml","festivals","expeditions.yml","expeditions","event-rules.yml","incidents");int pools=0,templates=0;
  for(var entry:fs.entrySet()){
   YamlConfiguration a=new YamlConfiguration(),b=new YamlConfiguration();a.load(old.resolve(entry.getKey()).toFile());b.load(next.resolve(entry.getKey()).toFile());ConfigurationSection os=a.getConfigurationSection(entry.getValue()),ns=b.getConfigurationSection(entry.getValue());
   ok(ns.getKeys(false).containsAll(os.getKeys(false)),"existing keys preserved");for(String id:os.getKeys(false)){var x=os.getConfigurationSection(id);var y=ns.getConfigurationSection(id);for(String key:x.getKeys(true))ok(Objects.equals(x.get(key),y.get(key))||x.isConfigurationSection(key)&&y.isConfigurationSection(key),"unchanged previous template "+id+":"+key);}
   for(String id:ns.getKeys(false)){var t=Expansion.template(id,ns.getConfigurationSection(id));templates++;if(!t.bonusPool().isEmpty()){pools++;for(var e:t.bonusPool().entrySet()){ok(Material.valueOf(e.getKey())!=Material.AIR,"valid enum");ok(e.getValue()>0&&e.getValue()<=512,"bounded material");}}else ok(id.equals("christmas2026"),"only active holiday remains old");}
  }
  ok(templates==22&&pools==21,"22 templates / 21 new profiles");System.out.println("P2_ACTIVITY_TEMPLATE_QA_OK assertions="+n+" templates="+templates+" bonusProfiles="+pools);
 }
}