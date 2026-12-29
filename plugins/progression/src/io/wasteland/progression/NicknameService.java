package io.wasteland.progression;

import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import io.wasteland.progression.season.SeasonPluginGate;

/** Only display projection and exact alias lookup. The server login and player UUID never change. */
final class NicknameService implements Listener,TabExecutor,AutoCloseable {
    final WastelandProgression plugin;final NicknameDirectory dir;final boolean production;final long cooldown;
    final Consumer<Player> refresh;
    record Display(Component beforeChat,Component beforeTab,Component chat,Component tab){}
    final Map<UUID,Display> displays=new HashMap<>();
    private NicknameMapDisplay mapDisplay;
    NicknameService(WastelandProgression plugin,boolean production,Consumer<Player> refresh)throws IOException{
        this.plugin=plugin;this.production=production;this.refresh=refresh;
        cooldown=Math.max(1,Math.min(720,plugin.getConfig().getInt("player-nickname-cooldown-hours",72)))*3600000L;
        dir=new NicknameDirectory(plugin.getDataFolder().toPath().resolve("player-nicknames.ledger"));
        Map<UUID,String> names=new HashMap<>();
        for(OfflinePlayer p:Bukkit.getOfflinePlayers())if(allowed(p.getUniqueId())&&NicknameDirectory.validLogin(p.getName()))names.put(p.getUniqueId(),p.getName());
        for(Player p:Bukkit.getOnlinePlayers())if(allowed(p.getUniqueId()))names.put(p.getUniqueId(),p.getName());
        try{
            if(!dir.observe(names))throw new IOException("nickname directory unavailable");
            PluginCommand c=Objects.requireNonNull(plugin.getCommand("nick"));c.setExecutor(this);c.setTabCompleter(this);
            plugin.getServer().getPluginManager().registerEvents(this,plugin);
            for(Player p:Bukkit.getOnlinePlayers())if(allowed(p.getUniqueId()))applyBase(p);
            if(Bukkit.getPluginManager().isPluginEnabled("BlueMap")){
                try{mapDisplay=new NicknameMapDisplay(this::friendlyMapName,plugin.getLogger());}
                catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("BlueMap nickname display unavailable: "+ex.getClass().getSimpleName());}
            }
        }catch(IOException|RuntimeException e){dir.close();throw e;}
    }
    boolean allowed(UUID id){return !production||SeasonPluginGate.isProductionPlayerIdentity(id);}
    String alias(UUID id){return allowed(id)?dir.alias(id):"";}
    UUID resolveAlias(String s){UUID id=dir.exactAlias(s);return id!=null&&allowed(id)?id:null;}
    String friendly(UUID id,String raw){String nick=alias(id);return nick.isEmpty()?raw:nick+" ("+raw+")";}
    private String friendlyMapName(UUID id,String raw){
        var entry=dir.get(id);
        return entry!=null&&entry.login().equals(raw)?friendly(id,raw):raw;
    }
    String friendlyLogin(String raw){
        if(!NicknameDirectory.validLogin(raw)||!dir.ready())return raw;
        var lookup=dir.lookup(raw);var entry=lookup.entry();
        return !lookup.ambiguous()&&entry!=null&&entry.login().equals(raw)?friendly(entry.id(),raw):raw;
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void joinDisplay(PlayerJoinEvent e){
        Player p=e.getPlayer();String name=friendly(p.getUniqueId(),p.getName());
        if(!name.equals(p.getName()))e.joinMessage(NicknameEventDisplay.joinQuit(e.joinMessage(),name,true));
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void quitDisplay(PlayerQuitEvent e){
        Player p=e.getPlayer();String name=friendly(p.getUniqueId(),p.getName());
        if(!name.equals(p.getName()))e.quitMessage(NicknameEventDisplay.joinQuit(e.quitMessage(),name,false));
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void deathDisplay(org.bukkit.event.entity.PlayerDeathEvent e){
        Player victim=e.getEntity(),killer=victim.getKiller();
        String v=friendly(victim.getUniqueId(),victim.getName());
        String k=killer==null?null:friendly(killer.getUniqueId(),killer.getName());
        e.deathMessage(NicknameEventDisplay.death(e.deathMessage(),v.equals(victim.getName())?null:v,
            killer==null?null:killer.getName(),killer==null?null:alias(killer.getUniqueId()),
            killer==null||k.equals(killer.getName())?null:k));
    }
    Component chatName(Player p){String n=alias(p.getUniqueId());return Component.text(n.isEmpty()?p.getName():n,NamedTextColor.WHITE);}
    Component tabName(Player p){String n=alias(p.getUniqueId());return n.isEmpty()?Component.text(p.getName(),NamedTextColor.WHITE):Component.text(n,NamedTextColor.WHITE).append(Component.text(" ("+p.getName()+")",NamedTextColor.GRAY));}
    void clearBase(Player p){Display d=displays.remove(p.getUniqueId());if(d!=null){if(Objects.equals(p.displayName(),d.chat()))p.displayName(d.beforeChat());if(Objects.equals(p.playerListName(),d.tab()))p.playerListName(d.beforeTab());}}
    void applyBase(Player p){
        if(!allowed(p.getUniqueId()))return;
        clearBase(p);
        if(alias(p.getUniqueId()).isEmpty())return;
        Component c=chatName(p),t=tabName(p);
        displays.put(p.getUniqueId(),new Display(p.displayName(),p.playerListName(),c,t));p.displayName(c);p.playerListName(t);
    }
    @EventHandler(priority=EventPriority.LOWEST) public void join(PlayerJoinEvent e){
        Player p=e.getPlayer();if(!allowed(p.getUniqueId()))return;
        if(!dir.observe(Map.of(p.getUniqueId(),p.getName()))){plugin.getLogger().warning("Nickname directory unavailable; preserving login names.");for(Player online:Bukkit.getOnlinePlayers())refresh.accept(online);return;}
        applyBase(p);
        if(alias(p.getUniqueId()).isEmpty())plugin.nicknameOnboarding(p);
        // A newly observed login can supersede an older nickname: reproject any affected online player.
        for(Player other:Bukkit.getOnlinePlayers())if(!other.equals(p)&&allowed(other.getUniqueId()))refresh.accept(other);
    }
    @EventHandler(priority=EventPriority.MONITOR) public void quit(PlayerQuitEvent e){clearBase(e.getPlayer());}
    // Only the exact ordinary LandClaim invite form is translated; no permission checks are replaced.
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true) public void claimAlias(PlayerCommandPreprocessEvent e){
        if(!dir.ready()||!allowed(e.getPlayer().getUniqueId())||!Bukkit.getPluginManager().isPluginEnabled("LandClaimPlugin"))return;
        String[] t=e.getMessage().split(" +",-1);
        int pos=claimTarget(t);if(pos<0)return;
        UUID id=resolveAlias(t[pos]);if(id==null)return;
        NicknameDirectory.Entry a=dir.get(id);if(a==null)return;
        t[pos]=a.login();e.setMessage(String.join(" ",t));
    }
    static int claimTarget(String[] t){
        if(t.length==4&&t[0].equalsIgnoreCase("/claim")&&t[1].equalsIgnoreCase("member")&&t[2].equalsIgnoreCase("invite")&&!t[3].isBlank())return 3;
        return -1;
    }
    void show(CommandSender s,NicknameDirectory.Entry e){
        if(e==null){s.sendMessage("§7没有找到该玩家。");return;}
        String active=alias(e.id());
        s.sendMessage("§6原登录名：§f"+e.login()+"  §6昵称：§f"+(e.nickname().isEmpty()?"未设置":e.nickname()+(active.isEmpty()?"（与登录名冲突，暂未展示）":"")));
    }
    void reply(CommandSender s,NicknameDirectory.Result r,NicknameDirectory.Entry e){
        switch(r.outcome()){
            case CHANGED->{s.sendMessage("§a昵称已更新，真实账号和进度不变。");show(s,dir.get(e.id()));Player p=Bukkit.getPlayer(e.id());if(p!=null)refresh.accept(p);}
            case NO_CHANGE->s.sendMessage("§7昵称没有变化。");
            case INVALID->s.sendMessage("§e昵称限2–12个汉字、英文字母、数字或下划线；不能用原登录名、保留词或格式代码。");
            case CONFLICT->s.sendMessage("§c昵称与已有登录名或昵称重复，请换一个。");
            case COOLDOWN->{long minutes=(r.remainingMs()+59999)/60000;s.sendMessage("§e下次可以改名的时间还需 "+(minutes/60)+"小时"+(minutes%60)+"分钟。");}
            default->{s.sendMessage("§c昵称功能暂不可用，原账号资料不受影响。");if(!dir.ready())for(Player online:Bukkit.getOnlinePlayers())refresh.accept(online);}
        }
    }
    @Override public boolean onCommand(CommandSender s,Command c,String l,String[] a){
        if(!s.hasPermission("wasteland.nick")&&!s.hasPermission("wasteland.nick.admin"))return true;
        if(!dir.ready()){s.sendMessage("§c昵称服务暂不可用，原登录名仍可使用。");return true;}
        if(a.length==0||a.length==1&&a[0].equalsIgnoreCase("help")){
            s.sendMessage("§6昵称：§f/nick <昵称>  /nick reset  /nick me  /nick who <昵称或登录名>  /nick list");
            s.sendMessage("§7首次免费，之后每"+(cooldown/3600000L)+"小时可修改一次。支持中文，原登录名仍可用于游戏指令。");return true;
        }
        if(a.length==2&&a[0].equalsIgnoreCase("who")){
            var v=dir.lookup(a[1]);if(v.ambiguous()){s.sendMessage("§c登录名存在大小写冲突，请使用精确的实际登录名并联系管理员。");return true;}show(s,v.entry());return true;
        }
        if(a.length==1&&a[0].equalsIgnoreCase("list")){
            s.sendMessage("§6在线玩家：");for(Player p:Bukkit.getOnlinePlayers())if(allowed(p.getUniqueId())&&(!(s instanceof Player viewer)||viewer.canSee(p)))s.sendMessage("§f"+friendly(p.getUniqueId(),p.getName()));return true;
        }
        if(a.length==3&&a[0].equalsIgnoreCase("admin")&&s.hasPermission("wasteland.nick.admin")){
            var v=dir.lookup(a[1]);if(v.ambiguous()||v.entry()==null||!allowed(v.entry().id())){s.sendMessage("§c玩家不存在或有名称冲突。");return true;}
            var e=v.entry();reply(s,dir.change(e.id(),e.login(),a[2].equalsIgnoreCase("reset")?null:a[2],System.currentTimeMillis(),cooldown,true),e);return true;
        }
        if(!(s instanceof Player p)||!s.hasPermission("wasteland.nick")||!allowed(p.getUniqueId())){s.sendMessage("§e这个功能需要玩家身份。");return true;}
        if(a.length!=1){s.sendMessage("§e用法：/nick help");return true;}
        var e=dir.get(p.getUniqueId());if(e==null){s.sendMessage("§c昵称资料未就绪。");return true;}
        if(a[0].equalsIgnoreCase("me")){show(s,e);return true;}
        reply(s,dir.change(e.id(),e.login(),a[0].equalsIgnoreCase("reset")?null:a[0],System.currentTimeMillis(),cooldown,false),e);return true;
    }
    @Override public List<String> onTabComplete(CommandSender s,Command c,String label,String[] a){
        if(!s.hasPermission("wasteland.nick")&&!s.hasPermission("wasteland.nick.admin")||!dir.ready())return List.of();
        List<String> vals=new ArrayList<>();
        if(a.length==1){vals.addAll(List.of("help","me","who","list","reset"));if(s.hasPermission("wasteland.nick.admin"))vals.add("admin");}
        else if(a.length==2&&(a[0].equalsIgnoreCase("who")||a[0].equalsIgnoreCase("admin")&&s.hasPermission("wasteland.nick.admin"))){for(var e:dir.entries()){if(!allowed(e.id()))continue;vals.add(e.login());String n=alias(e.id());if(!n.isEmpty())vals.add(n);}}
        else if(a.length==3&&a[0].equalsIgnoreCase("admin")&&s.hasPermission("wasteland.nick.admin"))vals.add("reset");
        else return List.of();
        String prefix=NicknameDirectory.key(a[a.length-1]);return vals.stream().distinct().filter(x->NicknameDirectory.key(x).startsWith(prefix)).limit(100).toList();
    }
    @Override public void close(){if(mapDisplay!=null){try{mapDisplay.close();}catch(RuntimeException|LinkageError ex){plugin.getLogger().warning("BlueMap nickname close: "+ex.getClass().getSimpleName());}mapDisplay=null;}HandlerList.unregisterAll(this);for(Player p:Bukkit.getOnlinePlayers())clearBase(p);dir.close();}
}
