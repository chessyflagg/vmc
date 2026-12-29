package io.wasteland.progression;
import com.google.gson.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
/** Small, original vanilla decoration kits. Distribution is only part of existing DONE memento transaction. */
final class ChapterDecorKit {
 static List<ItemStack> items(JavaPlugin plugin,int chapter){return items(plugin,chapter,Optional.empty());}
 static List<ItemStack> items(JavaPlugin plugin,int chapter,Optional<String> extra){
  try(var in=plugin.getResource("chapter-decor-v1.json")){
   if(in==null)throw new IOException("decor catalog missing");
   var doc=JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)).getAsJsonObject();
   if(!"p3-chapter-decor-v1".equals(doc.get("schema").getAsString()))throw new IOException("decor schema");
   var seen=new HashSet<Integer>();var matched=new ArrayList<ItemStack>();
   for(var row:doc.getAsJsonArray("kits")){
    var o=row.getAsJsonObject();int ch=o.get("chapter").getAsInt();
    if(ch<1||ch>16||!seen.add(ch))throw new IOException("decor chapter");
    var entries=o.getAsJsonObject("items");if(entries.size()<1||entries.size()>3)throw new IOException("decor stack count");
    for(var e:entries.entrySet()){
     Material m=Material.valueOf(e.getKey());int n=e.getValue().getAsInt();
     if(!m.isItem()||m.isAir()||m.isLegacy()||n<1||n>Math.min(8,m.getMaxStackSize()))throw new IOException("invalid decor item");
     if(ch==chapter)matched.add(new ItemStack(m,n));
    }
   }
   if(extra.isPresent()){
      if(!matched.isEmpty())throw new IOException("old decor kit already present; no duplicate kit");
      var row=JsonParser.parseString(extra.get()).getAsJsonObject();if(row.get("chapter").getAsInt()!=chapter||chapter<4)throw new IOException("extra decor chapter mismatch");
      var entries=row.getAsJsonObject("items");if(entries.size()<1||entries.size()>3)throw new IOException("extra decor stack count");
      for(var e:entries.entrySet()){
          Material m=Material.valueOf(e.getKey());int n=e.getValue().getAsInt();
          if(!m.isItem()||m.isAir()||m.isLegacy()||n<1||n>Math.min(8,m.getMaxStackSize()))throw new IOException("invalid extra decor item");
          matched.add(new ItemStack(m,n));
      }
    }
    return List.copyOf(matched);
  }catch(IOException|RuntimeException e){throw new IllegalStateException("decor kit catalog unavailable",e);}
 }
}
