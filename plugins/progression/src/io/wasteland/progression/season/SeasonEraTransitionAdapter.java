package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonModels.EraTransitionSnapshot;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.UUID;

/**
 * Isolated era-transition adapter for P3-A Batch 4 (pure Java, zero Bukkit/xApocalypse dependency).
 * Coordinates SeasonLedger's strict 4-chapter/era atomic transition state machine with an external
 * DifficultyTarget (tested against a QA-only reversible file fixture; NEVER alters real server config).
 *
 * Key safety invariants:
 * - Enforces strict current 4 chapters completed before any advance.
 * - Caps effective difficulty at 3 even on final completed era 4 (no 5th difficulty).
 * - Treats APPLYING discovered on cold restart as NEEDS_RECONCILIATION (NEVER auto-advances).
 * - Verifies BOTH actual source (SeasonLedger) AND effective target (DifficultyTarget) before committing.
 */
public final class SeasonEraTransitionAdapter {

    public interface DifficultyTarget {
        int readEffectiveDifficulty() throws IOException;
        void applyDifficulty(int targetDifficulty) throws IOException;
        boolean verifyDifficultyMatches(int expectedDifficulty) throws IOException;
    }

    public enum TransitionOutcomeCode {
        REQUESTED,
        APPLIED_AND_CONFIRMED,
        ABORTED_TO_REQUESTED,
        HEALTHY_NO_TRANSITION,
        NEEDS_RECONCILIATION,
        REJECTED_NOT_READY,
        REJECTED_PAUSED_OR_BLOCKED,
        REJECTED_ERA_COMPLETED,
        REJECTED_INVALID_STATE
    }

    public record TransitionResult(
            TransitionOutcomeCode code,
            int currentEra,
            int effectiveDifficulty,
            EraTransitionState transitionState,
            String detail) {}

    private final SeasonLedger ledger;
    private final DifficultyTarget difficultyTarget;

    public SeasonEraTransitionAdapter(SeasonLedger ledger, DifficultyTarget difficultyTarget) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.difficultyTarget = Objects.requireNonNull(difficultyTarget, "difficultyTarget");
    }

    public TransitionResult requestAdvance(UUID applicant) {
        Objects.requireNonNull(applicant, "applicant");
        if (ledger.currentEra() >= 4) {
            return snap(TransitionOutcomeCode.REJECTED_ERA_COMPLETED, "season already at final era 4 (no 5th difficulty)");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return snap(TransitionOutcomeCode.REJECTED_PAUSED_OR_BLOCKED,
                    "blocked: paused=" + ledger.isPaused() + " transition=" + ledger.eraTransitionState());
        }
        if (!ledger.isEraReadyToAdvance()) {
            return snap(TransitionOutcomeCode.REJECTED_NOT_READY, "current era 4 chapters are not all COMPLETED");
        }
        boolean ok = ledger.requestEraAdvance(applicant);
        return ok
                ? snap(TransitionOutcomeCode.REQUESTED, "era advance requested by " + applicant)
                : snap(TransitionOutcomeCode.REJECTED_INVALID_STATE, "requestEraAdvance returned false");
    }

    /**
     * Executes beginApply -> applyDifficulty -> verifyDifficultyMatches -> confirmEraAdvance -> readback.
     * Any failure after beginApply marks RECONCILIATION_REQUIRED (never forces advancement).
     */
    public TransitionResult executeApplyAndConfirm(int expectedFromEra) {
        if (ledger.currentEra() >= 4) {
            return snap(TransitionOutcomeCode.REJECTED_ERA_COMPLETED, "already at final era 4");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()) {
            return snap(TransitionOutcomeCode.REJECTED_PAUSED_OR_BLOCKED, "ledger paused or has pending donation tx");
        }
        if (ledger.currentEra() != expectedFromEra || ledger.eraTransitionState() != EraTransitionState.REQUESTED) {
            return snap(TransitionOutcomeCode.REJECTED_INVALID_STATE,
                    "expected era=" + expectedFromEra + " REQUESTED, got era=" + ledger.currentEra()
                            + " state=" + ledger.eraTransitionState());
        }
        // Verify source difficulty matches current era before beginning apply
        try {
            if (!difficultyTarget.verifyDifficultyMatches(ledger.currentDifficulty())) {
                return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                        "pre-apply effective difficulty drift detected");
            }
        } catch (IOException ex) {
            return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                    "pre-apply difficulty check failed: " + ex.getMessage());
        }

        if (!ledger.beginApplyEraAdvance()) {
            return snap(TransitionOutcomeCode.REJECTED_INVALID_STATE, "beginApplyEraAdvance returned false");
        }

        int targetDifficulty = Math.min(expectedFromEra + 1, 3);
        try {
            difficultyTarget.applyDifficulty(targetDifficulty);
            if (!difficultyTarget.verifyDifficultyMatches(targetDifficulty)) {
                ledger.markEraAdvanceUncertain("DIFFICULTY_VERIFY_MISMATCH");
                return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                        "difficulty verification failed after apply; marked RECONCILIATION_REQUIRED");
            }
        } catch (IOException | RuntimeException ex) {
            try {
                ledger.markEraAdvanceUncertain("DIFFICULTY_APPLY_ERROR");
            } catch (RuntimeException ignored) {}
            return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                    "difficulty apply/verify threw " + ex.getClass().getSimpleName() + "; marked RECONCILIATION_REQUIRED");
        }

        try {
            boolean confirmed = ledger.confirmEraAdvance(expectedFromEra, true);
            if (!confirmed || ledger.currentEra() != expectedFromEra + 1
                    || ledger.eraTransitionState() != EraTransitionState.NONE) {
                return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                        "confirmEraAdvance did not verify cleanly; manual reconciliation required");
            }
            return snap(TransitionOutcomeCode.APPLIED_AND_CONFIRMED,
                    "advanced to era " + ledger.currentEra() + " (difficulty=" + ledger.currentDifficulty() + ")");
        } catch (RuntimeException ex) {
            return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                    "confirmEraAdvance threw " + ex.getClass().getSimpleName() + "; manual reconciliation required");
        }
    }

    /**
     * Startup / cold-restart check:
     * - APPLYING on startup MUST be treated as NEEDS_RECONCILIATION (NEVER auto-advanced).
     * - RECONCILIATION_REQUIRED stays NEEDS_RECONCILIATION.
     * - NONE / REQUESTED checks that effective difficulty matches ledger.currentDifficulty().
     */
    public TransitionResult handleStartupRecoveryCheck() {
        EraTransitionState st = ledger.eraTransitionState();
        if (st == EraTransitionState.APPLYING) {
            ledger.markEraAdvanceUncertain("RESTART_DURING_APPLYING");
            return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                    "interrupted APPLYING detected on restart; marked RECONCILIATION_REQUIRED (no auto-advance)");
        }
        if (st == EraTransitionState.RECONCILIATION_REQUIRED) {
            EraTransitionSnapshot s = ledger.eraTransitionSnapshot();
            return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                    "pending reconciliation: " + s.reason());
        }
        try {
            if (!difficultyTarget.verifyDifficultyMatches(ledger.currentDifficulty())) {
                return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                        "effective difficulty does not match ledger difficulty " + ledger.currentDifficulty());
            }
            return snap(TransitionOutcomeCode.HEALTHY_NO_TRANSITION,
                    "era=" + ledger.currentEra() + " difficulty=" + ledger.currentDifficulty() + " verified");
        } catch (IOException ex) {
            return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                    "startup difficulty read failed: " + ex.getMessage());
        }
    }

    /**
     * Explicit audited reconciliation for APPLYING or RECONCILIATION_REQUIRED:
     * Re-applies and verifies effective difficulty FIRST, then confirms new era OR aborts back to REQUESTED.
     */
    public TransitionResult reconcile(int expectedFromEra, boolean confirmNewEra) {
        EraTransitionState st = ledger.eraTransitionState();
        if (st != EraTransitionState.APPLYING && st != EraTransitionState.RECONCILIATION_REQUIRED) {
            return snap(TransitionOutcomeCode.REJECTED_INVALID_STATE, "no APPLYING/RECONCILIATION_REQUIRED transition active");
        }
        if (ledger.currentEra() != expectedFromEra || expectedFromEra < 0 || expectedFromEra >= 4) {
            return snap(TransitionOutcomeCode.REJECTED_INVALID_STATE, "expectedFromEra mismatch");
        }
        int targetDifficulty = Math.min(confirmNewEra ? expectedFromEra + 1 : expectedFromEra, 3);
        try {
            difficultyTarget.applyDifficulty(targetDifficulty);
            if (!difficultyTarget.verifyDifficultyMatches(targetDifficulty)) {
                return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                        "reconcile difficulty verification failed for target " + targetDifficulty);
            }
        } catch (IOException | RuntimeException ex) {
            return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION,
                    "reconcile difficulty apply threw " + ex.getClass().getSimpleName());
        }

        if (confirmNewEra) {
            boolean ok = ledger.confirmEraAdvance(expectedFromEra, true);
            if (!ok || ledger.currentEra() != expectedFromEra + 1) {
                return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION, "reconcile confirm failed");
            }
            return snap(TransitionOutcomeCode.APPLIED_AND_CONFIRMED,
                    "reconciled to new era " + ledger.currentEra() + " (difficulty=" + targetDifficulty + ")");
        } else {
            boolean ok = ledger.abortEraAdvance(true);
            if (!ok || ledger.eraTransitionState() != EraTransitionState.REQUESTED) {
                return snap(TransitionOutcomeCode.NEEDS_RECONCILIATION, "reconcile abort failed");
            }
            return snap(TransitionOutcomeCode.ABORTED_TO_REQUESTED,
                    "reconciled back to era " + ledger.currentEra() + " REQUESTED (difficulty=" + targetDifficulty + ")");
        }
    }

    private TransitionResult snap(TransitionOutcomeCode code, String detail) {
        return new TransitionResult(code, ledger.currentEra(), ledger.currentDifficulty(), ledger.eraTransitionState(), detail);
    }

    /**
     * QA-only reversible file-backed difficulty fixture for isolated testing.
     * NEVER touches real xApocalypse or production difficulty-profiles.yml.
     */
    public static final class FileDifficultyFixture implements DifficultyTarget {
        private final Path file;
        private boolean failNextApply;
        private boolean failNextVerify;

        public FileDifficultyFixture(Path file, int initialDifficulty) throws IOException {
            this.file = Objects.requireNonNull(file, "file");
            applyDifficulty(initialDifficulty);
        }

        public void setFailNextApply(boolean v) { this.failNextApply = v; }
        public void setFailNextVerify(boolean v) { this.failNextVerify = v; }

        @Override
        public int readEffectiveDifficulty() throws IOException {
            String raw = Files.readString(file, StandardCharsets.US_ASCII).trim();
            if (!raw.startsWith("difficulty=")) throw new IOException("corrupt difficulty fixture");
            int v = Integer.parseInt(raw.substring("difficulty=".length()));
            if (v < 0 || v > 3) throw new IOException("difficulty out of range 0..3: " + v);
            return v;
        }

        @Override
        public void applyDifficulty(int targetDifficulty) throws IOException {
            if (targetDifficulty < 0 || targetDifficulty > 3) {
                throw new IllegalArgumentException("difficulty must be 0..3 (no 5th difficulty), got " + targetDifficulty);
            }
            if (failNextApply) {
                failNextApply = false;
                throw new IOException("SIMULATED_DIFFICULTY_APPLY_IO_ERROR");
            }
            Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
            Files.writeString(tmp, "difficulty=" + targetDifficulty + "\n", StandardCharsets.US_ASCII);
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        @Override
        public boolean verifyDifficultyMatches(int expectedDifficulty) throws IOException {
            if (failNextVerify) {
                failNextVerify = false;
                return false;
            }
            return readEffectiveDifficulty() == expectedDifficulty;
        }
    }
}
