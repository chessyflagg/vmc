package io.wasteland.progression;

import com.deleted.xapocalypse.xApocalypse;
import com.deleted.xapocalypse.xApocalypseUtils.ZombieType;
import io.wasteland.progression.later.LaterCombatPolicy;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Zombie;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * P3-E distinctive combat loot listener (default OFF via config `combat-loot-enabled: false`).
 *
 * <p>Wiring/properties:
 * - No spawn pipeline: only two event listeners (CreatureSpawn tagging, Damage/Death tracking); no
 *   scheduler, no per-tick scans, no block/entity spawning, no changes to SpawnBalance/SpawnPressure/
 *   farm balance/chapter pressure or vanilla dark-tower/spawner drops.
 * - Never clears or edits native drops; only appends bounded custom stacks for eligible player kills.
 * - Excludes defense-event mobs (their own receipt reward), spawner/egg/reinforcement spawns, fall/
 *   fire/environmental/non-player kills, creative/spectator/offline/wrong-world killers, and requires
 *   the player to have dealt >= 60% real damage with the killing blow attributed to the same player.
 * - Durable deterministic per-type pity + Beijing-day caps live in {@link CombatLootLedger}; ledger
 *   write failure fails closed (no loot added) and never affects native drops or combat budgeting.
 */
final class CombatLootService implements Listener {
    private static final int MAX_TRACKERS=512;
    private static final class Tracker{UUID lastPlayer;double totalDamage;boolean lastWasPlayer;final Map<UUID,Double> playerDamage=new HashMap<>();}
    private final JavaPlugin plugin;private final xApocalypse xa;private final String world;private final BooleanSupplier allowed;
    private final CombatLootLedger ledger;private final int dailyCap,eliteDailyCap;
    private final NamespacedKey excludedKey,eventMobKey,eventGoalKey;
    private final Map<UUID,Tracker> trackers=new LinkedHashMap<UUID,Tracker>(64,0.75f,false){
        @Override protected boolean removeEldestEntry(Map.Entry<UUID,Tracker> eldest){return size()>MAX_TRACKERS;}
    };
    private boolean started,disabled;private String fault;

    private CombatLootService(JavaPlugin plugin,xApocalypse xa,String world,Path stateFile,BooleanSupplier allowed,int dailyCap,int eliteDailyCap)throws IOException{
        this.plugin=Objects.requireNonNull(plugin,"plugin");this.xa=Objects.requireNonNull(xa,"xa");this.world=Objects.requireNonNull(world,"world");
        this.allowed=allowed==null?()->true:allowed;this.dailyCap=Math.max(0,dailyCap);this.eliteDailyCap=Math.max(0,eliteDailyCap);
        this.ledger=new CombatLootLedger(stateFile);
        this.excludedKey=new NamespacedKey(plugin,"combat_loot_excluded");
        this.eventMobKey=Objects.requireNonNull(NamespacedKey.fromString(LaterCombatPolicy.ELITE_MOB_TAG_PDC));
        this.eventGoalKey=Objects.requireNonNull(NamespacedKey.fromString("wastelandprogression:event_goal"));
    }

    /** Root integration entry: returns null and creates ZERO file/listener unless explicitly gated ON. */
    static CombatLootService startIfConfigured(JavaPlugin plugin,xApocalypse xa,String world,BooleanSupplier allowed){
        if(!plugin.getConfig().getBoolean("combat-loot-enabled",false))return null;
        try{
            CombatLootService s=new CombatLootService(plugin,xa,world,plugin.getDataFolder().toPath().resolve("combat-loot.properties"),allowed,
                    plugin.getConfig().getInt("combat-loot-daily-cap",CombatLootPolicy.DAILY_CAP_DEFAULT),
                    plugin.getConfig().getInt("combat-loot-elite-daily-cap",CombatLootPolicy.ELITE_DAILY_CAP_DEFAULT));
            s.start();return s;
        }catch(Exception ex){plugin.getLogger().warning("Combat loot disabled: "+ex.getClass().getSimpleName());return null;}
    }
    void start(){
        if(started||disabled)return;
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
        started=true;
        plugin.getLogger().info("Combat loot enabled (ordinary/elite/boss, deterministic pity, dailyCap="+dailyCap+", eliteDailyCap="+eliteDailyCap+")");
    }
    void close(){
        if(!started)return;
        started=false;disabled=true;
        try{HandlerList.unregisterAll(this);}catch(RuntimeException|LinkageError ignored){}
        trackers.clear();
    }
    private boolean active(){
        if(disabled||!started||!plugin.isEnabled())return false;
        try{return allowed.getAsBoolean()&&xa.isEnabled()&&!ledger.fault();}catch(RuntimeException|LinkageError ex){return false;}
    }
    private void fail(String reason,Exception ex){
        if(fault==null){fault=reason;plugin.getLogger().warning("Combat loot paused (native drops/combat budgeting untouched): "+reason+(ex==null?"":" "+ex.getClass().getSimpleName()));}
        disabled=true;trackers.clear();
    }

    static boolean ordinaryWorldIdentity(String main,String name,org.bukkit.NamespacedKey key){
        return main!=null&&main.equals(name)||ResourceWorldService.KEY.equals(key);
    }
    private boolean ordinaryWorld(org.bukkit.World w){return w!=null&&ordinaryWorldIdentity(world,w.getName(),w.getKey());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void onSpawn(CreatureSpawnEvent e){
        if(disabled||!started||!plugin.isEnabled())return;
        try{
            if(!(e.getEntity() instanceof Zombie z)||!ordinaryWorld(z.getWorld()))return;
            if(CombatLootPolicy.isSpawnerReason(e.getSpawnReason().name()))z.getPersistentDataContainer().set(excludedKey,PersistentDataType.BYTE,(byte)1);
        }catch(RuntimeException|LinkageError ex){/* native spawn untouched */}
    }

    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void onDamage(EntityDamageEvent e){
        if(!active())return;
        try{
            if(!(e.getEntity() instanceof Zombie z)||!ordinaryWorld(z.getWorld())||DefenseEvent.owned(z))return;
            double dmg=Math.min(Math.max(0.0,e.getFinalDamage()),Math.max(0.0,z.getHealth()));
            if(dmg<=0.0||!Double.isFinite(dmg))return;
            Tracker tr=trackers.computeIfAbsent(z.getUniqueId(),id->new Tracker());
            tr.totalDamage+=dmg;tr.lastWasPlayer=false;
            Player attacker=e instanceof EntityDamageByEntityEvent by?playerDamager(by.getDamager()):null;
            if(attacker==null||attacker.isOp()||attacker.getWorld()!=z.getWorld()||attacker.getGameMode()!=GameMode.SURVIVAL||!attacker.isOnline())return;
            UUID uid=attacker.getUniqueId();if(tr.playerDamage.size()<16||tr.playerDamage.containsKey(uid))tr.playerDamage.merge(uid,dmg,Double::sum);
            tr.lastPlayer=uid;tr.lastWasPlayer=true;
        }catch(RuntimeException|LinkageError ex){/* fail closed for loot only */}
    }

    @EventHandler(priority=EventPriority.HIGHEST)
    public void onDeath(EntityDeathEvent e){
        if(!active())return;
        try{
            Entity entity=e.getEntity();
            if(!(entity instanceof Zombie z)||!ordinaryWorld(z.getWorld()))return;
            if(DefenseEvent.owned(z))return;
            Tracker tr=trackers.remove(z.getUniqueId());
            if(tr==null||!tr.lastWasPlayer||tr.lastPlayer==null)return;
            Player killer=z.getKiller();
            if(killer==null||killer.isOp()||killer.isDead())return;
            UUID last=lastPlayerDamager(z.getLastDamageCause());
            if(last==null||!last.equals(killer.getUniqueId())||!last.equals(tr.lastPlayer))return;
            boolean excluded=z.getPersistentDataContainer().has(excludedKey,PersistentDataType.BYTE);
            double share=CombatLootPolicy.share(tr.playerDamage.getOrDefault(killer.getUniqueId(),0.0),tr.totalDamage);
            var pdc=z.getPersistentDataContainer();
            boolean eventMob=pdc.has(eventMobKey,PersistentDataType.STRING);
            boolean allowed=eventMob
                    ?CombatLootPolicy.allowedEventKill(killer.getGameMode().name(),killer.isOnline(),killer.getWorld()==z.getWorld(),
                            z.getLastDamageCause() instanceof EntityDamageByEntityEvent,last.equals(killer.getUniqueId()),excluded,share)
                    :CombatLootPolicy.allowedPlayerKill(killer.getGameMode().name(),killer.isOnline(),killer.getWorld()==z.getWorld(),
                            z.getLastDamageCause() instanceof EntityDamageByEntityEvent,last.equals(killer.getUniqueId()),excluded,share);
            if(!allowed||eventMob&&!world.equals(z.getWorld().getName()))return;
            boolean managed;
            ZombieType type;
            try{managed=xa.getUtils().isManagedZombie(z);type=managed?xa.getUtils().getZombieType(z):null;}
            catch(RuntimeException|LinkageError ex){return;}
            if(!managed)return;
            String variant=type==null?"UNKNOWN":type.name();
            String today=LocalDate.now(Expansion.ZONE).toString();
            if(eventMob){
                String goal=pdc.get(eventGoalKey,PersistentDataType.STRING);if(goal==null||!java.util.Set.of("c11_frost_elite_encounter","c15_joint_elite_operation","c16_dawn_boss_phase").contains(goal))return;
                CombatLootPolicy.Category cat=CombatLootPolicy.classify(true,goal);
                if(eliteDailyCap<=0)return;
                int recipients=0;
                var ordered=new java.util.ArrayList<>(tr.playerDamage.entrySet());
                ordered.sort(Map.Entry.<UUID,Double>comparingByValue().reversed().thenComparing(v->v.getKey().toString()));
                for(var contributor:ordered){
                    if(recipients>=4||!CombatLootPolicy.eligibleEventParticipant(contributor.getValue(),tr.totalDamage))continue;
                    Player participant=org.bukkit.Bukkit.getPlayer(contributor.getKey());
                    if(!eligiblePersonal(participant)||participant.getLocation().distanceSquared(z.getLocation())>64*64)continue;
                    var drops=CombatLootPolicy.forElite(cat==CombatLootPolicy.Category.BOSS,variant,z.getUniqueId(),participant.getUniqueId());
                    if(ledger.recordPersonalEvent(participant.getUniqueId(),z.getUniqueId(),cat.name(),today,eliteDailyCap,drops)){
                        recipients++;
                        participant.sendMessage("§a已登记个人精英战利品，可在奖励中心领取（按实际伤害资格，不争抢最后一击）。");
                    }
                }
                return;
            }
            if(dailyCap<=0)return;
            CombatLootLedger.OrdinaryStep step=ledger.recordOrdinary(killer.getUniqueId(),variant,today,dailyCap);
            if(step==null)return;
            addDrops(e,CombatLootPolicy.forOrdinary(variant,step.killCount(),z.getUniqueId(),killer.getUniqueId()));
        }catch(IOException ex){fail("ledger write failed",ex);}
        catch(RuntimeException ex){fail("internal error",ex);}
        catch(LinkageError ex){fail("internal linkage error",new RuntimeException(ex));}
    }

    private boolean eligiblePersonal(Player p){return p!=null&&p.isOnline()&&!p.isDead()&&!p.isOp()&&p.getGameMode()==GameMode.SURVIVAL&&p.getWorld().getName().equals(world);}
    List<CombatLootLedger.Personal> handbookPersonal(UUID id){return active()?ledger.personal(id):List.of();}
    void showPersonal(Player p){
        if(!active()||!eligiblePersonal(p))return;
        List<CombatLootLedger.Personal> pending;
        try{pending=ledger.personal(p.getUniqueId());}catch(RuntimeException ex){plugin.getLogger().warning("Personal loot view unavailable");return;}
        if(pending.isEmpty())return;
        long available=pending.stream().filter(x->x.status().equals("AVAILABLE")).count();
        if(available>0)p.sendMessage(net.kyori.adventure.text.Component.text("【个人战利品】"+available+" 份待领取，点击领取").clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/wq loot")));
        if(pending.size()>available)p.sendMessage("§e有战利品发放待人工核对，不会自动重复发放。");
    }
    boolean claimPersonal(Player p){
        if(!active()||!eligiblePersonal(p))return false;
        try{
            var pending=ledger.personal(p.getUniqueId()).stream().filter(x->x.status().equals("AVAILABLE")).findFirst().orElse(null);
            if(pending==null){p.sendMessage("§7暂无可领取的个人战利品。");return true;}
            var before=p.getInventory().getStorageContents();ItemStack[] next=new ItemStack[before.length];
            for(int i=0;i<before.length;i++)next[i]=before[i]==null?null:before[i].clone();
            int at=0;
            for(var d:pending.drops()){
                boolean research=d.material().equals("RESEARCH_XP_BOTTLE"),refined=d.material().equals("REFINED_XP_BOTTLE");
                Material m=research||refined?Material.EXPERIENCE_BOTTLE:Material.matchMaterial(d.material());if(m==null||!m.isItem()||m.isAir())throw new IOException("invalid personal material");
                int left=d.amount();while(left>0){while(at<next.length&&next[at]!=null&&!next[at].getType().isAir())at++;
                    if(at>=next.length){p.sendMessage("§e背包空位不足，个人战利品仍保留待领。");return true;}
                    int n=Math.min(left,m.getMaxStackSize());next[at++]=research?TaskExperienceBottle.research(n):refined?TaskExperienceBottle.refined(n):new ItemStack(m,n);left-=n;
                }
            }
            UUID uid=p.getUniqueId();if(!ledger.changePersonal(uid,pending.mob(),"AVAILABLE","IN_FLIGHT"))return true;
            if(!eligiblePersonal(p)||!java.util.Arrays.equals(before,p.getInventory().getStorageContents())){
                ledger.changePersonal(uid,pending.mob(),"IN_FLIGHT","AVAILABLE");return true;
            }
            p.getInventory().setStorageContents(next);p.saveData();
            if(!ledger.changePersonal(uid,pending.mob(),"IN_FLIGHT","DONE"))throw new IOException("loot commit uncertain");
            p.sendMessage("§a已领取一份个人战利品。");showPersonal(p);return true;
        }catch(IOException|RuntimeException ex){plugin.getLogger().warning("Personal combat loot retained pending review: "+ex.getClass().getSimpleName());p.sendMessage("§e个人战利品暂待核对，未自动重复发放。");return true;}
    }
    boolean reconcilePersonal(org.bukkit.command.CommandSender sender,String[] args){
        if(!(sender instanceof org.bukkit.command.ConsoleCommandSender))return false;
        if(args.length==2&&"pending".equals(args[1])){sender.sendMessage("指定玩家 UUID 查询: wq loot pending <uuid>");return true;}
        try{
            if(args.length==3&&"pending".equals(args[1])){for(var r:ledger.personal(UUID.fromString(args[2])))sender.sendMessage(r.toString());return true;}
            if(args.length==5&&"reconcile".equals(args[1])&&java.util.Set.of("delivered","not-delivered").contains(args[4])){
                sender.sendMessage("个人战利品核对: "+ledger.changePersonal(UUID.fromString(args[2]),UUID.fromString(args[3]),"IN_FLIGHT",args[4].equals("delivered")?"DONE":"AVAILABLE"));return true;
            }
        }catch(Exception ex){sender.sendMessage("核对失败: "+ex.getClass().getSimpleName());return true;}
        sender.sendMessage("wq loot pending <uuid> | wq loot reconcile <uuid> <mob uuid> <delivered|not-delivered>");return true;
    }
    private void addDrops(EntityDeathEvent e,List<CombatLootPolicy.Drop> drops){
        int added=0;
        for(CombatLootPolicy.Drop d:drops){
            Material m=Material.matchMaterial(d.material());
            if(m==null||!m.isItem()||m.isAir()||m.isLegacy())continue;
            int max=Math.max(1,m.getMaxStackSize()),left=d.amount();
            while(left>0&&added<CombatLootPolicy.MAX_ADDED_STACKS){
                int n=Math.min(left,max);e.getDrops().add(new ItemStack(m,n));left-=n;added++;
            }
            if(added>=CombatLootPolicy.MAX_ADDED_STACKS)break;
        }
    }
    private static Player playerDamager(Entity damager){
        if(damager instanceof Player p)return p;
        if(damager instanceof Projectile q&&q.getShooter() instanceof Player p)return p;
        return null;
    }
    private static UUID lastPlayerDamager(EntityDamageEvent event){
        if(!(event instanceof EntityDamageByEntityEvent by))return null;
        Entity damager=by.getDamager();
        if(damager instanceof Projectile p&&p.getShooter() instanceof Entity shooter)damager=shooter;
        return damager instanceof Player p?p.getUniqueId():null;
    }
}
