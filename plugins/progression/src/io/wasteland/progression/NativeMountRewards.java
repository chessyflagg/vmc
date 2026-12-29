package io.wasteland.progression;
import com.google.gson.*;
import com.rismr1.noblesteeds.api.*;
import io.wasteland.progression.season.*;
import io.wasteland.progression.season.EraRankRewardRuntime.OwnRankAward;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedMementoReceipt;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Optional native reward bridge.
 * Chapter mounts: own immutable DONE memento receipt (existing bridge/key preserved).
 * Rank mounts: own durably applied EraRankRewardRuntime receipt for rank 1/2 in the active season only.
 * Native NobleSteeds permanent rewardKey is the only delivery/idempotency truth; exact logical mount UUIDs come only
 * from OperationResult SUCCESS/ALREADY_GRANTED, never inferred by name and never read/mutated from native DB.
 */
final class NativeMountRewards implements org.bukkit.event.Listener {
 private static final double HP_MIN=15.0,HP_MAX=60.0;
 private static final Pattern RANK_SOURCE_RECEIPT=Pattern.compile("^(.+):era([1-4]):([0-9a-fA-F-]{36}):coord_rank([12])$");
 private record Rule(int chapter,String mementoId,String name,MountTemplate template){}
 private record RankRule(int era,int rank,String name,MountTemplate template){}
 private record RankKey(int era,int rank){}
 private final JavaPlugin plugin;
 private final List<Rule> rules;
 private final Map<RankKey,RankRule> rankRules;
 private final Set<String> accepted=new HashSet<>(),inflight=new HashSet<>(),review=new HashSet<>(),queued=new HashSet<>(),announced=new HashSet<>();
 private final Map<String,UUID> mountIds=new HashMap<>();
 private record Perk(UUID owner,String role){}
 private final Map<UUID,Perk> perks=new HashMap<>();
 private final Map<UUID,Long> lastBurst=new HashMap<>();
 private final Map<UUID,String> lastStatus=new HashMap<>();
 private boolean closed;
 private NativeMountRecovery recovery;
 void attachRecovery(NativeMountRecovery next){recovery=next;}

 NativeMountRewards(JavaPlugin plugin)throws IOException{
  this.plugin=plugin;
  try(var in=plugin.getResource("mount-rewards-v1.json")){
   if(in==null)throw new IOException("mount reward catalog missing");
   JsonObject root=JsonParser.parseReader(new InputStreamReader(in,StandardCharsets.UTF_8)).getAsJsonObject();
   if(!"p3-mount-reward-v1".equals(root.get("schema").getAsString()))throw new IOException("unexpected mount reward schema");
   var collected=new ArrayList<Rule>();var chapters=new HashSet<Integer>();var names=new HashSet<String>();
   for(var v:root.getAsJsonArray("mounts")){
    var o=v.getAsJsonObject();int ch=o.get("chapter").getAsInt();String id=o.get("mementoId").getAsString(),name=o.get("name").getAsString();
    if(!chapters.add(ch)||TypedMementoCatalog.lookup(id,ch).isEmpty()||name.isBlank()||!names.add(name))throw new IOException("invalid mount reward C"+ch);
    collected.add(new Rule(ch,id,name,template(o,"C"+ch)));
   }
   var rankCollected=new LinkedHashMap<RankKey,RankRule>();var rankTemplates=new HashSet<String>();
   JsonArray rankArray=root.getAsJsonArray("rankMounts");
   if(rankArray==null)throw new IOException("rank mount reward catalog missing");
   for(var v:rankArray){
    var o=v.getAsJsonObject();int era=o.get("era").getAsInt(),rank=o.get("rank").getAsInt();
    if(era<1||era>4||rank<1||rank>2)throw new IOException("invalid rank mount reward E"+era+"R"+rank);
    String name=o.get("name").getAsString();var rk=new RankKey(era,rank);
    if(rankCollected.containsKey(rk)||name.isBlank()||!names.add(name))throw new IOException("invalid/duplicate rank mount reward E"+era+"R"+rank);
    String type=o.get("type").getAsString();
    JsonElement ve=o.get("variant");String variant=ve==null||ve.isJsonNull()?null:ve.getAsString();
    if(!rankTemplates.add(type+"|"+Objects.toString(variant,"")))throw new IOException("duplicate rank mount type/variant E"+era+"R"+rank);
    rankCollected.put(rk,new RankRule(era,rank,name,template(o,"E"+era+"R"+rank)));
   }
   if(rankCollected.size()!=8)throw new IOException("rank mount reward catalog must contain exactly 8 entries");
   rules=List.copyOf(collected);
   rankRules=Map.copyOf(rankCollected);
  }
  Bukkit.getPluginManager().registerEvents(this,plugin);
 }

 private static MountTemplate template(JsonObject o,String id)throws IOException{
  try{
   String type=o.get("type").getAsString();
   JsonElement ve=o.get("variant");String variant=ve==null||ve.isJsonNull()?null:ve.getAsString();
   String name=o.get("name").getAsString();
   double speed=o.get("speed").getAsDouble(),jump=o.get("jump").getAsDouble();
   double targetHealth=o.get("targetHealth").getAsDouble(),nativeScore=o.get("nativeHealthScore").getAsDouble();
   if(type.isBlank()||name.isBlank()||(variant!=null&&variant.isBlank()))throw new IOException("blank field");
   if(!Double.isFinite(speed)||!Double.isFinite(jump)||speed<0||speed>100||jump<0||jump>100)throw new IOException("speed/jump out of range");
   if(!Double.isFinite(targetHealth)||targetHealth<HP_MIN||targetHealth>HP_MAX)throw new IOException("targetHealth out of range");
   double expected=(targetHealth-HP_MIN)/(HP_MAX-HP_MIN)*100.0;
   if(!Double.isFinite(nativeScore)||Math.abs(nativeScore-expected)>1e-9)throw new IOException("nativeHealthScore does not match targetHealth");
   return new MountTemplate(type,variant,name,speed,jump,nativeScore,null);
  }catch(RuntimeException ex){throw new IOException("invalid mount reward "+id,ex);}
 }

 private static String sha256Hex(String text){
  try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));}
  catch(java.security.GeneralSecurityException e){throw new IllegalStateException(e);}
 }
 /** Existing chapter key formula preserved byte-for-byte for already-earned chapter mounts. */
 private static String key(String season,PersistedMementoReceipt r){
  return "p3-mount-v1:"+sha256Hex(season+"|"+r.receiptId()+"|"+r.player());
 }
 /** Stable rank key: domain-separated season/receipt/player only; no name/slot/rank-label identity. */
 private static String rankKey(String season,String sourceReceiptId,UUID playerId){
  return "p3-rank-mount-v1:"+sha256Hex("rank-mount|"+season+"|"+sourceReceiptId+"|"+playerId);
 }
 private static String validatedRankKey(String activeSeason,UUID playerId,RankRule rule,OwnRankAward award){
  if(activeSeason==null||activeSeason.isBlank()||rule==null||award==null)return null;
  if((award.rank()!=1&&award.rank()!=2)||award.eraNumber()!=rule.era()||award.rank()!=rule.rank())return null;
  String receipt=award.sourceReceiptId()==null?"":award.sourceReceiptId();
  Matcher m=RANK_SOURCE_RECEIPT.matcher(receipt);
  if(!m.matches()||!activeSeason.equals(m.group(1)))return null;
  try{
   if(Integer.parseInt(m.group(2))!=rule.era()||Integer.parseInt(m.group(4))!=rule.rank())return null;
   if(!UUID.fromString(m.group(3)).equals(playerId))return null;
  }catch(IllegalArgumentException ex){return null;}
  return rankKey(activeSeason,receipt,playerId);
 }

 void reconcile(Player player,SeasonLedger sl){reconcile(player,sl,null);}
 void reconcile(Player player,SeasonLedger sl,EraRankRewardRuntime rankRuntime){
  if(closed||!Bukkit.isPrimaryThread()||!player.isOnline()||player.isOp()||sl.fault().isPresent())return;
  var api=NobleSteedsApiProvider.get().orElse(null);
  if(api==null||!NobleSteedsApi.API_VERSION.equals(api.version())||!api.capabilities().contains("persistent-rewards"))return;
  UUID playerId=player.getUniqueId();
  String season=sl.activeSeasonId();
  for(Rule rule:rules){
   var receipt=sl.mementoReceipt(rule.chapter(),playerId).orElse(null);
   if(receipt==null||receipt.status()!=ReceiptStatus.DONE||!receipt.player().equals(playerId)||!receipt.mementoId().equals(rule.mementoId()))continue;
   grant(api,playerId,key(season,receipt),rule.template(),rule.name(),"废土复兴·第"+rule.chapter()+"章","C"+rule.chapter());
  }
  if(rankRuntime==null||season==null||season.isBlank())return;
  for(OwnRankAward award:rankRuntime.ownAwards(playerId)){
   int rank=award.rank();if(rank!=1&&rank!=2)continue;
   RankRule rule=rankRules.get(new RankKey(award.eraNumber(),rank));if(rule==null)continue;
   String key=validatedRankKey(season,playerId,rule,award);if(key==null)continue;
   grant(api,playerId,key,rule.template(),rule.name(),"废土复兴·时代"+rule.era()+"第"+rule.rank()+"名","E"+rule.era());
  }
 }

 private void grant(NobleSteedsApi api,UUID playerId,String key,MountTemplate template,String name,String sourceLabel,String role){
  if(accepted.contains(key)||review.contains(key)||!inflight.add(key))return;
  try{
   api.grantMount(plugin,new RewardRequest(key,playerId,template,MountDestination.STORED,sourceLabel)).whenComplete((result,error)->{
    Runnable completion=()->{
     inflight.remove(key);if(closed)return;
     if(error!=null||result==null){plugin.getLogger().warning("[P3Mount] native delivery interrupted; retry same earned receipt on next reward view");return;}
     switch(result.status()){
      case SUCCESS,ALREADY_GRANTED -> {
       UUID mountId=result.mountId();
       boolean wasQueued=queued.remove(key);
       if(mountId==null){
        queued.add(key);
        plugin.getLogger().warning("[P3Mount] "+result.status()+" "+sourceLabel+" key="+key+" returned no mountId; identity pending for repeat same request on later claim/menu");
        if(result.status()==OperationResult.Status.SUCCESS)announce(playerId,key,"§a额外坐骑奖励到账："+name+"，打开 /ns storage 召出。");
       }else{
        mountIds.put(key,mountId);perks.put(mountId,new Perk(playerId,role));api.mount(mountId).ifPresent(m->lastStatus.put(mountId,m.status()));accepted.add(key);
        if(result.status()==OperationResult.Status.SUCCESS||wasQueued)announce(playerId,key,"§a额外坐骑奖励到账："+name+"，打开 /ns storage 召出。");
       }
      }
      case PENDING_CAPACITY -> {
       queued.add(key);
       announce(playerId,key,"§e坐骑奖励已进入原生待领队列："+name+"，打开 /ns storage 查看。");
      }
      case REVIEW_REQUIRED,REQUEST_CONFLICT,INVALID_STATS,INVALID_REQUEST -> {
       queued.remove(key);review.add(key);plugin.getLogger().warning("[P3Mount] "+result.status()+" "+sourceLabel+" for earned key "+key);
      }
      default -> plugin.getLogger().warning("[P3Mount] "+result.status()+"; original earned receipt retained, no new key generated.");
     }
    };
    if(Bukkit.isPrimaryThread())completion.run();else if(plugin.isEnabled())Bukkit.getScheduler().runTask(plugin,completion);
   });
  }catch(RuntimeException|LinkageError e){inflight.remove(key);plugin.getLogger().warning("[P3Mount] grant unavailable: "+e.getClass().getSimpleName());}
 }

 private void announce(UUID playerId,String key,String message){
  Player online=Bukkit.getPlayer(playerId);
  if(online!=null&&online.isOnline()&&announced.add(key))online.sendMessage(message);
 }

 /** Own-account chapter query. Returns only UUID learned from native SUCCESS/ALREADY_GRANTED for own DONE receipt. */
 Optional<UUID> ownChapterMountId(UUID ownPlayer,SeasonLedger sl,int chapter){
  if(ownPlayer==null||sl==null||sl.fault().isPresent())return Optional.empty();
  String season=sl.activeSeasonId();if(season==null||season.isBlank())return Optional.empty();
  for(Rule rule:rules){
   if(rule.chapter()!=chapter)continue;
   var receipt=sl.mementoReceipt(chapter,ownPlayer).orElse(null);
   if(receipt==null||receipt.status()!=ReceiptStatus.DONE||!ownPlayer.equals(receipt.player())||!rule.mementoId().equals(receipt.mementoId()))return Optional.empty();
   return Optional.ofNullable(mountIds.get(key(season,receipt)));
  }
  return Optional.empty();
 }

 /** Own-account rank query. Returns exact UUID only when rank 1/2 award is own durably applied receipt in active season and native returned SUCCESS/ALREADY_GRANTED. */
 Optional<UUID> ownRankMountId(UUID ownPlayer,SeasonLedger sl,EraRankRewardRuntime rankRuntime,int era,int rank){
  if(ownPlayer==null||sl==null||rankRuntime==null||sl.fault().isPresent()||(rank!=1&&rank!=2))return Optional.empty();
  RankRule rule=rankRules.get(new RankKey(era,rank));if(rule==null)return Optional.empty();
  String season=sl.activeSeasonId();if(season==null||season.isBlank())return Optional.empty();
  for(OwnRankAward award:rankRuntime.ownAwards(ownPlayer)){
   String key=validatedRankKey(season,ownPlayer,rule,award);
   if(key!=null){UUID id=mountIds.get(key);if(id!=null)return Optional.of(id);}
  }
  return Optional.empty();
 }

 /** Runtime lookup only from exact native logical reward ID and its original owner; ordinary tamed horses never match. */
 private Optional<Map.Entry<UUID,Perk>> perkFor(org.bukkit.entity.AbstractHorse h){
  if(closed||h.getOwner()==null)return Optional.empty();
  UUID owner=h.getOwner().getUniqueId();
  var api=NobleSteedsApiProvider.get().orElse(null);
  if(api==null)return Optional.empty();
  for(var m:api.mounts(owner)){
   var p=perks.get(m.mountId());
   if(p!=null&&p.owner().equals(owner)&&owner.equals(m.ownerId())&&"ACTIVE".equals(m.status())&&h.getUniqueId().equals(m.entityId()))return Optional.of(Map.entry(m.mountId(),p));
  }
  return Optional.empty();
 }
 private boolean terrain(String r){return r.equals("C11")||r.equals("E3")||r.equals("C15")||r.equals("E4");}
 private boolean heavy(String r){return r.equals("C12")||r.equals("E2");}
 private boolean speed(String r){return r.equals("C8")||r.equals("E4");}
 @org.bukkit.event.EventHandler(priority=org.bukkit.event.EventPriority.HIGHEST,ignoreCancelled=true)
 public void fall(org.bukkit.event.entity.EntityDamageEvent e){
  if(e.getCause()!=org.bukkit.event.entity.EntityDamageEvent.DamageCause.FALL||!(e.getEntity() instanceof org.bukkit.entity.AbstractHorse h))return;
  perkFor(h).ifPresent(x->{if(terrain(x.getValue().role()))e.setDamage(e.getDamage()*0.5);});
 }
 @org.bukkit.event.EventHandler(priority=org.bukkit.event.EventPriority.HIGHEST,ignoreCancelled=true)
 public void knock(io.papermc.paper.event.entity.EntityKnockbackEvent e){
  if(!(e.getEntity() instanceof org.bukkit.entity.AbstractHorse h))return;
  perkFor(h).ifPresent(x->{if(heavy(x.getValue().role()))e.setKnockback(e.getKnockback().clone().multiply(0.65));});
 }
 @org.bukkit.event.EventHandler(priority=org.bukkit.event.EventPriority.MONITOR,ignoreCancelled=true)
 public void ride(org.bukkit.event.vehicle.VehicleEnterEvent e){
  if(!(e.getVehicle() instanceof org.bukkit.entity.AbstractHorse h)||!(e.getEntered() instanceof Player rider)||rider.isOp()||rider.getGameMode()!=org.bukkit.GameMode.SURVIVAL)return;
  perkFor(h).ifPresent(x->{
   if(!rider.getUniqueId().equals(x.getValue().owner())||!speed(x.getValue().role()))return;
   long now=System.currentTimeMillis();
   if(now-lastBurst.getOrDefault(x.getKey(),0L)<60_000L||h.hasPotionEffect(org.bukkit.potion.PotionEffectType.SPEED))return;
   if(h.addPotionEffect(new org.bukkit.potion.PotionEffect(org.bukkit.potion.PotionEffectType.SPEED,120,0,false,false,true))){
    lastBurst.put(x.getKey(),now);
    rider.sendMessage("§b坐骑疾行：6秒短时加速（60秒冷却）。");
   }
  });
 }
 @org.bukkit.event.EventHandler
 public void changed(com.rismr1.noblesteeds.api.event.MountChangedEvent event){
  if(closed)return;var m=event.getMount();
  if(recovery!=null){if("DEAD".equals(m.status()))recovery.recordMountDeathEvent(m.mountId(),m.ownerId(),System.currentTimeMillis());else if("ACTIVE".equals(m.status()))recovery.recordMountAliveEvent(m.mountId(),m.ownerId());}
  if(!Bukkit.isPrimaryThread())return;var perk=perks.get(m.mountId());
  if(perk==null||!perk.owner().equals(m.ownerId()))return;
  String old=lastStatus.put(m.mountId(),m.status());
  if("ACTIVE".equals(m.status())&&old!=null&&!"ACTIVE".equals(old)){
   var e=Bukkit.getEntity(m.entityId());
   if(e instanceof org.bukkit.entity.AbstractHorse h&&!h.isDead()){
    org.bukkit.Particle particle=switch(perk.role()){case "C15","E4"->org.bukkit.Particle.SOUL;case "C11","E3"->org.bukkit.Particle.SNOWFLAKE;case "C5","C12","E2"->org.bukkit.Particle.ELECTRIC_SPARK;default->org.bukkit.Particle.CLOUD;};
    h.getWorld().spawnParticle(particle,h.getLocation().add(0,0.6,0),6,.25,.2,.25,0);
   }
  }
 }
 String displayName(int ch){return rules.stream().filter(r->r.chapter()==ch).map(Rule::name).findFirst().orElse("");}
 String rankDisplayName(int era,int rank){RankRule r=rankRules.get(new RankKey(era,rank));return r==null?"":r.name();}
 void close(){closed=true;accepted.clear();inflight.clear();review.clear();queued.clear();announced.clear();mountIds.clear();perks.clear();lastBurst.clear();lastStatus.clear();org.bukkit.event.HandlerList.unregisterAll(this);}
}
