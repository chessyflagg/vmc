package io.wasteland.progression;
import com.google.gson.*;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import org.bukkit.plugin.java.JavaPlugin;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
/** Read-only public projection. Never exposes UUIDs, inventory, receipts, hidden coordinates or private contribution detail. */
final class P3PublicStatusWriter {
    record Goal(String id,int target,int stage,boolean mandatory,String title,String operation,int weight,String material){}
    record Chapter(int id,String title,int era,List<Goal> goals){}
    private final JavaPlugin plugin;private final SeasonLedger ledger;private final Path out;private final String catalogSha;
    private final List<Chapter> chapters;private final JsonObject mountTemplate;private long next;private boolean warned;
    P3PublicStatusWriter(JavaPlugin plugin,SeasonLedger ledger,Path dataDir)throws Exception{
        this.plugin=plugin;this.ledger=ledger;this.out=dataDir.resolve("p3-public-world.json");
        Path planPath=ledger.rewardRevisionId().map(id->dataDir.resolve("p3-season/revisions").resolve(id).resolve("public-plan.json"))
                .orElse(dataDir.resolve("p3-season/public-plan.json"));
        Path catalogPath=ledger.rewardRevisionId().map(id->dataDir.resolve("p3-season/revisions").resolve(id).resolve("approved-rewards.json"))
                .orElse(dataDir.resolve("p3-season/approved-rewards.json"));
        if(!Files.isRegularFile(planPath,LinkOption.NOFOLLOW_LINKS)||Files.size(planPath)>2_000_000L||!Files.isRegularFile(catalogPath,LinkOption.NOFOLLOW_LINKS)||Files.size(catalogPath)>2_000_000L)throw new IllegalArgumentException("public plan missing");
        JsonObject plan=JsonParser.parseString(Files.readString(planPath,StandardCharsets.UTF_8)).getAsJsonObject();
        String fileSha=java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(catalogPath)));
        catalogSha=ledger.approvedRewardCatalogSha().orElse(fileSha);
        if(!catalogSha.equals(fileSha))throw new IllegalArgumentException("public effective catalog pin mismatch");
        if(!"p3-public-plan-v1".equals(plan.get("schema").getAsString())||!ledger.activeSeasonId().equals(plan.get("seasonId").getAsString())||!catalogSha.equals(plan.get("catalogSha256").getAsString()))throw new IllegalArgumentException("public catalog mismatch");
        try(var stream=plugin.getResource("mount-rewards-v1.json")){
            if(stream==null)throw new IllegalArgumentException("native mount display source missing");
            mountTemplate=JsonParser.parseReader(new java.io.InputStreamReader(stream,StandardCharsets.UTF_8)).getAsJsonObject();
        }
        var publicMount=plan.getAsJsonObject("mountRewards");
        if(publicMount==null||!sameMountRows(mountTemplate.getAsJsonArray("mounts"),publicMount.getAsJsonArray("mounts"))||
            !sameMountRows(mountTemplate.getAsJsonArray("rankMounts"),publicMount.getAsJsonArray("rankMounts"))||
            !mountTemplate.get("rule").equals(publicMount.get("rule"))||
            !mountTemplate.get("rankRule").equals(publicMount.get("rankRule")))
            throw new IllegalArgumentException("public mount template mismatch");
        List<Chapter> list=new ArrayList<>();Set<Integer> nums=new HashSet<>();
        for(JsonElement ce:plan.getAsJsonArray("chapters")){
            var c=ce.getAsJsonObject();int id=c.get("id").getAsInt();String title=c.get("title").getAsString();int era=c.get("era").getAsInt();if(title.isBlank()||title.length()>80||title.codePoints().anyMatch(Character::isISOControl)||title.contains("§")||era!=(id-1)/4+1)throw new IllegalArgumentException("chapter label");List<Goal> goals=new ArrayList<>();Set<String> ids=new HashSet<>();
            if(id<1||id>16||!nums.add(id))throw new IllegalArgumentException("chapter identity");
            for(JsonElement ge:c.getAsJsonArray("goals")){var g=ge.getAsJsonObject();String k=g.get("id").getAsString();
                int n=g.get("target").getAsInt(), stage=g.get("stage").getAsInt();if(!k.matches("[a-zA-Z0-9_-]{1,128}")||!ids.add(k)||n<1||n>4096||stage<1||stage>16)throw new IllegalArgumentException("goal identity");
                String goalTitle=g.get("title").getAsString();
                if(goalTitle.isBlank()||goalTitle.length()>180||goalTitle.codePoints().anyMatch(Character::isISOControl)||goalTitle.contains("§"))throw new IllegalArgumentException("goal label");
                goals.add(new Goal(k,n,stage,g.get("mandatory").getAsBoolean(),MidgameGuide.title(plugin,k,goalTitle),g.get("operation").getAsString(),g.get("weight").getAsInt(),g.has("itemMaterial")?g.get("itemMaterial").getAsString():""));
            }if(goals.isEmpty())throw new IllegalArgumentException("empty goals");list.add(new Chapter(id,title,era,List.copyOf(goals)));
        }
        if(nums.size()!=16)throw new IllegalArgumentException("incomplete plan");list.sort(Comparator.comparingInt(Chapter::id));chapters=List.copyOf(list);
    }
    ActionDashboard.WorldSummary currentSummary(){
        if(ledger.fault().isPresent())return new ActionDashboard.WorldSummary("暂不可查","稍后重试",true);
        boolean paused=ledger.isPaused()||!"NONE".equals(ledger.eraTransitionState().name());
        for(Chapter c:chapters)if(ledger.isChapterOpen(c.id())){
            long total=c.goals().stream().filter(Goal::mandatory).count();
            long finished=c.goals().stream().filter(Goal::mandatory).filter(g->ledger.goalCount(c.id(),g.id())==g.target()).count();
            return new ActionDashboard.WorldSummary("第"+c.id()+"章·"+c.title(),"时代 "+(ledger.currentEra()+1)+"/4 · 第"+ledger.currentActiveStage(c.id())+"阶段 · 必做 "+finished+"/"+total,paused);
        }
        return new ActionDashboard.WorldSummary("时代 "+Math.min(4,ledger.currentEra()+1)+"/4",ledger.isEraReadyToAdvance()?"当前时代任务已完成":"暂无开放篇章",paused);
    }
    List<Chapter> chapters(){return chapters;}
    Chapter chapter(int id){return chapters.get(id-1);}
    int visibleChapterId(){Chapter c=visibleChapter();return c==null?0:c.id();}
    boolean healthy(){return ledger.fault().isEmpty();}
    boolean open(int ch){return ledger.isChapterOpen(ch);}
    boolean done(int ch){return ledger.isChapterCompleted(ch);}
    boolean goalOpen(int ch,String id){return ledger.isGoalOpen(ch,id);}
    int weight(int ch,Goal g){var r=rules(ch).orElse(null);if(r==null)return g.weight();return r.goals().stream().filter(x->x.goalId().equals(g.id())).map(x->r.rewardOverlay()==null?x.weightPct():r.rewardOverlay().scoreWeight(x)).findFirst().orElse(g.weight());}
    List<TaskPlaces.Place> goalPlaces(int ch,String id){
        if(!healthy()||ledger.isPaused()||!open(ch)||!goalOpen(ch,id)||!"NONE".equals(ledger.eraTransitionState().name()))return List.of();
        var g=chapter(ch).goals().stream().filter(x->x.id().equals(id)).findFirst().orElse(null);
        if(g==null||count(ch,id)>=g.target())return List.of();
        return TaskPlaces.world(plugin,rules(ch).orElse(null),g);
    }
    int stage(int ch){return ledger.currentActiveStage(ch);}
    int count(int ch,String goal){return ledger.goalCount(ch,goal);}
    int era(){return Math.min(4,ledger.currentEra()+1);}
    Optional<SeasonLedger.PlayerContributionView> personal(int ch,UUID id){return ledger.previewContribution(ch,id);}
    Optional<Map<UUID,SeasonLedger.PlayerContributionView>> contributors(int ch){return ledger.previewChapterContributions(ch);}
    Optional<io.wasteland.progression.season.SeasonModels.FrozenChapterRules> rules(int ch){return ledger.frozenRules(ch);}
    record Rank(UUID id,String name,io.wasteland.progression.season.TypedChapterRewardModels.RationalScore score,int active,int qualified){}
    String displayName(UUID id){
        var online=org.bukkit.Bukkit.getPlayer(id);
        String raw=online!=null?online.getName():org.bukkit.Bukkit.getOfflinePlayer(id).getName();
        if(raw==null)raw="离线贡献者";
        String name=plugin instanceof WastelandProgression wp?wp.leaderboardName(id,raw):raw;
        return Objects.toString(name,"离线贡献者").replaceAll("[\\p{Cntrl}§]","");
    }
    List<Rank> ranks(int ch){
        var views=contributors(ch).orElseThrow(()->new IllegalStateException("contribution unavailable"));
        return views.entrySet().stream().map(e->new Rank(e.getKey(),displayName(e.getKey()),e.getValue().score(),1,
                e.getValue().score().compareTo(new io.wasteland.progression.season.TypedChapterRewardModels.RationalScore(java.math.BigInteger.TEN,java.math.BigInteger.ONE))>=0?1:0))
            .sorted(Comparator.comparing(Rank::score).reversed().thenComparing(r->r.id().toString())).toList();
    }
    List<Rank> eraRanks(int era){
        Map<UUID,Rank> summed=new HashMap<>();
        for(int ch=(era-1)*4+1;ch<=era*4;ch++){
            if(!open(ch)&&!done(ch))continue;
            for(Rank r:ranks(ch))if(r.score().num().signum()>0)summed.merge(r.id(),r,(a,b)->new Rank(a.id(),a.name(),a.score().add(b.score()),a.active()+b.active(),a.qualified()+b.qualified()));
        }
        return summed.values().stream().sorted(Comparator.comparing((Rank r)->r.qualified()>0).reversed()
            .thenComparing(Rank::score,Comparator.reverseOrder()).thenComparing(Rank::active,Comparator.reverseOrder())
            .thenComparing(r->r.id().toString())).toList();
    }
    List<String> mountRewardSummary(int ch){
        List<String> out=new ArrayList<>();
        for(var v:mountTemplate.getAsJsonArray("mounts")){var m=v.getAsJsonObject();if(m.get("chapter").getAsInt()==ch)
            out.add("章节专属稀有坐骑："+m.get("name").getAsString()+" · "+m.get("targetHealth").getAsString()+" HP");}
        for(var v:mountTemplate.getAsJsonArray("rankMounts")){var m=v.getAsJsonObject();if(m.get("era").getAsInt()==chapter(ch).era())
            out.add("时代第"+m.get("rank").getAsInt()+"名："+m.get("name").getAsString()+" · "+m.get("targetHealth").getAsString()+" HP");}
        return List.copyOf(out);
    }
    boolean eraSettled(int era){return io.wasteland.progression.season.EraRankRewardPlanner.eligibility(ledger,era-1)==io.wasteland.progression.season.EraRankRewardPlanner.Eligibility.ELIGIBLE;}
    private Chapter visibleChapter(){
        if(ledger.fault().isPresent())return null;
        for(var c:chapters)if(ledger.isChapterOpen(c.id()))return c;
        for(int i=chapters.size()-1;i>=0;i--)if(ledger.isChapterCompleted(chapters.get(i).id()))return chapters.get(i);
        return null;
    }
    private static boolean sameMountRows(JsonArray a,JsonArray b){
        if(a==null||b==null||a.size()!=b.size())return false;
        // Older public JSON omitted explicit null variants; preserve semantic identity.
        for(int i=0;i<a.size();i++){
            var x=a.get(i).getAsJsonObject().deepCopy();var y=b.get(i).getAsJsonObject().deepCopy();
            for(var row:List.of(x,y))if(row.has("variant")&&row.get("variant").isJsonNull())row.remove("variant");
            if(!x.equals(y))return false;
        }
        return true;
    }
    static String scoreText(io.wasteland.progression.season.TypedChapterRewardModels.RationalScore score){
        return new java.math.BigDecimal(score.num()).divide(new java.math.BigDecimal(score.den()),2,java.math.RoundingMode.DOWN).stripTrailingZeros().toPlainString();
    }
    void showPersonalContribution(org.bukkit.entity.Player p){
        Chapter c=visibleChapter();
        if(c==null){p.sendMessage("§e当前没有可查询的已开放章节。");return;}
        var v=ledger.previewContribution(c.id(),p.getUniqueId()).orElse(null);
        if(v==null){p.sendMessage("§e贡献预估暂不可读取，请稍后重试。");return;}
        var tier=io.wasteland.progression.season.TypedChapterRewardModels.qualifyTier(v.score().num(),v.score().den());
        p.sendMessage("§6【本人贡献】第"+c.id()+"章 · "+c.title()+" · "+scoreText(v.score())+" / 100分");
        p.sendMessage("§7"+(v.settled()?"已完成章节的实际结算":"按当前有效贡献估算，结算前仍可能变化；当前不产生领取资格。"));
        var p4=ledger.p4Thresholds(c.id());
        if(p4.isPresent()){var th=p4.get();int derived=th.tier(v.score());p.sendMessage("§e"+(v.settled()?"已结算档位：":"目前对应档位（估算）：")+(derived==0?"未达贡献档":derived+"档")+" · 门槛 "+th.low()+"/"+th.mid()+"/"+th.high()+" 分（有效贡献≥5分另有排名奖励）");}
        else p.sendMessage("§e"+(v.settled()?"已结算档位：":"目前对应档位（估算）：")+switch(tier){case NONE->"不足10分";case TIER_10->"10分档";case TIER_35->"35分档";});
        for(var l:v.lines()){
            if(l.credited()==0)continue;
            var g=c.goals().stream().filter(x->x.id().equals(l.goalId())).findFirst().orElse(null);
            if(g!=null)p.sendMessage("§7• "+g.title()+" · "+(l.shared()?"本人共享权重 ":"本人有效数量 ")+l.credited()+"/"+l.denominator()+
                " · "+(l.mandatory()?scoreText(l.score())+"分":"可选目标，不计贡献分"));
        }
        p.sendMessage(net.kyori.adventure.text.Component.text("[本章奖励预览]").clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/menu chapterrewards")));
    }
    Optional<io.wasteland.progression.season.OptionalBountyPolicy.Spec> optionalBounty(int chapter){
        return ledger.optionalBountyEnabled(chapter)?io.wasteland.progression.season.OptionalBountyPolicy.spec(chapter):Optional.empty();
    }
    void showChapterRewards(org.bukkit.entity.Player p){showChapterRewards(p,visibleChapterId());}
    void showChapterRewards(org.bukkit.entity.Player p,int chapterId){
        Chapter c=chapterId>=1&&chapterId<=16?chapter(chapterId):null;
        if(c==null){p.sendMessage("§e当前没有可查询的已开放章节。");return;}
        var rules=ledger.frozenRules(c.id()).orElse(null);if(rules==null){p.sendMessage("§e章节奖励暂不可读取。");return;}
        p.sendMessage("§6【本章奖励】第"+c.id()+"章 · "+c.title());
        if(ledger.isP4FutureChapter(c.id())){p.sendMessage("§e本章按独立成长、排名和动态贡献档结算。请在章节手册查看该章已冻结奖池。");p.sendMessage(net.kyori.adventure.text.Component.text("[打开世界章节奖励]").clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/menu chapters")));return;}
        p.sendMessage(net.kyori.adventure.text.Component.text("全体共享物资（不是每人全领）：").append(NativeSeasonRewardService.itemsComponent(rules.effectiveSharedPool())));
        if(rules.rewardOverlay()!=null)p.sendMessage(net.kyori.adventure.text.Component.text("10分及以上个人保底：").append(NativeSeasonRewardService.itemsComponent(rules.rewardOverlay().personalFloor())));
        if(rules.contentBinding()!=null){
            var attached=io.wasteland.progression.season.TypedChapterRewardModels.parseAttachedEntitlements(rules.rewardPayloadUtf8());
            var spec=io.wasteland.progression.season.TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8());
            for(var tier:List.of(io.wasteland.progression.season.TypedChapterRewardModels.TierQualification.TIER_10,
                    io.wasteland.progression.season.TypedChapterRewardModels.TierQualification.TIER_35)){
                p.sendMessage("§e"+(tier==io.wasteland.progression.season.TypedChapterRewardModels.TierQualification.TIER_10?"10—不足35分":"35分及以上")+" · 选一项");
                var grants=attached.forTier(tier);if(!grants.isEmpty())p.sendMessage("§7附赠："+grants.entrySet().stream().map(e->e.getKey().displayNameZh()+"×"+e.getValue()).collect(java.util.stream.Collectors.joining("、")));
                if(spec.isPresent())for(var o:spec.get().optionsForTier(tier)){
                    var name=NativeTypedRewardService.choiceDisplayNameZh(o.choiceId());
                    var message=net.kyori.adventure.text.Component.text("• "+name+"：");
                    if(o.techBox()!=null)message=message.append(net.kyori.adventure.text.Component.text("科技盲盒（按个人研究资格发放；无合格候选时固定保底）：")).append(NativeSeasonRewardService.itemsComponent(o.techBox().fallbackVanilla())).append(net.kyori.adventure.text.Component.text("（其中经验瓶每瓶固定"+TaskExperienceBottle.Tier.REFINED.experience()+"点）"));
                    else message=message.append(NativeTypedRewardService.formatClassifiedPayload(io.wasteland.progression.season.TypedChapterRewardModels.classifyRewardMap(o.rewards())));
                    p.sendMessage(message);
                }
            }
            if(spec.isPresent()&&spec.get().guaranteedMementoLabel()!=null&&!spec.get().guaranteedMementoLabel().isBlank())p.sendMessage("§7纪念奖励："+spec.get().guaranteedMementoLabel());
        }
        for(var v:mountTemplate.getAsJsonArray("mounts")){
            var m=v.getAsJsonObject();if(m.get("chapter").getAsInt()!=c.id())continue;
            p.sendMessage("§d【章节专属坐骑 / 稀有】"+m.get("name").getAsString()+" · "+m.get("targetHealth").getAsString()+" HP");
            p.sendMessage("§7"+mountTemplate.get("rule").getAsString()+" 不占分档任选。");
        }
        for(var v:mountTemplate.getAsJsonArray("rankMounts")){
            var m=v.getAsJsonObject();if(m.get("era").getAsInt()!=c.era())continue;
            p.sendMessage("§6【时代限定坐骑】第"+m.get("rank").getAsInt()+"名 "+m.get("name").getAsString()+" · "+m.get("targetHealth").getAsString()+" HP");
        }
        p.sendMessage("§7"+mountTemplate.get("rankRule").getAsString()+" 不占章节任选。");
        optionalBounty(c.id()).ifPresent(b->p.sendMessage(net.kyori.adventure.text.Component.text("额外悬赏 · "+b.title()+"（"+(b.teamGoal().isEmpty()?"每个有效单位":"全队固定池，按有效击杀权重分配")+"）：").append(NativeSeasonRewardService.itemsComponent(b.items())).append(net.kyori.adventure.text.Component.text("、航线券×"+b.routeCoupons()+"。可选目标完成或章末结算；不计主线贡献。"))));
        p.sendMessage("§7任务经验瓶按本章节奖励机制发放；结算完成后才可领取。");
        p.sendMessage(net.kyori.adventure.text.Component.text("[本人奖励与领取记录]").clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/menu rewards")));
    }
    List<String> worldOverview(){
        if(ledger.fault().isPresent())return List.of("§c当前世界进度暂不可查，请稍后重试。");
        List<String> out=new ArrayList<>();
        int era=Math.min(4,ledger.currentEra()+1);long done=chapters.stream().filter(c->ledger.isChapterCompleted(c.id())).count();
        out.add("§6【世界任务总览】§f 时代 "+era+"/4 · 篇章 "+done+"/16 · 当前难度 "+ledger.currentDifficulty());
        if(!"NONE".equals(ledger.eraTransitionState().name()))out.add("§e时代推进正在处理，当前进度已保留。");
        if(ledger.isPaused())out.add("§e世界进度暂时暂停。");
        int group=0;for(Chapter c:chapters){
            if(c.era()!=group){group=c.era();out.add("§6时代 "+group);}
            String prefix="  第"+c.id()+"章 · "+c.title()+" §r";
            if(ledger.isChapterCompleted(c.id())){out.add("§a"+prefix+"§a已完成");continue;}
            if(ledger.isChapterOpen(c.id())){
                int stage=ledger.currentActiveStage(c.id());long total=c.goals().stream().filter(Goal::mandatory).count();
                long finished=c.goals().stream().filter(Goal::mandatory).filter(g->ledger.goalCount(c.id(),g.id())==g.target()).count();
                out.add("§e"+prefix+"§e第"+stage+"阶段 · 必做 "+finished+"/"+total);continue;
            }
            out.add("§7"+prefix+"§7未开放 "+(c.era()>era?"（时代"+c.era()+"开放）":"（前置篇章或推进条件未满足）"));
        }
        return List.copyOf(out);
    }
    private JsonArray publicRanks(List<Rank> rows,boolean era){
        JsonArray out=new JsonArray();int cap=Math.min(100,rows.size());
        for(int i=0;i<cap;i++){
            Rank r=rows.get(i);JsonObject ob=new JsonObject();
            String name=r.name();if(name.length()>64)name=name.substring(0,64);
            ob.addProperty("name",name);ob.addProperty("score",scoreText(r.score()));
            ob.addProperty("rank",era&&r.qualified()==0?0:i+1);
            if(era){ob.addProperty("active",r.active());ob.addProperty("qualified",r.qualified());}
            out.add(ob);
        }
        return out;
    }
    void tick(){
        long now=System.currentTimeMillis();if(now<next)return;next=now+60000L;
        try{if(ledger.fault().isPresent())throw new IllegalStateException("ledger fault");
            JsonObject root=new JsonObject();root.addProperty("schema","p3-public-world-v1");root.addProperty("seasonId",ledger.activeSeasonId());root.addProperty("catalogSha256",catalogSha);if(ledger.isP4WorldRewardsActive()){root.addProperty("p4PolicySha",ledger.p4PolicyHash());root.addProperty("p4FirstChapter",ledger.p4FirstChapter());}
            root.addProperty("checked_at",now/1000L);root.addProperty("state","ok");root.addProperty("era",ledger.currentEra()+1);root.addProperty("finished",ledger.isChapterCompleted(16));String transition=ledger.eraTransitionState().name();root.addProperty("transition",transition);root.addProperty("paused",!"NONE".equals(transition));
            JsonArray arr=new JsonArray();for(Chapter c:chapters){var r=ledger.frozenRules(c.id()).orElse(null);
                if(r!=null){Map<String,GoalSpec> by=new HashMap<>();for(var g:r.goals())by.put(g.goalId(),g);
                    if(by.size()!=c.goals().size())throw new IllegalStateException("public goal count mismatch C"+c.id());
                    for(Goal g:c.goals()){var actual=by.get(g.id());if(actual==null||actual.target()!=g.target()||actual.stageIndex()!=g.stage()||actual.mandatory()!=g.mandatory())throw new IllegalStateException("public goal drift C"+c.id());}
                }
                JsonObject j=new JsonObject();j.addProperty("id",c.id());j.addProperty("state",ledger.isChapterCompleted(c.id())?"done":ledger.isChapterOpen(c.id())?("NONE".equals(transition)?"open":"paused"):"locked");
                 if(ledger.isP4FutureChapter(c.id())){ledger.p4ChapterPolicyHash(c.id()).ifPresent(hash->j.addProperty("p4ChapterPolicySha",hash));j.addProperty("p4PolicyFrozen",r!=null);}
                 JsonObject goals=new JsonObject();
                for(Goal g:c.goals()){int count=r==null?0:ledger.goalCount(c.id(),g.id());if(count<0||count>g.target())throw new IllegalStateException("public goal count invalid");goals.addProperty(g.id(),count);}
                j.add("goals",goals);JsonObject places=new JsonObject();
                if(ledger.isChapterOpen(c.id()))for(var g:c.goals()){var rows=goalPlaces(c.id(),g.id());if(!rows.isEmpty()){var a=new JsonArray();rows.forEach(x->a.add(x.publicRow()));places.add(g.id(),a);}}
                if(!places.isEmpty())j.add("goalPlaces",places);
                ledger.p4Thresholds(c.id()).ifPresent(t->{JsonArray a=new JsonArray();a.add(t.low());a.add(t.mid());a.add(t.high());j.add("p4Thresholds",a);});if(ledger.isChapterOpen(c.id())||ledger.isChapterCompleted(c.id())){try{var rows=ranks(c.id());j.add("contributionRanks",publicRanks(rows,false));j.addProperty("contributorCount",rows.size());}catch(RuntimeException ex){/* leave unavailable */}}optionalBounty(c.id()).ifPresent(b->{JsonObject extra=new JsonObject();extra.addProperty("goal",b.goal());extra.addProperty("team",!b.teamGoal().isEmpty());extra.addProperty("route",b.routeCoupons());JsonObject items=new JsonObject();b.items().forEach(items::addProperty);extra.add("items",items);j.add("optionalBounty",extra);});arr.add(j);
            }root.add("chapters",arr);JsonArray hist=new JsonArray();for(int era=1;era<=ledger.currentEra();era++){JsonObject h=new JsonObject();h.addProperty("era",era);hist.add(h);}if(ledger.isChapterCompleted(16)){JsonObject h=new JsonObject();h.addProperty("era",4);hist.add(h);}root.add("history",hist);JsonArray rankings=new JsonArray();for(int e=1;e<=Math.min(4,ledger.currentEra()+1);e++){JsonObject er=new JsonObject();er.addProperty("era",e);er.addProperty("settled",eraSettled(e));try{var rows=eraRanks(e);er.add("ranks",publicRanks(rows,true));er.addProperty("contributorCount",rows.size());rankings.add(er);}catch(RuntimeException ex){/* leave unavailable */}}root.add("eraRanks",rankings);
            Path tmp=Files.createTempFile(out.getParent(),".p3-public-",".tmp");try{Files.writeString(tmp,root.toString(),StandardCharsets.UTF_8);Files.move(tmp,out,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}finally{Files.deleteIfExists(tmp);}warned=false;
        }catch(Exception|LinkageError ex){if(!warned){plugin.getLogger().warning("P3 public progress unavailable: "+ex.getClass().getSimpleName());warned=true;}}
    }
}
