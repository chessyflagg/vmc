package io.wasteland.progression.era3;

import io.wasteland.progression.era2.Era2C6Catalog;
import io.wasteland.progression.era2.Era2C6Models;
import io.wasteland.progression.era2.Era2C6Models.C6Site;
import io.wasteland.progression.era2.Era2C6Models.Era2C6Content;
import io.wasteland.progression.era2.Era2C8Catalog;
import io.wasteland.progression.era2.Era2C8Models.C8Goal;
import io.wasteland.progression.era2.Era2C8Models.Era2C8Content;
import io.wasteland.progression.era3.Era3C9Models.C9Site;
import io.wasteland.progression.era3.Era3C9Models.Era3C9Content;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.List;
import java.util.Objects;

/**
 * Fail-closed chapter-opening gate for C9 ("工业化生产", Era III / era=2).
 *
 * <p>C9 may be opened ONCE, only when ALL of the following are independently true:
 * <ol>
 *   <li>executed on the server primary thread with explicit isolated-QA C9 authorization;</li>
 *   <li>the existing ledger has no sticky fault, pause, pending donation/medical transaction or era transition;</li>
 *   <li>the ledger has CONFIRMED Era III (era=2) / native difficulty 2, AND Root's native difficulty proof proves
 *       the same (era=2, effectiveDifficulty=2) — an unconfirmed / still-era-II ledger never opens C9;</li>
 *   <li>both era advances (0→1 and 1→2) left a confirmed {@code eraAdvancedBy} record (Era III safe-dawn era
 *       advancement actually confirmed);</li>
 *   <li>C8 is genuinely COMPLETED with a frozen content binding whose strict C8 decode succeeds and whose
 *       mandatory goal counts are all at target;</li>
 *   <li>the tracked chapters are exactly 1..8 and C9 is the next sequential chapter;</li>
 *   <li>old site consistency: C9's frozen {@code candidate_w1_west_hub} coordinates AND engineer site equal the
 *       already frozen C6 hub / engineer sites, and C9's persisted engineer NPC id equals the frozen C6
 *       engineer NPC id (C9 adds the explicit persisted NPC UUID);</li>
 *   <li>the supplied rules strictly decode as the C9 frozen snapshot (four stages, eleven goals,
 *       explicit Root-confirmed fixture, empty active reward pool, ERA3_INDUSTRIAL_LINE_COMPLETE milestone).</li>
 * </ol>
 *
 * <p>The gate uses the SAME real {@link SeasonLedger#openChapter(FrozenChapterRules)} atomic open used by
 * earlier chapters. It never writes C9 contributions/rewards, never opens C10 and never grants a reward.
 * Replays and cold restarts never re-freeze C9.
 *
 * <p>Note: this pure-Java gate cannot re-read the live P1 region or xApocalypse difficulty file by itself.
 * It therefore requires the concrete Root/bridge {@link OpenProof} (era=2, effectiveDifficulty=2) plus the
 * confirmed ledger era-advance records and completed/bound C8 goals. Without those the gate fails closed.
 */
public final class Era3C9OpenGate {
    private Era3C9OpenGate() {}

    /** Proof produced by Root on the primary thread; a plain boolean alone is never accepted from player input. */
    public record OpenProof(
            boolean mainThread,
            boolean qaC9Authorized,
            boolean nativeDifficultyVerified,
            int ledgerEra,
            int effectiveDifficulty,
            String detail) {
        public OpenProof {
            detail = detail == null ? "" : detail;
        }
    }

    public record Decision(boolean allowed, boolean opened, String code, String message) {
        public static Decision denied(String code, String message) {
            return new Decision(false, false, code, message);
        }
    }

    /** Package-visible prerequisite site/identity check shared with the pure engine constructor. */
    record PriorSiteCheck(boolean ok, String code, String message) {
        static PriorSiteCheck pass() {
            return new PriorSiteCheck(true, "OK", "");
        }

        static PriorSiteCheck fail(String code, String message) {
            return new PriorSiteCheck(false, code, message);
        }
    }

    /** Pure read-only evaluation; never mutates the ledger. */
    public static Decision evaluate(SeasonLedger ledger, FrozenChapterRules c9Rules, OpenProof proof) {
        if (ledger == null || c9Rules == null || proof == null) {
            return Decision.denied("INVALID_ARGUMENT", "缺少账本、C9 冻结规则或开门证明。");
        }
        if (!proof.mainThread()) {
            return Decision.denied("NOT_MAIN_THREAD", "C9 开门仅允许在主线程执行。");
        }
        if (!proof.qaC9Authorized()) {
            return Decision.denied("C9_NOT_AUTHORIZED", "未启用隔离 QA 的第 9 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return Decision.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，拒绝开启第 9 章。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return Decision.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务，拒绝开启第 9 章。");
        }
        if (ledger.eraTransitionState() != EraTransitionState.NONE) {
            return Decision.denied("ERA_TRANSITION_ACTIVE", "时代推进事务尚未完成，拒绝开启第 9 章。");
        }
        if (ledger.currentEra() != Era3C9Models.ERA) {
            return Decision.denied("ERA_NOT_CONFIRMED",
                    "时代尚未确认为第 3 时代（Era III, era=2），拒绝开启第 9 章。");
        }
        if (ledger.currentDifficulty() != Era3C9Models.ERA) {
            return Decision.denied("DIFFICULTY_NOT_READY",
                    "账本原生难度尚未达到 Era III 的 2，拒绝开启第 9 章。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era3C9Models.ERA
                || proof.effectiveDifficulty() != Era3C9Models.ERA) {
            return Decision.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得 Era III 原生难度验证证明（era=2, effectiveDifficulty=2），拒绝开启第 9 章。");
        }
        if (ledger.eraAdvancedBy(0).isEmpty() || ledger.eraAdvancedBy(1).isEmpty()) {
            return Decision.denied("ERA_ADVANCE_UNCONFIRMED",
                    "第 2→3 时代推进（Era III 安全黎明）缺少已确认记录，拒绝开启第 9 章。");
        }
        if (!ledger.isChapterCompleted(8) || !ledger.hasFrozenContentBinding(8)) {
            return Decision.denied("C8_NOT_COMPLETED", "第 8 章尚未完整完成或缺少冻结绑定，拒绝开启第 9 章。");
        }
        FrozenChapterRules c8Rules = ledger.frozenRules(8).orElse(null);
        if (c8Rules == null || !ledger.activeSeasonId().equals(c8Rules.seasonId())) {
            return Decision.denied("INVALID_C8_FROZEN_CONTENT", "C8 冻结规则缺失或赛季 ID 与账本不一致。");
        }
        try {
            Era2C8Content c8Content = Era2C8Catalog.decodeFrozenRules(c8Rules);
            for (C8Goal g : c8Content.goals()) {
                if (g.mandatory() && ledger.goalCount(8, g.goalId()) < g.target()) {
                    return Decision.denied("C8_NOT_COMPLETED",
                            "第 8 章仍有未达标的强制目标，拒绝开启第 9 章。");
                }
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C8_FROZEN_CONTENT", "C8 冻结内容未通过严格核验：" + ex.getMessage());
        }
        if (ledger.isChapterOpen(Era3C9Models.CHAPTER_ID)) {
            return Decision.denied("ALREADY_OPEN", "第 9 章已处于开放状态，不重复开启。");
        }
        if (ledger.isChapterCompleted(Era3C9Models.CHAPTER_ID)) {
            return Decision.denied("C9_ALREADY_COMPLETED", "第 9 章已完成，不重新开启。");
        }
        if (ledger.frozenRules(Era3C9Models.CHAPTER_ID).isPresent()) {
            return Decision.denied("C9_ALREADY_TRACKED", "第 9 章规则已冻结登记，拒绝改写或重复开启。");
        }
        if (!List.of(1, 2, 3, 4, 5, 6, 7, 8).equals(ledger.trackedChapters())) {
            return Decision.denied("UNEXPECTED_TRACKED_CHAPTERS",
                    "仅允许在已追踪章节恰好为 1..8 时开启第 9 章。");
        }
        if (ledger.nextChapterToOpen() != Era3C9Models.CHAPTER_ID) {
            return Decision.denied("C9_NOT_NEXT", "第 9 章不是当前顺序上的下一章。");
        }
        if (!ledger.activeSeasonId().equals(c9Rules.seasonId())) {
            return Decision.denied("INVALID_C9_FROZEN_CONTENT", "C9 冻结规则的赛季 ID 与账本不一致。");
        }
        Era3C9Content c9Content;
        try {
            c9Content = Era3C9Catalog.decodeFrozenRules(c9Rules);
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C9_FROZEN_CONTENT", "C9 冻结内容未通过严格核验：" + ex.getMessage());
        }
        PriorSiteCheck prior = checkPriorSites(ledger, c9Content);
        if (!prior.ok()) {
            return Decision.denied(prior.code(), prior.message());
        }
        return new Decision(true, false, "ALLOWED", "C9 全部开门条件已核实（尚未写入）。");
    }

    /** Evaluates all conditions and atomically opens/freezes C9 in the existing ledger when allowed. */
    public static Decision tryOpen(SeasonLedger ledger, FrozenChapterRules c9Rules, OpenProof proof) {
        Decision pre = evaluate(ledger, c9Rules, proof);
        if (!pre.allowed()) return pre;
        try {
            ledger.openChapter(c9Rules);
        } catch (RuntimeException ex) {
            return Decision.denied("OPEN_FAILED", "账本拒绝开启第 9 章：" + ex.getMessage());
        }
        if (!ledger.isChapterOpen(Era3C9Models.CHAPTER_ID) || ledger.isChapterCompleted(Era3C9Models.CHAPTER_ID)
                || !ledger.isChapterCompleted(8)
                || ledger.currentEra() != Era3C9Models.ERA || ledger.currentDifficulty() != Era3C9Models.ERA
                || ledger.eraTransitionState() != EraTransitionState.NONE
                || !List.of(1, 2, 3, 4, 5, 6, 7, 8, 9).equals(ledger.trackedChapters())) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后账本状态回读不一致，需人工核对。");
        }
        FrozenChapterRules stored = ledger.frozenRules(9).orElse(null);
        if (stored == null || !stored.rulesHash().equals(c9Rules.rulesHash())
                || !Objects.equals(stored.contentBinding(), c9Rules.contentBinding())) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后 C9 冻结规则/绑定回读不一致，需人工核对。");
        }
        for (GoalSpec g : c9Rules.goals()) {
            if (ledger.goalCount(9, g.goalId()) != 0) {
                return Decision.denied("OPEN_VERIFY_FAILED", "开启后检测到非零贡献计数，拒绝视为干净开启。");
            }
        }
        if (!ledger.frozenRules(9).orElseThrow().sharedPool().isEmpty()) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后 C9 活动奖励池非空，拒绝视为安全开启。");
        }
        if (ledger.isChapterOpen(10) || ledger.isChapterCompleted(10) || ledger.frozenRules(10).isPresent()) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启第 9 章后检测到 C10 被异常自动开放，需人工核对。");
        }
        return new Decision(true, true, "OPENED",
                "第 9 章「工业化生产」已按冻结规则开启；零贡献初始状态；未开启第 10 章、未发放奖励。");
    }

    /**
     * Verifies that C9's frozen hub/engineer site coordinates equal the already frozen C6 sites and that C9's
     * persisted engineer NPC id equals the frozen C6 engineer NPC id. Never reads mutable external JSON.
     */
    static PriorSiteCheck checkPriorSites(SeasonLedger ledger, Era3C9Content c9Content) {
        if (ledger == null || c9Content == null) {
            return PriorSiteCheck.fail("INVALID_ARGUMENT", "缺少账本或 C9 冻结内容，无法核对前置站点冻结。");
        }
        try {
            if (!ledger.isChapterCompleted(6) || !ledger.hasFrozenContentBinding(6)) {
                return PriorSiteCheck.fail("INVALID_C6_FROZEN_CONTENT",
                        "第 6 章尚未完成或缺少冻结绑定，无法核对西部公用营地枢纽与营地工程师冻结。");
            }
            Era2C6Content c6 = Era2C6Catalog.decodeFromLedger(ledger);
            C6Site c6Hub = c6.sites().get(Era2C6Models.HUB_SITE_ID);
            C9Site c9Hub = c9Content.sites().get(Era3C9Models.HUB_SITE_ID);
            if (c6Hub == null || c9Hub == null
                    || !c6Hub.worldName().equals(c9Hub.worldName())
                    || Double.compare(c6Hub.x(), c9Hub.x()) != 0
                    || Double.compare(c6Hub.y(), c9Hub.y()) != 0
                    || Double.compare(c6Hub.z(), c9Hub.z()) != 0) {
                return PriorSiteCheck.fail("PREREQ_SITE_MISMATCH",
                        "C9 西部公用营地坐标与第 6 章冻结枢纽不一致，拒绝开启。");
            }
            C6Site c6Engineer = c6.sites().get(Era2C6Models.ENGINEER_SITE_ID);
            C9Site c9Engineer = c9Content.sites().get(Era3C9Models.ENGINEER_SITE_ID);
            if (c6Engineer == null || c9Engineer == null
                    || !c6Engineer.worldName().equals(c9Engineer.worldName())
                    || Double.compare(c6Engineer.x(), c9Engineer.x()) != 0
                    || Double.compare(c6Engineer.y(), c9Engineer.y()) != 0
                    || Double.compare(c6Engineer.z(), c9Engineer.z()) != 0) {
                return PriorSiteCheck.fail("PREREQ_SITE_MISMATCH",
                        "C9 营地工程师站点坐标与第 6 章冻结工程师站点不一致，拒绝开启。");
            }
            if (c6.engineerNpcId() == null || !c6.engineerNpcId().equals(c9Content.engineerNpcId())) {
                return PriorSiteCheck.fail("PREREQ_NPC_MISMATCH",
                        "C9 营地工程师持久 NPC 标识与第 6 章冻结的营地工程师不一致，拒绝开启。");
            }
            return PriorSiteCheck.pass();
        } catch (RuntimeException ex) {
            return PriorSiteCheck.fail("INVALID_PREREQ_FROZEN_CONTENT",
                    "前置章节冻结内容未通过严格核验：" + ex.getMessage());
        }
    }
}
