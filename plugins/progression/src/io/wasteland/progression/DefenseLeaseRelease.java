package io.wasteland.progression;

import io.wasteland.progression.api.RegionSpawnBudget;

import java.util.function.Consumer;

/** Fail-closed lease release helper shared by abort/close/success cleanup paths. */
final class DefenseLeaseRelease {
    private DefenseLeaseRelease() {}

    private static void notifyFailure(Consumer<String> onFailure, String reason) {
        if (onFailure == null) return;
        try {
            onFailure.accept(reason);
        } catch (RuntimeException | LinkageError ignored) {
            // Logging/diagnostic callback must never break fail-closed release handling.
        }
    }

    static boolean release(RegionSpawnBudget budget, String leaseId, Consumer<String> onFailure) {
        if (leaseId == null) return true;
        if (budget == null) {
            notifyFailure(onFailure, "budget unavailable");
            return false;
        }
        try {
            boolean released = budget.releaseActivityLease(leaseId);
            if (!released) notifyFailure(onFailure, "lease not active or id mismatch");
            return released;
        } catch (RuntimeException | LinkageError ex) {
            notifyFailure(onFailure, "release exception " + ex.getClass().getSimpleName());
            return false;
        }
    }
}
