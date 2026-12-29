package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1C1Engine.ActionResult;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityPrecheck;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonModels.PendingHybridMedicalTx;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.*;

/**
 * Deterministic pure-Java engine for the QA-only Era I Chapter 3 (C3: Field Rescue) native route.
 * Directly backed by the real {@link SeasonLedger} + the frozen C3 {@link FrozenChapterContentSnapshot}
 * (the same JSON that {@link Era1C2Engine} froze when C2 completed; weights / reward IDs / sites untouched).
 *
 * Stage routing (all four mandatory stages must complete in order; optional goals never block):
 * - Stage 1: bound medic NPC order + on-site triage recon (teleport shortcut rejected, frozen site radius).
 * - Stage 2: exact two-phase medical supply deliveries (PAPER / GLASS_BOTTLE / WHITE_WOOL / reagents).
 * - Stage 3: frozen hybrid_rescue group (target 48) - medical effective-use (+16, max 3) OR valid direct
 *   managed-zombie kill (+3, max 16) in ANY mix or accumulation; both lanes share one cap and one ledger goal.
 * - Stage 4: triage facility verification (per-column same-scope, read-only scan) + seal-kit deliveries +
 *   medic sign-off -> atomic C3 settlement and idempotent opening of the frozen bound C4 (era NOT advanced).
 *
 * Native-operator policy (fail closed, never simulated):
 * - The medical lane requires an external native operator switch ({@code medicalNativeEnabled}). When it is
 *   off, or the xApocalypse infection API is unavailable on the Paper side, every medical use is explicitly
 *   rejected with {@code MEDICAL_NATIVE_OPERATOR_BLOCKED}; progress can still be earned through real kills.
 * - A medical use is credited ONLY from a real before/after differential supplied by the native listener
 *   (exactly one item consumed AND a real infection state transition). Event cancellation is NOT an input:
 *   cancelling the interact/consume event never means "ineffective", and an unchanged state never counts.
 * - Kill credit reuses the C1/C2 verified direct-kill contract (managed, non-event, non-turned zombie, direct
 *   player killing blow, >=50% eligible player damage, fresh combat record).
 */
public final class Era1C3Engine {
    public static final int C3_CHAPTER_ID = 3;
    public static final int C4_CHAPTER_ID = 4;
    public static final String HYBRID_GOAL_ID = "c3_rescue_group";
    public static final String HYBRID_KILL_SOURCE_ID = "entity_attack";
    public static final int MAX_PENDING_MEDICAL_SNAPSHOTS = 64;

    private final SeasonLedger ledger;
    private final FrozenChapterContentSnapshot frozenC3;
    private final Map<String, GoalMetadata> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final String requiredExactMedicNpcId;
    private final boolean medicalNativeEnabled;
    private final Map<UUID, Long> lastTeleportEpochMs = new HashMap<>();
    private final Map<UUID, Long> lastFacilityVerifyEpochMs = new HashMap<>();
    private final LinkedHashMap<String, MedicalUseSnapshot> pendingMedicalBefore = new LinkedHashMap<>(16, 0.75f, true);
    private final boolean c4RecoveredOnInit;
    private final SeasonActorPolicy actorPolicy;
    private final Era1Manifest productionManifest;

    /**
     * Immutable native before/after snapshot of one medicine use.
     * {@code infectionObservable=false} means the InfectionManager read FAILED and infected/remainingSeconds are
     * unknown (never to be treated as "healthy"). {@code handAmount} counts main-slot items carrying the PDC id.
     */
    public record MedicalUseSnapshot(
            String medicineId, int handAmount, boolean infected, long remainingSeconds, boolean infectionObservable) {
        public MedicalUseSnapshot {
            medicineId = medicineId == null ? "" : medicineId.trim();
        }

        /** Convenience for fully observable snapshots (used by tests and verified native reads). */
        public MedicalUseSnapshot(String medicineId, int handAmount, boolean infected, long remainingSeconds) {
            this(medicineId, handAmount, infected, remainingSeconds, true);
        }

        public static MedicalUseSnapshot unobservable(String medicineId, int handAmount) {
            return new MedicalUseSnapshot(medicineId, handAmount, false, 0L, false);
        }
    }

    /** Result of phase 1 (durable reservation) of one medical use. */
    public record MedicalUseReservation(boolean reserved, String txId, ActionResult denial) {}

    public static final String CODE_UNOBSERVABLE_PENDING = "MEDICAL_UNOBSERVABLE_PENDING";
    public static final String CODE_DIFF_UNCERTAIN_PENDING = "MEDICAL_DIFF_UNCERTAIN_PENDING";

    public Era1C3Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, null, false, SeasonActorPolicy.qaOnly(), null);
    }

    public Era1C3Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, String requiredExactMedicNpcId) {
        this(ledger, territoryPolicy, requiredExactMedicNpcId, false, SeasonActorPolicy.qaOnly(), null);
    }

    public Era1C3Engine(
            SeasonLedger ledger,
            TerritoryPolicy territoryPolicy,
            String requiredExactMedicNpcId,
            boolean medicalNativeEnabled) {
        this(ledger, territoryPolicy, requiredExactMedicNpcId, medicalNativeEnabled, SeasonActorPolicy.qaOnly(), null);
    }

    /** P3-109 explicit actor policy constructor. Production passes productionRealPlayers() and the canonical manifest. */
    public Era1C3Engine(
            SeasonLedger ledger,
            TerritoryPolicy territoryPolicy,
            String requiredExactMedicNpcId,
            boolean medicalNativeEnabled,
            SeasonActorPolicy actorPolicy,
            Era1Manifest productionManifest) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.requiredExactMedicNpcId = (requiredExactMedicNpcId == null || requiredExactMedicNpcId.isBlank())
                ? null : requiredExactMedicNpcId.trim();
        this.medicalNativeEnabled = medicalNativeEnabled;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.productionManifest = productionManifest;
        this.frozenC3 = Era1JsonLoader.decodeFrozenChapterFromLedger(ledger, C3_CHAPTER_ID)
                .orElseThrow(() -> new IllegalStateException("ERA1_C3_REFUSED: chapter 3 has no verified frozen content binding"));
        if (productionManifest == null) {
            if (frozenC3.mode() != CompileMode.TEST_ONLY_SYNTHETIC) {
                throw new IllegalStateException("ERA1_C3_REFUSED: production mode C3 activation is forbidden; got " + frozenC3.mode());
            }
        } else {
            if (frozenC3.mode() != CompileMode.PRODUCTION_CANDIDATE) {
                throw new IllegalStateException("ERA1_C3_REFUSED: production activation requires PRODUCTION_CANDIDATE frozen content, got " + frozenC3.mode());
            }
            for (SiteRef ref : frozenC3.relevantSites().values()) {
                if (ref == null || ref.isSynthetic() || !ref.isProductionReady()) {
                    throw new IllegalStateException("ERA1_C3_REFUSED: production site not frozen ready/non-synthetic: " + (ref == null ? "-" : ref.refId()));
                }
            }
        }
        GoalMetadata hybrid = null;
        Map<String, GoalMetadata> m = new LinkedHashMap<>();
        for (GoalMetadata g : frozenC3.chapter().goals()) {
            m.put(g.goalId(), g);
            if (HYBRID_GOAL_ID.equals(g.goalId())) hybrid = g;
        }
        if (hybrid == null || hybrid.operationKind() != OperationKind.ADAPTER_ONE_OF_GROUP || hybrid.target() != SeasonModels.HYBRID_RESCUE_TARGET) {
            throw new IllegalStateException("ERA1_C3_REFUSED: frozen C3 lacks the verified hybrid_rescue group (target 48)");
        }
        this.goalsById = Collections.unmodifiableMap(m);
        this.c4RecoveredOnInit = recoverC4IfC3Completed();
    }

    public SeasonLedger ledger() { return ledger; }
    public SeasonActorPolicy actorPolicy() { return actorPolicy; }
    public FrozenChapterContentSnapshot frozenC3() { return frozenC3; }
    public Map<String, GoalMetadata> c3GoalsById() { return goalsById; }
    public boolean isMedicalNativeEnabled() { return medicalNativeEnabled; }
    public boolean wasC4RecoveredOnInit() { return c4RecoveredOnInit; }

    /**
     * Crash-boundary idempotent recovery: if C3 completed before a crash prevented C4 from opening,
     * opens the frozen bound C4 on cold restart. Never requests or applies an era advance (C4 is era 0).
     */
    public boolean recoverC4IfC3Completed() {
        if (!ledger.isChapterCompleted(C3_CHAPTER_ID)) return false;
        if (ledger.isChapterOpen(C4_CHAPTER_ID) || ledger.isChapterCompleted(C4_CHAPTER_ID)) return false;
        if (ledger.isPaused()
                || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return false;
        }
        if (ledger.currentEra() != 0) return false; // never open C4 across an era boundary
        FrozenChapterRules c4 = compileSyntheticBoundC4();
        ledger.openChapter(c4);
        return ledger.isChapterOpen(C4_CHAPTER_ID);
    }

    public void recordTeleport(UUID player, long epochMs) {
        if (player != null) lastTeleportEpochMs.put(player, epochMs);
    }

    // ------------------------------------------------------------------ Stage 1 / Stage 4: bound medic NPC

    public ActionResult onNpcInteract(
            UUID player,
            boolean registeredInNpcManager,
            String npcName,
            String npcId,
            String world,
            double npcX, double npcY, double npcZ,
            double playerX, double playerY, double playerZ) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!registeredInNpcManager) {
            return ActionResult.denied("UNREGISTERED_NPC", "该 NPC 未在 FancyNpcs 管理器中真实登记。");
        }
        if (!ledger.isChapterOpen(C3_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 3 章当前未处于开放状态。");
        }
        GoalMetadata openNpcGoal = findOpenGoalByOp(OperationKind.NPC_INTERACT);
        if (openNpcGoal == null) {
            return ActionResult.denied("STAGE_NOT_OPEN", "当前阶段暂无可完成的医官领单/终验目标。");
        }
        String siteRefId = openNpcGoal.siteRefs().get(0);
        if (!matchesBoundMedicNpc(siteRefId, npcName, npcId)) {
            return ActionResult.denied("UNLINKED_NPC", "该 NPC 标识与第 3 章绑定的战地医官不匹配（禁止同名冒充）。");
        }
        SiteRef ref = frozenC3.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || !ref.worldName().equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "NPC 所在世界与冻结医官站点不匹配。");
        }
        if (distSq(npcX, npcY, npcZ, ref.x(), ref.y(), ref.z()) > Era1C1Engine.NPC_PROXIMITY_RADIUS * Era1C1Engine.NPC_PROXIMITY_RADIUS) {
            return ActionResult.denied("NPC_OUT_OF_SITE", "医官位置偏离已登记站点范围。");
        }
        if (distSq(playerX, playerY, playerZ, npcX, npcY, npcZ) > Era1C1Engine.NPC_PROXIMITY_RADIUS * Era1C1Engine.NPC_PROXIMITY_RADIUS) {
            return ActionResult.denied("PLAYER_TOO_FAR", "请靠近战地医官后再交互。");
        }
        String receipt = "c3:npc:" + openNpcGoal.goalId() + ":" + siteRefId;
        int credited = ledger.creditObservation(C3_CHAPTER_ID, openNpcGoal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "该医官节点已登记或当前进度写入被阻塞。");
        }
        return finishCredit(openNpcGoal, credited, "已向战地医官完成：" + goalDisplayName(openNpcGoal.goalId()));
    }

    private boolean matchesBoundMedicNpc(String expectedSiteRefId, String npcName, String npcId) {
        if (requiredExactMedicNpcId != null) {
            return npcId != null && requiredExactMedicNpcId.equals(npcId.trim());
        }
        return npcName != null && expectedSiteRefId.equals(npcName.trim());
    }

    // ------------------------------------------------------------------ Stage 1: on-site triage recon (no teleport shortcut)

    public ActionResult onTriageReconVisit(UUID player, String world, double px, double py, double pz, long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterOpen(C3_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 3 章尚未开放（分诊勘察点对未授权阶段隐藏）。");
        }
        GoalMetadata goal = goalsById.get("c3_triage_recon");
        if (goal == null || !ledger.isGoalOpen(C3_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "分诊勘察已完成或当前阶段未开放。");
        }
        Long lastTp = lastTeleportEpochMs.get(player);
        if (lastTp != null && (nowEpochMs - lastTp) < Era1C1Engine.TELEPORT_VISIT_GUARD_MS) {
            return ActionResult.denied("TELEPORT_SHORTCUT", "刚执行传送后不可直接登记分诊勘察，请现场步行接近后再次交互。");
        }
        String siteRefId = goal.siteRefs().get(0);
        SiteRef ref = frozenC3.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || !ref.worldName().equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "当前世界与分诊勘察点不匹配。");
        }
        if (distSq(px, py, pz, ref.x(), ref.y(), ref.z()) > Era1C1Engine.OPTIONAL_VISIT_RADIUS * Era1C1Engine.OPTIONAL_VISIT_RADIUS) {
            return ActionResult.denied("TOO_FAR", "请抵达分诊勘察点（6 格内）后再交互登记。");
        }
        String receipt = "c3:recon:" + goal.goalId() + ":" + siteRefId;
        int credited = ledger.creditObservation(C3_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "分诊勘察已登记或当前进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "已完成急救点现场分诊勘察。");
    }

    // ------------------------------------------------------------------ Stage 2 / Stage 4: exact material deliveries

    public ActionResult onDonate(
            UUID player,
            String goalSelector,
            Integer requestedAmountOrNull,
            DonationInventoryGateway inv) {
        Objects.requireNonNull(inv, "inv");
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterOpen(C3_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 3 章当前未处于开放状态。");
        }
        GoalMetadata goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return ActionResult.denied("UNKNOWN_GOAL", "未找到第 3 章可交付目标：" + goalSelector);
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return ActionResult.denied("LEDGER_BLOCKED", "账本当前暂停或存在待核对事务，暂不可提交物资。");
        }
        if (!ledger.isGoalOpen(C3_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        int remaining = goal.target() - ledger.goalCount(C3_CHAPTER_ID, goal.goalId());
        if (remaining <= 0) {
            return ActionResult.denied("GOAL_COMPLETE", "该交付目标已满额。");
        }
        int have = inv.countPlainMaterial(player, goal.itemMaterial());
        if (have <= 0) {
            return ActionResult.denied("INSUFFICIENT_ITEMS", "背包中缺少可提交的原版 " + goal.itemMaterial() + "（忽略带自定义元数据物品）。");
        }
        int req = (requestedAmountOrNull == null) ? Math.min(have, remaining) : requestedAmountOrNull;
        if (req <= 0) {
            return ActionResult.denied("INVALID_AMOUNT", "提交数量必须为正整数。");
        }
        int offer = Math.min(Math.min(have, req), remaining);
        String txId = "c3-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt = ledger.reserveDonationTx(txId, C3_CHAPTER_ID, goal.goalId(), player, offer);
        if (reservedOpt.isEmpty()) {
            return ActionResult.denied("RESERVE_REFUSED", "无法预留交付事务（目标已满、已暂停或锁定）。");
        }
        PendingDonationTx reserved = reservedOpt.get();
        boolean debited;
        try {
            debited = inv.debitAndSave(player, goal.itemMaterial(), reserved.amount());
        } catch (UncertainDebitException ex) {
            return ActionResult.denied("UNCERTAIN_PENDING",
                    "扣物或保存结果不确定，事务 " + reserved.txId() + " 已保留挂起等待管理员核对，未自动重试。");
        }
        if (!debited) {
            ledger.resolveDonationTx(reserved.txId(), false);
            return ActionResult.denied("DEBIT_ABORTED", "扣物前背包已变化，已安全取消预留且未扣物。");
        }
        if (!ledger.resolveDonationTx(reserved.txId(), true)) {
            return ActionResult.denied("COMMIT_FAILED", "交付提交核销失败，等待管理员核对。");
        }
        return finishCredit(goal, reserved.amount(), "已交付 " + goalDisplayName(goal.goalId()) + " +" + reserved.amount());
    }

    public ActionResult reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return ActionResult.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (tx.chapterId() != C3_CHAPTER_ID) {
            return ActionResult.denied("WRONG_CHAPTER", "该待核对事务不属于第 3 章：" + txId);
        }
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return ActionResult.denied("NON_WHITELISTED_PLAYER", "拒绝核销非 QA 合成白名单账号的待核对捐献事务：" + txId);
        }
        if (!ledger.resolveDonationTx(txId, debited)) {
            return ActionResult.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
        }
        boolean c4Opened = recoverC4IfC3Completed();
        GoalMetadata g = goalsById.get(tx.goalId());
        return new ActionResult(true, ledger.isChapterCompleted(C3_CHAPTER_ID), c4Opened,
                "RECONCILED", "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=" + debited,
                tx.goalId(), debited ? tx.amount() : 0, ledger.goalCount(C3_CHAPTER_ID, tx.goalId()),
                g != null ? g.target() : 0);
    }

    // ------------------------------------------------------------------ Stage 3: hybrid rescue group

    /** Frozen mixed-track contract derived strictly from the frozen C3 JSON. */
    public record HybridTrackContract(int target, int medicalCredit, int medicalMaxEvents,
                                      int killCredit, int killMaxEvents, int current, int remaining,
                                      int medicalEventsStillCreditable, int killEventsStillCreditable) {}

    public HybridTrackContract hybridContract() {
        GoalMetadata goal = goalsById.get(HYBRID_GOAL_ID);
        int medCredit = 0;
        int killCredit = 0;
        int medMax = 0;
        int killMax = 0;
        for (OneOfTrack t : goal.oneOfTracks()) {
            if (t.operationKind() == OperationKind.MEDICAL_EFFECTIVE_USE) {
                medCredit = t.creditPerEvent();
                medMax = t.maxEvents();
            } else if (t.operationKind() == OperationKind.VALID_COMBAT_KILL) {
                killCredit = t.creditPerEvent();
                killMax = t.maxEvents();
            }
        }
        int current = ledger.goalCount(C3_CHAPTER_ID, HYBRID_GOAL_ID);
        int remaining = goal.target() - current;
        return new HybridTrackContract(goal.target(), medCredit, medMax, killCredit, killMax,
                current, Math.max(0, remaining),
                Math.min(medMax, (remaining + medCredit - 1) / medCredit),
                Math.min(killMax, (remaining + killCredit - 1) / killCredit));
    }

    /**
     * Phase 1 of a real medicine use: durably reserves +16 ONLY when the native operator is enabled and the
     * player is verifiably infected before the use (a healthy player can never start a medical credit).
     */
    public MedicalUseReservation beginMedicalUse(
            UUID player, MedicalUseSnapshot before, String world, long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return new MedicalUseReservation(false, null, ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。"));
        }
        if (!medicalNativeEnabled) {
            return new MedicalUseReservation(false, null, ActionResult.denied("MEDICAL_NATIVE_OPERATOR_BLOCKED",
                    "真实医疗原生算子未启用/未验收，医疗轨已显式阻塞（不以模拟进度代替）；可通过真实击杀完成救援目标。"));
        }
        if (!ledger.isChapterOpen(C3_CHAPTER_ID)) {
            return new MedicalUseReservation(false, null, ActionResult.denied("CHAPTER_NOT_OPEN", "第 3 章当前未处于开放状态。"));
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return new MedicalUseReservation(false, null, ActionResult.denied("LEDGER_BLOCKED", "账本当前暂停或存在待核对事务，暂不接受医疗使用。"));
        }
        GoalMetadata goal = goalsById.get(HYBRID_GOAL_ID);
        if (goal == null || !ledger.isGoalOpen(C3_CHAPTER_ID, goal.goalId())) {
            return new MedicalUseReservation(false, null, ActionResult.denied("STAGE_NOT_OPEN", "主动救援混合轨当前未开放或已满额。"));
        }
        String expectedWorld = primaryC3World();
        if (expectedWorld != null && !expectedWorld.equals(world)) {
            return new MedicalUseReservation(false, null, ActionResult.denied("WRONG_WORLD", "医疗使用所在世界与冻结医官站点不匹配。"));
        }
        String medicineId = before == null ? "" : before.medicineId();
        if (!medicalTrackMedicines().contains(medicineId)) {
            return new MedicalUseReservation(false, null, ActionResult.denied("UNKNOWN_MEDICINE", "该物品不是第 3 章认可的 xApocalypse 药品：" + medicineId));
        }
        if (before.handAmount() < 1) {
            return new MedicalUseReservation(false, null, ActionResult.denied("NO_MEDICINE_IN_HAND", "主手中没有可使用的药品。"));
        }
        if (!before.infectionObservable()) {
            // Infection state unknown: NEVER treat as healthy, NEVER reserve on a guess.
            return new MedicalUseReservation(false, null, ActionResult.denied(CODE_UNOBSERVABLE_PENDING,
                    "感染状态读取失败（不可观测），本次药品使用不预留、不计分；请稍后重试或联系管理员检查 xApocalypse。"));
        }
        if (!before.infected()) {
            // Healthy (or unobservable) state: xApocalypse consumes nothing -> nothing to reserve (no empty credit).
            return new MedicalUseReservation(false, null, ActionResult.denied("NOT_INFECTED_NO_EFFECT",
                    "当前未处于感染态，药品不会生效也不消耗（满血空刷不计）。"));
        }
        String txId = "c3-med-" + UUID.randomUUID();
        Optional<PendingHybridMedicalTx> reserved = ledger.reserveHybridMedicalTx(
                txId, C3_CHAPTER_ID, goal.goalId(), player, medicineId);
        if (reserved.isEmpty()) {
            return new MedicalUseReservation(false, null, ActionResult.denied("RESERVE_REFUSED", "无法预留医疗事务（目标已满、已暂停或锁定）。"));
        }
        rememberPendingBefore(txId, before);
        return new MedicalUseReservation(true, txId, null);
    }

    /**
     * Phase 2 of a real medicine use: evaluated purely from the before/after differential of the SAME native event.
     * Event cancellation is irrelevant. Outcomes:
     * - before or after unobservable (null / failed infection read / hand slot changed) or an inconsistent
     *   differential (medicine identity change, >=2 items, state change without consumption):
     *   the durable reservation is KEPT PENDING ({@link #CODE_UNOBSERVABLE_PENDING} /
     *   {@link #CODE_DIFF_UNCERTAIN_PENDING}) for console reconciliation - never a blind credit or release;
     * - confirmed unused (nothing consumed, infection unchanged): released WITHOUT credit;
     * - exactly one consumed: effective per the medicine rules (+16) or released WITHOUT credit.
     * A replayed txId is rejected because the reservation no longer exists.
     */
    public ActionResult completeMedicalUse(String txId, MedicalUseSnapshot after) {
        if (txId == null || txId.isBlank()) {
            return ActionResult.denied("INVALID_TX", "缺少医疗事务编号。");
        }
        Optional<PendingHybridMedicalTx> pendingOpt = ledger.pendingHybridMedicalTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return ActionResult.denied("MEDICAL_TX_NOT_FOUND", "医疗事务不存在或已核销（禁止重复提交）：" + txId);
        }
        PendingHybridMedicalTx tx = pendingOpt.get();
        if (tx.chapterId() != C3_CHAPTER_ID) {
            return ActionResult.denied("WRONG_CHAPTER", "该医疗事务不属于第 3 章：" + txId);
        }
        MedicalUseSnapshot before = pendingMedicalBefore.get(txId);
        GoalMetadata goal = goalsById.get(HYBRID_GOAL_ID);
        if (before == null || after == null || !before.infectionObservable() || !after.infectionObservable()) {
            return pendingResult(CODE_UNOBSERVABLE_PENDING, goal,
                    "药品使用前后状态不可观测，事务 " + txId + " 保持待核对（未记分、未解除预留）。");
        }
        if (!tx.medicineId().equals(before.medicineId()) || !tx.medicineId().equals(after.medicineId())) {
            return pendingResult(CODE_DIFF_UNCERTAIN_PENDING, goal,
                    "药品身份前后不一致，事务 " + txId + " 保持待核对（未记分、未解除预留）。");
        }
        int consumed = before.handAmount() - after.handAmount();
        boolean stateChanged = before.infected() != after.infected()
                || before.remainingSeconds() != after.remainingSeconds();
        boolean effective;
        if (consumed == 0 && !stateChanged) {
            effective = false; // confirmed unused: safe release without credit
        } else if (consumed == 1 && before.infected()) {
            effective = isEffectiveMedicalUse(tx.medicineId(), before, after);
        } else {
            return pendingResult(CODE_DIFF_UNCERTAIN_PENDING, goal,
                    "药品使用差分不确定（消耗 " + consumed + " / 感染状态变化 " + stateChanged + "），事务 " + txId + " 保持待核对。");
        }
        if (!ledger.resolveHybridMedicalTx(txId, effective)) {
            return ActionResult.denied("RESOLVE_FAILED", "医疗事务核销失败：" + txId);
        }
        pendingMedicalBefore.remove(txId);
        if (!effective) {
            return new ActionResult(false, false, false, "NO_EFFECTIVE_USE",
                    consumed == 0
                            ? "本次交互未真正使用药品（未消耗、感染状态未变化），不计入救援进度。"
                            : "药品已消耗但未产生可验证的真实疗效，不计入救援进度。",
                    goal.goalId(), 0, ledger.goalCount(C3_CHAPTER_ID, goal.goalId()), goal.target());
        }
        return finishCredit(goal, tx.amount(), "真实医疗救治已计入");
    }

    private ActionResult pendingResult(String code, GoalMetadata goal, String msg) {
        return new ActionResult(false, false, false, code, msg, goal.goalId(), 0,
                ledger.goalCount(C3_CHAPTER_ID, goal.goalId()), goal.target());
    }

    /**
     * Differential contract (xApocalypse 1.8.0-volcano, API-MAP §2.2):
     * - same PDC medicine id before and after, exactly ONE item consumed from the main hand;
     * - bandage: infected before AND still infected after (slows progression; remaining seconds unchanged);
     * - antibiotics: infected before AND (cured: infected false & remaining 0) OR (fever regression: remaining rises);
     * - z_antidote: infected before AND cured (infected false & remaining 0).
     */
    public static boolean isEffectiveMedicalUse(String medicineId, MedicalUseSnapshot before, MedicalUseSnapshot after) {
        if (medicineId == null || before == null || after == null || !before.infectionObservable() || !after.infectionObservable()) return false;
        if (!medicineId.equals(before.medicineId()) || !medicineId.equals(after.medicineId())) return false;
        if (before.handAmount() < 1 || after.handAmount() != before.handAmount() - 1) return false;
        boolean wasInfected = before.infected();
        switch (medicineId) {
            case "bandage":
                return wasInfected && after.infected();
            case "antibiotics":
                return wasInfected && ((!after.infected() && after.remainingSeconds() == 0)
                        || (after.infected() && after.remainingSeconds() > before.remainingSeconds()));
            case "z_antidote":
                return wasInfected && !after.infected() && after.remainingSeconds() == 0;
            default:
                return false;
        }
    }

    /** Audited console reconciliation of a pending hybrid medical tx (QA whitelist only). */
    public ActionResult reconcilePendingMedical(String txId, boolean verifiedEffectiveUse) {
        Optional<PendingHybridMedicalTx> pendingOpt = ledger.pendingHybridMedicalTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return ActionResult.denied("NOT_FOUND", "未找到匹配的待核对医疗事务：" + txId);
        }
        PendingHybridMedicalTx tx = pendingOpt.get();
        if (tx.chapterId() != C3_CHAPTER_ID) {
            return ActionResult.denied("WRONG_CHAPTER", "该医疗事务不属于第 3 章：" + txId);
        }
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return ActionResult.denied("NON_WHITELISTED_PLAYER", "拒绝核销非 QA 合成白名单账号的待核对医疗事务：" + txId);
        }
        if (!ledger.resolveHybridMedicalTx(txId, verifiedEffectiveUse)) {
            return ActionResult.denied("RESOLVE_FAILED", "医疗事务核销失败：" + txId);
        }
        pendingMedicalBefore.remove(txId);
        boolean c4Opened = recoverC4IfC3Completed();
        GoalMetadata goal = goalsById.get(HYBRID_GOAL_ID);
        return new ActionResult(true, ledger.isChapterCompleted(C3_CHAPTER_ID), c4Opened,
                "RECONCILED", "AUDIT_MEDICAL_RECONCILE txId=" + txId + " effective=" + verifiedEffectiveUse,
                goal.goalId(), verifiedEffectiveUse ? tx.amount() : 0,
                ledger.goalCount(C3_CHAPTER_ID, goal.goalId()), goal.target());
    }

    /** Observation lane of the hybrid group: one verified direct managed-zombie kill (+3, clamped to target). */
    public ActionResult onHybridKill(
            UUID directKiller,
            UUID zombieEntityUuid,
            String world,
            boolean managedZombie,
            boolean defenseEventMob,
            boolean turnedZombie,
            String lastDamageCause,
            double directKillerDamage,
            double totalEligiblePlayerDamage,
            double maxHealth,
            long lastDamageEpochMs,
            long nowEpochMs) {
        GoalMetadata goal = goalsById.get(HYBRID_GOAL_ID);
        ActionResult common = validateDirectKill(directKiller, zombieEntityUuid, world, managedZombie, defenseEventMob,
                turnedZombie, lastDamageCause, directKillerDamage, totalEligiblePlayerDamage, maxHealth,
                lastDamageEpochMs, nowEpochMs, goal);
        if (common != null) return common;
        String receipt = "c3:kill:" + goal.goalId() + ":" + zombieEntityUuid;
        int credited = ledger.creditHybridKill(C3_CHAPTER_ID, goal.goalId(), directKiller, receipt, HYBRID_KILL_SOURCE_ID);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "该击杀已计入救援进度、目标已满或进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "清障击杀已计入主动救援");
    }

    /** Optional variant sample: verified direct kill of a managed NURSE / SPITTER zombie (never blocks the chapter). */
    public ActionResult onOptionalVariantKill(
            UUID directKiller,
            UUID zombieEntityUuid,
            String world,
            String zombieVariant,
            boolean managedZombie,
            boolean defenseEventMob,
            boolean turnedZombie,
            String lastDamageCause,
            double directKillerDamage,
            double totalEligiblePlayerDamage,
            double maxHealth,
            long lastDamageEpochMs,
            long nowEpochMs) {
        GoalMetadata goal = goalsById.get("c3_opt_variant_sample");
        if (goal == null) {
            return ActionResult.denied("UNKNOWN_GOAL", "冻结第 3 章缺少可选变种样本目标。");
        }
        ActionResult common = validateDirectKill(directKiller, zombieEntityUuid, world, managedZombie, defenseEventMob,
                turnedZombie, lastDamageCause, directKillerDamage, totalEligiblePlayerDamage, maxHealth,
                lastDamageEpochMs, nowEpochMs, goal);
        if (common != null) return common;
        if (zombieVariant == null || !goal.filters().preferredVariants().contains(zombieVariant.trim().toUpperCase(Locale.ROOT))) {
            return ActionResult.denied("UNRECOGNIZED_VARIANT", "该感染者变种不属于护士/喷吐者样本。");
        }
        String receipt = "c3:variant:" + goal.goalId() + ":" + zombieEntityUuid;
        int credited = ledger.creditObservation(C3_CHAPTER_ID, goal.goalId(), directKiller, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "变种样本已登记或进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "已回收可选变种样本");
    }

    private ActionResult validateDirectKill(
            UUID directKiller, UUID zombieEntityUuid, String world,
            boolean managedZombie, boolean defenseEventMob, boolean turnedZombie, String lastDamageCause,
            double directKillerDamage, double totalEligiblePlayerDamage, double maxHealth,
            long lastDamageEpochMs, long nowEpochMs, GoalMetadata goal) {
        if (directKiller == null || zombieEntityUuid == null || !actorPolicy.allowsSharedContributionIdentity(directKiller)) {
            return ActionResult.denied("NOT_WHITELISTED", "direct killer not whitelisted");
        }
        if (!ledger.isChapterOpen(C3_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "chapter 3 not open");
        }
        if (goal == null || !ledger.isGoalOpen(C3_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", goal == null ? "goal missing" : goal.goalId() + " not open");
        }
        String expectedWorld = primaryC3World();
        if (expectedWorld != null && !expectedWorld.equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "wrong world");
        }
        if (!managedZombie || defenseEventMob || turnedZombie) {
            return ActionResult.denied("INVALID_MOB", "not an eligible managed zombie");
        }
        String causeUpper = lastDamageCause == null ? "NONE" : lastDamageCause.toUpperCase(Locale.ROOT);
        if (Era1C1Engine.AUTOMATED_DEATH_CAUSES.contains(causeUpper)
                || !Era1C1Engine.DIRECT_PLAYER_KILL_CAUSES.contains(causeUpper)) {
            return ActionResult.denied("NON_DIRECT_PLAYER_KILL", "environmental or non-direct killing blow excluded: " + causeUpper);
        }
        if ((nowEpochMs - lastDamageEpochMs) > Era1C1Engine.COMBAT_RECENCY_TTL_MS) {
            return ActionResult.denied("STALE_COMBAT_RECORD", "combat damage record expired");
        }
        if (directKillerDamage <= 0.0 || maxHealth <= 0.0 || totalEligiblePlayerDamage < maxHealth * 0.5) {
            return ActionResult.denied("INSUFFICIENT_PLAYER_DAMAGE", "player damage ratio < 0.5 or killer did not deal damage");
        }
        return null;
    }

    // ------------------------------------------------------------------ Stage 4: triage facility verification

    public FacilityPrecheck precheckTriageVerify(UUID player, String world, int bx, int by, int bz, long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。"));
        }
        if (!ledger.isChapterOpen(C3_CHAPTER_ID)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("CHAPTER_NOT_OPEN", "第 3 章当前未处于开放状态。"));
        }
        GoalMetadata goal = goalsById.get("c3_verify_triage");
        if (goal == null || !ledger.isGoalOpen(C3_CHAPTER_ID, goal.goalId())) {
            return new FacilityPrecheck(false, null, ActionResult.denied("STAGE_NOT_OPEN", "当前阶段未开放急救点设施核验（需先完成主动救援）。"));
        }
        Long prev = lastFacilityVerifyEpochMs.get(player);
        if (prev != null && (nowEpochMs - prev) < Era1C1Engine.FACILITY_VERIFY_COOLDOWN_MS) {
            return new FacilityPrecheck(false, null, ActionResult.denied("THROTTLED", "核验操作过于频繁，请 2 秒后重试。"));
        }
        lastFacilityVerifyEpochMs.put(player, nowEpochMs);

        FacilityScope centerClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (centerClaim.kind() == ScopeKind.FOREIGN_CLAIM) {
            return new FacilityPrecheck(false, null, ActionResult.denied("FOREIGN_PRIVATE_CLAIM", "禁止在他人私有领地内核验急救点设施。"));
        }
        if (centerClaim.kind() == ScopeKind.OWN_CLAIM) {
            return new FacilityPrecheck(true, centerClaim, null);
        }
        String triageSiteId = goal.siteRefs().get(0);
        SiteRef triageRef = frozenC3.relevantSites().get(triageSiteId);
        if (triageRef != null && world.equals(triageRef.worldName())
                && distSq(bx + 0.5, by, bz + 0.5, triageRef.x(), triageRef.y(), triageRef.z())
                        <= Era1C1Engine.PUBLIC_ZONE_RADIUS * Era1C1Engine.PUBLIC_ZONE_RADIUS) {
            return new FacilityPrecheck(true, FacilityScope.publicZone(triageSiteId), null);
        }
        return new FacilityPrecheck(false, null, ActionResult.denied(
                "UNREGISTERED_LOCATION", "请在已登记公共急救点区域或本人合法领地内执行急救点核验。"));
    }

    public boolean columnMatchesTriageScope(FacilityScope scope, String world, int bx, int by, int bz, UUID player) {
        if (scope == null) return false;
        FacilityScope colClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return colClaim.kind() == ScopeKind.OWN_CLAIM && scope.scopeId().equals(colClaim.scopeId());
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            if (colClaim.kind() != ScopeKind.UNCLAIMED) return false;
            SiteRef ref = frozenC3.relevantSites().get(scope.scopeId());
            return ref != null && world.equals(ref.worldName())
                    && distSq(bx + 0.5, by, bz + 0.5, ref.x(), ref.y(), ref.z())
                            <= Era1C1Engine.PUBLIC_ZONE_RADIUS * Era1C1Engine.PUBLIC_ZONE_RADIUS;
        }
        return false;
    }

    public ActionResult completeTriageVerify(
            UUID player,
            FacilityScope verifiedScope,
            String world,
            int bx, int by, int bz,
            Map<String, Integer> sameScopeBlockCounts) {
        if (verifiedScope == null || (verifiedScope.kind() != ScopeKind.OWN_CLAIM && verifiedScope.kind() != ScopeKind.PUBLIC_ZONE)) {
            return ActionResult.denied("INVALID_SCOPE", "无效的核验权属范围。");
        }
        GoalMetadata goal = goalsById.get("c3_verify_triage");
        if (goal == null || !ledger.isGoalOpen(C3_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "当前阶段未开放急救点设施核验。");
        }
        Map<String, Integer> counts = sameScopeBlockCounts == null ? Map.of() : sameScopeBlockCounts;
        List<String> missing = new ArrayList<>();
        for (var req : goal.facilityComponents().entrySet()) {
            int have = counts.getOrDefault(req.getKey(), 0);
            if (have < req.getValue()) {
                missing.add(req.getKey() + " " + have + "/" + req.getValue());
            }
        }
        if (!missing.isEmpty()) {
            return ActionResult.denied("MISSING_COMPONENTS", "同一权属范围内急救点设施未齐备，缺少：" + String.join("、", missing));
        }
        String receipt = "c3:facility:" + goal.goalId() + ":" + world + ":" + bx + ":" + by + ":" + bz;
        int credited = ledger.creditObservation(C3_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "急救点核验已登记或当前进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "战地急救点功能组合现场只读核验通过！");
    }

    // ------------------------------------------------------------------ Completion & C4 auto-open

    private ActionResult finishCredit(GoalMetadata goal, int delta, String msg) {
        int newCount = ledger.goalCount(C3_CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(C3_CHAPTER_ID);
        boolean c4Opened = completed && recoverC4IfC3Completed();
        return new ActionResult(true, completed, c4Opened, "OK", msg, goal.goalId(), delta, newCount, goal.target());
    }

    /** Freezes bound C4 from the same deterministic TEST_ONLY manifest family the frozen C3 came from. */
    public FrozenChapterRules compileSyntheticBoundC4() {
        if (productionManifest != null) {
            return Era1Compiler.compile(productionManifest).frozenRulesFor(C4_CHAPTER_ID);
        }
        String world = primaryC3World();
        if (world == null) world = "wasteland";
        SiteRef medic = frozenC3.relevantSites().get(Era1C2Engine.C3_MEDIC_SITE);
        SiteRef recon = frozenC3.relevantSites().get(Era1C2Engine.C3_TRIAGE_RECON_SITE);
        SiteRef triage = frozenC3.relevantSites().get(Era1C2Engine.C3_TRIAGE_SITE);
        Map<String, double[]> c3Coords = new TreeMap<>();
        if (medic != null) c3Coords.put(Era1C2Engine.C3_MEDIC_SITE, new double[]{medic.x(), medic.y(), medic.z()});
        if (recon != null) c3Coords.put(Era1C2Engine.C3_TRIAGE_RECON_SITE, new double[]{recon.x(), recon.y(), recon.z()});
        if (triage != null) c3Coords.put(Era1C2Engine.C3_TRIAGE_SITE, new double[]{triage.x(), triage.y(), triage.z()});
        Era1Manifest m = Era1Catalog.buildTestOnlySyntheticManifest(
                frozenC3.seasonId(), frozenC3.schemaVersion(),
                world, world,
                11.5, 72.0, 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0);
        m = Era1Catalog.withSyntheticSiteCoords(m, c3Coords);
        return Era1Compiler.compile(m).frozenRulesFor(C4_CHAPTER_ID);
    }

    // ------------------------------------------------------------------ Helpers & UI metadata

    private Set<String> medicalTrackMedicines() {
        GoalMetadata goal = goalsById.get(HYBRID_GOAL_ID);
        for (OneOfTrack t : goal.oneOfTracks()) {
            if (t.operationKind() == OperationKind.MEDICAL_EFFECTIVE_USE) {
                return Set.copyOf(t.filters().medicines());
            }
        }
        return Set.of();
    }

    private void rememberPendingBefore(String txId, MedicalUseSnapshot before) {
        if (pendingMedicalBefore.size() >= MAX_PENDING_MEDICAL_SNAPSHOTS) {
            Iterator<String> it = pendingMedicalBefore.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        pendingMedicalBefore.put(txId, before);
    }

    public GoalMetadata resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        GoalMetadata exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == OperationKind.DELIVER) return exact;
        String mapped = switch (norm) {
            case "dressings_paper", "paper" -> "c3_deliver_dressings_paper";
            case "dressings_glass_bottle", "glass_bottle" -> "c3_deliver_dressings_glass_bottle";
            case "dressings_white_wool", "white_wool" -> "c3_deliver_dressings_white_wool";
            case "reagents_glistering_melon_slice", "glistering_melon_slice" -> "c3_deliver_reagents_glistering_melon_slice";
            case "reagents_honey_bottle", "honey_bottle" -> "c3_deliver_reagents_honey_bottle";
            case "seal_kit_paper" -> "c3_deliver_seal_kit_paper";
            case "seal_kit_glistering_melon_slice" -> "c3_deliver_seal_kit_glistering_melon_slice";
            default -> null;
        };
        return mapped == null ? null : goalsById.get(mapped);
    }

    public static String shortDonateAlias(String goalId) {
        return switch (goalId) {
            case "c3_deliver_dressings_paper" -> "dressings_paper";
            case "c3_deliver_dressings_glass_bottle" -> "dressings_glass_bottle";
            case "c3_deliver_dressings_white_wool" -> "dressings_white_wool";
            case "c3_deliver_reagents_glistering_melon_slice" -> "reagents_glistering_melon_slice";
            case "c3_deliver_reagents_honey_bottle" -> "reagents_honey_bottle";
            case "c3_deliver_seal_kit_paper" -> "seal_kit_paper";
            case "c3_deliver_seal_kit_glistering_melon_slice" -> "seal_kit_glistering_melon_slice";
            default -> goalId;
        };
    }

    public static String goalDisplayName(String goalId) {
        return switch (goalId) {
            case "c3_npc_brief" -> "向战地医官领取救援任务";
            case "c3_triage_recon" -> "现场勘察急救点分诊区";
            case "c3_deliver_dressings_paper" -> "提交绷带用纸";
            case "c3_deliver_dressings_glass_bottle" -> "提交药剂玻璃瓶";
            case "c3_deliver_dressings_white_wool" -> "提交绷带用白色羊毛";
            case "c3_deliver_reagents_glistering_melon_slice" -> "提交试剂闪烁的西瓜片";
            case "c3_deliver_reagents_honey_bottle" -> "提交试剂蜂蜜瓶";
            case "c3_rescue_group" -> "主动救援（真实救治 ×16 / 清障击杀 ×3，合计 48）";
            case "c3_verify_triage" -> "核验战地急救点设施";
            case "c3_deliver_seal_kit_paper" -> "提交急救封存包用纸";
            case "c3_deliver_seal_kit_glistering_melon_slice" -> "提交急救封存包试剂";
            case "c3_medic_signoff" -> "向战地医官完成急救点终验";
            case "c3_opt_variant_sample" -> "【可选】回收护士/喷吐者变种样本";
            default -> goalId;
        };
    }

    public List<GoalMetadata> currentlyOpenC3Goals() {
        if (!ledger.isChapterOpen(C3_CHAPTER_ID)) return List.of();
        List<GoalMetadata> out = new ArrayList<>();
        for (GoalMetadata g : frozenC3.chapter().goals()) {
            if (ledger.isGoalOpen(C3_CHAPTER_ID, g.goalId())) {
                out.add(g);
            }
        }
        return List.copyOf(out);
    }

    public String primaryC3World() {
        SiteRef ref = frozenC3.relevantSites().get(Era1C2Engine.C3_MEDIC_SITE);
        if (ref == null) {
            for (GoalMetadata g : frozenC3.chapter().goals()) {
                if (g.operationKind() == OperationKind.NPC_INTERACT && !g.siteRefs().isEmpty()) {
                    ref = frozenC3.relevantSites().get(g.siteRefs().get(0));
                    break;
                }
            }
        }
        return ref != null ? ref.worldName() : null;
    }

    private GoalMetadata findOpenGoalByOp(OperationKind kind) {
        for (GoalMetadata g : frozenC3.chapter().goals()) {
            if (g.operationKind() == kind && ledger.isGoalOpen(C3_CHAPTER_ID, g.goalId())) {
                return g;
            }
        }
        return null;
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2;
        double dy = y1 - y2;
        double dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }
}
