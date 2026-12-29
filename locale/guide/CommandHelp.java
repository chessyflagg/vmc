package io.wasteland.guide;
import com.google.gson.*;
import com.mojang.brigadier.LiteralMessage;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class CommandHelp {
    private record Row(String group,String command,String title,String description,String keywords,boolean common) {
        String root(){return command.startsWith("/")?command.substring(1).split(" ",2)[0]:"";}
        String search(){return (command+" "+title+" "+description+" "+keywords+" "+group).toLowerCase(Locale.ROOT);}
    }
    static void install(JavaPlugin plugin){
        List<Row> rows=new ArrayList<>();
        try(InputStream in=plugin.getResource("commands.json")){
            if(in==null)throw new IOException("missing commands.json");
            for(JsonElement e:JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)).getAsJsonArray()){
                JsonObject o=e.getAsJsonObject();if(!o.get("role").getAsString().equals("玩家"))continue;
                rows.add(new Row(o.get("group").getAsString(),o.get("command").getAsString(),o.get("title").getAsString(),o.get("description").getAsString(),o.get("keywords").getAsString(),o.has("common")&&o.get("common").getAsBoolean()));
            }
        }catch(Exception x){plugin.getLogger().warning("COMMAND_HELP unavailable: "+x.getClass().getSimpleName());return;}
        var roots=new TreeMap<String,String>();var groups=new TreeSet<String>();
        for(Row r:rows){if(!r.root().isEmpty())roots.putIfAbsent(r.root(),r.title());groups.add(r.group());}
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,event->{
            var node=Commands.literal("cmd").executes(c->{show(c.getSource().getSender(),rows,groups,"");return 1;})
                .then(Commands.argument("query",StringArgumentType.greedyString())
                    .suggests((ctx,b)->{
                        String q=b.getRemainingLowerCase();
                        if("common".startsWith(q))b.suggest("common",new LiteralMessage("常用入口"));if("full".startsWith(q))b.suggest("full",new LiteralMessage("完整分类索引"));
                        roots.forEach((k,v)->{if(k.startsWith(q))b.suggest(k,new LiteralMessage(v));});
                        groups.forEach(g->{if(g.toLowerCase(Locale.ROOT).startsWith(q))b.suggest(g,new LiteralMessage("查看"+g+"相关指令"));});
                        return b.buildFuture();
                    }).executes(c->{show(c.getSource().getSender(),rows,groups,StringArgumentType.getString(c,"query"));return 1;})).build();
            event.registrar().register(node,"中文玩家指令查询");
        });
        plugin.getLogger().info("COMMAND_HELP_READY rows="+rows.size()+" roots="+roots.size()+" groups="+groups.size());
    }
    private static void show(CommandSender sender,List<Row> rows,Set<String> groups,String raw){
        String q=raw.strip().replaceFirst("^/","").toLowerCase(Locale.ROOT);
        if(q.isEmpty()||q.equals("common")||q.equals("常用")){
            sender.sendMessage(Component.text("常用入口 · 点击填入；输入 /cmd full 查看全部分类。",NamedTextColor.GOLD));
            for(Row r:rows.stream().filter(Row::common).limit(12).toList())sender.sendMessage(Component.text(r.command()+" · "+r.title(),NamedTextColor.AQUA).clickEvent(ClickEvent.suggestCommand(r.command().split("[<\\[]",2)[0].strip()+" ")).hoverEvent(HoverEvent.showText(Component.text(r.description()))));return;
        }
        if(q.equals("full")||q.equals("完整")){
            sender.sendMessage(Component.text("中文指令速查：输入 /cmd <指令或关键词>，或点击分类。",NamedTextColor.GOLD));
            Component line=Component.empty();
            for(String group:groups)line=line.append(Component.text("["+group+"] ",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cmd "+group)).hoverEvent(HoverEvent.showText(Component.text("查询"+group+"指令"))));
            sender.sendMessage(line);return;
        }
        if(q.length()>80||q.codePoints().anyMatch(Character::isISOControl)){sender.sendMessage(Component.text("关键词过长或无效。",NamedTextColor.RED));return;}
        List<Row> result=rows.stream().filter(r->r.root().equals(q)).toList();
        if(result.isEmpty())result=rows.stream().filter(r->r.group().equals(q)||r.search().contains(q)).toList();
        if(result.isEmpty()){sender.sendMessage(Component.text("没有找到相关玩家指令，请尝试 /cmd 或网页指令索引。",NamedTextColor.YELLOW));return;}
        sender.sendMessage(Component.text("找到 "+result.size()+" 项玩家指令：",NamedTextColor.GOLD));
        for(Row r:result.stream().limit(10).toList()){
            // Only suggest a root command, never auto-run or elevate permissions.
            var line=Component.text(r.command()+" · "+r.title(),NamedTextColor.AQUA);
            if(!r.root().isEmpty())line=line.clickEvent(ClickEvent.suggestCommand(r.command().split("[<\\[]",2)[0].strip()+" ")).hoverEvent(HoverEvent.showText(Component.text("点击填入指令名称")));
            sender.sendMessage(line);sender.sendMessage(Component.text(r.description(),NamedTextColor.GRAY));
        }
        if(result.size()>10)sender.sendMessage(Component.text("结果较多，请缩小关键词或查看网页指令索引。",NamedTextColor.YELLOW));
    }
}
