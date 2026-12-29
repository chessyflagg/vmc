package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.api.events.AsyncMachineOperationFinishEvent;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.operations.CraftingOperation;
import io.wasteland.progression.era2.Era2C5Models;
import io.wasteland.progression.era2.Era2C5Models.C5MachineSnapshot;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Root-owned real Slimefun finish-event bridge for the isolated C5 native slice.
 *
 * <p>Hard async boundary: this listener copies ONLY immutable evidence (machine ID, block coordinates,
 * frozen material/count lists, timestamp, random dedup token) from the finished operation. It never opens
 * a chunk/inventory, reads a Player, inspects block storage, touches the SeasonLedger or grants progress.
 * All world/block-storage/team/recipe/ledger checks happen later on the primary thread.
 *
 * <p>Only ELECTRIC_FURNACE and ELECTRIC_ORE_GRINDER events are considered. Output-only events without
 * independently extracted input evidence are dropped (fail-closed) because output movement/re-insertion
 * must never be able to score. The event carries no operator; attribution happens strictly through the
 * explicitly registered team facility representative in the engine.
 */
final class SeasonC5MachineBridge implements Listener, AutoCloseable {
    private final SeasonC5RuntimeSupport support;
    private final java.util.Map<CraftingOperation,String> operationTokens = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private volatile boolean closed;

    SeasonC5MachineBridge(JavaPlugin plugin, SeasonC5RuntimeSupport support) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.support = java.util.Objects.requireNonNull(support, "support");
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRealFinish(AsyncMachineOperationFinishEvent event) {
        if (closed || support == null || event == null || !support.acceptsAsyncC5Events()) return;
        try {
            if (!(event.getProcessor().getOwner() instanceof SlimefunItem sf)) return;
            String machineId = sf.getId();
            if (!Era2C5Models.MACHINE_ELECTRIC_FURNACE.equals(machineId)
                    && !Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER.equals(machineId)) return;
            if (!(event.getOperation() instanceof CraftingOperation op) || !op.isFinished()) return;
            var pos = event.getPosition();
            if (pos == null || pos.getWorld() == null) return;
            if (!support.acceptsC5Facility(pos.getWorld().getName(), pos.getX(), pos.getY(), pos.getZ(), machineId)) return;

            // Immutable copies only: never retain ItemStack, Player, Block, World or scheduler objects.
            Optional<List<RecipeItem>> outputsOpt = C5OperationEvidenceExtractor.ItemEvidence.copyStacks(op.getResults());
            if (outputsOpt.isEmpty()) return;
            Optional<List<RecipeItem>> inputsOpt = support.extractC5RecipeInputs(op);
            if (inputsOpt == null || inputsOpt.isEmpty()) return; // fail closed: no guessed inputs, no output-only credit
            String token = operationTokens.computeIfAbsent(op, ignored -> UUID.randomUUID().toString());
            long now = System.currentTimeMillis();
            C5MachineSnapshot snapshot = new C5MachineSnapshot(
                    pos.getWorld().getName(), pos.getX(), pos.getY(), pos.getZ(),
                    machineId, token, now, inputsOpt.get(), outputsOpt.get());
            support.acceptAsyncC5Snapshot(snapshot); // bounded queue only; no ledger/world access here
        } catch (RuntimeException | LinkageError ignored) {
            // Fail closed: a broken/hostile event never falls back to a synthetic grant.
        }
    }

    @Override
    public void close() {
        closed = true;
        operationTokens.clear();
        HandlerList.unregisterAll(this);
    }
}
