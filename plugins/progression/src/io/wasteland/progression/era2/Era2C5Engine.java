package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.ActionResult;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityPrecheck;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era2.Era2C5Models.C5Goal;
import io.wasteland.progression.era2.Era2C5Models.C5MachineRegistration;
import io.wasteland.progression.era2.Era2C5Models.C5MachineSnapshot;
import io.wasteland.progression.era2.Era2C5Models.C5Site;
import io.wasteland.progression.era2.Era2C5Models.Era2C5Content;
import io.wasteland.progression.era2.Era2C5Models.GoalOperation;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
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
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Deterministic, pure-Java engine for the isolated Era II Chapter 5 (C5: Smelting Workshop) native slice.
 *
 * <p>The engine consumes ONLY the strict frozen C5 content persisted inside the existing
 * {@link SeasonLedger}. It never opens C5, never fabricates contributions, never rewrites C1-C4 rules and
 * never opens C6 (C6 has no verified native wiring in this task).
 *
 * <p>Stage routing (ledger-enforced mandatory sequence):
 * <ul>
 *   <li>Stage 1: exact injected engineer FancyNpcs ID/registered NPC + real player proximity; then a
 *       walk-only workshop site registration guarded against teleport/coupon landing at the site.</li>
 *   <li>Stage 2: four exact two-phase material deliveries (iron/copper/coal/redstone) through the ledger's
 *       reserve-debit-resolve transaction, mandatory read-only atomic Slimefun facility verification of
 *       COAL_GENERATOR + ENERGY_REGULATOR + ELECTRIC_FURNACE in one workshop scope, plus optional read-only
 *       SOLAR_GENERATOR existence verification.</li>
 *   <li>Stage 3: real Electrical Furnace x8 and Electric Ore Grinder x4 production orders. Async Slimefun
 *       finish events are copied to immutable snapshots and only queued; main-thread processing must match
 *       a Root-verified concrete recipe (input+output multisets) for that exact machine AND an explicitly
 *       registered team facility. The native event has no operator field, so each completed batch is
 *       attributed ONLY to the registered team representative; team members are never guessed from online
 *       counts or proximity. Members can independently earn their own share through real deliveries.</li>
 *   <li>Stage 4: 16 smooth stone delivery, then engineer sign-off ONLY after every mandatory prerequisite
 *       is complete. The ledger atomically settles C5; C6 is explicitly NOT opened/displayed as playable.</li>
 * </ul>
 */
public final class Era2C5Engine {
    public static final boolean C6_NATIVE_WIRING_AVAILABLE = false;
    public static final double NPC_PROXIMITY_RADIUS = Era1C1Engine.NPC_PROXIMITY_RADIUS;
    public static final double SITE_VISIT_RADIUS = 6.0;
    public static final double PUBLIC_ZONE_RADIUS = Era1C1Engine.PUBLIC_ZONE_RADIUS;
    public static final double WORKSHOP_MACHINE_HORIZONTAL_RADIUS = 16.0;
    public static final double WORKSHOP_MACHINE_VERTICAL_RADIUS = 8.0;
    public static final long TELEPORT_VISIT_GUARD_MS = Era1C1Engine.TELEPORT_VISIT_GUARD_MS;
    public static final long FACILITY_VERIFY_COOLDOWN_MS = Era1C1Engine.FACILITY_VERIFY_COOLDOWN_MS;
    public static final int MAX_PENDING_MACHINE_SNAPSHOTS = Era2C5Models.MAX_PENDING_MACHINE_SNAPSHOTS;

    private static final String REFUSED_PREFIX = "ERA2_C5_REFUSED: ";

    /** Optional Root-owned next-chapter hook. No C6 implementation exists here, so the default is absent. */
    @FunctionalInterface
    public interface C6Opener {
        boolean tryOpenC6(SeasonLedger ledger, UUID actor);
    }

    /** Result of a normal C5 domain action. {@code c6Opened} is always false until real C6 wiring exists. */
    public record C5Result(
            boolean credited,
            boolean chapterCompleted,
            boolean c6Opened,
            String code,
            String message,
            String goalId,
            int delta,
            int newCount,
            int target) {
        public static C5Result denied(String code, String message) {
            return new C5Result(false, false, false, code, message, "", 0, 0, 0);
        }
    }

    private final SeasonLedger ledger;
    private final Era2C5Content frozenC5;
    private final Map<String, C5Goal> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final C5RecipePolicy recipePolicy;
    private final C6Opener c6Opener;
    private final SeasonActorPolicy actorPolicy;
    private final Map<UUID, Long> lastTeleportEpochMs = new HashMap<>();
    private final Map<UUID, Long> lastFacilityVerifyEpochMs = new HashMap<>();
    private final Set<UUID> teleportArrivalGuarded = new HashSet<>();
    private final BlockingQueue<C5MachineSnapshot> pendingMachineSnapshots =
            new ArrayBlockingQueue<>(MAX_PENDING_MACHINE_SNAPSHOTS);

    public Era2C5Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, C5RecipePolicy.denyAll(), null, SeasonActorPolicy.qaOnly());
    }

    public Era2C5Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, C5RecipePolicy recipePolicy) {
        this(ledger, territoryPolicy, recipePolicy, null, SeasonActorPolicy.qaOnly());
    }

    public Era2C5Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, C5RecipePolicy recipePolicy,
                        C6Opener c6Opener) {
        this(ledger, territoryPolicy, recipePolicy, c6Opener, SeasonActorPolicy.qaOnly());
    }

    /** P3-109 explicit actor policy constructor; QA callers keep the historical constructors unchanged. */
    public Era2C5Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, C5RecipePolicy recipePolicy,
                        C6Opener c6Opener, SeasonActorPolicy actorPolicy) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.recipePolicy = recipePolicy == null ? C5RecipePolicy.denyAll() : recipePolicy;
        this.c6Opener = c6Opener;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.frozenC5 = Era2C5Catalog.decodeFromLedger(ledger);
        Map<String, C5Goal> mapped = new LinkedHashMap<>();
        for (C5Goal g : frozenC5.goals()) mapped.put(g.goalId(), g);
        this.goalsById = Collections.unmodifiableMap(mapped);
        if (!goalsById.containsKey(Era2C5Models.GOAL_NPC_BRIEF)
                || !goalsById.containsKey(Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE)
                || !goalsById.containsKey(Era2C5Models.GOAL_VERIFY_SMELT_RIG)
                || !goalsById.containsKey(Era2C5Models.GOAL_TEAM_FURNACE_BATCH)
                || !goalsById.containsKey(Era2C5Models.GOAL_TEAM_GRINDER_BATCH)
                || !goalsById.containsKey(Era2C5Models.GOAL_WORKSHOP_SIGNOFF)) {
            throw refused("frozen C5 content is missing required goals");
        }
        if (frozenC5.sites().get(Era2C5Models.ENGINEER_SITE_ID) == null
                || frozenC5.sites().get(Era2C5Models.WORKSHOP_SITE_ID) == null) {
            throw refused("frozen C5 content is missing explicit fixture sites");
        }
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED_PREFIX + detail);
    }

    public SeasonLedger ledger() { return ledger; }
    public Era2C5Content frozenC5() { return frozenC5; }
    public Map<String, C5Goal> c5GoalsById() { return goalsById; }
    public C5RecipePolicy recipePolicy() { return recipePolicy; }
    public C5Site workshopSite() { return frozenC5.sites().get(Era2C5Models.WORKSHOP_SITE_ID); }
    public C5Site engineerSite() { return frozenC5.sites().get(Era2C5Models.ENGINEER_SITE_ID); }
    public String primaryWorld() { return frozenC5.worldName(); }
    public String engineerNpcId() { return frozenC5.engineerNpcId(); }
    public static boolean isC6NativeWiringAvailable() { return C6_NATIVE_WIRING_AVAILABLE; }

    public List<C5Goal> currentlyOpenC5Goals() {
        if (!ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) return List.of();
        List<C5Goal> out = new ArrayList<>();
        for (C5Goal g : frozenC5.goals()) {
            if (ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, g.goalId())) out.add(g);
        }
        return List.copyOf(out);
    }

    public void recordTeleport(UUID player, long epochMs) {
        if (player != null) lastTeleportEpochMs.put(player, epochMs);
    }

    /**
     * Records a teleport destination. Landing inside the workshop visit radius arms a persistent arrival
     * guard until the player really walks out of the radius; waiting in place or using a coordinate coupon
     * cannot clear it. Service calls this on the main thread for whitelisted players.
     */
    public void recordTeleportDestination(UUID player, long epochMs, String world, double x, double y, double z) {
        if (player == null) return;
        lastTeleportEpochMs.put(player, epochMs);
        if (withinWorkshopVisit(world, x, y, z)) teleportArrivalGuarded.add(player);
        else teleportArrivalGuarded.remove(player);
    }

    /** Clears the arrival guard only after a real move/teleport leaves the whole site radius. */
    public void clearTeleportArrivalIfOutside(UUID player, String world, double x, double y, double z) {
        if (player == null || !teleportArrivalGuarded.contains(player)) return;
        if (!withinWorkshopVisit(world, x, y, z)) teleportArrivalGuarded.remove(player);
    }

    public boolean isTeleportArrivalGuarded(UUID player) {
        return player != null && teleportArrivalGuarded.contains(player);
    }

    private boolean withinWorkshopVisit(String world, double x, double y, double z) {
        C5Site site = workshopSite();
        if (site == null || world == null || !site.worldName().equals(world)) return false;
        return distSq(x, y, z, site.x(), site.y(), site.z()) <= SITE_VISIT_RADIUS * SITE_VISIT_RADIUS;
    }

    private boolean withinWorkshopMachineArea(int x, int y, int z) {
        C5Site site = workshopSite();
        if (site == null) return false;
        double dx = x - site.x();
        double dz = z - site.z();
        double dy = y - site.y();
        return dx * dx + dz * dz <= WORKSHOP_MACHINE_HORIZONTAL_RADIUS * WORKSHOP_MACHINE_HORIZONTAL_RADIUS
                && Math.abs(dy) <= WORKSHOP_MACHINE_VERTICAL_RADIUS;
    }

    // ------------------------------------------------------------------ stage 1 / stage 4 NPC

    public C5Result onNpcInteract(
            UUID player,
            boolean registeredInNpcManager,
            String npcName,
            String npcId,
            String world,
            double npcX, double npcY, double npcZ,
            double playerX, double playerY, double playerZ) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C5Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。");
        }
        if (!registeredInNpcManager) {
            return C5Result.denied("UNREGISTERED_NPC", "该 NPC 未在 FancyNpcs 管理器中真实登记。");
        }
        if (!ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            return C5Result.denied("CHAPTER_NOT_OPEN", "第 5 章当前未处于开放状态。");
        }
        C5Goal openNpcGoal = findOpenGoalByOp(GoalOperation.NPC_INTERACT);
        if (openNpcGoal == null) {
            return C5Result.denied("STAGE_NOT_OPEN", "当前阶段暂无可完成的营地工程师领单或签收目标。");
        }
        if (npcId == null || !engineerNpcId().equals(npcId.trim())) {
            return C5Result.denied("UNLINKED_NPC", "该 NPC 标识与第 5 章绑定的营地工程师不匹配（禁止同名冒充）。");
        }
        String siteRefId = openNpcGoal.siteRefs().get(0);
        C5Site ref = frozenC5.sites().get(siteRefId);
        if (ref == null || !ref.worldName().equals(world)) {
            return C5Result.denied("WRONG_WORLD", "NPC 所在世界与冻结站点不匹配。");
        }
        if (!finite(npcX, npcY, npcZ) || !finite(playerX, playerY, playerZ)) {
            return C5Result.denied("INVALID_POSITION", "NPC 或玩家坐标不可用。");
        }
        if (distSq(npcX, npcY, npcZ, ref.x(), ref.y(), ref.z()) > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return C5Result.denied("NPC_OUT_OF_SITE", "营地工程师位置偏离已登记站点范围。");
        }
        if (distSq(playerX, playerY, playerZ, npcX, npcY, npcZ) > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return C5Result.denied("PLAYER_TOO_FAR", "请靠近营地工程师后再交互。");
        }
        if (Era2C5Models.GOAL_WORKSHOP_SIGNOFF.equals(openNpcGoal.goalId())) {
            List<String> missing = new ArrayList<>();
            for (C5Goal g : frozenC5.goals()) {
                if (!g.mandatory() || g.goalId().equals(Era2C5Models.GOAL_WORKSHOP_SIGNOFF)) continue;
                if (ledger.goalCount(Era2C5Models.CHAPTER_ID, g.goalId()) < g.target()) {
                    missing.add(goalDisplayName(g.goalId()));
                }
            }
            if (!missing.isEmpty()) {
                return C5Result.denied("PREREQUISITES_INCOMPLETE",
                        "仍有前置目标未真实完成，不能签收：" + String.join("、", missing));
            }
        }
        C5Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String receipt = "c5:npc:" + openNpcGoal.goalId() + ":" + siteRefId;
        int credited = creditObservationSafe(openNpcGoal, player, receipt, 1);
        if (credited <= 0) return creditDenied("该营地工程师节点已登记或当前进度写入被阻塞。");
        return finishCredit(openNpcGoal, credited, "已向营地工程师完成：" + goalDisplayName(openNpcGoal.goalId()), player);
    }

    private C5Goal findOpenGoalByOp(GoalOperation op) {
        for (C5Goal goal : frozenC5.goals()) {
            if (goal.operationKind() == op && ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, goal.goalId())) return goal;
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 1 walking site visit

    public C5Result onInspectWorkshopSite(
            UUID player,
            String world,
            double playerX, double playerY, double playerZ,
            boolean usedCoordCoupon,
            boolean chunkLoaded,
            long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C5Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。");
        }
        if (!ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            return C5Result.denied("CHAPTER_NOT_OPEN", "第 5 章尚未开放。");
        }
        C5Goal goal = goalsById.get(Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE);
        if (goal == null || !ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, goal.goalId())) {
            return C5Result.denied("STAGE_NOT_OPEN", "冶炼工坊现场勘查已登记或当前阶段未开放。");
        }
        C5Site ref = workshopSite();
        if (ref == null || !ref.worldName().equals(world)) {
            return C5Result.denied("WRONG_WORLD", "当前世界与冻结工坊站点不匹配。");
        }
        if (!finite(playerX, playerY, playerZ)) {
            return C5Result.denied("INVALID_POSITION", "玩家坐标不可用。");
        }
        if (!chunkLoaded) {
            return C5Result.denied("CHUNK_NOT_LOADED", "工坊现场区块尚未加载；不得强制加载，请步行接近后重试。");
        }
        if (distSq(playerX, playerY, playerZ, ref.x(), ref.y(), ref.z()) > SITE_VISIT_RADIUS * SITE_VISIT_RADIUS) {
            return C5Result.denied("TOO_FAR", "请步行抵达冶炼工坊现场（6 格内）后再登记。");
        }
        if (usedCoordCoupon) {
            return C5Result.denied("COORD_COUPON_SHORTCUT", "坐标券捷径不可用于冶炼工坊现场勘查。");
        }
        if (teleportArrivalGuarded.contains(player)) {
            return C5Result.denied("TELEPORT_ARRIVAL_GUARD",
                    "传送或坐标券落点不能直接登记；请步行离开工坊 6 格范围后重新接近。");
        }
        Long lastTp = lastTeleportEpochMs.get(player);
        if (lastTp != null && (nowEpochMs - lastTp) < TELEPORT_VISIT_GUARD_MS) {
            return C5Result.denied("TELEPORT_SHORTCUT", "刚执行传送后 5 秒内不可直接登记工坊现场，请现场步行接近。");
        }
        C5Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String receipt = "c5:visit:" + goal.goalId() + ":" + ref.refId();
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("工坊现场已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已现场步行登记冶炼工坊：" + siteDisplayName(ref.refId()), player);
    }

    // ------------------------------------------------------------------ stage 2 / stage 4 deliveries

    public C5Result onDonate(UUID player, String goalSelector, Integer requestedAmountOrNull, DonationInventoryGateway inv) {
        Objects.requireNonNull(inv, "inv");
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C5Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。");
        }
        if (!ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            return C5Result.denied("CHAPTER_NOT_OPEN", "第 5 章当前未处于开放状态。");
        }
        C5Goal goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return C5Result.denied("UNKNOWN_GOAL", "未找到第 5 章可交付目标：" + goalSelector);
        }
        if (!ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, goal.goalId())) {
            return C5Result.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        C5Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int remaining = goal.target() - ledger.goalCount(Era2C5Models.CHAPTER_ID, goal.goalId());
        if (remaining <= 0) return C5Result.denied("GOAL_COMPLETE", "该交付目标已满额。");
        int have = inv.countPlainMaterial(player, goal.itemMaterial());
        if (have <= 0) {
            return C5Result.denied("INSUFFICIENT_ITEMS", "背包中缺少可提交的原版 " + goal.itemMaterial() + "（忽略带自定义元数据物品）。");
        }
        int req = requestedAmountOrNull == null ? Math.min(have, remaining) : requestedAmountOrNull;
        if (req <= 0) return C5Result.denied("INVALID_AMOUNT", "提交数量必须为正整数。");
        int offer = Math.min(Math.min(have, req), remaining);
        String txId = "c5-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt;
        try {
            reservedOpt = ledger.reserveDonationTx(txId, Era2C5Models.CHAPTER_ID, goal.goalId(), player, offer);
        } catch (RuntimeException ex) {
            return C5Result.denied("LEDGER_FAULT", "交付预留写入异常，未扣除物品，请核对账本。");
        }
        if (reservedOpt.isEmpty()) {
            return C5Result.denied("RESERVE_REFUSED", "无法预留交付事务（目标已满、已暂停或锁定）。");
        }
        PendingDonationTx reserved = reservedOpt.get();
        boolean debited;
        try {
            debited = inv.debitAndSave(player, goal.itemMaterial(), reserved.amount());
        } catch (UncertainDebitException ex) {
            return C5Result.denied("UNCERTAIN_PENDING",
                    "扣物或保存结果不确定，事务 " + reserved.txId() + " 已保留挂起等待管理员核对，未自动重试。");
        }
        if (!debited) {
            try {
                ledger.resolveDonationTx(reserved.txId(), false);
            } catch (RuntimeException ex) {
                return C5Result.denied("LEDGER_FAULT", "取消交付预留时账本异常，未计分，请管理员核对。");
            }
            return C5Result.denied("DEBIT_ABORTED", "扣物前背包已变化，已安全取消预留且未扣物。");
        }
        try {
            if (!ledger.resolveDonationTx(reserved.txId(), true)) {
                return C5Result.denied("COMMIT_FAILED", "交付提交核销失败，等待管理员核对。");
            }
        } catch (RuntimeException ex) {
            return C5Result.denied("COMMIT_FAILED", "交付提交写入异常，物品已扣除但计分未确认，等待管理员核对。");
        }
        return finishCredit(goal, reserved.amount(),
                "已交付 " + goalDisplayName(goal.goalId()) + " +" + reserved.amount(), player);
    }

    public C5Result reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return C5Result.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (tx.chapterId() != Era2C5Models.CHAPTER_ID) {
            return C5Result.denied("WRONG_CHAPTER", "该待核对事务不属于第 5 章：" + txId);
        }
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return C5Result.denied("NON_WHITELISTED_PLAYER", "拒绝核销非 QA 合成白名单账号的待核对捐献事务：" + txId);
        }
        C5Goal goal = goalsById.get(tx.goalId());
        try {
            if (!ledger.resolveDonationTx(txId, debited)) {
                return C5Result.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return C5Result.denied("LEDGER_FAULT", "捐献事务核销异常，等待管理员核对：" + txId);
        }
        if (debited && goal != null) {
            return finishCredit(goal, tx.amount(),
                    "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=true", tx.player());
        }
        return new C5Result(true, ledger.isChapterCompleted(Era2C5Models.CHAPTER_ID), false,
                "RECONCILED", "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=" + debited,
                tx.goalId(), 0, ledger.goalCount(Era2C5Models.CHAPTER_ID, tx.goalId()),
                goal != null ? goal.target() : 0);
    }

    public C5Goal resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        C5Goal exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == GoalOperation.DELIVER) return exact;
        String mapped = switch (norm) {
            case "iron", "iron_ingot" -> Era2C5Models.GOAL_DELIVER_IRON_INGOT;
            case "copper", "copper_ingot" -> Era2C5Models.GOAL_DELIVER_COPPER_INGOT;
            case "coal" -> Era2C5Models.GOAL_DELIVER_COAL;
            case "redstone", "redstone_dust" -> Era2C5Models.GOAL_DELIVER_REDSTONE;
            case "smooth_stone", "smoothstone", "smooth" -> Era2C5Models.GOAL_DELIVER_SMOOTH_STONE;
            default -> null;
        };
        return mapped == null ? null : goalsById.get(mapped);
    }

    // ------------------------------------------------------------------ stage 2 facility verification

    public FacilityPrecheck precheckFacilityVerify(
            UUID player, String goalId, String world, int bx, int by, int bz, long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。"));
        }
        if (!ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("CHAPTER_NOT_OPEN", "第 5 章当前未处于开放状态。"));
        }
        C5Goal goal = goalsById.get(goalId);
        if (goal == null || goal.operationKind() != GoalOperation.FACILITY_VERIFY) {
            return new FacilityPrecheck(false, null, ActionResult.denied("UNKNOWN_GOAL", "未知的设施核验目标：" + goalId));
        }
        if (ledger.goalCount(Era2C5Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return new FacilityPrecheck(false, null, ActionResult.denied("ALREADY_CREDITED", "该设施核验目标已登记。"));
        }
        if (!ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, goal.goalId())) {
            return new FacilityPrecheck(false, null, ActionResult.denied("STAGE_NOT_OPEN", "当前阶段未开放该设施核验。"));
        }
        Long prev = lastFacilityVerifyEpochMs.get(player);
        if (prev != null && (nowEpochMs - prev) < FACILITY_VERIFY_COOLDOWN_MS) {
            return new FacilityPrecheck(false, null, ActionResult.denied("THROTTLED", "核验操作过于频繁，请 2 秒后重试。"));
        }
        lastFacilityVerifyEpochMs.put(player, nowEpochMs);

        C5Site workshop = workshopSite();
        if (workshop == null || world == null || !workshop.worldName().equals(world)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("WRONG_WORLD", "当前世界与冻结工坊站点不匹配。"));
        }
        if (distSq(bx + 0.5, by, bz + 0.5, workshop.x(), workshop.y(), workshop.z())
                > PUBLIC_ZONE_RADIUS * PUBLIC_ZONE_RADIUS) {
            return new FacilityPrecheck(false, null, ActionResult.denied(
                    "OUTSIDE_WORKSHOP", "请在登记的冶炼工坊区域内执行只读核验。"));
        }
        FacilityScope centerClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (centerClaim.kind() == ScopeKind.FOREIGN_CLAIM) {
            return new FacilityPrecheck(false, null, ActionResult.denied("FOREIGN_PRIVATE_CLAIM", "禁止在他人私有领地内核验工坊设施。"));
        }
        if (centerClaim.kind() == ScopeKind.OWN_CLAIM) {
            return new FacilityPrecheck(true, centerClaim, null);
        }
        return new FacilityPrecheck(true, FacilityScope.publicZone(workshop.refId()), null);
    }

    public boolean columnMatchesFacilityScope(FacilityScope scope, String world, int bx, int by, int bz, UUID player) {
        if (scope == null) return false;
        FacilityScope colClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return colClaim.kind() == ScopeKind.OWN_CLAIM && scope.scopeId().equals(colClaim.scopeId());
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            if (colClaim.kind() != ScopeKind.UNCLAIMED) return false;
            C5Site ref = frozenC5.sites().get(scope.scopeId());
            return ref != null && ref.worldName().equals(world)
                    && distSq(bx + 0.5, by, bz + 0.5, ref.x(), ref.y(), ref.z())
                            <= PUBLIC_ZONE_RADIUS * PUBLIC_ZONE_RADIUS;
        }
        return false;
    }

    public C5Result completeFacilityVerify(
            UUID player,
            String goalId,
            FacilityScope verifiedScope,
            String world,
            int bx, int by, int bz,
            Map<String, Integer> slimefunBlockCounts) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C5Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。");
        }
        if (!ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            return C5Result.denied("CHAPTER_NOT_OPEN", "第 5 章当前未处于开放状态。");
        }
        C5Goal goal = goalsById.get(goalId);
        if (goal == null || goal.operationKind() != GoalOperation.FACILITY_VERIFY) {
            return C5Result.denied("UNKNOWN_GOAL", "未知的设施核验目标：" + goalId);
        }
        if (ledger.goalCount(Era2C5Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C5Result.denied("ALREADY_CREDITED", "该设施核验目标已登记。");
        }
        if (verifiedScope == null || (verifiedScope.kind() != ScopeKind.OWN_CLAIM
                && verifiedScope.kind() != ScopeKind.PUBLIC_ZONE)) {
            return C5Result.denied("INVALID_SCOPE", "无效的核验权属范围。");
        }
        if (!ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, goal.goalId())) {
            return C5Result.denied("STAGE_NOT_OPEN", "当前阶段未开放该设施核验。");
        }
        C5Site workshop = workshopSite();
        if (workshop == null || world == null || !workshop.worldName().equals(world)) {
            return C5Result.denied("WRONG_WORLD", "当前世界与冻结工坊站点不匹配。");
        }
        if (distSq(bx + 0.5, by, bz + 0.5, workshop.x(), workshop.y(), workshop.z())
                > PUBLIC_ZONE_RADIUS * PUBLIC_ZONE_RADIUS) {
            return C5Result.denied("OUTSIDE_WORKSHOP", "请在登记的冶炼工坊区域内核验设施。");
        }
        Map<String, Integer> counts = slimefunBlockCounts == null ? Map.of() : slimefunBlockCounts;
        for (Integer value : counts.values()) {
            if (value == null || value < 0) {
                return C5Result.denied("INVALID_COMPONENT_COUNTS", "只读核验计数不可为空或负数。");
            }
        }
        List<String> missing = new ArrayList<>();
        for (String req : goal.slimefunComponents()) {
            if (counts.getOrDefault(req, 0) < 1) missing.add(componentDisplayName(req));
        }
        if (!missing.isEmpty()) {
            return C5Result.denied("MISSING_SLIMEFUN_COMPONENTS",
                    "同一权属范围内工坊设施未齐备，缺少：" + String.join("、", missing));
        }
        C5Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String receipt = "c5:facility:" + goal.goalId() + ":" + world + ":" + bx + ":" + by + ":" + bz;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("该工坊设施核验已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "冶炼工坊设施现场只读核验通过：" + goalDisplayName(goal.goalId()), player);
    }

    // ------------------------------------------------------------------ stage 3 real Slimefun production

    public static boolean validSnapshotShape(C5MachineSnapshot snapshot) {
        if (snapshot == null) return false;
        if (snapshot.worldName().isEmpty() || snapshot.worldName().length() > 64) return false;
        String machine = snapshot.machineSlimefunId();
        if (!Era2C5Models.MACHINE_ELECTRIC_FURNACE.equals(machine)
                && !Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER.equals(machine)) return false;
        if (snapshot.eventToken().isEmpty() || snapshot.eventToken().length() > 64
                || !snapshot.eventToken().matches("[A-Za-z0-9_.:-]{1,64}")) return false;
        if (snapshot.observedEpochMs() <= 0L) return false;
        if (!validRecipeList(snapshot.recipeInputs()) || !validRecipeList(snapshot.recipeOutputs())) return false;
        return true;
    }

    private static boolean validRecipeList(List<RecipeItem> items) {
        if (items == null || items.isEmpty() || items.size() > Era2C5Models.MAX_RECIPE_ITEMS) return false;
        TreeMap<String, Integer> totals = new TreeMap<>();
        for (RecipeItem item : items) {
            if (item == null || !Era2C5Models.validItemToken(item.itemId())
                    || item.amount() <= 0 || item.amount() > Era2C5Models.MAX_ITEM_AMOUNT) return false;
            String id = item.itemId().trim().toUpperCase(Locale.ROOT);
            long sum = (long) totals.getOrDefault(id, 0) + item.amount();
            if (sum > Era2C5Models.MAX_ITEM_AMOUNT) return false;
            totals.put(id, (int) sum);
        }
        return !totals.isEmpty();
    }

    /**
     * Async-safe handoff boundary. Performs NO Bukkit/world/ledger/player access and never guesses an
     * operator; it only validates immutable shape and appends to the bounded queue. A snapshot alone
     * never changes progress.
     */
    public boolean enqueueAsyncMachineSnapshot(C5MachineSnapshot snapshot) {
        if (!validSnapshotShape(snapshot)) return false;
        return pendingMachineSnapshots.offer(snapshot);
    }

    public int pendingMachineSnapshotCount() {
        return pendingMachineSnapshots.size();
    }

    /** Main-thread processing of queued snapshots against explicit team facility registrations. */
    public List<C5Result> processPendingTeamOrders(Map<String, C5MachineRegistration> registrationsByFacilityKey) {
        List<C5Result> results = new ArrayList<>();
        C5MachineSnapshot snapshot;
        while ((snapshot = pendingMachineSnapshots.poll()) != null) {
            C5MachineRegistration registration = registrationsByFacilityKey == null
                    ? null : registrationsByFacilityKey.get(snapshot.facilityCoordKey());
            results.add(onTeamProductionSnapshot(snapshot, registration));
        }
        return List.copyOf(results);
    }

    /** Direct main-thread entry after the service verified world/chunk/block storage and ownership. */
    public C5Result onTeamProductionSnapshot(C5MachineSnapshot snapshot, C5MachineRegistration registration) {
        if (!validSnapshotShape(snapshot)) {
            return C5Result.denied("INVALID_MACHINE_SNAPSHOT", "异步机器证据字段不完整/越界，已显式阻塞。");
        }
        if (!ledger.isChapterOpen(Era2C5Models.CHAPTER_ID)) {
            return C5Result.denied("CHAPTER_NOT_OPEN", "第 5 章当前未处于开放状态。");
        }
        C5Goal goal;
        if (Era2C5Models.MACHINE_ELECTRIC_FURNACE.equals(snapshot.machineSlimefunId())) {
            goal = goalsById.get(Era2C5Models.GOAL_TEAM_FURNACE_BATCH);
        } else if (Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER.equals(snapshot.machineSlimefunId())) {
            goal = goalsById.get(Era2C5Models.GOAL_TEAM_GRINDER_BATCH);
        } else {
            return C5Result.denied("WRONG_MACHINE", "机器 ID 不属于第 5 章的试产订单。");
        }
        if (goal == null) return C5Result.denied("GOAL_MISSING", "冻结 C5 缺少对应的试产订单目标。");
        if (ledger.goalCount(Era2C5Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C5Result.denied("ALREADY_CREDITED", "该试产订单已计入，禁止重复成功快照。");
        }
        if (!ledger.isGoalOpen(Era2C5Models.CHAPTER_ID, goal.goalId())) {
            return C5Result.denied("STAGE_NOT_OPEN", "该试产订单当前未开放或阶段未到。");
        }
        C5Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        if (!primaryWorld().equals(snapshot.worldName())) {
            return C5Result.denied("WRONG_WORLD", "机器快照世界与第 5 章冻结世界不匹配。");
        }
        if (goal.slimefunMachineId() == null || !goal.slimefunMachineId().equals(snapshot.machineSlimefunId())) {
            return C5Result.denied("WRONG_MACHINE", "机器 ID 与冻结试产订单不一致：" + snapshot.machineSlimefunId());
        }
        if (!withinWorkshopMachineArea(snapshot.blockX(), snapshot.blockY(), snapshot.blockZ())) {
            return C5Result.denied("OUTSIDE_WORKSHOP", "机器位置不在已登记冶炼工坊的有效绑定范围内。");
        }
        String problem = registrationProblem(registration, snapshot, goal);
        if (problem != null) {
            return C5Result.denied(problem, teamProblemMessage(problem, snapshot, registration));
        }
        if (!recipePolicy.configured(snapshot.machineSlimefunId())) {
            return C5Result.denied("RECIPE_NOT_VERIFIED",
                    "未注入该机器的已验证具体配方清单，真实事件显式阻塞（不伪造配方 ID）。");
        }
        Optional<C5RecipePolicy.Recipe> matched = recipePolicy.match(
                snapshot.machineSlimefunId(), snapshot.recipeInputs(), snapshot.recipeOutputs());
        if (matched.isEmpty()) {
            return C5Result.denied("RECIPE_MISMATCH",
                    "机器输入的原料与产出不符合已登记的具体配方（禁止空转、低耗材或搬运输出重复计分）。");
        }
        String receipt = "c5:prod:" + snapshot.eventToken();
        int credited = creditObservationSafe(goal, registration.teamRepresentative(), receipt, 1);
        if (credited <= 0) return creditDenied("该机器成功证据已计入或当前进度写入被阻塞。");
        return finishCredit(goal, credited,
                "真实机器试产批次已计入（机器=" + machineDisplayName(snapshot.machineSlimefunId())
                        + "，配方=" + matched.get().canonicalKey()
                        + "，团队=" + registration.teamId()
                        + "，登记代表=" + registration.teamRepresentative()
                        + "；不猜测异步操作者/在线人数）。",
                registration.teamRepresentative());
    }

    private String registrationProblem(C5MachineRegistration registration, C5MachineSnapshot snapshot, C5Goal goal) {
        if (registration == null) return "TEAM_OWNERSHIP_UNVERIFIED";
        if (!registration.facilityKey().equals(snapshot.facilityCoordKey())) return "FACILITY_MISMATCH";
        if (!registration.worldName().equals(snapshot.worldName())
                || registration.x() != snapshot.blockX()
                || registration.y() != snapshot.blockY()
                || registration.z() != snapshot.blockZ()) {
            return "FACILITY_MISMATCH";
        }
        if (!registration.machineSlimefunId().equals(snapshot.machineSlimefunId())
                || goal.slimefunMachineId() == null
                || !goal.slimefunMachineId().equals(registration.machineSlimefunId())) {
            return "FACILITY_MISMATCH";
        }
        if (!registration.teamId().matches("[A-Za-z0-9_.:-]{1,64}")) return "TEAM_OWNERSHIP_UNVERIFIED";
        if (registration.teamRepresentative() == null) return "TEAM_OWNERSHIP_UNVERIFIED";
        Set<UUID> members = registration.teamMembers();
        if (members == null || members.isEmpty() || members.size() > Era2C5Models.MAX_TEAM_MEMBERS) {
            return "TEAM_OWNERSHIP_UNVERIFIED";
        }
        for (UUID member : members) {
            if (member == null) return "TEAM_OWNERSHIP_UNVERIFIED";
        }
        if (!members.contains(registration.teamRepresentative())) return "TEAM_OWNERSHIP_UNVERIFIED";
        if (!actorPolicy.allowsSharedContributionIdentity(registration.teamRepresentative())) {
            return "NON_WHITELISTED_PARTICIPANT";
        }
        for (UUID member : members) {
            if (!actorPolicy.allowsSharedContributionIdentity(member)) return "UNAUTHORIZED_TEAM_MEMBER";
        }
        return null;
    }

    private static String teamProblemMessage(String problem, C5MachineSnapshot snapshot, C5MachineRegistration reg) {
        return switch (problem) {
            case "FACILITY_MISMATCH" -> "机器位置/机器 ID/团队登记与冻结工单不一致，已显式阻塞。";
            case "NON_WHITELISTED_PARTICIPANT" -> "团队登记代表不在隔离 QA 白名单内，已显式阻塞。";
            case "UNAUTHORIZED_TEAM_MEMBER" -> "团队登记包含不在隔离 QA 白名单内的成员，已显式阻塞。";
            default -> "未找到与该机器坐标匹配的显式团队工坊登记；禁止从附近玩家、在线人数或异步事件猜测个人归因。"
                    + "（机器=" + (snapshot == null ? "-" : snapshot.facilityCoordKey())
                    + "，团队=" + (reg == null ? "-" : reg.teamId()) + "）";
        };
    }

    // ------------------------------------------------------------------ shared ledger helpers

    private C5Result ledgerBlocked() {
        if (ledger.fault().isPresent()) {
            return C5Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C5Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return null;
    }

    private int creditObservationSafe(C5Goal goal, UUID player, String receipt, int amount) {
        try {
            return ledger.creditObservation(Era2C5Models.CHAPTER_ID, goal.goalId(), player, receipt, amount);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private C5Result creditDenied(String message) {
        if (ledger.fault().isPresent()) {
            return C5Result.denied("LEDGER_FAULT", "赛季账本写入异常或处于故障保护状态，未确认计分，请管理员核对。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C5Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return C5Result.denied("DUPLICATE_OR_BLOCKED", message);
    }

    private C5Result finishCredit(C5Goal goal, int delta, String message, UUID actor) {
        int newCount = ledger.goalCount(Era2C5Models.CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(Era2C5Models.CHAPTER_ID);
        boolean c6Opened = false;
        String finalMessage = message;
        if (completed) {
            if (c6Opener != null) {
                try {
                    c6Opened = c6Opener.tryOpenC6(ledger, actor);
                } catch (RuntimeException ex) {
                    c6Opened = false;
                }
            }
            finalMessage = message + (c6Opened
                    ? " 第 6 章已开放。"
                    : " 第 6 章原生接线暂未启用，暂不开放。");
        }
        return new C5Result(true, completed, c6Opened, "OK", finalMessage, goal.goalId(), delta, newCount, goal.target());
    }

    // ------------------------------------------------------------------ player-facing concise Chinese labels

    public static String goalDisplayName(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era2C5Models.GOAL_NPC_BRIEF -> "向营地工程师领取冶炼工坊任务";
            case Era2C5Models.GOAL_INSPECT_WORKSHOP_SITE -> "步行勘查并登记冶炼工坊现场";
            case Era2C5Models.GOAL_DELIVER_IRON_INGOT -> "提交铁锭";
            case Era2C5Models.GOAL_DELIVER_COPPER_INGOT -> "提交铜锭";
            case Era2C5Models.GOAL_DELIVER_COAL -> "提交煤炭";
            case Era2C5Models.GOAL_DELIVER_REDSTONE -> "提交红石粉";
            case Era2C5Models.GOAL_VERIFY_SMELT_RIG -> "核验发电、调节与电炉设施";
            case Era2C5Models.GOAL_TEAM_FURNACE_BATCH -> "完成电炉试产订单";
            case Era2C5Models.GOAL_TEAM_GRINDER_BATCH -> "完成电磨试产订单";
            case Era2C5Models.GOAL_DELIVER_SMOOTH_STONE -> "提交平滑石";
            case Era2C5Models.GOAL_WORKSHOP_SIGNOFF -> "向营地工程师签收冶炼工坊";
            case Era2C5Models.GOAL_OPT_SOLAR_PANEL_VERIFY -> "【可选】核验太阳能发电机";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String shortDonateAlias(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era2C5Models.GOAL_DELIVER_IRON_INGOT -> "iron";
            case Era2C5Models.GOAL_DELIVER_COPPER_INGOT -> "copper";
            case Era2C5Models.GOAL_DELIVER_COAL -> "coal";
            case Era2C5Models.GOAL_DELIVER_REDSTONE -> "redstone";
            case Era2C5Models.GOAL_DELIVER_SMOOTH_STONE -> "smooth_stone";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String siteDisplayName(String siteRefId) {
        return switch (siteRefId == null ? "" : siteRefId) {
            case Era2C5Models.ENGINEER_SITE_ID -> Era2C5Models.ENGINEER_DISPLAY;
            case Era2C5Models.WORKSHOP_SITE_ID -> Era2C5Models.WORKSHOP_DISPLAY;
            default -> siteRefId == null ? "" : siteRefId;
        };
    }

    public static String componentDisplayName(String componentId) {
        return switch (componentId == null ? "" : componentId) {
            case Era2C5Models.MACHINE_COAL_GENERATOR -> "煤发电机";
            case Era2C5Models.MACHINE_ENERGY_REGULATOR -> "能源调节器";
            case Era2C5Models.MACHINE_ELECTRIC_FURNACE -> "电炉";
            case Era2C5Models.MACHINE_SOLAR_GENERATOR -> "太阳能发电机";
            default -> componentId == null ? "" : componentId;
        };
    }

    public static String machineDisplayName(String machineId) {
        return switch (machineId == null ? "" : machineId) {
            case Era2C5Models.MACHINE_ELECTRIC_FURNACE -> "电炉";
            case Era2C5Models.MACHINE_ELECTRIC_ORE_GRINDER -> "电磨";
            default -> machineId == null ? "" : machineId;
        };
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
