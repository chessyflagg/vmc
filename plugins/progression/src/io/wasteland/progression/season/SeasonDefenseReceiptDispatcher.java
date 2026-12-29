package io.wasteland.progression.season;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Pure at-most-once callback gate for {@link SeasonDefenseReceiptPort}.
 *
 * <p>An eventId is remembered before the port is invoked. Therefore a thrown exception, null
 * acknowledgement or REJECTED result can never be followed by a second callback for the same
 * eventId, and only an explicit ACKNOWLEDGED result is ever exposed as success.</p>
 */
public final class SeasonDefenseReceiptDispatcher {
    public enum Outcome {
        CONFIRMED,
        REJECTED,
        DUPLICATE,
        PORT_UNAVAILABLE,
        PORT_FAILED,
        INVALID_RECEIPT
    }

    /**
     * Bounded within-process at-most-once memory. The runtime has one active defense target at a
     * time, and cross-restart replay protection belongs to the durable season ledger by eventId;
     * evicting only the oldest IDs prevents unbounded growth without ever clearing the whole set
     * (which would allow an in-process resend of a still-current event).
     */
    public static final int MAX_ATTEMPTED_EVENT_IDS = 64;

    private final SeasonDefenseReceiptPort port;
    private final Set<UUID> attemptedEventIds = new LinkedHashSet<>();

    public SeasonDefenseReceiptDispatcher(SeasonDefenseReceiptPort port) {
        this.port = port;
    }

    public synchronized Outcome deliver(SeasonDefenseReceipt receipt) {
        if (receipt == null) return Outcome.INVALID_RECEIPT;
        if (port == null) return Outcome.PORT_UNAVAILABLE;
        UUID eventId = receipt.eventId();
        if (!attemptedEventIds.add(eventId)) return Outcome.DUPLICATE;
        while (attemptedEventIds.size() > MAX_ATTEMPTED_EVENT_IDS) {
            Iterator<UUID> oldest = attemptedEventIds.iterator();
            oldest.next();
            oldest.remove();
        }
        try {
            SeasonDefenseReceiptPort.Acknowledgement acknowledgement = port.onDefenseReceipt(receipt);
            return acknowledgement == SeasonDefenseReceiptPort.Acknowledgement.ACKNOWLEDGED
                    ? Outcome.CONFIRMED
                    : Outcome.REJECTED;
        } catch (RuntimeException | LinkageError ex) {
            return Outcome.PORT_FAILED;
        }
    }

    public synchronized boolean wasAttempted(UUID eventId) {
        return eventId != null && attemptedEventIds.contains(eventId);
    }

    public synchronized int attemptedCount() {
        return attemptedEventIds.size();
    }
}
