package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.api.events.AsyncMachineOperationFinishEvent;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.operations.FuelOperation;
import io.wasteland.progression.era2.Era2C6Engine;
import io.wasteland.progression.era2.Era2C6Evidence.CoalBurnOperation;
import io.wasteland.progression.era2.Era2C6Models;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Root-owned real Slimefun COAL_GENERATOR finish-event bridge for the isolated C6 native slice.
 *
 * <p>Verified on the deployed Slimefun 4.1.86: a coal generator finishes a
 * {@link FuelOperation} (not a {@code CraftingOperation}) and fires {@link AsyncMachineOperationFinishEvent}
 * with {@code getIngredient()}, {@code getResult()} (may be {@code null}), {@code getProgress()},
 * {@code getTotalTicks()} and {@code isFinished()}. Only completed operations whose real ingredient is exactly
 * one vanilla {@code COAL} or {@code CHARCOAL} are copied. Other fuels, partial/aborted operations, arbitrary amounts,
 * machine item ids other than {@code COAL_GENERATOR}, and any player/operator identity are rejected here.
 *
 * <p>Hard async boundary: this listener copies ONLY immutable identifiers, coordinates and the fixed fuel id
 * into an immutable {@link CoalBurnOperation}. It never opens a chunk/inventory, reads a Player, inspects block
 * storage, touches the SeasonLedger or grants progress. All live world/machine/network/team/license checks happen
 * later on the primary thread inside {@code SeasonC6RuntimeSupport}. The bridge never calls
 * {@code EnergyNet.getNetworkFromLocationOrCreate} and never mutates generator output or charge.
 *
 * <p>Deduplication uses the identity of the same completed operation object (identity-keyed weak map, the same
 * pattern as the C5 bridge) so a re-fired event for the same operation object can never produce a second credit.
 */
final class SeasonC6MachineBridge implements Listener, AutoCloseable {
    private static final int MAX_COORD = 30_000_000;

    private final SeasonC6RuntimeSupport support;
    private final OperationIdentityTokens operationTokens = new OperationIdentityTokens();
    private volatile boolean closed;

    SeasonC6MachineBridge(JavaPlugin plugin, SeasonC6RuntimeSupport support) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.support = Objects.requireNonNull(support, "support");
        Objects.requireNonNull(plugin, "plugin").getServer().getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRealFinish(AsyncMachineOperationFinishEvent event) {
        if (closed || support == null || event == null || !support.acceptsAsyncC6Events()) return;
        try {
            if (!(event.getProcessor().getOwner() instanceof SlimefunItem sf)) return;
            String machineId = sf.getId();
            if (!Era2C6Models.MACHINE_COAL_GENERATOR.equals(machineId)) return;
            // FuelOperation is the real COAL_GENERATOR operation type; never cast it to CraftingOperation.
            if (!(event.getOperation() instanceof FuelOperation op)) return;
            if (!op.isFinished()) return;
            int progress = op.getProgress();
            int totalTicks = op.getTotalTicks();
            // Read-only copy of the real consumed ingredient; getResult() may be null and is never used for credit.
            ItemStack ingredient = op.getIngredient();
            if (ingredient == null || ingredient.hasItemMeta() || ingredient instanceof io.github.thebusybiscuit.slimefun4.api.items.SlimefunItemStack) return;
            String fuelItemId = ingredient == null || ingredient.getType() == null
                    ? "" : ingredient.getType().name();
            int fuelAmount = ingredient == null ? 0 : ingredient.getAmount();
            var pos = event.getPosition();
            if (pos == null || pos.getWorld() == null) return;
            if (!support.acceptsC6CoalFacility(pos.getWorld().getName(), pos.getX(), pos.getY(), pos.getZ(), machineId)) return;

            // Same completed operation object -> same token; a replayed event for that object is dropped here.
            String token = operationTokens.claimToken(op);
            if (token == null) return;

            long now = System.currentTimeMillis();
            CoalBurnOperation operation = coalBurnOperation(
                    pos.getWorld().getName(), pos.getX(), pos.getY(), pos.getZ(),
                    machineId, token, fuelItemId, fuelAmount, progress, totalTicks, now);
            if (operation == null) return;
            support.acceptAsyncC6Operation(operation); // bounded queue only; no ledger/world/player access here
        } catch (RuntimeException | LinkageError ignored) {
            // Fail closed: a broken/hostile event never falls back to a synthetic grant.
        }
    }

    /**
     * Pure qualification of the measured native coal-generation completion. Returns null for anything that is
     * not a finished COAL_GENERATOR FuelOperation that consumed exactly one vanilla COAL or CHARCOAL.
     */
    static CoalBurnOperation coalBurnOperation(
            String worldName, int x, int y, int z, String machineId, String operationId,
            String fuelItemId, int fuelAmount, int progress, int totalTicks, long observedEpochMs) {
        String world = worldName == null ? "" : worldName.trim();
        String machine = machineId == null ? "" : machineId.trim().toUpperCase(Locale.ROOT);
        String token = operationId == null ? "" : operationId.trim();
        String fuel = fuelItemId == null ? "" : fuelItemId.trim().toUpperCase(Locale.ROOT);
        if (world.isEmpty() || world.length() > 64) return null;
        if (!Era2C6Models.MACHINE_COAL_GENERATOR.equals(machine)) return null;
        if (!token.matches("[A-Za-z0-9_.:-]{1,96}")) return null;
        if (!Era2C6Engine.validCoalFuelId(fuel) || fuelAmount != 1) return null;
        if (progress < totalTicks || totalTicks <= 0) return null;
        if (observedEpochMs <= 0L) return null;
        if (Math.abs((long) x) > MAX_COORD || Math.abs((long) y) > MAX_COORD || Math.abs((long) z) > MAX_COORD) {
            return null;
        }
        return new CoalBurnOperation(world, x, y, z, machine, Era2C6Models.EVENT_SOURCE, token, fuel, observedEpochMs);
    }

    @Override
    public void close() {
        closed = true;
        operationTokens.clear();
        HandlerList.unregisterAll(this);
    }

    /**
     * Identity-keyed weak token map (no strong retention of finished operations). Two distinct objects are never
     * merged even if they happen to be {@code equals()}, and the exact same object can only be claimed once.
     */
    static final class OperationIdentityTokens {
        private final Map<IdentityWeakKey, String> tokens = new HashMap<>();

        synchronized String claimToken(Object operation) {
            if (operation == null) return null;
            prune();
            IdentityWeakKey probe = new IdentityWeakKey(operation);
            if (tokens.containsKey(probe)) return null;
            String token = "fuel-" + UUID.randomUUID();
            tokens.put(new IdentityWeakKey(operation), token);
            return token;
        }

        synchronized int size() {
            prune();
            return tokens.size();
        }

        synchronized void clear() {
            tokens.clear();
        }

        private void prune() {
            Iterator<Map.Entry<IdentityWeakKey, String>> it = tokens.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getKey().get() == null) it.remove();
            }
        }

        private static final class IdentityWeakKey extends WeakReference<Object> {
            private final int hash;

            IdentityWeakKey(Object referent) {
                super(referent);
                this.hash = System.identityHashCode(referent);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object other) {
                if (this == other) return true;
                if (!(other instanceof IdentityWeakKey key)) return false;
                Object mine = get();
                return mine != null && mine == key.get();
            }
        }
    }
}
