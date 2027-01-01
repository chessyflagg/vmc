package io.wasteland.progression;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import me.pikamug.quests.BukkitQuestsPlugin;
import me.pikamug.quests.quests.BukkitQuest;
import me.pikamug.quests.quests.Quest;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** On-demand only: use native Quests data, no independent quest progress or reward state. */
final class NativeQuestViews {
    enum State { ACTIVE, DONE, COOLDOWN, LOCKED, AVAILABLE, CLOSED }
    record Card(Quest quest, State state, int stage, int stages, String hint, Component reward, boolean today) {
        String status(){return switch(state){
            case ACTIVE -> "进行中 · 阶段 "+stage+"/"+stages;
            case DONE -> "已完成";
            case COOLDOWN -> "冷却中";
            case LOCKED -> "暂不可接";
            case AVAILABLE -> "可接取";
            case CLOSED -> "未开放";
        };}
    }
    record View(boolean ready,List<Card> active,List<Card> today,List<Card> story) {
        static View unavailable(){return new View(false,List.of(),List.of(),List.of());}
    }
    static boolean isPersonal(String id){return id!=null&&(id.matches("vol[0-9]{2}")||id.startsWith("convoy_"));}
    // Prefer the separate personal storyline; an explicit pin still overrides this suggestion.
    static String suggestedQuestId(List<String> active,List<String> available){
        for(String id:active)if(isPersonal(id))return id;
        for(String id:List.of("vol01","vol16","vol17","vol04","vol22"))if(available.contains(id))return id;
        for(String id:available)if(isPersonal(id))return id;
        return active.isEmpty()?null:active.getFirst();
    }
    static Card suggestedQuest(View v){
        String id=suggestedQuestId(v.active().stream().map(c->c.quest().getId()).toList(),
            v.story().stream().filter(c->c.state()==State.AVAILABLE).map(c->c.quest().getId()).toList());
        if(id==null)return null;
        return java.util.stream.Stream.concat(v.active().stream(),v.story().stream())
            .filter(c->id.equals(c.quest().getId())).findFirst().orElse(null);
    }
    static final DateTimeFormatter DATE=DateTimeFormatter.ofPattern("MM月dd日 HH:mm").withZone(Expansion.ZONE);
    static String at(long epoch){return DATE.format(Instant.ofEpochMilli(epoch));}
    static State state(boolean active,boolean completed,boolean repeat,long cooldown,boolean open,boolean mayTake){
        if(active)return State.ACTIVE;
        if(completed&&!repeat)return State.DONE;
        if(completed&&cooldown>0)return State.COOLDOWN;
        if(!open)return State.CLOSED;
        return mayTake?State.AVAILABLE:State.LOCKED;
    }
    static View read(Player p,BukkitQuestsPlugin qp,boolean dailyOpen,boolean coupons){
        if(qp==null||!qp.isEnabled()||p==null)return View.unavailable();
        try{
            var u=qp.getQuester(p.getUniqueId()); if(u==null)return View.unavailable();
            int weekday=LocalDate.now(Expansion.ZONE).getDayOfWeek().getValue();
            Map<String,Integer> active=new HashMap<>();
            u.getCurrentQuests().forEach((q,i)->{if(q!=null&&i!=null)active.put(q.getId(),i);});
            Set<String> completed=new HashSet<>();
            for(var q:u.getCompletedQuests())if(q!=null)completed.add(q.getId());
            u.getAmountsCompleted().forEach((q,n)->{if(q!=null&&n!=null&&n>0)completed.add(q.getId());});
            Map<String,String> taskNames=new HashMap<>();for(var q:qp.getLoadedQuests())if(q!=null)taskNames.put(q.getId(),q.getName());
            List<Card> ongoing=new ArrayList<>(),today=new ArrayList<>(),story=new ArrayList<>();
            for(var q:qp.getLoadedQuests()){
                if(!(q instanceof BukkitQuest b)||q.getId()==null)continue;
                String id=q.getId();boolean daily=NativeDailyCouponService.isDaily(id);
                boolean personal=isPersonal(id);
                if(!daily&&!personal)continue;
                boolean day=daily&&id.startsWith("daily_"+weekday+"_");
                boolean started=active.containsKey(id),done=completed.contains(id);
                if(daily&&!day&&!started)continue;
                boolean repeat=q.getPlanner().hasCooldown();
                long cooldown=done&&repeat?Math.max(0,u.getRemainingCooldown(q)):0L;
                boolean open=!daily||(day&&dailyOpen);
                boolean take=false;String hint="";
                String slotBlock=daily?DailyChoicePolicy.block(u,id,System.currentTimeMillis()):"";
                if(!started&&(!done||repeat)&&cooldown<=0&&open){
                    if(!slotBlock.isBlank())hint=slotBlock;
                    else if(DailyChoicePolicy.alternate(id)&&!DailyChoicePolicy.catalogReady(taskNames.keySet()))hint="备选委托尚未完整开放";
                    else if(!p.hasPermission("quests.take"))hint="缺少任务接取权限";
                    else if(u.getCurrentQuests().size()>=qp.getConfigSettings().getMaxQuests()&&!q.getOptions().canOverrideMaxQuests())hint="已达到同时进行的任务上限";
                    else if(!b.testRequirements(u)){
                        var lacking=q.getRequirements().getNeededQuestIds().stream().filter(k->!completed.contains(k)).map(k->taskNames.getOrDefault(k,k)).toList();
                        hint=lacking.isEmpty()?"请备齐原生任务要求的物品":"前置："+String.join("、",lacking);
                    }
                    else if(!u.canAcceptOffer(q,false)||!u.isOnTime(q,false))hint="尚不满足原生接取条件";
                    else take=true;
                }
                State st=state(started,done,repeat,cooldown,open,take);
                if(st==State.COOLDOWN&&!slotBlock.isBlank())hint=slotBlock;
                else if(st==State.COOLDOWN)hint="可再次接取："+at(System.currentTimeMillis()+cooldown)+(daily?"，须当日开放":"");
                if(st==State.CLOSED)hint="今日未开放或当前无法接取";
                if(st==State.ACTIVE)hint="点击查看原生任务当前目标";
                Card c=new Card(q,st,started?active.get(id)+1:0,Math.max(1,q.getStages().size()),hint,reward(q,daily&&coupons),day);
                if(started)ongoing.add(c);
                if(day)today.add(c);
                if(personal)story.add(c);
            }
            var order=Comparator.comparing((Card c)->c.quest().getId());
            ongoing.sort(order);today.sort(order);story.sort(order);
            return new View(true,List.copyOf(ongoing),List.copyOf(today),List.copyOf(story));
        }catch(RuntimeException|LinkageError ex){return View.unavailable();}
    }
    static Component reward(Quest q,boolean coupons){
        Component r=Component.text("经验 "+q.getRewards().getExp()+" 点");
        for(Object obj:q.getRewards().getItems())if(obj instanceof ItemStack i&&i.getAmount()>0)
            r=r.append(Component.text(" · ")).append(Component.translatable(i.getType().translationKey())).append(Component.text(" ×"+i.getAmount()));
        if(coupons)r=r.append(Component.text(" · "+NativeDailyCouponService.grantLabel()));
        return r;
    }
    static String dailyCategory(String id){
        String suffix=id.substring(id.lastIndexOf('_')+1);
        return switch(suffix){case "patrol"->"战斗";case "relay"->"探索";case "coal","fish"->"采集";case "iron","copper","torch","bread","bottle","chest","boat","furnace"->"制作与加工";default->"委托";};
    }
    static void sendDaily(Player p,View v){
        p.sendMessage("§b【今日委托】§7北京时间轮换，下次开放 "+LocalDate.now(Expansion.ZONE).plusDays(1)+" 00:00");
        if(!v.ready()){p.sendMessage("§e任务状态暂不可读取，请稍后使用 /quests。");return;}
        p.sendMessage("§7每天三组委托，每组任选一路；奖励相同，不可重复结算。交班地点为联络员附近。");
        for(var c:v.today())sendCard(p,c);
        for(var c:v.active())if(NativeDailyCouponService.isDaily(c.quest().getId())&&!c.today())sendCard(p,c);
    }
    static void sendCard(Player p,Card c){
        Component line=Component.text("• "+c.quest().getName()+" · "+c.status(),NamedTextColor.AQUA);
        if(c.state()==State.AVAILABLE)line=line.append(Component.text(" [接取]",NamedTextColor.GREEN).clickEvent(ClickEvent.suggestCommand("/quests take "+c.quest().getName())));
        else if(c.state()==State.ACTIVE)line=line.append(Component.text(" [查看目标]",NamedTextColor.GREEN).clickEvent(ClickEvent.suggestCommand("/quest "+c.quest().getName())));
        p.sendMessage(line);p.sendMessage(c.reward().color(NamedTextColor.GRAY));
        if(c.state()!=State.ACTIVE&&c.quest() instanceof BukkitQuest q&&q.getNpcStart()==null&&q.getBlockStart()==null)
            p.sendMessage(Component.text("接取：任务命令（不要求在NPC面前）",NamedTextColor.GRAY));
        if(!c.hint().isBlank())p.sendMessage(Component.text(c.hint(),NamedTextColor.GRAY));
    }
}