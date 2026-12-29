package io.wasteland.progression.season;

/**
 * Pure downstream port implemented by / adapted to the season-3 pure core.
 *
 * <p>The port is the only way a native defense can report a successful main-line hold. It is
 * intentionally not a general-purpose write API: it accepts exactly one immutable, fully
 * validated {@link SeasonDefenseReceipt} created internally by the native runtime.</p>
 *
 * <p>Return {@link Acknowledgement#ACKNOWLEDGED} ONLY after the pure core has validated the
 * receipt (including eventId idempotency, open goal/stage and participant attribution) and
 * durably committed its deterministic effect. Any other return value, null, or an exception
 * is treated as unconfirmed and the native defense fails closed, cleans up mobs and releases
 * its single regional activity lease without announcing success.</p>
 */
@FunctionalInterface
public interface SeasonDefenseReceiptPort {
    enum Acknowledgement {
        ACKNOWLEDGED,
        REJECTED
    }

    Acknowledgement onDefenseReceipt(SeasonDefenseReceipt receipt);
}
