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
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

final class CommandHelp {
    record Row(String group,String command,String title,String description,String keywords,int order) {
        String root(){return command.startsWith("/")?command.substring(1).split(" ",2)[0]:"";}
        String search(){return (command+" "+title+" "+description+" "+keywords+" "+group).toLowerCase(Locale.ROOT);}
        String suggest(){return command.split("[<\\[]",2)[0].strip()+" ";}
    }
    record Catalog(List<Row> rows,Map<String,String> roots,Set<String> groups) {}
    record PageQuery(String query,int page) {}
    static final int PAGE_SIZE=8;
    private static final Pattern PAGE=Pattern.compile("^(.*?) --page ([0-9]{1,3})$");
    static Catalog parse(Reader reader){
        List<Row> rows=new ArrayList<>();Set<String> keys=new HashSet<>();
        for(JsonElement e:JsonParser.parseReader(reader).getAsJsonArray()){
            JsonObject o=e.getAsJsonObject();if(!o.get("role").getAsString().equals("玩家"))continue;
            Row r=new Row(o.get("group").getAsString(),o.get("command").getAsString(),o.get("title").getAsString(),o.get("description").getAsString(),o.get("keywords").getAsString(),o.has("commonOrder")?o.get("commonOrder").getAsInt():999);
            if(r.group().isBlank()||r.command().isBlank()||r.title().isBlank()||r.command().codePoints().anyMatch(Character::isISOControl)||!keys.add(r.command()))throw new IllegalArgumentException("invalid or duplicate command");
            rows.add(r);
        }
        if(rows.isEmpty()||rows.size()>500||rows.stream().noneMatch(r->r.command().equals("/menu")))throw new IllegalArgumentException("incomplete command catalog");
        var roots=new TreeMap<String,String>();var groups=new TreeSet<String>();
        for(Row r:rows){if(!r.root().isEmpty())roots.putIfAbsent(r.root(),r.title());groups.add(r.group());}
        return new Catalog(List.copyOf(rows),Collections.unmodifiableMap(roots),Collections.unmodifiableSet(groups));
    }
    static List<Row> common(Catalog c){return c.rows().stream().filter(r->r.order()<999).sorted(Comparator.comparingInt(Row::order)).limit(12).toList();}
    static PageQuery query(String raw){
        String q=raw.strip().replaceFirst("^/","").toLowerCase(Locale.ROOT);
        var m=PAGE.matcher(q);if(m.matches())return new PageQuery(m.group(1).strip(),Math.max(1,Integer.parseInt(m.group(2))));
        return new PageQuery(q,1);
    }
    static List<Row> matches(Catalog c,String q){
        List<Row> exact=c.rows().stream().filter(r->r.group().equals(q)).toList();
        if(!exact.isEmpty())return exact;
        exact=c.rows().stream().filter(r->r.root().equals(q)).toList();
        if(!exact.isEmpty())return exact;
        exact=c.rows().stream().filter(r->r.command().equalsIgnoreCase("/"+q)||r.command().equalsIgnoreCase(q)).toList();
        return !exact.isEmpty()?exact:c.rows().stream().filter(r->r.search().contains(q)).toList();
    }
    // The player guide is the canonical data on a deployed server; packaged snapshot is a fallback for standalone/fresh installs.
    private static final class Source {
        final JavaPlugin plugin; final Path path; Catalog current; long last=-1,size=-1; boolean warned;
        Source(JavaPlugin p,Catalog fallback){plugin=p;current=fallback;path=p.getDataFolder().toPath().toAbsolutePath().getParent().getParent().resolve("guide/content/p3-commands.json");}
        synchronized Catalog get(){
            try{
                if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))return current;
                long now=Files.getLastModifiedTime(path).toMillis(),n=Files.size(path);
                if(now==last&&n==size)return current;
                if(n>262144)throw new IOException("command catalog too large");
                try(Reader r=Files.newBufferedReader(path,StandardCharsets.UTF_8)){current=parse(r);}
                last=now;size=n;warned=false;
            }catch(Exception e){if(!warned){warned=true;plugin.getLogger().warning("COMMAND_HELP source not readable; retain last valid catalog: "+e.getClass().getSimpleName());}}
            return current;
        }
    }
    static void install(JavaPlugin plugin){
        Catalog fallback;
        try(InputStream in=plugin.getResource("commands.json")){
            if(in==null)throw new IOException("missing commands.json");
            fallback=parse(new InputStreamReader(in,StandardCharsets.UTF_8));
        }catch(Exception x){plugin.getLogger().warning("COMMAND_HELP unavailable: "+x.getClass().getSimpleName());return;}
        Source source=new Source(plugin,fallback);
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS,event->{
            var node=Commands.literal("cmd").executes(c->{show(c.getSource().getSender(),source.get(),"");return 1;})
                .then(Commands.argument("query",StringArgumentType.greedyString())
                    .suggests((ctx,b)->{
                        String q=b.getRemainingLowerCase();Catalog catalog=source.get();
                        if("common".startsWith(q))b.suggest("common",new LiteralMessage("常用入口"));if("full".startsWith(q))b.suggest("full",new LiteralMessage("完整分类索引"));
                        catalog.roots().forEach((k,v)->{if(k.startsWith(q))b.suggest(k,new LiteralMessage(v));});
                        catalog.groups().forEach(g->{if(g.toLowerCase(Locale.ROOT).startsWith(q))b.suggest(g,new LiteralMessage("查看"+g+"相关指令"));});
                        return b.buildFuture();
                    }).executes(c->{show(c.getSource().getSender(),source.get(),StringArgumentType.getString(c,"query"));return 1;})).build();
            event.registrar().register(node,"中文玩家指令查询");
        });
        var c=source.get();plugin.getLogger().info("COMMAND_HELP_READY rows="+c.rows().size()+" roots="+c.roots().size()+" groups="+c.groups().size());
    }
    private static Component link(Row r){
        Component line=Component.text(r.command()+" · "+r.title(),NamedTextColor.AQUA).hoverEvent(HoverEvent.showText(Component.text(r.description())));
        return r.root().isEmpty()?line:line.clickEvent(ClickEvent.suggestCommand(r.suggest()));
    }
    private static void show(CommandSender sender,Catalog catalog,String raw){
        if(raw.length()>100||raw.codePoints().anyMatch(Character::isISOControl)){sender.sendMessage(Component.text("关键词过长或无效。",NamedTextColor.RED));return;}
        PageQuery p=query(raw);String q=p.query();
        if(q.isEmpty()||q.equals("common")||q.equals("常用")){
            sender.sendMessage(Component.text("常用入口 · 点击填入指令；其余可在手册中操作。",NamedTextColor.GOLD));
            for(Row r:common(catalog))sender.sendMessage(link(r));
            sender.sendMessage(Component.text("[全部分类]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cmd full")));return;
        }
        if(q.equals("full")||q.equals("完整")){
            sender.sendMessage(Component.text("中文指令速查：输入 /cmd <指令或关键词>，或点击分类。",NamedTextColor.GOLD));
            Component line=Component.empty();
            for(String group:catalog.groups())line=line.append(Component.text("["+group+"] ",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cmd "+group)).hoverEvent(HoverEvent.showText(Component.text("查看"+group+"指令"))));
            sender.sendMessage(line);return;
        }
        List<Row> result=matches(catalog,q);
        if(result.isEmpty()){sender.sendMessage(Component.text("没有找到相关玩家指令，请尝试 /cmd full 或网页指令索引。",NamedTextColor.YELLOW));return;}
        int pages=(result.size()+PAGE_SIZE-1)/PAGE_SIZE,page=Math.min(p.page(),pages),start=(page-1)*PAGE_SIZE;
        sender.sendMessage(Component.text("找到 "+result.size()+" 项 · 第 "+page+"/"+pages+" 页",NamedTextColor.GOLD));
        for(Row r:result.subList(start,Math.min(start+PAGE_SIZE,result.size()))){sender.sendMessage(link(r));sender.sendMessage(Component.text(r.description(),NamedTextColor.GRAY));}
        Component nav=Component.empty();
        if(page>1)nav=nav.append(Component.text("[上一页] ",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cmd "+q+" --page "+(page-1))));
        if(page<pages)nav=nav.append(Component.text("[下一页] ",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cmd "+q+" --page "+(page+1))));
        sender.sendMessage(nav.append(Component.text("[全部分类]",NamedTextColor.AQUA).clickEvent(ClickEvent.runCommand("/cmd full"))));
    }
}
