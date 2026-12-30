package io.wasteland.progression;

import de.oliver.fancynpcs.api.FancyNpcsPlugin;
import de.oliver.fancynpcs.api.Npc;
import de.oliver.fancynpcs.api.NpcData;
import de.oliver.fancynpcs.api.events.NpcInteractEvent;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Isolated FancyNpcs 2.13.0 native event bridge (loaded only when FancyNpcs plugin is enabled).
 *
 * Threading & identity hardening:
 * - Verified via javap on FancyNpcs 2.13.0: NpcInteractEvent extends sync Event() and is fired on
 *   Paper's primary thread by Npc.interact(). If ever invoked off-thread, safely marshals immutable
 *   (playerUuid, npcId) onto the main thread via Bukkit scheduler and re-verifies live Player & NpcManager.
 * - Verifies `FancyNpcsPlugin.get().getNpcManager().getNpcById(npcId) == npc` so unregistered or
 *   spoofed events are rejected.
 */
final class Era1FancyNpcsBridgeListener implements Listener {
    private final JavaPlugin plugin;
    private final NativeEra1C1Service service;

    Era1FancyNpcsBridgeListener(JavaPlugin plugin, NativeEra1C1Service service) {
        this.plugin = plugin;
        this.service = service;
    }

    /**
     * Invoked solely by RegionManager for an event it received uncancelled and then
     * cancelled to suppress stock NPC actions. Ordinary foreign cancellations stay ignored.
     */
    boolean onRegionOwnedInteract(NpcInteractEvent event) {
        if (!Bukkit.isPrimaryThread() || !event.isCancelled()) return false;
        Player player=event.getPlayer();
        Npc npc=event.getNpc();
        if (player==null || npc==null || npc.getData()==null) return false;
        var data=npc.getData();
        String id=data.getId();
        var api=FancyNpcsPlugin.get();
        if (id==null || api==null || api.getNpcManager()==null || api.getNpcManager().getNpcById(id)!=npc) return false;
        if (!service.matchesOpenRegionNpc(player,id,data.getLocation())) return false;
        if (service.regionNpcActorAllowed(player)) dispatchOnMainThread(player,npc,id,true);
        player.sendMessage(net.kyori.adventure.text.Component.text("【世界任务】下一步：",net.kyori.adventure.text.format.NamedTextColor.GREEN)
            .append(net.kyori.adventure.text.Component.text("[查看当前目标]",net.kyori.adventure.text.format.NamedTextColor.AQUA)
                .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/menu world")))
            .append(net.kyori.adventure.text.Component.text("  [区域复兴]",net.kyori.adventure.text.format.NamedTextColor.GRAY)
                .clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/menu regions"))));
        return true;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onNpcInteract(NpcInteractEvent event) {
        Player player = event.getPlayer();
        Npc npc = event.getNpc();
        if (player == null || npc == null || npc.getData() == null) return;
        String npcId = npc.getData().getId();
        UUID playerUuid = player.getUniqueId();
        if (npcId == null || npcId.isBlank()) return;

        if (Bukkit.isPrimaryThread()) {
            dispatchOnMainThread(player, npc, npcId,true);
        } else {
            // Safe off-thread fallback: marshal immutable IDs to primary thread and re-verify live objects
            Bukkit.getScheduler().runTask(plugin, () -> {
                Player livePlayer = Bukkit.getPlayer(playerUuid);
                if (livePlayer == null || !livePlayer.isOnline()) return;
                FancyNpcsPlugin api = FancyNpcsPlugin.get();
                if (api == null || api.getNpcManager() == null) return;
                Npc liveNpc = api.getNpcManager().getNpcById(npcId);
                if (liveNpc == null || liveNpc.getData() == null) return;
                dispatchOnMainThread(livePlayer, liveNpc, npcId,false);
            });
        }
    }

    // FancyNpcs 2.13.0 NpcData generated persistent id = UUID.randomUUID().toString();
    // NpcManager uses that exact id as map key and serializes/reloads it. Creator is not NPC identity.
    static UUID persistentUuid(String id, boolean nativeRegisteredSync){
        if(!nativeRegisteredSync||id==null)return null;
        try{UUID u=UUID.fromString(id);return u.toString().equals(id)?u:null;}catch(IllegalArgumentException e){return null;}
    }
    private void dispatchOnMainThread(Player player, Npc npc, String npcId, boolean originalSync) {
        FancyNpcsPlugin api = FancyNpcsPlugin.get();
        boolean registered = api != null
                && api.getNpcManager() != null
                && api.getNpcManager().getNpcById(npcId) == npc;
        NpcData data = npc.getData();
        Location npcLoc = data.getLocation();
        if (npcLoc == null || npcLoc.getWorld() == null) return;
        UUID persistentNpcUuid=persistentUuid(data.getId(),originalSync&&registered&&npcId.equals(data.getId()));
        service.handleNativeNpcInteract(player, registered, data.getName(), npcId, persistentNpcUuid, npcLoc);
    }
}
