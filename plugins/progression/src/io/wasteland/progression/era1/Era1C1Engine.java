package io.wasteland.progression.era1;

import io.wasteland.progression.era1.Era1Models.*;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.*;

/**
 * Deterministic pure-Java engine for the QA-only Era I C1 vertical slice.
 * Directly backed by real {@link SeasonLedger} + decoded frozen C1 {@link FrozenChapterContentSnapshot}.
 *
 * Hardening invariants (Root pre-QA review):
 * 1. Facility verification: pre-validates stage, per-player throttle, and center scope BEFORE scanning;
 *    enforces per-column same-owner/same-claim OR same-public-zone isolation (zero cross-boundary mixing);
 *    when LandClaimPlugin is absent, never treats any location as private territory.
 * 2. Combat kills: tracks ONLY when c1_patrol_clear is open, requires managed non-event non-turned zombie,
 *    direct legal player kill (no environmental finishing blows), >=50% recent eligible player damage,
 *    and bounded per-entity TTL eviction.
 * 3. NPC interaction: requires exact bound FancyNpcs ID (if configured) or exact registered frozen siteRefId
 *    (no arbitrary same-name spoofing) + registered NpcManager identity + site & player proximity.
 * 4. Cold-restart crash recovery: if C1 is COMPLETED while C2 is not yet opened, idempotently opens bound C2
 *    from frozen C1 metadata on startup; console pending-donation reconciliation restricted strictly to QA whitelist.
 */
public final class Era1C1Engine {
    public static final int C1_CHAPTER_ID = 1;
    public static final double NPC_PROXIMITY_RADIUS = 6.0;
    public static final double PUBLIC_ZONE_RADIUS = 12.0;
    public static final double FENCE_ZONE_XZ_RADIUS = 12.0;
    public static final double FENCE_ZONE_Y_RADIUS = 6.0;
    public static final double OPTIONAL_VISIT_RADIUS = 6.0;
    public static final long TELEPORT_VISIT_GUARD_MS = 5_000L;
    public static final long FACILITY_VERIFY_COOLDOWN_MS = 2_000L;
    public static final long COMBAT_RECENCY_TTL_MS = 30_000L;

    /** Direct player combat damage causes eligible for final killing blow. */
    public static final Set<String> DIRECT_PLAYER_KILL_CAUSES = Set.of(
            "ENTITY_ATTACK", "ENTITY_SWEEP_ATTACK", "PROJECTILE"
    );

    public static final Set<String> AUTOMATED_DEATH_CAUSES = Set.of(
            "FALL", "CRAMMING", "SUFFOCATION", "DROWNING", "VOID",
            "STARVATION", "FLY_INTO_WALL", "CONTACT", "FREEZE",
            "FIRE", "FIRE_TICK", "LAVA", "HOT_FLOOR", "LIGHTNING",
            "WITHER", "POISON", "MAGIC", "WORLD_BORDER"
    );

    public enum ScopeKind { PUBLIC_ZONE, OWN_CLAIM, FOREIGN_CLAIM, UNCLAIMED }

    /**
     * Authoritative ownership/zone scope for a block column.
     * - OWN_CLAIM carries the exact LandClaim claimId so every scanned column must match the SAME claim.
     * - PUBLIC_ZONE carries the exact registered siteRefId so every scanned column must be unclaimed and within that SAME zone.
     */
    public record FacilityScope(ScopeKind kind, String scopeId) {
        public static FacilityScope unclaimed() { return new FacilityScope(ScopeKind.UNCLAIMED, ""); }
        public static FacilityScope foreignClaim() { return new FacilityScope(ScopeKind.FOREIGN_CLAIM, ""); }
        public static FacilityScope ownClaim(String claimId) {
            if (claimId == null || claimId.isBlank()) throw new IllegalArgumentException("claimId");
            return new FacilityScope(ScopeKind.OWN_CLAIM, claimId);
        }
        public static FacilityScope publicZone(String siteRefId) {
            if (siteRefId == null || siteRefId.isBlank()) throw new IllegalArgumentException("siteRefId");
            return new FacilityScope(ScopeKind.PUBLIC_ZONE, siteRefId);
        }
    }

    public interface TerritoryPolicy {
        /**
         * Returns OWN_CLAIM(claimId) if LandClaim is loaded and player is owner/member/trusted of that claim;
         * FOREIGN_CLAIM if claimed by another player; UNCLAIMED if unclaimed OR if LandClaim is not loaded.
         */
        FacilityScope claimScopeAt(String world, int x, int y, int z, UUID player);

        default boolean isForeignPrivateClaim(String world, int x, int y, int z, UUID player) {
            return claimScopeAt(world, x, y, z, player).kind() == ScopeKind.FOREIGN_CLAIM;
        }

        /** Safe fallback when LandClaimPlugin is NOT loaded: never treats any column as a private claim. */
        TerritoryPolicy NO_LANDCLAIM = (world, x, y, z, player) -> FacilityScope.unclaimed();
    }

    public static final class UncertainDebitException extends Exception {
        private static final long serialVersionUID = 1L;
        public UncertainDebitException(String message, Throwable cause) { super(message, cause); }
    }

    public interface DonationInventoryGateway {
        int countPlainMaterial(UUID player, String materialName);
        boolean debitAndSave(UUID player, String materialName, int amount) throws UncertainDebitException;
    }

    public record FacilityPrecheck(boolean allowed, FacilityScope scope, ActionResult denial) {}

    public record ActionResult(
            boolean credited,
            boolean chapterCompleted,
            boolean c2Opened,
            String code,
            String message,
            String goalId,
            int delta,
            int newCount,
            int target) {
        public static ActionResult denied(String code, String message) {
            return new ActionResult(false, false, false, code, message, "", 0, 0, 0);
        }
    }

    private final SeasonLedger ledger;
    private final FrozenChapterContentSnapshot frozenC1;
    private final Map<String, GoalMetadata> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final String requiredExactNpcId; // optional exact FancyNpcs UUID/ID binding
    private final double[] customC2DockCoords; // optional [x,y,z] used ONLY when opening unopened C2 in QA
    private final double[] customC2GranaryCoords; // optional [x,y,z] used ONLY when opening unopened C2 in QA
    private final Map<UUID, Long> lastTeleportEpochMs = new HashMap<>();
    private final Map<UUID, Long> lastFacilityVerifyEpochMs = new HashMap<>();
    private final boolean c2RecoveredOnInit;
    private final SeasonActorPolicy actorPolicy;
    private final Era1Manifest productionManifest;

    public Era1C1Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, null, null, null, SeasonActorPolicy.qaOnly(), null);
    }

    public Era1C1Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, String requiredExactNpcId) {
        this(ledger, territoryPolicy, requiredExactNpcId, null, null, SeasonActorPolicy.qaOnly(), null);
    }

    public Era1C1Engine(
            SeasonLedger ledger,
            TerritoryPolicy territoryPolicy,
            String requiredExactNpcId,
            double[] customC2DockCoords,
            double[] customC2GranaryCoords) {
        this(ledger, territoryPolicy, requiredExactNpcId, customC2DockCoords, customC2GranaryCoords,
                SeasonActorPolicy.qaOnly(), null);
    }

    /** P3-109 explicit actor policy constructor. Production passes productionRealPlayers() and the canonical manifest. */
    public Era1C1Engine(
            SeasonLedger ledger,
            TerritoryPolicy territoryPolicy,
            String requiredExactNpcId,
            double[] customC2DockCoords,
            double[] customC2GranaryCoords,
            SeasonActorPolicy actorPolicy,
            Era1Manifest productionManifest) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.requiredExactNpcId = (requiredExactNpcId == null || requiredExactNpcId.isBlank()) ? null : requiredExactNpcId.trim();
        this.customC2DockCoords = (customC2DockCoords != null && customC2DockCoords.length == 3) ? customC2DockCoords.clone() : null;
        this.customC2GranaryCoords = (customC2GranaryCoords != null && customC2GranaryCoords.length == 3) ? customC2GranaryCoords.clone() : null;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.productionManifest = productionManifest;
        this.frozenC1 = Era1JsonLoader.decodeFrozenChapterFromLedger(ledger, C1_CHAPTER_ID)
                .orElseThrow(() -> new IllegalStateException("ERA1_C1_REFUSED: chapter 1 has no verified frozen content binding"));
        if (productionManifest == null) {
            if (frozenC1.mode() != CompileMode.TEST_ONLY_SYNTHETIC) {
                throw new IllegalStateException("ERA1_C1_REFUSED: production mode C1 activation is forbidden (7 unauthorized sites); got " + frozenC1.mode());
            }
        } else {
            if (frozenC1.mode() != CompileMode.PRODUCTION_CANDIDATE) {
                throw new IllegalStateException("ERA1_C1_REFUSED: production activation requires PRODUCTION_CANDIDATE frozen content, got " + frozenC1.mode());
            }
            for (SiteRef ref : frozenC1.relevantSites().values()) {
                if (ref == null || ref.isSynthetic() || !ref.isProductionReady()) {
                    throw new IllegalStateException("ERA1_C1_REFUSED: production site not frozen ready/non-synthetic: " + (ref == null ? "-" : ref.refId()));
                }
            }
        }
        Map<String, GoalMetadata> m = new LinkedHashMap<>();
        for (GoalMetadata g : frozenC1.chapter().goals()) {
            m.put(g.goalId(), g);
        }
        this.goalsById = Collections.unmodifiableMap(m);
        this.c2RecoveredOnInit = recoverC2IfC1Completed();
    }

    public SeasonLedger ledger() { return ledger; }
    public SeasonActorPolicy actorPolicy() { return actorPolicy; }
    public FrozenChapterContentSnapshot frozenC1() { return frozenC1; }
    public Map<String, GoalMetadata> c1GoalsById() { return goalsById; }
    public boolean wasC2RecoveredOnInit() { return c2RecoveredOnInit; }
    public Optional<String> requiredExactNpcId() { return Optional.ofNullable(requiredExactNpcId); }

    /**
     * Crash-boundary idempotent recovery: if C1 completed before a crash prevented C2 from opening,
     * opens bound synthetic C2 from frozen C1 metadata on cold restart (no era advancement).
     */
    public boolean recoverC2IfC1Completed() {
        if (!ledger.isChapterCompleted(C1_CHAPTER_ID)) return false;
        if (ledger.isChapterOpen(2) || ledger.isChapterCompleted(2)) return false;
        if (ledger.isPaused()
                || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return false;
        }
        FrozenChapterRules c2 = compileSyntheticBoundC2();
        ledger.openChapter(c2);
        return ledger.isChapterOpen(2);
    }

    public void recordTeleport(UUID player, long epochMs) {
        if (player != null) {
            lastTeleportEpochMs.put(player, epochMs);
        }
    }

    // ------------------------------------------------------------------ 1. NPC Interact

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
        if (!ledger.isChapterOpen(C1_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 1 章当前未处于开放状态。");
        }
        GoalMetadata openNpcGoal = findOpenGoalByOp(OperationKind.NPC_INTERACT);
        if (openNpcGoal == null) {
            return ActionResult.denied("STAGE_NOT_OPEN", "当前阶段暂无可完成的联络员报到/复命目标。");
        }
        String siteRefId = openNpcGoal.siteRefs().get(0);
        if (!matchesBoundNpc(siteRefId, npcName, npcId)) {
            return ActionResult.denied("UNLINKED_NPC", "该 NPC 标识与第 1 章绑定的幸存者联络员不匹配（禁止同名冒充）。");
        }
        SiteRef ref = frozenC1.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || !ref.worldName().equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "NPC 所在世界与冻结站点不匹配。");
        }
        if (distSq(npcX, npcY, npcZ, ref.x(), ref.y(), ref.z()) > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return ActionResult.denied("NPC_OUT_OF_SITE", "NPC 位置偏离已登记站点范围。");
        }
        if (distSq(playerX, playerY, playerZ, npcX, npcY, npcZ) > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return ActionResult.denied("PLAYER_TOO_FAR", "请靠近幸存者联络员后再交互。");
        }
        String receipt = "c1:npc:" + openNpcGoal.goalId() + ":" + siteRefId;
        int credited = ledger.creditObservation(C1_CHAPTER_ID, openNpcGoal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "该联络员节点已登记或当前进度写入被阻塞。");
        }
        return finishCredit(openNpcGoal, credited, "已向幸存者联络员完成：" + goalDisplayName(openNpcGoal.goalId()));
    }

    private boolean matchesBoundNpc(String expectedSiteRefId, String npcName, String npcId) {
        if (requiredExactNpcId != null) {
            // Strict exact ID mode: prevents any other NPC with the same display/name from spoofing!
            return npcId != null && requiredExactNpcId.equals(npcId.trim());
        }
        // Default exact siteRefId mode: must match exact frozen siteRefId ("npc_survivor_liaison")
        return npcName != null && expectedSiteRefId.equals(npcName.trim());
    }

    // ------------------------------------------------------------------ 2. Facility Verify (Precheck + Per-Column Scope)

    /**
     * Validates whitelist, stage, per-player throttle, and center territory/public-zone scope
     * BEFORE performing any block scan.
     */
    public FacilityPrecheck precheckFacilityVerify(UUID player, String world, int bx, int by, int bz, long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。"));
        }
        if (!ledger.isChapterOpen(C1_CHAPTER_ID)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("CHAPTER_NOT_OPEN", "第 1 章当前未处于开放状态。"));
        }
        GoalMetadata goal = goalsById.get("c1_verify_shelter");
        if (goal == null || !ledger.isGoalOpen(C1_CHAPTER_ID, goal.goalId())) {
            return new FacilityPrecheck(false, null, ActionResult.denied("STAGE_NOT_OPEN", "当前阶段未开放庇护所设施核验（需先完成第 1 阶段）。"));
        }
        Long prev = lastFacilityVerifyEpochMs.get(player);
        if (prev != null && (nowEpochMs - prev) < FACILITY_VERIFY_COOLDOWN_MS) {
            return new FacilityPrecheck(false, null, ActionResult.denied("THROTTLED", "核验操作过于频繁，请 2 秒后重试。"));
        }
        lastFacilityVerifyEpochMs.put(player, nowEpochMs);

        FacilityScope centerClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (centerClaim.kind() == ScopeKind.FOREIGN_CLAIM) {
            return new FacilityPrecheck(false, null, ActionResult.denied("FOREIGN_PRIVATE_CLAIM", "禁止在他人私有领地内核验庇护所设施。"));
        }
        if (centerClaim.kind() == ScopeKind.OWN_CLAIM) {
            return new FacilityPrecheck(true, centerClaim, null);
        }
        // Center is UNCLAIMED: must be inside a specific registered C1 public zone
        String publicZoneId = findRegisteredC1PublicZone(world, bx + 0.5, by, bz + 0.5);
        if (publicZoneId != null) {
            return new FacilityPrecheck(true, FacilityScope.publicZone(publicZoneId), null);
        }
        return new FacilityPrecheck(false, null, ActionResult.denied(
                "UNREGISTERED_LOCATION", "请在已登记公共营地区域或本人合法领地内执行庇护所核验。"));
    }

    /**
     * Per-column scope invariant: every scanned (bx, bz) column MUST belong to the EXACT SAME
     * LandClaim (OWN_CLAIM with same claimId) or the EXACT SAME unclaimed registered public zone
     * (PUBLIC_ZONE with same siteRefId). Rejects all cross-boundary mixing!
     */
    public boolean columnMatchesFacilityScope(FacilityScope scope, String world, int bx, int by, int bz, UUID player) {
        if (scope == null) return false;
        FacilityScope colClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return colClaim.kind() == ScopeKind.OWN_CLAIM && scope.scopeId().equals(colClaim.scopeId());
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            if (colClaim.kind() != ScopeKind.UNCLAIMED) return false;
            SiteRef ref = frozenC1.relevantSites().get(scope.scopeId());
            return ref != null && world.equals(ref.worldName())
                    && distSq(bx + 0.5, by, bz + 0.5, ref.x(), ref.y(), ref.z()) <= PUBLIC_ZONE_RADIUS * PUBLIC_ZONE_RADIUS;
        }
        return false;
    }

    /** Completes facility verification using ONLY block counts already filtered by {@link #columnMatchesFacilityScope}. */
    public ActionResult completeFacilityVerify(
            UUID player,
            FacilityScope verifiedScope,
            String world,
            int bx, int by, int bz,
            Map<String, Integer> sameScopeBlockCounts) {
        if (verifiedScope == null || (verifiedScope.kind() != ScopeKind.OWN_CLAIM && verifiedScope.kind() != ScopeKind.PUBLIC_ZONE)) {
            return ActionResult.denied("INVALID_SCOPE", "无效的核验权属范围。");
        }
        GoalMetadata goal = goalsById.get("c1_verify_shelter");
        if (goal == null || !ledger.isGoalOpen(C1_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "当前阶段未开放庇护所设施核验。");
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
            return ActionResult.denied("MISSING_COMPONENTS", "同一权属范围内庇护所设施未齐备，缺少：" + String.join("、", missing));
        }
        String receipt = "c1:facility:" + goal.goalId() + ":" + world + ":" + bx + ":" + by + ":" + bz;
        int credited = ledger.creditObservation(C1_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "庇护所核验已登记或当前进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "庇护所基础组合现场只读核验通过！");
    }

    // ------------------------------------------------------------------ 3. Material Delivery & Audited Reconcile

    public ActionResult onDonate(
            UUID player,
            String goalSelector,
            Integer requestedAmountOrNull,
            DonationInventoryGateway inv) {
        Objects.requireNonNull(inv, "inv");
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterOpen(C1_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 1 章当前未处于开放状态。");
        }
        GoalMetadata goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return ActionResult.denied("UNKNOWN_GOAL", "未找到第 1 章可交付目标：" + goalSelector);
        }
        if (!ledger.isGoalOpen(C1_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return ActionResult.denied("LEDGER_BLOCKED", "账本当前暂停或存在待核对事务，暂不可提交物资。");
        }
        int remaining = goal.target() - ledger.goalCount(C1_CHAPTER_ID, goal.goalId());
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
        String txId = "c1-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt = ledger.reserveDonationTx(txId, C1_CHAPTER_ID, goal.goalId(), player, offer);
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
        return finishCredit(goal, reserved.amount(),
                "已交付 " + goalDisplayName(goal.goalId()) + " +" + reserved.amount());
    }

    /**
     * Audited console reconciliation for a pending donation tx.
     * Strictly refuses reconciling any pending donation whose player is NOT in QA_MUTATION_WHITELIST.
     */
    public ActionResult reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return ActionResult.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return ActionResult.denied("NON_WHITELISTED_PLAYER",
                    "拒绝核销非 QA 合成白名单账号的待核对捐献事务：" + txId);
        }
        boolean ok = ledger.resolveDonationTx(txId, debited);
        if (!ok) {
            return ActionResult.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
        }
        boolean c2Opened = recoverC2IfC1Completed();
        return new ActionResult(true, ledger.isChapterCompleted(C1_CHAPTER_ID), c2Opened,
                "RECONCILED", "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=" + debited,
                tx.goalId(), debited ? tx.amount() : 0, ledger.goalCount(C1_CHAPTER_ID, tx.goalId()),
                goalsById.containsKey(tx.goalId()) ? goalsById.get(tx.goalId()).target() : 0);
    }

    // ------------------------------------------------------------------ 4. Registered Fence Placement

    public ActionResult onBlockPlace(UUID player, String materialName, String world, int x, int y, int z) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "not whitelisted");
        }
        if (!ledger.isChapterOpen(C1_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "chapter 1 not open");
        }
        GoalMetadata goal = goalsById.get("c1_place_fences");
        if (goal == null || !ledger.isGoalOpen(C1_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "c1_place_fences not open");
        }
        if (materialName == null || !materialName.equals(goal.itemMaterial())) {
            return ActionResult.denied("WRONG_MATERIAL", "not required fence material");
        }
        SiteRef zone = frozenC1.relevantSites().get(goal.siteRefs().get(0));
        if (zone == null || zone.worldName() == null || !zone.worldName().equals(world)) {
            return ActionResult.denied("OUTSIDE_ZONE", "wrong world");
        }
        if (Math.abs((x + 0.5) - zone.x()) > FENCE_ZONE_XZ_RADIUS
                || Math.abs((z + 0.5) - zone.z()) > FENCE_ZONE_XZ_RADIUS
                || Math.abs(y - zone.y()) > FENCE_ZONE_Y_RADIUS) {
            return ActionResult.denied("OUTSIDE_ZONE", "placement outside registered fence zone");
        }
        if (territoryPolicy.isForeignPrivateClaim(world, x, y, z, player)) {
            return ActionResult.denied("FOREIGN_PRIVATE_CLAIM", "cannot place in another player's private claim");
        }
        String receipt = "c1:place:" + goal.goalId() + ":" + world + ":" + x + ":" + y + ":" + z;
        int credited = ledger.creditObservation(C1_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_LOCATION", "this fence coordinate was already credited");
        }
        return finishCredit(goal, credited, "已登记围栏放置");
    }

    // ------------------------------------------------------------------ 5. Verified Direct Managed Zombie Kill

    public ActionResult onCombatKill(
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
        if (directKiller == null || !actorPolicy.allowsSharedContributionIdentity(directKiller)) {
            return ActionResult.denied("NOT_WHITELISTED", "direct killer not whitelisted");
        }
        if (!ledger.isChapterOpen(C1_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "chapter 1 not open");
        }
        GoalMetadata goal = goalsById.get("c1_patrol_clear");
        if (goal == null || !ledger.isGoalOpen(C1_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "c1_patrol_clear not open");
        }
        String expectedWorld = primaryC1World();
        if (expectedWorld != null && !expectedWorld.equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "wrong world");
        }
        if (!managedZombie || defenseEventMob || turnedZombie) {
            return ActionResult.denied("INVALID_MOB", "not an eligible managed zombie");
        }
        String causeUpper = lastDamageCause == null ? "NONE" : lastDamageCause.toUpperCase(Locale.ROOT);
        if (AUTOMATED_DEATH_CAUSES.contains(causeUpper) || !DIRECT_PLAYER_KILL_CAUSES.contains(causeUpper)) {
            return ActionResult.denied("NON_DIRECT_PLAYER_KILL", "environmental or non-direct killing blow excluded: " + causeUpper);
        }
        if ((nowEpochMs - lastDamageEpochMs) > COMBAT_RECENCY_TTL_MS) {
            return ActionResult.denied("STALE_COMBAT_RECORD", "combat damage record expired");
        }
        if (directKillerDamage <= 0.0 || maxHealth <= 0.0 || totalEligiblePlayerDamage < maxHealth * 0.5) {
            return ActionResult.denied("INSUFFICIENT_PLAYER_DAMAGE", "player damage ratio < 0.5 or killer did not deal damage");
        }
        String receipt = "c1:kill:" + goal.goalId() + ":" + zombieEntityUuid;
        int credited = ledger.creditObservation(C1_CHAPTER_ID, goal.goalId(), directKiller, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "entity death already credited or blocked");
        }
        return finishCredit(goal, credited, "外围巡防击杀已计入");
    }

    // ------------------------------------------------------------------ 6. Optional Field Node Visit

    public ActionResult onOptionalFieldVisit(
            UUID player, String world, double px, double py, double pz, long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterOpen(C1_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 1 章当前未处于开放状态。");
        }
        GoalMetadata goal = goalsById.get("c1_opt_east_camp_visit");
        if (goal == null || !ledger.isGoalOpen(C1_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "可选侦察目标已登记或当前未开放。");
        }
        Long lastTp = lastTeleportEpochMs.get(player);
        if (lastTp != null && (nowEpochMs - lastTp) < TELEPORT_VISIT_GUARD_MS) {
            return ActionResult.denied("TELEPORT_SHORTCUT", "刚执行传送后不可直接自动登记，请现场步行接近后再次交互。");
        }
        String siteRefId = goal.siteRefs().get(0);
        SiteRef ref = frozenC1.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || !ref.worldName().equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "当前世界与东营地侦察点不匹配。");
        }
        if (distSq(px, py, pz, ref.x(), ref.y(), ref.z()) > OPTIONAL_VISIT_RADIUS * OPTIONAL_VISIT_RADIUS) {
            return ActionResult.denied("TOO_FAR", "请抵达东营地A侦察点（6 格内）后再登记。");
        }
        String receipt = "c1:visit:" + goal.goalId() + ":" + siteRefId;
        int credited = ledger.creditObservation(C1_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "东营地可选侦察已登记或被阻塞。");
        }
        return finishCredit(goal, credited, "已完成可选侦察：东营地A现场登记。");
    }

    // ------------------------------------------------------------------ Completion & C2 auto-open

    private ActionResult finishCredit(GoalMetadata goal, int delta, String msg) {
        int newCount = ledger.goalCount(C1_CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(C1_CHAPTER_ID);
        boolean c2Opened = completed && recoverC2IfC1Completed();
        return new ActionResult(true, completed, c2Opened, "OK", msg, goal.goalId(), delta, newCount, goal.target());
    }

    public FrozenChapterRules compileSyntheticBoundC2() {
        if (productionManifest != null) {
            return Era1Compiler.compile(productionManifest).frozenRulesFor(2);
        }
        String world = primaryC1World();
        if (world == null) world = "wasteland";
        SiteRef npc = frozenC1.relevantSites().get("npc_survivor_liaison");
        SiteRef fence = frozenC1.relevantSites().get("TEST_ONLY_C1_FENCE_ZONE");
        SiteRef opt = frozenC1.relevantSites().get("landmark_p1_east_camp_a");
        double dockX = customC2DockCoords != null ? customC2DockCoords[0] : 84.0;
        double dockY = customC2DockCoords != null ? customC2DockCoords[1] : 64.0;
        double dockZ = customC2DockCoords != null ? customC2DockCoords[2] : 39.0;
        double granX = customC2GranaryCoords != null ? customC2GranaryCoords[0] : (fence != null ? fence.x() : -53.0);
        double granY = customC2GranaryCoords != null ? customC2GranaryCoords[1] : (fence != null ? fence.y() : 76.0);
        double granZ = customC2GranaryCoords != null ? customC2GranaryCoords[2] : (fence != null ? fence.z() : 34.0);
        Era1Manifest m = Era1Catalog.buildTestOnlySyntheticManifest(
                frozenC1.seasonId(), frozenC1.schemaVersion(),
                world, world,
                npc != null ? npc.x() : 11.5, npc != null ? npc.y() : 72.0, npc != null ? npc.z() : 13.5,
                fence != null ? fence.x() : -53.0, fence != null ? fence.y() : 76.0, fence != null ? fence.z() : 34.0,
                opt != null ? opt.x() : 59.0, opt != null ? opt.y() : 62.0, opt != null ? opt.z() : 43.0,
                dockX, dockY, dockZ,
                granX, granY, granZ);
        return Era1Compiler.compile(m).frozenRulesFor(2);
    }

    // ------------------------------------------------------------------ Helpers & UI metadata

    public GoalMetadata resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        GoalMetadata exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == OperationKind.DELIVER) return exact;
        String mapped = switch (norm) {
            case "torches", "torch" -> "c1_deliver_torches";
            case "planks", "oak_planks" -> "c1_deliver_supplies_oak_planks";
            case "coal" -> "c1_deliver_supplies_coal";
            case "bread" -> "c1_deliver_supplies_bread";
            default -> null;
        };
        return mapped == null ? null : goalsById.get(mapped);
    }

    public static String shortDonateAlias(String goalId) {
        return switch (goalId) {
            case "c1_deliver_torches" -> "torches";
            case "c1_deliver_supplies_oak_planks" -> "planks";
            case "c1_deliver_supplies_coal" -> "coal";
            case "c1_deliver_supplies_bread" -> "bread";
            default -> goalId;
        };
    }

    public static String goalDisplayName(String goalId) {
        return switch (goalId) {
            case "c1_npc_brief" -> "向幸存者联络员报到";
            case "c1_verify_shelter" -> "核验庇护所基础组合";
            case "c1_deliver_torches" -> "提交营地照明火把";
            case "c1_place_fences" -> "在登记区放置橡木栅栏";
            case "c1_deliver_supplies_oak_planks" -> "提交营地橡木木板";
            case "c1_deliver_supplies_coal" -> "提交营地煤炭";
            case "c1_deliver_supplies_bread" -> "提交营地面包";
            case "c1_patrol_clear" -> "外围巡防击败感染者";
            case "c1_npc_debrief" -> "向幸存者联络员复命验收";
            case "c1_opt_east_camp_visit" -> "【可选】东营地A现场侦察";
            default -> goalId;
        };
    }

    public List<GoalMetadata> currentlyOpenC1Goals() {
        if (!ledger.isChapterOpen(C1_CHAPTER_ID)) return List.of();
        List<GoalMetadata> out = new ArrayList<>();
        for (GoalMetadata g : frozenC1.chapter().goals()) {
            if (ledger.isGoalOpen(C1_CHAPTER_ID, g.goalId())) {
                out.add(g);
            }
        }
        return List.copyOf(out);
    }

    private GoalMetadata findOpenGoalByOp(OperationKind kind) {
        for (GoalMetadata g : frozenC1.chapter().goals()) {
            if (g.operationKind() == kind && ledger.isGoalOpen(C1_CHAPTER_ID, g.goalId())) {
                return g;
            }
        }
        return null;
    }

    private String findRegisteredC1PublicZone(String world, double x, double y, double z) {
        Set<String> candidates = new LinkedHashSet<>(List.of("npc_survivor_liaison", "TEST_ONLY_C1_FENCE_ZONE"));
        for (GoalMetadata g : frozenC1.chapter().goals()) {
            if (g.operationKind() == OperationKind.PLACE_IN_REGISTERED_ZONE
                    || g.operationKind() == OperationKind.FIELD_NODE_VISIT) {
                candidates.addAll(g.siteRefs());
            }
        }
        for (String id : candidates) {
            SiteRef ref = frozenC1.relevantSites().get(id);
            if (ref != null && world.equals(ref.worldName())
                    && distSq(x, y, z, ref.x(), ref.y(), ref.z()) <= PUBLIC_ZONE_RADIUS * PUBLIC_ZONE_RADIUS) {
                return id;
            }
        }
        return null;
    }

    public String primaryC1World() {
        SiteRef ref = frozenC1.relevantSites().get("npc_survivor_liaison");
        return ref != null ? ref.worldName() : null;
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2;
        double dy = y1 - y2;
        double dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }
}
