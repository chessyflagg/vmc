package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import java.util.List;
import java.util.Objects;

/**
 * Single authoritative source of completion for menus, ChapterPressure, RegionManager,
 * Expansion, web export, and era advancement.
 * - LEGACY_DEFAULT: backed by LegacyCampaignCompletionAdapter -> real CampaignLedger
 * - SEASON_ACTIVE: backed by real persisted SeasonLedger
 */
public interface SeasonCompletionSource {
    String activeSeasonId();
    int currentEra();
    int currentDifficulty();
    boolean isChapterCompleted(int chapterId);
    boolean isChapterOpen(int chapterId);
    boolean isEraReadyToAdvance();
    /** Active stage index (>=1) if chapter is OPEN, or -1 if LOCKED/COMPLETED. */
    int currentActiveStage(int chapterId);
    /** Sorted chapter IDs currently tracked/known by this source. */
    List<Integer> trackedChapters();
    /** Current typed era transition state (NONE when idle). */
    EraTransitionState eraTransitionState();
    /** Whether progression writes are currently paused. */
    boolean isPaused();
    /** Next legal chapter ID to open in the current era, or -1 if none can be opened right now. */
    int nextChapterToOpen();

    /**
     * Current chapter-pressure step (0..3) within the active era, matching ChapterPressure.desired().
     * When era == 4 (final completed), caps at step 3 (no 5th difficulty).
     */
    default int chapterPressureStep() {
        int era = currentEra();
        if (era >= 4) return 3;
        if (era < 0) return 0;
        int n = 0;
        while (n < 4 && isChapterCompleted(era * 4 + n + 1)) n++;
        return Math.min(3, n);
    }

    /**
     * Policy 1: Preserving already-reached historical region states (physical facilities, daily supply,
     * story replay, existing investigation state). Any non-UNDISCOVERED region never regresses on season switch.
     */
    static boolean canRetainExistingRegionState(String currentRegionState) {
        return regionStateOrder(currentRegionState) > 0;
    }

    /**
     * Policy 2: Advancing a region to a future higher stage (e.g., INVESTIGATING -> REPAIRING requiring Era II).
     * Preserving an already-reached state NEVER bypasses future stage era/chapter gates!
     * Only maintaining the current or already-passed stage is exempt from re-checking prerequisites.
     */
    static boolean canAdvanceRegionStage(String currentRegionState, String targetStage,
                                         int requiredMinEra, int activeEra, boolean requiredChaptersMet) {
        int cur = regionStateOrder(currentRegionState);
        int tgt = regionStateOrder(targetStage);
        if (tgt <= cur) {
            return true; // already reached or retaining existing state
        }
        return activeEra >= requiredMinEra && requiredChaptersMet;
    }

    /** Convenience strict gate evaluated directly against a live SeasonCompletionSource. */
    static boolean canAdvanceRegionStage(String currentRegionState, String targetStage,
                                         int requiredMinEra, List<Integer> requiredChapters,
                                         SeasonCompletionSource source) {
        Objects.requireNonNull(source, "source");
        boolean chaptersMet = requiredChapters == null
                || requiredChapters.stream().allMatch(source::isChapterCompleted);
        return canAdvanceRegionStage(currentRegionState, targetStage, requiredMinEra, source.currentEra(), chaptersMet);
    }

    private static int regionStateOrder(String state) {
        if (state == null) throw new IllegalArgumentException("null region state");
        return switch (state) {
            case "UNDISCOVERED" -> 0;
            case "INVESTIGATING" -> 1;
            case "REPAIRING" -> 2;
            case "RESTORED" -> 3;
            default -> throw new IllegalArgumentException("unknown region state: " + state);
        };
    }
}
