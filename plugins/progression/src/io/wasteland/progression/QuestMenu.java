package io.wasteland.progression;
import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;

final class QuestMenu implements InventoryHolder {
    record Action(String type,String value){}
    final UUID owner;final int era;final Map<Integer,Action> actions=new HashMap<>();Inventory inventory;boolean busy;
    QuestMenu(Player p,Ledger ledger){
        owner=p.getUniqueId();var v=ledger.view();era=v.era();
        inventory=Bukkit.createInventory(this,36,"废土复兴 · 世界任务");
        put(4,Material.COMPASS,"§6时代 "+(era+1)+"/4 · "+WastelandProgression.ERAS[era],List.of("§7全服建设进度","§7下方任务书：个人任务"),null);
        int slot=10;
        for(var e:v.caps().entrySet()){
            String key=e.getKey();boolean isDonation=Set.of("planks","stone","iron","redstone","copper").contains(key);
            Material mat=switch(key){case "planks"->Material.OAK_PLANKS;case "stone"->Material.COBBLESTONE;case "iron"->Material.IRON_INGOT;case "redstone"->Material.REDSTONE;case "copper"->Material.COPPER_INGOT;case "power"->Material.REDSTONE_LAMP;case "cold_sample"->Material.PACKED_ICE;case "shipment"->Material.COMPASS;default->Material.LANTERN;};
            boolean done=v.counts().get(key)>=e.getValue();List<String> lore=new ArrayList<>();
            lore.add("§e进度："+v.counts().get(key)+"/"+e.getValue());
            lore.add("§7你的贡献："+ledger.contributions(era,owner.toString()).getOrDefault(key,0));
            if(done)lore.add("§a已达成");else if(isDonation){lore.add("§f左键提交最多16个，右键提交已有物资");lore.add("§7只扣除当前目标仍需要的普通材料");}else if(key.equals("cold_sample"))lore.add("§f在主世界亲手击倒冻尸/寒霜变种");else lore.add("§f点击登记已完成的科技或任务");
            put(slot++,mat,"§f"+WastelandProgression.NAMES.getOrDefault(key,key),lore,done?null:new Action(isDonation?"donate":key.equals("cold_sample")?"info":"report",key));
        }
        for(int e=0;e<3;e++){var r=ledger.receipt(e,owner.toString());String st=r.map(Ledger.Receipt::status).orElse("NONE");String label=switch(st){case "AVAILABLE"->"§a点击领取";case "DONE"->"§7已领取";case "IN_FLIGHT"->"§c待核对";default->"§7暂无可领奖励";};put(19+e,Material.CHEST,"§e时代 "+(e+1)+" 贡献奖励",List.of(label),st.equals("AVAILABLE")?new Action("claim",Integer.toString(e)):null);}
        put(28,Material.WRITABLE_BOOK,"§a个人任务",List.of("§7查看个人委托"),new Action("personal",""));
        put(29,Material.REDSTONE_TORCH,"§e登记科研与委托",List.of("§7登记已完成的成果"),new Action("report",""));
        String tr=switch(v.transition()){case "REQUESTED"->"等待安全黎明";case "APPLYING"->"正在核对难度";default->v.ready()?"共同目标已达成":"尚未达成全部目标";};
        put(31,Material.CLOCK,"§6时代切换",List.of("§7"+tr,"§e输入 /wq advance 申请下一时代"),new Action("info",""));
        put(30,Material.MAP,"§b委托·节日·远征",List.of("§7点击查看当前活动"),new Action("activities",""));
        put(33,Material.PAPER,"§f刷新进度",List.of("§7刷新全服进度"),new Action("refresh",""));
    }
    void put(int index,Material type,String title,List<String> lore,Action action){
        ItemStack item=new ItemStack(type);ItemMeta meta=item.getItemMeta();meta.setDisplayName(title);meta.setLore(lore);item.setItemMeta(meta);inventory.setItem(index,item);if(action!=null)actions.put(index,action);
    }
    @Override public Inventory getInventory(){return inventory;}
}
