package io.wasteland.progression.qa;

import io.wasteland.progression.season.SeasonPluginGate;
import org.ayosynk.landClaimPlugin.LandClaimPlugin;
import org.bukkit.Bukkit;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;

/** TEST SOURCE ONLY. Root may call from its EXISTING isolated QA harness; no plugin/command installed.
 * Never include tests/qa in the production JAR. No ledger, grant, native DB, bonus setter or warp API.
 */
public final class LandPermissionFixture implements AutoCloseable {
    public enum Subject { WARP1, WARP2 }
    public enum Action { READ, NODE14_TRUE, NODE14_FALSE, CLEAR }
    private record Owned(Player player, PermissionAttachment attachment) {}
    private final JavaPlugin qaOwner;
    private final Map<UUID, Owned> own = new HashMap<>();
    private boolean closed;
    public LandPermissionFixture(JavaPlugin existingQaOwner) { qaOwner=Objects.requireNonNull(existingQaOwner); }

    /** Console-only fixed identities + fixed permission value, not UUID+quantity or a grant interface. */
    public String execute(ConsoleCommandSender console, Subject subject, Action action) {
        Objects.requireNonNull(console); Objects.requireNonNull(subject); Objects.requireNonNull(action);
        if (closed || !Bukkit.isPrimaryThread() || !qaOwner.isEnabled()) throw new IllegalStateException("QA_CLOSED");
        var server=qaOwner.getServer();
        if (!SeasonPluginGate.isQaTypedRewardsAuthorized(server.getWorldContainer().toPath(),server.getPort(),
                server.getIp(),true,true,true)) throw new IllegalStateException("NOT_ISOLATED_QA");
        var progression=server.getPluginManager().getPlugin("WastelandProgression");
        JavaPlugin p3 = progression instanceof JavaPlugin p ? p : null;
        if (p3 == null || !p3.isEnabled()
                || !p3.getConfig().getBoolean("qa-season-active",false)
                || !p3.getConfig().getBoolean("qa-season-mutations",false)
                || !p3.getConfig().getBoolean("qa-typed-rewards-enabled",false)
                || !p3.getConfig().getBoolean("qa-land-native-enabled",false)) throw new IllegalStateException("P3_GATE_CLOSED");
        UUID id=subject==Subject.WARP1 ? io.wasteland.progression.season.QaSeasonFixtureBuilder.QA_P3_WARP1
                : io.wasteland.progression.season.QaSeasonFixtureBuilder.QA_P3_WARP2;
        Player player=Bukkit.getPlayer(id);
        if(player==null||!player.isOnline()||player.isOp()||player.hasPermission("landclaim.admin"))
            throw new IllegalStateException("SYNTHETIC_NON_ADMIN_ONLINE_REQUIRED");
        var raw=Bukkit.getPluginManager().getPlugin("LandClaimPlugin");
        if(!(raw instanceof LandClaimPlugin)) throw new IllegalStateException("NATIVE_UNAVAILABLE");
        LandClaimPlugin lc=(LandClaimPlugin)raw;
        if(!lc.isEnabled()||!"4.0.2".equals(lc.getPluginMeta().getVersion()))
            throw new IllegalStateException("NATIVE_UNAVAILABLE");
        // The read itself must not load cache / create rows.
        var cache=lc.getCacheManager().getPlayerCache().getIfPresent(id);
        if(cache==null)throw new IllegalStateException("CACHE_PENDING");
        if(action!=Action.READ) {
            clear(id);
            if(action!=Action.CLEAR) {
                var attachment=player.addAttachment(qaOwner);
                own.put(id,new Owned(player,attachment));
                attachment.setPermission("landclaim.limit.14",action==Action.NODE14_TRUE);
                player.recalculatePermissions();
            }
        }
        int byPlayer=lc.getClaimManager().getClaimLimit(player), byUuid=lc.getClaimManager().getClaimLimit(id);
        if(lc.getCacheManager().getPlayerCache().getIfPresent(id)!=cache)
            throw new IllegalStateException("CACHE_CHANGED");
        return subject+" action="+action+" config="+lc.getConfigManager().getPluginConfig().limits.chunkClaimLimit
                +" bonus="+cache.getBonusClaimBlocks()+" playerLimit="+byPlayer+" uuidLimit="+byUuid;
    }
    private void clear(UUID id) {
        var o=own.get(id);if(o==null)return;
        o.player().removeAttachment(o.attachment());o.player().recalculatePermissions();own.remove(id);
    }
    /** Root's existing QA harness calls this on disable; never removes P3 or external attachments. */
    public void close() {
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("PRIMARY_THREAD_REQUIRED");
        closed=true;
        for(UUID id:List.copyOf(own.keySet()))clear(id);
    }
}
