package io.wasteland.progression.api;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Non-cancellable notification event fired on the main thread strictly AFTER
 * RegionLedger has atomically committed a region state transition.
 */
public final class RegionStateChangeEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final RegionSnapshot region;
    private final RegionState fromState;
    private final RegionState toState;
    private final UUID triggerPlayer;

    public RegionStateChangeEvent(RegionSnapshot region, RegionState fromState, RegionState toState, UUID triggerPlayer) {
        super(false);
        this.region = Objects.requireNonNull(region, "region");
        this.fromState = Objects.requireNonNull(fromState, "fromState");
        this.toState = Objects.requireNonNull(toState, "toState");
        this.triggerPlayer = triggerPlayer;
    }

    public RegionSnapshot getRegion() {
        return region;
    }

    public RegionState getFromState() {
        return fromState;
    }

    public RegionState getToState() {
        return toState;
    }

    public Optional<UUID> getTriggerPlayer() {
        return Optional.ofNullable(triggerPlayer);
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
