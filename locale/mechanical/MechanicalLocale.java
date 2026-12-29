package io.wasteland.mechanical;
import anon.def9a2a4.corelib.CustomBlockRegistry;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
/** Display-only catalog overlay. Never mutates registries, recipe definitions, player items or native actions. */
public final class MechanicalLocale extends JavaPlugin implements Listener{
 private static final String HOLDER="anon.def9a2a4.corelib.CatalogHolder";
 private static final PlainTextComponentSerializer PLAIN=PlainTextComponentSerializer.plainText();
 private static final Pattern HAN=Pattern.compile("\\p{IsHan}");
 private static final Pattern COUNT=Pattern.compile("^([0-9]+) items?$");
 private static final Pattern NUMBER=Pattern.compile("[0-9]+(?:[.,][0-9]+)*");
 private record Rule(String id,String en,String zh,String display,Map<String,String> lore){}
 private final Map<String,Rule> rules=new LinkedHashMap<>();
 private ClassLoader nativeLoader;
 private static final Map<String,String> UI=Map.ofEntries(
  Map.entry("previous page","上一页"),Map.entry("next page","下一页"),Map.entry("back","返回"),Map.entry("close","关闭"),
  Map.entry("search: /defcorelib catalog search <query>","搜索：/defcorelib catalog search <中文或英文>"),
  Map.entry("click to browse","点击浏览"),Map.entry("click to view","点击查看"),Map.entry("left-click: details","左键：查看详情"),
  Map.entry("right-click: give","右键：获取（仅管理）"),Map.entry("right-click to get one.","右键获取一个（仅管理）"),
  Map.entry("no matches","未找到匹配物品"),Map.entry("empty","暂无内容"),Map.entry("cut from","切割原料"),Map.entry("cuts into","切割产物"),
  Map.entry("→ (shapeless)","→（无序配方）"),Map.entry("mech","动力机械 (mech)"),Map.entry("mechanism","动力机械 (Mechanism)"),Map.entry("mechanisms","动力机械 (Mechanisms)"),
  Map.entry("blockships","方块船 (BlockShips)"),Map.entry("bbanners","大型旗帜 (BetterBanners)"),Map.entry("betterbanners","大型旗帜 (BetterBanners)"),
  Map.entry("demo","演示示例 (demo)"),Map.entry("railbound","轨道运输 (Railbound)"),Map.entry("redstonedisplays","红石显示 (Redstone Displays)"),Map.entry("corelib","核心组件 (CoreLib)"),Map.entry("defcorelib","核心组件 (DefCoreLib)"),Map.entry("verticalslabs","竖直台阶 (VerticalSlabs)"),Map.entry("pipes","管道 (Pipes)"),Map.entry("all","全部")
 );
 private static String plain(Component c){return c==null?"":PLAIN.serialize(c);}
 private static String withoutColor(String s){return s.replaceFirst("^&[0-9a-fk-or]","");}
 private static List<String> nums(String s){var l=new ArrayList<String>();var m=NUMBER.matcher(s);while(m.find())l.add(m.group());return l;}
 @Override public void onEnable(){
  saveDefaultConfig();if(!getConfig().getBoolean("enabled",true)){getLogger().info("Mechanical locale disabled");return;}
  var nativePlugin=Bukkit.getPluginManager().getPlugin("DefCoreLib");
  if(nativePlugin==null||!nativePlugin.isEnabled()||!nativePlugin.getDescription().getVersion().equals("0.5.0")){
   getLogger().warning("Unsupported DefCoreLib version; using original catalog.");return;
  }
  nativeLoader=nativePlugin.getClass().getClassLoader();
  try(var input=getResource("mechanical-zh.tsv");var in=new BufferedReader(new InputStreamReader(Objects.requireNonNull(input),StandardCharsets.UTF_8))){
   for(String row;(row=in.readLine())!=null;){
    String[] p=row.split("\\t",-1);if(p.length!=5||!p[0].matches("(?:mech|verticalslabs|demo|railbound|redstonedisplays|blockships):[a-z0-9_]+"))throw new IOException("bad rule");
    String en=withoutColor(p[1]),display=withoutColor(p[2]),zh=display.replaceFirst(" \\(.*\\)$","");
    String[] a=p[3].split("\\|",-1),b=p[4].split("\\|",-1);if(a.length!=b.length||!HAN.matcher(zh).find()||!display.endsWith(" ("+en+")"))throw new IOException("bad rule: "+p[0]);
    Map<String,String> lore=new LinkedHashMap<>();for(int i=0;i<a.length;i++)if(!a[i].isBlank()){String from=withoutColor(a[i]),to=withoutColor(b[i]);if(!nums(from).equals(nums(to)))throw new IOException("numeric drift "+p[0]+" "+from);lore.put(from,to);}
    if(rules.put(p[0],new Rule(p[0],en,zh,display,Map.copyOf(lore)))!=null)throw new IOException("duplicate");
   }
   if(rules.size()!=213)throw new IOException("coverage "+rules.size());
   getServer().getPluginManager().registerEvents(this,this);getLogger().info("Mechanical catalog locale ready: "+rules.size()+" exact item rules, "+UI.size()+" UI labels. No registry mutation.");
  }catch(Exception e){rules.clear();getLogger().warning("Mechanical locale inactive: "+e.getMessage());}
 }
 private boolean eligible(Player p){return !p.isOp()&&!p.hasPermission("corelib.admin")&&p.hasPermission("corelib.catalog")&&p.locale().getLanguage().equals("zh");}
  /** Only catalog titles are changed; the same native view, slot mappings and click handler remain. */
 private String humanTitle(String title){
   if(title.equals("Catalog"))return "机械配方目录";
   String prefix=title.startsWith("Catalog: ")?"Catalog: ":title.startsWith("Search: ")?"Search: ":null;
   if(prefix==null)return null;
   String term=title.substring(prefix.length());
   String t=ui(term);
   if(t==null){
     Rule exact=rules.get(term);
     if(exact!=null)t=exact.zh();
     else{
      List<Rule> matches=rules.values().stream().filter(r->r.en().equals(term)).toList();
      if(matches.size()==1)t=matches.getFirst().zh();
     }
    }
   return (prefix.startsWith("Search")?"搜索：":"配方目录：")+(t==null?term:t);
 }
 private Rule contributionRule(ItemStack original){
   var meta=original.getItemMeta();
   if(meta==null||meta.displayName()==null)return null;
   String name=plain(meta.displayName());
   var matches=rules.values().stream().filter(r->r.id().startsWith("blockships:")&&!r.id().equals("blockships:ship_wheel")&&r.en().equals(name)).toList();
   return matches.size()==1?matches.getFirst():null;
 }
 private String ui(String raw){String n=UI.get(raw.toLowerCase(Locale.ROOT));if(n!=null&&!raw.equals(n))return n;var m=COUNT.matcher(raw);return m.matches()?m.group(1)+" 项物品":null;}
 private Component replace(Component origin,String text){return Component.text(text).style(origin.style());}
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void preview(InventoryOpenEvent e){
  if(!(e.getPlayer() instanceof Player p)||!eligible(p)||rules.isEmpty())return;
  var inv=e.getInventory();var holder=inv.getHolder();if(holder==null||!holder.getClass().getName().equals(HOLDER)||holder.getClass().getClassLoader()!=nativeLoader)return;
  String translatedTitle=humanTitle(plain(e.getView().title()));
  if(translatedTitle!=null){
   // CraftInventoryView setTitle sends an open-screen update. Wait for the original native
   // OPEN packet, and only touch the same still-open read-only catalog view.
   var view=e.getView();
   getServer().getScheduler().runTask(this,()->{
    if(!p.isOnline()||!eligible(p)||p.getOpenInventory().getTopInventory()!=inv||p.getOpenInventory().getTopInventory().getHolder()!=holder)return;
    try{view.setTitle(translatedTitle);}catch(UnsupportedOperationException|IllegalStateException ignored){/* fail closed */}
   });
  }
  for(int i=0;i<inv.getSize();i++){ItemStack original=inv.getItem(i);if(original==null||original.getType().isAir())continue;
   try{
    String id=CustomBlockRegistry.getItemTypeId(original);var rule=rules.get(id); if(rule==null && id==null)rule=contributionRule(original);
    var copy=original.clone();var meta=copy.getItemMeta();if(meta==null)continue;boolean updated=false;
    Component name=meta.displayName();if(name!=null){String raw=plain(name),translated=rule!=null&&rule.en().equals(raw)?rule.display():ui(raw);
     if(translated!=null){meta.displayName(replace(name,translated));updated=true;}}
    var ls=meta.lore();if(ls!=null){var next=new ArrayList<Component>(ls.size());boolean loreChanged=false;
     for(var line:ls){String raw=plain(line),t=rule==null?null:rule.lore().get(raw);if(t==null)t=ui(raw);
      if(t!=null){next.add(replace(line,t));loreChanged=true;}else next.add(line);}
     if(loreChanged){meta.lore(next);updated=true;}}
    if(updated&&copy.setItemMeta(meta)&&Objects.equals(id,CustomBlockRegistry.getItemTypeId(copy)))inv.setItem(i,copy);
   }catch(RuntimeException|LinkageError ignored){/* Leave this preview untouched on incompatible item. */}
  }
 }
 @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void search(PlayerCommandPreprocessEvent e){
  var p=e.getPlayer();if(!eligible(p)||rules.isEmpty())return;
  String[] a=e.getMessage().trim().split("\\s+",4);
  if(a.length!=4||!a[0].equalsIgnoreCase("/defcorelib")||!a[1].equalsIgnoreCase("catalog")||!a[2].equalsIgnoreCase("search")||!HAN.matcher(a[3]).find())return;
  String q=a[3].strip();if(q.length()>40)return;
  List<Rule> matches=rules.values().stream().filter(r->r.zh().equals(q)).toList();
  if(matches.isEmpty())matches=rules.values().stream().filter(r->r.zh().contains(q)).toList();
  if(matches.size()==1){e.setMessage("/defcorelib catalog search "+matches.getFirst().id());return;}
  e.setCancelled(true);
  if(matches.isEmpty()){p.sendMessage(Component.text("没有匹配的中文机械。也可输入英文名称或 ID。"));return;}
  p.sendMessage(Component.text("中文匹配 "+matches.size()+" 项，点击查看对应配方："));
  matches.stream().limit(12).forEach(r->p.sendMessage(Component.text("["+r.display()+"]").clickEvent(ClickEvent.runCommand("/defcorelib catalog search "+r.id()))));
  if(matches.size()>12)p.sendMessage(Component.text("请进一步缩小关键词。"));
 }
}
