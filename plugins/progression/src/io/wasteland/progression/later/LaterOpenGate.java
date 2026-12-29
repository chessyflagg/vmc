package io.wasteland.progression.later;

import io.wasteland.progression.era2.Era2C8Catalog;
import io.wasteland.progression.era2.Era2C8Models;
import io.wasteland.progression.era2.Era2C8Models.C8Goal;
import io.wasteland.progression.era2.Era2C8Models.Era2C8Content;
import io.wasteland.progression.era3.Era3C9Catalog;
import io.wasteland.progression.era3.Era3C9Models;
import io.wasteland.progression.era3.Era3C9Models.C9Goal;
import io.wasteland.progression.era3.Era3C9Models.Era3C9Content;
import io.wasteland.progression.later.LaterChapterModels.LaterContent;
import io.wasteland.progression.later.LaterChapterModels.LaterGoal;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.List;
import java.util.Objects;

/**
 * Fail-closed opening gate for C9-C16.
 *
 * <p>A chapter may be opened only when the ledger is on the primary thread path, has confirmed the
 * chapter's era/difficulty, has a confirmed {@code eraAdvancedBy} record for every previous era
 * transition, has completed the previous chapter with a strict decodable frozen binding, and the
 * chapter is the exact next sequential chapter. It reuses {@link SeasonLedger#openChapter} and never
 * grants rewards, auto-opens the next chapter or bypasses the still-unverified C8 era advancement.
 */
public final class LaterOpenGate {
    private LaterOpenGate() {}

    public record OpenProof(
            boolean mainThread,
            boolean qaAuthorized,
            boolean nativeDifficultyVerified,
            int ledgerEra,
            int effectiveDifficulty,
            String detail,
            boolean productionAuthorized) {
        public OpenProof(boolean mainThread, boolean qaAuthorized, boolean nativeDifficultyVerified,
                         int ledgerEra, int effectiveDifficulty, String detail) {
            this(mainThread, qaAuthorized, nativeDifficultyVerified, ledgerEra, effectiveDifficulty, detail, false);
        }

        public boolean acceptsMode(String mode) {
            return qaAuthorized != productionAuthorized && (productionAuthorized
                    ? LaterChapterModels.MODE_PRODUCTION_CANONICAL.equals(mode)
                    : LaterChapterModels.MODE_TEST_ONLY_SYNTHETIC.equals(mode));
        }

        public OpenProof {
            detail = detail == null ? "" : detail;
        }
    }

    public record Decision(boolean allowed, boolean opened, String code, String message) {
        public static Decision denied(String code, String message) {
            return new Decision(false, false, code, message);
        }
    }

    public static Decision evaluate(SeasonLedger ledger, FrozenChapterRules rules, OpenProof proof) {
        if (ledger == null || rules == null || proof == null) {
            return Decision.denied("INVALID_ARGUMENT", "缺少账本、冻结规则或开门证明。");
        }
        int chapterId = rules.chapterId();
        if (chapterId < LaterChapterModels.MIN_CHAPTER_ID || chapterId > LaterChapterModels.MAX_CHAPTER_ID) {
            return Decision.denied("NOT_LATER_CHAPTER", "非 C9-C16 章节，拒绝通用门禁开门：" + chapterId);
        }
        int era = LaterChapterModels.eraOf(chapterId);
        if (!proof.mainThread()) {
            return Decision.denied("NOT_MAIN_THREAD", "章节开门仅允许在主线程执行。");
        }
        if (proof.qaAuthorized() == proof.productionAuthorized()) {
            return Decision.denied("QA_NOT_AUTHORIZED", "缺少单一来源授权，或 QA/生产授权冲突。");
        }
        if (ledger.fault().isPresent()) {
            return Decision.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，拒绝开启章节。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return Decision.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务，拒绝开启章节。");
        }
        if (ledger.eraTransitionState() != EraTransitionState.NONE) {
            return Decision.denied("ERA_TRANSITION_ACTIVE", "时代推进事务尚未完成，拒绝开启章节。");
        }
        if (ledger.currentEra() != era) {
            return Decision.denied("ERA_NOT_CONFIRMED", "时代尚未确认为 C" + chapterId + " 所需 era=" + era + "。");
        }
        if (ledger.currentDifficulty() != era) {
            return Decision.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 era=" + era + " 对应难度。");
        }
        if (!proof.nativeDifficultyVerified() || proof.ledgerEra() != era || proof.effectiveDifficulty() != era) {
            return Decision.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（ledgerEra=" + era + ", effectiveDifficulty=" + era + "）。");
        }
        for (int e = 0; e < era; e++) {
            final int from = e;
            if (ledger.eraAdvancedBy(from).isEmpty()) {
                return Decision.denied("ERA_ADVANCE_UNCONFIRMED",
                        "缺少已确认的 " + from + "→" + (from + 1) + " 时代推进记录，拒绝开启 C" + chapterId + "。");
            }
        }
        Decision prior = checkPriorChapter(ledger, chapterId);
        if (!prior.allowed()) return prior;
        if (ledger.isChapterOpen(chapterId)) {
            return Decision.denied("ALREADY_OPEN", "第 " + chapterId + " 章已处于开放状态，不重复开启。");
        }
        if (ledger.isChapterCompleted(chapterId)) {
            return Decision.denied("ALREADY_COMPLETED", "第 " + chapterId + " 章已完成，不重新开启。");
        }
        if (ledger.frozenRules(chapterId).isPresent()) {
            return Decision.denied("ALREADY_TRACKED", "第 " + chapterId + " 章规则已冻结登记，拒绝改写或重复开启。");
        }
        if (!expectedTracked(ledger.trackedChapters(), chapterId - 1)) {
            return Decision.denied("UNEXPECTED_TRACKED_CHAPTERS",
                    "仅允许在已追踪章节恰好为 1.." + (chapterId - 1) + " 时开启第 " + chapterId + " 章。");
        }
        if (ledger.nextChapterToOpen() != chapterId) {
            return Decision.denied("NOT_NEXT", "第 " + chapterId + " 章不是当前顺序上的下一章。");
        }
        if (!ledger.activeSeasonId().equals(rules.seasonId())
                || rules.era() != era
                || !List.of(chapterId - 1).equals(rules.prerequisites())) {
            return Decision.denied("INVALID_FROZEN_RULES", "冻结规则赛季/时代/前置与账本不一致。");
        }
        try {
            LaterContent decoded = LaterCatalog.decodeFrozenRules(rules);
            if (!proof.acceptsMode(decoded.mode())) {
                return Decision.denied("ACTIVATION_MODE_MISMATCH", "授权来源与冻结内容模式不匹配。");
            }
            if (proof.productionAuthorized()) {
                FrozenChapterRules previous = ledger.frozenRules(chapterId - 1).orElseThrow();
                String previousMode = chapterId == 9 ? Era2C8Catalog.decodeFrozenRules(previous).mode()
                        : LaterCatalog.decodeFrozenRules(previous).mode();
                if (!LaterChapterModels.MODE_PRODUCTION_CANONICAL.equals(previousMode)) {
                    return Decision.denied("PRIOR_MODE_MISMATCH", "生产前置章节不可使用 QA 冻结内容。");
                }
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_FROZEN_CONTENT", "章节冻结内容未通过严格核验：" + ex.getMessage());
        }
        return new Decision(true, false, "ALLOWED", "第 " + chapterId + " 章开门条件已核实（尚未写入）。");
    }

    public static Decision tryOpen(SeasonLedger ledger, FrozenChapterRules rules, OpenProof proof) {
        Decision pre = evaluate(ledger, rules, proof);
        if (!pre.allowed()) return pre;
        int chapterId = rules.chapterId();
        int era = LaterChapterModels.eraOf(chapterId);
        try {
            ledger.openChapter(rules);
        } catch (RuntimeException ex) {
            return Decision.denied("OPEN_FAILED", "账本拒绝开启第 " + chapterId + " 章：" + ex.getMessage());
        }
        if (!ledger.isChapterOpen(chapterId) || ledger.isChapterCompleted(chapterId)
                || (chapterId > 1 && !ledger.isChapterCompleted(chapterId - 1))
                || ledger.currentEra() != era || ledger.currentDifficulty() != era
                || ledger.eraTransitionState() != EraTransitionState.NONE
                || !expectedTracked(ledger.trackedChapters(), chapterId)) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后账本状态回读不一致，需人工核对。");
        }
        FrozenChapterRules stored = ledger.frozenRules(chapterId).orElse(null);
        if (stored == null || !stored.rulesHash().equals(rules.rulesHash())
                || !Objects.equals(stored.contentBinding(), rules.contentBinding())
                || !stored.sharedPool().isEmpty()) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后冻结规则/绑定/空活动池回读不一致。");
        }
        for (GoalSpec g : rules.goals()) {
            if (ledger.goalCount(chapterId, g.goalId()) != 0) {
                return Decision.denied("OPEN_VERIFY_FAILED", "开启后检测到非零贡献计数，拒绝视为干净开启。");
            }
        }
        if (chapterId < LaterChapterModels.MAX_CHAPTER_ID) {
            int next = chapterId + 1;
            if (ledger.isChapterOpen(next) || ledger.isChapterCompleted(next) || ledger.frozenRules(next).isPresent()) {
                return Decision.denied("OPEN_VERIFY_FAILED", "开启第 " + chapterId + " 章后检测到 C" + next + " 被自动开放。");
            }
        }
        return new Decision(true, true, "OPENED",
                "第 " + chapterId + " 章已按冻结规则开启；零贡献初始状态；未自动开启下一章、未发放奖励。");
    }

    /** Verifies only the prior-chapter completion/binding/decode requirement; used by gate and engine. */
    public static Decision checkPriorChapter(SeasonLedger ledger, int chapterId) {
        if (ledger == null || chapterId < LaterChapterModels.MIN_CHAPTER_ID
                || chapterId > LaterChapterModels.MAX_CHAPTER_ID) {
            return Decision.denied("INVALID_ARGUMENT", "无效章节号。");
        }
        int prev = chapterId - 1;
        if (!ledger.isChapterCompleted(prev) || !ledger.hasFrozenContentBinding(prev)) {
            return Decision.denied("PREVIOUS_CHAPTER_NOT_COMPLETED",
                    "第 " + prev + " 章尚未完整完成或缺少冻结绑定，拒绝开启/执行第 " + chapterId + " 章。");
        }
        FrozenChapterRules priorRules = ledger.frozenRules(prev).orElse(null);
        if (priorRules == null || !ledger.activeSeasonId().equals(priorRules.seasonId())) {
            return Decision.denied("INVALID_PRIOR_FROZEN_CONTENT", "前置章节冻结规则缺失或赛季不一致。");
        }
        try {
            if (prev == 8) {
                Era2C8Content c8 = Era2C8Catalog.decodeFrozenRules(priorRules);
                for (C8Goal g : c8.goals()) {
                    if (g.mandatory() && ledger.goalCount(8, g.goalId()) < g.target()) {
                        return Decision.denied("PREVIOUS_CHAPTER_NOT_COMPLETED", "第 8 章仍有未达标的强制目标。");
                    }
                }
                return new Decision(true, false, "OK", "前置 C8 完成且绑定通过严格核验。");
            }
            try {
                LaterContent prior = LaterCatalog.decodeFrozenRules(priorRules);
                for (LaterGoal g : prior.goals()) {
                    if (g.mandatory() && ledger.goalCount(prev, g.goalId()) < g.target()) {
                        return Decision.denied("PREVIOUS_CHAPTER_NOT_COMPLETED",
                                "第 " + prev + " 章仍有未达标的强制目标：" + g.goalId());
                    }
                }
                return new Decision(true, false, "OK", "前置 C" + prev + " 完成且绑定通过严格核验。");
            } catch (RuntimeException laterEx) {
                if (prev == 9) {
                    // Optional compatibility with the already delivered 89 reference C9 freeze format.
                    Era3C9Content c9 = Era3C9Catalog.decodeFrozenRules(priorRules);
                    for (C9Goal g : c9.goals()) {
                        if (g.mandatory() && ledger.goalCount(9, g.goalId()) < g.target()) {
                            return Decision.denied("PREVIOUS_CHAPTER_NOT_COMPLETED",
                                    "第 9 章仍有未达标的强制目标：" + g.goalId());
                        }
                    }
                    return new Decision(true, false, "OK", "前置 C9（89 参考格式）完成且绑定通过严格核验。");
                }
                throw laterEx;
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_PRIOR_FROZEN_CONTENT",
                    "前置章节冻结内容未通过严格核验：" + ex.getMessage());
        }
    }

    private static boolean expectedTracked(List<Integer> tracked, int last) {
        if (tracked.size() != last) return false;
        for (int i = 1; i <= last; i++) {
            if (tracked.get(i - 1) != i) return false;
        }
        return true;
    }
}
