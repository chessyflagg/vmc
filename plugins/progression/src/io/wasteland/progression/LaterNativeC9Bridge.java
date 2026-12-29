package io.wasteland.progression;

import io.github.thebusybiscuit.slimefun4.api.events.AsyncMachineOperationFinishEvent;
import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;
import io.github.thebusybiscuit.slimefun4.implementation.operations.CraftingOperation;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import io.wasteland.progression.era3.Era3C9Evidence.MachineFinishSnapshot;
import io.wasteland.progression.era3.Era3C9Models;
import io.wasteland.progression.later.LaterChapterModels;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Narrow real Slimefun finish-event bridge for the C9 TEAM_PRODUCTION_ORDER goals of the shared C9-C16
 * runtime. It mirrors the already verified C5 bridge contract: async-safe immutable copy only, exact
 * real machine ids ({@code ELECTRIC_DUST_WASHER}, {@code ELECTRIC_INGOT_FACTORY}), finished
 * {@link CraftingOperation}, independent input extraction and bounded handoff. Attribution is never
 * guessed here; the main thread verifies the registered facility/team and original recipe allow-list.
 * It is registered only for the single later runtime and closed with it; no other chapter framework is added.
 */
final class LaterNativeC9Bridge implements Listener, AutoCloseable {
    interface Sink {
        /** Async-safe filter against currently registered C9 facility coordinates/machine ids only. */
        boolean acceptsAsyncC9Facility(String worldName, int x, int y, int z, String machineId);

        /** Bounded handoff to the main-thread queue; no world/player/ledger access on the async thread. */
        boolean acceptAsyncC9Snapshot(MachineFinishSnapshot snapshot);
    }

    private final Sink sink;
    private final C5OperationEvidenceExtractor inputExtractor = C5OperationEvidenceExtractor.ReflectiveExtractor.INSTANCE;
    private final SeasonC6MachineBridge.OperationIdentityTokens operationTokens =
            new SeasonC6MachineBridge.OperationIdentityTokens();
    private volatile boolean closed;

    LaterNativeC9Bridge(JavaPlugin plugin, Sink sink) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("main thread required");
        this.sink = Objects.requireNonNull(sink, "sink");
        Objects.requireNonNull(plugin, "plugin").getServer().getPluginManager().registerEvents(this, plugin);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRealFinish(AsyncMachineOperationFinishEvent event) {
        if (closed || event == null) return;
        long observedAt = System.currentTimeMillis();
        try {
            if (!(event.getProcessor().getOwner() instanceof SlimefunItem sf)) return;
            String machineId = sf.getId();
            if (!Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER.equals(machineId)
                    && !Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY.equals(machineId)) return;
            if (!(event.getOperation() instanceof CraftingOperation op) || !op.isFinished()) return;
            var pos = event.getPosition();
            if (pos == null || pos.getWorld() == null) return;
            String worldName = pos.getWorld().getName();
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            if (!sink.acceptsAsyncC9Facility(worldName, x, y, z, machineId)) return;
            Optional<List<RecipeItem>> outputs = C5OperationEvidenceExtractor.ItemEvidence.copyStacks(op.getResults());
            if (outputs.isEmpty()) return;
            Optional<List<RecipeItem>> inputs = inputExtractor.extract(op);
            if (inputs == null || inputs.isEmpty()) return;
            String token = operationTokens.claimToken(op);
            if (token == null) return;
            MachineFinishSnapshot snapshot = new MachineFinishSnapshot(
                    worldName, x, y, z, machineId, LaterChapterModels.EVENT_SOURCE_ASYNC_MACHINE,
                    token, observedAt, inputs.get(), outputs.get());
            sink.acceptAsyncC9Snapshot(snapshot);
        } catch (RuntimeException | LinkageError ignored) {
            // Fail closed: a broken/hostile event never falls back to a synthetic grant.
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        operationTokens.clear();
        try {
            HandlerList.unregisterAll(this);
        } catch (RuntimeException ignored) {
        }
    }
}
