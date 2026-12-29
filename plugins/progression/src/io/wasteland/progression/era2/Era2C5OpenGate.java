package io.wasteland.progression.era2;

import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import java.util.List;
import java.util.Objects;

/**
 * Fail-closed chapter-opening gate for C5.
 *
 * <p>C5 may be opened ONCE, only when ALL of the following are independently true:
 * <ol>
 *   <li>executed on the server primary thread with explicit isolated-QA C5 authorization;</li>
 *   <li>the existing ledger has CONFIRMED era 1 and C4 is COMPLETED with a frozen binding;</li>
 *   <li>Root's native difficulty verifier proves effective difficulty == 1 (passed in {@link OpenProof});</li>
 *   <li>no pause / pending donation or medical transaction / active era transition exists;</li>
 *   <li>the tracked chapters are exactly 1..4 and C5 is the next chapter;</li>
 *   <li>the supplied rules decode as the strict synthetic C5 frozen snapshot (goals/stages from the
 *       full-season candidate, explicit fixture sites, empty unreviewed reward pool).</li>
 * </ol>
 * Opening never writes any goal count or reward; the gate verifies all C5 goal counts remain zero after
 * {@link SeasonLedger#openChapter(FrozenChapterRules)}.
 */
public final class Era2C5OpenGate {
    private Era2C5OpenGate() {}

    /** Proof produced by Root on the primary thread; a plain boolean alone is never accepted from player input. */
    public record OpenProof(
            boolean mainThread,
            boolean qaC5Authorized,
            boolean nativeDifficultyVerified,
            int ledgerEra,
            int effectiveDifficulty,
            String detail,
            boolean productionAuthorized) {
        /** Historical 6-arg QA constructor; production flag defaults false. */
        public OpenProof(boolean mainThread, boolean qaC5Authorized, boolean nativeDifficultyVerified,
                         int ledgerEra, int effectiveDifficulty, String detail) {
            this(mainThread, qaC5Authorized, nativeDifficultyVerified, ledgerEra, effectiveDifficulty, detail, false);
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

    /** Pure read-only evaluation; never mutates the ledger. */
    public static Decision evaluate(SeasonLedger ledger, FrozenChapterRules c5Rules, OpenProof proof) {
        if (ledger == null || c5Rules == null || proof == null) {
            return Decision.denied("INVALID_ARGUMENT", "缺少账本、C5 冻结规则或开门证明。");
        }
        if (!proof.mainThread()) {
            return Decision.denied("NOT_MAIN_THREAD", "C5 开门仅允许在主线程执行。");
        }
        if (!proof.qaC5Authorized() && !proof.productionAuthorized()) {
            return Decision.denied("C5_NOT_AUTHORIZED", "未启用隔离 QA 或正式激活上下文的第 5 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return Decision.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，拒绝开启第 5 章。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return Decision.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务，拒绝开启第 5 章。");
        }
        if (ledger.eraTransitionState() != EraTransitionState.NONE) {
            return Decision.denied("ERA_TRANSITION_ACTIVE", "时代推进事务尚未完成，拒绝开启第 5 章。");
        }
        if (ledger.currentEra() != Era2C5Models.ERA) {
            return Decision.denied("ERA_NOT_CONFIRMED", "时代尚未确认为第 2 时代（era=1），拒绝开启第 5 章。");
        }
        if (ledger.currentDifficulty() != Era2C5Models.ERA) {
            return Decision.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 1，拒绝开启第 5 章。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era2C5Models.ERA
                || proof.effectiveDifficulty() != Era2C5Models.ERA) {
            return Decision.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（era=1, effectiveDifficulty=1），拒绝开启第 5 章。");
        }
        if (!ledger.isChapterCompleted(4) || !ledger.hasFrozenContentBinding(4)) {
            return Decision.denied("C4_NOT_COMPLETED", "第 4 章尚未完整完成或缺少冻结绑定，拒绝开启第 5 章。");
        }
        if (ledger.isChapterOpen(5)) {
            return Decision.denied("ALREADY_OPEN", "第 5 章已处于开放状态，不重复开启。");
        }
        if (ledger.isChapterCompleted(5)) {
            return Decision.denied("C5_ALREADY_COMPLETED", "第 5 章已完成，不重新开启。");
        }
        if (ledger.frozenRules(5).isPresent()) {
            return Decision.denied("C5_ALREADY_TRACKED", "第 5 章规则已冻结登记，拒绝改写或重复开启。");
        }
        if (!List.of(1, 2, 3, 4).equals(ledger.trackedChapters())) {
            return Decision.denied("UNEXPECTED_TRACKED_CHAPTERS",
                    "仅允许在已追踪章节恰好为 1..4 时开启第 5 章。");
        }
        if (ledger.nextChapterToOpen() != Era2C5Models.CHAPTER_ID) {
            return Decision.denied("C5_NOT_NEXT", "第 5 章不是当前顺序上的下一章。");
        }
        if (!ledger.activeSeasonId().equals(c5Rules.seasonId())) {
            return Decision.denied("INVALID_C5_FROZEN_CONTENT", "C5 冻结规则的赛季 ID 与账本不一致。");
        }
        try {
            var content = Era2C5Catalog.decodeFrozenRules(c5Rules);
            String expectedMode = proof.productionAuthorized()
                    ? Era2C5Models.MODE_PRODUCTION_CANONICAL : Era2C5Models.MODE_TEST_ONLY_SYNTHETIC;
            if (!expectedMode.equals(content.mode())) {
                return Decision.denied("INVALID_C5_FROZEN_CONTENT",
                        "C5 冻结内容模式与授权来源不匹配（需 " + expectedMode + "）。");
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C5_FROZEN_CONTENT", "C5 冻结内容未通过严格核验：" + ex.getMessage());
        }
        return new Decision(true, false, "ALLOWED", "C5 全部开门条件已核实（尚未写入）。");
    }

    /** Evaluates all conditions and atomically opens/freezes C5 in the existing ledger when allowed. */
    public static Decision tryOpen(SeasonLedger ledger, FrozenChapterRules c5Rules, OpenProof proof) {
        Decision pre = evaluate(ledger, c5Rules, proof);
        if (!pre.allowed()) return pre;
        try {
            ledger.openChapter(c5Rules);
        } catch (RuntimeException ex) {
            return Decision.denied("OPEN_FAILED", "账本拒绝开启第 5 章：" + ex.getMessage());
        }
        if (!ledger.isChapterOpen(5) || !ledger.isChapterCompleted(4)
                || ledger.currentEra() != Era2C5Models.ERA || ledger.currentDifficulty() != Era2C5Models.ERA
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后账本状态回读不一致，需人工核对。");
        }
        for (var g : c5Rules.goals()) {
            if (ledger.goalCount(5, g.goalId()) != 0) {
                return Decision.denied("OPEN_VERIFY_FAILED", "开启后检测到非零贡献计数，拒绝视为干净开启。");
            }
        }
        return new Decision(true, true, "OPENED", "第 5 章「冶炼工坊」已按冻结规则开启；零贡献初始状态。");
    }
}
