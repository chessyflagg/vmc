package io.wasteland.progression;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;

final class FeedbackCommands implements CommandExecutor {
    private final WastelandProgression plugin;
    private final FeedbackStore store;
    FeedbackCommands(WastelandProgression plugin){
        this.plugin=plugin;Path folder=plugin.getDataFolder().toPath().toAbsolutePath().normalize();Path game=folder.getParent().getParent();
        store=new FeedbackStore(folder.resolve("feedback-private.json"),List.of(game.resolve("guide/public/guide/feedback.json"),game.resolve("bluemap/web/guide/feedback.json")));
    }
    private long now(){return Instant.now().getEpochSecond();}
    void init(){
        var fb=Objects.requireNonNull(plugin.getCommand("feedback"));
        fb.setExecutor(this);
        fb.setTabCompleter((s,c,l,a)->List.of());
        Objects.requireNonNull(plugin.getCommand("feedbackadmin")).setExecutor(this);
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin,()->{try{store.refresh(now());}catch(Exception ex){plugin.getLogger().warning("Feedback board unavailable: "+ex.getClass().getSimpleName());}});
    }
    private void reply(CommandSender sender,List<String> lines){
        plugin.getServer().getScheduler().runTask(plugin,()->{if(sender instanceof Player p&&!p.isOnline())return;for(String line:lines)sender.sendMessage(line);});
    }
    @FunctionalInterface interface Work{List<String> run()throws Exception;}
    private void work(CommandSender sender,Work task){
        plugin.getServer().getScheduler().runTaskAsynchronously(plugin,()->{
            try{reply(sender,task.run());}
            catch(Exception ex){plugin.getLogger().warning("Feedback operation failed: "+ex.getClass().getSimpleName());reply(sender,List.of("反馈暂不可用，请稍后再试。"));}
        });
    }
    public boolean onCommand(CommandSender sender,Command command,String label,String[] args){
        if(command.getName().equalsIgnoreCase("feedback")){
            if(!(sender instanceof Player p)){sender.sendMessage("玩家使用 /feedback <内容>；管理员使用 feedbackadmin。");return true;}
            if(args.length==0){p.sendMessage(Component.text("用法：/feedback <内容>，提交后匿名公示，默认待处理；请勿填写私人信息或链接。 ").append(Component.text("[反馈公示]").clickEvent(ClickEvent.openUrl("https://guide.example.invalid/guide/feedback.html"))));return true;}
            String text=String.join(" ",args).strip();if(!FeedbackStore.validText(text,FeedbackStore.MAX_TEXT)){p.sendMessage("反馈内容须为 1 至 180 个文字，不能含控制字符。");return true;}
            UUID id=p.getUniqueId();String name=p.getName();work(p,()->List.of(store.submit(id,name,text,now()).message()));return true;
        }
        // Offline-mode OP is not a trustworthy private-data boundary. Only game console can review.
        if(!(sender instanceof ConsoleCommandSender)){sender.sendMessage("此命令仅允许服务器控制台使用。");return true;}
        if(args.length==0){sender.sendMessage("feedbackadmin list [all] | show <编号> | status <编号> <pending|working|resolved|declined> | hide <编号> | sync");return true;}
        switch(args[0]){
            case "list" -> work(sender,()->{var rows=store.list(args.length>1&&args[1].equals("all"));List<String> lines=new ArrayList<>();lines.add("反馈 "+rows.size()+" 条（最近20条）；用 show 查看原文。");for(var e:rows.stream().limit(20).toList())lines.add(e.id()+" "+e.status()+" "+e.player()+" "+Instant.ofEpochSecond(e.createdAt()).atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDateTime());return lines;});
            case "show" -> {if(args.length!=2){sender.sendMessage("用法：feedbackadmin show <编号>");return true;}work(sender,()->{var e=store.show(args[1]);return e==null?List.of("找不到反馈。"):List.of(e.id()+" "+e.status()+" "+e.player(),e.text(),"公示："+(e.publicSummary()==null?"未公示":e.publicSummary()));});}
            case "status" -> {if(args.length!=3){sender.sendMessage("用法：feedbackadmin status <编号> <pending|working|resolved|declined>");return true;}work(sender,()->List.of(store.status(args[1],args[2],now()).message()));}
            case "hide" -> {if(args.length!=2){sender.sendMessage("用法：feedbackadmin hide <编号>");return true;}work(sender,()->List.of(store.review(args[1],"pending",null,true,now()).message()));}
            case "sync" -> work(sender,()->{store.refresh(now());return List.of("反馈公示已同步。");});
            default -> sender.sendMessage("未知操作；输入 feedbackadmin 查看帮助。");
        }
        return true;
    }
}

