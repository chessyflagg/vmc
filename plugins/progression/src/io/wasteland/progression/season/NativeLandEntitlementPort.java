package io.wasteland.progression.season;

import java.util.Objects;
import java.util.UUID;

/** Online projection only. No native persistence, CAS, bonus setter or arbitrary grant API. */
public interface NativeLandEntitlementPort {
    /** Excludes our attachment. False external nodes count too, exactly as native 4.0.2 does. */
    record Snapshot(UUID player, int configBase, int permissionBase, int bonus, int total) {
        public Snapshot {
            if (player == null || configBase < 0 || permissionBase < configBase || bonus < 0
                    || (long) permissionBase + bonus != total || total < 0)
                throw new IllegalArgumentException("invalid native baseline");
        }
    }
    /** Disabled unless an explicitly enabled, audited native adapter confirms compatibility. */
    default boolean planningAvailable() { return false; }

    enum Status { OK, GATE_OFF, NATIVE_UNAVAILABLE, WRONG_VERSION, NOT_PRIMARY_THREAD, NOT_ONLINE, ADMIN, UNTRUSTED }
    /** previousNode matters only when own attachment was detached (OK or UNTRUSTED). */
    record Observe(Status status, int previousNode, Snapshot snapshot) {
        public Observe {
            Objects.requireNonNull(status);
            if (status == Status.OK && snapshot == null) throw new IllegalArgumentException("missing snapshot");
            if (status != Status.OK && snapshot != null) throw new IllegalArgumentException("unexpected snapshot");
            if (previousNode < 0) throw new IllegalArgumentException("negative node");
        }
        public static Observe no(Status s) { return new Observe(s, 0, null); }
    }

    /**
     * Online + primary thread + version 4.0.2 + non-admin only. Temporarily removes OUR attachment.
     * Native adapter restores old projection before returning (no detached window across fsync).
     * null snapshot means unknown, NEVER zero. Other attachments/nodes remain untouched.
     */
    Observe observe(UUID player);

    /** Optional read-only fast path. -1 means perform the full detach/verify/restore cycle. */
    default int unchangedEffective(UUID player, Snapshot baseline, long earned) { return -1; }

    /** Install at most one positive node on OUR fresh attachment, recalc and dual-read verify; -1 on failure. */
    int apply(UUID player, int node, Snapshot baseline);

    /** Restore only OUR previous positive node (or clear ours when previousNode <= 0). */
    void restore(UUID player, int previousNode);

    /** Quit/unload/disable cleanup of OUR attachment only. */
    void clear(UUID player);

    default void clearAll() {}

    NativeLandEntitlementPort UNAVAILABLE = new NativeLandEntitlementPort() {
        public Observe observe(UUID player) { return Observe.no(Status.GATE_OFF); }
        public int apply(UUID player, int node, Snapshot baseline) { return -1; }
        public void restore(UUID player, int previousNode) {}
        public void clear(UUID player) {}
    };
}
