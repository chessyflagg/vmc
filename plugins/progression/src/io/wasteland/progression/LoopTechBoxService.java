package io.wasteland.progression;

import io.wasteland.progression.season.TechBoxRewardModels;
import io.wasteland.progression.season.TechBoxRewardModels.*;
import io.wasteland.progression.season.slimefun.SlimefunReadOnlyAdapter;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.*;
import java.io.IOException;
import java.util.*;
import java.util.function.BiFunction;
import java.util.concurrent.ThreadLocalRandom;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.command.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;

/** Uses only ROOT-approved frozen pools and actual personal activity receipts, never chapter-choice impersonation. */
final class LoopTechBoxService {
    private final JavaPlugin plugin;
    private final ExpansionLedger db;
    private final BiFunction<Integer,String,Optional<FrozenTechBox>> lookup;
    LoopTechBoxService(JavaPlugin plugin,ExpansionLedger db,BiFunction<Integer,String,Optional<FrozenTechBox>> lookup){this.plugin=plugin;this.db=db;this.lookup=lookup;}
    private boolean eligible(Player p){return Bukkit.isPrimaryThread()&&p!=null&&p.isOnline()&&!p.isDead()&&!p.isOp()&&p.getGameMode()==GameMode.SURVIVAL&&!db.paused();}
    boolean issue(Player p,ExpansionLedger.Cycle c,int era,long activation){
        if(!eligible(p)||!Expansion.catchupEligible(c,activation))return false;
        try{
            FrozenTechBox spec=lookup.apply(era,"").orElse(null);if(spec==null)return false;
            if(db.issueLoopBox(c,p.getUniqueId(),activation,era,spec.specSha256())){
                p.sendMessage("§a已获得活动科技箱，可在奖励中心开启。研究未解锁的科技不会直接发放；连续两次普通组件后进阶保底。");return true;
            }
        }catch(IOException|RuntimeException ex){plugin.getLogger().warning("Verified loop tech box pending: "+ex.getClass().getSimpleName());}
        return false;
    }
    void show(Player p){
        if(!eligible(p))return;
        try{
            var list=db.loopBoxes(p.getUniqueId());if(list.isEmpty())return;
            long avail=list.stream().filter(r->!r.status().equals("IN_FLIGHT")).count();
            if(avail>0)p.sendMessage(Component.text("【活动科技箱】"+avail+" 份待开启，保底 "+db.loopBoxPity(p.getUniqueId())+"/2 [点击开启]").clickEvent(ClickEvent.runCommand("/wq box")));
            if(avail<list.size())p.sendMessage("§e部分科技箱待人工核对，不自动重复发放。");
        }catch(RuntimeException ex){plugin.getLogger().warning("Loop tech box view unavailable");}
    }
    private static List<BoxLine> decode(String raw){
        var items=new ArrayList<BoxLine>();for(String token:raw.split(",")){String[] v=token.split(":",-1);if(v.length!=3)throw new IllegalArgumentException("bad line");items.add(new BoxLine(LineKind.valueOf(v[0]),v[1],Integer.parseInt(v[2])));}return List.copyOf(items);
    }
    private static String encode(List<BoxLine> lines){return String.join(",",lines.stream().map(l->l.kind().name()+":"+l.id()+":"+l.qty()).toList());}
    static boolean validResult(FrozenTechBox spec,List<BoxLine> lines){
        if(spec.fallbackLines().equals(lines))return true;
        if(lines.size()!=1)return false;var l=lines.getFirst();
        return Arrays.stream(Category.values()).flatMap(c->spec.items(c).stream()).anyMatch(v->v.kind()==l.kind()&&v.id().equals(l.id())&&v.qty()==l.qty());
    }
    private SlimefunReadOnlyAdapter adapter(FrozenTechBox spec,int era){
        return new SlimefunReadOnlyAdapter(plugin,spec.catalog(),spec.approval(),new SettlementContext(era,spec.settlement().slimefunVersion()));
    }
    private List<BoxItem> eligibleItems(Player p,FrozenTechBox spec,int era){
        var adapter=adapter(spec,era);List<BoxItem> list=new ArrayList<>();
        for(Category c:Category.values())for(BoxItem v:spec.items(c)){
            if(v.kind()==LineKind.VANILLA_MATERIAL){
                if(era>=spec.settlement().frozenEra()&&NativeSeasonRewardService.isValidNativeMaterial(v.id()))list.add(v);
            }else{var result=adapter.evaluate(p,new CandidateRequest(v.id(),v.qty()));if(result.selectable()&&result.displayState()==DisplayState.ELIGIBLE)list.add(v);}
        }
        return list;
    }
    private static int empty(ItemStack[] inventory){int n=0;for(var i:inventory)if(i==null||i.getType().isAir())n++;return n;}
    private static List<BoxLine> earlyFallback(FrozenTechBox spec,int era){
        // No higher-era vanilla equipment if an earlier-era player cannot yet use a frozen higher-era pool.
        if(era<spec.settlement().frozenEra())return List.of(new BoxLine(LineKind.VANILLA_MATERIAL,"IRON_INGOT",8),new BoxLine(LineKind.VANILLA_MATERIAL,"EXPERIENCE_BOTTLE",3));
        return spec.fallbackLines();
    }
    boolean claim(Player p){
        if(!eligible(p))return false;
        try{
            UUID owner=p.getUniqueId();var box=db.loopBoxes(owner).stream().filter(r->!r.status().equals("IN_FLIGHT")).findFirst().orElse(null);
            if(box==null){p.sendMessage("§7没有可开启的活动科技箱。");return true;}
            FrozenTechBox spec=lookup.apply(box.era(),box.specHash()).orElse(null);
            if(spec==null){p.sendMessage("§e冻结科技目录暂不可用，箱子已保留。");return true;}
            if(box.status().equals("AVAILABLE")){
                List<BoxItem> pool=eligibleItems(p,spec,box.era());int before=db.loopBoxPity(owner);
                int max=earlyFallback(spec,box.era()).stream().mapToInt(l->Math.max(1,(l.qty()+63)/64)).sum();
                for(var i:pool)max=Math.max(max,i.qty());
                if(empty(p.getInventory().getStorageContents())<max){p.sendMessage("§e背包空间不足（需预留 "+max+" 格），未抽取。");return true;}
                int bound=TechBoxRewardModels.selectionBound(pool,before);long roll=bound==0?0:ThreadLocalRandom.current().nextLong(bound);
                var result=TechBoxRewardModels.select(spec,pool,before,roll);
                var lines=result.fallback()?earlyFallback(spec,box.era()):result.lines();
                if(!db.lockLoopBox(owner,box,encode(lines),before,result.pityAfter()))return true;
                String source=box.source();box=db.loopBoxes(owner).stream().filter(r->r.source().equals(source)).findFirst().orElseThrow();
            }
            var lines=decode(box.lines());
            if(!validResult(spec,lines)&&!earlyFallback(spec,box.era()).equals(lines))throw new IllegalStateException("loop box mismatched frozen result");
            List<ItemStack> items=new ArrayList<>();
            for(var l:lines){
                if(l.kind()==LineKind.SLIMEFUN_ITEM){
                    var prep=adapter(spec,box.era()).prepareGroup(p,new GroupRequest("loop_box",List.of(new RewardLine(l.kind(),l.id(),l.qty()))));
                    if(!prep.prepared()){p.sendMessage("§e当前研究或科技资料不满足已锁定结果，箱子保留，不重新抽取。");return true;}
                    for(var stack:prep.stacks())items.add(stack.stack());
                }else{
                    Material m=Material.matchMaterial(l.id());if(m==null||!m.isItem()||m.isAir()||m.isLegacy())throw new IllegalStateException("loop box material");
                    int left=l.qty();while(left>0){int n=Math.min(left,m.getMaxStackSize());items.add(m==Material.EXPERIENCE_BOTTLE?TaskExperienceBottle.research(n):new ItemStack(m,n));left-=n;}
                }
            }
            ItemStack[] before=p.getInventory().getStorageContents(),next=new ItemStack[before.length];for(int i=0;i<before.length;i++)next[i]=before[i]==null?null:before[i].clone();
            int at=0;for(var item:items){while(at<next.length&&next[at]!=null&&!next[at].getType().isAir())at++;if(at>=next.length){p.sendMessage("§e背包空间不足，已锁定结果保留。");return true;}next[at++]=item;}
            if(!db.changeLoopBox(owner,box,"IN_FLIGHT"))return true;
            String source=box.source();var flight=db.loopBoxes(owner).stream().filter(r->r.source().equals(source)).findFirst().orElseThrow();
            if(!eligible(p)||!Arrays.equals(before,p.getInventory().getStorageContents())){db.changeLoopBox(owner,flight,"LOCKED");return true;}
            p.getInventory().setStorageContents(next);p.saveData();
            if(!db.changeLoopBox(owner,flight,"DONE"))throw new IOException("loop box commit uncertain");
            p.sendMessage("§a已开启活动科技箱：「"+items.stream().map(i->i.getI18NDisplayName()+" ×"+i.getAmount()).reduce((a,b)->a+"、"+b).orElse("奖励")+"」。");show(p);return true;
        }catch(IOException|RuntimeException|LinkageError ex){plugin.getLogger().warning("Activity tech box paused for review: "+ex.getClass().getSimpleName());p.sendMessage("§e科技箱结果暂待核对，不会重新抽取或重复发放。");return true;}
    }
    boolean reconcile(CommandSender s,String[] a){
        if(!(s instanceof ConsoleCommandSender))return false;
        try{
            if(a.length==3&&"pending".equals(a[1])){for(var r:db.loopBoxes(UUID.fromString(a[2])))s.sendMessage(r.toString());return true;}
            if(a.length==5&&"reconcile".equals(a[1])&&Set.of("delivered","not-delivered").contains(a[4])){
                UUID uid=UUID.fromString(a[2]);var record=db.loopBoxes(uid).stream().filter(r->r.source().equals(a[3])&&r.status().equals("IN_FLIGHT")).findFirst().orElseThrow();
                s.sendMessage("活动科技箱核对: "+db.changeLoopBox(uid,record,a[4].equals("delivered")?"DONE":"LOCKED"));return true;
            }
        }catch(Exception ex){s.sendMessage("核对失败 "+ex.getClass().getSimpleName());return true;}
        s.sendMessage("wq box pending <uuid> | wq box reconcile <uuid> <cycle> delivered|not-delivered");return true;
    }
}
