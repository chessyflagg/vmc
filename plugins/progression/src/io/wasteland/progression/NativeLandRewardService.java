package io.wasteland.progression;

import io.wasteland.progression.season.*;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginIdentifiableCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** QA-only composition shell. Created ONLY by the existing typed service with its SAME ledger. */
final class NativeLandRewardService implements Listener, AutoCloseable {
    static final String CONFIG = SeasonPluginGate.CONFIG_QA_LAND_NATIVE;
    private final LandRewardRuntime runtime;
    private boolean closed;

    static boolean authorized(JavaPlugin p) {
        return SeasonPluginGate.isQaLandNativeAuthorized(p.getServer().getWorldContainer().toPath(),
                p.getServer().getPort(), p.getServer().getIp(),
                p.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_ACTIVE, false),
                p.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_SEASON_MUTATIONS, false),
                p.getConfig().getBoolean(SeasonPluginGate.CONFIG_QA_TYPED_REWARDS_OPTIN, false),
                p.getConfig().getBoolean(CONFIG, false));
    }
    NativeLandRewardService(JavaPlugin plugin, SeasonLedger season, AccountEntitlementLedger accounts,
                            java.util.function.BooleanSupplier typedHealthy) {
        this(plugin,season,accounts,typedHealthy,()->authorized(plugin),SeasonActorPolicy.qaOnly());
    }
    NativeLandRewardService(JavaPlugin plugin, SeasonLedger season, AccountEntitlementLedger accounts,
                            java.util.function.BooleanSupplier typedHealthy,
                            java.util.function.BooleanSupplier authorizedMode, SeasonActorPolicy actorPolicy) {
        if (!Bukkit.isPrimaryThread() || !authorizedMode.getAsBoolean() || !typedHealthy.getAsBoolean())
            throw new IllegalStateException("LAND_ACTIVATION_GATE_CLOSED");
        var adapter = new LandClaimPermissionAdapter(plugin, true);
        runtime = new LandRewardRuntime(season, accounts, adapter, new LandRewardRuntime.Scheduler() {
            public LandRewardRuntime.Task later(long ticks, Runnable work) {
                var task = Bukkit.getScheduler().runTaskLater(plugin, work, ticks); return task::cancel;
            }
            public LandRewardRuntime.Task repeat(long ticks, Runnable work) {
                var task = Bukkit.getScheduler().runTaskTimer(plugin, work, ticks, ticks); return task::cancel;
            }
        }, () -> Bukkit.isPrimaryThread() && authorizedMode.getAsBoolean() && typedHealthy.getAsBoolean(),
                actorPolicy::allowsSharedContributionIdentity,
                text -> plugin.getLogger().info("[P3-Land] " + text));
        try {
            Bukkit.getPluginManager().registerEvents(this, plugin);
            runtime.start(Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).toList());
        } catch (RuntimeException | LinkageError ex) { close(); throw ex; }
    }
    void contribution(Player p) {
        if (!closed && p != null && Bukkit.isPrimaryThread()) runtime.safeEntry(p.getUniqueId());
    }
    void settlementChanged() { if (!closed && Bukkit.isPrimaryThread()) runtime.settlementChanged(); }
    void status(CommandSender sender, String[] args) {
        if (!(sender instanceof Player p) || args == null || args.length != 1) {
            sender.sendMessage("仅支持玩家本人 /wq landstatus；无目标参数、开关或发奖功能。"); return;
        }
        runtime.refreshStatus(p.getUniqueId()); // projection refresh only; status never reserves a chapter
        sender.sendMessage(runtime.ownStatus(p.getUniqueId()));
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent e) { runtime.joined(e.getPlayer().getUniqueId()); }
    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent e) { runtime.quit(e.getPlayer().getUniqueId()); }

    // Resolve the actual registered plugin command, including namespaced aliases. Never intercept warp
    // arguments, cancel commands, dispatch commands or grant a player-supplied quantity.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void command(PlayerCommandPreprocessEvent e) {
        String text = e.getMessage();
        if (text == null || !text.startsWith("/")) return;
        String label = text.substring(1).split("\\s+", 2)[0];
        // Paper 26.4.1 registers this Brigadier plugin as PluginVanillaCommandWrapper,
        // which is PluginIdentifiableCommand but NOT Bukkit PluginCommand. Verify actual owner.
        var command = Bukkit.getCommandMap().getCommand(label.toLowerCase(java.util.Locale.ROOT));
        var nativePlugin = Bukkit.getPluginManager().getPlugin("LandClaimPlugin");
        if (nativePlugin != null && nativePlugin.isEnabled()
                && command instanceof PluginIdentifiableCommand identified
                && identified.getPlugin() == nativePlugin) contribution(e.getPlayer());
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void disabled(PluginDisableEvent e) {
        if ("LandClaimPlugin".equals(e.getPlugin().getName())) runtime.nativeUnavailable();
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void enabled(PluginEnableEvent e) {
        if ("LandClaimPlugin".equals(e.getPlugin().getName())) runtime.nativeAvailable();
    }
    @Override public void close() {
        if (closed) return;
        closed = true;
        HandlerList.unregisterAll(this);
        runtime.close(); // only our own tasks/attachments; typed service owns/then closes the ledger
    }
}
