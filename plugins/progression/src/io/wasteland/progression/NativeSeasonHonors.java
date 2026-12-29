package io.wasteland.progression;
import io.wasteland.progression.season.*;
import java.util.*;
import java.nio.file.*;
import java.io.*;
import java.math.*;
import com.google.gson.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
/** Cosmetics are projected from the same durable ERA_COORD_COUPON rank receipts; no grants or second account store. */
final class NativeSeasonHonors implements Listener,AutoCloseable{
    final JavaPlugin plugin;final SeasonLedger ledger;final EraRankRewardRuntime ranks;final SeasonActorPolicy actors;
    final NamespacedKey chosen; final NamespacedKey cosmeticOff; final Properties old=new Properties();
    final Map<UUID,PermissionAttachment> pets=new HashMap<>();
    final Map<UUID,Set<String>> petProjection=new HashMap<>();
    BukkitTask cosmeticTask; boolean closed;
    record ChapterHonor(int chapter,int id,String title,String petId,String petName,NamedTextColor color,String particle){}
    final Map<Integer,ChapterHonor> chapterHonors=new TreeMap<>();
    final Map<Integer,Integer> revisionHonorByChapter=new TreeMap<>();
    record Display(Component beforeChat,Component beforeTab,Component installedChat,Component installedTab){}
    final Map<UUID,Display> displays=new HashMap<>();
    static final String[] TITLES={"废土先行者","火种守护者","钢铁奠基者","黎明开拓者"};
    static final NamedTextColor[] ERA_COLORS={NamedTextColor.GOLD,NamedTextColor.RED,NamedTextColor.AQUA,NamedTextColor.YELLOW};
    NativeSeasonHonors(JavaPlugin p,SeasonLedger l,EraRankRewardRuntime r,SeasonActorPolicy a,Path legacy)throws IOException{
        plugin=p;ledger=l;ranks=r;actors=a;chosen=new NamespacedKey(p,"p3_honor_title_v1");cosmeticOff=new NamespacedKey(p,"p3_honor_cosmetic_off_v1");
        if(Files.isRegularFile(legacy,LinkOption.NOFOLLOW_LINKS)&&Files.size(legacy)<=16_000_000L)try(InputStream in=Files.newInputStream(legacy)){old.load(in);}
        try(var in=p.getResource("chapter-honors-v1.json")){
            if(in==null)throw new IOException("chapter honor catalog missing");
            var doc=JsonParser.parseReader(new InputStreamReader(in,java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            if(!"p3-chapter-honors-v1".equals(doc.get("schema").getAsString()))throw new IOException("honor schema");
            Set<Integer> chapters=new HashSet<>();Set<String> petIds=new HashSet<>();
            for(var v:doc.getAsJsonArray("rewards")){
                var o=v.getAsJsonObject();int ch=o.get("chapter").getAsInt(),id=o.get("titleId").getAsInt();String title=o.get("title").getAsString();
                String pet=o.has("petId")?o.get("petId").getAsString():"",petName=o.has("petName")?o.get("petName").getAsString():"";
                String colorRaw=o.has("color")?o.get("color").getAsString():"GOLD";
                NamedTextColor color=colorOf(colorRaw);
                String particle=o.has("particle")?o.get("particle").getAsString():"";
                if(!particle.isBlank()&&!particle.matches("[A-Za-z0-9_]{1,32}"))throw new IOException("invalid chapter honor particle");
                if(ch<1||ch>16||id<=4||title.isBlank()||!chapters.add(ch)||chapterHonors.containsKey(id)||(!pet.isEmpty()&&(!pet.matches("pats\\.pets\\.head\\.[0-9]+")||petName.isBlank()||!petIds.add(pet))))throw new IOException("invalid chapter honor");
                chapterHonors.put(id,new ChapterHonor(ch,id,title,pet,petName,color,particle));
            }
        }
        // The immutable approved v4 catalog can be loaded even before revision activation; permission projection below
        // additionally requires the actual chapter-bound policy definition, so already-open base chapters are never enriched.
        var rev=P4WorldRewardPolicy.loadRevision();Set<Integer> knownCh=new HashSet<>();Set<String> knownPets=new HashSet<>();
        for(var oldHonor:chapterHonors.values()){knownCh.add(oldHonor.chapter());if(!oldHonor.petId().isEmpty())knownPets.add(oldHonor.petId());}
        for(int ch=4;ch<=16;ch++){
            var candidate=rev.extraHonorJson(ch);if(candidate.isEmpty())continue;
            var o=JsonParser.parseString(candidate.get()).getAsJsonObject();int id=o.get("titleId").getAsInt();String title=o.get("title").getAsString();String pet=o.has("petId")?o.get("petId").getAsString():"",petName=o.has("petName")?o.get("petName").getAsString():"";
            String particle=o.get("particle").getAsString();NamedTextColor color=colorOf(o.get("color").getAsString());
            if(o.get("chapter").getAsInt()!=ch||id<=14||chapterHonors.containsKey(id)||!knownCh.add(ch)||title.isBlank()||(!pet.isEmpty()&&!knownPets.add(pet)))throw new IOException("extra honor collision");
            chapterHonors.put(id,new ChapterHonor(ch,id,title,pet,petName,color,particle));revisionHonorByChapter.put(ch,id);
        }
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        for(Player pl:Bukkit.getOnlinePlayers())refresh(pl);
        ensureCosmeticTask();
    }
    boolean eligible(Player p){return p!=null&&p.isOnline()&&actors.allowsPlayerAction(p.getUniqueId(),p.isOp());}
    NamedTextColor colorOf(String raw)throws IOException{
        String n=(raw==null?"GOLD":raw).toUpperCase(Locale.ROOT);
        switch(n){
            case "BLACK":return NamedTextColor.BLACK;
            case "DARK_BLUE":return NamedTextColor.DARK_BLUE;
            case "DARK_GREEN":return NamedTextColor.DARK_GREEN;
            case "DARK_AQUA":return NamedTextColor.DARK_AQUA;
            case "DARK_RED":return NamedTextColor.DARK_RED;
            case "DARK_PURPLE":return NamedTextColor.DARK_PURPLE;
            case "GOLD":return NamedTextColor.GOLD;
            case "GRAY":return NamedTextColor.GRAY;
            case "DARK_GRAY":return NamedTextColor.DARK_GRAY;
            case "BLUE":return NamedTextColor.BLUE;
            case "GREEN":return NamedTextColor.GREEN;
            case "AQUA":return NamedTextColor.AQUA;
            case "RED":return NamedTextColor.RED;
            case "LIGHT_PURPLE":return NamedTextColor.LIGHT_PURPLE;
            case "YELLOW":return NamedTextColor.YELLOW;
            case "WHITE":return NamedTextColor.WHITE;
            default:throw new IOException("invalid chapter honor color");
        }
    }
    void ensureCosmeticTask(){
        if(closed||cosmeticTask!=null||!plugin.getConfig().getBoolean("season-honor-cosmetic-particles-enabled",false))return;
        for(Player p:Bukkit.getOnlinePlayers())if(cosmeticHonor(p)!=null){cosmeticTask=plugin.getServer().getScheduler().runTaskTimer(plugin,this::cosmeticTick,80L,80L);break;}
    }
    void stopCosmeticTask(){if(cosmeticTask!=null){cosmeticTask.cancel();cosmeticTask=null;}}
    Particle particleOf(String name){
        if(name==null||name.isBlank())return null;
        String n=name.toUpperCase(Locale.ROOT);
        String alias=n.equals("HAPPY_VILLAGER")?"VILLAGER_HAPPY":n.equals("VILLAGER_HAPPY")?"HAPPY_VILLAGER":n.equals("SNOWFLAKE")?"SNOW_SHOVEL":n.equals("SNOW_SHOVEL")?"SNOWFLAKE":"";
        String[] names=alias.isEmpty()?new String[]{n}:new String[]{n,alias};
        for(String candidate:names)try{return (Particle)Particle.class.getField(candidate).get(null);}catch(ReflectiveOperationException|ClassCastException ignored){}
        return null;
    }
    void spawnLocal(Player p,Particle particle){
        if(particle==null||!p.isOnline())return;
        p.getWorld().spawnParticle(particle,p.getLocation().add(0,1.05,0),6,0.28,0.32,0.28,0.0);
    }
    boolean cosmeticOff(Player p){Byte v=p.getPersistentDataContainer().get(cosmeticOff,PersistentDataType.BYTE);return v!=null&&v!=0;}
    int selectedId(Player p){
        String selection=p.getPersistentDataContainer().get(chosen,PersistentDataType.STRING);
        if(selection==null){String v=old.getProperty("title."+p.getUniqueId(),"");try{selection=v.isBlank()?"none":Integer.toString(Integer.parseInt(v)+1);}catch(NumberFormatException ex){selection="none";}}
        int num=0;try{num=Integer.parseInt(selection);}catch(NumberFormatException ignored){}
        return num;
    }
    ChapterHonor cosmeticHonor(Player p){
        if(!eligible(p)||ledger.fault().isPresent()||cosmeticOff(p))return null;
        int num=selectedId(p);ChapterHonor h=chapterHonors.get(num);
        if(h==null||particleOf(h.particle())==null||!titles(p.getUniqueId()).contains(num))return null;
        return h;
    }
    void cosmeticTick(){
        if(closed||ledger.fault().isPresent()||!plugin.getConfig().getBoolean("season-honor-cosmetic-particles-enabled",false)){stopCosmeticTask();return;}
        boolean any=false;
        for(Player p:Bukkit.getOnlinePlayers()){
            ChapterHonor h=cosmeticHonor(p);if(h==null)continue;
            Particle particle=particleOf(h.particle());if(particle==null)continue;
            spawnLocal(p,particle);any=true;
        }
        if(!any)stopCosmeticTask();
    }
    Set<Integer> titles(UUID u){
        Set<Integer> out=new TreeSet<>();for(var a:ranks.ownAwards(u))if(a.rank()==1&&a.eraNumber()>=1&&a.eraNumber()<=4)out.add(a.eraNumber());
        for(int i=0;i<4;i++)if(u.toString().equals(old.getProperty("history."+i+".pioneer","")))out.add(i+1);
        for(var h:chapterHonors.values())if(chapterOwned(u,h.chapter()))out.add(h.id());
        return out;
    }
    void refresh(Player p){
        if(!eligible(p)||ledger.fault().isPresent())return;
        ensureCosmeticTask();
        UUID u=p.getUniqueId();Set<Integer> owns=titles(u);
        Set<String> want=new TreeSet<>();
        if(plugin.getConfig().getBoolean("season-production-honor-pet-enabled",false)&&plugin.getServer().getPluginManager().isPluginEnabled("PatsPets")){
            if(ranks.ownAwards(u).stream().anyMatch(a->a.rank()==1))want.add("pats.pets.head.1062");
            for(var h:chapterHonors.values())if(!h.petId().isEmpty()&&chapterOwned(u,h.chapter()))want.add(h.petId());
        }
        if(!Objects.equals(petProjection.getOrDefault(u,Set.of()),want)){
            PermissionAttachment before=pets.remove(u);if(before!=null)p.removeAttachment(before);
            if(!want.isEmpty()){var att=p.addAttachment(plugin);for(String perm:want)att.setPermission(perm,true);pets.put(u,att);}
            petProjection.put(u,Set.copyOf(want));p.recalculatePermissions();
        }
        int num=selectedId(p);
        if(!owns.contains(num)){clearTitle(p);return;}
        Display prev=displays.get(u);NamedTextColor color=num<=4?ERA_COLORS[num-1]:chapterHonors.get(num).color();
        Component prefix=Component.text("["+titleName(num)+"] ",color);
        Component chat=prefix.append(plugin instanceof WastelandProgression wp?wp.nicknameChatName(p):Component.text(p.getName(),NamedTextColor.WHITE));
        Component tab=prefix.append(plugin instanceof WastelandProgression wp?wp.nicknameTabName(p):Component.text(p.getName(),NamedTextColor.WHITE));
        if(prev!=null&&prev.installedChat.equals(chat)&&prev.installedTab.equals(tab)&&p.displayName().equals(chat)&&p.playerListName().equals(tab))return;
        clearTitle(p);displays.put(u,new Display(p.displayName(),p.playerListName(),chat,tab));p.displayName(chat);p.playerListName(tab);
    }
    boolean chapterHonorAvailable(int ch){
        Integer id=revisionHonorByChapter.get(ch);if(id==null)return true;
        var actual=ledger.p4ChapterExtraHonorJson(ch);if(actual.isEmpty())return false;
        var o=JsonParser.parseString(actual.get()).getAsJsonObject();var h=chapterHonors.get(id);
        return o.get("chapter").getAsInt()==ch&&o.get("titleId").getAsInt()==id&&o.get("title").getAsString().equals(h.title())&&o.get("particle").getAsString().equals(h.particle())&&Objects.equals(o.has("petId")?o.get("petId").getAsString():"",h.petId());
    }
    boolean chapterOwned(UUID u,int ch){return chapterHonorAvailable(ch)&&ledger.mementoReceipt(ch,u).map(r->r.status()==SeasonModels.ReceiptStatus.DONE).orElse(false);}
    String chapterHonorText(int ch){return chapterHonors.values().stream().filter(h->h.chapter()==ch&&chapterHonorAvailable(ch)).map(h->"称号："+h.title()+(h.petName().isEmpty()?"":" · 宠物："+h.petName())).findFirst().orElse("");}
    String titleName(int id){return id>=1&&id<=4?TITLES[id-1]:chapterHonors.get(id).title();}
    void clearTitle(Player p){Display d=displays.remove(p.getUniqueId());if(d!=null){if(Objects.equals(p.displayName(),d.installedChat))p.displayName(d.beforeChat);if(Objects.equals(p.playerListName(),d.installedTab))p.playerListName(d.beforeTab);}}
    void select(Player p,String value){
        if(!eligible(p))return;Set<Integer> own=titles(p.getUniqueId());
        if(value==null||value.isBlank()){
            p.sendMessage("§6【时代荣誉】");for(int i=1;i<=4;i++)p.sendMessage((own.contains(i)?"§a":"§7")+i+" "+TITLES[i-1]+(own.contains(i)?"（已获得）":"（尚未解锁）"));
            for(var h:chapterHonors.values())if(chapterHonorAvailable(h.chapter()))p.sendMessage((own.contains(h.id())?"§a":"§7")+h.id()+" "+h.title()+(own.contains(h.id())?"（已获得）":"（第"+h.chapter()+"章参与奖励）")+(h.petName().isEmpty()?"":" · "+h.petName()));
            p.sendMessage("§e/wq titles <编号|none|cosmetic> 选择或隐藏称号；cosmetic 开关称号粒子（当前："+(cosmeticOff(p)?"关":"开")+"）；已获得宠物用 /pets。");return;
        }
        if(value.equalsIgnoreCase("cosmetic")){
            boolean off=cosmeticOff(p);
            if(off)p.getPersistentDataContainer().remove(cosmeticOff);else p.getPersistentDataContainer().set(cosmeticOff,PersistentDataType.BYTE,(byte)1);
            p.saveData();if(off)ensureCosmeticTask();p.sendMessage(off?"§a称号粒子装饰已开启。":"§e称号粒子装饰已关闭；称号仍会正常展示。");return;
        }
        int i=0;try{i=Integer.parseInt(value);}catch(NumberFormatException ex){}
        boolean none=value.equalsIgnoreCase("none");
        if(!none&&!own.contains(i)){p.sendMessage("§e尚未获得该称号。");return;}
        p.getPersistentDataContainer().set(chosen,PersistentDataType.STRING,none?"none":Integer.toString(i));p.saveData();refresh(p);
        if(!none&&!cosmeticOff(p)&&plugin.getConfig().getBoolean("season-honor-cosmetic-particles-enabled",false)){ChapterHonor h=chapterHonors.get(i);if(h!=null)spawnLocal(p,particleOf(h.particle()));}
        p.sendMessage("§a称号展示已更新。");
    }
    private String name(UUID id){Player p=Bukkit.getPlayer(id);String n=p!=null?p.getName():Bukkit.getOfflinePlayer(id).getName();n=n==null?"离线贡献者":n;return plugin instanceof WastelandProgression wp?wp.friendlyPlayerName(id,n):n;}
    static String score(TypedChapterRewardModels.RationalScore s){return new BigDecimal(s.num()).divide(new BigDecimal(s.den()),2,RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();}
    void history(Player p,String raw){
        int only=0;try{if(raw!=null&&!raw.isBlank())only=Integer.parseInt(raw);}catch(NumberFormatException ex){p.sendMessage("§e用法：/wq history [1-4]");return;}
        if(only<0||only>4){p.sendMessage("§e用法：/wq history [1-4]");return;}
        p.sendMessage("§6【复兴纪念碑】");
        for(int e=0;e<4;e++){if(only!=0&&e+1!=only)continue;p.sendMessage("§e时代 "+(e+1)+" · "+TITLES[e]);
            String legacy=old.getProperty("history."+e+".name","");if(legacy.matches("[A-Za-z0-9_]{1,16}"))p.sendMessage("§7旧赛季推动者："+legacy);
            if(EraRankRewardPlanner.eligibility(ledger,e)!=EraRankRewardPlanner.Eligibility.ELIGIBLE){p.sendMessage("§7新赛季尚未完成");continue;}
            var plan=EraRankRewardPlanner.computeImmutableEraPlan(ledger,e);
            for(var winner:plan.winners())p.sendMessage("§a"+winner.rank()+" "+name(winner.player())+" · "+score(winner.totalScore())+"分 · 坐标券 "+winner.coordCoupons()+" 张"+(winner.rank()==1?" · 推动者称号":" · 杰出贡献者"));
        }
    }
    void contributions(Player p,int ch){
        if(ch<1||ch>16||!ledger.isChapterCompleted(ch)){p.sendMessage("§e该章节尚未结算；可用 /wq next 查看全服目标。");return;}
        var list=new ArrayList<>(ledger.settledScoresForChapter(ch).entrySet());list.sort(Map.Entry.<UUID,TypedChapterRewardModels.RationalScore>comparingByValue().reversed().thenComparing(e->e.getKey().toString()));
        p.sendMessage("§6【第 "+ch+" 章贡献】");for(var e:list)p.sendMessage("§f"+name(e.getKey())+" · "+score(e.getValue())+"分");
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)public void monument(PlayerInteractEvent e){var b=e.getClickedBlock();if(e.getAction()!=org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK||e.getHand()!=org.bukkit.inventory.EquipmentSlot.HAND||b==null||!plugin.getConfig().getBoolean("monument.enabled",false)||!b.getWorld().getName().equals(plugin.getConfig().getString("world","wasteland")))return;if(b.getX()==plugin.getConfig().getInt("monument.x")&&b.getY()==plugin.getConfig().getInt("monument.y")&&b.getZ()==plugin.getConfig().getInt("monument.z"))history(e.getPlayer(),"");}
    @EventHandler(priority=EventPriority.LOWEST)public void join(PlayerJoinEvent e){refresh(e.getPlayer());}
    @EventHandler public void quit(PlayerQuitEvent e){Player p=e.getPlayer();clearTitle(p);PermissionAttachment a=pets.remove(p.getUniqueId());if(a!=null)p.removeAttachment(a);petProjection.remove(p.getUniqueId());}
    @Override public void close(){closed=true;stopCosmeticTask();HandlerList.unregisterAll(this);for(Player p:Bukkit.getOnlinePlayers()){clearTitle(p);PermissionAttachment a=pets.remove(p.getUniqueId());if(a!=null)p.removeAttachment(a);petProjection.remove(p.getUniqueId());}pets.clear();petProjection.clear();}
}