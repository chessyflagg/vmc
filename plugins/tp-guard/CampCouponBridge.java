package io.wasteland.tpguard;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import io.wasteland.progression.api.AccountEntitlementService;
import io.wasteland.progression.season.AccountEntitlementLedger.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
/** Optional native account consumer. Proof saved WITH camp in player PDC. No grant or independent ledger. */
final class CampCouponBridge {
    static final EntitlementKind KIND=EntitlementKind.CAMP_RESET_COUPON;
    static final String PREFIX="camp_reset:";
    final Camp camp; final NamespacedKey marker;
    CampCouponBridge(Camp c){camp=c;marker=new NamespacedKey(c.plugin,"camp_coupon_pending_v1");}
    static String signature(String raw){
        try{return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((raw==null?"<none>":raw).getBytes(StandardCharsets.UTF_8))).substring(0,24);}
        catch(Exception ex){throw new IllegalStateException(ex);}
    }
    static String purpose(String oldRaw,String newRaw){return PREFIX+signature(oldRaw)+":"+signature(newRaw);}
    static boolean validPurpose(String s){return s!=null&&s.matches("camp_reset:[0-9a-f]{24}:[0-9a-f]{24}");}
    static String readMarker(Player p,NamespacedKey key){return p.getPersistentDataContainer().get(key,PersistentDataType.STRING);}
    void mark(Player p,String id){if(id==null)p.getPersistentDataContainer().remove(marker);else p.getPersistentDataContainer().set(marker,PersistentDataType.STRING,id);}
    AccountEntitlementService api(){var api=Bukkit.getServicesManager().load(AccountEntitlementService.class);return api!=null&&api.isLedgerAvailable()?api:null;}
    long balance(Player p){try{var a=api();return a==null?0:a.availableBalance(p.getUniqueId(),KIND);}catch(RuntimeException|LinkageError ex){return 0;}}
    // Returns false if a transaction cannot safely be reconciled. The original camp may still be shown but not mutated.
    boolean reconcile(Player p){
        String id=readMarker(p,marker);var a=api();
        if(a==null)return id==null;
        var v=a.viewOwnAccount(p.getUniqueId()).orElse(null);if(v==null)return id==null;
        var pending=v.pendingTransactions().stream().filter(t->t.kind()==KIND&&t.purpose().startsWith(PREFIX)).toList();
        if(pending.size()>1)return false;
        if(id==null&&pending.isEmpty())return true;
        var tx=id!=null?a.ownConsumeTransaction(id,p.getUniqueId()).orElse(null):pending.get(0);
        if(tx==null||tx.kind()!=KIND||tx.amount()!=1||!validPurpose(tx.purpose())||
                (!pending.isEmpty()&&!pending.get(0).txId().equals(tx.txId())))return false;
        String[] sig=tx.purpose().split(":",-1);String now=signature(camp.raw(p));
        if(id==null){
            if(tx.state()!=ConsumeTxState.PENDING||!now.equals(sig[1]))return false;
            p.saveData(); // ensure unchanged old state is durable before releasing reservation
            return a.releaseConsumableCoupon(tx.txId(),p.getUniqueId(),"camp_unapplied_recovery");
        }
        if(!now.equals(sig[2]))return false;
        if(tx.state()==ConsumeTxState.PENDING&&!a.commitConsumableCoupon(id,p.getUniqueId(),true))return false;
        else if(tx.state()==ConsumeTxState.RELEASED)return false;
        mark(p,null);p.saveData();return true;
    }
    boolean apply(Player p,CampState next){
        var a=api();if(a==null||!reconcile(p))return false;
        String old=camp.raw(p),newRaw=next.encode(),id="camp-"+UUID.randomUUID();
        var reserve=a.reserveConsumableCoupon(id,p.getUniqueId(),KIND,1,purpose(old,newRaw));
        if(reserve==null||reserve.outcome()!=ReserveOutcome.RESERVED)return false;
        // Reserve first. Persist exact next camp & receipt proof together before committing the coupon.
        try{mark(p,id);camp.save(p,next);}
        catch(RuntimeException|LinkageError ex){
            // If re-saving the old camp fails, do NOT release; cold read can distinguish exact states.
            camp.raw(p,old);mark(p,null);
            try{p.saveData();a.releaseConsumableCoupon(id,p.getUniqueId(),"camp_save_failed");}
            catch(RuntimeException|LinkageError recovery){camp.plugin.getLogger().warning("camp coupon rollback needs reconciliation");}
            return false;
        }
        if(!a.commitConsumableCoupon(id,p.getUniqueId(),true)){
            camp.plugin.getLogger().warning("camp coupon commit pending txId="+id);return false;
        }
        try{mark(p,null);p.saveData();}catch(RuntimeException ex){camp.plugin.getLogger().warning("camp coupon marker cleanup pending txId="+id);}
        return true;
    }
}