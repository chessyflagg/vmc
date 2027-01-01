package io.wasteland.progression;

import io.wasteland.progression.season.TypedChapterRewardModels;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;

/** Production chapter GUI. On-demand views only, all actions go through native player commands. */
final class ChapterHandbook implements Listener {
    private final WastelandProgression plugin;
    private final NamespacedKey trackKey;
    private static final int[] GRID={9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31,32,33,34,35,36,37,38,39,40,41,42,43,44};
    ChapterHandbook(WastelandProgression plugin){this.plugin=plugin;trackKey=new NamespacedKey(plugin,"survivor_handbook_track_v1");}
    private static final class View implements InventoryHolder {
        final UUID player;final Inventory inv;final Map<Integer,Consumer<Player>> actions=new HashMap<>();boolean busy;
        View(Player p,String title){player=p.getUniqueId();inv=Bukkit.createInventory(this,54,Component.text(title));}
        public Inventory getInventory(){return inv;}
    }
    private P3PublicStatusWriter data(){return plugin.chapterDashboardData();}
    private boolean allowed(Player p){return p.isOnline()&&!p.isDead()&&p.hasPermission(MenuPolicy.PERM_MENU)&&plugin.dashboardPlayerAllowed(p)&&data()!=null;}
    private static Component text(String s,NamedTextColor color){return Component.text(s,color).decoration(TextDecoration.ITALIC,false);}
    private static void card(View h,int slot,Material m,String label,Consumer<Player> action,String... lore){
        ItemStack i=new ItemStack(m);var meta=i.getItemMeta();meta.displayName(text(label,m==Material.LIME_DYE?NamedTextColor.GREEN:m==Material.GRAY_DYE?NamedTextColor.GRAY:m==Material.BARRIER?NamedTextColor.RED:NamedTextColor.GOLD));
        meta.lore(Arrays.stream(lore).filter(x->x!=null&&!x.isBlank()).flatMap(x->wrap(x).stream()).map(x->text(x,NamedTextColor.GRAY)).toList());i.setItemMeta(meta);
        h.inv.setItem(slot,i);if(action!=null)h.actions.put(slot,action);
    }
    static List<String> wrap(String value){
        List<String> result=new ArrayList<>();
        for(String line:value.split("\\R")){
            int width=0;StringBuilder part=new StringBuilder();
            for(int cp:line.codePoints().toArray()){
                int step=cp>127?2:1;if(width+step>48&&!part.isEmpty()){result.add(part.toString());part.setLength(0);width=0;}
                part.appendCodePoint(cp);width+=step;
            }if(!part.isEmpty())result.add(part.toString());
        }return List.copyOf(result);
    }
    private static void nativeCommand(Player p,String cmd){p.closeInventory();p.performCommand(cmd);}
    private void home(View h){card(h,45,Material.ARROW,"返回手册",p->nativeCommand(p,"menu"));}
    private void display(Player p,View v){p.openInventory(v.inv);}
    void openShortcut(Player p,String sub){
        if(!allowed(p))return;
        if(!data().healthy()&&Set.of("world","chapters","ranks","contribution","chapterrewards").contains(sub)){p.sendMessage("§e世界进度暂不可读取，请稍后重试。");return;}
        int current=data().visibleChapterId();
        switch(sub){
            case "chapters"->all(p);
            case "ranks"->ranking(p,current,0);
            case "contribution"->ranking(p,current,0);
            case "chapterrewards"->rewards(p,current);
            case "rewards"->rewardCenter(p,false,0);
            case "travel"->travel(p,0);
            case "collection"->collection(p);
            case "land"->land(p);
            case "regions"->regions(p);
            case "activities"->nativeCommand(p,"menu events");
            default->{if(current==0)all(p);else chapter(p,current);}
        }
    }
    private void all(Player p){
        var d=data();View h=new View(p,"幸存者手册 · 世界章节");
        card(h,4,Material.COMPASS,"时代 "+d.era()+"/4",null,"选择任意章节查看目标与奖励");
        int j=0;for(var c:d.chapters()){
            boolean done=d.done(c.id()),open=d.open(c.id());
            card(h,GRID[j++],done?Material.EMERALD:open?Material.WRITABLE_BOOK:Material.GRAY_DYE,
                "第"+c.id()+"章 · "+c.title(),x->chapter(x,c.id()),done?"已完成":open?"开放中":"未开放","时代 "+c.era());
        }
        home(h);card(h,49,Material.GOLD_INGOT,"时代贡献榜",x->era(x,d.era(),0));display(p,h);
    }
    private static String score(TypedChapterRewardModels.RationalScore s){return P3PublicStatusWriter.scoreText(s);}
    private static String tier(TypedChapterRewardModels.RationalScore s){return switch(TypedChapterRewardModels.qualifyTier(s.num(),s.den())){case NONE->"不足10分";case TIER_10->"10分档";case TIER_35->"35分档";};}
    private static String gap(TypedChapterRewardModels.RationalScore s){
        int t=s.num().compareTo(s.den().multiply(BigInteger.TEN))<0?10:s.num().compareTo(s.den().multiply(BigInteger.valueOf(35)))<0?35:0;
        if(t==0)return "已达最高章节档位";
        var n=s.den().multiply(BigInteger.valueOf(t)).subtract(s.num());
        return "距"+t+"分："+new java.math.BigDecimal(n).divide(new java.math.BigDecimal(s.den()),2,java.math.RoundingMode.CEILING).stripTrailingZeros().toPlainString()+"分";
    }
    private String tier(int ch,TypedChapterRewardModels.RationalScore s){
        var th=plugin.dashboardP4Threshold(ch);
        if(th.isEmpty())return tier(s);
        int t=th.get().tier(s);
        if(t>0)return t+"档";
        return s.num().compareTo(s.den().multiply(BigInteger.valueOf(5)))>=0?"有效参与 · 排名任选":"尚不足5分";
    }
    private String gap(int ch,TypedChapterRewardModels.RationalScore s){
        var th=plugin.dashboardP4Threshold(ch);if(th.isEmpty())return gap(s);
        for(int n:new int[]{5,th.get().low(),th.get().mid(),th.get().high()})if(s.num().compareTo(s.den().multiply(BigInteger.valueOf(n)))<0)
            return "下一资格："+n+"分（结算前预估）";
        return "已达最高档（结算前预估）";
    }
    private void chapter(Player p,int ch){
        var d=data();if(ch<1||ch>16){all(p);return;}
        var c=d.chapter(ch);boolean done=d.done(ch),open=d.open(ch);
        View h=new View(p,"第"+ch+"章 · "+c.title());
        var personal=(done||open)?d.personal(ch,p.getUniqueId()).orElse(null):null;
        var linesBy=new HashMap<String,io.wasteland.progression.season.SeasonModels.ContributionLine>();
        if(personal!=null)personal.lines().forEach(l->linesBy.put(l.goalId(),l));
        long n=c.goals().stream().filter(P3PublicStatusWriter.Goal::mandatory).count();
        long f=c.goals().stream().filter(P3PublicStatusWriter.Goal::mandatory).filter(g->(done||open)&&d.count(ch,g.id())>=g.target()).count();
        card(h,4,Material.COMPASS,done?"已结算":open?"阶段 "+d.stage(ch)+" / "+c.goals().stream().mapToInt(P3PublicStatusWriter.Goal::stage).max().orElse(1):"尚未开放",null,
                "必做目标 "+f+"/"+n,personal==null?"贡献尚不可查":"本人："+score(personal.score())+"分 · "+tier(ch,personal.score()),personal!=null&&!done?gap(ch,personal.score()):"");
        var tasks=new ArrayList<>(c.goals());
        tasks.sort(Comparator.comparing((P3PublicStatusWriter.Goal g)->!(open&&d.goalOpen(ch,g.id()))).thenComparingInt(P3PublicStatusWriter.Goal::stage));
        int j=0;for(var g:tasks){
            if(j>=GRID.length)break;
            var line=linesBy.get(g.id());
            int count=done||open?d.count(ch,g.id()):0;boolean actionable=open&&d.goalOpen(ch,g.id())&&count<g.target();
            card(h,GRID[j++],count>=g.target()?Material.LIME_DYE:actionable?icon(g.operation(),g.material()):Material.GRAY_DYE,g.title(),
                x->goal(x,ch,g), "阶段 "+g.stage()+" · "+(g.mandatory()?"必做 · "+d.weight(ch,g)+"分":"可选 · 不计分"),
                "全服 "+count+"/"+g.target(),line==null?"本人 0":("本人 "+line.credited()+" · "+score(line.score())+"分"),
                actionable?"点击查看条件与操作":count>=g.target()?"已完成":"尚不可操作",d.optionalBounty(ch).filter(b->b.goal().equals(g.id())).isPresent()?"独立额外悬赏 · 点击详情":"");
        }
        home(h);card(h,46,Material.MAP,"全部章节",this::all);card(h,47,Material.GOLD_INGOT,"贡献榜",x->ranking(x,ch,0));
        card(h,49,Material.PAPER,"刷新",x->chapter(x,ch));
        if(ch>=3&&ch<=6)card(h,50,Material.REDSTONE_LAMP,"先准备供电与物流",x->nativeCommand(x,"menu tech"),"个人工程师委托与工业里程碑可在世界主线前完成","点击查看已有补给及真实研究要求");
        card(h,51,Material.CHEST,"奖励预览",x->rewards(x,ch));
        card(h,52,Material.NETHER_STAR,"时代榜",x->era(x,c.era(),0));card(h,53,Material.BOOK,"完整原生任务指引",x->nativeCommand(x,"wq next"));
        display(p,h);
    }
    private static Material icon(String op,String item){
        if(op.equals("DELIVER")&&!item.isBlank()){Material m=Material.matchMaterial(item);if(m!=null&&m.isItem()&&!m.isAir())return m;}
        return switch(op){case "NPC_INTERACT"->Material.NAME_TAG;case "FACILITY_VERIFY"->Material.CRAFTING_TABLE;case "FIELD_NODE_VISIT","MULTI_NODE_SAMPLE_VERIFY"->Material.COMPASS;
            case "VALID_COMBAT_KILL","CONTROLLED_DEFENSE_EVENT","CONTROLLED_ELITE_OR_MINIBOSS_EVENT"->Material.IRON_SWORD;
            case "MATURE_CROP_HARVEST"->Material.WHEAT;case "BOAT_ROUTE_RUN","VOYAGE_WATER_CHUNKS"->Material.OAK_BOAT;default->Material.REDSTONE;};
    }
    private static String hint(String op){return switch(op){
        case "DELIVER"->"提交背包内符合原生条件的物资。";
        case "NPC_INTERACT"->"前往任务指定的实际NPC，右键交互。";
        case "FIELD_NODE_VISIT"->"步行到指定地标后登记，传送不能替代首次亲访。";
        case "FACILITY_VERIFY","MULTI_NODE_SAMPLE_VERIFY","P1_REGION_STATE_CHECK"->"前往对应设施，按原生要求核验。";
        case "VALID_COMBAT_KILL"->"实际击败符合任务规则的怪物，刷怪塔不记此项。";
        case "MATURE_CROP_HARVEST"->"亲手收割成熟作物。";
        case "TEAM_PRODUCTION_ORDER"->"在登记的设施完成实际生产；按原生要求登记订单。";
        case "CONTROLLED_DEFENSE_EVENT","DEFENSE_BONUS_CONDITION","CONTROLLED_ELITE_OR_MINIBOSS_EVENT"->"参加对应真实战斗事件。";
        case "BOAT_ROUTE_RUN","VOYAGE_WATER_CHUNKS"->"使用实际水路完成里程或航线。";
        case "PLACE_IN_REGISTERED_ZONE"->"在指定地点放置符合条件的方块。";
        case "ADAPTER_ONE_OF_GROUP"->"在真实设施或战斗中完成任一合法路线。";
        case "NETWORK_IO_BATCH_PROOF","ENERGY_GRID_LOAD_PROOF"->"在指定科技设施完成真实网络或供电验证。";
        default->"查看原生任务指引。";};}
    private static String donateAlias(int ch,String id){return switch(ch){
        case 1->io.wasteland.progression.era1.Era1C1Engine.shortDonateAlias(id);
        case 2->io.wasteland.progression.era1.Era1C2Engine.shortDonateAlias(id);
        case 3->io.wasteland.progression.era1.Era1C3Engine.shortDonateAlias(id);
        case 4->io.wasteland.progression.era1.Era1C4Engine.shortDonateAlias(id);
        case 5->io.wasteland.progression.era2.Era2C5Engine.shortDonateAlias(id);
        case 6->io.wasteland.progression.era2.Era2C6Engine.shortDonateAlias(id);
        case 7->io.wasteland.progression.era2.Era2C7Engine.shortDonateAlias(id);
        default->id;};}
    record TrackedWorld(int chapter,P3PublicStatusWriter.Goal goal,int count){}
    Optional<TrackedWorld> trackedWorld(Player p){
        String raw=p.getPersistentDataContainer().get(trackKey,org.bukkit.persistence.PersistentDataType.STRING);
        if(raw==null||!raw.startsWith("world:")||data()==null||!data().healthy())return Optional.empty();
        var parts=raw.split(":",3);try{
            int ch=Integer.parseInt(parts[1]);if(ch>=1&&ch<=16){
                var g=data().chapter(ch).goals().stream().filter(x->x.id().equals(parts[2])).findFirst();
                if(g.isPresent()){
                    int count=data().count(ch,g.get().id());
                    if(count>=g.get().target()){
                        p.getPersistentDataContainer().remove(trackKey);p.saveData();p.sendMessage("§a已完成固定世界目标："+g.get().title());return Optional.empty();
                    }
                    if(data().open(ch))return Optional.of(new TrackedWorld(ch,g.get(),count));
                    if(!data().done(ch))return Optional.empty();
                }
            }
        }catch(RuntimeException ex){return Optional.empty();}
        p.getPersistentDataContainer().remove(trackKey);p.saveData();return Optional.empty();
    }
    void openTrackedWorld(Player p){trackedWorld(p).ifPresentOrElse(w->goal(p,w.chapter(),w.goal()),()->openShortcut(p,"world"));}
    private void goal(Player p,int ch,P3PublicStatusWriter.Goal g){
        var d=data();View h=new View(p,g.title());
        boolean active=d.open(ch)&&d.goalOpen(ch,g.id());
        card(h,4,icon(g.operation(),g.material()),g.title(),null,"阶段 "+g.stage(),MidgameGuide.hint(plugin,g.id(),hint(g.operation())),active?"当前开放":"当前不可操作");
        d.optionalBounty(ch).filter(b->b.goal().equals(g.id())).ifPresent(b->{var list=new ArrayList<Component>(HandbookRewardView.items(b.items()));
            list.add(Component.text("航线券 ×"+b.routeCoupons()));list.add(Component.text(b.teamGoal().isEmpty()?"每个有效单位":"全队固定池，按有效击杀权重分配"));list.add(Component.text("可选目标完成或章末结算；不计主线贡献。"));
            rich(h,8,Material.CHEST,"额外悬赏",null,list);});
        if(active){
            var places=d.goalPlaces(ch,g.id());int slot=9;
            for(var place:places){if(slot>17)break;
                card(h,slot++,Material.COMPASS,"前往："+place.label(),x->{var fresh=data().goalPlaces(ch,g.id());if(!plugin.inResourceWorld(x)&&fresh.contains(place))place.navigate(x);else goal(x,ch,g);},place.text(),"点击设置普通指南针方向；不传送");
            }
        }
        if(active&&g.operation().equals("DELIVER")){
            int left=g.target()-d.count(ch,g.id());
            int[] amounts={1,8,16,32,64};int slot=11;
            for(int a:amounts)if(a<left)card(h,slot++,Material.CHEST,"提交最多 "+a+" 个",x->confirmDonation(x,ch,g,a),"下一步确认，实际数量不超过背包及剩余需求");
            if(left>0)card(h,16,Material.CHEST,"提交剩余需求（最多 "+left+"）",x->confirmDonation(x,ch,g,left),"下一步确认");
        }
        if(active&&Set.of("FACILITY_VERIFY","FIELD_NODE_VISIT","P1_REGION_STATE_CHECK").contains(g.operation())){
            card(h,20,Material.LIME_DYE,g.operation().equals("FIELD_NODE_VISIT")?"现场登记":"现场核验",x->{
                if(!data().healthy()||!data().open(ch)||!data().goalOpen(ch,g.id())){chapter(x,ch);return;}
                nativeCommand(x,"wq "+(g.operation().equals("FIELD_NODE_VISIT")?"report":"verify")+" "+g.id());
            },"必须在真实地点满足原生条件。");
        }
        if(active&&ch==8&&g.id().equals("c8_boat_route_run")){
            plugin.nextC8Checkpoint(p).ifPresent(point->card(h,21,Material.COMPASS,"导航至下一航线检查点",x->plugin.nextC8Checkpoint(x).ifPresentOrElse(q->q.navigate(x),()->goal(x,ch,g)),point.text(),"只设置指南针，不传送"));
        }
        if(active&&g.operation().equals("TEAM_PRODUCTION_ORDER")){
            card(h,20,Material.CRAFTING_TABLE,"现场登记生产订单",x->nativeCommand(x,"wq team"),"需真实设施和开放订单");
            if(ch==5||ch==6){
                card(h,21,Material.OAK_DOOR,"释放生产代表",x->nativeCommand(x,"wq team release"),"清空材料与产物、机器空闲后释放；5秒后下一位可登记");
                card(h,23,Material.REDSTONE_LAMP,"登记个人工业工坊",x->nativeCommand(x,"wq industry register"),"当前生产代表可同步核验个人首次通电和真实加工");
            }
        }
        if(active){
            card(h,22,Material.BOOK,"现场与原生操作说明",x->nativeCommand(x,"wq next"),"核验、登记、NPC位置和详细任务条件");
        }
        if(d.open(ch)||d.done(ch)){
            int j=0;var contributors=d.contributors(ch).orElseThrow();for(var r:d.ranks(ch)){
                var v=contributors.get(r.id());
                var l=v.lines().stream().filter(z->z.goalId().equals(g.id())&&z.credited()>0).findFirst().orElse(null);
                if(l==null)continue;if(j>=18)break;
                card(h,27+j++,Material.PAPER,r.name(),null,(l.shared()?"有效共享权重 ":"有效数量 ")+l.credited()+"/"+l.denominator(),score(l.score())+"分");
            }
        }
        if(active){
            String key="world:"+ch+":"+g.id();boolean selected=key.equals(p.getPersistentDataContainer().get(trackKey,org.bukkit.persistence.PersistentDataType.STRING));
            card(h,49,Material.COMPASS,selected?"取消固定":"固定此世界目标",x->{
                if(selected)x.getPersistentDataContainer().remove(trackKey);else if(data().open(ch)&&data().goalOpen(ch,g.id()))x.getPersistentDataContainer().set(trackKey,org.bukkit.persistence.PersistentDataType.STRING,key);
                x.saveData();goal(x,ch,g);
            });
        }
        card(h,45,Material.ARROW,"返回章节",x->chapter(x,ch));homeAt(h,53);display(p,h);
    }
    private void homeAt(View h,int slot){card(h,slot,Material.BOOK,"返回首页",p->nativeCommand(p,"menu"));}
    private void confirmDonation(Player p,int ch,P3PublicStatusWriter.Goal g,int quantity){
        View h=new View(p,"确认提交材料");
        card(h,13,icon(g.operation(),g.material()),g.title(),null,"最多 "+quantity+" 个","以实际可扣除原版物资及剩余需求为准");
        card(h,21,Material.LIME_DYE,"确认提交",x->{
            var d=data();if(!d.open(ch)||!d.goalOpen(ch,g.id())){chapter(x,ch);return;}
            String alias=donateAlias(ch,g.id());
            if(alias==null||!alias.matches("[A-Za-z0-9_-]{1,128}")){x.sendMessage("§e无法确定交付入口，请使用 /wq next。");return;}
            nativeCommand(x,"wq donate "+alias+" "+quantity);
        });card(h,23,Material.RED_DYE,"取消",x->goal(x,ch,g));display(p,h);
    }
    private void ranking(Player p,int ch,int offset){
        var d=data();if(ch<1||ch>16){all(p);return;}if(!d.open(ch)&&!d.done(ch)){chapter(p,ch);return;}
        View h=new View(p,"第"+ch+"章 · 贡献榜");
        var ranks=d.ranks(ch);var mine=d.personal(ch,p.getUniqueId()).orElse(null);
        card(h,4,Material.GOLD_INGOT,d.done(ch)?"已结算贡献":"实时预估贡献",null,mine==null?"本人尚无有效贡献":"本人 "+score(mine.score())+"分 · "+tier(ch,mine.score()),mine==null?"":gap(ch,mine.score()),d.done(ch)?"历史分数固定":"共享目标可能随贡献变化");
        int start=Math.min(Math.max(0,offset),Math.max(0,(ranks.size()-1)/GRID.length))*GRID.length;
        for(int i=start;i<Math.min(ranks.size(),start+GRID.length);i++){
            var r=ranks.get(i);card(h,GRID[i-start],r.id().equals(p.getUniqueId())?Material.GOLD_INGOT:Material.PAPER,
                (i+1)+". "+r.name(),x->contributor(x,ch,r.id(),offset),score(r.score())+"分 · "+tier(ch,r.score()),"点击查看目标贡献");
        }
        card(h,45,Material.ARROW,"返回章节",x->chapter(x,ch));if(start>0)card(h,46,Material.ARROW,"上一页",x->ranking(x,ch,offset-1));
        card(h,49,Material.PAPER,"刷新",x->ranking(x,ch,offset));if(start+GRID.length<ranks.size())card(h,52,Material.ARROW,"下一页",x->ranking(x,ch,offset+1));
        homeAt(h,53);display(p,h);
    }
    private void contributor(Player p,int ch,UUID id,int offset){
        var d=data();var v=d.contributors(ch).orElseThrow().get(id);if(v==null){ranking(p,ch,offset);return;}
        View h=new View(p,"贡献明细 · "+d.displayName(id));int j=0;
        for(var l:v.lines())if(l.credited()>0&&j<GRID.length){
            var goal=d.chapter(ch).goals().stream().filter(g->g.id().equals(l.goalId())).findFirst().orElse(null);
            if(goal==null)continue;card(h,GRID[j++],icon(goal.operation(),goal.material()),goal.title(),null,"有效 "+l.credited()+"/"+l.denominator(),score(l.score())+"分");
        }
        card(h,4,Material.GOLD_INGOT,score(v.score())+"分",null,v.settled()?"已结算":"预估");
        card(h,45,Material.ARROW,"返回贡献榜",x->ranking(x,ch,offset));display(p,h);
    }
    private void era(Player p,int era,int offset){
        var d=data();View h=new View(p,"时代 "+era+" · 贡献");
        var ranks=d.eraRanks(era);boolean settled=d.eraSettled(era);
        card(h,4,Material.NETHER_STAR,settled?"已结算":"时代累计预估",null,"至少一章达到10分才具备时代排名资格","前三名坐标券 3 / 1 / 1；前两名时代限定坐骑");
        int start=Math.min(Math.max(offset,0),Math.max(0,(ranks.size()-1)/GRID.length))*GRID.length;
        for(int i=start;i<Math.min(ranks.size(),start+GRID.length);i++){
            var r=ranks.get(i);card(h,GRID[i-start],r.qualified()>0?Material.GOLD_INGOT:Material.PAPER,
                (r.qualified()>0?(i+1)+". ":"未达资格 · ")+r.name(),null,score(r.score())+"分","贡献章节："+r.active(),"达标章节："+r.qualified());
        }
        card(h,45,Material.ARROW,"全部章节",this::all);
        if(era>1)card(h,46,Material.ARROW,"上一时代",x->era(x,era-1,0));
        if(era<4)card(h,47,Material.ARROW,"下一时代",x->era(x,era+1,0));
        if(start>0)card(h,48,Material.ARROW,"上一页",x->era(x,era,offset-1));
        if(start+GRID.length<ranks.size())card(h,50,Material.ARROW,"下一页",x->era(x,era,offset+1));
        card(h,52,Material.BOOK,"纪念碑",x->nativeCommand(x,"wq history "+era));homeAt(h,53);display(p,h);
    }
    private void rewards(Player p,int ch){
        var d=data();if(ch<1||ch>16){all(p);return;}
        if(plugin.dashboardP4Chapter(ch).isPresent()){p4RewardPreview(p,ch,"main");return;}
        View h=new View(p,"第"+ch+"章 · 奖励预览");
        var rules=d.rules(ch).orElse(null);
        if(rules==null)card(h,13,Material.BARRIER,"本章尚未开放",null,"开放后以实际冻结的奖池为准；未来奖励详见网页");
        else{
            rich(h,0,Material.CHEST,"共享池 · 按贡献分配",null,HandbookRewardView.items(rules.effectiveSharedPool()));
            if(rules.rewardOverlay()!=null)rich(h,4,Material.GOLD_INGOT,"10分以上个人保底",null,HandbookRewardView.items(rules.rewardOverlay().personalFloor()));
            if(rules.contentBinding()!=null){
                var spec=TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8()).orElse(null);
                var attached=TypedChapterRewardModels.parseAttachedEntitlements(rules.rewardPayloadUtf8());
                var attachedLines=new ArrayList<Component>();
                for(var tier:List.of(TypedChapterRewardModels.TierQualification.TIER_10,TypedChapterRewardModels.TierQualification.TIER_35)){
                    attachedLines.add(Component.text(tier==TypedChapterRewardModels.TierQualification.TIER_10?"10分档":"35分档"));
                    attached.forTier(tier).forEach((k,n)->attachedLines.add(Component.text(k.displayNameZh()+" ×"+n)));
                }
                rich(h,8,Material.PAPER,"档位附赠 · 不占任选",null,attachedLines);
                if(spec!=null){
                    for(var tier:List.of(TypedChapterRewardModels.TierQualification.TIER_10,TypedChapterRewardModels.TierQualification.TIER_35)){
                        int slot=tier==TypedChapterRewardModels.TierQualification.TIER_10?10:28;
                        for(var o:spec.optionsForTier(tier)){
                            List<Component> info;
                            if(o.techBox()!=null){var list=new ArrayList<Component>();list.add(Component.text("按个人研究资格发放，科技盲盒保底："));list.addAll(HandbookRewardView.items(o.techBox().fallbackVanilla()));info=list;}
                            else{var payload=TypedChapterRewardModels.classifyRewardMap(o.rewards());var list=new ArrayList<>(HandbookRewardView.items(payload.vanillaMaterials()));payload.accountEntitlements().forEach((k,n)->list.add(Component.text(k.displayNameZh()+" ×"+n)));
                                if(payload.hasDisplayMementos()||payload.hasUnresolvedStubs())list.add(NativeTypedRewardService.formatClassifiedPayload(payload));info=list;}
                            rich(h,slot++,Material.CHEST,(tier==TypedChapterRewardModels.TierQualification.TIER_10?"10分档 · ":"35分档 · ")+NativeTypedRewardService.choiceDisplayNameZh(o.choiceId()),null,info);
                        }
                    }
                    card(h,22,Material.NETHER_STAR,"章节纪念物与限定坐骑",null,concat(spec.guaranteedMementoLabel(),d.mountRewardSummary(ch)));
                }
            }
        }
        d.optionalBounty(ch).ifPresent(b->{var list=new ArrayList<Component>(HandbookRewardView.items(b.items()));list.add(Component.text("航线券 ×"+b.routeCoupons()));list.add(Component.text(b.teamGoal().isEmpty()?"每个有效单位":"全队固定池，按有效击杀权重分配"));rich(h,40,Material.CHEST,"额外悬赏 · "+b.title(),null,list);});
        card(h,45,Material.ARROW,"返回章节",x->chapter(x,ch));card(h,49,Material.BOOK,"完整奖励说明",x->{x.closeInventory();d.showChapterRewards(x,ch);});
        card(h,53,Material.CHEST,"个人奖励领取",x->nativeCommand(x,"menu rewards"));display(p,h);
    }
    private static Map<String,Integer> p4Map(com.google.gson.JsonObject obj,String key){
        TreeMap<String,Integer> map=new TreeMap<>();
        if(obj.has(key)&&obj.get(key).isJsonObject())obj.getAsJsonObject(key).entrySet().forEach(e->map.put(e.getKey(),e.getValue().getAsInt()));
        return map;
    }
    private List<Component> p4Info(int ch,com.google.gson.JsonObject obj){
        var growth=p4Map(obj,"guaranteedGrowth");Integer xp=growth.remove("EXPERIENCE_BOTTLE");
        if(xp!=null)growth.put(obj.get("experiencePerBottle").getAsInt()==42?"P4_XP_REFINED":"P4_XP_RESEARCH",xp);
        var lines=new ArrayList<Component>();lines.add(Component.text("自动成长"));lines.add(plugin.dashboardP4Goods(ch,growth,Set.of(),Map.of()));
        lines.add(Component.text("独立展示"));lines.add(plugin.dashboardP4Goods(ch,p4Map(obj,"independentDisplay"),Set.of(),Map.of()));
        if(obj.has("existingMementoGuard"))lines.add(plugin.dashboardP4Goods(ch,p4Map(obj,"existingMementoGuard"),Set.of(),Map.of()));
        if(obj.has("attachedVouchers"))lines.add(plugin.dashboardP4Goods(ch,Map.of(),Set.of(),p4Map(obj,"attachedVouchers")));
        return lines;
    }
    private void p4RewardPreview(Player p,int ch,String mode){
        var maybe=plugin.dashboardP4Chapter(ch);if(maybe.isEmpty()){rewards(p,ch);return;}
        var o=com.google.gson.JsonParser.parseString(maybe.get()).getAsJsonObject();
        var h=new View(p,"第"+ch+"章 · "+(mode.equals("main")?"新版奖励":mode.equals("rank")?"排名奖励":mode.startsWith("r")?"名次详情":mode+"档详情"));
        if(mode.equals("main")){
            if(!data().open(ch)&&!data().done(ch))card(h,13,Material.CLOCK,"尚未开放 · 奖励预览",null,"开放时锁定正式版本；不是已取得的领取资格");
            if(ch>=4&&ch<=6)card(h,31,Material.REDSTONE_LAMP,"前置工业启动补给",x->nativeCommand(x,"menu tech"),"先领工程师委托vol22及独立工业里程碑","不要求完成世界本章，不绕过研究");
            rich(h,0,Material.CHEST,"全队共享池",null,List.of(plugin.dashboardP4Goods(ch,p4Map(o,"shared"),Set.of(),Map.of())));
            var th=plugin.dashboardP4Threshold(ch).orElse(new io.wasteland.progression.season.P4WorldRewardPolicy.Threshold(10,20,30));
            rich(h,4,Material.GOLD_INGOT,"有效参与基础包",null,List.of(plugin.dashboardP4Goods(ch,p4Map(o,"existingFloor"),Set.of(),Map.of()),Component.text("≥5分；当前预估档位："+th.low()+"/"+th.mid()+"/"+th.high()+"（结算冻结）")));
            rich(h,8,Material.BREAD,"普通推进包",null,List.of(plugin.dashboardP4Goods(ch,p4Map(o,"ordinaryIfAbsent"),Set.of(),Map.of())));
            card(h,20,Material.EMERALD,"排名成长与任选",x->p4RewardPreview(x,ch,"rank"),"每位有效贡献者有一份独立任选");
            for(int t:List.of(10,20,30)){
                int slot=t==10?22:t==20?24:26;
                var td=o.getAsJsonObject("tierCombined").getAsJsonObject(""+t);
                rich(h,slot,Material.CHEST,t+"档 · 成长及实用任选",x->p4RewardPreview(x,ch,""+t),p4Info(ch,td));
            }
            var display=new ArrayList<String>(data().mountRewardSummary(ch));display.addAll(plugin.dashboardP4Display(ch));
            card(h,40,Material.NETHER_STAR,"纪念、称号、宠物及普通坐骑",null,concat(o.get("legacyMemento").getAsString(),display));
        } else if(mode.equals("rank")){
            var ranks=o.getAsJsonObject("rankCombined");
            for(int r=1;r<=10;r++){final int i=r;rich(h,GRID[r-1],Material.CHEST,"第"+r+"名",x->p4RewardPreview(x,ch,"r"+i),p4Info(ch,ranks.getAsJsonObject(""+r)));}
        }else{
            boolean rank=mode.startsWith("r");
            var sel=rank?o.getAsJsonObject("rankCombined").getAsJsonObject(mode.substring(1)):o.getAsJsonObject("tierCombined").getAsJsonObject(mode);
            rich(h,4,Material.GOLD_INGOT,"独立必得奖励",null,p4Info(ch,sel));
            int j=0;for(var el:sel.getAsJsonArray(rank?"chooseOne":"chooseOnePractical")){
                var opt=el.getAsJsonObject();Set<String> sf=new HashSet<>();if(opt.has("nativeSF"))for(var x:opt.getAsJsonArray("nativeSF"))sf.add(x.getAsString());
                List<Component> info=new ArrayList<>();info.add(plugin.dashboardP4Goods(ch,p4Map(opt,"items"),sf,Map.of()));
                if(!sf.isEmpty())info.add(Component.text("需已解锁原生科技研究"));
                if(opt.has("techBoxPreserved")&&opt.get("techBoxPreserved").getAsBoolean())info.add(Component.text("原生研究感知盲盒和保底继续生效"));
                rich(h,GRID[j++],Material.CHEST,opt.get("name").getAsString(),null,info);
            }
        }
        card(h,45,Material.ARROW,"返回",x->{if(mode.equals("main"))chapter(x,ch);else p4RewardPreview(x,ch,mode.startsWith("r")&&!mode.equals("rank")?"rank":"main");});
        card(h,53,Material.CHEST,"领取本人奖励",x->nativeCommand(x,"menu rewards"));
        display(p,h);
    }

    private static String[] concat(String first,List<String> values){var out=new ArrayList<String>();if(first!=null&&!first.isBlank())out.add(first);out.addAll(values);return out.toArray(String[]::new);}
    private static void rich(View h,int slot,Material m,String label,Consumer<Player> action,List<Component> lore){
        ItemStack i=new ItemStack(m);var meta=i.getItemMeta();meta.displayName(text(label,NamedTextColor.GOLD));
        meta.lore(lore.stream().map(v->v.decoration(TextDecoration.ITALIC,false)).toList());i.setItemMeta(meta);h.inv.setItem(slot,i);
        if(action!=null)h.actions.put(slot,action);
    }
    private NativeQuestViews.Card questCard(Player p,String id){
        var v=plugin.personalQuestView(p);return java.util.stream.Stream.of(v.active(),v.story(),v.today()).flatMap(List::stream)
            .filter(c->c.quest().getId().equals(id)).findFirst().orElse(null);
    }
    private static String questBack(String id){return NativeDailyCouponService.isDaily(id)?"menu today":"menu tasks";}
    void quest(Player p,String id){quest(p,id,x->nativeCommand(x,questBack(id)));}
    void quest(Player p,String id,Consumer<Player> back){
        var q=questCard(p,id);if(q==null){back.accept(p);return;}
        View h=new View(p,q.quest().getName());
        String desc=org.bukkit.ChatColor.stripColor(q.quest().getDescription());
        card(h,4,Material.WRITABLE_BOOK,q.quest().getName(),null,q.status(),desc,q.hint());
        var detail=new ArrayList<Component>();detail.add(Component.text("经验 "+q.quest().getRewards().getExp()+" 点"));
        for(var obj:q.quest().getRewards().getItems())if(obj instanceof ItemStack item&&item.getAmount()>0)detail.add(Component.translatable(item.getType().translationKey()).append(Component.text(" ×"+item.getAmount())));
        if(NativeDailyCouponService.isDaily(id))detail.add(Component.text(NativeDailyCouponService.grantLabel()));
        rich(h,13,Material.CHEST,"任务奖励",null,detail);
        if(q.state()==NativeQuestViews.State.ACTIVE){
            var progress=plugin.dashboardQuestProgress(p,id);int j=0;
            for(Component line:progress)if(j<18){
                ItemStack objective=new ItemStack(Material.PAPER);
                var meta=objective.getItemMeta();
                meta.displayName(line.color(NamedTextColor.GOLD).decoration(TextDecoration.ITALIC,false));
                objective.setItemMeta(meta);h.inv.setItem(18+j++,objective);
            }
            card(h,40,Material.COMPASS,"完整原生目标与地点",x->{x.closeInventory();plugin.dashboardQuestObjectives(x,id);});
            var locations=TaskPlaces.personal(plugin,p,id);
            if(!locations.isEmpty()){var place=locations.getFirst();
                card(h,38,Material.COMPASS,"导航至公开目标",x->{if(!plugin.inResourceWorld(x)&&TaskPlaces.personal(plugin,x,id).contains(place))place.navigate(x);else quest(x,id,back);},place.text(),"普通指南针红针指向目标，不传送。");}

        }
        if(q.state()==NativeQuestViews.State.AVAILABLE&&q.quest() instanceof me.pikamug.quests.quests.BukkitQuest b){
            if(plugin.inResourceWorld(p))card(h,37,Material.PAPER,"请返回主世界接取",null,b.getNpcStart()!=null?"NPC："+Objects.toString(b.getNpcStartName(),"任务指定NPC"):"按原有领取条件接取");
            else if(b.getNpcStart()==null&&b.getBlockStart()==null)
                card(h,37,Material.LIME_DYE,"接取任务",x->{
                    var fresh=questCard(x,id);if(fresh==null||fresh.state()!=NativeQuestViews.State.AVAILABLE){quest(x,id,back);return;}
                    nativeCommand(x,"quests take "+fresh.quest().getName());
                },"遵守原生前置条件和每日限制");
            else card(h,37,Material.NAME_TAG,"领取地点",null,b.getNpcStart()!=null?"NPC："+Objects.toString(b.getNpcStartName(),"任务指定NPC"):"请前往该任务指定地点");
        }
        if(!plugin.inResourceWorld(p)&&(q.state()==NativeQuestViews.State.AVAILABLE||q.state()==NativeQuestViews.State.ACTIVE))card(h,42,Material.COMPASS,id.equals(p.getPersistentDataContainer().get(trackKey,org.bukkit.persistence.PersistentDataType.STRING))?"取消固定任务":"固定任务",x->nativeCommand(x,id.equals(x.getPersistentDataContainer().get(trackKey,org.bukkit.persistence.PersistentDataType.STRING))?"menu track off":"menu track "+id),"固定在首页；再次登录仍保留");
        card(h,45,Material.ARROW,"返回任务列表",back);card(h,49,Material.PAPER,"刷新",x->quest(x,id,back));homeAt(h,53);
        display(p,h);
    }
    void bossChallenge(Player p){
        var v=plugin.dashboardBoss(p).orElse(null);if(v==null){nativeCommand(p,"menu events");return;}
        View h=new View(p,v.title());card(h,4,Material.IRON_SWORD,v.title(),null,v.state(),v.objective(),"每周一/五0点换窗口，最多一次成功");
        card(h,10,Material.COMPASS,"前往工坊",x->{x.closeInventory();if(!plugin.inResourceWorld(x)&&plugin.dashboardBoss(x).isPresent())new TaskPlaces.Place("西部复兴工坊",plugin.getConfig().getString("world","wasteland"),-52.5,76,34.5).navigate(x);},v.location(),"点击设置普通指南针方向");
        card(h,13,Material.CHEST,"完成奖励",null,v.reward(),"领取地点：联络员附近 · 完成后7天内");
        card(h,16,Material.REDSTONE,"挑战规则",null,"最多4人、20秒报名、战斗6分钟","监工约65%HP进入防守，优先处理两护卫；约25%HP有5秒破绽","失败15分钟冷却，失败不发战利品");
        if(!plugin.inResourceWorld(p)&&v.start())card(h,20,Material.LIME_DYE,"开始报名",x->nativeCommand(x,"wq activities boss start"));
        if(!plugin.inResourceWorld(p)&&v.join())card(h,21,Material.LIME_DYE,"加入报名",x->nativeCommand(x,"wq activities boss join"));
        if(!plugin.inResourceWorld(p)&&v.repair())card(h,23,Material.CHEST,"回收战利品",x->nativeCommand(x,"wq activities boss recover"),"击退全部敌人后由实际战斗贡献者现场确认");
        if(v.leave())card(h,24,Material.BARRIER,"退出挑战",x->nativeCommand(x,"wq activities boss leave"));
        card(h,40,Material.CHEST,"活动奖励",x->nativeCommand(x,"menu rewards"),"完成后在联络员附近领取");
        card(h,45,Material.ARROW,"返回活动",x->nativeCommand(x,"menu events"));card(h,49,Material.PAPER,"刷新",this::bossChallenge);homeAt(h,53);display(p,h);
    }
    void workshopDefense(Player p){
        var v=plugin.dashboardWorkshopDefense(p).orElse(null);if(v==null){nativeCommand(p,"menu events");return;}
        View h=new View(p,v.title());
        card(h,4,Material.SHIELD,v.title(),null,v.state(),v.objective(),"独立限时活动 · 非主线站防");
        card(h,10,Material.COMPASS,"前往工坊",x->{x.closeInventory();if(!plugin.inResourceWorld(x)&&plugin.dashboardWorkshopDefense(x).isPresent())new TaskPlaces.Place("西部复兴工坊",plugin.getConfig().getString("world","wasteland"),-52.5,76,34.5).navigate(x);},v.location(),"点击设置普通指南针方向");
        card(h,13,Material.CHEST,"完成奖励",null,v.reward(),"领取地点：联络员附近 · 7天内");
        card(h,16,Material.REDSTONE,"守备规则",null,"最多4人、两波、总4分钟","核心初始3耐久，破坏者蓄力攻击","一次连续3秒紧急维修；真实维修从同一1000贡献分中分配50");
        if(v.start())card(h,20,Material.LIME_DYE,"开始报名",x->nativeCommand(x,"wq activities defense start"));
        if(v.join())card(h,21,Material.LIME_DYE,"加入报名",x->nativeCommand(x,"wq activities defense join"));
        if(v.repair())card(h,23,Material.IRON_INGOT,"紧急维修",x->nativeCommand(x,"wq activities defense repair"),"在核心范围连续3秒，受伤或离场中断");
        if(v.leave())card(h,24,Material.BARRIER,"退出守备",x->nativeCommand(x,"wq activities defense leave"));
        card(h,40,Material.CHEST,"活动奖励",x->nativeCommand(x,"menu rewards"),"完成后在联络员附近领取");
        card(h,45,Material.ARROW,"返回活动",x->nativeCommand(x,"menu events"));card(h,49,Material.PAPER,"刷新",this::workshopDefense);homeAt(h,53);display(p,h);
    }
    void activity(Player p,String id){
        var opt=plugin.dashboardActivity(p,id);if(opt.isEmpty()){nativeCommand(p,"menu events");return;}var a=opt.get();
        View h=new View(p,a.title());card(h,4,Material.CLOCK,a.title(),null,ActionDashboard.activityCategory(a)+" · "+ActionDashboard.activityStatus(a),ActionDashboard.activityClock(a,System.currentTimeMillis()),"领奖截止 "+NativeQuestViews.at(a.end()+ExpansionLedger.GRACE),ActionDashboard.activityPersonalHint(a));
        card(h,13,Material.CHEST,"奖励",null,a.rewardDisplay());
        if(a.open()&&!a.complete())card(h,11,Material.PAPER,"现在做什么",null,ActionDashboard.activityNext(a),"有效贡献按实际目标结算；领取资格见上方");
        String pin=ActivityTracking.PREFIX+id;
        boolean selected=pin.equals(p.getPersistentDataContainer().get(trackKey,org.bukkit.persistence.PersistentDataType.STRING));
        if(!plugin.inResourceWorld(p)&&(a.open()||selected))card(h,8,Material.COMPASS,selected?"取消活动追踪":"追踪本活动",x->{
            var current=plugin.dashboardActivity(x,id).orElse(null);
            if(pin.equals(x.getPersistentDataContainer().get(trackKey,org.bukkit.persistence.PersistentDataType.STRING)))x.getPersistentDataContainer().remove(trackKey);
            else if(current!=null&&current.open()&&!current.complete())x.getPersistentDataContainer().set(trackKey,org.bukkit.persistence.PersistentDataType.STRING,pin);
            else {x.sendMessage("§e活动已结束或暂停。");activity(x,id);return;}
            x.saveData();activity(x,id);
        },"首页显示下一步与剩余时间",a.goals().stream().anyMatch(g->Set.of("action","combat").contains(g.type()))?"现场行动每一步都需主动确认":a.category().equals("incident")?"普通调查点到场自动登记，最终交接仍需点击":"替换当前固定任务，不影响任务进度");
        if(a.open()&&!a.navigationHint().isBlank()){
            var places=TaskPlaces.activity(plugin,a);var place=places.isEmpty()?null:places.getFirst();
            card(h,15,Material.COMPASS,"前往目标",place==null?null:x->{var fresh=plugin.dashboardActivity(x,id);if(!plugin.inResourceWorld(x)&&fresh.isPresent()&&TaskPlaces.activity(plugin,fresh.get()).contains(place))place.navigate(x);else activity(x,id);},a.navigationHint(),place==null?"方向仅供指引，不会传送":place.text(),place==null?"":"点击设置普通指南针方向");
        }
        int j=0;for(var g:a.goals())if(j<18){
            var prepared=PreparedScenePolicy.of(a);
            boolean active=prepared!=null?prepared.actionable(a,g):a.open()&&!a.complete()&&!g.done()&&(!WirelessRescuePolicy.isView(a)||g.id().equals(WirelessRescuePolicy.SIGNAL)||g.id().equals(WirelessRescuePolicy.COMBAT)&&a.goals().get(0).done()||g.id().equals(WirelessRescuePolicy.EVAC)&&a.goals().stream().filter(x->!x.id().equals(WirelessRescuePolicy.EVAC)).allMatch(Expansion.GoalView::done));
            Consumer<Player> action=null;
            if(!plugin.inResourceWorld(p)&&ActionDashboard.activityDonateActionable(a,g))action=x->activityDonation(x,id,g);
            else if(!plugin.inResourceWorld(p)&&active&&Set.of("visit","research","action","combat").contains(g.type()))action=x->nativeCommand(x,"wq activities report "+id+" "+g.id());
            card(h,18+j++,g.done()?Material.LIME_DYE:g.type().equals("npc")?Material.NAME_TAG:Set.of("kill","combat").contains(g.type())?Material.IRON_SWORD:Material.PAPER,g.label(),action,g.count()+"/"+g.target(),ActionDashboard.activityGoalHint(a,g),action==null?"":g.type().equals("visit")?"点击登记（需实际到场）":"点击操作，遵守现场条件");
        }
        if(!plugin.inResourceWorld(p)&&a.claimable())card(h,40,Material.CHEST,a.complete()?"领取本活动奖励":"领取未完成补偿",x->nativeCommand(x,"wq activities claim "+id),"返回联络员附近领取；原生条件实时核验");
        card(h,45,Material.ARROW,"返回活动",x->nativeCommand(x,"menu events"));card(h,49,Material.PAPER,"刷新",x->activity(x,id));homeAt(h,53);display(p,h);
    }
    private void activityDonation(Player p,String id,Expansion.GoalView goal){
        var fresh=plugin.dashboardActivity(p,id).orElse(null);
        var current=fresh==null?null:fresh.goals().stream().filter(g->g.id().equals(goal.id())).findFirst().orElse(null);
        if(current==null||!ActionDashboard.activityDonateActionable(fresh,current)){activity(p,id);return;}
        View h=new View(p,"活动提交");int left=current.target()-current.count();
        card(h,4,Material.CHEST,current.label(),null,"剩余 "+left,!PreparedScenePolicy.localDonation(fresh).isBlank()?ActivityTracking.visitLabel(PreparedScenePolicy.localDonation(fresh))+"8格内提交，按实际背包及剩余需求":"到联络员附近提交，按实际背包及剩余需求");
        String goalId=current.id();int j=0;for(int n:new int[]{1,4,16,64})if(n<left)card(h,11+j++,Material.CHEST,"确认提交最多 "+n,x->nativeCommand(x,"wq activities donate "+id+" "+goalId+" "+n));
        if(left>0)card(h,22,Material.CHEST,"确认提交剩余需求",x->nativeCommand(x,"wq activities donate "+id+" "+goalId+" "+left));
        card(h,45,Material.ARROW,"取消",x->activity(x,id));display(p,h);
    }
    private static String status(io.wasteland.progression.season.SeasonModels.ReceiptStatus s){return switch(s){case AVAILABLE->"可领取";case DONE->"已领取";case IN_FLIGHT->"待核对";case EMPTY->"无奖励";};}
    static boolean directReceipt(HandbookRewardView.Row r){
        if(r.status()!=io.wasteland.progression.season.SeasonModels.ReceiptStatus.AVAILABLE||r.available()<1||r.options().size()!=1)return false;
        var option=r.options().getFirst();
        if(!Set.of("领取","领取成长、展示及附带权益").contains(option.name()))return false;
        String cmd=option.command();
        return cmd.matches("wq claim [A-Za-z0-9_:-]+")||cmd.matches("wq activities claim [A-Za-z0-9_:-]+")||cmd.matches("wq region claim [A-Za-z0-9_:-]+ [A-Za-z0-9_:-]+")||cmd.equals("wq loot");
    }
    private void rewardCenter(Player p,boolean history,int offset){
        var all=plugin.dashboardRewards(p);var rows=all.stream().filter(r->history||r.status()!=io.wasteland.progression.season.SeasonModels.ReceiptStatus.DONE).sorted(Comparator.comparingInt(r->directReceipt(r)?0:r.available()>0?1:2)).toList();
        View h=new View(p,history?"奖励中心 · 记录":"奖励中心 · 待领取");
        int count=all.stream().mapToInt(HandbookRewardView.Row::available).sum();
        card(h,4,Material.CHEST,count+" 份可领取",null,"包含章节、历史补偿、活动、区域和战利品","待核对的奖励不会自动发放");
        int start=Math.min(Math.max(0,offset),Math.max(0,(rows.size()-1)/GRID.length))*GRID.length;
        for(int i=start;i<Math.min(rows.size(),start+GRID.length);i++){
            var r=rows.get(i);var detail=new ArrayList<Component>();detail.add(Component.text(r.source()+" · "+status(r.status())));detail.addAll(r.detail());
            boolean direct=directReceipt(r);
            if(direct)detail.add(Component.text("点击直接领取此份固定奖励",NamedTextColor.GREEN));
            else if(r.available()>0)detail.add(Component.text("点击查看详情与领取选项",NamedTextColor.AQUA));
            rich(h,GRID[i-start],r.available()>0?Material.CHEST:r.status()==io.wasteland.progression.season.SeasonModels.ReceiptStatus.IN_FLIGHT?Material.CLOCK:Material.GRAY_DYE,(direct?"领取 · ":"")+r.title(),
                x->{if(direct)redeemReward(x,r.key(),r.options().getFirst().command(),history,offset,true);else rewardDetail(x,r.key(),history,offset);},detail);
        }
        home(h);card(h,46,Material.BOOK,history?"仅查看待领":"查看全部记录",x->rewardCenter(x,!history,0));
        if(start>0)card(h,47,Material.ARROW,"上一页",x->rewardCenter(x,history,offset-1));if(start+GRID.length<rows.size())card(h,51,Material.ARROW,"下一页",x->rewardCenter(x,history,offset+1));
        card(h,49,Material.PAPER,"刷新",x->rewardCenter(x,history,offset));card(h,53,Material.BOOK,"原生详细记录",x->nativeCommand(x,"wq rewards"));display(p,h);
    }
    private void rewardDetail(Player p,String key,boolean history,int offset){
        var r=plugin.dashboardRewards(p).stream().filter(x->x.key().equals(key)).findFirst().orElse(null);
        if(r==null){rewardCenter(p,history,offset);return;}
        View h=new View(p,r.title());rich(h,4,Material.CHEST,r.title()+" · "+status(r.status()),null,r.detail());
        int j=0;for(var opt:r.options()){
            if(j>=GRID.length)break;
            rich(h,GRID[j++],Material.CHEST,opt.name(),x->confirmReward(x,key,opt.command(),history,offset),opt.detail());
        }
        card(h,45,Material.ARROW,"返回奖励中心",x->rewardCenter(x,history,offset));card(h,49,Material.BOOK,"原生完整详情与资格",x->nativeCommand(x,"wq rewards"));display(p,h);
    }
    private void confirmReward(Player p,String key,String command,boolean history,int offset){
        var r=plugin.dashboardRewards(p).stream().filter(x->x.key().equals(key)).findFirst().orElse(null);
        var option=r==null?null:r.options().stream().filter(o->o.command().equals(command)).findFirst().orElse(null);
        if(option==null){rewardCenter(p,history,offset);return;}
        View h=new View(p,"确认领取");
        rich(h,13,Material.CHEST,option.name(),null,option.detail());
        card(h,21,Material.LIME_DYE,"确认领取",x->{
            redeemReward(x,key,command,history,offset,false);
        },"选奖一经领取不可更改；实际资格由原生奖励服务核验");
        card(h,23,Material.RED_DYE,"取消",x->rewardDetail(x,key,history,offset));display(p,h);
    }
    private void redeemReward(Player p,String key,String command,boolean history,int offset,boolean fixedOnly){
        var fresh=plugin.dashboardRewards(p).stream().filter(row->row.key().equals(key)&&row.options().stream().anyMatch(o->o.command().equals(command))).findFirst();
        if(fresh.isEmpty()||(fixedOnly&&!directReceipt(fresh.get()))){rewardCenter(p,history,offset);return;}
        nativeCommand(p,command);
        Bukkit.getScheduler().runTaskLater(plugin,()->{if(allowed(p)&&p.getOpenInventory().getTopInventory().getType()==InventoryType.CRAFTING)rewardCenter(p,history,offset);},2L);
    }
    private void travel(Player p,int offset){
        View h=new View(p,"出行 · 队友与公共航线");
        var bal=plugin.dashboardBalances(p);var detail=bal.entrySet().stream().<Component>map(e->Component.text(e.getKey().displayNameZh()+" ×"+e.getValue())).toList();
        rich(h,4,Material.PAPER,"账户权益余额",null,detail);
        card(h,0,Material.RED_BED,"返回个人营地",x->nativeCommand(x,"home"),"遵守原有冷却和维度规则");
        feature(h,p,1,Material.OAK_FENCE,"claim_warps");feature(h,p,2,Material.MAP,"claim_public");feature(h,p,6,Material.ENDER_EYE,"claim_unstuck");
        card(h,7,Material.COMPASS,"坐标券",x->nativeCommand(x,"wq travel"),"坐标需要自由输入，成功才扣券");
        card(h,3,Material.IRON_PICKAXE,"资源世界",x->nativeCommand(x,"wq resource"),plugin.resourceWorldStatus(),"联络员或本人营地附近免费进入；地图定期重置");
        card(h,5,Material.COMPASS,"地图定位",x->{x.closeInventory();x.sendMessage(Component.text("按 M 查看地图 · 点击打开队友定位指南").clickEvent(net.kyori.adventure.text.event.ClickEvent.openUrl(MenuPolicy.GUIDE_HOST+"/guide/tools.html#player-locator")));},"同一世界的在线玩家；标准/沉浸版","/xt toggleTracked 切换共享");
        card(h,8,Material.SADDLE,"坐骑厩",x->nativeCommand(x,"ns storage"));
        var peers=Bukkit.getOnlinePlayers().stream().filter(x->!x.getUniqueId().equals(p.getUniqueId())).sorted(Comparator.comparing((Player x)->!x.getWorld().equals(p.getWorld())).thenComparing(Player::getName)).toList();
        var routes=plugin.dashboardRoutes(p);
        int pages=Math.max(1,Math.max((peers.size()+8)/9,(routes.size()+25)/26)),pg=Math.min(Math.max(0,offset),pages-1);
        int ps=pg*9,rs=pg*26;
        for(int i=ps;i<Math.min(ps+9,peers.size());i++){
            Player peer=peers.get(i);UUID target=peer.getUniqueId();boolean same=peer.getWorld().equals(p.getWorld());
            card(h,9+i-ps,same?Material.ENDER_PEARL:Material.GRAY_DYE,"队友 · "+plugin.friendlyPlayerName(target,peer.getName()),same?x->{
                var current=Bukkit.getPlayer(target);if(current!=null&&current.getWorld().equals(x.getWorld()))nativeCommand(x,"tpa "+current.getName());else travel(x,pg);
            }:null,same?"点击发出TPA请求；需对方同意":"不在同一世界 · 不可传送");
        }
        if(peers.isEmpty())card(h,13,Material.PAPER,"暂无其他在线玩家",null);
        card(h,18,Material.MAP,"公共航线",null,"已访问站点；需权益券及安全检查");
        for(int i=rs;i<Math.min(rs+26,routes.size());i++){
            var r=routes.get(i);card(h,19+i-rs,r.ready()?Material.MAP:Material.PAPER,r.labelZh(),x->routeConfirm(x,r.routeId(),pg),r.detailZh(),"点击查看并确认");
        }
        if(routes.isEmpty())card(h,22,Material.PAPER,"暂无可搭乘站点",null,"先亲访登记公开站点");
        home(h);if(pg>0)card(h,46,Material.ARROW,"上一页",x->travel(x,pg-1));if(pg+1<pages)card(h,52,Material.ARROW,"下一页",x->travel(x,pg+1));card(h,49,Material.PAPER,"刷新",x->travel(x,pg));display(p,h);
    }
    private void routeConfirm(Player p,String routeId,int offset){
        var r=plugin.dashboardRoutes(p).stream().filter(v->v.routeId().equals(routeId)).findFirst().orElse(null);
        if(r==null){travel(p,offset);return;}View h=new View(p,"航线确认");
        card(h,13,Material.MAP,r.labelZh(),null,r.detailZh(),plugin.getConfig().getBoolean("instant-route-coupon-enabled",false)?"安全检查后立即传送；成功扣除1张航线券":"10秒前摇；成功扣除1张航线券");
        card(h,21,Material.LIME_DYE,"确认搭乘",x->{
            if(plugin.dashboardRoutes(x).stream().noneMatch(v->v.routeId().equals(routeId))){travel(x,offset);return;}
            nativeCommand(x,"wq travel route "+routeId+" confirm");
        },"实际安全校验仍由原生传送服务执行");
        card(h,23,Material.RED_DYE,"取消",x->travel(x,offset));display(p,h);
    }
    private void feature(View h,Player p,int slot,Material m,String id){feature(h,p,slot,m,id,false);}
    private void feature(View h,Player p,int slot,Material m,String id,boolean confirm){
        var a=HandbookFeatures.entry(id);if(a==null||!HandbookFeatures.access(p,id))return;
        card(h,slot,m,a.title(),x->{if(confirm)claimConfirm(x,id);else HandbookFeatures.run(plugin,x,id);},a.description(),"快捷指令："+HandbookFeatures.hint(id));
    }
    private void claimConfirm(Player p,String id){
        var a=HandbookFeatures.entry(id);if(a==null||!HandbookFeatures.access(p,id))return;
        var loc=p.getLocation();int cx=loc.getBlockX()>>4,cz=loc.getBlockZ()>>4;
        View h=new View(p,"确认认领");card(h,13,Material.MAP,a.title(),null,"中心区块："+cx+", "+cz,a.description());
        card(h,21,Material.LIME_DYE,"确认",x->{var current=x.getLocation();if(!current.getWorld().equals(loc.getWorld())||(current.getBlockX()>>4)!=cx||(current.getBlockZ()>>4)!=cz){x.sendMessage("§e位置已变化，请重新预览。");land(x);return;}HandbookFeatures.run(plugin,x,id);});
        card(h,23,Material.RED_DYE,"取消",this::land);display(p,h);
    }
    private void land(Player p){
        View h=new View(p,"领地与营地");card(h,4,Material.OAK_FENCE,"领地额度",null,plugin.dashboardLand(p).toArray(String[]::new));
        card(h,20,Material.OAK_FENCE,"领地管理",x->nativeCommand(x,"claim menu"),"成员权限、认领、更名和删除","快捷指令：/claim menu");
        feature(h,p,10,Material.GRASS_BLOCK,"claim_here",true);feature(h,p,12,Material.MAP,"claim_radius",true);feature(h,p,14,Material.FILLED_MAP,"claim_map");feature(h,p,16,Material.ENDER_EYE,"claim_unstuck");
        card(h,22,Material.MAP,"脚下领地",x->nativeCommand(x,"claim info"));
        feature(h,p,24,Material.ENDER_PEARL,"claim_warps");feature(h,p,26,Material.COMPASS,"claim_public");feature(h,p,34,Material.NAME_TAG,"claim_setwarp");
        card(h,30,Material.RED_BED,"返回营地",x->nativeCommand(x,"home"));
        card(h,32,Material.CAMPFIRE,"设置营地",x->{View v=new View(x,"确认设置营地");card(v,13,Material.CAMPFIRE,"将当前位置作为营地",null,"本人主世界领地；重设费用按原机制");card(v,21,Material.LIME_DYE,"确认",y->nativeCommand(y,"sethome"));card(v,23,Material.RED_DYE,"取消",this::land);display(x,v);});
        home(h);display(p,h);
    }
    private static String regionDisplayState(HandbookSnapshot.RegionCard r){
        if(r.waitingNextEra())return "调查已完成 · 等待后续时代开放抢修";
        if(r.unverifiedPending())return r.stateLabel()+" · "+r.verificationLabel();
        return r.stateLabel()+(r.paused()?" · 暂缓":"");
    }
    private void regions(Player p){
        View h=new View(p,"区域复兴");var summary=plugin.dashboardRegions(p);int j=0;
        for(var r:summary.regions())if(j<GRID.length){
            if(r.hiddenUndiscovered())card(h,GRID[j++],Material.GRAY_DYE,"未发现区域",null,r.summary());
            else card(h,GRID[j++],Material.MAP,r.title(),x->region(x,r.id()),regionDisplayState(r),r.coordsText(),r.summary(),"可领 "+r.claimableReceipts().size()+" 项");
        }
        home(h);card(h,49,Material.BOOK,"原生区域指引",x->nativeCommand(x,"wq regions"));display(p,h);
    }
    private void region(Player p,String id){
        var r=plugin.dashboardRegions(p).regions().stream().filter(x->x.id().equals(id)&&!x.hiddenUndiscovered()).findFirst().orElse(null);
        if(r==null){regions(p);return;}
        View h=new View(p,r.title());card(h,4,Material.MAP,r.title(),null,regionDisplayState(r),r.summary(),r.coordsText());
        var centers=TaskPlaces.region(id,null);if(!centers.isEmpty()){var center=centers.getFirst();
            card(h,6,Material.COMPASS,"导航至区域",x->{if(!plugin.inResourceWorld(x)&&TaskPlaces.region(id,null).contains(center))center.navigate(x);else region(x,id);},center.text());}
        int j=0;for(var g:r.stageGoals())if(j<21){
            Consumer<Player> action=null;
            if(g.open()&&!g.done()&&!r.paused()){
                if(g.donation())action=x->{View v=new View(x,"区域材料提交");card(v,13,Material.CHEST,g.title(),null,"剩余 "+Math.max(0,g.target()-g.count()));
                    card(v,21,Material.LIME_DYE,"提交最多16",y->nativeCommand(y,"wq region donate "+id+" "+g.key()+" 16"));card(v,23,Material.RED_DYE,"取消",y->region(y,id));display(x,v);};
                else if(!Set.of("kill","harvest","npc").contains(g.kind()))action=x->nativeCommand(x,"wq region report "+id+" "+g.key());
            }
            var places=(!g.done()&&g.open())?TaskPlaces.region(id,g.key()):List.<TaskPlaces.Place>of();
            var lines=new ArrayList<String>();lines.add(g.count()+"/"+g.target());lines.add("本人 "+g.myContribution());
            places.forEach(z->lines.add(z.text()));
            // Right-click navigation and original left-click registration are intentionally separate; no action semantics changed.
            if(!places.isEmpty()){
                var place=places.getFirst();Consumer<Player> original=action;
                action=x->{View v=new View(x,g.title());card(v,4,Material.PAPER,g.title(),null,lines.toArray(String[]::new));
                    int i=9;for(var loc:places){if(i>17)break;card(v,i++,Material.COMPASS,"导航："+loc.label(),y->{if(!plugin.inResourceWorld(y)&&TaskPlaces.region(id,g.key()).contains(loc))loc.navigate(y);else region(y,id);},loc.text());}
                    if(original!=null)card(v,22,Material.LIME_DYE,"现场操作",original);
                    card(v,45,Material.ARROW,"返回区域",y->region(y,id));display(x,v);};
            }
            card(h,GRID[j++],g.done()?Material.LIME_DYE:Material.PAPER,g.title(),action,lines.toArray(String[]::new));
        }
        if(r.dailySupplyAvailableToday())card(h,37,Material.CHEST,"领取今日配给",x->nativeCommand(x,"wq region supply "+id));
        if(r.storyReplayAvailable())card(h,39,Material.BOOK,"回顾区域故事",x->nativeCommand(x,"wq region replay "+id));
        card(h,41,Material.GOLD_INGOT,"区域贡献榜",x->nativeCommand(x,"wq region honors "+id));
        if(!r.claimableReceipts().isEmpty())card(h,43,Material.CHEST,"区域奖励",x->rewardCenter(x,false,0));
        card(h,45,Material.ARROW,"返回区域",this::regions);card(h,49,Material.PAPER,"刷新",x->region(x,id));homeAt(h,53);display(p,h);
    }
    private void collection(Player p){
        View h=new View(p,"我的收藏");card(h,10,Material.NAME_TAG,"称号与粒子",this::titles,"佩戴、隐藏与开关");
        card(h,12,Material.BONE,"宠物",x->nativeCommand(x,"pets"),"原生宠物管理");
        card(h,14,Material.SADDLE,"奖励坐骑",x->nativeCommand(x,"ns storage"),"马厩、召唤与召回");
        card(h,16,Material.GOLDEN_CARROT,"坐骑疗养",x->nativeCommand(x,"wq mount"));
        card(h,22,Material.NETHER_STAR,"时代纪念碑",x->nativeCommand(x,"wq history"));
        card(h,30,Material.CHEST,"纪念物与领奖记录",x->rewardCenter(x,true,0));
        feature(h,p,32,Material.LEATHER_CHESTPLATE,"skin_library");
        home(h);display(p,h);
    }
    private void titles(Player p){
        View h=new View(p,"我的称号");int j=0;for(var t:plugin.dashboardTitles(p))if(j<GRID.length)
            card(h,GRID[j++],t.owned()?Material.NAME_TAG:Material.GRAY_DYE,t.name(),t.owned()?x->nativeCommand(x,"wq titles "+t.id()):null,t.selected()?"正在佩戴":t.owned()?"点击佩戴":"尚未获得");
        card(h,45,Material.ARROW,"返回收藏",this::collection);card(h,48,Material.RED_DYE,"隐藏称号",x->nativeCommand(x,"wq titles none"));card(h,50,Material.FIREWORK_STAR,"开关粒子",x->nativeCommand(x,"wq titles cosmetic"));display(p,h);
    }
    @EventHandler(priority=EventPriority.HIGHEST) void onClick(InventoryClickEvent e){
        if(!(e.getView().getTopInventory().getHolder() instanceof View h))return;e.setCancelled(true);
        if(!(e.getWhoClicked() instanceof Player p)||!p.getUniqueId().equals(h.player)||h.busy||e.getClick()!=ClickType.LEFT)return;
        if(e.getRawSlot()<0||e.getRawSlot()>=h.inv.getSize())return;
        var action=h.actions.get(e.getRawSlot());if(action==null)return;h.busy=true;
        Bukkit.getScheduler().runTask(plugin,()->{try{if(allowed(p)&&p.getOpenInventory().getTopInventory().getHolder()==h)action.accept(p);}
            catch(RuntimeException|LinkageError ex){p.sendMessage("§e当前视图暂不可用，请稍后重试。");}finally{h.busy=false;}});
    }
    @EventHandler(priority=EventPriority.HIGHEST) void onDrag(InventoryDragEvent e){if(e.getView().getTopInventory().getHolder() instanceof View)e.setCancelled(true);}
}
