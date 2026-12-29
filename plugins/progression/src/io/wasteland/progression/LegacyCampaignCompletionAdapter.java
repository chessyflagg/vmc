package io.wasteland.progression;

import io.wasteland.progression.season.SeasonCompletionSource;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import java.util.List;
import java.util.Objects;

/**
 * Read-only adapter exposing the real legacy CampaignLedger through the unified
 * SeasonCompletionSource interface in LEGACY_DEFAULT mode.
 * Zero mutations, preserves legacy 16-chapter layout and exact era/difficulty semantics.
 */
final class LegacyCampaignCompletionAdapter implements SeasonCompletionSource {
    private final CampaignLedger ledger;
    private final List<Integer> chapterIds;

    LegacyCampaignCompletionAdapter(CampaignLedger ledger) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.chapterIds = ledger.plan.chapters.stream().map(CampaignPlan.Chapter::id).toList();
    }

    @Override public String activeSeasonId() { return "legacy-v3"; }
    @Override public int currentEra() { return ledger.era(); }
    @Override public int currentDifficulty() { return ledger.difficulty(); }
    @Override public boolean isChapterCompleted(int chapterId) { return ledger.done(chapterId); }
    @Override public boolean isChapterOpen(int chapterId) { return ledger.chapterOpen(chapterId); }
    @Override public boolean isEraReadyToAdvance() { return ledger.ready(); }

    @Override
    public EraTransitionState eraTransitionState() {
        return switch (ledger.transition()) {
            case "NONE" -> EraTransitionState.NONE;
            case "REQUESTED" -> EraTransitionState.REQUESTED;
            case "APPLYING" -> EraTransitionState.APPLYING;
            default -> EraTransitionState.RECONCILIATION_REQUIRED;
        };
    }

    @Override public boolean isPaused() { return ledger.paused(); }

    @Override
    public int nextChapterToOpen() {
        int era = ledger.era();
        if (era >= 4) return -1;
        int start = era * 4 + 1;
        for (int c = start; c < start + 4; c++) {
            if (!ledger.done(c) && !ledger.chapterOpen(c)) return c;
        }
        return -1;
    }

    @Override
    public int currentActiveStage(int chapterId) {
        if (ledger.done(chapterId) || !ledger.chapterOpen(chapterId)) return -1;
        return 1; // legacy chapters have a single flat stage
    }

    @Override public List<Integer> trackedChapters() { return chapterIds; }
}
