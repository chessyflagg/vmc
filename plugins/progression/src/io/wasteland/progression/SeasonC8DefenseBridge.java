package io.wasteland.progression;

import io.wasteland.progression.era2.Era2C8Engine.C8Result;
import io.wasteland.progression.era2.Era2C8Engine.DefenseOutcome;

/**
 * No-fallback policy bridge for C8's authentic controlled-defense receipt.
 *
 * <p>C8 main defense settlement is now performed exclusively by {@code Era2C8Engine} through the native
 * {@code SeasonLedger.creditSharedDefenseContribution} explicit shared-weight allowlist (chapter 8 /
 * {@code c8_signal_station_defense} / {@code old_signal_station} / {@code wasteland}). That path keeps
 * the atomic target=1 completion, multi-participant real kill weights, event deduplication and cold-read
 * recovery in the single existing ledger.
 *
 * <p>This bridge never writes ledger state, never accepts caller-supplied weights and NEVER falls back to
 * a single "top killer" observation for the main target. It only propagates the already fully verified
 * engine outcome (and rejects a missing result). The optional zero-core-damage bonus keeps the engine's
 * existing evidence-gated path (frozen weight 0), not a top-killer main-target fallback.
 */
final class SeasonC8DefenseBridge {
    private SeasonC8DefenseBridge() {}

    static DefenseOutcome propagateVerifiedEngineOutcome(DefenseOutcome engineOutcome) {
        if (engineOutcome == null) {
            return new DefenseOutcome(
                    C8Result.denied("DEFENSE_RESULT_MISSING", "站防引擎未返回结果，拒绝写入任何进度。"),
                    C8Result.denied("NOT_EVALUATED", "主站防未成功，可选核心条件不计。"),
                    false, "MAIN_DEFENSE_NOT_SUCCESSFUL");
        }
        return engineOutcome;
    }
}
