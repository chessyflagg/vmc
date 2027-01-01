package io.wasteland.progression.era2;

import io.wasteland.progression.Era2C8RouteBridge;
import io.wasteland.progression.Era2C8RouteBridge.RouteSample;
import io.wasteland.progression.Era2C8RouteBridge.Step;
import io.wasteland.progression.api.RegionOperationalState;
import io.wasteland.progression.api.RegionQueryService;
import io.wasteland.progression.api.RegionSnapshot;
import io.wasteland.progression.api.RegionState;
import io.wasteland.progression.api.RegionVerificationState;
import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.era2.Era2C8Evidence.GeneratorSlotReader;
import io.wasteland.progression.era2.Era2C8Evidence.GeneratorSlotReading;
import io.wasteland.progression.era2.Era2C8Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C8Models.C8Goal;
import io.wasteland.progression.era2.Era2C8Models.C8Site;
import io.wasteland.progression.era2.Era2C8Models.C8VoyageBounds;
import io.wasteland.progression.era2.Era2C8Models.Era2C8Content;
import io.wasteland.progression.era2.Era2C8Models.GoalOperation;
import io.wasteland.progression.era2.Era2C8OpenGate.OpenProof;
import io.wasteland.progression.era2.Era2C8OpenGate.PriorSiteCheck;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonDefensePolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic, pure-Java stage engine for the isolated Era II C8 ("第一条补给航线") slice.
 *
 * <p>The engine consumes ONLY frozen C8 content strictly decoded from the existing
 * {@link SeasonLedger} ({@link Era2C8Catalog#decodeFromLedger(SeasonLedger)}). It never opens chapters,
 * never writes P1 region state, never resets a RESTORED region, never creates a second ledger, never
 * grants rewards and never reads mutable external JSON.
 *
 * <p>Reuse and real evidence boundaries:
 * <ul>
 *   <li>P1 state stages read the real {@link RegionQueryService} snapshot for {@code old_signal_station};
 *       callers cannot pass a state string. No method writes to the P1 region.</li>
 *   <li>Route and voyage samples pass through {@link Era2C8RouteBridge}, which delegates every sample to
 *       the verified {@code BoatRouteTracker.sample / sampleVoyage}. Per-chunk/per-route ledger receipts
 *       are deterministic and deduplicated by the existing season ledger.</li>
 *   <li>Defense uses the real {@link SeasonDefenseReceipt} and the Root-owned
 *       {@link Era1C4Engine.DefenseReceiptAuthority}; no external/literal proof is accepted. The native
 *       {@code SeasonLedger.creditSharedDefenseContribution} now explicitly allows the single C8 pair
 *       (chapter 8 / {@code c8_signal_station_defense} / {@code old_signal_station} / {@code wasteland})
 *       and performs the atomic shared target=1 multi-participant real-kill-weight settlement. The engine
 *       never falls back to a single top-killer legacy observation; a ledger refusal writes nothing and is
 *       reported as {@code DEFENSE_SHARED_CREDIT_REFUSED}.</li>
 *   <li>Stage-4 generator verification uses a read-only {@link GeneratorSlotReader} probe at the frozen
 *       {@code 39/72/36} slot plus the real {@code TerritoryPolicy}; sign-off re-reads the P1 region and
 *       the generator again and requires every mandatory ledger count to remain at target.</li>
 * </ul>
 */
public final class Era2C8Engine {
    public static final double NPC_PROXIMITY_RADIUS = Era1C1Engine.NPC_PROXIMITY_RADIUS;
    private static final String REFUSED_PREFIX = "ERA2_C8_REFUSED: ";

    public record C8Result(
            boolean credited,
            boolean chapterCompleted,
            String code,
            String message,
            String goalId,
            int delta,
            int newCount,
            int target) {
        public static C8Result denied(String code, String message) {
            return new C8Result(false, false, code, message, "", 0, 0, 0);
        }
    }

    /** Main defense result plus the separately gated optional zero-core-damage result. */
    public record DefenseOutcome(
            C8Result main,
            C8Result optional,
            boolean optionalBlocked,
            String optionalBlockedReason) {}

    private record Problem(String code, String message) {}
    private record P1Read(RegionSnapshot snapshot, Problem problem) {}

    private final SeasonLedger ledger;
    private final Era2C8Content frozenC8;
    private final Map<String, C8Goal> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final SeasonActorPolicy actorPolicy;
    private final Era2C8RouteBridge routeBridge;

    public Era2C8Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, SeasonActorPolicy.qaOnly());
    }

    /** P3-109 explicit actor policy constructor; QA callers keep the historical constructor unchanged. */
    public Era2C8Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, SeasonActorPolicy actorPolicy) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.frozenC8 = Era2C8Catalog.decodeFromLedger(ledger);
        Map<String, C8Goal> mapped = new LinkedHashMap<>();
        for (C8Goal g : frozenC8.goals()) mapped.put(g.goalId(), g);
        this.goalsById = Collections.unmodifiableMap(mapped);
        for (String required : List.of(
                Era2C8Models.GOAL_NPC_START, Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED,
                Era2C8Models.GOAL_DELIVER_OAK_BOAT, Era2C8Models.GOAL_VERIFY_P1_REPAIRING,
                Era2C8Models.GOAL_BOAT_ROUTE_RUN, Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS,
                Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE, Era2C8Models.GOAL_VERIFY_P1_SIGNAL_STATION,
                Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE, Era2C8Models.GOAL_OPT_ZERO_CORE_DAMAGE)) {
            if (!goalsById.containsKey(required)) {
                throw refused("frozen C8 content is missing required goal: " + required);
            }
        }
        if (terminalSite() == null || routeSite() == null || generatorSite() == null) {
            throw refused("frozen C8 content is missing explicit fixture sites");
        }
        if (!ledger.isChapterCompleted(7) || !ledger.hasFrozenContentBinding(7)) {
            throw refused("C8 engine requires genuine completed C7 with frozen content binding");
        }
        PriorSiteCheck prior = Era2C8OpenGate.checkPriorSites(ledger, frozenC8);
        if (!prior.ok()) {
            throw refused("prior station freeze mismatch: " + prior.code() + " " + prior.message());
        }
        List<Era2C8RouteBridge.CheckpointInput> cps = new ArrayList<>();
        for (var cp : frozenC8.routeCheckpoints()) {
            cps.add(new Era2C8RouteBridge.CheckpointInput(cp.x(), cp.y(), cp.z(), cp.r()));
        }
        C8VoyageBounds vb = frozenC8.voyageBounds();
        this.routeBridge = new Era2C8RouteBridge(
                Era2C8Models.P1_REGION_ID,
                Era2C8Models.GOAL_BOAT_ROUTE_RUN,
                Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS,
                primaryWorld(),
                cps,
                true, true, false, false, true,
                Era2C8Models.ROUTE_TIMEOUT_SECONDS,
                Era2C8Models.ROUTE_MIN_INTERVAL_MS,
                Era2C8Models.ROUTE_MAX_JUMP_BLOCKS,
                Era2C8Models.ROUTE_CORRIDOR_DEVIATION_BLOCKS,
                Era2C8Models.P1_DISCOVER_RADIUS,
                Era2C8Models.P1_ACTIVE_RADIUS,
                Era2C8Models.P1_SAFE_RADIUS,
                Era2C8Models.P1_CENTER_X,
                Era2C8Models.P1_CENTER_Y,
                Era2C8Models.P1_CENTER_Z,
                vb.minX(), vb.maxX(), vb.minZ(), vb.maxZ(), vb.minY(), vb.maxY());
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED_PREFIX + detail);
    }

    public SeasonLedger ledger() { return ledger; }
    public Era2C8Content frozenC8() { return frozenC8; }
    public Map<String, C8Goal> c8GoalsById() { return goalsById; }
    public TerritoryPolicy territoryPolicy() { return territoryPolicy; }
    public C8Site terminalSite() { return frozenC8.sites().get(Era2C8Models.TERMINAL_SITE_ID); }
    public C8Site routeSite() { return frozenC8.sites().get(Era2C8Models.ROUTE_SITE_ID); }
    public C8Site generatorSite() { return frozenC8.sites().get(Era2C8Models.GENERATOR_SITE_ID); }
    public String primaryWorld() { return frozenC8.worldName(); }
    public String terminalNpcId() { return frozenC8.terminalNpcId(); }
    public UUID terminalNpcUuid() { return frozenC8.terminalNpcUuid(); }
    public String terminalNpcRole() { return frozenC8.terminalNpcRole(); }

    public List<C8Goal> currentlyOpenC8Goals() {
        if (!ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)) return List.of();
        List<C8Goal> out = new ArrayList<>();
        for (C8Goal g : frozenC8.goals()) {
            if (ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, g.goalId())) out.add(g);
        }
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------ route session hooks

    /** Main-thread bridge hook: disconnect clears partial route/voyage sessions (no carry-over). */
    public void onPlayerDisconnect(UUID player) { clearRouteProgress(player); }

    /** Main-thread bridge hook: reconnect clears partial route/voyage sessions (no carry-over). */
    public void onPlayerReconnect(UUID player) { clearRouteProgress(player); }

    /** Main-thread bridge hook: any teleport/coord-coupon arrival clears partial route/voyage sessions. */
    public void onPlayerTeleport(UUID player) { clearRouteProgress(player); }

    /** Main-thread bridge hook: leaving the vessel clears partial route/voyage sessions. */
    public void onPlayerLeaveVessel(UUID player) { clearRouteProgress(player); }

    private void clearRouteProgress(UUID player) {
        if (player != null) routeBridge.clearPlayer(player);
    }

    // ------------------------------------------------------------------ stage 1 / stage 4 NPC

    /** Records the stage-1 terminal NPC start report only. */
    public C8Result onNpcStart(UUID player, NpcInteraction evidence, OpenProof proof) {
        C8Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C8Result access = checkAccess(proof);
        if (access != null) return access;

        C8Goal goal = goalsById.get(Era2C8Models.GOAL_NPC_START);
        if (goal == null || goal.operationKind() != GoalOperation.NPC_INTERACT) {
            return C8Result.denied("GOAL_MISSING", "冻结第 8 章缺少信号站终端报到目标。");
        }
        if (ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C8Result.denied("ALREADY_CREDITED", "信号站终端报到已登记。");
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, goal.goalId())) {
            return C8Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可向信号站终端报到。");
        }
        Problem npcProblem = validateNpc(evidence);
        if (npcProblem != null) return C8Result.denied(npcProblem.code(), npcProblem.message());

        String receipt = npcReceipt(goal.goalId(), Era2C8Models.TERMINAL_SITE_ID);
        if (ledger.hasEventDedupKey(receipt)) {
            return C8Result.denied("ALREADY_CREDITED", "信号站终端报到节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("信号站终端报到节点已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已向信号站终端完成第一条补给航线报到。");
    }

    /**
     * Final confirmation at the SAME trusted terminal NPC. Every mandatory goal must remain at target,
     * the P1 old_signal_station must still be natively RESTORED with its safe zone active, and the frozen
     * generator slot at 39/72/36 must still be present and valid at sign-off time.
     */
    public C8Result onConfirmSupplyRoute(
            UUID player,
            NpcInteraction npcEvidence,
            RegionQueryService regions,
            GeneratorSlotReader generatorReader,
            OpenProof proof) {
        C8Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C8Result access = checkAccess(proof);
        if (access != null) return access;

        C8Goal goal = goalsById.get(Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE);
        if (goal == null || goal.operationKind() != GoalOperation.NPC_INTERACT) {
            return C8Result.denied("GOAL_MISSING", "冻结第 8 章缺少补给航线确认目标。");
        }
        if (ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C8Result.denied("ALREADY_CREDITED", "第一条补给航线确认已登记。");
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, goal.goalId())) {
            return C8Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可确认第一条补给航线。");
        }
        Problem npcProblem = validateNpc(npcEvidence);
        if (npcProblem != null) return C8Result.denied(npcProblem.code(), npcProblem.message());

        List<String> missing = new ArrayList<>();
        for (C8Goal g : frozenC8.goals()) {
            if (!g.mandatory() || g.goalId().equals(Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE)) continue;
            if (ledger.goalCount(Era2C8Models.CHAPTER_ID, g.goalId()) < g.target()) {
                missing.add(goalDisplayName(g.goalId()));
            }
        }
        if (!missing.isEmpty()) {
            return C8Result.denied("PREREQUISITES_INCOMPLETE",
                    "仍有前置目标未真实完成，不能确认：" + String.join("、", missing));
        }
        Problem restored = validateP1Restored(regions);
        if (restored != null) return C8Result.denied(restored.code(), "确认前旧信号站复核未通过：" + restored.message());
        Problem generator = validateGeneratorSlot(player, generatorReader);
        if (generator != null) return C8Result.denied(generator.code(), "确认前发电机槽位复核未通过：" + generator.message());

        String receipt = npcReceipt(goal.goalId(), Era2C8Models.TERMINAL_SITE_ID);
        if (ledger.hasEventDedupKey(receipt)) {
            return C8Result.denied("ALREADY_CREDITED", "第一条补给航线确认节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("补给航线确认已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已在同一名可信信号站终端 NPC 处完成第一条补给航线确认。");
    }

    private Problem validateNpc(NpcInteraction evidence) {
        if (evidence == null) return new Problem("INVALID_ARGUMENT", "缺少 NPC 交互证据。");
        if (!evidence.registeredInNpcManager()) {
            return new Problem("UNREGISTERED_NPC", "该 NPC 未在 FancyNpcs 管理器中真实登记。");
        }
        if (!terminalNpcId().equals(evidence.npcId())) {
            return new Problem("UNLINKED_NPC", "该 NPC 标识与第 8 章冻结的信号站终端不匹配（禁止同名冒充）。");
        }
        if (evidence.npcUuid() == null || !terminalNpcUuid().equals(evidence.npcUuid())) {
            return new Problem("UNLINKED_NPC_UUID", "该 NPC UUID 与第 8 章冻结的信号站终端不匹配（禁止同名冒充）。");
        }
        if (!terminalNpcRole().equals(evidence.npcRole())) {
            return new Problem("INVALID_NPC_ROLE", "该 NPC 角色不是第 8 章冻结的信号站终端角色。");
        }
        C8Site site = terminalSite();
        if (site == null || !site.worldName().equals(evidence.worldName())) {
            return new Problem("WRONG_WORLD", "NPC 所在世界与冻结信号站终端不匹配。");
        }
        if (!finite(evidence.npcX(), evidence.npcY(), evidence.npcZ(),
                evidence.playerX(), evidence.playerY(), evidence.playerZ())) {
            return new Problem("INVALID_POSITION", "NPC 或玩家坐标不可用。");
        }
        if (distSq(evidence.npcX(), evidence.npcY(), evidence.npcZ(), site.x(), site.y(), site.z())
                > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return new Problem("NPC_OUT_OF_SITE", "信号站终端 NPC 位置偏离已登记站点范围。");
        }
        if (distSq(evidence.playerX(), evidence.playerY(), evidence.playerZ(),
                evidence.npcX(), evidence.npcY(), evidence.npcZ())
                > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return new Problem("PLAYER_TOO_FAR", "请靠近信号站终端后再交互。");
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 1 / stage 2 read-only P1 state

    /** Reads the real P1 RegionQueryService only; the goal id chooses the frozen allowed-state set. */
    public C8Result onVerifyP1State(
            UUID player,
            String goalId,
            RegionQueryService regions,
            OpenProof proof) {
        C8Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C8Result access = checkAccess(proof);
        if (access != null) return access;

        C8Goal goal = goalId == null ? null : goalsById.get(goalId.trim());
        if (goal == null || goal.operationKind() != GoalOperation.P1_REGION_STATE_CHECK
                || (!Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED.equals(goal.goalId())
                && !Era2C8Models.GOAL_VERIFY_P1_REPAIRING.equals(goal.goalId()))) {
            return C8Result.denied("UNKNOWN_GOAL", "未知的第 8 章 P1 区域状态核验目标：" + goalId);
        }
        if (ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C8Result.denied("ALREADY_CREDITED", "该 P1 区域状态只读核验已登记。");
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, goal.goalId())) {
            return C8Result.denied("STAGE_NOT_OPEN", "当前阶段未开放该 P1 区域状态只读核验。");
        }
        Problem stateProblem = validateP1State(regions, goal.requiredStates());
        if (stateProblem != null) return C8Result.denied(stateProblem.code(), stateProblem.message());

        String receipt = p1StateReceipt(goal.goalId(), Era2C8Models.P1_REGION_ID);
        if (ledger.hasEventDedupKey(receipt)) {
            return C8Result.denied("ALREADY_CREDITED", "该 P1 区域状态节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("P1 状态节点已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited,
                "已只读核验原版 RegionManager 旧信号站状态；未设置/重置任何 region state。");
    }

    private P1Read readP1Region(RegionQueryService regions) {
        if (regions == null) return new P1Read(null, new Problem("INVALID_ARGUMENT", "缺少 P1 RegionQueryService。"));
        boolean enabled;
        boolean business;
        try {
            enabled = regions.isEnabled();
            business = regions.isBusinessAvailable();
        } catch (RuntimeException ex) {
            return new P1Read(null, new Problem("P1_SERVICE_UNAVAILABLE", "P1 RegionQueryService 读取失败。"));
        }
        if (!enabled || !business) {
            return new P1Read(null, new Problem("P1_SERVICE_UNAVAILABLE", "P1 区域服务未启用或业务账本不可用。"));
        }
        RegionSnapshot region;
        boolean protectedCore;
        try {
            region = regions.getRegion(Era2C8Models.P1_REGION_ID).orElse(null);
            protectedCore = regions.isProtectedCoreChunk(
                    primaryWorld(), Era2C8Models.P1_PROTECTED_CORE_CX, Era2C8Models.P1_PROTECTED_CORE_CZ);
        } catch (RuntimeException ex) {
            return new P1Read(null, new Problem("P1_SERVICE_UNAVAILABLE", "P1 RegionQueryService 查询异常。"));
        }
        if (region == null) {
            return new P1Read(null, new Problem("P1_REGION_NOT_REGISTERED", "未发现原版 P1 区域 old_signal_station。"));
        }
        if (!Era2C8Models.P1_REGION_ID.equals(region.id()) || !primaryWorld().equals(region.world())) {
            return new P1Read(null, new Problem("WRONG_WORLD", "P1 区域身份或世界与 C8 冻结绑定不一致。"));
        }
        if (region.centerX() != Era2C8Models.P1_CENTER_X
                || region.centerY() != Era2C8Models.P1_CENTER_Y
                || region.centerZ() != Era2C8Models.P1_CENTER_Z
                || region.discoverRadius() != Era2C8Models.P1_DISCOVER_RADIUS
                || region.activeRadius() != Era2C8Models.P1_ACTIVE_RADIUS
                || region.safeRadius() != Era2C8Models.P1_SAFE_RADIUS
                || !protectedCore) {
            return new P1Read(null, new Problem("P1_BINDING_MISMATCH",
                    "P1 old_signal_station 中心/半径/受保护核心区块与 C8 冻结绑定不一致。"));
        }
        if (region.isPaused()) {
            return new P1Read(null, new Problem("P1_REGION_PAUSED", "P1 old_signal_station 当前暂停/故障暂停。"));
        }
        if (!"NONE".equals(region.transitionState())) {
            return new P1Read(null, new Problem("P1_TRANSITION_ACTIVE", "P1 old_signal_station 存在未完成状态迁移。"));
        }
        if (!region.verifiedReady() || !RegionVerificationState.VERIFIED.name().equals(region.verificationState())) {
            return new P1Read(null, new Problem("P1_NOT_VERIFIED", "P1 old_signal_station 当前未通过运行期核实。"));
        }
        return new P1Read(region, null);
    }

    private Problem validateP1State(RegionQueryService regions, List<String> allowedStates) {
        P1Read read = readP1Region(regions);
        if (read.problem() != null) return read.problem();
        RegionSnapshot region = read.snapshot();
        if (region.operationalState() != RegionOperationalState.ACTIVE) {
            return new Problem("P1_NOT_ACTIVE", "P1 old_signal_station 当前不是 ACTIVE 可核验状态。");
        }
        if (region.state() == null || allowedStates == null || !allowedStates.contains(region.state().name())) {
            return new Problem("P1_STATE_NOT_READY",
                    "P1 old_signal_station 当前原生状态不满足冻结允许集合（需要 " + allowedStates + "）。");
        }
        return null;
    }

    private Problem validateP1Restored(RegionQueryService regions) {
        P1Read read = readP1Region(regions);
        if (read.problem() != null) return read.problem();
        RegionSnapshot region = read.snapshot();
        if (region.state() != RegionState.RESTORED || region.operationalState() != RegionOperationalState.ACTIVE) {
            return new Problem("P1_RESTORED_REQUIRED", "P1 old_signal_station 尚未原生 RESTORED/ACTIVE。");
        }
        if (!region.isRestoredFeaturesActive() || !region.isRestoredSafeZoneActive()) {
            return new Problem("P1_RESTORED_NOT_SAFE",
                    "P1 old_signal_station 已恢复功能或安全黎明安全区未处于原生激活状态。");
        }
        if (region.safeRadius() != Era2C8Models.P1_SAFE_RADIUS) {
            return new Problem("P1_BINDING_MISMATCH", "P1 恢复安全区半径与冻结绑定不一致。");
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 1 safe oak-boat delivery

    /** Real two-phase delivery for the single OAK_BOAT vessel-prep item; never duplicates P1 donations. */
    public C8Result onDonate(
            UUID player,
            String goalSelector,
            Integer requestedAmountOrNull,
            DonationInventoryGateway inventory,
            OpenProof proof) {
        C8Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C8Result access = checkAccess(proof);
        if (access != null) return access;
        if (inventory == null) return C8Result.denied("INVALID_ARGUMENT", "缺少安全捐献背包网关。");

        C8Goal goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return C8Result.denied("UNKNOWN_GOAL", "未找到第 8 章可交付目标：" + goalSelector);
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, goal.goalId())) {
            return C8Result.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        int remaining = goal.target() - ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId());
        if (remaining <= 0) return C8Result.denied("GOAL_COMPLETE", "该交付目标已满额。");
        int have = inventory.countPlainMaterial(player, goal.itemMaterial());
        if (have <= 0) {
            return C8Result.denied("INSUFFICIENT_ITEMS",
                    "背包中缺少可提交的原版 " + goal.itemMaterial() + "（忽略带自定义元数据物品）。");
        }
        int requested = requestedAmountOrNull == null ? Math.min(have, remaining) : requestedAmountOrNull;
        if (requested <= 0) return C8Result.denied("INVALID_AMOUNT", "提交数量必须为正整数。");
        int offer = Math.min(Math.min(have, requested), remaining);

        String txId = "c8-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt;
        try {
            reservedOpt = ledger.reserveDonationTx(
                    txId, Era2C8Models.CHAPTER_ID, goal.goalId(), player, offer);
        } catch (RuntimeException ex) {
            return C8Result.denied("LEDGER_FAULT", "交付预留写入异常，未扣除物品，请核对账本。");
        }
        if (reservedOpt.isEmpty()) {
            return C8Result.denied("RESERVE_REFUSED", "无法预留交付事务（目标已满、已暂停或锁定）。");
        }
        PendingDonationTx reserved = reservedOpt.get();
        boolean debited;
        try {
            debited = inventory.debitAndSave(player, goal.itemMaterial(), reserved.amount());
        } catch (UncertainDebitException ex) {
            return C8Result.denied("UNCERTAIN_PENDING",
                    "扣物或保存结果不确定，事务 " + reserved.txId() + " 已保留挂起等待管理员核对，未自动重试。");
        }
        if (!debited) {
            try {
                if (!ledger.resolveDonationTx(reserved.txId(), false)) {
                    return C8Result.denied("LEDGER_FAULT", "取消交付预留时账本状态不一致，请管理员核对。");
                }
            } catch (RuntimeException ex) {
                return C8Result.denied("LEDGER_FAULT", "取消交付预留时账本异常，未计分，请管理员核对。");
            }
            return C8Result.denied("DEBIT_ABORTED", "扣物前背包已变化，已安全取消预留且未扣物。");
        }
        try {
            if (!ledger.resolveDonationTx(reserved.txId(), true)) {
                return C8Result.denied("COMMIT_FAILED", "交付提交核销失败，等待管理员核对。");
            }
        } catch (RuntimeException ex) {
            return C8Result.denied("COMMIT_FAILED", "交付提交写入异常，物品已扣除但计分未确认，等待管理员核对。");
        }
        return finishCredit(goal, reserved.amount(),
                "已交付 " + goalDisplayName(goal.goalId()) + " +" + reserved.amount()
                        + "（单次新赛季船只准备，不重复 P1 建材/口粮）。");
    }

    public C8Result reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return C8Result.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (tx.chapterId() != Era2C8Models.CHAPTER_ID) {
            return C8Result.denied("WRONG_CHAPTER", "该待核对事务不属于第 8 章：" + txId);
        }
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return C8Result.denied("NON_WHITELISTED_PLAYER",
                    "拒绝核销非 QA 合成白名单账号的待核对捐献事务：" + txId);
        }
        C8Goal goal = goalsById.get(tx.goalId());
        if (goal == null || goal.operationKind() != GoalOperation.DELIVER) {
            return C8Result.denied("WRONG_GOAL", "该待核对事务不是第 8 章交付目标：" + txId);
        }
        try {
            if (!ledger.resolveDonationTx(txId, debited)) {
                return C8Result.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return C8Result.denied("LEDGER_FAULT", "捐献事务核销异常，等待管理员核对：" + txId);
        }
        if (debited) {
            return finishCredit(goal, tx.amount(),
                    "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=true");
        }
        return new C8Result(true, ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID), "RECONCILED",
                "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=false",
                tx.goalId(), 0, ledger.goalCount(Era2C8Models.CHAPTER_ID, tx.goalId()), goal.target());
    }

    public C8Goal resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        C8Goal exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == GoalOperation.DELIVER) return exact;
        if (List.of("oak_boat", "boat", "oakboat").contains(norm)) {
            return goalsById.get(Era2C8Models.GOAL_DELIVER_OAK_BOAT);
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 2 verified boat route

    /**
     * One vanilla-vessel route sample. The real BoatRouteTracker decides all anti-cheat transitions
     * (water, exact vessel UUID, BlockShips, swap, jump/teleport, corridor, timeout, ordered CPs).
     * A coordinate-coupon flag explicitly clears any partial session and is rejected.
     */
    public Optional<Era2C8RouteBridge.CheckpointInput> nextRouteCheckpoint(UUID player){
        if(player==null||!ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)||!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID,Era2C8Models.GOAL_BOAT_ROUTE_RUN))return Optional.empty();
        return routeBridge.nextCheckpoint(player);
    }
    public C8Result onBoatRouteSample(
            UUID player,
            RouteSample sample,
            boolean usedCoordCoupon,
            OpenProof proof) {
        C8Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C8Result access = checkAccess(proof);
        if (access != null) return access;

        C8Goal goal = goalsById.get(Era2C8Models.GOAL_BOAT_ROUTE_RUN);
        if (goal == null || goal.operationKind() != GoalOperation.BOAT_ROUTE_RUN) {
            return C8Result.denied("GOAL_MISSING", "冻结第 8 章缺少 P1 五点船只航线目标。");
        }
        if (ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C8Result.denied("ALREADY_CREDITED", "P1 五点船只航线已计入，禁止重复或跨章复用。");
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, goal.goalId())) {
            return C8Result.denied("STAGE_NOT_OPEN", "当前阶段未开放 P1 五点船只航线目标。");
        }
        if (sample == null) return C8Result.denied("INVALID_ARGUMENT", "缺少船只航线采样。");
        if (!player.equals(sample.playerId())) {
            routeBridge.clearPlayer(player);
            return C8Result.denied("INVALID_ARGUMENT", "采样玩家身份与当前操作者不一致。");
        }
        if (usedCoordCoupon) {
            routeBridge.clearPlayer(player);
            return C8Result.denied("COORD_COUPON_SHORTCUT", "坐标券捷径不可用于第 8 章船只航线。");
        }
        Step step = routeBridge.sampleRoute(sample);
        if (step.outcome() == Era2C8RouteBridge.Outcome.COMPLETED) {
            if (step.eventId().isBlank()) {
                return C8Result.denied("INVALID_TRACKER_EVENT", "船只航线完成但缺少真实 tracker 事件号。");
            }
            String receipt = boatRouteReceipt(step.eventId());
            if (ledger.hasEventDedupKey(receipt)) {
                return C8Result.denied("ALREADY_CREDITED", "该船只航线完成事件已登记。");
            }
            int credited = creditObservationSafe(goal, player, receipt, 1);
            if (credited <= 0) return creditDenied("船只航线已登记或当前进度写入被阻塞。");
            return finishCredit(goal, credited,
                    "已按原版五点顺序完成既有 P1 水上船只航线（仅实际原版载具/真实水面，无 BlockShips/换船/瞬移）。");
        }
        if (step.outcome() == Era2C8RouteBridge.Outcome.RESET) {
            return C8Result.denied("ROUTE_RESET", "船只航线采样已重置：" + step.reason());
        }
        if (step.outcome() == Era2C8RouteBridge.Outcome.IGNORED) {
            return C8Result.denied("ROUTE_IGNORED", "船只航线采样未计入：" + step.reason());
        }
        return new C8Result(false, false, "ROUTE_IN_PROGRESS",
                "船只航线进行中，已通过检查点索引 " + step.checkpointIndex() + "/" + step.totalCheckpoints(),
                goal.goalId(), 0, ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()), goal.target());
    }

    // ------------------------------------------------------------------ stage 2 bounded 12-chunk voyage

    /** One bounded water-voyage sample; each distinct chunk is persisted once with a stable event receipt. */
    public C8Result onVoyageSample(UUID player, RouteSample sample, OpenProof proof) {
        C8Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C8Result access = checkAccess(proof);
        if (access != null) return access;

        C8Goal goal = goalsById.get(Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS);
        if (goal == null || goal.operationKind() != GoalOperation.VOYAGE_WATER_CHUNKS) {
            return C8Result.denied("GOAL_MISSING", "冻结第 8 章缺少受限水域 12 区块目标。");
        }
        if (ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C8Result.denied("ALREADY_CREDITED", "受限水域 12 个不同区块已全部登记。");
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, goal.goalId())) {
            return C8Result.denied("STAGE_NOT_OPEN", "当前阶段未开放受限水域区块航行目标。");
        }
        if (sample == null) return C8Result.denied("INVALID_ARGUMENT", "缺少受限水域航行采样。");
        if (!player.equals(sample.playerId())) {
            routeBridge.clearPlayer(player);
            return C8Result.denied("INVALID_ARGUMENT", "采样玩家身份与当前操作者不一致。");
        }
        Step step = routeBridge.sampleVoyage(sample);
        if (step.outcome() == Era2C8RouteBridge.Outcome.COMPLETED) {
            if (step.eventId().isBlank()) {
                return C8Result.denied("INVALID_TRACKER_EVENT", "受限水域区块完成但缺少真实 tracker 事件号。");
            }
            String receipt = voyageReceipt(step.eventId());
            if (ledger.hasEventDedupKey(receipt)) {
                return C8Result.denied("ALREADY_CREDITED", "该受限水域区块已登记（同一区块不重复计分）。");
            }
            int credited = creditObservationSafe(goal, player, receipt, 1);
            if (credited <= 0) return creditDenied("受限水域区块已登记或当前进度写入被阻塞。");
            return finishCredit(goal, credited,
                    "已登记受限水域内真实水上船只跨区块 +" + credited + "（12 个不同区块，去重）。");
        }
        if (step.outcome() == Era2C8RouteBridge.Outcome.RESET) {
            return C8Result.denied("VOYAGE_RESET", "受限水域航行采样已重置：" + step.reason());
        }
        if (step.outcome() == Era2C8RouteBridge.Outcome.IGNORED) {
            return C8Result.denied("VOYAGE_IGNORED", "受限水域航行采样未计入：" + step.reason());
        }
        return new C8Result(false, false, "VOYAGE_IN_PROGRESS",
                "受限水域航行已进入路线，等待跨入不同水域区块。",
                goal.goalId(), 0, ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()), goal.target());
    }

    // ------------------------------------------------------------------ stage 3 independent defense receipt

    /**
     * Consumes a real SeasonDefenseReceipt through the Root-owned C4/C8 defense authority contract.
     * A valid C8 receipt is checked against the single RegionSpawnBudget lease, real
     * {@code old_signal_station}/{@code wasteland} site/world, participant attribution and QA whitelist,
     * then credited atomically through the explicit C8 pair in
     * {@link SeasonLedger#creditSharedDefenseContribution(int, SeasonDefenseReceipt)} (target=1 shared
     * target with multi-participant real kill weights; no top-killer fallback, no fake completion). The
     * optional zero-core-damage bonus keeps its existing evidence-gated path (frozen weight 0).
     */
    public DefenseOutcome onDefenseSuccess(
            RegionQueryService regions,
            SeasonDefenseReceipt receipt,
            Era1C4Engine.DefenseReceiptAuthority authority,
            OpenProof proof) {
        C8Result access = checkAccess(proof);
        if (access != null) return defenseDenied(access.code(), access.message());

        C8Goal goal = goalsById.get(Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE);
        if (goal == null || goal.operationKind() != GoalOperation.CONTROLLED_DEFENSE_EVENT) {
            return defenseDenied("GOAL_MISSING", "冻结第 8 章缺少独立信号站防守目标。");
        }
        if (ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return defenseDenied("ALREADY_CREDITED", "信号站防守目标已计入成功回执，禁止重复或叠发。");
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, goal.goalId())) {
            return defenseDenied("STAGE_NOT_OPEN", "信号站防守目标当前未开放或已完成。");
        }
        if (receipt == null) return defenseDenied("INVALID_DEFENSE_RECEIPT", "缺少站防成功回执。");
        if (authority == null) {
            return defenseDenied("DEFENSE_AUTHORITY_REQUIRED", "缺少 Root 受控防守 authority，拒绝回执。");
        }
        if (!Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE.equals(receipt.chapterGoalId())) {
            return defenseDenied("WRONG_GOAL",
                    "回执目标不是第 8 章冻结独立防守目标（拒绝跨章/C4 回执）：" + receipt.chapterGoalId());
        }
        if (!primaryWorld().equals(receipt.world())) {
            return defenseDenied("WRONG_WORLD", "回执世界与第 8 章冻结世界不匹配：" + receipt.world());
        }
        if (!Era2C8Models.P1_REGION_ID.equals(receipt.siteId())) {
            return defenseDenied("WRONG_SITE", "回执站点不是冻结的 old_signal_station 防守区域：" + receipt.siteId());
        }
        boolean siteBinding;
        try {
            siteBinding = authority.verifySiteBinding(
                    receipt, Era2C8Models.P1_REGION_ID, primaryWorld());
        } catch (RuntimeException ex) {
            siteBinding = false;
        }
        if (!siteBinding) {
            return defenseDenied("WRONG_SITE", "真实防守 authority 拒绝回执站点绑定：" + receipt.siteId());
        }
        Problem regionProblem = validateDefenseRegion(regions);
        if (regionProblem != null) return defenseDenied(regionProblem.code(), regionProblem.message());
        if (!SeasonDefensePolicy.isValidReceiptShape(receipt.participants().size(), receipt.waves(),
                receipt.perWave(), receipt.startedAtMs(), receipt.completedAtMs())) {
            return defenseDenied("INVALID_DEFENSE_RECEIPT", "站防回执参与者/波次/时长超出既有契约边界。");
        }
        for (UUID participant : receipt.participants()) {
            if (!actorPolicy.allowsSharedContributionIdentity(participant)) {
                return defenseDenied("NON_WHITELISTED_PARTICIPANT",
                        "回执包含非 QA 白名单参与者：" + participant);
            }
        }
        for (UUID killer : receipt.mobKills().values()) {
            if (!receipt.participants().contains(killer)) {
                return defenseDenied("INVALID_KILL_EVIDENCE", "存在不属于回执参与者的击杀证据：" + killer);
            }
        }
        boolean leaseVerified;
        try {
            leaseVerified = authority.verifyDefenseLease(receipt);
        } catch (RuntimeException ex) {
            leaseVerified = false;
        }
        if (!leaseVerified) {
            return defenseDenied("DEFENSE_LEASE_UNVERIFIED",
                    "未通过真实 RegionSpawnBudget lease/成功事件核验，显式阻塞且不设置任何进度。");
        }
        String optionalPrefix = defenseReceipt(receipt.eventId().toString());
        String c4DefensePrefix = "c4:defense:" + SeasonDefensePolicy.DEFENSE_GOAL_C4 + ":"
                + receipt.eventId();
        if (ledger.hasEventDedupKey(optionalPrefix) || ledger.hasEventDedupKey(receipt.eventDedupKey())
                || ledger.hasEventDedupKey(c4DefensePrefix)) {
            return defenseDenied("ALREADY_CREDITED", "同一站防成功事件已登记，禁止重复或跨目标/章复用。");
        }
        int credited;
        try {
            credited = ledger.creditSharedDefenseContribution(Era2C8Models.CHAPTER_ID, receipt);
        } catch (RuntimeException ex) {
            return defenseDenied("LEDGER_FAULT", "站防共享贡献写入异常，等待管理员核对。");
        }
        if (credited <= 0) {
            C8Result main = C8Result.denied("DEFENSE_SHARED_CREDIT_REFUSED",
                    "回执已通过真实 authority/lease 核验，但共享账本明确拒绝写入（目标关闭、阻塞、重复、跨目标复用或共享权重无效）；"
                            + "未写入任何 C8 进度，不提供 top-killer 回退。");
            return new DefenseOutcome(main,
                    C8Result.denied("NOT_EVALUATED", "主站防尚未写入 C8 账本，可选零核心损伤条件不计。"),
                    true, "DEFENSE_SHARED_CREDIT_REFUSED");
        }
        UUID actor = topKiller(receipt);
        if (actor == null) {
            return defenseDenied("INVALID_DEFENSE_RECEIPT", "回执没有可归因的真实击杀者。");
        }
        C8Result main = new C8Result(true, ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID),
                "OK", "真实独立站防成功回执已按真实击杀权重计入（事件 " + receipt.eventId()
                + "，共享目标 target=1，不受日常 CD、不叠每日奖励）。",
                goal.goalId(), credited, ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()), goal.target());

        C8Goal optionalGoal = goalsById.get(Era2C8Models.GOAL_OPT_ZERO_CORE_DAMAGE);
        if (optionalGoal == null) {
            return new DefenseOutcome(main,
                    C8Result.denied("OPTIONAL_GOAL_ABSENT", "冻结 C8 未包含可选零核心损伤目标。"),
                    false, "");
        }
        if (ledger.goalCount(Era2C8Models.CHAPTER_ID, optionalGoal.goalId()) >= optionalGoal.target()) {
            return new DefenseOutcome(main,
                    C8Result.denied("ALREADY_CREDITED", "可选零核心损伤目标已计入。"), false, "");
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, optionalGoal.goalId())) {
            return new DefenseOutcome(main,
                    C8Result.denied("OPTIONAL_NOT_OPEN", "可选零核心损伤目标当前未开放。"), false, "");
        }
        if (receipt.coreBreached()) {
            return new DefenseOutcome(main,
                    C8Result.denied("OPTIONAL_CORE_BREACHED", "核心已侵入，可选零核心损伤条件不计。"),
                    true, "OPTIONAL_CORE_BREACHED");
        }
        boolean zeroProven;
        try {
            zeroProven = authority.verifyZeroCoreDamage(receipt);
        } catch (RuntimeException ex) {
            zeroProven = false;
        }
        if (!zeroProven) {
            return new DefenseOutcome(main,
                    C8Result.denied("OPTIONAL_CORE_NOT_PROVEN",
                            "核心虽未 breach，但缺少 Root 可证明的零损伤证据；可选目标显式阻塞。"),
                    true, "OPTIONAL_CORE_NOT_PROVEN");
        }
        int optionalCredited = creditObservationSafe(optionalGoal, actor,
                optionalDefenseReceipt(receipt.eventId().toString()), 1);
        if (optionalCredited <= 0) {
            return new DefenseOutcome(main,
                    C8Result.denied("OPTIONAL_CREDIT_REFUSED", "可选零核心损伤目标写入被阻塞或已计入。"),
                    true, "OPTIONAL_CREDIT_REFUSED");
        }
        C8Result optional = new C8Result(true, false, "OK",
                "真实独立站防零核心损伤证明通过，可选目标已计入。", optionalGoal.goalId(), optionalCredited,
                ledger.goalCount(Era2C8Models.CHAPTER_ID, optionalGoal.goalId()), optionalGoal.target());
        return new DefenseOutcome(main, optional, false, "");
    }

    private Problem validateDefenseRegion(RegionQueryService regions) {
        P1Read read = readP1Region(regions);
        if (read.problem() != null) return read.problem();
        RegionSnapshot region = read.snapshot();
        if (region.state() != RegionState.REPAIRING && region.state() != RegionState.RESTORED) {
            return new Problem("P1_STATE_NOT_READY", "独立站防要求 P1 old_signal_station 处于 REPAIRING/RESTORED。");
        }
        if (region.operationalState() != RegionOperationalState.ACTIVE) {
            return new Problem("P1_NOT_ACTIVE", "独立站防要求 P1 old_signal_station 处于 ACTIVE。");
        }
        if (!SeasonDefensePolicy.isAuthorizedSite(region, Era2C8Models.P1_REGION_ID, primaryWorld(), true)) {
            return new Problem("DEFENSE_SITE_NOT_AUTHORIZED",
                    "原版 SeasonDefensePolicy 未授权 old_signal_station 公共核心防守站点。");
        }
        return null;
    }

    private DefenseOutcome defenseDenied(String code, String message) {
        return new DefenseOutcome(
                C8Result.denied(code, message),
                C8Result.denied("NOT_EVALUATED", "主站防未成功，可选核心条件不计。"),
                false, "MAIN_DEFENSE_NOT_SUCCESSFUL");
    }

    private static UUID topKiller(SeasonDefenseReceipt receipt) {
        if (receipt == null || receipt.mobKills().isEmpty()) return null;
        Map<UUID, Integer> counts = new LinkedHashMap<>();
        for (UUID killer : receipt.mobKills().values()) {
            if (killer != null) counts.merge(killer, 1, Integer::sum);
        }
        UUID best = null;
        int bestCount = -1;
        for (var entry : counts.entrySet()) {
            int count = entry.getValue();
            if (count > bestCount || (count == bestCount
                    && (best == null || entry.getKey().toString().compareTo(best.toString()) < 0))) {
                best = entry.getKey();
                bestCount = count;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ stage 4 read-only generator verify

    /**
     * Read-only verification of the already-registered native generator at the frozen slot 39/72/36 after
     * the native old_signal_station is RESTORED at a safe dawn. Never rebuilds, resets or re-donates.
     */
    public C8Result onVerifySignalStation(
            UUID player,
            RegionQueryService regions,
            GeneratorSlotReader generatorReader,
            OpenProof proof) {
        C8Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C8Result access = checkAccess(proof);
        if (access != null) return access;

        C8Goal goal = goalsById.get(Era2C8Models.GOAL_VERIFY_P1_SIGNAL_STATION);
        if (goal == null || goal.operationKind() != GoalOperation.FACILITY_VERIFY) {
            return C8Result.denied("GOAL_MISSING", "冻结第 8 章缺少旧信号站发电机槽位核验目标。");
        }
        if (ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C8Result.denied("ALREADY_CREDITED", "旧信号站发电机槽位只读核验已登记。");
        }
        if (!ledger.isGoalOpen(Era2C8Models.CHAPTER_ID, goal.goalId())) {
            return C8Result.denied("STAGE_NOT_OPEN", "当前阶段未开放旧信号站发电机槽位只读核验。");
        }
        Problem restored = validateP1Restored(regions);
        if (restored != null) return C8Result.denied(restored.code(), restored.message());
        Problem generator = validateGeneratorSlot(player, generatorReader);
        if (generator != null) return C8Result.denied(generator.code(), generator.message());

        String receipt = facilityReceipt(goal.goalId(), Era2C8Models.GENERATOR_SITE_ID);
        if (ledger.hasEventDedupKey(receipt)) {
            return C8Result.denied("ALREADY_CREDITED", "发电机槽位核验节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("发电机槽位核验已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited,
                "已只读核验旧信号站发电机槽位 39/72/36：真实 SOLAR_GENERATOR/COAL_GENERATOR、同许可公共范围、现存；未重置已恢复区。");
    }

    private Problem validateGeneratorSlot(UUID player, GeneratorSlotReader reader) {
        if (reader == null) return new Problem("INVALID_ARGUMENT", "缺少只读发电机槽位探针。");
        GeneratorSlotReading reading;
        try {
            reading = reader.readSlot(primaryWorld(),
                    Era2C8Models.GENERATOR_X, Era2C8Models.GENERATOR_Y, Era2C8Models.GENERATOR_Z);
        } catch (RuntimeException ex) {
            return new Problem("GENERATOR_READ_FAILED", "发电机槽位只读探测异常。");
        }
        if (reading == null) {
            return new Problem("GENERATOR_NOT_PRESENT", "旧信号站发电机槽位当前不存在已登记生成器。");
        }
        if (!reading.matchesFrozenSlot(primaryWorld(), Era2C8Models.GENERATOR_X,
                Era2C8Models.GENERATOR_Y, Era2C8Models.GENERATOR_Z)) {
            return new Problem("GENERATOR_SLOT_MISMATCH", "发电机读数不是冻结槽位 39/72/36。");
        }
        if (!reading.chunkLoaded()) {
            return new Problem("GENERATOR_CHUNK_UNLOADED", "发电机槽位所在区块尚未加载，禁止强制加载/重置。");
        }
        if (!reading.slimefunRegistered()) {
            return new Problem("GENERATOR_NOT_REGISTERED", "该槽位没有真实登记的 Slimefun 生成器。");
        }
        if (!Era2C8Models.ALLOWED_GENERATOR_IDS.contains(reading.slimefunMachineId())) {
            return new Problem("GENERATOR_ID_NOT_ALLOWED",
                    "生成器不是冻结允许的 SOLAR_GENERATOR 或 COAL_GENERATOR：" + reading.slimefunMachineId());
        }
        if (reading.observedEpochMs() <= 0L) {
            return new Problem("INVALID_TIME", "发电机只读核验时间戳不可用。");
        }
        FacilityScope actual;
        try {
            actual = territoryPolicy.claimScopeAt(primaryWorld(),
                    Era2C8Models.GENERATOR_X, Era2C8Models.GENERATOR_Y, Era2C8Models.GENERATOR_Z, player);
        } catch (RuntimeException ex) {
            actual = null;
        }
        if (actual != null && actual.kind() == ScopeKind.FOREIGN_CLAIM) {
            return new Problem("GENERATOR_SCOPE_MISMATCH", "发电机槽位位于他人的私有领地许可范围，拒绝核验。");
        }
        if (actual == null || actual.kind() != ScopeKind.UNCLAIMED) {
            return new Problem("GENERATOR_SCOPE_MISMATCH",
                    "发电机槽位必须处于旧信号站同一公共许可范围（未私有占用），拒绝跨范围拼接。");
        }
        return null;
    }

    // ------------------------------------------------------------------ shared auth / ledger helpers

    private C8Result checkWhitelisted(UUID player) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C8Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。");
        }
        return null;
    }

    private C8Result checkProofAndState(OpenProof proof) {
        if (proof == null) return C8Result.denied("INVALID_ARGUMENT", "缺少隔离 QA 与原生难度验证证明。");
        if (!proof.mainThread()) return C8Result.denied("NOT_MAIN_THREAD", "第 8 章动作仅允许在主线程执行。");
        if (!proof.qaC8Authorized()) {
            return C8Result.denied("C8_NOT_AUTHORIZED", "未启用隔离 QA 的第 8 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return C8Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.currentEra() != Era2C8Models.ERA) {
            return C8Result.denied("ERA_NOT_CONFIRMED", "时代尚未确认为第 2 时代（era=1）。");
        }
        if (ledger.currentDifficulty() != Era2C8Models.ERA) {
            return C8Result.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 1。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era2C8Models.ERA
                || proof.effectiveDifficulty() != Era2C8Models.ERA) {
            return C8Result.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（era=1, effectiveDifficulty=1）。");
        }
        if (!ledger.isChapterCompleted(7) || !ledger.hasFrozenContentBinding(7)) {
            return C8Result.denied("C7_NOT_COMPLETED", "第 7 章尚未完整完成或缺少冻结绑定。");
        }
        if (!ledger.isChapterOpen(Era2C8Models.CHAPTER_ID)) {
            return C8Result.denied("CHAPTER_NOT_OPEN", "第 8 章当前未处于开放状态。");
        }
        return null;
    }

    private C8Result checkAccess(OpenProof proof) {
        C8Result basics = checkProofAndState(proof);
        if (basics != null) return basics;
        return ledgerBlocked();
    }

    private C8Result ledgerBlocked() {
        if (ledger.fault().isPresent()) {
            return C8Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C8Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return null;
    }

    private int creditObservationSafe(C8Goal goal, UUID player, String receipt, int amount) {
        try {
            return ledger.creditObservation(Era2C8Models.CHAPTER_ID, goal.goalId(), player, receipt, amount);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private C8Result creditDenied(String message) {
        if (ledger.fault().isPresent()) {
            return C8Result.denied("LEDGER_FAULT", "赛季账本写入异常或处于故障保护状态，未确认计分，请管理员核对。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C8Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return C8Result.denied("DUPLICATE_OR_BLOCKED", message);
    }

    private C8Result finishCredit(C8Goal goal, int delta, String message) {
        int newCount = ledger.goalCount(Era2C8Models.CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(Era2C8Models.CHAPTER_ID);
        String finalMessage = message;
        if (completed) {
            finalMessage = message + " 第 8 章「第一条补给航线」已完成；不自动开启第 9 章，奖励保持未激活。";
        }
        return new C8Result(true, completed, "OK", finalMessage, goal.goalId(), delta, newCount, goal.target());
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

    // ------------------------------------------------------------------ stable receipts

    public static String npcReceipt(String goalId, String siteRef) {
        return "c8:npc:" + clean(goalId) + ":" + clean(siteRef);
    }

    public static String p1StateReceipt(String goalId, String regionId) {
        return "c8:p1state:" + clean(goalId) + ":" + clean(regionId);
    }

    public static String boatRouteReceipt(String trackerEventId) {
        return "c8:route:" + clean(trackerEventId);
    }

    public static String voyageReceipt(String trackerEventId) {
        return "c8:voyage:" + clean(trackerEventId);
    }

    public static String facilityReceipt(String goalId, String siteRef) {
        return "c8:facility:" + clean(goalId) + ":" + clean(siteRef);
    }

    public static String defenseReceipt(String eventId) {
        return "c8:defense:" + clean(eventId);
    }

    public static String optionalDefenseReceipt(String eventId) {
        return "c8:defopt:" + clean(eventId);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    // ------------------------------------------------------------------ player-facing concise Chinese labels

    public static String goalDisplayName(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era2C8Models.GOAL_NPC_START -> "向信号站终端报到";
            case Era2C8Models.GOAL_VERIFY_P1_INVESTIGATED -> "只读核验旧信号站原生调查进度";
            case Era2C8Models.GOAL_DELIVER_OAK_BOAT -> "提交橡木船（单次新赛季船只准备）";
            case Era2C8Models.GOAL_VERIFY_P1_REPAIRING -> "只读核验旧信号站原生修复中/已恢复";
            case Era2C8Models.GOAL_BOAT_ROUTE_RUN -> "原版水上船只依序通过既有 P1 五点航线";
            case Era2C8Models.GOAL_VOYAGE_WATER_CHUNKS -> "受限水域原版乘船跨 12 个不同区块";
            case Era2C8Models.GOAL_SIGNAL_STATION_DEFENSE -> "独立任务信号站防守（真实租约与成功回执）";
            case Era2C8Models.GOAL_VERIFY_P1_SIGNAL_STATION -> "只读核验旧信号站发电机槽位 39/72/36";
            case Era2C8Models.GOAL_CONFIRM_SUPPLY_ROUTE -> "向同一信号站终端确认第一条补给航线";
            case Era2C8Models.GOAL_OPT_ZERO_CORE_DAMAGE -> "【可选】独立站防零核心损伤";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String siteDisplayName(String siteRefId) {
        return switch (siteRefId == null ? "" : siteRefId) {
            case Era2C8Models.TERMINAL_SITE_ID -> Era2C8Models.TERMINAL_DISPLAY;
            case Era2C8Models.ROUTE_SITE_ID -> Era2C8Models.ROUTE_DISPLAY;
            case Era2C8Models.GENERATOR_SITE_ID -> Era2C8Models.GENERATOR_DISPLAY;
            default -> siteRefId == null ? "" : siteRefId;
        };
    }
}
