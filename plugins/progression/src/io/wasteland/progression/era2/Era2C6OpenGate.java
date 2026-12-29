package io.wasteland.progression.era2;

import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.List;
import java.util.Objects;

/**
 * Fail-closed chapter-opening gate for C6 ("点亮营地").
 *
 * <p>C6 may be opened ONCE, only when ALL of the following are independently true:
 * <ol>
 *   <li>executed on the server primary thread with explicit isolated-QA C6 authorization;</li>
 *   <li>the existing ledger has no sticky fault, pause, pending donation/medical transaction or era transition;</li>
 *   <li>the ledger has CONFIRMED era 1 / difficulty 1 and Root's native difficulty proof proves the same;</li>
 *   <li>C5 is genuinely COMPLETED with a frozen content binding whose strict decode succeeds and whose
 *       mandatory goal counts are all at target;</li>
 *   <li>the tracked chapters are exactly 1..5 and C6 is the next sequential chapter;</li>
 *   <li>the supplied rules strictly decode as the synthetic C6 frozen snapshot (four stages, thirteen goals,
 *       explicit fixture sites, native machine/restriction semantics, empty active reward pool).</li>
 * </ol>
 *
 * <p>The gate uses the SAME real {@link SeasonLedger#openChapter(FrozenChapterRules)} atomic open used by C5.
 * It never writes contributions/rewards and never opens C7. Replays and cold restarts never re-freeze C6.
 */
public final class Era2C6OpenGate {
    private Era2C6OpenGate() {}

    /** Proof produced by Root on the primary thread; a plain boolean alone is never accepted from player input. */
    public record OpenProof(
            boolean mainThread,
            boolean qaC6Authorized,
            boolean nativeDifficultyVerified,
            int ledgerEra,
            int effectiveDifficulty,
            String detail,
            boolean productionAuthorized) {
        /** Historical 6-arg QA constructor; production flag defaults false. */
        public OpenProof(boolean mainThread, boolean qaC6Authorized, boolean nativeDifficultyVerified,
                         int ledgerEra, int effectiveDifficulty, String detail) {
            this(mainThread, qaC6Authorized, nativeDifficultyVerified, ledgerEra, effectiveDifficulty, detail, false);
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
    public static Decision evaluate(SeasonLedger ledger, FrozenChapterRules c6Rules, OpenProof proof) {
        if (ledger == null || c6Rules == null || proof == null) {
            return Decision.denied("INVALID_ARGUMENT", "缺少账本、C6 冻结规则或开门证明。");
        }
        if (!proof.mainThread()) {
            return Decision.denied("NOT_MAIN_THREAD", "C6 开门仅允许在主线程执行。");
        }
        if (!proof.qaC6Authorized() && !proof.productionAuthorized()) {
            return Decision.denied("C6_NOT_AUTHORIZED", "未启用隔离 QA 或正式激活上下文的第 6 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return Decision.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，拒绝开启第 6 章。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return Decision.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务，拒绝开启第 6 章。");
        }
        if (ledger.eraTransitionState() != EraTransitionState.NONE) {
            return Decision.denied("ERA_TRANSITION_ACTIVE", "时代推进事务尚未完成，拒绝开启第 6 章。");
        }
        if (ledger.currentEra() != Era2C6Models.ERA) {
            return Decision.denied("ERA_NOT_CONFIRMED", "时代尚未确认为第 2 时代（era=1），拒绝开启第 6 章。");
        }
        if (ledger.currentDifficulty() != Era2C6Models.ERA) {
            return Decision.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 1，拒绝开启第 6 章。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era2C6Models.ERA
                || proof.effectiveDifficulty() != Era2C6Models.ERA) {
            return Decision.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（era=1, effectiveDifficulty=1），拒绝开启第 6 章。");
        }
        if (!ledger.isChapterCompleted(5) || !ledger.hasFrozenContentBinding(5)) {
            return Decision.denied("C5_NOT_COMPLETED", "第 5 章尚未完整完成或缺少冻结绑定，拒绝开启第 6 章。");
        }
        FrozenChapterRules c5Rules = ledger.frozenRules(5).orElse(null);
        if (c5Rules == null || !ledger.activeSeasonId().equals(c5Rules.seasonId())) {
            return Decision.denied("INVALID_C5_FROZEN_CONTENT", "C5 冻结规则缺失或赛季 ID 与账本不一致。");
        }
        try {
            Era2C5Catalog.decodeFrozenRules(c5Rules);
            for (GoalSpec g : c5Rules.goals()) {
                if (g.mandatory() && ledger.goalCount(5, g.goalId()) < g.target()) {
                    return Decision.denied("C5_NOT_COMPLETED",
                            "第 5 章仍有未达标的强制目标，拒绝开启第 6 章。");
                }
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C5_FROZEN_CONTENT", "C5 冻结内容未通过严格核验：" + ex.getMessage());
        }
        if (ledger.isChapterOpen(6)) {
            return Decision.denied("ALREADY_OPEN", "第 6 章已处于开放状态，不重复开启。");
        }
        if (ledger.isChapterCompleted(6)) {
            return Decision.denied("C6_ALREADY_COMPLETED", "第 6 章已完成，不重新开启。");
        }
        if (ledger.frozenRules(6).isPresent()) {
            return Decision.denied("C6_ALREADY_TRACKED", "第 6 章规则已冻结登记，拒绝改写或重复开启。");
        }
        if (!List.of(1, 2, 3, 4, 5).equals(ledger.trackedChapters())) {
            return Decision.denied("UNEXPECTED_TRACKED_CHAPTERS",
                    "仅允许在已追踪章节恰好为 1..5 时开启第 6 章。");
        }
        if (ledger.nextChapterToOpen() != Era2C6Models.CHAPTER_ID) {
            return Decision.denied("C6_NOT_NEXT", "第 6 章不是当前顺序上的下一章。");
        }
        if (!ledger.activeSeasonId().equals(c6Rules.seasonId())) {
            return Decision.denied("INVALID_C6_FROZEN_CONTENT", "C6 冻结规则的赛季 ID 与账本不一致。");
        }
        try {
            var content = Era2C6Catalog.decodeFrozenRules(c6Rules);
            String expectedMode = proof.productionAuthorized()
                    ? Era2C6Models.MODE_PRODUCTION_CANONICAL : Era2C6Models.MODE_TEST_ONLY_SYNTHETIC;
            if (!expectedMode.equals(content.mode())) {
                return Decision.denied("INVALID_C6_FROZEN_CONTENT",
                        "C6 冻结内容模式与授权来源不匹配（需 " + expectedMode + "）。");
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C6_FROZEN_CONTENT", "C6 冻结内容未通过严格核验：" + ex.getMessage());
        }
        return new Decision(true, false, "ALLOWED", "C6 全部开门条件已核实（尚未写入）。");
    }

    /** Evaluates all conditions and atomically opens/freezes C6 in the existing ledger when allowed. */
    public static Decision tryOpen(SeasonLedger ledger, FrozenChapterRules c6Rules, OpenProof proof) {
        Decision pre = evaluate(ledger, c6Rules, proof);
        if (!pre.allowed()) return pre;
        try {
            ledger.openChapter(c6Rules);
        } catch (RuntimeException ex) {
            return Decision.denied("OPEN_FAILED", "账本拒绝开启第 6 章：" + ex.getMessage());
        }
        if (!ledger.isChapterOpen(6) || ledger.isChapterCompleted(6) || !ledger.isChapterCompleted(5)
                || ledger.currentEra() != Era2C6Models.ERA || ledger.currentDifficulty() != Era2C6Models.ERA
                || ledger.eraTransitionState() != EraTransitionState.NONE
                || !List.of(1, 2, 3, 4, 5, 6).equals(ledger.trackedChapters())) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后账本状态回读不一致，需人工核对。");
        }
        FrozenChapterRules stored = ledger.frozenRules(6).orElse(null);
        if (stored == null || !stored.rulesHash().equals(c6Rules.rulesHash())
                || !Objects.equals(stored.contentBinding(), c6Rules.contentBinding())) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后 C6 冻结规则/绑定回读不一致，需人工核对。");
        }
        for (GoalSpec g : c6Rules.goals()) {
            if (ledger.goalCount(6, g.goalId()) != 0) {
                return Decision.denied("OPEN_VERIFY_FAILED", "开启后检测到非零贡献计数，拒绝视为干净开启。");
            }
        }
        if (ledger.isChapterOpen(7) || ledger.isChapterCompleted(7) || ledger.frozenRules(7).isPresent()) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启第 6 章后检测到 C7 被异常自动开放，需人工核对。");
        }
        return new Decision(true, true, "OPENED", "第 6 章「点亮营地」已按冻结规则开启；零贡献初始状态。");
    }
}
