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
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.*;

/**
 * Deterministic pure-Java engine for the QA-only Era I Chapter 2 (C2: Survivor Granary) vertical slice.
 * Directly backed by real {@link SeasonLedger} + decoded frozen C2 {@link FrozenChapterContentSnapshot}.
 *
 * Security & gameplay invariants:
 * - Reads ALL C2 goals, crop block/item materials, facility components, and site coordinates strictly
 *   from the ledger's persisted frozen C2 JSON (NEVER external mutable config or player input).
 * - Refuses activation on PRODUCTION_CANDIDATE snapshots (7 unauthorized sites still gated).
 * - Stage 1: bound FancyNpcs NPC order + P1 dock barrel landmark visit (decoupled from P1 restoration,
 *   hidden until C2 open, rejects immediate teleport shortcut AND absent/incorrect physical BARREL).
 * - Stage 2: mature crop harvest (WHEAT / POTATOES / CARROTS with Ageable age==max, real player break only;
 *   durable per-harvest dedup without forever coordinate lock so genuine replants/regrowth succeed)
 *   + exact two-phase ration deliveries (BREAD, BAKED_POTATO, COOKED_BEEF) + separate optional seed vault.
 * - Stage 3: granary facility verification (BARREL:2, COMPOSTER:1, FURNACE:1) with precheck, 2s throttle,
 *   and per-column same-scope isolation (same LandClaim OR same unclaimed registered public granary zone)
 *   + crate deliveries (BARREL, OAK_PLANKS, TORCH).
 * - Stage 4: direct legal managed-zombie combat kills (12, >=50% recent damage, no auto/defense/turned)
 *   + final bound NPC accept -> atomic C2 settlement + automatic bound C3 open (era stays 0, no era advance).
 * - Cold-restart crash recovery: if C2 is COMPLETED while C3 is unopened, idempotently opens bound C3.
 */
public final class Era1C2Engine {
    public static final int C2_CHAPTER_ID = 2;
    public static final double DOCK_VISIT_RADIUS = 6.0;
    public static final long SAME_HARVEST_DEDUP_MS = 500L;
    public static final int MAX_HARVEST_COOLDOWN_ENTRIES = 1024;
    public static final String C3_MEDIC_SITE = "TEST_ONLY_MEDIC_NPC";
    public static final String C3_TRIAGE_RECON_SITE = "TEST_ONLY_C3_TRIAGE_RECON";
    public static final String C3_TRIAGE_SITE = "TEST_ONLY_C3_TRIAGE_SITE";

    private final SeasonLedger ledger;
    private final FrozenChapterContentSnapshot frozenC2;
    private final Map<String, GoalMetadata> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final String requiredExactNpcId;
    private final Map<String, double[]> customC3SiteCoords;
    private final Map<UUID, Long> lastTeleportEpochMs = new HashMap<>();
    private final Map<UUID, Long> lastFacilityVerifyEpochMs = new HashMap<>();
    private final LinkedHashMap<String, Long> recentHarvestCoordMs = new LinkedHashMap<>(64, 0.75f, true);
    private final boolean c3RecoveredOnInit;
    private final SeasonActorPolicy actorPolicy;
    private final Era1Manifest productionManifest;

    public Era1C2Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, null, null, SeasonActorPolicy.qaOnly(), null);
    }

    public Era1C2Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, String requiredExactNpcId) {
        this(ledger, territoryPolicy, requiredExactNpcId, null, SeasonActorPolicy.qaOnly(), null);
    }

    /**
     * Optional {@code customC3SiteCoords} (keys {@link #C3_MEDIC_SITE} / {@link #C3_TRIAGE_RECON_SITE} /
     * {@link #C3_TRIAGE_SITE}) is used ONLY when C2 completion freezes the bound C3 JSON in isolated QA;
     * the existing constructors keep 100% compatible behavior.
     */
    public Era1C2Engine(
            SeasonLedger ledger,
            TerritoryPolicy territoryPolicy,
            String requiredExactNpcId,
            Map<String, double[]> customC3SiteCoords) {
        this(ledger, territoryPolicy, requiredExactNpcId, customC3SiteCoords, SeasonActorPolicy.qaOnly(), null);
    }

    /** P3-109 explicit actor policy constructor. Production passes productionRealPlayers() and the canonical manifest. */
    public Era1C2Engine(
            SeasonLedger ledger,
            TerritoryPolicy territoryPolicy,
            String requiredExactNpcId,
            Map<String, double[]> customC3SiteCoords,
            SeasonActorPolicy actorPolicy,
            Era1Manifest productionManifest) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.requiredExactNpcId = (requiredExactNpcId == null || requiredExactNpcId.isBlank()) ? null : requiredExactNpcId.trim();
        this.customC3SiteCoords = customC3SiteCoords == null ? Map.of() : Map.copyOf(customC3SiteCoords);
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.productionManifest = productionManifest;
        this.frozenC2 = Era1JsonLoader.decodeFrozenChapterFromLedger(ledger, C2_CHAPTER_ID)
                .orElseThrow(() -> new IllegalStateException("ERA1_C2_REFUSED: chapter 2 has no verified frozen content binding"));
        if (productionManifest == null) {
            if (frozenC2.mode() != CompileMode.TEST_ONLY_SYNTHETIC) {
                throw new IllegalStateException("ERA1_C2_REFUSED: production mode C2 activation is forbidden; got " + frozenC2.mode());
            }
        } else {
            if (frozenC2.mode() != CompileMode.PRODUCTION_CANDIDATE) {
                throw new IllegalStateException("ERA1_C2_REFUSED: production activation requires PRODUCTION_CANDIDATE frozen content, got " + frozenC2.mode());
            }
            for (SiteRef ref : frozenC2.relevantSites().values()) {
                if (ref == null || ref.isSynthetic() || !ref.isProductionReady()) {
                    throw new IllegalStateException("ERA1_C2_REFUSED: production site not frozen ready/non-synthetic: " + (ref == null ? "-" : ref.refId()));
                }
            }
        }
        Map<String, GoalMetadata> m = new LinkedHashMap<>();
        for (GoalMetadata g : frozenC2.chapter().goals()) {
            m.put(g.goalId(), g);
        }
        this.goalsById = Collections.unmodifiableMap(m);
        this.c3RecoveredOnInit = recoverC3IfC2Completed();
    }

    public SeasonLedger ledger() { return ledger; }
    public SeasonActorPolicy actorPolicy() { return actorPolicy; }
    public FrozenChapterContentSnapshot frozenC2() { return frozenC2; }
    public Map<String, GoalMetadata> c2GoalsById() { return goalsById; }
    public boolean wasC3RecoveredOnInit() { return c3RecoveredOnInit; }

    /**
     * Crash-boundary idempotent recovery: if C2 completed before a crash prevented C3 from opening,
     * opens compiled bound C3 from frozen C2 metadata on cold restart (era stays 0, no era advance).
     */
    public boolean recoverC3IfC2Completed() {
        if (!ledger.isChapterCompleted(C2_CHAPTER_ID)) return false;
        if (ledger.isChapterOpen(3) || ledger.isChapterCompleted(3)) return false;
        if (ledger.isPaused()
                || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return false;
        }
        FrozenChapterRules c3 = compileSyntheticBoundC3();
        ledger.openChapter(c3);
        return ledger.isChapterOpen(3);
    }

    public void recordTeleport(UUID player, long epochMs) {
        if (player != null) {
            lastTeleportEpochMs.put(player, epochMs);
        }
    }

    // ------------------------------------------------------------------ 1. NPC Interact (Stage 1 & Stage 4)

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
        if (!ledger.isChapterOpen(C2_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 2 章当前未处于开放状态。");
        }
        GoalMetadata openNpcGoal = findOpenGoalByOp(OperationKind.NPC_INTERACT);
        if (openNpcGoal == null) {
            return ActionResult.denied("STAGE_NOT_OPEN", "当前阶段暂无可完成的联络员领单/验收目标。");
        }
        String siteRefId = openNpcGoal.siteRefs().get(0);
        if (!matchesBoundNpc(siteRefId, npcName, npcId)) {
            return ActionResult.denied("UNLINKED_NPC", "该 NPC 标识与第 2 章绑定的幸存者联络员不匹配（禁止同名冒充）。");
        }
        SiteRef ref = frozenC2.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || !ref.worldName().equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "NPC 所在世界与冻结站点不匹配。");
        }
        if (distSq(npcX, npcY, npcZ, ref.x(), ref.y(), ref.z()) > Era1C1Engine.NPC_PROXIMITY_RADIUS * Era1C1Engine.NPC_PROXIMITY_RADIUS) {
            return ActionResult.denied("NPC_OUT_OF_SITE", "NPC 位置偏离已登记站点范围。");
        }
        if (distSq(playerX, playerY, playerZ, npcX, npcY, npcZ) > Era1C1Engine.NPC_PROXIMITY_RADIUS * Era1C1Engine.NPC_PROXIMITY_RADIUS) {
            return ActionResult.denied("PLAYER_TOO_FAR", "请靠近幸存者联络员后再交互。");
        }
        String receipt = "c2:npc:" + openNpcGoal.goalId() + ":" + siteRefId;
        int credited = ledger.creditObservation(C2_CHAPTER_ID, openNpcGoal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "该联络员节点已登记或当前进度写入被阻塞。");
        }
        return finishCredit(openNpcGoal, credited, "已向幸存者联络员完成：" + goalDisplayName(openNpcGoal.goalId()));
    }

    private boolean matchesBoundNpc(String expectedSiteRefId, String npcName, String npcId) {
        if (requiredExactNpcId != null) {
            return npcId != null && requiredExactNpcId.equals(npcId.trim());
        }
        return npcName != null && expectedSiteRefId.equals(npcName.trim());
    }

    // ------------------------------------------------------------------ 2. Stage 1 P1 Dock Landmark Visit

    public ActionResult onDockLandmarkVisit(
            UUID player,
            String world,
            double px, double py, double pz,
            boolean physicalBarrelPresent,
            long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterOpen(C2_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 2 章尚未开放（码头地标对未授权阶段隐藏）。");
        }
        GoalMetadata goal = goalsById.get("c2_visit_dock_marker");
        if (goal == null || !ledger.isGoalOpen(C2_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "码头木桶地标勘察已完成或当前阶段未开放。");
        }
        Long lastTp = lastTeleportEpochMs.get(player);
        if (lastTp != null && (nowEpochMs - lastTp) < Era1C1Engine.TELEPORT_VISIT_GUARD_MS) {
            return ActionResult.denied("TELEPORT_SHORTCUT", "刚执行传送后不可直接登记码头地标，请现场步行接近后再次交互。");
        }
        String siteRefId = goal.siteRefs().get(0);
        SiteRef ref = frozenC2.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || !ref.worldName().equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "当前世界与码头木桶地标不匹配。");
        }
        if (distSq(px, py, pz, ref.x(), ref.y(), ref.z()) > DOCK_VISIT_RADIUS * DOCK_VISIT_RADIUS) {
            return ActionResult.denied("TOO_FAR", "请抵达 P1 码头木桶地标（6 格内）后再交互登记。");
        }
        if (!physicalBarrelPresent) {
            return ActionResult.denied("MISSING_PHYSICAL_LANDMARK", "现场未检测到真实的码头木桶方块（BARREL），无法登记地标回执。");
        }
        String receipt = "c2:visit:" + goal.goalId() + ":" + siteRefId;
        int credited = ledger.creditObservation(C2_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "码头地标已登记或当前进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "已现场确认既有 P1 码头木桶地标（与区域恢复态解耦）。");
    }

    // ------------------------------------------------------------------ 3. Stage 2 Mature Crop Harvest

    /**
     * Real uncancelled player mature crop break handler:
     * - Distinguishes blockMaterial (WHEAT / POTATOES / CARROTS) from itemMaterial (POTATO / CARROT).
     * - Enforces real player break, Ageable maxAge > 0 && age == maxAge.
     * - Prevents duplicate credit for the same physical harvest (<500ms same coord OR duplicate receipt)
     *   while allowing genuinely replanted and fully regrown crops at the same coordinate!
     */
    public ActionResult onMatureCropBreak(
            UUID player,
            boolean playerBroken,
            String blockMaterial,
            int age,
            int maxAge,
            String world,
            int x, int y, int z,
            String physicalHarvestKey,
            long nowEpochMs) {
        if (!playerBroken) {
            return ActionResult.denied("NON_PLAYER_BREAK", "非玩家亲手收割（活塞/爆炸/流水等）不计入农业进度。");
        }
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "not whitelisted");
        }
        if (!ledger.isChapterOpen(C2_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "chapter 2 not open");
        }
        String expectedWorld = primaryC2World();
        if (expectedWorld != null && !expectedWorld.equals(world)) {
            return ActionResult.denied("WRONG_WORLD", "wrong world");
        }
        if (blockMaterial == null || maxAge <= 0 || age != maxAge) {
            return ActionResult.denied("IMMATURE_CROP", "未成熟作物不计入收获进度。");
        }
        GoalMetadata matched = null;
        for (GoalMetadata g : frozenC2.chapter().goals()) {
            if (g.operationKind() == OperationKind.MATURE_CROP_HARVEST
                    && blockMaterial.equals(g.blockMaterial())
                    && ledger.isGoalOpen(C2_CHAPTER_ID, g.goalId())) {
                matched = g;
                break;
            }
        }
        if (matched == null) {
            return ActionResult.denied("STAGE_OR_CROP_NOT_OPEN", "当前阶段未开放该作物收获目标或已满额。");
        }

        String coordKey = world + ":" + x + ":" + y + ":" + z;
        Long prevMs = recentHarvestCoordMs.get(coordKey);
        if (prevMs != null && (nowEpochMs - prevMs) < SAME_HARVEST_DEDUP_MS) {
            return ActionResult.denied("DUPLICATE_PHYSICAL_HARVEST", "同坐标同一次物理收割事件已去重。");
        }

        String keySuffix = (physicalHarvestKey != null && !physicalHarvestKey.isBlank())
                ? physicalHarvestKey.trim()
                : (x + "." + y + "." + z + "." + nowEpochMs);
        String receipt = "c2:harvest:" + matched.goalId() + ":" + keySuffix;
        int credited = ledger.creditObservation(C2_CHAPTER_ID, matched.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "该收割回执已消费或进度写入被阻塞。");
        }

        if (recentHarvestCoordMs.size() >= MAX_HARVEST_COOLDOWN_ENTRIES) {
            Iterator<String> it = recentHarvestCoordMs.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        recentHarvestCoordMs.put(coordKey, nowEpochMs);
        return finishCredit(matched, credited, "已收获成熟" + goalDisplayName(matched.goalId()));
    }

    // ------------------------------------------------------------------ 4. Stage 3 Granary Facility Verify

    public FacilityPrecheck precheckGranaryVerify(UUID player, String world, int bx, int by, int bz, long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。"));
        }
        if (!ledger.isChapterOpen(C2_CHAPTER_ID)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("CHAPTER_NOT_OPEN", "第 2 章当前未处于开放状态。"));
        }
        GoalMetadata goal = goalsById.get("c2_verify_granary_blocks");
        if (goal == null || !ledger.isGoalOpen(C2_CHAPTER_ID, goal.goalId())) {
            return new FacilityPrecheck(false, null, ActionResult.denied("STAGE_NOT_OPEN", "当前阶段未开放粮仓设施核验（需先完成前两阶段）。"));
        }
        Long prev = lastFacilityVerifyEpochMs.get(player);
        if (prev != null && (nowEpochMs - prev) < Era1C1Engine.FACILITY_VERIFY_COOLDOWN_MS) {
            return new FacilityPrecheck(false, null, ActionResult.denied("THROTTLED", "核验操作过于频繁，请 2 秒后重试。"));
        }
        lastFacilityVerifyEpochMs.put(player, nowEpochMs);

        FacilityScope centerClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (centerClaim.kind() == ScopeKind.FOREIGN_CLAIM) {
            return new FacilityPrecheck(false, null, ActionResult.denied("FOREIGN_PRIVATE_CLAIM", "禁止在他人私有领地内核验粮仓设施。"));
        }
        if (centerClaim.kind() == ScopeKind.OWN_CLAIM) {
            return new FacilityPrecheck(true, centerClaim, null);
        }
        String granarySiteId = goal.siteRefs().get(0);
        SiteRef granaryRef = frozenC2.relevantSites().get(granarySiteId);
        if (granaryRef != null && world.equals(granaryRef.worldName())
                && distSq(bx + 0.5, by, bz + 0.5, granaryRef.x(), granaryRef.y(), granaryRef.z())
                        <= Era1C1Engine.PUBLIC_ZONE_RADIUS * Era1C1Engine.PUBLIC_ZONE_RADIUS) {
            return new FacilityPrecheck(true, FacilityScope.publicZone(granarySiteId), null);
        }
        return new FacilityPrecheck(false, null, ActionResult.denied(
                "UNREGISTERED_LOCATION", "请在已登记公共粮仓区域或本人合法领地内执行粮仓设施核验。"));
    }

    public boolean columnMatchesGranaryScope(FacilityScope scope, String world, int bx, int by, int bz, UUID player) {
        if (scope == null) return false;
        FacilityScope colClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return colClaim.kind() == ScopeKind.OWN_CLAIM && scope.scopeId().equals(colClaim.scopeId());
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            if (colClaim.kind() != ScopeKind.UNCLAIMED) return false;
            SiteRef ref = frozenC2.relevantSites().get(scope.scopeId());
            return ref != null && world.equals(ref.worldName())
                    && distSq(bx + 0.5, by, bz + 0.5, ref.x(), ref.y(), ref.z())
                            <= Era1C1Engine.PUBLIC_ZONE_RADIUS * Era1C1Engine.PUBLIC_ZONE_RADIUS;
        }
        return false;
    }

    public ActionResult completeGranaryVerify(
            UUID player,
            FacilityScope verifiedScope,
            String world,
            int bx, int by, int bz,
            Map<String, Integer> sameScopeBlockCounts) {
        if (verifiedScope == null || (verifiedScope.kind() != ScopeKind.OWN_CLAIM && verifiedScope.kind() != ScopeKind.PUBLIC_ZONE)) {
            return ActionResult.denied("INVALID_SCOPE", "无效的核验权属范围。");
        }
        GoalMetadata goal = goalsById.get("c2_verify_granary_blocks");
        if (goal == null || !ledger.isGoalOpen(C2_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "当前阶段未开放粮仓设施核验。");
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
            return ActionResult.denied("MISSING_COMPONENTS", "同一权属范围内粮仓设施未齐备，缺少：" + String.join("、", missing));
        }
        String receipt = "c2:facility:" + goal.goalId() + ":" + world + ":" + bx + ":" + by + ":" + bz;
        int credited = ledger.creditObservation(C2_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "粮仓设施核验已登记或当前进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "粮仓功能组合现场只读核验通过！");
    }

    // ------------------------------------------------------------------ 5. Material Deliveries (Mandatory + Optional Seed Vault)

    public ActionResult onDonate(
            UUID player,
            String goalSelector,
            Integer requestedAmountOrNull,
            DonationInventoryGateway inv) {
        Objects.requireNonNull(inv, "inv");
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterOpen(C2_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "第 2 章当前未处于开放状态。");
        }
        GoalMetadata goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return ActionResult.denied("UNKNOWN_GOAL", "未找到第 2 章可交付目标：" + goalSelector);
        }
        if (!ledger.isGoalOpen(C2_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent() || ledger.pendingHybridMedicalTx().isPresent()) {
            return ActionResult.denied("LEDGER_BLOCKED", "账本当前暂停或存在待核对事务，暂不可提交物资。");
        }
        int remaining = goal.target() - ledger.goalCount(C2_CHAPTER_ID, goal.goalId());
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
        String txId = "c2-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt = ledger.reserveDonationTx(txId, C2_CHAPTER_ID, goal.goalId(), player, offer);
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
        boolean c3Opened = recoverC3IfC2Completed();
        return new ActionResult(true, ledger.isChapterCompleted(C2_CHAPTER_ID), c3Opened,
                "RECONCILED", "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=" + debited,
                tx.goalId(), debited ? tx.amount() : 0, ledger.goalCount(C2_CHAPTER_ID, tx.goalId()),
                goalsById.containsKey(tx.goalId()) ? goalsById.get(tx.goalId()).target() : 0);
    }

    // ------------------------------------------------------------------ 6. Stage 4 Direct Managed Zombie Kill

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
        if (!ledger.isChapterOpen(C2_CHAPTER_ID)) {
            return ActionResult.denied("CHAPTER_NOT_OPEN", "chapter 2 not open");
        }
        GoalMetadata goal = goalsById.get("c2_granary_clear");
        if (goal == null || !ledger.isGoalOpen(C2_CHAPTER_ID, goal.goalId())) {
            return ActionResult.denied("STAGE_NOT_OPEN", "c2_granary_clear not open");
        }
        String expectedWorld = primaryC2World();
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
        String receipt = "c2:kill:" + goal.goalId() + ":" + zombieEntityUuid;
        int credited = ledger.creditObservation(C2_CHAPTER_ID, goal.goalId(), directKiller, receipt, 1);
        if (credited <= 0) {
            return ActionResult.denied("DUPLICATE_OR_BLOCKED", "entity death already credited or blocked");
        }
        return finishCredit(goal, credited, "粮仓外围清障击杀已计入");
    }

    // ------------------------------------------------------------------ Completion & C3 auto-open

    private ActionResult finishCredit(GoalMetadata goal, int delta, String msg) {
        int newCount = ledger.goalCount(C2_CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(C2_CHAPTER_ID);
        boolean c3Opened = completed && recoverC3IfC2Completed();
        return new ActionResult(true, completed, c3Opened, "OK", msg, goal.goalId(), delta, newCount, goal.target());
    }

    public FrozenChapterRules compileSyntheticBoundC3() {
        if (productionManifest != null) {
            return Era1Compiler.compile(productionManifest).frozenRulesFor(3);
        }
        String world = primaryC2World();
        if (world == null) world = "wasteland";
        SiteRef npc = frozenC2.relevantSites().get("npc_survivor_liaison");
        SiteRef dock = frozenC2.relevantSites().get("landmark_p1_dock_barrel");
        SiteRef gran = frozenC2.relevantSites().get("TEST_ONLY_C2_GRANARY");
        Era1Manifest m;
        m = Era1Catalog.buildTestOnlySyntheticManifest(
                frozenC2.seasonId(), frozenC2.schemaVersion(),
                world, world,
                npc != null ? npc.x() : 11.5, npc != null ? npc.y() : 72.0, npc != null ? npc.z() : 13.5,
                -53.0, 76.0, 34.0,
                59.0, 62.0, 43.0,
                dock != null ? dock.x() : 84.0, dock != null ? dock.y() : 64.0, dock != null ? dock.z() : 39.0,
                gran != null ? gran.x() : 1020.0, gran != null ? gran.y() : 70.0, gran != null ? gran.z() : 1020.0);
        m = Era1Catalog.withSyntheticSiteCoords(m, customC3SiteCoords);
        return Era1Compiler.compile(m).frozenRulesFor(3);
    }

    // ------------------------------------------------------------------ Helpers & UI metadata

    public GoalMetadata resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        GoalMetadata exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == OperationKind.DELIVER) return exact;
        String mapped = switch (norm) {
            case "bread" -> "c2_deliver_rations_bread";
            case "baked_potato", "bp" -> "c2_deliver_rations_baked_potato";
            case "beef", "cooked_beef" -> "c2_deliver_rations_cooked_beef";
            case "barrel" -> "c2_deliver_crates_barrel";
            case "planks", "oak_planks" -> "c2_deliver_crates_oak_planks";
            case "torches", "torch" -> "c2_deliver_crates_torch";
            case "wheat_seeds" -> "c2_opt_seed_vault_wheat_seeds";
            case "beetroot_seeds" -> "c2_opt_seed_vault_beetroot_seeds";
            case "potato" -> "c2_opt_seed_vault_potato";
            case "carrot" -> "c2_opt_seed_vault_carrot";
            default -> null;
        };
        return mapped == null ? null : goalsById.get(mapped);
    }

    public static String shortDonateAlias(String goalId) {
        return switch (goalId) {
            case "c2_deliver_rations_bread" -> "bread";
            case "c2_deliver_rations_baked_potato" -> "baked_potato";
            case "c2_deliver_rations_cooked_beef" -> "cooked_beef";
            case "c2_deliver_crates_barrel" -> "barrel";
            case "c2_deliver_crates_oak_planks" -> "planks";
            case "c2_deliver_crates_torch" -> "torches";
            case "c2_opt_seed_vault_wheat_seeds" -> "wheat_seeds";
            case "c2_opt_seed_vault_beetroot_seeds" -> "beetroot_seeds";
            case "c2_opt_seed_vault_potato" -> "potato";
            case "c2_opt_seed_vault_carrot" -> "carrot";
            default -> goalId;
        };
    }

    public static String goalDisplayName(String goalId) {
        return switch (goalId) {
            case "c2_npc_order" -> "向联络员领取粮仓筹备单";
            case "c2_visit_dock_marker" -> "现场勘察 P1 码头木桶地标";
            case "c2_harvest_wheat" -> "收获成熟小麦";
            case "c2_harvest_root_crops_potatoes" -> "收获成熟马铃薯";
            case "c2_harvest_root_crops_carrots" -> "收获成熟胡萝卜";
            case "c2_deliver_rations_bread" -> "提交干粮面包";
            case "c2_deliver_rations_baked_potato" -> "提交烤马铃薯";
            case "c2_deliver_rations_cooked_beef" -> "提交熟牛排";
            case "c2_verify_granary_blocks" -> "核验粮仓功能设施";
            case "c2_deliver_crates_barrel" -> "提交粮仓木桶";
            case "c2_deliver_crates_oak_planks" -> "提交粮仓橡木木板";
            case "c2_deliver_crates_torch" -> "提交粮仓照明火把";
            case "c2_granary_clear" -> "粮仓外围巡防击败感染者";
            case "c2_granary_accept" -> "向联络员完成粮仓验收";
            case "c2_opt_seed_vault_wheat_seeds" -> "【可选】种子库·小麦种子";
            case "c2_opt_seed_vault_beetroot_seeds" -> "【可选】种子库·甜菜种子";
            case "c2_opt_seed_vault_potato" -> "【可选】种子库·马铃薯";
            case "c2_opt_seed_vault_carrot" -> "【可选】种子库·胡萝卜";
            default -> goalId;
        };
    }

    public List<GoalMetadata> currentlyOpenC2Goals() {
        if (!ledger.isChapterOpen(C2_CHAPTER_ID)) return List.of();
        List<GoalMetadata> out = new ArrayList<>();
        for (GoalMetadata g : frozenC2.chapter().goals()) {
            if (ledger.isGoalOpen(C2_CHAPTER_ID, g.goalId())) {
                out.add(g);
            }
        }
        return List.copyOf(out);
    }

    public String primaryC2World() {
        SiteRef ref = frozenC2.relevantSites().get("npc_survivor_liaison");
        return ref != null ? ref.worldName() : null;
    }

    private GoalMetadata findOpenGoalByOp(OperationKind kind) {
        for (GoalMetadata g : frozenC2.chapter().goals()) {
            if (g.operationKind() == kind && ledger.isGoalOpen(C2_CHAPTER_ID, g.goalId())) {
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
