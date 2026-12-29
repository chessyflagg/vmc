package io.wasteland.progression;

import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import com.google.gson.Gson;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.*;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import com.hydrazz.airdrop.AirdropProPlugin;

/** One declarative registry for the new shortcuts. The native plugin remains the action owner. */
final class HandbookFeatures {
    record Entry(String id,String title,String command,String permission,String input,String description,String indexCommand,String group,boolean common,String keywords) {}
    private static final Map<String,Entry> ENTRIES=load();
    private static Map<String,Entry> load(){
        try(var in=HandbookFeatures.class.getResourceAsStream("/handbook-actions.json")){
            if(in==null)return Map.of();
            var entries=new Gson().fromJson(new InputStreamReader(in,StandardCharsets.UTF_8),Entry[].class);
            Map<String,Entry> result=new LinkedHashMap<>();
            for(var a:entries){
                if(!a.id().matches("[a-z_]+")||a.command().startsWith("/")||a.command().contains("\n")||result.putIfAbsent(a.id(),a)!=null)throw new IllegalStateException("invalid shortcut");
            }
            return Map.copyOf(result);
        }catch(Exception e){return Map.of();}
    }
    static Entry entry(String id){return ENTRIES.get(id);}
    static boolean access(Player p,String id){
        var a=entry(id);return a!=null&&(a.permission().isEmpty()||p.hasPermission(a.permission()));
    }
    static String hint(String id){var a=entry(id);return a==null?"":"/"+a.indexCommand();}
    static String description(String id){var a=entry(id);return a==null?"":a.description();}
    private static boolean allowed(WastelandProgression plugin,Player p,String id){return p.isOnline()&&!p.isDead()&&p.hasPermission(MenuPolicy.PERM_MENU)&&plugin.dashboardPlayerAllowed(p)&&access(p,id);}
    private static void first(WastelandProgression plugin,Player p,Entry a){
        var key=new NamespacedKey(plugin,"shortcut_hint_"+a.id());var data=p.getPersistentDataContainer();
        if(!data.has(key,PersistentDataType.BYTE)){
            data.set(key,PersistentDataType.BYTE,(byte)1);
            p.sendMessage(Component.text("快捷指令：/"+a.indexCommand()).clickEvent(ClickEvent.suggestCommand("/"+a.command()+(a.input().isEmpty()?"":" "))));
        }
    }
    static void run(WastelandProgression plugin,Player p,String id){
        if(!allowed(plugin,p,id))return;
        Entry a=entry(id);p.closeInventory();first(plugin,p,a);
        if(a.input().isEmpty()){p.performCommand(a.command());return;}
        input(plugin,p,a);
    }
    private static void input(WastelandProgression plugin,Player p,Entry a){
        String button=a.input().equals("FEEDBACK")?"提交公开反馈":a.input().equals("WARP")?"确认在当前位置设置":"查询";
        try{
            // Client expands only the input argument of a fixed, existing player command.
            // No server-side command router, impersonation, chat interception or callback token.
            // The native command validates the permission, input, limits and actual current position.
            var confirm=ActionButton.builder(Component.text(button)).action(DialogAction.commandTemplate(a.command()+" $(query)")).build();
            var cancel=ActionButton.builder(Component.text("取消")).build();
            var dialog=Dialog.create(b->b.empty().base(DialogBase.builder(Component.text(a.title())).canCloseWithEscape(true).pause(false).afterAction(DialogBase.DialogAfterAction.CLOSE)
                .body(List.of(DialogBody.plainMessage(Component.text(a.description()))))
                .inputs(List.of(DialogInput.text("query",Component.text("请输入")).width(280).maxLength(a.input().equals("FEEDBACK")?180:a.input().equals("SEARCH")?80:24).build())).build())
                .type(DialogType.confirmation(confirm,cancel)));
            p.showDialog(dialog);
        }catch(RuntimeException|LinkageError e){
            p.sendMessage(Component.text("点击填写："+hint(a.id())).clickEvent(ClickEvent.suggestCommand("/"+a.command()+" ")));
        }
    }
    record Drop(boolean available,String summary,String tier,int count){}
    static Drop drop(Player p){
        if(!p.hasPermission("airdrop.user"))return new Drop(false,"","",0);
        try{
            if(!(Bukkit.getPluginManager().getPlugin("AirdropPro") instanceof AirdropProPlugin ap)||!ap.isEnabled())return new Drop(false,"","",0);
            var mgr=ap.getAirdropManager();var all=mgr.getActiveDrops();var d=mgr.findNearestDrop(p);
            if(d==null)return new Drop(true,"当前暂无可追踪空投","",all.size());
            return new Drop(true,d.getFormattedCoords()+" · "+(d.isUnlocked()?"已解锁":"解锁 "+Math.max(0,d.getRemainingLockSeconds())+"秒")+" · 剩余 "+Math.max(0,d.getRemainingDespawnSeconds())+"秒",d.getTier().name(),all.size());
        }catch(RuntimeException|LinkageError e){return new Drop(false,"","",0);}
    }
    static String tierName(String tier){return switch(tier){case "COMMON"->"普通";case "RARE"->"稀有";case "MYTHIC"->"史诗";case "LEGENDARY"->"传奇";default->"补给";};}
}