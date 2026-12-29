package io.wasteland.progression;

import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.plugin.Plugin;

/**
 * P3-0A / P3-A Isolated Candidate: Conservative Non-OP Command Tree Filter.
 *
 * Strict guarantees:
 * 1. ONLY filters client-visible tab-completion roots via PlayerCommandSendEvent for non-OP players.
 * 2. NEVER unregisters commands, NEVER alters permissions, NEVER blocks direct command execution.
 * 3. Namespaced entries (containing ':') are ONLY hidden when the corresponding short command ALREADY
 *    exists in the player's command set — unique namespaced commands are NEVER dropped.
 * 4. Duplicate own aliases (e.g. handbook -> menu, worldquest -> wq) are ONLY hidden when their
 *    canonical short command exists in the player's command set.
 * 5. NEVER hides LandClaim (/claim, /unclaim, warps), TPA (/tpa, /tpaccept, /tpdeny, /tpcancel),
 *    Camp (/home, /sethome, /camp), or any useful vanilla/plugin commands.
 */
final class NonOpCommandTreeFilter implements Listener {
    private final boolean hideRedundantNamespaces;
    private final boolean hideDisabledTpHandlerEntries;
    private final Map<String, String> duplicateAliasToCanonical;

    NonOpCommandTreeFilter(
            boolean hideRedundantNamespaces,
            boolean hideDisabledTpHandlerEntries,
            Map<String, String> duplicateAliasToCanonical) {
        this.hideRedundantNamespaces = hideRedundantNamespaces;
        this.hideDisabledTpHandlerEntries = hideDisabledTpHandlerEntries;
        Map<String, String> clean = new LinkedHashMap<>();
        if (duplicateAliasToCanonical != null) {
            for (var e : duplicateAliasToCanonical.entrySet()) {
                if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isBlank()) {
                    clean.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().toLowerCase(Locale.ROOT));
                }
            }
        }
        this.duplicateAliasToCanonical = Map.copyOf(clean);
    }

    static NonOpCommandTreeFilter conservativeDefault() {
        return new NonOpCommandTreeFilter(
                true,
                true,
                Map.of("handbook", "menu", "worldquest", "wq")
        );
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onCommandSend(PlayerCommandSendEvent e) {
        Player p = e.getPlayer();
        if (p.isOp()) return;

        boolean hideDelHome = false;
        boolean hideDeathChest = false;
        boolean hideTphAdminRoot = false;
        if (hideDisabledTpHandlerEntries) {
            Plugin tp = Bukkit.getPluginManager().getPlugin("TPHandler");
            if (tp != null && tp.isEnabled()) {
                hideDelHome = !tp.getConfig().getBoolean("home.enabled", true);
                boolean hasDeathChestPlugin = Bukkit.getPluginManager().isPluginEnabled("DeathChest");
                boolean dcEnabled = hasDeathChestPlugin && tp.getConfig().getBoolean("deathchestTeleport.enabled", true);
                hideDeathChest = !dcEnabled;
                hideTphAdminRoot = !dcEnabled && !p.hasPermission("tphandler.admin");
            }
        }

        // Resolve real command identity before hiding any duplicate. A different plugin can own
        // the same bare root; a namespaced alternate must remain visible in that case.
        Set<String> proven = new HashSet<>();
        Set<String> roots = new HashSet<>();
        for (String raw : e.getCommands()) if (raw != null && !raw.contains(":")) roots.add(raw.toLowerCase(Locale.ROOT));
        try {
            var map = Bukkit.getCommandMap();
            for (String raw : e.getCommands()) {
                if (raw == null) continue;
                String name = raw.toLowerCase(Locale.ROOT);
                String other = name.contains(":") ? name.substring(name.indexOf(':') + 1) : duplicateAliasToCanonical.get(name);
                if (other == null || !roots.contains(other)) continue;
                var lhs = map.getCommand(name);
                var rhs = map.getCommand(other);
                if (lhs != null && lhs == rhs) proven.add(name);
            }
        } catch (RuntimeException | LinkageError ignored) { /* absence of proof means retain */ }
        filterCommands(
                e.getCommands(),
                false,
                p.hasPermission(MenuPolicy.PERM_MENU),
                hideRedundantNamespaces,
                hideDelHome,
                hideDeathChest,
                hideTphAdminRoot,
                duplicateAliasToCanonical, proven
        );
    }

    /** Pure Java helper so every positive/negative case is unit-testable without a live server. */
    static void filterCommands(
            Collection<String> commands,
            boolean isOp,
            boolean canUseMenu,
            boolean hideRedundantNamespaces,
            boolean hideDelHome,
            boolean hideDeathChest,
            boolean hideTphAdminRoot,
            Map<String, String> duplicateAliasToCanonical, Set<String> provenDuplicates) {
        if (isOp || commands == null || commands.isEmpty()) return;

        Set<String> plainRoots = new HashSet<>();
        for (String raw : commands) {
            if (raw != null && !raw.isBlank() && raw.indexOf(':') < 0) {
                plainRoots.add(raw.toLowerCase(Locale.ROOT));
            }
        }

        Iterator<String> it = commands.iterator();
        while (it.hasNext()) {
            String raw = it.next();
            if (raw == null || raw.isBlank()) continue;
            int colon = raw.indexOf(':');
            if (colon >= 0) {
                String ns = raw.substring(0, colon).toLowerCase(Locale.ROOT);
                String shortName = raw.substring(colon + 1).toLowerCase(Locale.ROOT);
                if (hideTphAdminRoot && ns.equals("tphandler")
                        && (shortName.equals("tphandler") || shortName.equals("tph"))) {
                    it.remove();
                    continue;
                }
                if (hideRedundantNamespaces) {
                    // Only hide namespaced entry when its short command exists (never drop unique commands).
                    if (plainRoots.contains(shortName) && provenDuplicates != null && provenDuplicates.contains(raw.toLowerCase(Locale.ROOT))) {
                        it.remove();
                    }
                }
                continue;
            }

            String cmd = raw.toLowerCase(Locale.ROOT);
            if (hideDelHome && cmd.equals("delhome")) {
                it.remove();
                continue;
            }
            if (hideDeathChest && cmd.equals("deathchest")) {
                it.remove();
                continue;
            }
            if (hideTphAdminRoot && (cmd.equals("tphandler") || cmd.equals("tph"))) {
                it.remove();
                continue;
            }
            if (!canUseMenu && (cmd.equals("menu") || cmd.equals("handbook"))) {
                it.remove();
                continue;
            }
            if (duplicateAliasToCanonical != null) {
                String canonical = duplicateAliasToCanonical.get(cmd);
                if (canonical != null && plainRoots.contains(canonical) && provenDuplicates != null && provenDuplicates.contains(cmd)) {
                    it.remove();
                }
            }
        }
    }
}
