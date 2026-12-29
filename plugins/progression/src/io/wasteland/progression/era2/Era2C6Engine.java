package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era2.Era2C6Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C6Evidence.CoalBurnOperation;
import io.wasteland.progression.era2.Era2C6Evidence.CoalFacilityRegistration;
import io.wasteland.progression.era2.Era2C6Evidence.FacilityComponent;
import io.wasteland.progression.era2.Era2C6Evidence.FacilitySnapshot;
import io.wasteland.progression.era2.Era2C6Evidence.LanternPlacement;
import io.wasteland.progression.era2.Era2C6Evidence.LanternPresence;
import io.wasteland.progression.era2.Era2C6Evidence.LanternRemoval;
import io.wasteland.progression.era2.Era2C6Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C6Evidence.SignoffSnapshot;
import io.wasteland.progression.era2.Era2C6Evidence.SiteVisit;
import io.wasteland.progression.era2.Era2C6Models.C6Goal;
import io.wasteland.progression.era2.Era2C6Models.C6Site;
import io.wasteland.progression.era2.Era2C6Models.Era2C6Content;
import io.wasteland.progression.era2.Era2C6Models.GoalOperation;
import io.wasteland.progression.era2.Era2C6OpenGate.OpenProof;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Deterministic, pure-Java stage engine for the isolated Era II C6 ("点亮营地") slice.
 *
 * <p>The engine consumes ONLY frozen C6 content strictly decoded from the existing {@link SeasonLedger}
 * ({@link Era2C6Catalog#decodeFromLedger(SeasonLedger)}). It never opens chapters, never opens C7, never
 * grants rewards, never invents a second ledger and never reads mutable external JSON. Every action requires
 * the explicit QA/native-difficulty proof produced by callers on the primary thread; a proof object supplied by
 * tests is only a synthetic fixture, never real native proof.
 *
 * <p>Persistent semantics use only existing ledger mechanisms:
 * <ul>
 *   <li>Stage 1/3/4 observations: {@code creditObservation} with deterministic receipts and global
 *       {@code e.<rawEventId>} deduplication.</li>
 *   <li>Stage 2 deliveries: {@code reserveDonationTx -> gateway debit -> resolveDonationTx}, never direct
 *       inventory mutation by the pure engine and never {@code creditObservation} for donate goals.</li>
 *   <li>Lantern unique positions: the position-derived receipt is stored in the ledger dedup keys; re-place
 *       after break is rejected by the atomic ledger dedup, and sign-off re-checks actual present blocks
 *       against those persisted receipts.</li>
 *   <li>Coal-generator orders: every operation identity maps to a deterministic dedup receipt; credit is
 *       attributed ONLY to the explicit registered team representative (never an async operator guess).</li>
 * </ul>
 *
 * <p>Native event capture, real facility/team registry sources, read-only world scans and live entry points
 * remain the future Bukkit bridge's responsibility.
 */
public final class Era2C6Engine {
    public static final double NPC_PROXIMITY_RADIUS = Era1C1Engine.NPC_PROXIMITY_RADIUS;
    public static final double SITE_VISIT_RADIUS = Era1C1Engine.OPTIONAL_VISIT_RADIUS;
    public static final double HUB_ZONE_RADIUS = Era1C1Engine.PUBLIC_ZONE_RADIUS;
    public static final long TELEPORT_VISIT_GUARD_MS = Era1C1Engine.TELEPORT_VISIT_GUARD_MS;
    public static final long COMBAT_RECENCY_TTL_MS = Era1C1Engine.COMBAT_RECENCY_TTL_MS;
    public static final int MIN_COMBAT_DAMAGE_BASIS_POINTS = 5_000;
    public static final int MAX_PENDING_COAL_OPERATIONS = 64;
    public static final int MAX_TEAM_MEMBERS = 64;
    public static final String COAL_FUEL_ID = "COAL";
    public static boolean validCoalFuelId(String id) { return "COAL".equals(id) || "CHARCOAL".equals(id); }

    private static final String REFUSED_PREFIX = "ERA2_C6_REFUSED: ";
    private static final int MAX_COORD = 30_000_000;

    public record C6Result(
            boolean credited,
            boolean chapterCompleted,
            String code,
            String message,
            String goalId,
            int delta,
            int newCount,
            int target) {
        public static C6Result denied(String code, String message) {
            return new C6Result(false, false, code, message, "", 0, 0, 0);
        }
    }

    private record Problem(String code, String message) {}

    private final SeasonLedger ledger;
    private final Era2C6Content frozenC6;
    private final Map<String, C6Goal> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final SeasonActorPolicy actorPolicy;
    private final Map<UUID, Long> lastTeleportEpochMs = new HashMap<>();
    private final Set<UUID> teleportArrivalGuarded = new HashSet<>();
    private final BlockingQueue<CoalBurnOperation> pendingCoalOperations =
            new ArrayBlockingQueue<>(MAX_PENDING_COAL_OPERATIONS);

    public Era2C6Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, SeasonActorPolicy.qaOnly());
    }

    /** P3-109 explicit actor policy constructor; QA callers keep the historical constructor unchanged. */
    public Era2C6Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, SeasonActorPolicy actorPolicy) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.frozenC6 = Era2C6Catalog.decodeFromLedger(ledger);
        Map<String, C6Goal> mapped = new LinkedHashMap<>();
        for (C6Goal g : frozenC6.goals()) mapped.put(g.goalId(), g);
        this.goalsById = Collections.unmodifiableMap(mapped);
        if (!goalsById.containsKey(Era2C6Models.GOAL_NPC_BRIEF)
                || !goalsById.containsKey(Era2C6Models.GOAL_VISIT_HUB_TERMINAL)
                || !goalsById.containsKey(Era2C6Models.GOAL_VERIFY_POWER_HUB)
                || !goalsById.containsKey(Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER)
                || !goalsById.containsKey(Era2C6Models.GOAL_PLACE_CAMP_LIGHTS)
                || !goalsById.containsKey(Era2C6Models.GOAL_PATROL_LIT_PERIMETER)
                || !goalsById.containsKey(Era2C6Models.GOAL_ENGINEER_SIGNOFF)) {
            throw refused("frozen C6 content is missing required goals");
        }
        if (engineerSite() == null || hubSite() == null || terminalSite() == null) {
            throw refused("frozen C6 content is missing explicit fixture sites");
        }
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED_PREFIX + detail);
    }

    public SeasonLedger ledger() { return ledger; }
    public Era2C6Content frozenC6() { return frozenC6; }
    public Map<String, C6Goal> c6GoalsById() { return goalsById; }
    public TerritoryPolicy territoryPolicy() { return territoryPolicy; }
    public C6Site engineerSite() { return frozenC6.sites().get(Era2C6Models.ENGINEER_SITE_ID); }
    public C6Site hubSite() { return frozenC6.sites().get(Era2C6Models.HUB_SITE_ID); }
    public C6Site terminalSite() { return frozenC6.sites().get(Era2C6Models.SIGNAL_TERMINAL_SITE_ID); }
    public String primaryWorld() { return frozenC6.worldName(); }
    public String engineerNpcId() { return frozenC6.engineerNpcId(); }

    public List<C6Goal> currentlyOpenC6Goals() {
        if (!ledger.isChapterOpen(Era2C6Models.CHAPTER_ID)) return List.of();
        List<C6Goal> out = new ArrayList<>();
        for (C6Goal g : frozenC6.goals()) {
            if (ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, g.goalId())) out.add(g);
        }
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------ teleport visit guard

    public void recordTeleport(UUID player, long epochMs) {
        if (player != null) lastTeleportEpochMs.put(player, epochMs);
    }

    public void recordTeleportDestination(UUID player, long epochMs, String world, double x, double y, double z) {
        if (player == null) return;
        lastTeleportEpochMs.put(player, epochMs);
        if (withinTerminalVisit(world, x, y, z)) teleportArrivalGuarded.add(player);
        else teleportArrivalGuarded.remove(player);
    }

    public void clearTeleportArrivalIfOutside(UUID player, String world, double x, double y, double z) {
        if (player == null || !teleportArrivalGuarded.contains(player)) return;
        if (!withinTerminalVisit(world, x, y, z)) teleportArrivalGuarded.remove(player);
    }

    public boolean isTeleportArrivalGuarded(UUID player) {
        return player != null && teleportArrivalGuarded.contains(player);
    }

    private boolean withinTerminalVisit(String world, double x, double y, double z) {
        C6Site site = terminalSite();
        if (site == null || world == null || !site.worldName().equals(world)) return false;
        return finite(x, y, z) && distSq(x, y, z, site.x(), site.y(), site.z()) <= SITE_VISIT_RADIUS * SITE_VISIT_RADIUS;
    }

    // ------------------------------------------------------------------ stage 1 / stage 4 NPC

    /** Records the stage-1 engineer brief only. Stage-4 sign-off requires {@link #onEngineerSignoff}. */
    public C6Result onNpcInteract(UUID player, NpcInteraction evidence, OpenProof proof) {
        C6Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C6Result access = checkAccess(proof);
        if (access != null) return access;

        C6Goal goal = goalsById.get(Era2C6Models.GOAL_NPC_BRIEF);
        if (goal == null || goal.operationKind() != GoalOperation.NPC_INTERACT) {
            return C6Result.denied("GOAL_MISSING", "冻结第 6 章缺少营地工程师报到目标。");
        }
        if (ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C6Result.denied("ALREADY_CREDITED", "营地工程师报到已登记。");
        }
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, goal.goalId())) {
            return C6Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可向营地工程师报到。");
        }
        Problem npcProblem = validateNpc(evidence);
        if (npcProblem != null) return C6Result.denied(npcProblem.code(), npcProblem.message());

        String receipt = "c6:npc:" + goal.goalId() + ":" + Era2C6Models.ENGINEER_SITE_ID;
        if (ledger.hasEventDedupKey(receipt)) {
            return C6Result.denied("ALREADY_CREDITED", "营地工程师报到节点已登记。");
        }
        C6Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("营地工程师报到节点已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已向营地工程师报到：点亮营地供电任务。");
    }

    /**
     * Final sign-off. Requires the real NPC, every mandatory prerequisite, a fresh same-network authorized
     * facility snapshot, and the actual 8 registered lantern positions still present.
     */
    public C6Result onEngineerSignoff(
            UUID player,
            NpcInteraction npcEvidence,
            SignoffSnapshot signoff,
            OpenProof proof) {
        C6Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C6Result access = checkAccess(proof);
        if (access != null) return access;

        C6Goal goal = goalsById.get(Era2C6Models.GOAL_ENGINEER_SIGNOFF);
        if (goal == null || goal.operationKind() != GoalOperation.NPC_INTERACT) {
            return C6Result.denied("GOAL_MISSING", "冻结第 6 章缺少工程师签收目标。");
        }
        if (ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C6Result.denied("ALREADY_CREDITED", "营地供电枢纽已签收。");
        }
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, goal.goalId())) {
            return C6Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可签收营地供电枢纽。");
        }
        Problem npcProblem = validateNpc(npcEvidence);
        if (npcProblem != null) return C6Result.denied(npcProblem.code(), npcProblem.message());

        List<String> missing = new ArrayList<>();
        for (C6Goal g : frozenC6.goals()) {
            if (!g.mandatory() || g.goalId().equals(Era2C6Models.GOAL_ENGINEER_SIGNOFF)) continue;
            if (ledger.goalCount(Era2C6Models.CHAPTER_ID, g.goalId()) < g.target()) {
                missing.add(goalDisplayName(g.goalId()));
            }
        }
        if (!missing.isEmpty()) {
            return C6Result.denied("PREREQUISITES_INCOMPLETE",
                    "仍有前置目标未真实完成，不能签收：" + String.join("、", missing));
        }
        if (signoff == null) return C6Result.denied("INVALID_ARGUMENT", "缺少签收前真实设施与灯笼只读快照。");
        if (!primaryWorld().equals(signoff.worldName())) {
            return C6Result.denied("WRONG_WORLD", "签收快照世界与第 6 章冻结世界不匹配。");
        }

        C6Goal powerHubGoal = goalsById.get(Era2C6Models.GOAL_VERIFY_POWER_HUB);
        C6Goal placeGoal = goalsById.get(Era2C6Models.GOAL_PLACE_CAMP_LIGHTS);
        if (powerHubGoal == null || placeGoal == null) {
            return C6Result.denied("GOAL_MISSING", "冻结第 6 章缺少供电设施或灯笼放置目标。");
        }
        Problem facilityProblem = validateFacilitySnapshot(player, powerHubGoal, signoff.facility());
        if (facilityProblem != null) {
            return C6Result.denied(facilityProblem.code(),
                    "签收前真实设施复核未通过：" + facilityProblem.message());
        }
        Problem lanternProblem = validatePresentLanterns(
                player, powerHubGoal, signoff.facility(), signoff.presentLanterns(), placeGoal);
        if (lanternProblem != null) {
            return C6Result.denied(lanternProblem.code(), lanternProblem.message());
        }

        C6Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String receipt = "c6:npc:" + goal.goalId() + ":" + Era2C6Models.ENGINEER_SITE_ID;
        if (ledger.hasEventDedupKey(receipt)) {
            return C6Result.denied("ALREADY_CREDITED", "营地供电枢纽签收节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("营地供电枢纽签收已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已向营地工程师签收营地供电枢纽。");
    }

    private Problem validateNpc(NpcInteraction evidence) {
        if (evidence == null) return new Problem("INVALID_ARGUMENT", "缺少 NPC 交互证据。");
        if (!evidence.registeredInNpcManager()) {
            return new Problem("UNREGISTERED_NPC", "该 NPC 未在 FancyNpcs 管理器中真实登记。");
        }
        if (!engineerNpcId().equals(evidence.npcId())) {
            return new Problem("UNLINKED_NPC", "该 NPC 标识与第 6 章绑定的营地工程师不匹配（禁止同名冒充）。");
        }
        C6Site site = engineerSite();
        if (site == null || !site.worldName().equals(evidence.worldName())) {
            return new Problem("WRONG_WORLD", "NPC 所在世界与冻结站点不匹配。");
        }
        if (!finite(evidence.npcX(), evidence.npcY(), evidence.npcZ(),
                evidence.playerX(), evidence.playerY(), evidence.playerZ())) {
            return new Problem("INVALID_POSITION", "NPC 或玩家坐标不可用。");
        }
        if (distSq(evidence.npcX(), evidence.npcY(), evidence.npcZ(), site.x(), site.y(), site.z())
                > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return new Problem("NPC_OUT_OF_SITE", "营地工程师位置偏离已登记站点范围。");
        }
        if (distSq(evidence.playerX(), evidence.playerY(), evidence.playerZ(),
                evidence.npcX(), evidence.npcY(), evidence.npcZ())
                > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return new Problem("PLAYER_TOO_FAR", "请靠近营地工程师后再交互。");
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 1 walk-in terminal visit

    public C6Result onVisitSignalTerminal(UUID player, SiteVisit evidence, OpenProof proof) {
        C6Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C6Result access = checkAccess(proof);
        if (access != null) return access;

        C6Goal goal = goalsById.get(Era2C6Models.GOAL_VISIT_HUB_TERMINAL);
        if (goal == null || goal.operationKind() != GoalOperation.FIELD_NODE_VISIT) {
            return C6Result.denied("GOAL_MISSING", "冻结第 6 章缺少信号站终端到访目标。");
        }
        if (ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C6Result.denied("ALREADY_CREDITED", "信号站终端到访已登记。");
        }
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, goal.goalId())) {
            return C6Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可登记信号站终端到访。");
        }
        if (evidence == null) return C6Result.denied("INVALID_ARGUMENT", "缺少终端到访现场证据。");

        C6Site site = terminalSite();
        if (site == null || !site.worldName().equals(evidence.worldName())) {
            return C6Result.denied("WRONG_WORLD", "当前世界与冻结信号站终端站点不匹配。");
        }
        if (!finite(evidence.playerX(), evidence.playerY(), evidence.playerZ())) {
            return C6Result.denied("INVALID_POSITION", "玩家坐标或到访时间不可用。");
        }
        if (evidence.observedEpochMs() <= 0L) {
            return C6Result.denied("INVALID_TIME", "到访时间不可用。");
        }
        if (!evidence.chunkLoaded()) {
            return C6Result.denied("CHUNK_NOT_LOADED", "信号站终端区块尚未加载；请步行接近后重试。");
        }
        if (distSq(evidence.playerX(), evidence.playerY(), evidence.playerZ(), site.x(), site.y(), site.z())
                > SITE_VISIT_RADIUS * SITE_VISIT_RADIUS) {
            return C6Result.denied("TOO_FAR", "请步行抵达信号站终端现场（6 格内）后再登记。");
        }
        if (evidence.usedCoordCoupon() && goal.restrictions().disallowCoordCouponShortcut()) {
            return C6Result.denied("COORD_COUPON_SHORTCUT", "坐标券捷径不可用于信号站终端现场到访。");
        }
        if (!evidence.visibleOrC4Unlocked()
                && (goal.restrictions().hideBeforeDiscovery()
                || Era2C6Models.DISCLOSURE_GATE_PUBLIC_OR_C4.equals(goal.restrictions().siteDisclosureGate()))) {
            return C6Result.denied("SITE_HIDDEN", "该终端尚未公开或未由第 4 章解锁，当前不可登记。");
        }
        if (teleportArrivalGuarded.contains(player)) {
            return C6Result.denied("TELEPORT_ARRIVAL_GUARD",
                    "传送或坐标券落点不能直接登记；请步行离开终端 6 格范围后重新接近。");
        }
        Long lastTp = lastTeleportEpochMs.get(player);
        if (lastTp != null && (evidence.observedEpochMs() - lastTp) < TELEPORT_VISIT_GUARD_MS) {
            return C6Result.denied("TELEPORT_SHORTCUT",
                    "刚执行传送后 5 秒内不可直接登记信号站终端，请现场步行接近。");
        }
        String receipt = "c6:visit:" + goal.goalId() + ":" + site.refId();
        if (ledger.hasEventDedupKey(receipt)) {
            return C6Result.denied("ALREADY_CREDITED", "信号站终端到访节点已登记。");
        }
        C6Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("信号站终端到访节点已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已现场登记 C4 信号站终端：营地终端节点。");
    }

    // ------------------------------------------------------------------ stage 2 safe donations

    public C6Result onDonate(
            UUID player,
            String goalSelector,
            Integer requestedAmountOrNull,
            DonationInventoryGateway inventory,
            OpenProof proof) {
        C6Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C6Result access = checkAccess(proof);
        if (access != null) return access;
        if (inventory == null) return C6Result.denied("INVALID_ARGUMENT", "缺少安全捐献背包网关。");

        C6Goal goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return C6Result.denied("UNKNOWN_GOAL", "未找到第 6 章可交付目标：" + goalSelector);
        }
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, goal.goalId())) {
            return C6Result.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        C6Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;

        int remaining = goal.target() - ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId());
        if (remaining <= 0) return C6Result.denied("GOAL_COMPLETE", "该交付目标已满额。");
        int have = inventory.countPlainMaterial(player, goal.itemMaterial());
        if (have <= 0) {
            return C6Result.denied("INSUFFICIENT_ITEMS",
                    "背包中缺少可提交的原版 " + goal.itemMaterial() + "（忽略带自定义元数据物品）。");
        }
        int requested = requestedAmountOrNull == null ? Math.min(have, remaining) : requestedAmountOrNull;
        if (requested <= 0) return C6Result.denied("INVALID_AMOUNT", "提交数量必须为正整数。");
        int offer = Math.min(Math.min(have, requested), remaining);

        String txId = "c6-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt;
        try {
            reservedOpt = ledger.reserveDonationTx(
                    txId, Era2C6Models.CHAPTER_ID, goal.goalId(), player, offer);
        } catch (RuntimeException ex) {
            return C6Result.denied("LEDGER_FAULT", "交付预留写入异常，未扣除物品，请核对账本。");
        }
        if (reservedOpt.isEmpty()) {
            return C6Result.denied("RESERVE_REFUSED", "无法预留交付事务（目标已满、已暂停或锁定）。");
        }
        PendingDonationTx reserved = reservedOpt.get();
        boolean debited;
        try {
            debited = inventory.debitAndSave(player, goal.itemMaterial(), reserved.amount());
        } catch (UncertainDebitException ex) {
            return C6Result.denied("UNCERTAIN_PENDING",
                    "扣物或保存结果不确定，事务 " + reserved.txId() + " 已保留挂起等待管理员核对，未自动重试。");
        }
        if (!debited) {
            try {
                if (!ledger.resolveDonationTx(reserved.txId(), false)) {
                    return C6Result.denied("LEDGER_FAULT", "取消交付预留时账本状态不一致，请管理员核对。");
                }
            } catch (RuntimeException ex) {
                return C6Result.denied("LEDGER_FAULT", "取消交付预留时账本异常，未计分，请管理员核对。");
            }
            return C6Result.denied("DEBIT_ABORTED", "扣物前背包已变化，已安全取消预留且未扣物。");
        }
        try {
            if (!ledger.resolveDonationTx(reserved.txId(), true)) {
                return C6Result.denied("COMMIT_FAILED", "交付提交核销失败，等待管理员核对。");
            }
        } catch (RuntimeException ex) {
            return C6Result.denied("COMMIT_FAILED", "交付提交写入异常，物品已扣除但计分未确认，等待管理员核对。");
        }
        return finishCredit(goal, reserved.amount(),
                "已交付 " + goalDisplayName(goal.goalId()) + " +" + reserved.amount());
    }

    public C6Result reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return C6Result.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (tx.chapterId() != Era2C6Models.CHAPTER_ID) {
            return C6Result.denied("WRONG_CHAPTER", "该待核对事务不属于第 6 章：" + txId);
        }
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return C6Result.denied("NON_WHITELISTED_PLAYER",
                    "拒绝核销非 QA 合成白名单账号的待核对捐献事务：" + txId);
        }
        C6Goal goal = goalsById.get(tx.goalId());
        if (goal == null || goal.operationKind() != GoalOperation.DELIVER) {
            return C6Result.denied("WRONG_GOAL", "该待核对事务不是第 6 章交付目标：" + txId);
        }
        try {
            if (!ledger.resolveDonationTx(txId, debited)) {
                return C6Result.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return C6Result.denied("LEDGER_FAULT", "捐献事务核销异常，等待管理员核对：" + txId);
        }
        if (debited) {
            return finishCredit(goal, tx.amount(),
                    "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=true");
        }
        return new C6Result(true, ledger.isChapterCompleted(Era2C6Models.CHAPTER_ID), "RECONCILED",
                "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=false",
                tx.goalId(), 0, ledger.goalCount(Era2C6Models.CHAPTER_ID, tx.goalId()), goal.target());
    }

    public C6Goal resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        C6Goal exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == GoalOperation.DELIVER) return exact;
        String mapped = switch (norm) {
            case "copper", "copper_ingot" -> Era2C6Models.GOAL_DELIVER_COPPER_INGOT;
            case "redstone", "redstone_dust" -> Era2C6Models.GOAL_DELIVER_REDSTONE;
            case "gold", "gold_ingot" -> Era2C6Models.GOAL_DELIVER_GOLD_INGOT;
            case "lantern" -> Era2C6Models.GOAL_DELIVER_LANTERN;
            case "glass" -> Era2C6Models.GOAL_DELIVER_GLASS;
            default -> null;
        };
        return mapped == null ? null : goalsById.get(mapped);
    }

    // ------------------------------------------------------------------ stage 3 read-only facility verification

    public C6Result onVerifyFacility(UUID player, String goalId, FacilitySnapshot snapshot, OpenProof proof) {
        C6Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C6Result access = checkAccess(proof);
        if (access != null) return access;

        C6Goal goal = goalId == null ? null : goalsById.get(goalId.trim());
        if (goal == null || goal.operationKind() != GoalOperation.FACILITY_VERIFY
                || (!Era2C6Models.GOAL_VERIFY_POWER_HUB.equals(goal.goalId())
                && !Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK.equals(goal.goalId()))) {
            return C6Result.denied("UNKNOWN_GOAL", "未知的第 6 章设施只读核验目标：" + goalId);
        }
        if (ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C6Result.denied("ALREADY_CREDITED", "该设施核验目标已登记。");
        }
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, goal.goalId())) {
            return C6Result.denied("STAGE_NOT_OPEN", "当前阶段未开放该设施只读核验。");
        }
        Problem problem = validateFacilitySnapshot(player, goal, snapshot);
        if (problem != null) return C6Result.denied(problem.code(), problem.message());

        C6Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String siteRef = goal.siteRefs().get(0);
        String receipt = "c6:facility:" + goal.goalId() + ":" + siteRef;
        if (ledger.hasEventDedupKey(receipt)) {
            return C6Result.denied("ALREADY_CREDITED", "该设施核验节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("该设施核验已登记或当前进度写入被阻塞。");
        String message = Era2C6Models.GOAL_VERIFY_POWER_HUB.equals(goal.goalId())
                ? "营地供电枢纽核验通过：煤发电机与能源调节器位于同一网络与许可范围。"
                : "可选核验通过：登记范围内已有红石灯 2 盏（只读，不阻塞主线）。";
        return finishCredit(goal, credited, message);
    }

    private Problem validateFacilitySnapshot(UUID player, C6Goal goal, FacilitySnapshot snapshot) {
        if (snapshot == null) return new Problem("INVALID_ARGUMENT", "缺少设施只读快照。");
        if (goal.siteRefs().isEmpty()) return new Problem("GOAL_MISSING", "冻结设施目标缺少站点引用。");
        String siteRef = goal.siteRefs().get(0);
        C6Site hub = frozenC6.sites().get(siteRef);
        if (hub == null) return new Problem("GOAL_MISSING", "冻结设施目标缺少显式枢纽站点。");
        if (!primaryWorld().equals(snapshot.worldName()) || !hub.worldName().equals(snapshot.worldName())) {
            return new Problem("WRONG_WORLD", "设施快照世界与第 6 章冻结世界不匹配。");
        }
        if (!siteRef.equals(snapshot.siteRefId())) {
            return new Problem("SITE_MISMATCH", "设施快照站点引用与冻结目标不一致。");
        }
        FacilityScope scope = snapshot.scope();
        if (!validScope(scope, siteRef)) {
            return new Problem("INVALID_SCOPE", "设施核验仅接受同一公共登记区域或本人许可领地范围。");
        }
        List<FacilityComponent> components = snapshot.components();
        if (components == null || components.isEmpty()) {
            return new Problem("MISSING_FACILITY_COMPONENTS", "只读快照未发现登记范围内的设施组件。");
        }
        Set<String> positions = new HashSet<>();
        for (FacilityComponent component : components) {
            if (component == null || !Era2C6Models.validItemToken(component.machineId())) {
                return new Problem("INVALID_COMPONENT", "设施组件 ID 无效。");
            }
            if (!positions.add(component.blockKey())) {
                return new Problem("DUPLICATE_COMPONENT_POSITION", "同一方块位置不能被重复计为多个设施组件。");
            }
            if (!withinHubZone(snapshot.worldName(), component.x(), component.y(), component.z(), hub)) {
                return new Problem("OUTSIDE_HUB", "设施组件不在已登记的营地供电枢纽区域（12 格内）。");
            }
            if (!componentMatchesScope(scope, snapshot.worldName(),
                    component.x(), component.y(), component.z(), player, hub)) {
                return new Problem("LICENSE_UNVERIFIED", "设施组件的许可权属与快照范围不一致，禁止跨领地拼接。");
            }
        }

        if (!goal.slimefunComponents().isEmpty()) {
            Set<String> networks = new TreeSet<>();
            for (String required : goal.slimefunComponents()) {
                boolean present = false;
                for (FacilityComponent component : components) {
                    if (!required.equals(component.machineId())) continue;
                    present = true;
                    if (!component.networkId().matches("[A-Za-z0-9_.:-]{1,64}")) {
                        return new Problem("NETWORK_UNVERIFIED", "设施组件缺少可核验的能源网络标识。");
                    }
                    networks.add(component.networkId());
                }
                if (!present) {
                    return new Problem("MISSING_FACILITY_COMPONENTS",
                            "同一网络设施未齐备，缺少：" + componentDisplayName(required));
                }
            }
            if (networks.size() != 1) {
                return new Problem("NETWORK_MISMATCH", "煤发电机与能源调节器不在同一能源网络，拒绝核验。");
            }
        }
        if (!goal.facilityComponents().isEmpty()) {
            for (var required : goal.facilityComponents().entrySet()) {
                int count = 0;
                for (FacilityComponent component : components) {
                    if (required.getKey().equals(component.machineId())) count++;
                }
                if (count < required.getValue()) {
                    return new Problem("MISSING_FACILITY_COMPONENTS",
                            "登记范围内" + componentDisplayName(required.getKey()) + "不足 "
                                    + required.getValue() + " 个。");
                }
            }
        }
        return null;
    }

    private Problem validatePresentLanterns(
            UUID player,
            C6Goal powerHubGoal,
            FacilitySnapshot facility,
            List<LanternPresence> presentLanterns,
            C6Goal placeGoal) {
        if (presentLanterns == null || presentLanterns.isEmpty()) {
            return new Problem("LANTERNS_NOT_PRESENT", "签收前未提供实际留存的灯笼位置。");
        }
        String hubRef = powerHubGoal.siteRefs().get(0);
        C6Site hub = frozenC6.sites().get(hubRef);
        if (hub == null) return new Problem("GOAL_MISSING", "冻结目标缺少显式枢纽站点。");
        Set<String> seen = new HashSet<>();
        int receipted = 0;
        for (LanternPresence p : presentLanterns) {
            if (p == null || !"LANTERN".equals(p.blockId())) {
                return new Problem("INVALID_LANTERN_EVIDENCE", "留存灯笼快照包含非灯笼方块。");
            }
            if (!withinHubZone(facility.worldName(), p.x(), p.y(), p.z(), hub)) {
                return new Problem("OUTSIDE_HUB", "留存灯笼不在已登记的营地供电枢纽区域（12 格内）。");
            }
            if (!componentMatchesScope(facility.scope(), facility.worldName(),
                    p.x(), p.y(), p.z(), player, hub)) {
                return new Problem("LICENSE_UNVERIFIED", "留存灯笼的许可权属与设施范围不一致。");
            }
            if (!seen.add(p.positionKey())) {
                return new Problem("DUPLICATE_LANTERN_POSITION", "留存灯笼快照含重复位置。");
            }
            if (ledger.hasEventDedupKey(lanternPositionReceipt(
                    facility.worldName(), p.x(), p.y(), p.z()))) {
                receipted++;
            }
        }
        if (receipted < placeGoal.target()) {
            return new Problem("LANTERNS_NOT_PRESENT",
                    "签收前实际留存的已登记灯笼位置不足 " + placeGoal.target() + " 个，禁止纸面签收。");
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 3 native coal generator orders

    public boolean enqueueAsyncCoalOperation(CoalBurnOperation operation) {
        if (!validCoalOperationShape(operation)) return false;
        return pendingCoalOperations.offer(operation);
    }

    public int pendingCoalOperationCount() {
        return pendingCoalOperations.size();
    }

    /** Main-thread processing against explicit registered facilities; never guesses an async operator. */
    public List<C6Result> processPendingCoalOperations(
            Map<String, CoalFacilityRegistration> registrationsByFacilityKey,
            OpenProof proof) {
        Map<String, CoalFacilityRegistration> regs = registrationsByFacilityKey == null
                ? Map.of() : registrationsByFacilityKey;
        List<C6Result> results = new ArrayList<>();
        CoalBurnOperation operation;
        while ((operation = pendingCoalOperations.poll()) != null) {
            CoalFacilityRegistration registration = regs.get(operation.facilityCoordKey());
            results.add(onCoalGeneratorOperation(operation, registration, proof));
        }
        return List.copyOf(results);
    }

    private static boolean validCoalOperationShape(CoalBurnOperation operation) {
        if (operation == null) return false;
        if (operation.worldName().isEmpty() || operation.worldName().length() > 64) return false;
        if (!Era2C6Models.MACHINE_COAL_GENERATOR.equals(operation.machineId())) return false;
        if (!Era2C6Models.EVENT_SOURCE.equals(operation.eventSource())) return false;
        if (!operation.operationId().matches("[A-Za-z0-9_.:-]{1,96}")) return false;
        if (!validCoalFuelId(operation.fuelItemId())) return false;
        if (operation.observedEpochMs() <= 0L) return false;
        return Math.abs((long) operation.blockX()) <= MAX_COORD
                && Math.abs((long) operation.blockY()) <= MAX_COORD
                && Math.abs((long) operation.blockZ()) <= MAX_COORD;
    }

    public C6Result onCoalGeneratorOperation(
            CoalBurnOperation operation,
            CoalFacilityRegistration registration,
            OpenProof proof) {
        C6Result access = checkAccess(proof);
        if (access != null) return access;

        C6Goal goal = goalsById.get(Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER);
        if (goal == null || goal.operationKind() != GoalOperation.TEAM_PRODUCTION_ORDER) {
            return C6Result.denied("GOAL_MISSING", "冻结第 6 章缺少煤发电机团队订单目标。");
        }
        if (ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C6Result.denied("ALREADY_CREDITED", "该煤发电机订单已计入，禁止重复成功操作。");
        }
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, goal.goalId())) {
            return C6Result.denied("STAGE_NOT_OPEN", "煤发电机试产订单当前未开放或阶段未到。");
        }
        if (!validCoalOperationShape(operation)) {
            return C6Result.denied("INVALID_MACHINE_EVIDENCE",
                    "机器操作证据不完整或不是合法的原生煤燃烧完成事件，已显式阻塞。");
        }
        if (!primaryWorld().equals(operation.worldName())) {
            return C6Result.denied("WRONG_WORLD", "机器快照世界与第 6 章冻结世界不匹配。");
        }
        Problem registrationProblem = validateCoalRegistration(operation, registration);
        if (registrationProblem != null) {
            return C6Result.denied(registrationProblem.code(), registrationProblem.message());
        }
        String receipt = coalOperationReceipt(operation.operationId());
        if (ledger.hasEventDedupKey(receipt)) {
            return C6Result.denied("DUPLICATE_OPERATION", "该真实机器 operation 已登记，禁止重复计分。");
        }
        C6Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, registration.teamRepresentative(), receipt, 1);
        if (credited <= 0) return creditDenied("该机器成功证据已计入或当前进度写入被阻塞。");
        return finishCredit(goal, credited,
                "煤发电机试产已登记，贡献计入工单代表。");
    }

    private Problem validateCoalRegistration(CoalBurnOperation operation, CoalFacilityRegistration registration) {
        if (registration == null) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED",
                    "未提供与该煤发电机坐标匹配的显式团队登记；禁止猜测个人操作者。");
        }
        if (!primaryWorld().equals(registration.worldName())) {
            return new Problem("WRONG_WORLD", "机器登记世界与第 6 章冻结世界不匹配。");
        }
        if (registration.x() != operation.blockX()
                || registration.y() != operation.blockY()
                || registration.z() != operation.blockZ()
                || !Era2C6Models.MACHINE_COAL_GENERATOR.equals(registration.machineId())
                || !registration.machineId().equals(operation.machineId())) {
            return new Problem("FACILITY_MISMATCH", "机器位置、机器 ID 或团队登记与煤燃烧操作不一致。");
        }
        C6Site hub = hubSite();
        if (hub == null || !withinHubZone(registration.worldName(),
                registration.x(), registration.y(), registration.z(), hub)) {
            return new Problem("OUTSIDE_HUB", "煤发电机不在已登记的营地供电枢纽区域（12 格内）。");
        }
        if (!registration.teamId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED", "团队标识无效，拒绝无主归因。");
        }
        UUID representative = registration.teamRepresentative();
        Set<UUID> members = registration.teamMembers();
        if (representative == null || members == null || members.isEmpty() || members.size() > MAX_TEAM_MEMBERS) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED", "团队代表/成员登记不完整，拒绝无主归因。");
        }
        for (UUID member : members) {
            if (member == null) return new Problem("TEAM_OWNERSHIP_UNVERIFIED", "团队成员身份不可为空。");
        }
        if (!members.contains(representative)) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED", "登记代表不在显式团队成员列表中。");
        }
        if (!actorPolicy.allowsSharedContributionIdentity(representative)) {
            return new Problem("NON_WHITELISTED_PARTICIPANT", "团队登记代表不在隔离 QA 白名单内。");
        }
        for (UUID member : members) {
            if (!actorPolicy.allowsSharedContributionIdentity(member)) {
                return new Problem("UNAUTHORIZED_TEAM_MEMBER", "团队登记包含不在隔离 QA 白名单内的成员。");
            }
        }
        if (!validScope(registration.scope(), Era2C6Models.HUB_SITE_ID)
                || !componentMatchesScope(registration.scope(), registration.worldName(),
                registration.x(), registration.y(), registration.z(), representative, hub)) {
            return new Problem("LICENSE_UNVERIFIED", "煤发电机登记的许可权属与真实领地范围不一致。");
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 3 unique lantern placements

    public C6Result onLanternPlacement(UUID player, LanternPlacement evidence, OpenProof proof) {
        C6Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C6Result access = checkAccess(proof);
        if (access != null) return access;

        C6Goal goal = goalsById.get(Era2C6Models.GOAL_PLACE_CAMP_LIGHTS);
        if (goal == null || goal.operationKind() != GoalOperation.PLACE_IN_REGISTERED_ZONE) {
            return C6Result.denied("GOAL_MISSING", "冻结第 6 章缺少营地灯笼放置目标。");
        }
        if (ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C6Result.denied("ALREADY_CREDITED", "营地灯笼 8 个登记位置已完成，不再计分。");
        }
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, goal.goalId())) {
            return C6Result.denied("STAGE_NOT_OPEN", "当前阶段未开放营地灯笼放置登记。");
        }
        if (evidence == null) return C6Result.denied("INVALID_ARGUMENT", "缺少灯笼放置证据。");
        if (!primaryWorld().equals(evidence.worldName())) {
            return C6Result.denied("WRONG_WORLD", "灯笼放置世界与第 6 章冻结世界不匹配。");
        }
        if (!goal.itemMaterial().equals(evidence.itemId())) {
            return C6Result.denied("WRONG_ITEM", "只登记已放置的灯笼，其他方块不计入。");
        }
        C6Site hub = hubSite();
        if (hub == null || !withinHubZone(evidence.worldName(), evidence.x(), evidence.y(), evidence.z(), hub)) {
            return C6Result.denied("OUTSIDE_HUB", "灯笼必须放置在已登记的营地供电枢纽区域（12 格内）。");
        }
        FacilityScope actual = territoryPolicy.claimScopeAt(
                evidence.worldName(), evidence.x(), evidence.y(), evidence.z(), player);
        if (actual == null || actual.kind() == ScopeKind.FOREIGN_CLAIM) {
            return C6Result.denied("FOREIGN_PRIVATE_CLAIM", "禁止在他人私有领地内登记营地灯笼。");
        }
        String receipt = lanternPositionReceipt(evidence.worldName(), evidence.x(), evidence.y(), evidence.z());
        if (ledger.hasEventDedupKey(receipt)) {
            return C6Result.denied("DUPLICATE_POSITION", "该位置的灯笼已登记，拆除重放不会刷新进度。");
        }
        C6Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("该灯笼位置已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已登记营地灯笼位置 +1（8 个位置唯一，拆放不重复计分）。");
    }

    /** Break/dismantle evidence never writes, refunds or resets any ledger progress. */
    public C6Result onLanternRemoval(UUID player, LanternRemoval evidence, OpenProof proof) {
        C6Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C6Result access = checkAccess(proof);
        if (access != null) return access;

        C6Goal goal = goalsById.get(Era2C6Models.GOAL_PLACE_CAMP_LIGHTS);
        if (goal == null) return C6Result.denied("GOAL_MISSING", "冻结第 6 章缺少营地灯笼放置目标。");
        if (ledger.currentActiveStage(Era2C6Models.CHAPTER_ID) < 3
                && ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId()) == 0) {
            return C6Result.denied("STAGE_NOT_OPEN", "当前阶段尚无营地灯笼登记。");
        }
        if (evidence == null) return C6Result.denied("INVALID_ARGUMENT", "缺少灯笼撤除证据。");
        if (!primaryWorld().equals(evidence.worldName())) {
            return C6Result.denied("WRONG_WORLD", "灯笼撤除世界与第 6 章冻结世界不匹配。");
        }
        if (!goal.itemMaterial().equals(evidence.itemId())) {
            return C6Result.denied("WRONG_ITEM", "只处理灯笼撤除，其他方块不计入。");
        }
        C6Site hub = hubSite();
        if (hub == null || !withinHubZone(evidence.worldName(), evidence.x(), evidence.y(), evidence.z(), hub)) {
            return C6Result.denied("OUTSIDE_HUB", "撤除位置不在已登记的营地供电枢纽区域。");
        }
        String receipt = lanternPositionReceipt(evidence.worldName(), evidence.x(), evidence.y(), evidence.z());
        boolean wasCounted = ledger.hasEventDedupKey(receipt);
        int count = ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId());
        String code = wasCounted ? "REMOVAL_NO_REFRESH" : "REMOVAL_UNCOUNTED";
        String message = wasCounted
                ? "灯笼已撤除；该位置已登记，重新放置不会刷新进度。"
                : "灯笼已撤除；该位置原本未计入登记。";
        return new C6Result(false, ledger.isChapterCompleted(Era2C6Models.CHAPTER_ID),
                code, message, goal.goalId(), 0, count, goal.target());
    }

    // ------------------------------------------------------------------ stage 4 valid combat kills

    public C6Result onValidCombatKill(UUID player, CombatKill evidence, OpenProof proof) {
        C6Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C6Result access = checkAccess(proof);
        if (access != null) return access;

        C6Goal goal = goalsById.get(Era2C6Models.GOAL_PATROL_LIT_PERIMETER);
        if (goal == null || goal.operationKind() != GoalOperation.VALID_COMBAT_KILL) {
            return C6Result.denied("GOAL_MISSING", "冻结第 6 章缺少有效战斗击杀目标。");
        }
        if (ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C6Result.denied("ALREADY_CREDITED", "有效战斗击杀 12 次已登记。");
        }
        if (!ledger.isGoalOpen(Era2C6Models.CHAPTER_ID, goal.goalId())) {
            return C6Result.denied("STAGE_NOT_OPEN", "当前阶段未开放有效战斗击杀登记。");
        }
        if (evidence == null) return C6Result.denied("INVALID_ARGUMENT", "缺少战斗击杀事件证据。");
        if (!primaryWorld().equals(evidence.worldName())) {
            return C6Result.denied("WRONG_WORLD", "击杀事件世界与第 6 章冻结世界不匹配。");
        }
        if (!evidence.rawEventId().matches("[A-Za-z0-9_.:-]{1,96}")) {
            return C6Result.denied("INVALID_EVIDENCE", "击杀事件身份标识缺失或越界。");
        }
        if (!evidence.victimType().matches("[A-Za-z0-9_.:-]{1,64}")) {
            return C6Result.denied("INVALID_EVIDENCE", "击杀事件目标类型缺失或越界。");
        }
        if (evidence.origin() == null) {
            return C6Result.denied("INVALID_EVIDENCE", "击杀事件缺少生物来源分类。");
        }
        if (evidence.origin() == Era2C6Evidence.KillOrigin.DEFENSE_EVENT) {
            return C6Result.denied("DEFENSE_EVENT_MOB", "防御事件生物不计入营地巡逻击杀。");
        }
        String cause = evidence.deathCause();
        if (cause.isEmpty()) return C6Result.denied("INVALID_EVIDENCE", "击杀事件缺少死亡原因。");
        if (Era1C1Engine.AUTOMATED_DEATH_CAUSES.contains(cause)) {
            return C6Result.denied("AUTOMATED_DEATH", "自动/环境死亡不计入有效战斗击杀。");
        }
        if (!Era1C1Engine.DIRECT_PLAYER_KILL_CAUSES.contains(cause)) {
            return C6Result.denied("INVALID_KILL_CAUSE", "死亡原因不是合法玩家直接战斗击杀。");
        }
        long observed = evidence.observedEpochMs();
        long lastDamage = evidence.lastPlayerDamageEpochMs();
        if (observed <= 0L || lastDamage <= 0L || lastDamage > observed) {
            return C6Result.denied("INVALID_EVIDENCE", "击杀或玩家伤害时间戳不可用。");
        }
        if (observed - lastDamage > COMBAT_RECENCY_TTL_MS) {
            return C6Result.denied("STALE_COMBAT_RECORD", "玩家近期伤害记录已过期，不计入有效击杀。");
        }
        if (evidence.playerDamageBasisPoints() < 0 || evidence.playerDamageBasisPoints() > 10_000) {
            return C6Result.denied("INVALID_EVIDENCE", "玩家伤害占比越界。");
        }
        if (evidence.playerDamageBasisPoints() < MIN_COMBAT_DAMAGE_BASIS_POINTS) {
            return C6Result.denied("INSUFFICIENT_PLAYER_DAMAGE", "玩家近期直接伤害不足 50%，不计入有效击杀。");
        }
        String receipt = combatKillReceipt(evidence.rawEventId());
        if (ledger.hasEventDedupKey(receipt)) {
            return C6Result.denied("DUPLICATE_KILL", "该击杀事件已登记，禁止重复或跨目标复用。");
        }
        C6Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("该击杀证据已计入或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已登记有效战斗击杀 +1（排除自动死亡、防御事件生物与重复事件）。");
    }

    // ------------------------------------------------------------------ shared auth / ledger helpers

    private C6Result checkWhitelisted(UUID player) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C6Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。");
        }
        return null;
    }

    private C6Result checkAccess(OpenProof proof) {
        if (proof == null) return C6Result.denied("INVALID_ARGUMENT", "缺少隔离 QA 与原生难度验证证明。");
        if (!proof.mainThread()) return C6Result.denied("NOT_MAIN_THREAD", "第 6 章动作仅允许在主线程执行。");
        if (!proof.qaC6Authorized()) {
            return C6Result.denied("C6_NOT_AUTHORIZED", "未启用隔离 QA 的第 6 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return C6Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C6Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        if (ledger.currentEra() != Era2C6Models.ERA) {
            return C6Result.denied("ERA_NOT_CONFIRMED", "时代尚未确认为第 2 时代（era=1）。");
        }
        if (ledger.currentDifficulty() != Era2C6Models.ERA) {
            return C6Result.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 1。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era2C6Models.ERA
                || proof.effectiveDifficulty() != Era2C6Models.ERA) {
            return C6Result.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（era=1, effectiveDifficulty=1）。");
        }
        if (!ledger.isChapterCompleted(5) || !ledger.hasFrozenContentBinding(5)) {
            return C6Result.denied("C5_NOT_COMPLETED", "第 5 章尚未完整完成或缺少冻结绑定。");
        }
        if (!ledger.isChapterOpen(Era2C6Models.CHAPTER_ID)) {
            return C6Result.denied("CHAPTER_NOT_OPEN", "第 6 章当前未处于开放状态。");
        }
        return null;
    }

    private C6Result ledgerBlocked() {
        if (ledger.fault().isPresent()) {
            return C6Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C6Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return null;
    }

    private int creditObservationSafe(C6Goal goal, UUID player, String receipt, int amount) {
        try {
            return ledger.creditObservation(Era2C6Models.CHAPTER_ID, goal.goalId(), player, receipt, amount);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private C6Result creditDenied(String message) {
        if (ledger.fault().isPresent()) {
            return C6Result.denied("LEDGER_FAULT", "赛季账本写入异常或处于故障保护状态，未确认计分，请管理员核对。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C6Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return C6Result.denied("DUPLICATE_OR_BLOCKED", message);
    }

    private C6Result finishCredit(C6Goal goal, int delta, String message) {
        int newCount = ledger.goalCount(Era2C6Models.CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(Era2C6Models.CHAPTER_ID);
        String finalMessage = message;
        if (completed) {
            finalMessage = message + " 第 6 章「点亮营地」已完成；不自动开启下一章，奖励池按冻结保持为空。";
        }
        return new C6Result(true, completed, "OK", finalMessage, goal.goalId(), delta, newCount, goal.target());
    }

    private boolean validScope(FacilityScope scope, String expectedSiteRef) {
        if (scope == null) return false;
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return scope.scopeId() != null && !scope.scopeId().isBlank();
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            return expectedSiteRef != null && expectedSiteRef.equals(scope.scopeId());
        }
        return false;
    }

    private boolean componentMatchesScope(
            FacilityScope scope, String world, int x, int y, int z, UUID player, C6Site hub) {
        if (scope == null || hub == null || !hub.worldName().equals(world)) return false;
        if (!withinHubZone(world, x, y, z, hub)) return false;
        FacilityScope actual = territoryPolicy.claimScopeAt(world, x, y, z, player);
        if (actual == null) return false;
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return actual.kind() == ScopeKind.OWN_CLAIM
                    && Objects.equals(scope.scopeId(), actual.scopeId());
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            return actual.kind() == ScopeKind.UNCLAIMED && hub.refId().equals(scope.scopeId());
        }
        return false;
    }

    private boolean withinHubZone(String world, int x, int y, int z, C6Site hub) {
        if (hub == null || world == null || !hub.worldName().equals(world)) return false;
        return distSq(x + 0.5, y, z + 0.5, hub.x(), hub.y(), hub.z()) <= HUB_ZONE_RADIUS * HUB_ZONE_RADIUS;
    }

    // ------------------------------------------------------------------ stable receipts

    public static String lanternPositionReceipt(String worldName, int x, int y, int z) {
        String world = worldName == null ? "" : worldName.trim();
        return "c6:lantern:" + world + ":" + x + ":" + y + ":" + z;
    }

    public static String coalOperationReceipt(String operationId) {
        String id = operationId == null ? "" : operationId.trim();
        return "c6:coal:" + id;
    }

    public static String combatKillReceipt(String rawEventId) {
        String id = rawEventId == null ? "" : rawEventId.trim();
        return "c6:kill:" + id;
    }

    // ------------------------------------------------------------------ player-facing concise Chinese labels

    public static String goalDisplayName(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era2C6Models.GOAL_NPC_BRIEF -> "向营地工程师领取供电任务";
            case Era2C6Models.GOAL_VISIT_HUB_TERMINAL -> "步行到访 C4 信号站终端";
            case Era2C6Models.GOAL_DELIVER_COPPER_INGOT -> "提交铜锭";
            case Era2C6Models.GOAL_DELIVER_REDSTONE -> "提交红石粉";
            case Era2C6Models.GOAL_DELIVER_GOLD_INGOT -> "提交金锭";
            case Era2C6Models.GOAL_DELIVER_LANTERN -> "提交灯笼";
            case Era2C6Models.GOAL_DELIVER_GLASS -> "提交玻璃";
            case Era2C6Models.GOAL_VERIFY_POWER_HUB -> "核验煤发电机与能源调节器";
            case Era2C6Models.GOAL_TEAM_COAL_GEN_ORDER -> "完成煤发电机燃烧批次";
            case Era2C6Models.GOAL_PLACE_CAMP_LIGHTS -> "在登记区域放置灯笼";
            case Era2C6Models.GOAL_PATROL_LIT_PERIMETER -> "完成有效战斗击杀";
            case Era2C6Models.GOAL_ENGINEER_SIGNOFF -> "向营地工程师签收供电枢纽";
            case Era2C6Models.GOAL_OPT_REDSTONE_LAMP_CHECK -> "【可选】核验红石灯";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String shortDonateAlias(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era2C6Models.GOAL_DELIVER_COPPER_INGOT -> "copper";
            case Era2C6Models.GOAL_DELIVER_REDSTONE -> "redstone";
            case Era2C6Models.GOAL_DELIVER_GOLD_INGOT -> "gold";
            case Era2C6Models.GOAL_DELIVER_LANTERN -> "lantern";
            case Era2C6Models.GOAL_DELIVER_GLASS -> "glass";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String siteDisplayName(String siteRefId) {
        return switch (siteRefId == null ? "" : siteRefId) {
            case Era2C6Models.ENGINEER_SITE_ID -> Era2C6Models.ENGINEER_DISPLAY;
            case Era2C6Models.HUB_SITE_ID -> Era2C6Models.HUB_DISPLAY;
            case Era2C6Models.SIGNAL_TERMINAL_SITE_ID -> Era2C6Models.SIGNAL_TERMINAL_DISPLAY;
            default -> siteRefId == null ? "" : siteRefId;
        };
    }

    public static String componentDisplayName(String componentId) {
        return switch (componentId == null ? "" : componentId) {
            case Era2C6Models.MACHINE_COAL_GENERATOR -> "煤发电机";
            case Era2C6Models.MACHINE_ENERGY_REGULATOR -> "能源调节器";
            case Era2C6Models.MACHINE_REDSTONE_LAMP -> "红石灯";
            default -> componentId == null ? "" : componentId;
        };
    }

    public static String machineDisplayName(String machineId) {
        return componentDisplayName(machineId);
    }

    private static boolean finite(double... values) {
        for (double v : values) if (!Double.isFinite(v)) return false;
        return true;
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2;
        double dy = y1 - y2;
        double dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }
}
