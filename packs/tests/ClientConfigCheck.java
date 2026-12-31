import java.nio.file.*;
import java.util.*;
import com.google.gson.Gson;
import xaero.hud.category.serialization.data.ObjectCategoryDataGsonSerializer;
import xaero.hud.minimap.radar.category.serialization.data.EntityRadarCategoryData;
import xaero.hud.category.rule.ExcludeListMode;
import me.shedaniel.cloth.clothconfig.shadowed.blue.endless.jankson.Jankson;
public class ClientConfigCheck {
 static void check(boolean b,String m){if(!b)throw new AssertionError(m);}
 static List<String> list(Iterator<String> it){List<String> l=new ArrayList<>();it.forEachRemaining(l::add);return l;}
 static Map<String,Object> settings(EntityRadarCategoryData c){Map<String,Object> m=new HashMap<>();c.getSettingOverrideIterator().forEachRemaining(e->m.put(e.getKey(),e.getValue()));return m;}
 static Object field(Object o,String name)throws Exception{var f=o.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(o);}
 public static void main(String[] args)throws Exception{
  var g=ObjectCategoryDataGsonSerializer.Builder.begin(new Gson(),EntityRadarCategoryData.class).setDefault().build();
  var root=g.deserialize(Files.readString(Path.of(args[0],"xaero-entity-radar.json")));
  check(root.getExcludeMode()==ExcludeListMode.ALL_BUT&&list(root.getExcludeListIterator()).equals(List.of("minecraft:player","minecraft:villager")),"root whitelist");
  check(Boolean.FALSE.equals(settings(root).get("displayed")),"root fallback hidden");
  var it=root.getSubCategoryIterator();var players=it.next();var npc=it.next();
  check(!it.hasNext()&&"players".equals(players.getHardInclude()),"only player category and public NPC category");
  check(Boolean.TRUE.equals(settings(players).get("displayed")),"player enabled");
  check(list(npc.getIncludeListIterator()).equals(List.of("minecraft:villager"))&&npc.getExcludeMode()==ExcludeListMode.ALL_BUT,"named villager only");
  check(list(npc.getExcludeListIterator()).equals(List.of("custom-name;营地工程师","custom-name;战地医官"))&&Boolean.TRUE.equals(settings(npc).get("displayed")),"NPC names");
  check(g.deserialize(g.serialize(root)).getSubCategoryIterator().hasNext(),"native codec roundtrip");
  Class<?> c=Class.forName("vazkii.neat.NeatFabricConfig$Client");
  Object n=Jankson.builder().build().fromJsonCarefully(Files.readString(Path.of(args[0],"neat-client.json5")),c);
  check(field(n,"maxDistance").equals(18)&&field(n,"maxDistanceWithoutLineOfSight").equals(0),"Neat range and no through wall");
  check(field(n,"showOnPlayers").equals(false)&&field(n,"showOnPassive").equals(false)&&field(n,"showOnHostile").equals(true)&&field(n,"showOnBosses").equals(true),"Neat categories");
  check(field(n,"showPercentage").equals(false)&&field(n,"enableDebugInfo").equals(false),"Neat clutter");
  check(field(n,"showFullHealth").equals(true)&&((List<?>)field(n,"blacklist")).contains("minecraft:armor_stand"),"unmodified native defaults");
  System.out.println("CLIENT_NATIVE_CONFIG_CODEC_PASS 12");
 }
}
