package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1JsonLoader;
import io.wasteland.progression.era1.Era1Models.FrozenChapterContentSnapshot;
import io.wasteland.progression.era1.Era1Models.SiteRef;
import io.wasteland.progression.era2.Era2C6Models.C6Goal;
import io.wasteland.progression.era2.Era2C6Models.C6Site;
import io.wasteland.progression.era2.Era2C6Models.Era2C6Content;
import io.wasteland.progression.era2.Era2C7Models.C7Site;
import io.wasteland.progression.era2.Era2C7Models.Era2C7Content;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.List;
import java.util.Objects;

/**
 * Fail-closed chapter-opening gate for C7 ("工匠与医疗队").
 *
 * <p>C7 may be opened ONCE, only when ALL of the following are independently true:
 * <ol>
 *   <li>executed on the server primary thread with explicit isolated-QA C7 authorization;</li>
 *   <li>the existing ledger has no sticky fault, pause, pending donation/medical transaction or era transition;</li>
 *   <li>the ledger has CONFIRMED era 1 / difficulty 1 and Root's native difficulty proof proves the same;</li>
 *   <li>C6 is genuinely COMPLETED with a frozen content binding whose strict decode succeeds and whose
 *       mandatory goal counts are all at target;</li>
 *   <li>the tracked chapters are exactly 1..6 and C7 is the next sequential chapter;</li>
 *   <li>prior station freezes are consistent: C7's {@code candidate_w1_west_hub} coordinates equal the
 *       frozen C6 hub site, and C7's {@code landmark_p1_east_camp_a} equals the frozen C4 landmark;</li>
 *   <li>the supplied rules strictly decode as the synthetic C7 frozen snapshot (four stages, eleven goals,
 *       explicit fixture sites, hybrid rescue 48, vanilla station blocks, empty active reward pool).</li>
 * </ol>
 *
 * <p>The gate uses the SAME real {@link SeasonLedger#openChapter(FrozenChapterRules)} atomic open used by
 * earlier chapters. It never writes contributions/rewards, never opens C8 and never grants a reward.
 * Replays and cold restarts never re-freeze C7.
 */
public final class Era2C7OpenGate {
    private Era2C7OpenGate() {}

    /** Proof produced by Root on the primary thread; a plain boolean alone is never accepted from player input. */
    public record OpenProof(
            boolean mainThread,
            boolean qaC7Authorized,
            boolean nativeDifficultyVerified,
            int ledgerEra,
            int effectiveDifficulty,
            String detail,
            boolean productionAuthorized) {
        /** Historical 6-arg QA constructor; production flag defaults false. */
        public OpenProof(boolean mainThread, boolean qaC7Authorized, boolean nativeDifficultyVerified,
                         int ledgerEra, int effectiveDifficulty, String detail) {
            this(mainThread, qaC7Authorized, nativeDifficultyVerified, ledgerEra, effectiveDifficulty, detail, false);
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

    /** Package-visible prerequisite station check shared with the pure engine constructor. */
    record PriorSiteCheck(boolean ok, String code, String message) {
        static PriorSiteCheck pass() {
            return new PriorSiteCheck(true, "OK", "");
        }

        static PriorSiteCheck fail(String code, String message) {
            return new PriorSiteCheck(false, code, message);
        }
    }

    /** Pure read-only evaluation; never mutates the ledger. */
    public static Decision evaluate(SeasonLedger ledger, FrozenChapterRules c7Rules, OpenProof proof) {
        if (ledger == null || c7Rules == null || proof == null) {
            return Decision.denied("INVALID_ARGUMENT", "缺少账本、C7 冻结规则或开门证明。");
        }
        if (!proof.mainThread()) {
            return Decision.denied("NOT_MAIN_THREAD", "C7 开门仅允许在主线程执行。");
        }
        if (!proof.qaC7Authorized() && !proof.productionAuthorized()) {
            return Decision.denied("C7_NOT_AUTHORIZED", "未启用隔离 QA 或正式激活上下文的第 7 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return Decision.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，拒绝开启第 7 章。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return Decision.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务，拒绝开启第 7 章。");
        }
        if (ledger.eraTransitionState() != EraTransitionState.NONE) {
            return Decision.denied("ERA_TRANSITION_ACTIVE", "时代推进事务尚未完成，拒绝开启第 7 章。");
        }
        if (ledger.currentEra() != Era2C7Models.ERA) {
            return Decision.denied("ERA_NOT_CONFIRMED", "时代尚未确认为第 2 时代（era=1），拒绝开启第 7 章。");
        }
        if (ledger.currentDifficulty() != Era2C7Models.ERA) {
            return Decision.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 1，拒绝开启第 7 章。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era2C7Models.ERA
                || proof.effectiveDifficulty() != Era2C7Models.ERA) {
            return Decision.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（era=1, effectiveDifficulty=1），拒绝开启第 7 章。");
        }
        if (!ledger.isChapterCompleted(6) || !ledger.hasFrozenContentBinding(6)) {
            return Decision.denied("C6_NOT_COMPLETED", "第 6 章尚未完整完成或缺少冻结绑定，拒绝开启第 7 章。");
        }
        FrozenChapterRules c6Rules = ledger.frozenRules(6).orElse(null);
        if (c6Rules == null || !ledger.activeSeasonId().equals(c6Rules.seasonId())) {
            return Decision.denied("INVALID_C6_FROZEN_CONTENT", "C6 冻结规则缺失或赛季 ID 与账本不一致。");
        }
        try {
            Era2C6Content c6Content = Era2C6Catalog.decodeFrozenRules(c6Rules);
            for (C6Goal g : c6Content.goals()) {
                if (g.mandatory() && ledger.goalCount(6, g.goalId()) < g.target()) {
                    return Decision.denied("C6_NOT_COMPLETED",
                            "第 6 章仍有未达标的强制目标，拒绝开启第 7 章。");
                }
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C6_FROZEN_CONTENT", "C6 冻结内容未通过严格核验：" + ex.getMessage());
        }
        if (ledger.isChapterOpen(Era2C7Models.CHAPTER_ID)) {
            return Decision.denied("ALREADY_OPEN", "第 7 章已处于开放状态，不重复开启。");
        }
        if (ledger.isChapterCompleted(Era2C7Models.CHAPTER_ID)) {
            return Decision.denied("C7_ALREADY_COMPLETED", "第 7 章已完成，不重新开启。");
        }
        if (ledger.frozenRules(Era2C7Models.CHAPTER_ID).isPresent()) {
            return Decision.denied("C7_ALREADY_TRACKED", "第 7 章规则已冻结登记，拒绝改写或重复开启。");
        }
        if (!List.of(1, 2, 3, 4, 5, 6).equals(ledger.trackedChapters())) {
            return Decision.denied("UNEXPECTED_TRACKED_CHAPTERS",
                    "仅允许在已追踪章节恰好为 1..6 时开启第 7 章。");
        }
        if (ledger.nextChapterToOpen() != Era2C7Models.CHAPTER_ID) {
            return Decision.denied("C7_NOT_NEXT", "第 7 章不是当前顺序上的下一章。");
        }
        if (!ledger.activeSeasonId().equals(c7Rules.seasonId())) {
            return Decision.denied("INVALID_C7_FROZEN_CONTENT", "C7 冻结规则的赛季 ID 与账本不一致。");
        }
        Era2C7Content c7Content;
        try {
            c7Content = Era2C7Catalog.decodeFrozenRules(c7Rules);
            String expectedMode = proof.productionAuthorized()
                    ? Era2C7Models.MODE_PRODUCTION_CANONICAL : Era2C7Models.MODE_TEST_ONLY_SYNTHETIC;
            if (!expectedMode.equals(c7Content.mode())) {
                return Decision.denied("INVALID_C7_FROZEN_CONTENT",
                        "C7 冻结内容模式与授权来源不匹配（需 " + expectedMode + "）。");
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C7_FROZEN_CONTENT", "C7 冻结内容未通过严格核验：" + ex.getMessage());
        }
        PriorSiteCheck prior = checkPriorSites(ledger, c7Content);
        if (!prior.ok()) {
            return Decision.denied(prior.code(), prior.message());
        }
        return new Decision(true, false, "ALLOWED", "C7 全部开门条件已核实（尚未写入）。");
    }

    /** Evaluates all conditions and atomically opens/freezes C7 in the existing ledger when allowed. */
    public static Decision tryOpen(SeasonLedger ledger, FrozenChapterRules c7Rules, OpenProof proof) {
        Decision pre = evaluate(ledger, c7Rules, proof);
        if (!pre.allowed()) return pre;
        try {
            ledger.openChapter(c7Rules);
        } catch (RuntimeException ex) {
            return Decision.denied("OPEN_FAILED", "账本拒绝开启第 7 章：" + ex.getMessage());
        }
        if (!ledger.isChapterOpen(Era2C7Models.CHAPTER_ID) || ledger.isChapterCompleted(Era2C7Models.CHAPTER_ID)
                || !ledger.isChapterCompleted(6)
                || ledger.currentEra() != Era2C7Models.ERA || ledger.currentDifficulty() != Era2C7Models.ERA
                || ledger.eraTransitionState() != EraTransitionState.NONE
                || !List.of(1, 2, 3, 4, 5, 6, 7).equals(ledger.trackedChapters())) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后账本状态回读不一致，需人工核对。");
        }
        FrozenChapterRules stored = ledger.frozenRules(7).orElse(null);
        if (stored == null || !stored.rulesHash().equals(c7Rules.rulesHash())
                || !Objects.equals(stored.contentBinding(), c7Rules.contentBinding())) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后 C7 冻结规则/绑定回读不一致，需人工核对。");
        }
        for (GoalSpec g : c7Rules.goals()) {
            if (ledger.goalCount(7, g.goalId()) != 0) {
                return Decision.denied("OPEN_VERIFY_FAILED", "开启后检测到非零贡献计数，拒绝视为干净开启。");
            }
        }
        if (ledger.isChapterOpen(8) || ledger.isChapterCompleted(8) || ledger.frozenRules(8).isPresent()) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启第 7 章后检测到 C8 被异常自动开放，需人工核对。");
        }
        return new Decision(true, true, "OPENED",
                "第 7 章「工匠与医疗队」已按冻结规则开启；零贡献初始状态；未开启第 8 章、未发放奖励。");
    }

    /**
     * Verifies that C7's frozen hub equals the already-frozen C6 hub and its east-camp landmark equals the
     * already-frozen C4 landmark. Never reads mutable external JSON.
     */
    static PriorSiteCheck checkPriorSites(SeasonLedger ledger, Era2C7Content c7Content) {
        if (ledger == null || c7Content == null) {
            return PriorSiteCheck.fail("INVALID_ARGUMENT", "缺少账本或 C7 冻结内容，无法核对前置站点冻结。");
        }
        try {
            if (!ledger.isChapterCompleted(4) || !ledger.hasFrozenContentBinding(4)) {
                return PriorSiteCheck.fail("INVALID_C4_FROZEN_CONTENT",
                        "第 4 章尚未完成或缺少冻结绑定，无法核对既有东营地A地标。");
            }
            FrozenChapterContentSnapshot c4 = Era1JsonLoader.decodeFrozenChapterFromLedger(ledger, 4)
                    .orElse(null);
            if (c4 == null) {
                return PriorSiteCheck.fail("INVALID_C4_FROZEN_CONTENT", "第 4 章冻结内容无法解码。");
            }
            SiteRef c4East = c4.relevantSites().get(Era2C7Models.EAST_CAMP_A_SITE_ID);
            C7Site c7East = c7Content.sites().get(Era2C7Models.EAST_CAMP_A_SITE_ID);
            if (c4East == null || c7East == null || c4East.worldName() == null
                    || c4East.x() == null || c4East.y() == null || c4East.z() == null
                    || !c7East.worldName().equals(c4East.worldName())
                    || Double.compare(c7East.x(), c4East.x()) != 0
                    || Double.compare(c7East.y(), c4East.y()) != 0
                    || Double.compare(c7East.z(), c4East.z()) != 0) {
                return PriorSiteCheck.fail("PREREQ_SITE_MISMATCH",
                        "C7 东营地A坐标与第 4 章冻结既有地标不一致，拒绝开启。");
            }

            Era2C6Content c6 = Era2C6Catalog.decodeFromLedger(ledger);
            C6Site c6Hub = c6.sites().get(Era2C6Models.HUB_SITE_ID);
            C7Site c7Hub = c7Content.sites().get(Era2C7Models.HUB_SITE_ID);
            if (c6Hub == null || c7Hub == null
                    || !c6Hub.worldName().equals(c7Hub.worldName())
                    || Double.compare(c6Hub.x(), c7Hub.x()) != 0
                    || Double.compare(c6Hub.y(), c7Hub.y()) != 0
                    || Double.compare(c6Hub.z(), c7Hub.z()) != 0) {
                return PriorSiteCheck.fail("PREREQ_SITE_MISMATCH",
                        "C7 西部公用营地区域坐标与第 6 章冻结站点不一致，拒绝开启。");
            }
            return PriorSiteCheck.pass();
        } catch (RuntimeException ex) {
            return PriorSiteCheck.fail("INVALID_PREREQ_FROZEN_CONTENT",
                    "前置章节冻结内容未通过严格核验：" + ex.getMessage());
        }
    }
}
