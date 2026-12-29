package io.wasteland.progression;

import com.xzavier0722.mc.plugin.slimefun4.storage.util.StorageCacheUtils;
import com.xzavier0722.mc.plugin.slimefun4.storage.controller.SlimefunBlockData;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import io.github.thebusybiscuit.slimefun4.libraries.dough.protection.Interaction;
import io.github.thebusybiscuit.slimefun4.libraries.dough.protection.ProtectionManager;
import io.github.thebusybiscuit.slimefun4.libraries.dough.protection.ProtectionModule;
import org.ayosynk.landClaimPlugin.api.LandClaimAPI;
import org.ayosynk.landClaimPlugin.managers.BlockPermissionResolver;
import org.ayosynk.landClaimPlugin.managers.WildernessProtection;
import org.ayosynk.landClaimPlugin.models.BlockPermission;
import org.ayosynk.landClaimPlugin.models.ClaimProfile;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

/**
 * Maps Dough's block operations to the installed LandClaim plugin's own flags.
 * No additional permission grants, configuration, world writes or periodic scans.
 * Register once on a full server start; Dough has no public unregister operation.
 */
final class P4LandClaimProtectionBridge {
    private static final String LANDCLAIM = "LandClaimPlugin";
    private static final String SLIMEFUN = "Slimefun";
    private static ProtectionManager installedManager;
    private static Module installedModule;

    private P4LandClaimProtectionBridge() {}

    static synchronized boolean install(JavaPlugin owner) {
        if (owner == null || !Bukkit.isPrimaryThread()) return false;
        try {
            if (isInstalled()) return true;
            // Do not attach a second module to a manager with an invalid existing registration.
            if (installedManager != null) return false;
            PluginManager plugins = Bukkit.getPluginManager();
            Plugin land = plugins.getPlugin(LANDCLAIM);
            if (land == null || !land.isEnabled() || !plugins.isPluginEnabled(SLIMEFUN)
                || LandClaimAPI.getInstance() == null) return false;
            ProtectionManager manager = Slimefun.getProtectionManager();
            if (manager == null) return false;
            Module module = new Module(land);
            manager.registerModule(plugins, LANDCLAIM, actual -> {
                if (actual != land) throw new IllegalStateException("LandClaim instance changed");
                return module;
            });
            // Dough calls load(), adds the module to its set, then calls getName() to log it.
            // Its public registration method returns void and internally logs registration errors.
            if (!module.loaded || !module.announced) return false;
            installedManager = manager;
            installedModule = module;
            return true;
        } catch (RuntimeException | LinkageError error) {
            owner.getLogger().log(Level.WARNING, "P4 LandClaim block permission integration unavailable", error);
            return false;
        }
    }

    static synchronized boolean isInstalled() {
        try {
            return installedManager != null && installedModule != null && installedModule.loaded
                && installedModule.announced && installedModule.land.isEnabled()
                && Bukkit.getPluginManager().isPluginEnabled(SLIMEFUN)
                && Slimefun.getProtectionManager() == installedManager
                && LandClaimAPI.getInstance() != null;
        } catch (RuntimeException | LinkageError error) {
            return false;
        }
    }

    private static final class Module implements ProtectionModule {
        private final Plugin land;
        private final AtomicBoolean warned = new AtomicBoolean();
        private boolean loaded;
        private boolean announced;

        Module(Plugin land) {
            this.land = land;
        }

        @Override public void load() {
            if (!land.isEnabled() || LandClaimAPI.getInstance() == null)
                throw new IllegalStateException("LandClaim not ready");
            loaded = true;
        }

        @Override public Plugin getPlugin() { return land; }

        @Override public String getName() {
            if (loaded) announced = true;
            return "LandClaimPlugin (Wasteland block permissions)";
        }

        @Override public boolean hasPermission(OfflinePlayer actor, Location location, Interaction action) {
            // Entity / PvP interactions remain with their existing native handlers.
            if (action == null) return false;
            if (action != Interaction.BREAK_BLOCK && action != Interaction.PLACE_BLOCK
                && action != Interaction.INTERACT_BLOCK) return true;
            try {
                if (!Bukkit.isPrimaryThread() || actor == null || location == null || !land.isEnabled())
                    return false;
                LandClaimAPI api = LandClaimAPI.getInstance();
                World world = location.getWorld();
                if (api == null || world == null || !world.isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4))
                    return false;
                Player online = actor.getPlayer();
                if (online != null && online.hasPermission("landclaim.admin")) return true;
                String flag = switch (action) {
                    case BREAK_BLOCK -> "BLOCK_BREAK";
                    case PLACE_BLOCK -> "BLOCK_PLACE";
                    case INTERACT_BLOCK -> interactionFlag(location);
                    default -> throw new IllegalStateException("Unexpected block action " + action);
                };
                // Native LandClaim intentionally leaves unclassified ordinary block interactions alone.
                if (flag == null) return true;
                ClaimProfile claim = api.getClaimAt(world.getName(), location.getBlockX() >> 4, location.getBlockZ() >> 4);
                if (claim != null) return api.hasPermission(claim, actor.getUniqueId(), flag);
                return !WildernessProtection.isDenied(world, online, flag);
            } catch (RuntimeException | LinkageError error) {
                // Dough itself logs and continues after a module exception. Keep known block
                // operations safely stopped if the native API is temporarily unavailable.
                if (warned.compareAndSet(false, true)) {
                    land.getLogger().log(Level.WARNING, "P4 LandClaim block permission check unavailable", error);
                }
                return false;
            }
        }

        private String interactionFlag(Location location) {
            BlockPermission vanilla = BlockPermissionResolver.resolve(location.getBlock());
            if (vanilla != null) return vanilla.getFlag();
            // A registered native menu preset also identifies a cold, not-yet-loaded
            // machine inventory without requesting a storage load merely to classify it.
            SlimefunBlockData data = StorageCacheUtils.getBlock(location);
            if (data != null) {
                if (BlockMenuPreset.getPreset(data.getSfId()) != null)
                    return BlockPermission.CONTAINERS.getFlag();
                return BlockPermission.WORKSTATIONS.getFlag();
            }
            if (StorageCacheUtils.getUniversalMenu(location.getBlock()) != null)
                return BlockPermission.CONTAINERS.getFlag();
            if (StorageCacheUtils.hasUniversalBlock(location) || StorageCacheUtils.hasSlimefunBlock(location))
                return BlockPermission.WORKSTATIONS.getFlag();
            return null;
        }
    }
}
