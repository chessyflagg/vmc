package io.wasteland.guide;
import com.balugaq.jeg.api.groups.SearchGroup;
import com.balugaq.jeg.api.SearchGroupLoader;
import com.balugaq.jeg.api.interfaces.JEGSlimefunGuideImplementation;
import com.balugaq.jeg.api.objects.enums.PatchScope;
import com.balugaq.jeg.api.objects.events.PatchEvent;
import com.balugaq.jeg.utils.GuideUtil;
import com.google.gson.*;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerProfile;
import io.github.thebusybiscuit.slimefun4.core.guide.*;
import io.github.thebusybiscuit.slimefun4.core.services.localization.*;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import net.kyori.adventure.text.*;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.event.player.PlayerLocaleChangeEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;

public final class GuideLocale extends JavaPlugin implements Listener {
    private static final PlainTextComponentSerializer PLAIN=PlainTextComponentSerializer.plainText();
    private record Rule(String id,Material material,String target,Set<String> originals,Map<String,String> lines) {}
    private record Alias(String id,String cn,String en) {}
    private static Map<String,Rule> rules=Map.of();
    private static Map<String,Alias> aliases=Map.of();
    private static final Set<PatchScope> ITEM_SCOPES=EnumSet.of(PatchScope.SlimefunItem,PatchScope.SearchItem,PatchScope.BookMarkItem,PatchScope.ItemMarkItem,PatchScope.ItemRecipeIngredient,PatchScope.ItemRecipeOut,PatchScope.RecipeDisplay,PatchScope.CerRecipeInput,PatchScope.CerRecipeOutput,PatchScope.CerRecipe);
    private static final Set<PatchScope> BUTTONS=EnumSet.of(PatchScope.Back,PatchScope.Search,PatchScope.RealTimeSearch,PatchScope.BookMark,PatchScope.ItemMark,PatchScope.PreviousPage,PatchScope.NextPage,PatchScope.Settings,PatchScope.ItemWiki,PatchScope.SlimefunWiki,PatchScope.SlimefunSourceCode);
    private static final Map<String,String> BUTTON_NAMES=Map.ofEntries(
        Map.entry("Ui Back","返回"),Map.entry("Ui Search","搜索"),Map.entry("Ui Previous","上一页"),Map.entry("Ui Previous Inactive","已是第一页"),
        Map.entry("Ui Next","下一页"),Map.entry("Ui Next Inactive","已是最后一页"),Map.entry("Bookmark Item","收藏物品"),Map.entry("Bookmarks","收藏夹"),
        Map.entry("Item Marks","物品标记"),Map.entry("Wiki","百科"),Map.entry("Documentation Wiki","文档百科"),Map.entry("Settings","设置"));
    private static final List<String> GROUPS=List.of("alloys","armour","casts","materials","properties","modifications","molten","parts","part-dict","tools","workstations");
    private static final Pattern TOKENS=Pattern.compile("[0-9]+(?:[.,][0-9]+)*|%|\\{[^}]+\\}|%[A-Za-z_]+%");
    private final Map<UUID,Long> cooldown=new HashMap<>();
    private JsonObject staticText;
    private final Map<UUID,Long> lastGuidePatch=new HashMap<>();
    private final Map<String,Material> vanilla=new HashMap<>();
    private final Map<String,String> vanillaEnglish=new HashMap<>();
    private final Map<LanguageFile,YamlConfiguration> languageBase=new EnumMap<>(LanguageFile.class);
    private boolean ready=false; private boolean warned=false; private long changedItems=0,changedLines=0,searches=0;
    private Language defaultPatched,namedPatched;
    private record DoctorHook(RegisteredListener original, RegisteredListener wrapper) {}
    private final List<DoctorHook> doctorHooks=new ArrayList<>();
    private long guideDoctorSkipped=0, doctorDelegated=0;
    private BukkitTask refreshTask;
    private long startupMillis;
    private record CatalogStamp(long englishTime,long englishSize,long referenceTime,long referenceSize) {}
    private CatalogStamp stableStamp;
    private CatalogStamp catalogStamp() throws IOException {
        Path loc=getDataFolder().toPath().getParent().resolve("SlimefunLegacyTranslation");
        Path en=loc.resolve("english.generated.json"), ref=loc.resolve("reference.json");
        return new CatalogStamp(Files.getLastModifiedTime(en).toMillis(),Files.size(en),Files.getLastModifiedTime(ref).toMillis(),Files.size(ref));
    }
    private boolean guideInventory(InventoryOpenEvent e) {
        // The only openings we exclude from Doctor are actual JEG-generated Chinese
        // survival guide previews. No physical container or real machine is excluded.
        if(!ready||!(e.getPlayer() instanceof Player p)||p.getGameMode()!=GameMode.SURVIVAL||
            !p.locale().getLanguage().equals("zh")||!isChinese(p)||
            GuideUtil.getLastGuideMode(p)!=SlimefunGuideMode.SURVIVAL_MODE)return false;
        Long t=lastGuidePatch.get(p.getUniqueId());
        if(t==null||System.nanoTime()-t>500_000_000L)return false;
        Inventory inv=e.getInventory();
        return inv.getType()==InventoryType.CHEST&&inv.getLocation()==null&&(inv.getSize()==27||inv.getSize()==54);
    }
    private void installDoctorGuard(){
        var list=InventoryOpenEvent.getHandlerList();
        var originals=Arrays.stream(list.getRegisteredListeners()).filter(x->
            x.getPlugin().getName().equals("Slimefun")&&x.getListener().getClass().getName().equals(
            "io.github.thebusybiscuit.slimefun4.core.services.stability.ItemDoctorService")).toList();
        if(originals.size()!=2){getLogger().warning("DOCTOR_GUIDE_GUARD unavailable: expected two native open listeners, found "+originals.size());return;}
        try{
            for(RegisteredListener original:originals){
                RegisteredListener wrapper=new RegisteredListener(this,(listener,event)->{
                    if(!original.getPlugin().isEnabled())return;
                    boolean guide=false;
                    try{guide=event instanceof InventoryOpenEvent open&&guideInventory(open);}
                    catch(RuntimeException|LinkageError ignored){/* Native Doctor continues on unknown menus. */}
                    if(guide){guideDoctorSkipped++;return;}
                    doctorDelegated++;
                    original.callEvent(event);
                },original.getPriority(),this,original.isIgnoringCancelled());
                list.unregister(original);
                doctorHooks.add(new DoctorHook(original,wrapper));
                list.register(wrapper);
            }
            getLogger().info("DOCTOR_GUIDE_GUARD_READY native-open-listeners="+doctorHooks.size());
        }catch(RuntimeException|LinkageError e){
            restoreDoctorGuard();getLogger().log(java.util.logging.Level.WARNING,"Doctor guide guard not installed, native listeners restored",e);
        }
    }
    private void restoreDoctorGuard(){
        var list=InventoryOpenEvent.getHandlerList();
        for(DoctorHook hook:doctorHooks){
            list.unregister(hook.wrapper());
            if(hook.original().getPlugin().isEnabled()&&!Arrays.asList(list.getRegisteredListeners()).contains(hook.original()))
                list.register(hook.original());
        }
        doctorHooks.clear();
        list.bake();
    }
    private void refreshAfterNativeGeneration(){
        // Read the previously persisted catalog for initial responsiveness. Slimefun
        // Legacy Translation regenerates its files asynchronously after startup.
        // Refresh exactly once after both files are newly written and stable.
        refreshTask=Bukkit.getScheduler().runTaskTimer(this,new Runnable(){
            int attempts=0;
            @Override public void run(){
                if(++attempts>24){refreshTask.cancel();getLogger().warning("GUIDE_CATALOG_REFRESH timed out; keeping last validated rules");return;}
                try{
                    CatalogStamp now=catalogStamp();
                    if(now.englishTime()<startupMillis||now.referenceTime()<startupMillis||now.englishSize()==0||now.referenceSize()==0){stableStamp=null;return;}
                    if(!now.equals(stableStamp)){stableStamp=now;return;}
                    initialize();ready=true;refreshTask.cancel();
                    getLogger().info("GUIDE_CATALOG_REFRESH_READY rules="+rules.size()+" lore="+rules.values().stream().mapToInt(x->x.lines.size()).sum());
                }catch(Exception|LinkageError e){stableStamp=null;if(attempts>=24)getLogger().log(java.util.logging.Level.WARNING,"Guide catalog refresh retained initial rules",e);}
            }
        },100L,100L);
    }
    private YamlConfiguration defaultOriginal,namedOriginal;

    @Override public void onEnable(){
        if(!version("Slimefun","4.1.86")||!(version("JustEnoughGuide","2.1.78")||version("JustEnoughGuide","2.1.78-p4-fix"))||!version("SlimefunLegacyTranslation","1.0.0")||!version("SlimeTinker","2.0.8")){
            getLogger().warning("Unsupported plugin versions; guide locale inactive. Keep native guide.");
            return;
        }
        startupMillis=System.currentTimeMillis(); Bukkit.getPluginManager().registerEvents(this,this); CommandHelp.install(this);
        // The registry and JEG guide must have completed plugin enable before compiling the current catalog.
        Bukkit.getScheduler().runTaskLater(this,()->{
            try{initialize();ready=true;installDoctorGuard();refreshAfterNativeGeneration();Bukkit.getOnlinePlayers().forEach(this::localizeBooks);}
            catch(Exception|LinkageError e){ready=false;rules=Map.of();aliases=Map.of();restoreLanguage();getLogger().log(java.util.logging.Level.WARNING,"Guide locale init failed, native guide remains available",e);}
        },40L);
    }
    private boolean version(String name,String expected){
        Plugin plugin=Bukkit.getPluginManager().getPlugin(name);
        return plugin!=null&&plugin.isEnabled()&&expected.equals(plugin.getDescription().getVersion());
    }
    private static JsonObject json(Path p)throws IOException{
        try(Reader r=Files.newBufferedReader(p,StandardCharsets.UTF_8)){return JsonParser.parseReader(r).getAsJsonObject();}
    }
    private static String str(JsonObject obj,String key){return obj!=null&&obj.has(key)&&obj.get(key).isJsonPrimitive()?obj.get(key).getAsString():"";}
    private static JsonObject obj(JsonObject outer,String key){return outer.has(key)&&outer.get(key).isJsonObject()?outer.getAsJsonObject(key):null;}
    private static List<String> lore(JsonObject o){
        if(o==null||!o.has("lore")||!o.get("lore").isJsonArray())return List.of();
        var l=new ArrayList<String>();
        for(JsonElement e:o.getAsJsonArray("lore")){if(!e.isJsonPrimitive())return List.of();l.add(e.getAsString());}
        return l;
    }
    private static List<String> tokens(String text){var m=TOKENS.matcher(text);var l=new ArrayList<String>();while(m.find())l.add(m.group());return l;}
    private static boolean safeText(String src,String dst){
        return !src.isBlank()&&!dst.isBlank()&&!src.equals(dst)&&dst.length()<=1024&&!dst.contains("§")&&dst.codePoints().noneMatch(Character::isISOControl)&&tokens(src).equals(tokens(dst));
    }
    private static boolean safeStatic(String src,String dst){
        return !src.isBlank()&&!dst.isBlank()&&!src.equals(dst)&&dst.length()<=1024&&!dst.contains("§")&&dst.codePoints().noneMatch(Character::isISOControl);
    }
    private static String plain(Component c){return c==null?"":PLAIN.serialize(c);}
    private void initialize()throws IOException{
        Path plugins=getDataFolder().toPath().getParent();
        Path loc=plugins.resolve("SlimefunLegacyTranslation");
        try(InputStream in=getResource("static-text.json")) {
            if(in==null)throw new IOException("missing static-text.json");
            staticText=JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)).getAsJsonObject();
        }
        JsonObject zh=json(loc.resolve("locales/zh_cn.json")), en=json(loc.resolve("english.generated.json")), ref=json(loc.resolve("reference.json"));
        Map<String,Rule> newRules=new HashMap<>();Map<String,Alias> newAliases=new HashMap<>();
        for(SlimefunItem sf:Slimefun.getRegistry().getEnabledSlimefunItems()){
            String id=sf.getId();JsonObject target=obj(zh,id), english=obj(en,id), reference=obj(ref,id);
            if(english==null)continue;
            if(id.startsWith("JEG_VANILLA_")){
                ItemStack raw=sf.getItem();
                if(raw!=null&&!raw.getType().isAir()){vanilla.put(id,raw.getType());vanillaEnglish.put(id,str(english,"name"));}
                continue;
            }
            JsonObject extra=obj(obj(staticText,"itemNames"),id);
            if(target==null&&extra==null)continue;
            String cn=target==null?str(extra,"target"):str(target,"name");if(cn.isBlank())continue;
            String enName=str(english,"name");
            var canonical=sf.getItem();
            if(canonical==null||canonical.getType().isAir())continue;
            Set<String> names=new HashSet<>();names.add(enName);names.add(str(reference,"name"));
            // Refuse name substitutions when the source name was changed upstream.
            String actual=plain(canonical.getItemMeta().displayName());
            if(!names.contains(actual)&&!cn.equals(actual))continue;
            String replacement=cn;
            Map<String,String> lines=new HashMap<>();Set<String> ambiguous=new HashSet<>();
            List<String> translated=lore(target);
            for(JsonObject o:Arrays.asList(english,reference)){
                List<String> old=lore(o);
                if(old.size()!=translated.size())continue;
                for(int i=0;i<old.size();i++){
                    String a=old.get(i),b=translated.get(i);
                    if(!safeText(a,b))continue;
                    String prior=lines.putIfAbsent(a,b);if(prior!=null&&!prior.equals(b))ambiguous.add(a);
                }
            }
            for(String a:ambiguous)lines.remove(a);
            JsonObject overrides=obj(obj(staticText,"itemLore"),id);
            if(overrides!=null)for(var field:overrides.entrySet())if(safeStatic(field.getKey(),field.getValue().getAsString()))lines.put(field.getKey(),field.getValue().getAsString());
            newRules.put(id,new Rule(id,canonical.getType(),replacement,Set.copyOf(names),Map.copyOf(lines)));
            if(target!=null)newAliases.put(id,new Alias(norm(id),norm(cn),norm(enName)));
        }
        loadFastMachinesAliases(newAliases);
        if(newRules.size()<500)throw new IOException("Unexpected catalog size: "+newRules.size());
        if(languageBase.isEmpty())overlayNative();
        rules=Map.copyOf(newRules);aliases=Map.copyOf(newAliases);
        getLogger().info("GUIDE_LOCALE_READY rules="+rules.size()+" aliases="+aliases.size()+" static-lore="+rules.values().stream().mapToInt(x->x.lines.size()).sum());
    }
    // FastMachines already owns its native Chinese rendering. These aliases are search-only,
    // derived from the exact version's registered IDs and original bilingual language data.
    private void loadFastMachinesAliases(Map<String,Alias> target) {
        try(InputStream in=getResource("fastmachines-search.json")){
            if(in==null)return;
            var array=JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)).getAsJsonArray();
            if(array.size()!=19)return;
            Map<String,Alias> extra=new HashMap<>();
            for(JsonElement el:array){
                var row=el.getAsJsonObject();String id=str(row,"id"),cn=str(row,"cn"),en=str(row,"en");
                if(!id.matches("FM_[A-Z0-9_]+")||cn.isBlank()||en.isBlank()||cn.length()>80||en.length()>80||cn.codePoints().anyMatch(Character::isISOControl)||en.codePoints().anyMatch(Character::isISOControl))return;
                if(extra.putIfAbsent(id,new Alias(norm(id),norm(cn),norm(en)))!=null)return;
            }
            int n=0;for(var e:extra.entrySet()){
                SlimefunItem sf=SlimefunItem.getById(e.getKey());
                if(sf!=null&&!sf.isDisabled()&&target.putIfAbsent(e.getKey(),e.getValue())==null)n++;
            }
            if(n>0)getLogger().info("FAST_MACHINES_SEARCH_ALIASES_READY count="+n);
        }catch(Exception|LinkageError e){getLogger().log(java.util.logging.Level.WARNING,"FastMachines search aliases unavailable; native guide retained",e);}
    }
    private YamlConfiguration readNative(LanguageFile f)throws IOException{
        String name=switch(f){case CATEGORIES -> "categories";case RESEARCHES -> "researches";case RECIPES -> "recipes";default -> throw new IOException("unsupported language file");};
        try(InputStream in=Slimefun.instance().getResource("languages/zh-CN/"+name+".yml")){
            if(in==null)throw new IOException("missing embedded Chinese "+name);
            return YamlConfiguration.loadConfiguration(new InputStreamReader(in,StandardCharsets.UTF_8));
        }
    }
    private void overlayNative()throws IOException{
        var loc=Slimefun.getLocalization();Language d=loc.getDefaultLanguage(),n=loc.getLanguage("zh-CN");
        if(n==null||!"zh-CN".equals(n.getId()))throw new IOException("Chinese language unavailable");
        defaultPatched="zh-CN".equals(d.getId())?d:null; namedPatched=n!=d?n:null;
        Map<LanguageFile,String> keys=Map.of(LanguageFile.CATEGORIES,"categories",LanguageFile.RESEARCHES,"researches",LanguageFile.RECIPES,"recipes");
        for(var entry:keys.entrySet()){
            LanguageFile f=entry.getKey();YamlConfiguration original=readNative(f),patch=readNative(f);languageBase.put(f,original);
            JsonObject entries=obj(staticText,entry.getValue());int count=0;
            for(var kv:entries.entrySet()){
                String k=kv.getKey().replace(':','.');
                if(f==LanguageFile.RECIPES){JsonObject v=kv.getValue().getAsJsonObject();patch.set(k+".name",str(v,"name"));patch.set(k+".lore",lore(v));}
                else patch.set(k,kv.getValue().getAsString());
                count++;
            }
            if(defaultPatched!=null)defaultPatched.setFile(f,patch);
            if(namedPatched!=null)namedPatched.setFile(f,patch);
            getLogger().info(f.name()+"_READY count="+count+" distinct="+(d!=n));
        }
    }
    private void restoreLanguage(){
        for(var e:languageBase.entrySet()){
            if(defaultPatched!=null)defaultPatched.setFile(e.getKey(),e.getValue());
            if(namedPatched!=null)namedPatched.setFile(e.getKey(),e.getValue());
        }
        languageBase.clear();defaultPatched=null;namedPatched=null;
    }
    private boolean isChinese(Player p){
        return "zh-CN".equals(Slimefun.getLocalization().getLanguage(p).getId());
    }
    private static void styles(Component c,Style inherited,List<Style> out){
        Style combined=c.style().merge(inherited,Style.Merge.Strategy.IF_ABSENT_ON_TARGET);
        if(c instanceof TextComponent t){if(!t.content().isEmpty())out.add(combined);}
        else {out.add(null);return;}
        for(Component child:c.children())styles(child,combined,out);
    }
    private static Component replace(Component original,String translation){
        if(translation==null||translation.isEmpty()||original==null)return original;
        List<Style> spans=new ArrayList<>();styles(original,Style.empty(),spans);
        if(spans.isEmpty()||spans.stream().anyMatch(x->x==null||x.clickEvent()!=null||x.hoverEvent()!=null||x.insertion()!=null))return original;
        if(spans.stream().allMatch(x->Objects.equals(x,spans.get(0))))return Component.text(translation).style(spans.get(0));
        // Preserve original styles/decoration by allocating Chinese text to the original styling spans.
        // Never change interactive/non-text components, and only use exact source-matched static rules.
        int[] cp=translation.codePoints().toArray();Component out=Component.empty();
        for(int i=0;i<spans.size();i++){
            int a=i*cp.length/spans.size(), b=(i+1)*cp.length/spans.size();
            if(b>a)out=out.append(Component.text(new String(cp,a,b-a)).style(spans.get(i)));
        }
        return out;
    }
    private String scoped(String type,PatchScope scope,String old){
        return str(obj(obj(staticText,type),scope.name()),old);
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void title(InventoryOpenEvent e){
        if(!ready||!(e.getPlayer() instanceof Player p)||!isChinese(p)||!p.locale().getLanguage().equals("zh"))return;
        Long last=lastGuidePatch.get(p.getUniqueId());
        boolean recent=last!=null&&System.nanoTime()-last<=250_000_000L;
        String original=org.bukkit.ChatColor.stripColor(e.getView().getTitle());
        String translated=str(obj(staticText,"titles"),original);
        if(original.startsWith("Searching: ")&&recent)translated="正在搜索："+original.substring("Searching: ".length());
        Inventory inv=e.getView().getTopInventory();boolean docsMatched=false;
        // Never change physical storage/items even if a chest shares a guide title.
        if(inv.getType()!=InventoryType.CHEST||inv.getLocation()!=null||
            (inv.getSize()!=27&&inv.getSize()!=54)||p.getGameMode()!=GameMode.SURVIVAL)return;
        // Exact, marked buttons only in a recent virtual survival guide view.
        if(recent&&p.getGameMode()==GameMode.SURVIVAL&&GuideUtil.getLastGuideMode(p)==SlimefunGuideMode.SURVIVAL_MODE
            &&inv.getType()==InventoryType.CHEST&&inv.getLocation()==null&&(inv.getSize()==27||inv.getSize()==54)){
            patchSpecialInventory(inv);
            // The native usage browser inserts its marked button AFTER opening the
            // view. Recheck the exact same inventory once, next tick; no polling.
            Bukkit.getScheduler().runTask(this,()->{
                if(ready&&p.isOnline()&&p.getOpenInventory().getTopInventory()==inv
                    &&p.locale().getLanguage().equals("zh")&&isChinese(p))patchSpecialInventory(inv);
            });
        }
        // Two addon-created documentation icons bypass the JEG PatchEvent. Limit the
        // correction to exact no-ID BOOK copies in the two verified guide inventories.
        if(inv.getSize()==54&&(original.equals("Networks")||original.equals("SlimeTinker"))){
            for(int i=9;i==9;i++){
                ItemStack it=inv.getItem(i);if(it==null||it.getType()!=Material.BOOK||!it.hasItemMeta())continue;
                ItemMeta m=it.getItemMeta();if(!Slimefun.getItemDataService().getItemData(m).orElse("").isEmpty())continue;
                String nm=org.bukkit.ChatColor.stripColor(m.getDisplayName());List<Component> lo=m.lore();if(lo==null||m.getLore()==null)continue;
                List<String> raw=m.getLore().stream().map(org.bukkit.ChatColor::stripColor).toList();List<String> target=null;String nt="";
                if(original.equals("Networks")&&nm.equals("Docs Icon")&&raw.equals(List.of("","Networks interface control.","","Guide"))){nt="文档指南";target=List.of("","网络界面控制。","","指南");}
                if(original.equals("SlimeTinker")&&nm.equals("Documentation Wiki")&&raw.equals(List.of("Click to get the link to the","documentation Wiki for SlimeTinker","and other Sefiraat addons.","","Guide"))){nt="文档百科";target=List.of("点击获取","粘液匠魂文档百科链接","及其他 Sefiraat 附属插件文档。","","指南");}
                if(target!=null){docsMatched=true;List<Component> lines=new ArrayList<>();for(int j=0;j<lo.size();j++)lines.add(Component.text(target.get(j)).style(lo.get(j).style()));m.displayName(Component.text(nt).style(m.displayName().style()));m.lore(lines);ItemStack copy=it.clone();if(copy.setItemMeta(m))inv.setItem(i,copy);}
            }
        }
        if((!recent&&!docsMatched)||!safeStatic(original,translated))return;
        final String titleText=translated;
        Bukkit.getScheduler().runTask(this,()->{
            try{
                if(p.isOnline()&&p.getOpenInventory().getTopInventory()==inv&&org.bukkit.ChatColor.stripColor(p.getOpenInventory().getTitle()).equals(original))
                    p.getOpenInventory().setTitle(titleText);
            }catch(RuntimeException ignored){/* Original inventory must remain usable. */}
        });
    }
    @EventHandler(priority=EventPriority.HIGH) public void patch(PatchEvent e){
        if(!ready||e.isAsynchronous()||!Bukkit.isPrimaryThread())return;
        try{
            Player p=e.getPlayer();
            if(p==null||p.getGameMode()!=GameMode.SURVIVAL||!isChinese(p)||!p.locale().getLanguage().equals("zh")||GuideUtil.getLastGuideMode(p)!=SlimefunGuideMode.SURVIVAL_MODE)return;
            ItemStack original=e.getItemStack();if(original==null||!original.hasItemMeta())return;
            ItemStack special=translateSpecialIcon(original);
            if(special!=original){ e.setItemStack(special); original=special; }
            PatchScope scope=e.getPatchScope();
            lastGuidePatch.put(p.getUniqueId(),System.nanoTime());
            ItemMeta meta=original.getItemMeta();Component name=meta.displayName();String oldName=plain(name);boolean did=false;
            String id=Slimefun.getItemDataService().getItemData(meta).orElse("");
            List<Component> oldLines=meta.lore();
            boolean locked=scope==PatchScope.Research||scope==PatchScope.LockedItem||scope==PatchScope.NoPermission;
            if(locked&&oldLines!=null&&!oldLines.isEmpty()&&id.startsWith("_UI_")){
                String embedded=plain(oldLines.get(0));
                if(rules.containsKey(embedded))id=embedded;
            }
            Rule rule=rules.get(id);
            boolean item=(ITEM_SCOPES.contains(scope)||locked||scope==PatchScope.VanillaItem);
            if(item&&vanilla.containsKey(id)&&vanilla.get(id)==original.getType()&&Objects.equals(vanillaEnglish.get(id),oldName)&&name!=null){
                meta.displayName(Component.translatable(original.translationKey()).style(name.style()));did=true;
            }
            String newName=scoped("names",scope,oldName);
            if(newName.isBlank()&&BUTTONS.contains(scope))newName=BUTTON_NAMES.getOrDefault(oldName,"");
            if(item&&rule!=null&&(locked||rule.material==original.getType())&&rule.originals.contains(oldName)&&safeStatic(oldName,rule.target))newName=rule.target;
            // The research placeholder has its real item id in JEG's unlock key.
            // Repair a generic title only when both the known id and the lock
            // template agree; never replace a genuine permission error.
            if(scope==PatchScope.Research&&original.getType()==Material.BARRIER&&rule!=null&&
                (oldName.equals("Ui No Permission")||oldName.equals("No Permission"))&&
                id.equals(meta.getPersistentDataContainer().get(JEGSlimefunGuideImplementation.UNLOCK_ITEM_KEY,PersistentDataType.STRING))&&
                oldLines!=null&&!oldLines.isEmpty()&&plain(oldLines.get(0)).equals(id))
                newName=rule.target;
            if(safeStatic(oldName,newName)){
                Component c=replace(name,newName);if(!Objects.equals(c,name)){meta.displayName(c);did=true;}
            }
            if(oldLines!=null){
                var copy=new ArrayList<>(oldLines);boolean changeLore=false;
                for(int i=0;i<oldLines.size();i++){
                    Component old=oldLines.get(i);String raw=plain(old);String translated=scoped("lore",scope,raw);
                    if(item&&rule!=null&&(locked||rule.material==original.getType())&&rule.lines.containsKey(raw))translated=rule.lines.get(raw);
                    if(locked&&raw.matches("[0-9]+ experience levels?"))translated=raw.replaceFirst(" experience levels?"," 级经验");
                    if(!safeStatic(raw,translated))continue;
                    Component c=replace(old,translated);if(!Objects.equals(c,old)){copy.set(i,c);changeLore=true;changedLines++;}
                }
                if(changeLore){meta.lore(copy);did=true;}
            }
            if(did){ItemStack copy=original.clone();if(copy.setItemMeta(meta)){e.setItemStack(copy);changedItems++;}}
        }catch(RuntimeException|LinkageError x){
            // Do not prevent original JEG from rendering; log once per boot.
            if(!warned){warned=true;getLogger().log(java.util.logging.Level.WARNING,"Guide locale skipped an incompatible icon",x);}
        }
    }
    private static final Map<String,String> BOOK_NAMES=Map.of(
        "Slimefun Legacy Guide","粘液科技指南","Slimefun Guide","粘液科技指南（经典）",
        "Slimefun Legacy Guide (Enhanced)","粘液科技指南（增强）");
    private static final Map<String,String> BOOK_LINES=Map.of(
        "Right-Click ⇨ Browse Items","右键 ⇨ 浏览物品",
        "Shift + Right-Click ⇨ Open Settings / About","潜行＋右键 ⇨ 打开设置与关于");
    private static String direction(Map<String,String> map,String text,boolean zh){
        if(zh)return map.getOrDefault(text,text);
        for(var e:map.entrySet())if(e.getValue().equals(text))return e.getKey();
        return text;
    }
    private static boolean known(Map<String,String> map,String text){return map.containsKey(text)||map.containsValue(text);}
    private boolean bookCandidate(ItemStack it){return it!=null&&it.getType()==Material.ENCHANTED_BOOK&&it.hasItemMeta();}
    private ItemStack localizeBook(ItemStack it,boolean zh){
        if(!bookCandidate(it))return it;
        ItemMeta meta=it.getItemMeta();
        String mode=meta.getPersistentDataContainer().get(Slimefun.getRegistry().getGuideDataKey(),PersistentDataType.STRING);
        if(!"SURVIVAL_MODE".equals(mode))return it;
        String old=plain(meta.displayName());var lore=meta.lore();
        // 1.1.4 translated the real book's name. Native isItemSimilar compares
        // the name; restore ONLY the three known 1.1.4 names and exact lore.
        if(!BOOK_NAMES.containsValue(old)||lore==null||lore.size()!=3||!plain(lore.get(0)).isEmpty()
            ||!plain(lore.get(1)).equals(BOOK_LINES.get("Right-Click ⇨ Browse Items"))
            ||!plain(lore.get(2)).equals(BOOK_LINES.get("Shift + Right-Click ⇨ Open Settings / About")))return it;
        ItemStack canonical=SlimefunGuide.getItem(SlimefunGuideMode.SURVIVAL_MODE);
        if(canonical==null||canonical.getType()!=it.getType()||!canonical.hasItemMeta())return it;
        ItemMeta nativeMeta=canonical.getItemMeta();
        meta.displayName(nativeMeta.displayName());meta.lore(nativeMeta.lore());
        ItemStack copy=it.clone();
        if(!copy.setItemMeta(meta)||!io.github.thebusybiscuit.slimefun4.utils.SlimefunUtils.isItemSimilar(copy,canonical,false,false))
            return it; // fail closed: do not touch unknown or custom book
        return copy;
    }
    private void localizeBooks(Player p){
        if(!ready||!p.isOnline()||p.getGameMode()!=GameMode.SURVIVAL)return;
        boolean zh=p.locale().getLanguage().equals("zh")&&isChinese(p);
        var inv=p.getInventory();for(int i=0;i<inv.getSize();i++){
            ItemStack it=inv.getItem(i),next=localizeBook(it,zh);if(next!=it)inv.setItem(i,next);
        }
    }
    private void deferBooks(Player p){if(ready)Bukkit.getScheduler().runTask(this,()->localizeBooks(p));}
    @EventHandler public void bookJoin(PlayerJoinEvent e){deferBooks(e.getPlayer());}
    @EventHandler public void bookLocale(PlayerLocaleChangeEvent e){deferBooks(e.getPlayer());}
    @EventHandler public void bookHeld(PlayerItemHeldEvent e){
        if(bookCandidate(e.getPlayer().getInventory().getItem(e.getNewSlot())))deferBooks(e.getPlayer());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void bookClick(InventoryClickEvent e){
        if(e.getWhoClicked() instanceof Player p&&(bookCandidate(e.getCurrentItem())||bookCandidate(e.getCursor())))deferBooks(p);
    }
    @EventHandler public void bookSwap(PlayerSwapHandItemsEvent e){if(bookCandidate(e.getMainHandItem())||bookCandidate(e.getOffHandItem()))deferBooks(e.getPlayer());}
    @EventHandler public void bookClose(InventoryCloseEvent e){if(e.getPlayer() instanceof Player p)deferBooks(p);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void bookPickup(EntityPickupItemEvent e){
        if(e.getEntity() instanceof Player p&&bookCandidate(e.getItem().getItemStack()))deferBooks(p);
    }
    private static final Map<String,String> ADDON_NAMES=Map.ofEntries(
        Map.entry("Slimefun multiblocks","粘液科技多方块结构"),Map.entry("InfinityExpansion","无尽扩展"),Map.entry("InfinityExpansion2","无尽扩展2"),
        Map.entry("LogiTech","逻辑科技"),Map.entry("Networks","数字网络"),Map.entry("NetworksExpansion","网络扩展"),
        Map.entry("ObsidianExpansion","黑曜石扩展"),Map.entry("SlimeAE","粘液应用能源"),
        Map.entry("FluffyMachines","蓬松机器"),Map.entry("SlimeTinker","粘液匠魂"),
        Map.entry("Galactifun","星际科技"),Map.entry("Gastronomicon","美食宝典"),
        Map.entry("RykenSlimefunCustomizer","自定义粘液科技"),Map.entry("BedrockTechnology","基岩科技"),
        Map.entry("AlchimiaVitae","生命炼金"),Map.entry("ClayTech","黏土科技"),Map.entry("DankTech","存储科技"),
        Map.entry("SimpleUtils","简易工具"),Map.entry("Cultivation","修仙"),Map.entry("ElementManipulation","元素操控"),
        Map.entry("InfinityCompress","无尽压缩"),Map.entry("Magic","魔法"),Map.entry("TsingshanTechnology","青山科技"),
        Map.entry("WilderNether","荒野下界"),Map.entry("FastMachines","快速机器"),
        Map.entry("FinalTECH 2.0 Preview","终极科技 2.0 预览"),Map.entry("FinalTECH 2.0","终极科技 2.0"),
        Map.entry("FinalTECH 2.0 Modified","终极科技 2.0 修改版"));
    private void patchSpecialInventory(Inventory inv){
        for(int i=0;i<inv.getSize();i++){
            ItemStack it=inv.getItem(i),translated=translateSpecialIcon(it);
            if(translated!=it)inv.setItem(i,translated);
        }
    }
    private ItemStack translateSpecialIcon(ItemStack it){
        if(it==null||!it.hasItemMeta())return it;
        ItemMeta m=it.getItemMeta();String name=plain(m.displayName());
        String id=Slimefun.getItemDataService().getItemData(m).orElse("");
        var lo=m.lore();if(lo==null)return it;List<Component> lines=new ArrayList<>(lo);boolean changed=false;
        boolean addons=it.getType()==Material.PAPER&&id.equals("JEG_RECIPE_COMPLETE_SUPPORTED_ADDONS_INFO");
        boolean usage=it.getType()==Material.HOPPER&&Byte.valueOf((byte)1).equals(m.getPersistentDataContainer().get(
            new NamespacedKey(Bukkit.getPluginManager().getPlugin("Slimefun"),"enhanced_guide_recipe_usages"),PersistentDataType.BYTE))
            &&(name.equals("Recipes Using This Item")||name.equals("使用此物品的配方"));
        if(!addons&&!usage)return it;
        String translated=addons?"支持配方补全的附属插件":"使用此物品的配方";
        if(!name.equals(translated)){m.displayName(Component.text(translated).style(m.displayName().style()));changed=true;}
        for(int i=0;i<lo.size();i++){
            Component c=lo.get(i);String raw=plain(c),t=raw;
            if(addons){
                if(raw.equals("slimefun.jeg_recipe_complete_supported_addons_info")||
                   (c instanceof TranslatableComponent tc&&tc.key().equals("slimefun.jeg_recipe_complete_supported_addons_info")))t="配方补全支持部分附属机器";
                else if(raw.equals("Request additional compatibility on the SF_JustEnoughGuide GitHub issue tracker"))t="可在 SF_JustEnoughGuide GitHub 议题页请求新增兼容";
                else if(raw.startsWith("- ")){String project=raw.substring(2);String cn=ADDON_NAMES.get(project);if(cn!=null)t="- "+cn+"（"+project+"）";}
            }else{
                t=switch(raw){case "Find Slimefun crafting and machine recipes" -> "查找粘液科技合成与机器配方";
                case "that consume this item as an ingredient." -> "这些配方以此物品为原料。";
                case "Indexing starts only when you click this button." -> "点击后才开始建立索引。";
                case "Click to browse usages" -> "点击查看用途";
                default -> raw.matches("Known usages: [0-9]+")?"已知用途："+raw.substring("Known usages: ".length()):raw;};
            }
            if(!t.equals(raw)){Component next=c instanceof TranslatableComponent?Component.text(t).style(c.style()):replace(c,t);
                if(!Objects.equals(next,c)){lines.set(i,next);changed=true;}}
        }
        if(!changed)return it;m.lore(lines);ItemStack copy=it.clone();return copy.setItemMeta(m)?copy:it;
    }
    private static String norm(String s){return Normalizer.normalize(s,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[\\s_-]+","");}
    private static int rank(String q,Alias a){
        String cn=a.cn,en=a.en,id=a.id;
        if(cn.equals(q)||id.equals(q)||en.equals(q))return 0;
        if(cn.startsWith(q)||en.startsWith(q)||id.startsWith(q))return 1;
        return cn.contains(q)||en.contains(q)||id.contains(q)?2:99;
    }
    public static final class AliasGroup extends SearchGroup{
        public AliasGroup(SlimefunGuideImplementation impl,Player p,String q){super(impl,p,q,false);}
        @Override public List<SlimefunItem> filterItems(Player p,String q,boolean pinyin){
            String term=norm(q);if(term.isEmpty())return List.of();
            // Start with JEG's current available snapshot; never mutate its immutable shared index.
            Set<SlimefunItem> available=SearchGroupLoader.snapshot().available();
            Map<SlimefunItem,Integer> matches=new HashMap<>();
            for(SlimefunItem sf:available){
                Alias a=aliases.get(sf.getId());if(a==null||sf.isDisabled()||sf.isDisabledIn(p.getWorld())||!sf.getItemGroup().isAccessible(p)||SearchGroup.inBanlist(sf)||SearchGroup.inBlacklist(sf))continue;
                int r=rank(term,a);if(r<99)matches.put(sf,r);
            }
            return matches.entrySet().stream().sorted(Comparator.<Map.Entry<SlimefunItem,Integer>>comparingInt(Map.Entry::getValue).thenComparing(e->e.getKey().getId())).map(Map.Entry::getKey).toList();
        }
    }
    @Override public boolean onCommand(CommandSender sender,Command cmd,String label,String[] args){
        if(cmd.getName().equals("wglstatus")){
            if(sender instanceof Player p&&!p.hasPermission("wasteland.guide.admin"))return true;
            sender.sendMessage("GUIDE_LOCALE ready="+ready+" rules="+rules.size()+" aliases="+aliases.size()+" patches="+changedItems+" lines="+changedLines+" searches="+searches+" doctor-guard="+doctorHooks.size()+" guide-doctor-skipped="+guideDoctorSkipped+" doctor-delegated="+doctorDelegated);return true;
        }
        if(!(sender instanceof Player p))return false;
        if(!ready){p.sendMessage("科技汉化暂不可用，请使用原科技指南。");return true;}
        if(!p.hasPermission("slimefun.command.search")){p.sendMessage("没有科技搜索权限。");return true;}
        String query=String.join(" ",args).strip();
        if(query.isEmpty()||query.length()>80||query.codePoints().anyMatch(Character::isISOControl)){p.sendMessage("用法：/sfzh 中文名称、英文名称或物品ID");return true;}
        long now=System.nanoTime();Long prev=cooldown.get(p.getUniqueId());if(prev!=null&&now-prev<1_000_000_000L)return true;
        cooldown.put(p.getUniqueId(),now);
        PlayerProfile.get(p,profile->{
            Runnable open=()->{
                if(!p.isOnline()||!ready)return;
                try{
                    var guide=GuideUtil.getGuide(p,SlimefunGuideMode.SURVIVAL_MODE);
                    if(!(guide instanceof JEGSlimefunGuideImplementation)||guide.getMode()!=SlimefunGuideMode.SURVIVAL_MODE){p.sendMessage("增强指南暂不可用。");return;}
                    AliasGroup g=new AliasGroup(guide,p,query);
                    if(g.slimefunItemList.isEmpty()){p.sendMessage(SearchGroupLoader.snapshot().available().isEmpty()?"科技索引仍在加载，请稍后重试。":"没有匹配的科技物品，可尝试英文原名或物品ID。");return;}
                    searches++;g.open(p,profile,SlimefunGuideMode.SURVIVAL_MODE);
                }catch(RuntimeException|LinkageError x){p.sendMessage("中文搜索暂不可用，原有搜索仍可使用。");if(!warned){warned=true;getLogger().log(java.util.logging.Level.WARNING,"Alias search failed",x);}}
            };
            if(Bukkit.isPrimaryThread())open.run();else Bukkit.getScheduler().runTask(this,open);
        });
        return true;
    }
    @EventHandler public void quit(PlayerQuitEvent e){cooldown.remove(e.getPlayer().getUniqueId());lastGuidePatch.remove(e.getPlayer().getUniqueId());}
    @Override public void onDisable(){ready=false;if(refreshTask!=null)refreshTask.cancel();restoreDoctorGuard();rules=Map.of();aliases=Map.of();cooldown.clear();lastGuidePatch.clear();restoreLanguage();}
}