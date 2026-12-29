package io.wasteland.progression;

import io.wasteland.progression.season.*;
import io.wasteland.progression.season.SeasonModels.*;
import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;

/** One immutable projection of native receipts; no grant, reservation or new data file. */
final class HandbookRewardView {
    record Option(String name,List<Component> detail,String command){}
    record Row(String key,String title,String source,ReceiptStatus status,int available,List<Component> detail,List<Option> options){}
    static List<Component> items(Map<String,Integer> goods){
        return goods.entrySet().stream().map(e->NativeSeasonRewardService.itemsComponent(Map.of(e.getKey(),e.getValue()))).toList();
    }
    static List<Component> plain(String s){return List.of(Component.text(s,NamedTextColor.GRAY));}
    static Row straightforward(String key,String title,String source,ReceiptStatus status,int number,List<Component> goods,String command){
        return new Row(key,title,source,status,status==ReceiptStatus.AVAILABLE?number:0,goods,
                status==ReceiptStatus.AVAILABLE&&command!=null?List.of(new Option("领取",goods,command)):List.of());
    }
    static List<Row> collect(Player p,UnifiedRewardCatalog catalog,SeasonLedger sl,NativeTypedRewardService typed,
            Expansion expansion,CombatLootService loot,RegionManager regions){
        UUID id=p.getUniqueId();List<Row> rows=new ArrayList<>();
        if(catalog!=null)for(var r:catalog.entriesForPlayer(id)){
            if(typed!=null&&r.sourceKind()==RewardSourceKind.SEASON_CHAPTER||r.effectiveStatus()==ReceiptStatus.EMPTY)continue;
            List<Component> summary=new ArrayList<>(items(r.exactItems()));if(r.sourceKind()==RewardSourceKind.OPTIONAL_BOUNTY&&!r.resolutionDetail().isBlank())summary.add(Component.text(r.resolutionDetail()));
            List<Option> options=new ArrayList<>();
            if(r.effectiveStatus()==ReceiptStatus.AVAILABLE&&r.payable()){
                if(r.selectableChoices().isEmpty())options.add(new Option("领取",List.copyOf(summary),"wq claim "+r.shortToken()));
                else for(var choice:r.selectableChoices().entrySet()){
                    var detail=new ArrayList<>(items(r.exactItems()));detail.addAll(items(choice.getValue()));
                    options.add(new Option(UnifiedRewardCatalog.choiceLabelZh(choice.getKey()),List.copyOf(detail),"wq claim "+r.shortToken()+" "+choice.getKey()));
                }
            }
            rows.add(new Row(r.shortToken(),r.displayTitle(),UnifiedRewardCatalog.sourceLabel(r.sourceKind()),r.effectiveStatus(),options.isEmpty()?0:1,List.copyOf(summary),List.copyOf(options)));
        }
        if(typed!=null&&sl!=null){
            for(var r:sl.allPersistedReceipts())if(id.equals(r.player())&&r.status()!=ReceiptStatus.EMPTY)
                rows.add(straightforward("s-c"+r.chapterId(),"第"+r.chapterId()+"章 · 共享池","世界任务",r.status(),1,items(r.items()),"wq claim s-c"+r.chapterId()));
            for(var r:sl.allChoiceReceipts())if(!sl.isP4FutureChapter(r.chapterId())&&id.equals(r.player())&&r.status()!=ReceiptStatus.EMPTY){
                List<Option> options=new ArrayList<>();
                if(r.status()==ReceiptStatus.AVAILABLE)for(var c:r.options().entrySet()){
                    if(r.lockedChoiceId()!=null&&!r.lockedChoiceId().equals(c.getKey()))continue;
                    var box=new TechBoxClaimCoordinator(sl).previewBox(r.chapterId(),id,c.getKey());
                    List<Component> detail;
                    if(box.isPresent()){
                        var list=new ArrayList<Component>();list.add(Component.text("科技盲盒 · 个人研究资格实时校验"));
                        list.add(Component.text("无合格候选时保底："));list.addAll(items(box.get().fallbackVanilla()));
                        detail=List.copyOf(list);
                    }else{
                        var payload=TypedChapterRewardModels.classifyRewardMap(c.getValue());
                        var list=new ArrayList<Component>(items(payload.vanillaMaterials()));
                        list.add(NativeTypedRewardService.formatClassifiedPayload(payload));
                        if(payload.hasUnresolvedStubs())list.add(Component.text("科技组件资格以原生实时核验为准。"));
                        detail=List.copyOf(list);
                    }
                    options.add(new Option(NativeTypedRewardService.choiceDisplayNameZh(c.getKey()),detail,"wq claim sc-c"+r.chapterId()+" "+c.getKey()));
                }
                rows.add(new Row("sc-c"+r.chapterId(),"第"+r.chapterId()+"章 · "+(r.tier()==TypedChapterRewardModels.TierQualification.TIER_35?"35分档":"10分档")+"任选","世界任务",r.status(),options.isEmpty()?0:1,
                    plain(r.status()==ReceiptStatus.DONE?"已选择 "+NativeTypedRewardService.choiceDisplayNameZh(r.lockedChoiceId()):"仅能选择一项"),List.copyOf(options)));
            }
            for(var r:sl.allMementoReceipts())if(id.equals(r.player())&&r.status()!=ReceiptStatus.EMPTY)
                rows.add(straightforward("sm-c"+r.chapterId(),"第"+r.chapterId()+"章 · "+r.label(),"世界任务",r.status(),1,plain("独立纪念奖励，不占任选。"),"wq claim sm-c"+r.chapterId()));
            for(var r:sl.allBonusReceipts())if(id.equals(r.player())&&r.status()!=ReceiptStatus.EMPTY){
                var goods=r.coupons().entrySet().stream().<Component>map(e->Component.text(e.getKey().displayNameZh()+" ×"+e.getValue())).toList();
                rows.add(straightforward("sb-c"+r.chapterId(),"第"+r.chapterId()+"章 · 附赠权益","世界任务",r.status(),1,goods,"wq claim sb-c"+r.chapterId()));
            }
        }
        if(typed!=null&&sl!=null)rows.addAll(typed.p4HandbookRows(p,sl));
        if(expansion!=null){
            for(var v:expansion.claimableActivities(id))rows.add(straightforward("activity:"+v.key(),v.title(),"活动",ReceiptStatus.AVAILABLE,1,plain(v.rewardDisplay()),"wq activities claim "+v.key()));
            var boxes=expansion.handbookBoxes(id);
            long available=boxes.stream().filter(b->b.status().equals("AVAILABLE")).count();
            if(available>0)rows.add(straightforward("box","活动科技箱 ×"+available,"活动",ReceiptStatus.AVAILABLE,(int)available,plain("每次开启一箱，资格与保底沿用原生机制。"),"wq box"));
            if(boxes.stream().anyMatch(b->b.status().equals("IN_FLIGHT")))rows.add(straightforward("box-pending","活动科技箱待核对","活动",ReceiptStatus.IN_FLIGHT,0,List.of(),null));
        }
        if(loot!=null){
            var list=loot.handbookPersonal(id);
            var available=list.stream().filter(v->v.status().equals("AVAILABLE")).toList();
            if(!available.isEmpty())rows.add(straightforward("loot","个人战利品 ×"+available.size(),"战斗",ReceiptStatus.AVAILABLE,available.size(),
                plain("每次领取一份，背包不足保留回执。"),"wq loot"));
            if(list.stream().anyMatch(v->v.status().equals("IN_FLIGHT")))rows.add(straightforward("loot-pending","个人战利品待核对","战斗",ReceiptStatus.IN_FLIGHT,0,List.of(),null));
        }
        if(regions!=null)for(var r:regions.buildMenuSummary(p).regions())if(!r.hiddenUndiscovered()&&!r.paused())for(String key:r.claimableReceipts()){
            var detail=regions.handbookReward(r.id(),key);
            rows.add(straightforward("region:"+r.id()+":"+key,r.title()+" · "+RegionManager.receiptDisplayName(key),"区域",ReceiptStatus.AVAILABLE,1,detail,"wq region claim "+r.id()+" "+key));
        }
        return List.copyOf(rows);
    }
}
