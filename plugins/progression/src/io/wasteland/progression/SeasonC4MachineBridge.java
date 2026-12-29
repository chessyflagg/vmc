package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.api.events.AsyncMachineOperationFinishEvent;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.operations.CraftingOperation;
import io.wasteland.progression.season.SeasonModels.AsyncMachineSnapshot;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.IdentityHashMap;
import java.util.Objects;

/** Root-owned real Slimefun finish-event bridge. No public grant, no async world access or ledger mutation. */
final class SeasonC4MachineBridge implements Listener, NativeEra1C1Service.C4MachineSource, AutoCloseable {
    private final NativeEra1C1Service nativeService;
    private final IdentityHashMap<AsyncMachineSnapshot, Long> observed = new IdentityHashMap<>();
    private volatile boolean closed;
    SeasonC4MachineBridge(JavaPlugin plugin, NativeEra1C1Service nativeService) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.nativeService=Objects.requireNonNull(nativeService);
        nativeService.bindC4MachineSource(this);
        plugin.getServer().getPluginManager().registerEvents(this,plugin);
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void onRealFinish(AsyncMachineOperationFinishEvent event) {
        if(closed || !nativeService.isC4NativeEnabled() || event==null) return;
        try {
            if (!(event.getProcessor().getOwner() instanceof SlimefunItem sf)
                    || !"ELECTRIC_FURNACE".equals(sf.getId())
                    || !(event.getOperation() instanceof CraftingOperation op) || !op.isFinished()) return;
            var pos=event.getPosition();
            if(pos==null || pos.getWorld()==null) return;
            // Item type/count and immutable coordinates only. Never open a chunk/inventory, query player or write ledger here.
            ItemStack output=null;
            for(ItemStack s:op.getResults()) if(s!=null && !s.getType().isAir() && s.getAmount()>0){output=s;break;}
            if(output==null) return;
            long now=System.currentTimeMillis();
            AsyncMachineSnapshot snap=new AsyncMachineSnapshot(pos.getWorld().getName(),pos.getX(),pos.getY(),pos.getZ(),
                    sf.getId(),output.getType().name(),output.getAmount(),now);
            synchronized(observed) {
                observed.entrySet().removeIf(e->now-e.getValue()>5000L);
                if(closed || observed.size()>=128) return;
                observed.put(snap,now);
            }
            if(!nativeService.acceptC4AsyncMachineSnapshot(this,snap)) synchronized(observed){observed.remove(snap);}
        } catch(RuntimeException|LinkageError ignored) { /* Fail closed; no synthetic fallback. */ }
    }
    @Override public boolean verifySuccessOnMainThread(AsyncMachineSnapshot snapshot) {
        if(closed||!Bukkit.isPrimaryThread()||snapshot==null)return false;
        Long ts;
        synchronized(observed){ts=observed.remove(snapshot);}
        long now=System.currentTimeMillis();
        if(ts==null||now<ts||now-ts>5000L)return false;
        var world=Bukkit.getWorld(snapshot.worldName());
        if(world==null||!world.isChunkLoaded(snapshot.blockX()>>4,snapshot.blockZ()>>4))return false;
        var block=world.getBlockAt(snapshot.blockX(),snapshot.blockY(),snapshot.blockZ());
        try{
            if(com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.isBlockPendingRemove(block))return false;
            SlimefunItem sf=com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils.getSlimefunItem(block.getLocation());
            if(sf==null)sf=me.mrCookieSlime.Slimefun.api.BlockStorage.check(block);
            if(sf==null){String id=me.mrCookieSlime.Slimefun.api.BlockStorage.checkID(block);if(id!=null)sf=SlimefunItem.getById(id);}
            return sf!=null && "ELECTRIC_FURNACE".equals(sf.getId()) &&
                    sf.getId().equals(snapshot.machineSlimefunId());
        }catch(RuntimeException|LinkageError ex){return false;}
    }
    @Override public void close(){closed=true;HandlerList.unregisterAll(this);synchronized(observed){observed.clear();}}
}
