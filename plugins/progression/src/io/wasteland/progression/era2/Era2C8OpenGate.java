package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1JsonLoader;
import io.wasteland.progression.era1.Era1Models.FrozenChapterContentSnapshot;
import io.wasteland.progression.era1.Era1Models.SiteRef;
import io.wasteland.progression.era2.Era2C6Models.C6Site;
import io.wasteland.progression.era2.Era2C6Models.Era2C6Content;
import io.wasteland.progression.era2.Era2C7Models.C7Goal;
import io.wasteland.progression.era2.Era2C8Models.C8Site;
import io.wasteland.progression.era2.Era2C8Models.Era2C8Content;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.GoalSpec;
import java.util.List;
import java.util.Objects;

/**
 * Fail-closed chapter-opening gate for C8 ("第一条补给航线").
 *
 * <p>C8 may be opened ONCE, only when ALL of the following are independently true:
 * <ol>
 *   <li>executed on the server primary thread with explicit isolated-QA C8 authorization;</li>
 *   <li>the existing ledger has no sticky fault, pause, pending donation/medical transaction or era transition;</li>
 *   <li>the ledger has CONFIRMED era 1 / difficulty 1 and Root's native difficulty proof proves the same;</li>
 *   <li>C7 is genuinely COMPLETED with a frozen content binding whose strict decode succeeds and whose
 *       mandatory goal counts are all at target;</li>
 *   <li>the tracked chapters are exactly 1..7 and C8 is the next sequential chapter;</li>
 *   <li>the C4 signal terminal, C6 signal terminal and C8 terminal coordinates are frozen-identical
 *       ({@code npc_signal_terminal}, wasteland 36.5/72/36.5), and C8's old-signal-station generator slot is
 *       the frozen 39/72/36 slot derived from the P1 old_signal_station binding;</li>
 *   <li>the supplied rules strictly decode as the synthetic C8 frozen snapshot (four stages, ten goals,
 *       explicit Root-confirmed fixture route/terminal/generator, empty active reward pool).</li>
 * </ol>
 *
 * <p>The gate uses the SAME real {@link SeasonLedger#openChapter(FrozenChapterRules)} atomic open used by
 * earlier chapters. It never writes C8 contributions/rewards, never opens C9 and never grants a reward.
 * Replays and cold restarts never re-freeze C8.
 */
public final class Era2C8OpenGate {
    private Era2C8OpenGate() {}

    /** Proof produced by Root on the primary thread; a plain boolean alone is never accepted from player input. */
    public record OpenProof(
            boolean mainThread,
            boolean qaC8Authorized,
            boolean nativeDifficultyVerified,
            int ledgerEra,
            int effectiveDifficulty,
            String detail,
            boolean productionAuthorized) {
        /** Historical 6-arg QA constructor; production flag defaults false. */
        public OpenProof(boolean mainThread, boolean qaC8Authorized, boolean nativeDifficultyVerified,
                         int ledgerEra, int effectiveDifficulty, String detail) {
            this(mainThread, qaC8Authorized, nativeDifficultyVerified, ledgerEra, effectiveDifficulty, detail, false);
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

    /** Package-visible prerequisite site check shared with the pure engine constructor. */
    record PriorSiteCheck(boolean ok, String code, String message) {
        static PriorSiteCheck pass() {
            return new PriorSiteCheck(true, "OK", "");
        }

        static PriorSiteCheck fail(String code, String message) {
            return new PriorSiteCheck(false, code, message);
        }
    }

    /** Pure read-only evaluation; never mutates the ledger. */
    public static Decision evaluate(SeasonLedger ledger, FrozenChapterRules c8Rules, OpenProof proof) {
        if (ledger == null || c8Rules == null || proof == null) {
            return Decision.denied("INVALID_ARGUMENT", "缺少账本、C8 冻结规则或开门证明。");
        }
        if (!proof.mainThread()) {
            return Decision.denied("NOT_MAIN_THREAD", "C8 开门仅允许在主线程执行。");
        }
        if (!proof.qaC8Authorized() && !proof.productionAuthorized()) {
            return Decision.denied("C8_NOT_AUTHORIZED", "未启用隔离 QA 或正式激活上下文的第 8 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return Decision.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，拒绝开启第 8 章。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return Decision.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务，拒绝开启第 8 章。");
        }
        if (ledger.eraTransitionState() != EraTransitionState.NONE) {
            return Decision.denied("ERA_TRANSITION_ACTIVE", "时代推进事务尚未完成，拒绝开启第 8 章。");
        }
        if (ledger.currentEra() != Era2C8Models.ERA) {
            return Decision.denied("ERA_NOT_CONFIRMED", "时代尚未确认为第 2 时代（era=1），拒绝开启第 8 章。");
        }
        if (ledger.currentDifficulty() != Era2C8Models.ERA) {
            return Decision.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 1，拒绝开启第 8 章。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era2C8Models.ERA
                || proof.effectiveDifficulty() != Era2C8Models.ERA) {
            return Decision.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（era=1, effectiveDifficulty=1），拒绝开启第 8 章。");
        }
        if (!ledger.isChapterCompleted(7) || !ledger.hasFrozenContentBinding(7)) {
            return Decision.denied("C7_NOT_COMPLETED", "第 7 章尚未完整完成或缺少冻结绑定，拒绝开启第 8 章。");
        }
        FrozenChapterRules c7Rules = ledger.frozenRules(7).orElse(null);
        if (c7Rules == null || !ledger.activeSeasonId().equals(c7Rules.seasonId())) {
            return Decision.denied("INVALID_C7_FROZEN_CONTENT", "C7 冻结规则缺失或赛季 ID 与账本不一致。");
        }
        try {
            Era2C7Catalog.decodeFrozenRules(c7Rules);
            for (C7Goal g : Era2C7Catalog.decodeFrozenRules(c7Rules).goals()) {
                if (g.mandatory() && ledger.goalCount(7, g.goalId()) < g.target()) {
                    return Decision.denied("C7_NOT_COMPLETED",
                            "第 7 章仍有未达标的强制目标，拒绝开启第 8 章。");
                }
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C7_FROZEN_CONTENT", "C7 冻结内容未通过严格核验：" + ex.getMessage());
        }
        if (ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)) {
            return Decision.denied("ALREADY_OPEN", "第 8 章已处于开放状态，不重复开启。");
        }
        if (ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID)) {
            return Decision.denied("C8_ALREADY_COMPLETED", "第 8 章已完成，不重新开启。");
        }
        if (ledger.frozenRules(Era2C8Models.CHAPTER_ID).isPresent()) {
            return Decision.denied("C8_ALREADY_TRACKED", "第 8 章规则已冻结登记，拒绝改写或重复开启。");
        }
        if (!List.of(1, 2, 3, 4, 5, 6, 7).equals(ledger.trackedChapters())) {
            return Decision.denied("UNEXPECTED_TRACKED_CHAPTERS",
                    "仅允许在已追踪章节恰好为 1..7 时开启第 8 章。");
        }
        if (ledger.nextChapterToOpen() != Era2C8Models.CHAPTER_ID) {
            return Decision.denied("C8_NOT_NEXT", "第 8 章不是当前顺序上的下一章。");
        }
        if (!ledger.activeSeasonId().equals(c8Rules.seasonId())) {
            return Decision.denied("INVALID_C8_FROZEN_CONTENT", "C8 冻结规则的赛季 ID 与账本不一致。");
        }
        Era2C8Content c8Content;
        try {
            c8Content = Era2C8Catalog.decodeFrozenRules(c8Rules);
            String expectedMode = proof.productionAuthorized()
                    ? Era2C8Models.MODE_PRODUCTION_CANONICAL : Era2C8Models.MODE_TEST_ONLY_SYNTHETIC;
            if (!expectedMode.equals(c8Content.mode())) {
                return Decision.denied("INVALID_C8_FROZEN_CONTENT",
                        "C8 冻结内容模式与授权来源不匹配（需 " + expectedMode + "）。");
            }
        } catch (RuntimeException ex) {
            return Decision.denied("INVALID_C8_FROZEN_CONTENT", "C8 冻结内容未通过严格核验：" + ex.getMessage());
        }
        PriorSiteCheck prior = checkPriorSites(ledger, c8Content);
        if (!prior.ok()) {
            return Decision.denied(prior.code(), prior.message());
        }
        return new Decision(true, false, "ALLOWED", "C8 全部开门条件已核实（尚未写入）。");
    }

    /** Evaluates all conditions and atomically opens/freezes C8 in the existing ledger when allowed. */
    public static Decision tryOpen(SeasonLedger ledger, FrozenChapterRules c8Rules, OpenProof proof) {
        Decision pre = evaluate(ledger, c8Rules, proof);
        if (!pre.allowed()) return pre;
        try {
            ledger.openChapter(c8Rules);
        } catch (RuntimeException ex) {
            return Decision.denied("OPEN_FAILED", "账本拒绝开启第 8 章：" + ex.getMessage());
        }
        if (!ledger.isChapterOpen(Era2C8Models.CHAPTER_ID) || ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID)
                || !ledger.isChapterCompleted(7)
                || ledger.currentEra() != Era2C8Models.ERA || ledger.currentDifficulty() != Era2C8Models.ERA
                || ledger.eraTransitionState() != EraTransitionState.NONE
                || !List.of(1, 2, 3, 4, 5, 6, 7, 8).equals(ledger.trackedChapters())) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后账本状态回读不一致，需人工核对。");
        }
        FrozenChapterRules stored = ledger.frozenRules(8).orElse(null);
        if (stored == null || !stored.rulesHash().equals(c8Rules.rulesHash())
                || !Objects.equals(stored.contentBinding(), c8Rules.contentBinding())) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启后 C8 冻结规则/绑定回读不一致，需人工核对。");
        }
        for (GoalSpec g : c8Rules.goals()) {
            if (ledger.goalCount(8, g.goalId()) != 0) {
                return Decision.denied("OPEN_VERIFY_FAILED", "开启后检测到非零贡献计数，拒绝视为干净开启。");
            }
        }
        if (ledger.isChapterOpen(9) || ledger.isChapterCompleted(9) || ledger.frozenRules(9).isPresent()) {
            return Decision.denied("OPEN_VERIFY_FAILED", "开启第 8 章后检测到 C9 被异常自动开放，需人工核对。");
        }
        return new Decision(true, true, "OPENED",
                "第 8 章「第一条补给航线」已按冻结规则开启；零贡献初始状态；未开启第 9 章、未发放奖励。");
    }

    /**
     * Verifies that C4/C6/C8 frozen signal-terminal coordinates are identical and that C8's generator slot is
     * the frozen P1 old_signal_station 39/72/36 slot. Never reads mutable external JSON.
     */
    static PriorSiteCheck checkPriorSites(SeasonLedger ledger, Era2C8Content c8Content) {
        if (ledger == null || c8Content == null) {
            return PriorSiteCheck.fail("INVALID_ARGUMENT", "缺少账本或 C8 冻结内容，无法核对前置站点冻结。");
        }
        try {
            if (!ledger.isChapterCompleted(4) || !ledger.hasFrozenContentBinding(4)) {
                return PriorSiteCheck.fail("INVALID_C4_FROZEN_CONTENT",
                        "第 4 章尚未完成或缺少冻结绑定，无法核对信号站终端坐标。");
            }
            FrozenChapterContentSnapshot c4 = Era1JsonLoader.decodeFrozenChapterFromLedger(ledger, 4)
                    .orElse(null);
            if (c4 == null) {
                return PriorSiteCheck.fail("INVALID_C4_FROZEN_CONTENT", "第 4 章冻结内容无法解码。");
            }
            SiteRef c4Terminal = c4.relevantSites().get(Era2C8Models.TERMINAL_SITE_ID);
            C8Site c8Terminal = c8Content.sites().get(Era2C8Models.TERMINAL_SITE_ID);
            if (!sameSite(c4Terminal, c8Terminal)) {
                return PriorSiteCheck.fail("PREREQ_SITE_MISMATCH",
                        "C8 信号站终端坐标与第 4 章冻结的 npc_signal_terminal 不一致，拒绝开启。");
            }

            if (!ledger.isChapterCompleted(6) || !ledger.hasFrozenContentBinding(6)) {
                return PriorSiteCheck.fail("INVALID_C6_FROZEN_CONTENT",
                        "第 6 章尚未完成或缺少冻结绑定，无法核对信号站终端坐标。");
            }
            Era2C6Content c6 = Era2C6Catalog.decodeFromLedger(ledger);
            C6Site c6Terminal = c6.sites().get(Era2C6Models.SIGNAL_TERMINAL_SITE_ID);
            if (!sameSite(c6Terminal, c8Terminal)) {
                return PriorSiteCheck.fail("PREREQ_SITE_MISMATCH",
                        "C8 信号站终端坐标与第 6 章冻结终端不一致，拒绝开启。");
            }

            C8Site generator = c8Content.sites().get(Era2C8Models.GENERATOR_SITE_ID);
            if (generator == null || !Era2C8Models.REQUIRED_WORLD.equals(generator.worldName())
                    || Double.compare(generator.x(), Era2C8Models.GENERATOR_X) != 0
                    || Double.compare(generator.y(), Era2C8Models.GENERATOR_Y) != 0
                    || Double.compare(generator.z(), Era2C8Models.GENERATOR_Z) != 0) {
                return PriorSiteCheck.fail("PREREQ_SITE_MISMATCH",
                        "C8 发电机槽位与冻结的 P1 old_signal_station 39/72/36 槽位不一致，拒绝开启。");
            }
            C8Site route = c8Content.sites().get(Era2C8Models.ROUTE_SITE_ID);
            if (route == null || !Era2C8Models.REQUIRED_WORLD.equals(route.worldName())
                    || Double.compare(route.x(), Era2C8Models.ROUTE_X) != 0
                    || Double.compare(route.y(), Era2C8Models.ROUTE_Y) != 0
                    || Double.compare(route.z(), Era2C8Models.ROUTE_Z) != 0) {
                return PriorSiteCheck.fail("PREREQ_SITE_MISMATCH",
                        "C8 航线站点与冻结的 P1 航线首检查点不一致，拒绝开启。");
            }
            return PriorSiteCheck.pass();
        } catch (RuntimeException ex) {
            return PriorSiteCheck.fail("INVALID_PREREQ_FROZEN_CONTENT",
                    "前置章节冻结内容未通过严格核验：" + ex.getMessage());
        }
    }

    private static boolean sameSite(SiteRef ref, C8Site site) {
        return ref != null && site != null && ref.worldName() != null
                && ref.x() != null && ref.y() != null && ref.z() != null
                && site.worldName().equals(ref.worldName())
                && Double.compare(site.x(), ref.x()) == 0
                && Double.compare(site.y(), ref.y()) == 0
                && Double.compare(site.z(), ref.z()) == 0;
    }

    private static boolean sameSite(C6Site c6, C8Site c8) {
        return c6 != null && c8 != null && c6.worldName().equals(c8.worldName())
                && Double.compare(c6.x(), c8.x()) == 0
                && Double.compare(c6.y(), c8.y()) == 0
                && Double.compare(c6.z(), c8.z()) == 0;
    }
}
