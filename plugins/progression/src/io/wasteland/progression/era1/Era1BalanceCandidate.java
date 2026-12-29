package io.wasteland.progression.era1;

import java.util.Objects;
import java.util.function.IntPredicate;

/**
 * 独立的第一时代平衡候选。该类只做纯计算，不读取/写入 Bukkit、xApocalypse 或正式配置。
 *
 * <p>候选值只限制管理怪/受控活动预算；原版自然刷怪上限、刷怪周期、血月、伤害、移速和矿区
 * 呼吸参数保持基线值。Root 必须在真实章节解锁回执后，且仅在新赛季门开启时，显式调用
 * {@code applyOnUnlock(...)}；本类没有自动写盘能力。</p>
 */
public final class Era1BalanceCandidate {
    public static final String VERSION = "era1_p3_balance_v2";
    public static final String MANIFEST_VERSION = "p3-balance-v2-rev1";
    public static final int ERA = 0;
    public static final int CURRENT_MANAGED_CAP = 20;
    public static final int BASE_NATURAL_CAP = 12;
    public static final int BASE_NATURAL_PERIOD_TICKS = 5;
    public static final double BASE_DAMAGE = 2.0;
    public static final double BASE_SPEED = 0.23;
    public static final boolean BASE_BLOOD_MOON_ENABLED = false;

    private static final int[] MANAGED_CAP = {12, 15, 18, 20};
    /* 受控活动从同一管理预算取用；不是额外全局怪物池。C1/C2 仅提供安全接口，
       并不声称现有原生站防已经在这些章节启用。 */
    private static final int[] CONTROLLED_ACTIVITY_CAP = {2, 2, 3, 4};

    private Era1BalanceCandidate() {}

    public record ChapterBudget(
            int chapter,
            int managedMobCap,
            int controlledActivityCap,
            int naturalMobCap,
            int naturalCheckPeriodTicks,
            double damage,
            double speed,
            boolean bloodMoonEnabled) {
        public ChapterBudget {
            if (chapter < 1 || chapter > 4) throw new IllegalArgumentException("chapter");
            if (managedMobCap < 1 || managedMobCap > CURRENT_MANAGED_CAP) throw new IllegalArgumentException("managedMobCap");
            if (controlledActivityCap < 1 || controlledActivityCap > managedMobCap) throw new IllegalArgumentException("controlledActivityCap");
            if (naturalMobCap != BASE_NATURAL_CAP || naturalCheckPeriodTicks != BASE_NATURAL_PERIOD_TICKS) {
                throw new IllegalArgumentException("natural spawning baseline must remain unchanged");
            }
            if (Double.compare(damage, BASE_DAMAGE) != 0 || Double.compare(speed, BASE_SPEED) != 0) {
                throw new IllegalArgumentException("damage/speed baseline must remain unchanged");
            }
            if (bloodMoonEnabled != BASE_BLOOD_MOON_ENABLED) throw new IllegalArgumentException("blood moon baseline must remain unchanged");
        }

        public boolean isSameBudgetPool(int requestedEntities) {
            return requestedEntities >= 0 && requestedEntities <= controlledActivityCap
                    && requestedEntities <= managedMobCap;
        }
    }

    public record UnlockTrigger(String seasonId, String candidateVersion, int chapter, String unlockReceiptId) {
        public UnlockTrigger {
            seasonId = seasonId == null ? "" : seasonId.trim();
            candidateVersion = candidateVersion == null ? "" : candidateVersion.trim();
            unlockReceiptId = unlockReceiptId == null ? "" : unlockReceiptId.trim();
        }

        public boolean isBoundedRealUnlock() {
            return seasonId.equals(VERSION)
                    && candidateVersion.equals(MANIFEST_VERSION)
                    && chapter >= 1 && chapter <= 4
                    && unlockReceiptId.matches("[A-Za-z0-9_.:-]{1,128}");
        }
    }

    public record ApplyDecision(boolean accepted, String code, ChapterBudget before, ChapterBudget after) {
        public static ApplyDecision denied(String code, ChapterBudget before) {
            return new ApplyDecision(false, code, before, before);
        }
    }

    public static ChapterBudget forChapter(int chapter) {
        if (chapter < 1 || chapter > 4) throw new IllegalArgumentException("chapter must be 1..4");
        return new ChapterBudget(chapter, MANAGED_CAP[chapter - 1], CONTROLLED_ACTIVITY_CAP[chapter - 1],
                BASE_NATURAL_CAP, BASE_NATURAL_PERIOD_TICKS, BASE_DAMAGE, BASE_SPEED, BASE_BLOOD_MOON_ENABLED);
    }

    public static ChapterBudget initial() {
        return forChapter(1);
    }

    /** 返回当前已真实解锁章节的候选预算；不会跳过未完成章节。 */
    public static ChapterBudget forUnlockedChapter(int currentChapter, IntPredicate chapterUnlocked) {
        Objects.requireNonNull(chapterUnlocked, "chapterUnlocked");
        if (currentChapter < 1 || currentChapter > 4) throw new IllegalArgumentException("currentChapter");
        int last = 0;
        for (int ch = 1; ch <= currentChapter; ch++) {
            if (!chapterUnlocked.test(ch)) break;
            last = ch;
        }
        return forChapter(last == 0 ? 1 : last);
    }

    /** 只有明确的新版本、测试/隔离门和真实章节解锁回执同时满足时才允许应用。 */
    public static ApplyDecision applyOnUnlock(
            String seasonId,
            int chapter,
            boolean candidateGateOpen,
            boolean realChapterUnlock,
            ChapterBudget before) {
        if (before == null) return ApplyDecision.denied("NO_BEFORE_BUDGET", null);
        UnlockTrigger trigger = new UnlockTrigger(seasonId, MANIFEST_VERSION, chapter,
                realChapterUnlock ? "chapter-unlock-c" + chapter : "");
        if (!candidateGateOpen) return ApplyDecision.denied("CANDIDATE_GATE_CLOSED", before);
        if (!realChapterUnlock) return ApplyDecision.denied("REAL_UNLOCK_REQUIRED", before);
        if (!trigger.isBoundedRealUnlock()) return ApplyDecision.denied("NEW_VERSION_BINDING_REQUIRED", before);
        if (chapter != before.chapter() + 1 || chapter > 4) return ApplyDecision.denied("NON_SEQUENTIAL_UNLOCK", before);
        ChapterBudget after = forChapter(chapter);
        if (after.managedMobCap() < before.managedMobCap()
                || after.controlledActivityCap() < before.controlledActivityCap()) {
            return ApplyDecision.denied("BUDGET_REGRESSION", before);
        }
        return new ApplyDecision(true, "APPLY_CANDIDATE_ONLY", before, after);
    }

    /**
     * 受控活动请求的有界取值建议：同时受阶段活动上限、同池管理怪上限与当前剩余管理怪空间约束。
     * Native runtime 仍可拒绝/缩小请求，但不得借此突破原生单一 lease 或全局上限。
     */
    public static int boundedControlledRequest(ChapterBudget budget, int requestedEntities, int availableManagedRoom) {
        if (budget == null || requestedEntities < 0 || availableManagedRoom < 0) return 0;
        return Math.min(requestedEntities, Math.min(budget.controlledActivityCap(),
                Math.min(budget.managedMobCap(), availableManagedRoom)));
    }

    /** 受控防守/精英请求的安全边界；真实站防资格和 lease 仍由原生 runtime 决定。 */
    public static boolean admitsControlledActivity(ChapterBudget budget, int requestedEntities, boolean nativeLeaseGranted) {
        return budget != null && nativeLeaseGranted && budget.isSameBudgetPool(requestedEntities);
    }

    public static boolean preservesNaturalBaseline(ChapterBudget budget) {
        return budget != null
                && budget.naturalMobCap() == BASE_NATURAL_CAP
                && budget.naturalCheckPeriodTicks() == BASE_NATURAL_PERIOD_TICKS
                && Double.compare(budget.damage(), BASE_DAMAGE) == 0
                && Double.compare(budget.speed(), BASE_SPEED) == 0
                && !budget.bloodMoonEnabled();
    }
}
