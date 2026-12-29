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
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonEraTransitionAdapter;
import io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionOutcomeCode;
import io.wasteland.progression.season.SeasonEraTransitionAdapter.TransitionResult;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Deterministic, pure-Java engine for the QA-only Era I Chapter 4 (C4: First Signal) route.
 *
 * <p>This class never opens/freezes C4 itself: the C3 task-31 candidate opens C4 from the SAME
 * frozen TEST_ONLY content family. This engine only consumes the verified C4
 * {@link FrozenChapterContentSnapshot} persisted inside the real {@link SeasonLedger}. Production
 * C4 activation is refused because the production relay site remains unauthorized.
 *
 * <p>Stage routing (all mandatory stages are enforced by the real ledger):
 * <ul>
 *   <li>Stage 1: exact bound signal-terminal NPC + three distinct frozen P1 landmarks, each
 *       requiring its own real, loaded-chunk physical anchor observation, a 5-second
 *       post-teleport guard, and a globally deduplicated per-node receipt. Different players can
 *       contribute different nodes to the same shared goal.</li>
 *   <li>Stage 2: exact two-phase material deliveries, read-only same-ownership relay facility
 *       verification, and a real Electric Furnace team production order. Async Slimefun events are
 *       only enqueued as immutable queue snapshots; the main thread resolves them against an
 *       explicitly registered team-owned facility. If ownership/output/lease evidence is absent,
 *       progress is explicitly blocked (never guessed from nearby players and never fabricated).</li>
 *   <li>Stage 3: only a Root-controlled successful {@link SeasonDefenseReceipt} is accepted; this
 *       engine NEVER spawns mobs and NEVER creates a successful receipt. Lease, participants, all
 *       kill evidence, one-event idempotency and core state are validated fail-closed.</li>
 *   <li>Stage 4: terminal confirmation settles C4 atomically through the ledger and ONLY asks
 *       {@link SeasonEraTransitionAdapter#requestAdvance(UUID)} through the injected
 *       {@link EraAdvanceTrigger}. It never applies difficulty, never advances the era and never
 *       opens a C5.</li>
 * </ul>
 *
 * <p>No extra ledger, reward-weight or reward-pool changes are introduced here. World outcomes and
 * era top-3 3/1/1 coupon ranking remain on the original ledger/deferred integration path.
 */
public final class Era1C4Engine {
    public static final int C4_CHAPTER_ID = 4;

    public static final String NPC_TERMINAL_SITE_ID = "npc_signal_terminal";
    public static final String GOAL_NPC_START = "c4_npc_start";
    public static final String GOAL_RECON_NODES = "c4_recon_nodes";
    public static final String GOAL_DELIVER_COPPER_INGOT = "c4_deliver_parts_copper_ingot";
    public static final String GOAL_DELIVER_REDSTONE = "c4_deliver_parts_redstone";
    public static final String GOAL_DELIVER_IRON_INGOT = "c4_deliver_parts_iron_ingot";
    public static final String GOAL_DELIVER_GLASS = "c4_deliver_parts_glass";
    public static final String GOAL_DELIVER_TORCH = "c4_deliver_parts_torch";
    public static final String GOAL_VERIFY_RELAY_FACILITY = "c4_verify_relay_facility";
    public static final String GOAL_TEAM_FURNACE_ORDER = "c4_team_furnace_order";
    public static final String GOAL_DEFENSE_HOLD = "c4_defense_hold";
    public static final String GOAL_CONFIRM_OUTPOST = "c4_confirm_outpost";
    public static final String GOAL_OPT_ZERO_CORE_DAMAGE = "c4_opt_zero_core_damage";

    public static final String LANDMARK_DOCK_BARREL = "landmark_p1_dock_barrel";
    public static final String LANDMARK_EAST_CAMP_A = "landmark_p1_east_camp_a";
    public static final String LANDMARK_EAST_CAMP_B = "landmark_p1_east_camp_b";
    public static final String DEFENSE_EVENT_MOB_PDC = "wastelandprogression:defense_event";

    public static final double LANDMARK_VISIT_RADIUS = 6.0;
    public static final long TELEPORT_VISIT_GUARD_MS = Era1C1Engine.TELEPORT_VISIT_GUARD_MS;
    public static final int LANDMARK_ANCHOR_HORIZONTAL_RADIUS = 4;
    public static final int LANDMARK_ANCHOR_DY_MIN = -3;
    public static final int LANDMARK_ANCHOR_DY_MAX = 4;
    public static final int MAX_PENDING_MACHINE_SNAPSHOTS = 128;

    private static final int MAX_MACHINE_OUTPUT_AMOUNT = 4096;
    private static final Set<String> AIR_LIKE_MATERIALS = Set.of("AIR", "CAVE_AIR", "VOID_AIR");

    private static final String REFUSED_PREFIX = "ERA1_C4_REFUSED: ";

    /**
     * Root-owned era transition request bridge. Root MUST wire this to
     * {@code SeasonEraTransitionAdapter::requestAdvance}; the engine deliberately has no API that
     * applies difficulty, confirms an era or opens C5.
     */
    @FunctionalInterface
    public interface EraAdvanceTrigger {
        TransitionResult requestAdvance(UUID applicant);
    }

    /**
     * Root-controlled defense receipt authority. It is invoked only from the main-thread domain
     * path that task 34 owns after it genuinely completed a defense. A permissive implementation
     * must never be exposed to ordinary player command input.
     */
    public interface DefenseReceiptAuthority {
        /** Verifies the receipt's one real RegionSpawnBudget lease and successful event registration. */
        boolean verifyDefenseLease(SeasonDefenseReceipt receipt);

        /** Default exact frozen ID; native Root may prove one explicitly registered QA region binding. */
        default boolean verifySiteBinding(SeasonDefenseReceipt receipt, String expectedFrozenSiteId, String expectedWorld) {
            return receipt != null && expectedFrozenSiteId.equals(receipt.siteId());
        }

        /**
         * Optional zero-core-damage proof. Defaults to FALSE so an unproven optional condition is
         * explicitly blocked rather than auto-awarded. Override only when task 34 can prove it.
         */
        default boolean verifyZeroCoreDamage(SeasonDefenseReceipt receipt) {
            return false;
        }
    }

    /** Result of a normal C4 domain action. */
    public record C4Result(
            boolean credited,
            boolean chapterCompleted,
            boolean eraAdvanceRequested,
            String code,
            String message,
            String goalId,
            int delta,
            int newCount,
            int target) {
        public static C4Result denied(String code, String message) {
            return new C4Result(false, false, false, code, message, "", 0, 0, 0);
        }
    }

    /**
     * Read-only physical evidence for one frozen P1 landmark. Root must construct this on the main
     * thread from already-loaded chunks only (never force-load/chunk-generate) and must never derive
     * it from a player-supplied command string. For the dock barrel the anchor material must be
     * BARREL; for the two east camps any real non-air anchor block material is accepted, provided it
     * is observed within the bounded frozen-site anchor box.
     */
    public record LandmarkPhysicalProof(
            String worldName,
            boolean chunkLoaded,
            boolean physicalAnchorPresent,
            String anchorMaterial,
            int anchorX,
            int anchorY,
            int anchorZ) {
        public LandmarkPhysicalProof {
            worldName = worldName == null ? "" : worldName.trim();
            anchorMaterial = anchorMaterial == null ? "" : anchorMaterial.trim().toUpperCase(Locale.ROOT);
        }
    }

    /**
     * Explicit team ownership registration for a real Slimefun machine. {@code teamRepresentative}
     * is the accountable team account used for ledger attribution; it is NEVER inferred from a
     * nearby player or from the async event (which has no operator field).
     */
    public record TeamFacilityRegistration(
            String worldName,
            int x,
            int y,
            int z,
            String slimefunMachineId,
            String teamId,
            UUID teamRepresentative,
            Set<UUID> teamMembers) {
        public TeamFacilityRegistration {
            worldName = worldName == null ? "" : worldName.trim();
            slimefunMachineId = slimefunMachineId == null ? "" : slimefunMachineId.trim();
            teamId = teamId == null ? "" : teamId.trim();
            teamMembers = teamMembers == null
                    ? Set.of()
                    : Collections.unmodifiableSet(new LinkedHashSet<>(teamMembers));
        }

        public String facilityKey() {
            return worldName + ":" + x + ":" + y + ":" + z;
        }
    }

    /** Main result plus the separately gated optional zero-core result. */
    public record DefenseOutcome(
            ActionResult main,
            ActionResult optional,
            boolean optionalCoreBlocked,
            String optionalBlockedReason) {}

    private record EraRequestOutcome(boolean requested, String code, String message) {}

    private final SeasonLedger ledger;
    private final FrozenChapterContentSnapshot frozenC4;
    private final Map<String, GoalMetadata> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final String requiredExactTerminalNpcId;
    private final EraAdvanceTrigger eraAdvanceTrigger;
    private final String expectedDefenseSiteId;
    private final String expectedDefenseSiteWorld;
    private final String expectedRelaySiteId;
    private final Map<UUID, Long> lastTeleportEpochMs = new HashMap<>();
    private final Map<UUID, Long> lastFacilityVerifyEpochMs = new HashMap<>();
    private final BlockingQueue<AsyncMachineSnapshot> pendingMachineSnapshots =
            new ArrayBlockingQueue<>(MAX_PENDING_MACHINE_SNAPSHOTS);
    private final SeasonActorPolicy actorPolicy;
    private final Era1Manifest productionManifest;

    public Era1C4Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, null, null, SeasonActorPolicy.qaOnly(), null);
    }

    public Era1C4Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, String requiredExactTerminalNpcId) {
        this(ledger, territoryPolicy, requiredExactTerminalNpcId, null, SeasonActorPolicy.qaOnly(), null);
    }

    public Era1C4Engine(
            SeasonLedger ledger,
            TerritoryPolicy territoryPolicy,
            String requiredExactTerminalNpcId,
            EraAdvanceTrigger eraAdvanceTrigger) {
        this(ledger, territoryPolicy, requiredExactTerminalNpcId, eraAdvanceTrigger, SeasonActorPolicy.qaOnly(), null);
    }

    /** P3-109 explicit actor policy constructor. Production passes productionRealPlayers() and the canonical manifest. */
    public Era1C4Engine(
            SeasonLedger ledger,
            TerritoryPolicy territoryPolicy,
            String requiredExactTerminalNpcId,
            EraAdvanceTrigger eraAdvanceTrigger,
            SeasonActorPolicy actorPolicy,
            Era1Manifest productionManifest) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.requiredExactTerminalNpcId = (requiredExactTerminalNpcId == null || requiredExactTerminalNpcId.isBlank())
                ? null : requiredExactTerminalNpcId.trim();
        this.eraAdvanceTrigger = eraAdvanceTrigger;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.productionManifest = productionManifest;

        this.frozenC4 = Era1JsonLoader.decodeFrozenChapterFromLedger(ledger, C4_CHAPTER_ID)
                .orElseThrow(() -> new IllegalStateException(
                        REFUSED_PREFIX + "chapter 4 has no verified frozen content binding (C3 must open it first)"));
        if (productionManifest == null) {
            if (frozenC4.mode() != CompileMode.TEST_ONLY_SYNTHETIC) {
                throw new IllegalStateException(REFUSED_PREFIX
                        + "production mode C4 activation is forbidden (unauthorized relay site); got " + frozenC4.mode());
            }
        } else {
            if (frozenC4.mode() != CompileMode.PRODUCTION_CANDIDATE) {
                throw new IllegalStateException(REFUSED_PREFIX
                        + "production activation requires PRODUCTION_CANDIDATE frozen content, got " + frozenC4.mode());
            }
            for (SiteRef ref : frozenC4.relevantSites().values()) {
                if (ref == null || ref.isSynthetic() || !ref.isProductionReady()) {
                    throw refused("production site not frozen ready/non-synthetic: " + (ref == null ? "-" : ref.refId()));
                }
            }
        }

        Map<String, GoalMetadata> mapped = new LinkedHashMap<>();
        for (GoalMetadata goal : frozenC4.chapter().goals()) {
            mapped.put(goal.goalId(), goal);
        }
        this.goalsById = Collections.unmodifiableMap(mapped);

        GoalMetadata relay = requireGoal(mapped, GOAL_VERIFY_RELAY_FACILITY,
                OperationKind.FACILITY_VERIFY, "verified relay facility goal");
        GoalMetadata defense = requireGoal(mapped, GOAL_DEFENSE_HOLD,
                OperationKind.CONTROLLED_DEFENSE_EVENT, "controlled defense goal");
        GoalMetadata confirm = requireGoal(mapped, GOAL_CONFIRM_OUTPOST,
                OperationKind.NPC_INTERACT, "terminal confirmation goal");
        GoalMetadata start = requireGoal(mapped, GOAL_NPC_START,
                OperationKind.NPC_INTERACT, "terminal staging goal");
        GoalMetadata recon = requireGoal(mapped, GOAL_RECON_NODES,
                OperationKind.FIELD_NODE_VISIT, "three-landmark recon goal");
        GoalMetadata furnace = requireGoal(mapped, GOAL_TEAM_FURNACE_ORDER,
                OperationKind.TEAM_PRODUCTION_ORDER, "Electric Furnace team order goal");

        if (frozenC4.chapter().chapterId() != C4_CHAPTER_ID
                || frozenC4.chapter().era() != 0
                || frozenC4.chapter().modifiesP1OldSignalStationState()
                || frozenC4.chapter().grantsP1DailySuppliesEarly()) {
            throw refused("frozen C4 chapter identity/P1 isolation flags are invalid");
        }

        if (start.target() != 1 || start.siteRefs().size() != 1
                || !NPC_TERMINAL_SITE_ID.equals(start.siteRefs().get(0))) {
            throw refused("c4_npc_start is not exactly bound to frozen " + NPC_TERMINAL_SITE_ID);
        }
        if (confirm.target() != 1 || confirm.siteRefs().size() != 1
                || !NPC_TERMINAL_SITE_ID.equals(confirm.siteRefs().get(0))
                || Boolean.TRUE.equals(confirm.modifiesP1OldSignalStationState())) {
            throw refused("c4_confirm_outpost is not a safe terminal-only confirmation");
        }
        SiteRef terminalSite = requireFrozenSite(NPC_TERMINAL_SITE_ID, "signal terminal");
        if (terminalSite.status() != SiteStatus.FIXED_NPC) {
            throw refused("npc_signal_terminal is not a fixed registered NPC");
        }

        if (recon.target() != 3 || recon.siteRefs().size() != 3) {
            throw refused("c4_recon_nodes must bind exactly 3 distinct real landmarks");
        }
        if (!recon.filters().disallowCoordCouponShortcut()) {
            throw refused("c4_recon_nodes must keep the coordinate-coupon shortcut guard");
        }
        Set<String> uniqueVisitedSites = new HashSet<>(recon.siteRefs());
        if (uniqueVisitedSites.size() != 3) {
            throw refused("c4_recon_nodes landmark refs are not distinct");
        }
        Set<String> uniqueCoords = new HashSet<>();
        for (String siteRefId : recon.siteRefs()) {
            SiteRef ref = requireFrozenSite(siteRefId, "recon landmark");
            if (ref.status() != SiteStatus.READ_ONLY_LANDMARK) {
                throw refused("recon landmark " + siteRefId + " is not a read-only physical landmark");
            }
            String coordKey = ref.worldName() + "|" + ref.x() + "|" + ref.y() + "|" + ref.z();
            if (!uniqueCoords.add(coordKey)) {
                throw refused("recon landmarks must not share the same frozen coordinates");
            }
        }

        if (relay.target() != 1 || relay.siteRefs().size() != 1) {
            throw refused("c4_verify_relay_facility must bind one frozen relay site");
        }
        if (relay.facilityComponents().isEmpty()
                || !relay.filters().verifyAllAtomicReadOnly()
                || !relay.filters().allowExistingFacilityVerify()
                || !relay.filters().decoupledFromP1Restored()) {
            throw refused("c4_verify_relay_facility must remain read-only, atomic and P1-decoupled");
        }
        SiteRef relaySite = requireFrozenSite(relay.siteRefs().get(0), "relay facility");
        this.expectedRelaySiteId = relay.siteRefs().get(0);

        if (furnace.target() != 1
                || furnace.slimefunMachineId() == null
                || furnace.slimefunMachineId().isBlank()
                || !furnace.filters().noGuessedPersonalOwner()) {
            throw refused("c4_team_furnace_order must require a real machine and forbid guessed owners");
        }

        if (defense.target() != 1
                || defense.leaseServiceRef() == null
                || defense.leaseServiceRef().isBlank()
                || defense.filters().blockedByDailyStationCd()
                || defense.filters().stackDailyRewardPool()) {
            throw refused("c4_defense_hold has an unsafe lease/daily-pool binding");
        }
        String defenseSite = defense.siteRefs().isEmpty()
                ? relay.siteRefs().get(0)
                : defense.siteRefs().get(0);
        SiteRef defenseRef = requireFrozenSite(defenseSite, "defense site");
        this.expectedDefenseSiteId = defenseSite;
        this.expectedDefenseSiteWorld = defenseRef.worldName();

        GoalMetadata opt = mapped.get(GOAL_OPT_ZERO_CORE_DAMAGE);
        if (opt != null
                && (opt.operationKind() != OperationKind.DEFENSE_BONUS_CONDITION
                || opt.mandatory()
                || opt.weightPct() != 0
                || opt.stageIndex() != 3
                || !"zero_core_damage".equals(opt.bonusCondition()))) {
            throw refused("c4_opt_zero_core_damage has an invalid optional defense binding");
        }

        // The relay facility and defense site must be inside the same frozen C4 world family used by
        // the terminal. QA staging always compiles all sites in one world; a mismatched synthetic
        // world is refused rather than silently split across worlds.
        String primaryWorld = primaryC4WorldUnchecked();
        if (primaryWorld == null
                || relaySite.worldName() == null
                || !primaryWorld.equals(relaySite.worldName())
                || !primaryWorld.equals(defenseRef.worldName())) {
            throw refused("frozen C4 terminal/relay/defense sites are not in one consistent world");
        }
    }

    public SeasonLedger ledger() { return ledger; }
    public SeasonActorPolicy actorPolicy() { return actorPolicy; }
    public FrozenChapterContentSnapshot frozenC4() { return frozenC4; }
    public Map<String, GoalMetadata> c4GoalsById() { return goalsById; }
    public Optional<String> requiredExactTerminalNpcId() { return Optional.ofNullable(requiredExactTerminalNpcId); }
    public String expectedRelaySiteId() { return expectedRelaySiteId; }
    public String expectedDefenseSiteId() { return expectedDefenseSiteId; }
    public String expectedDefenseSiteWorld() { return expectedDefenseSiteWorld; }

    public void recordTeleport(UUID player, long epochMs) {
        if (player != null) {
            lastTeleportEpochMs.put(player, epochMs);
        }
    }

    // ------------------------------------------------------------------ Stage 1 / Stage 4: terminal NPC

    public C4Result onNpcInteract(
            UUID player,
            boolean registeredInNpcManager,
            String npcName,
            String npcId,
            String world,
            double npcX, double npcY, double npcZ,
            double playerX, double playerY, double playerZ) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C4Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!registeredInNpcManager) {
            return C4Result.denied("UNREGISTERED_NPC", "该 NPC 未在 FancyNpcs 管理器中真实登记。");
        }
        if (!ledger.isChapterOpen(C4_CHAPTER_ID)) {
            return C4Result.denied("CHAPTER_NOT_OPEN", "第 4 章当前未处于开放状态。");
        }
        GoalMetadata openNpcGoal = findOpenGoalByOp(OperationKind.NPC_INTERACT);
        if (openNpcGoal == null) {
            return C4Result.denied("STAGE_NOT_OPEN", "当前阶段暂无可完成的信号站终端领单/终验目标。");
        }
        String siteRefId = openNpcGoal.siteRefs().get(0);
        if (!matchesTerminalNpc(siteRefId, npcName, npcId)) {
            return C4Result.denied("UNLINKED_NPC", "该 NPC 标识与第 4 章绑定的信号站终端不匹配（禁止同名冒充）。");
        }
        SiteRef ref = frozenC4.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || !ref.worldName().equals(world)) {
            return C4Result.denied("WRONG_WORLD", "NPC 所在世界与冻结信号站终端站点不匹配。");
        }
        if (!finite(npcX, npcY, npcZ) || !finite(playerX, playerY, playerZ)) {
            return C4Result.denied("INVALID_POSITION", "NPC/玩家坐标不可用。");
        }
        if (distSq(npcX, npcY, npcZ, ref.x(), ref.y(), ref.z())
                > Era1C1Engine.NPC_PROXIMITY_RADIUS * Era1C1Engine.NPC_PROXIMITY_RADIUS) {
            return C4Result.denied("NPC_OUT_OF_SITE", "信号站终端位置偏离已登记站点范围。");
        }
        if (distSq(playerX, playerY, playerZ, npcX, npcY, npcZ)
                > Era1C1Engine.NPC_PROXIMITY_RADIUS * Era1C1Engine.NPC_PROXIMITY_RADIUS) {
            return C4Result.denied("PLAYER_TOO_FAR", "请靠近信号站终端后再交互。");
        }
        String receipt = "c4:npc:" + openNpcGoal.goalId() + ":" + siteRefId;
        int credited = ledger.creditObservation(C4_CHAPTER_ID, openNpcGoal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return C4Result.denied("DUPLICATE_OR_BLOCKED", "该信号站终端节点已登记或当前进度写入被阻塞。");
        }
        return finishCredit(openNpcGoal, credited, "已向信号站终端完成：" + goalDisplayName(openNpcGoal.goalId()), player);
    }

    private boolean matchesTerminalNpc(String expectedSiteRefId, String npcName, String npcId) {
        if (requiredExactTerminalNpcId != null) {
            return npcId != null && requiredExactTerminalNpcId.equals(npcId.trim());
        }
        return npcName != null && expectedSiteRefId.equals(npcName.trim());
    }

    // ------------------------------------------------------------------ Stage 1: three physical landmarks

    public C4Result onReconLandmarkVisit(
            UUID player,
            String siteRefId,
            String world,
            double playerX, double playerY, double playerZ,
            boolean usedCoordCoupon,
            LandmarkPhysicalProof proof,
            long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C4Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterOpen(C4_CHAPTER_ID)) {
            return C4Result.denied("CHAPTER_NOT_OPEN", "第 4 章尚未开放（故障节点对未授权阶段隐藏）。");
        }
        GoalMetadata goal = goalsById.get(GOAL_RECON_NODES);
        if (goal == null || !ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
            return C4Result.denied("STAGE_NOT_OPEN", "三处故障节点勘察已完成或当前阶段未开放。");
        }
        if (siteRefId == null || !goal.siteRefs().contains(siteRefId)) {
            return C4Result.denied("UNKNOWN_RECON_SITE", "该节点不属于第 4 章冻结的三处真实地标：" + siteRefId);
        }
        SiteRef ref = frozenC4.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || ref.x() == null || ref.y() == null || ref.z() == null) {
            return C4Result.denied("SITE_NOT_FROZEN", "该地标缺少冻结世界或坐标，无法核验。");
        }
        if (!ref.worldName().equals(world)) {
            return C4Result.denied("WRONG_WORLD", "当前世界与冻结地标不匹配。");
        }
        if (!finite(playerX, playerY, playerZ)) {
            return C4Result.denied("INVALID_POSITION", "玩家坐标不可用。");
        }
        if (distSq(playerX, playerY, playerZ, ref.x(), ref.y(), ref.z())
                > LANDMARK_VISIT_RADIUS * LANDMARK_VISIT_RADIUS) {
            return C4Result.denied("TOO_FAR", "请抵达该冻结地标（6 格内）后再现场登记。");
        }
        Long lastTp = lastTeleportEpochMs.get(player);
        if (lastTp != null && (nowEpochMs - lastTp) < TELEPORT_VISIT_GUARD_MS) {
            return C4Result.denied("TELEPORT_SHORTCUT", "刚执行传送后 5 秒内不可直接登记节点，请现场步行接近。");
        }
        if (usedCoordCoupon) {
            return C4Result.denied("COORD_COUPON_SHORTCUT", "坐标券捷径不可用于主线故障节点勘察。");
        }
        if (proof == null || !ref.worldName().equals(proof.worldName())) {
            return C4Result.denied("WRONG_WORLD", "物理核验证据的世界与冻结地标不匹配。");
        }
        if (!proof.chunkLoaded()) {
            return C4Result.denied("CHUNK_NOT_LOADED", "该地标区块尚未加载；不得强制加载区块，请现场接近后重试。");
        }
        if (!proof.physicalAnchorPresent()) {
            return C4Result.denied("MISSING_PHYSICAL_LANDMARK", "现场未检测到该地标的真实物理锚点。");
        }
        String anchorMaterial = proof.anchorMaterial();
        if (!isObservedMaterial(anchorMaterial)) {
            return C4Result.denied("MISSING_PHYSICAL_LANDMARK", "物理锚点材料为空/空气/无效：" + anchorMaterial);
        }
        if (LANDMARK_DOCK_BARREL.equals(siteRefId) && !"BARREL".equals(anchorMaterial)) {
            return C4Result.denied("WRONG_LANDMARK_ANCHOR", "P1 码头地标的真实物理锚点必须是 BARREL。");
        }
        if (!anchorWithinFrozenSite(ref, proof.anchorX(), proof.anchorY(), proof.anchorZ())) {
            return C4Result.denied("ANCHOR_OUT_OF_SITE", "物理锚点坐标超出冻结地标的有界核验范围。");
        }
        String receipt = "c4:recon:" + goal.goalId() + ":" + siteRefId;
        int credited = ledger.creditObservation(C4_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return C4Result.denied("DUPLICATE_OR_BLOCKED", "该节点已由某位玩家登记、目标已满或当前进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "已现场核验并登记地标：" + siteDisplayName(siteRefId), player);
    }

    private boolean anchorWithinFrozenSite(SiteRef ref, int ax, int ay, int az) {
        int baseX = (int) Math.floor(ref.x());
        int baseY = (int) Math.floor(ref.y());
        int baseZ = (int) Math.floor(ref.z());
        long dx = Math.abs((long) ax - (long) baseX);
        long dz = Math.abs((long) az - (long) baseZ);
        int dy = ay - baseY;
        return dx <= LANDMARK_ANCHOR_HORIZONTAL_RADIUS
                && dz <= LANDMARK_ANCHOR_HORIZONTAL_RADIUS
                && dy >= LANDMARK_ANCHOR_DY_MIN
                && dy <= LANDMARK_ANCHOR_DY_MAX;
    }

    private static boolean isObservedMaterial(String material) {
        return material != null
                && material.matches("[A-Z0-9_]{1,64}")
                && !AIR_LIKE_MATERIALS.contains(material);
    }

    // ------------------------------------------------------------------ Stage 2: exact two-phase deliveries

    public C4Result onDonate(
            UUID player,
            String goalSelector,
            Integer requestedAmountOrNull,
            DonationInventoryGateway inv) {
        Objects.requireNonNull(inv, "inv");
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C4Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterOpen(C4_CHAPTER_ID)) {
            return C4Result.denied("CHAPTER_NOT_OPEN", "第 4 章当前未处于开放状态。");
        }
        GoalMetadata goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return C4Result.denied("UNKNOWN_GOAL", "未找到第 4 章可交付目标：" + goalSelector);
        }
        if (!ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
            return C4Result.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        if (ledger.isPaused()
                || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C4Result.denied("LEDGER_BLOCKED", "账本当前暂停或存在待核对事务/时代推进，暂不可提交物资。");
        }
        int remaining = goal.target() - ledger.goalCount(C4_CHAPTER_ID, goal.goalId());
        if (remaining <= 0) {
            return C4Result.denied("GOAL_COMPLETE", "该交付目标已满额。");
        }
        int have = inv.countPlainMaterial(player, goal.itemMaterial());
        if (have <= 0) {
            return C4Result.denied("INSUFFICIENT_ITEMS", "背包中缺少可提交的原版 " + goal.itemMaterial() + "（忽略带自定义元数据物品）。");
        }
        int req = (requestedAmountOrNull == null) ? Math.min(have, remaining) : requestedAmountOrNull;
        if (req <= 0) {
            return C4Result.denied("INVALID_AMOUNT", "提交数量必须为正整数。");
        }
        int offer = Math.min(Math.min(have, req), remaining);
        String txId = "c4-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt = ledger.reserveDonationTx(txId, C4_CHAPTER_ID, goal.goalId(), player, offer);
        if (reservedOpt.isEmpty()) {
            return C4Result.denied("RESERVE_REFUSED", "无法预留交付事务（目标已满、已暂停或锁定）。");
        }
        PendingDonationTx reserved = reservedOpt.get();
        boolean debited;
        try {
            debited = inv.debitAndSave(player, goal.itemMaterial(), reserved.amount());
        } catch (UncertainDebitException ex) {
            return C4Result.denied("UNCERTAIN_PENDING",
                    "扣物或保存结果不确定，事务 " + reserved.txId() + " 已保留挂起等待管理员核对，未自动重试。");
        }
        if (!debited) {
            ledger.resolveDonationTx(reserved.txId(), false);
            return C4Result.denied("DEBIT_ABORTED", "扣物前背包已变化，已安全取消预留且未扣物。");
        }
        if (!ledger.resolveDonationTx(reserved.txId(), true)) {
            return C4Result.denied("COMMIT_FAILED", "交付提交核销失败，等待管理员核对。");
        }
        return finishCredit(goal, reserved.amount(),
                "已交付 " + goalDisplayName(goal.goalId()) + " +" + reserved.amount(), player);
    }

    public C4Result reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return C4Result.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (tx.chapterId() != C4_CHAPTER_ID) {
            return C4Result.denied("WRONG_CHAPTER", "该待核对事务不属于第 4 章：" + txId);
        }
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return C4Result.denied("NON_WHITELISTED_PLAYER", "拒绝核销非 QA 合成白名单账号的待核对捐献事务：" + txId);
        }
        if (!ledger.resolveDonationTx(txId, debited)) {
            return C4Result.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
        }
        GoalMetadata goal = goalsById.get(tx.goalId());
        if (debited && ledger.isChapterCompleted(C4_CHAPTER_ID)) {
            return finishCredit(goal, tx.amount(), "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=true", tx.player());
        }
        return new C4Result(true, ledger.isChapterCompleted(C4_CHAPTER_ID), false,
                "RECONCILED", "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=" + debited,
                tx.goalId(), debited ? tx.amount() : 0, ledger.goalCount(C4_CHAPTER_ID, tx.goalId()),
                goal != null ? goal.target() : 0);
    }

    // ------------------------------------------------------------------ Stage 2: read-only relay facility

    public FacilityPrecheck precheckRelayVerify(UUID player, String world, int bx, int by, int bz, long nowEpochMs) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。"));
        }
        if (!ledger.isChapterOpen(C4_CHAPTER_ID)) {
            return new FacilityPrecheck(false, null, ActionResult.denied("CHAPTER_NOT_OPEN", "第 4 章当前未处于开放状态。"));
        }
        GoalMetadata goal = goalsById.get(GOAL_VERIFY_RELAY_FACILITY);
        if (goal == null || !ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
            return new FacilityPrecheck(false, null, ActionResult.denied("STAGE_NOT_OPEN", "当前阶段未开放中继设施核验（需先完成第 1 阶段）。"));
        }
        Long prev = lastFacilityVerifyEpochMs.get(player);
        if (prev != null && (nowEpochMs - prev) < Era1C1Engine.FACILITY_VERIFY_COOLDOWN_MS) {
            return new FacilityPrecheck(false, null, ActionResult.denied("THROTTLED", "核验操作过于频繁，请 2 秒后重试。"));
        }
        lastFacilityVerifyEpochMs.put(player, nowEpochMs);

        FacilityScope centerClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (centerClaim.kind() == ScopeKind.FOREIGN_CLAIM) {
            return new FacilityPrecheck(false, null, ActionResult.denied("FOREIGN_PRIVATE_CLAIM", "禁止在他人私有领地内核验中继设施。"));
        }
        if (centerClaim.kind() == ScopeKind.OWN_CLAIM) {
            return new FacilityPrecheck(true, centerClaim, null);
        }
        String relaySiteId = goal.siteRefs().get(0);
        SiteRef relayRef = frozenC4.relevantSites().get(relaySiteId);
        if (relayRef != null && world.equals(relayRef.worldName())
                && distSq(bx + 0.5, by, bz + 0.5, relayRef.x(), relayRef.y(), relayRef.z())
                        <= Era1C1Engine.PUBLIC_ZONE_RADIUS * Era1C1Engine.PUBLIC_ZONE_RADIUS) {
            return new FacilityPrecheck(true, FacilityScope.publicZone(relaySiteId), null);
        }
        return new FacilityPrecheck(false, null, ActionResult.denied(
                "UNREGISTERED_LOCATION", "请在已登记中继设施公共区域或本人合法领地内执行只读核验。"));
    }

    public boolean columnMatchesRelayScope(FacilityScope scope, String world, int bx, int by, int bz, UUID player) {
        if (scope == null) return false;
        FacilityScope colClaim = territoryPolicy.claimScopeAt(world, bx, by, bz, player);
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return colClaim.kind() == ScopeKind.OWN_CLAIM && scope.scopeId().equals(colClaim.scopeId());
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            if (colClaim.kind() != ScopeKind.UNCLAIMED) return false;
            SiteRef ref = frozenC4.relevantSites().get(scope.scopeId());
            return ref != null && world.equals(ref.worldName())
                    && distSq(bx + 0.5, by, bz + 0.5, ref.x(), ref.y(), ref.z())
                            <= Era1C1Engine.PUBLIC_ZONE_RADIUS * Era1C1Engine.PUBLIC_ZONE_RADIUS;
        }
        return false;
    }

    public C4Result completeRelayVerify(
            UUID player,
            FacilityScope verifiedScope,
            String world,
            int bx, int by, int bz,
            Map<String, Integer> sameScopeBlockCounts) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C4Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (verifiedScope == null
                || (verifiedScope.kind() != ScopeKind.OWN_CLAIM && verifiedScope.kind() != ScopeKind.PUBLIC_ZONE)) {
            return C4Result.denied("INVALID_SCOPE", "无效的核验权属范围。");
        }
        GoalMetadata goal = goalsById.get(GOAL_VERIFY_RELAY_FACILITY);
        if (goal == null || !ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
            return C4Result.denied("STAGE_NOT_OPEN", "当前阶段未开放中继设施核验。");
        }
        Map<String, Integer> counts = sameScopeBlockCounts == null ? Map.of() : sameScopeBlockCounts;
        for (int value : counts.values()) {
            if (value < 0) {
                return C4Result.denied("INVALID_BLOCK_COUNTS", "只读核验计数不可为负数。");
            }
        }
        List<String> missing = new ArrayList<>();
        for (var req : goal.facilityComponents().entrySet()) {
            int have = counts.getOrDefault(req.getKey(), 0);
            if (have < req.getValue()) {
                missing.add(req.getKey() + " " + have + "/" + req.getValue());
            }
        }
        if (!missing.isEmpty()) {
            return C4Result.denied("MISSING_COMPONENTS", "同一权属范围内中继设施未齐备，缺少：" + String.join("、", missing));
        }
        String receipt = "c4:facility:" + goal.goalId() + ":" + world + ":" + bx + ":" + by + ":" + bz;
        int credited = ledger.creditObservation(C4_CHAPTER_ID, goal.goalId(), player, receipt, 1);
        if (credited <= 0) {
            return C4Result.denied("DUPLICATE_OR_BLOCKED", "中继设施核验已登记或当前进度写入被阻塞。");
        }
        return finishCredit(goal, credited, "中继设施功能组合现场只读核验通过！", player);
    }

    // ------------------------------------------------------------------ Stage 2: async Electric Furnace team order

    /**
     * Async-safe snapshot queue handoff. This method performs NO ledger/world/player access and
     * never fabricates an operator; it only appends the immutable Slimefun snapshot. It returns
     * false when the bounded queue is full or the snapshot is obviously incomplete.
     */
    public boolean enqueueAsyncMachineSnapshot(AsyncMachineSnapshot snapshot) {
        if (!validSnapshotShape(snapshot)) return false;
        return pendingMachineSnapshots.offer(snapshot);
    }

    public int pendingMachineSnapshotCount() {
        return pendingMachineSnapshots.size();
    }

    /**
     * Main-thread processing of all queued async snapshots. Every snapshot is resolved against an
     * explicitly registered team-owned facility; missing/invalid ownership or an unregistered
     * machine is an explicit blocking result and never writes progress. The queue is drained even
     * when blocked so stale events cannot be replayed later.
     */
    public List<C4Result> processPendingTeamOrders(Map<String, TeamFacilityRegistration> registrationsByFacilityKey) {
        List<C4Result> results = new ArrayList<>();
        AsyncMachineSnapshot snapshot;
        while ((snapshot = pendingMachineSnapshots.poll()) != null) {
            TeamFacilityRegistration registration = registrationsByFacilityKey == null
                    ? null
                    : registrationsByFacilityKey.get(snapshot.facilityCoordKey());
            results.add(processTeamOrderSnapshot(snapshot, registration));
        }
        return List.copyOf(results);
    }

    /**
     * Direct main-thread entry used by Root after a verified handoff. Still requires a real
     * immutable async snapshot and explicit team facility registration; it cannot be invoked with
     * raw player command arguments or without ownership evidence.
     */
    public C4Result onTeamProductionSnapshot(
            AsyncMachineSnapshot snapshot,
            TeamFacilityRegistration registration) {
        return processTeamOrderSnapshot(snapshot, registration);
    }

    private C4Result processTeamOrderSnapshot(
            AsyncMachineSnapshot snapshot,
            TeamFacilityRegistration registration) {
        if (!validSnapshotShape(snapshot)) {
            return C4Result.denied("INVALID_MACHINE_SNAPSHOT", "异步机器快照字段不完整/越界，已显式阻塞。");
        }
        if (!ledger.isChapterOpen(C4_CHAPTER_ID)) {
            return C4Result.denied("CHAPTER_NOT_OPEN", "第 4 章当前未处于开放状态。");
        }
        GoalMetadata goal = goalsById.get(GOAL_TEAM_FURNACE_ORDER);
        if (goal == null) {
            return C4Result.denied("GOAL_MISSING", "冻结 C4 缺少团队生产订单目标。");
        }
        if (ledger.goalCount(C4_CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C4Result.denied("ALREADY_CREDITED", "团队生产订单已计入，禁止重复成功快照。");
        }
        if (!ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
            return C4Result.denied("STAGE_NOT_OPEN", "团队生产订单当前未开放或已完成。");
        }
        if (ledger.isPaused()
                || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C4Result.denied("LEDGER_BLOCKED", "账本当前暂停或存在待核对事务，机器产出暂不可计入。");
        }
        String primaryWorld = primaryC4WorldUnchecked();
        if (primaryWorld != null && !primaryWorld.equals(snapshot.worldName())) {
            return C4Result.denied("WRONG_WORLD", "机器快照世界与第 4 章冻结世界不匹配。");
        }
        if (goal.slimefunMachineId() == null
                || !goal.slimefunMachineId().equals(snapshot.machineSlimefunId())) {
            return C4Result.denied("WRONG_MACHINE", "机器 ID 与冻结订单不一致：" + snapshot.machineSlimefunId());
        }
        if (!validOutputItemId(snapshot.outputItemId())) {
            return C4Result.denied("INVALID_MACHINE_OUTPUT", "机器产出物品无效/为空气：" + snapshot.outputItemId());
        }
        String problem = teamRegistrationProblem(registration, snapshot, goal);
        if (problem != null) {
            return C4Result.denied(problem, teamProblemMessage(problem, snapshot, registration));
        }
        String receipt = "c4:teamorder:" + goal.goalId() + ":" + snapshot.facilityCoordKey()
                + ":" + snapshot.observedEpochMs();
        if (receipt.length() > 128) {
            return C4Result.denied("INVALID_MACHINE_SNAPSHOT", "机器快照回执键超出账本上限。");
        }
        int credited = ledger.creditObservation(
                C4_CHAPTER_ID, goal.goalId(), registration.teamRepresentative(), receipt, 1);
        if (credited <= 0) {
            return C4Result.denied("DUPLICATE_OR_BLOCKED", "该机器成功快照已计入或当前写入被阻塞。");
        }
        return finishCredit(goal, credited,
                "团队电力熔炉真实产出订单已计入（团队=" + registration.teamId()
                        + "，登记代表=" + registration.teamRepresentative()
                        + "；非异步操作者/附近玩家猜测）。", registration.teamRepresentative());
    }

    /**
     * C4 候选版本（era1_p3_balance_v2）的原版公共炉替代路线。只有在新的独立候选门开启时才可调用；
     * electric route 保持原逻辑不变。两条路线共用同一个冻结目标，目标 target=1，因此任一先成功即关闭
     * 另一条路线的计分（ledger.isGoalOpen=false），不存在重复计分。
     */
    public C4Result onVanillaFurnaceOrderVerified(
            Era1C4VanillaFurnacePolicy.VerifiedOrder order,
            boolean candidateGateOpen) {
        if (!candidateGateOpen) {
            return C4Result.denied("CANDIDATE_GATE_CLOSED", "原版公共炉候选路线未开启（新版本门关闭）。");
        }
        if (order == null || !Era1C4VanillaFurnacePolicy.ROUTE_ID.equals(order.routeId())
                || !Era1C4VanillaFurnacePolicy.CANDIDATE_VERSION.equals(order.candidateVersion())
                || order.siteId() == null || !order.siteId().startsWith(Era1C4VanillaFurnacePolicy.SITE_ID_PREFIX)) {
            return C4Result.denied("INVALID_FURNACE_EVIDENCE", "原版炉产出证据不完整或版本/登记站点不符。");
        }
        Era1C4VanillaFurnacePolicy.Recipe recipe =
                Era1C4VanillaFurnacePolicy.recipe(order.inputMaterial(), order.outputMaterial());
        if (recipe == null || order.batches() != Era1C4VanillaFurnacePolicy.REQUIRED_BATCHES
                || order.outputAmount() != order.batches()
                || order.outputAmount() != recipe.expectedOutput()
                || order.outputAmount() > Era1C4VanillaFurnacePolicy.MAX_OUTPUT_AMOUNT
                || order.eventId() == null || order.eventId().isBlank()
                || order.furnaceKey() == null || order.world() == null
                || !order.furnaceKey().equals(order.world() + ":" + order.furnaceX() + ":" + order.furnaceY() + ":" + order.furnaceZ())) {
            return C4Result.denied("INVALID_FURNACE_EVIDENCE", "原版炉配方/批次/输出数量/登记坐标/事件 ID 不在上限或完整性范围内。");
        }
        if (!actorPolicy.allowsSharedContributionIdentity(order.representative())
                || !actorPolicy.allowsSharedContributionIdentity(order.extractor())) {
            return C4Result.denied("NON_WHITELISTED_PARTICIPANT", "原版炉订单代表或取出者不在隔离 QA 白名单内。");
        }
        String primaryWorld = primaryC4WorldUnchecked();
        if (primaryWorld == null || !primaryWorld.equals(order.world())) {
            return C4Result.denied("WRONG_WORLD", "原版炉证据世界与第 4 章冻结世界不匹配。");
        }
        if (!ledger.isChapterOpen(C4_CHAPTER_ID)) {
            return C4Result.denied("CHAPTER_NOT_OPEN", "第 4 章当前未处于开放状态。");
        }
        GoalMetadata goal = goalsById.get(GOAL_TEAM_FURNACE_ORDER);
        if (goal == null) {
            return C4Result.denied("GOAL_MISSING", "冻结 C4 缺少团队生产订单目标。");
        }
        if (ledger.goalCount(C4_CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C4Result.denied("ALREADY_CREDITED", "团队生产订单已计入（任一真实路线成功一次后不可重复计分）。");
        }
        if (!ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
            return C4Result.denied("STAGE_NOT_OPEN", "团队生产订单当前未开放或已完成。");
        }
        if (ledger.isPaused()
                || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C4Result.denied("LEDGER_BLOCKED", "账本当前暂停或存在待核对事务，原版炉产出暂不可计入。");
        }
        String receipt = order.ledgerEventId();
        if (receipt.length() > 128) {
            return C4Result.denied("INVALID_FURNACE_EVIDENCE", "原版炉回执键超出账本上限。");
        }
        int credited = ledger.creditObservation(
                C4_CHAPTER_ID, goal.goalId(), order.representative(), receipt, 1);
        if (credited <= 0) {
            return C4Result.denied("DUPLICATE_OR_BLOCKED", "该原版炉完成证据已计入或当前写入被阻塞。");
        }
        return finishCredit(goal, credited,
                "团队原版公共炉真实产出订单已计入（站点=" + order.siteId() + "，团队=" + order.teamId()
                        + "，登记代表=" + order.representative() + "，取出者=" + order.extractor()
                        + "；8 批真实熔炼与取出完整见证，同一目标仅成功一次）。",
                order.representative());
    }

    private String teamRegistrationProblem(
            TeamFacilityRegistration registration,
            AsyncMachineSnapshot snapshot,
            GoalMetadata goal) {
        if (registration == null) return "TEAM_OWNERSHIP_UNVERIFIED";
        if (!registration.facilityKey().equals(snapshot.facilityCoordKey())) return "FACILITY_MISMATCH";
        if (registration.worldName() == null || !registration.worldName().equals(snapshot.worldName())
                || registration.x() != snapshot.blockX()
                || registration.y() != snapshot.blockY()
                || registration.z() != snapshot.blockZ()) {
            return "FACILITY_MISMATCH";
        }
        if (registration.slimefunMachineId() == null
                || !registration.slimefunMachineId().equals(snapshot.machineSlimefunId())
                || goal.slimefunMachineId() == null
                || !goal.slimefunMachineId().equals(registration.slimefunMachineId())) {
            return "FACILITY_MISMATCH";
        }
        if (registration.teamId() == null
                || registration.teamId().isBlank()
                || !registration.teamId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            return "TEAM_OWNERSHIP_UNVERIFIED";
        }
        if (registration.teamRepresentative() == null) {
            return "TEAM_OWNERSHIP_UNVERIFIED";
        }
        Set<UUID> members = registration.teamMembers();
        if (members == null || members.isEmpty() || members.size() > SeasonDefenseReceipt.MAX_PARTICIPANTS) {
            return "TEAM_OWNERSHIP_UNVERIFIED";
        }
        for (UUID member : members) {
            if (member == null) return "TEAM_OWNERSHIP_UNVERIFIED";
        }
        if (!members.contains(registration.teamRepresentative())) {
            return "TEAM_OWNERSHIP_UNVERIFIED";
        }
        for (UUID member : members) {
            if (!actorPolicy.allowsSharedContributionIdentity(member)) {
                return "NON_WHITELISTED_PARTICIPANT";
            }
        }
        return null;
    }

    private static String teamProblemMessage(
            String problem,
            AsyncMachineSnapshot snapshot,
            TeamFacilityRegistration registration) {
        return switch (problem) {
            case "FACILITY_MISMATCH" -> "机器位置/机器 ID/团队登记与冻结订单不一致，已显式阻塞。";
            case "NON_WHITELISTED_PARTICIPANT" -> "团队登记代表不在隔离 QA 白名单内，已显式阻塞。";
            default -> "未找到与该机器坐标匹配的显式团队设施所有权；禁止从附近玩家或异步事件猜测个人归因。"
                    + "（快照=" + (snapshot == null ? "-" : snapshot.facilityCoordKey())
                    + "，团队=" + (registration == null ? "-" : registration.teamId()) + "）";
        };
    }

    private static boolean validSnapshotShape(AsyncMachineSnapshot snapshot) {
        return snapshot != null
                && snapshot.worldName() != null
                && !snapshot.worldName().isBlank()
                && snapshot.worldName().length() <= 64
                && snapshot.machineSlimefunId() != null
                && !snapshot.machineSlimefunId().isBlank()
                && snapshot.machineSlimefunId().length() <= 64
                && snapshot.outputItemId() != null
                && !snapshot.outputItemId().isBlank()
                && snapshot.outputItemId().length() <= 128
                && snapshot.outputAmount() > 0
                && snapshot.outputAmount() <= MAX_MACHINE_OUTPUT_AMOUNT
                && snapshot.observedEpochMs() > 0L;
    }

    private static boolean validOutputItemId(String outputItemId) {
        if (outputItemId == null) return false;
        String normalized = outputItemId.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty() || normalized.length() > 128
                || !normalized.matches("[A-Z0-9_.:-]+")) {
            return false;
        }
        String tail = normalized.contains(":")
                ? normalized.substring(normalized.lastIndexOf(':') + 1)
                : normalized;
        return !tail.isEmpty() && !AIR_LIKE_MATERIALS.contains(tail);
    }

    // ------------------------------------------------------------------ Stage 3: Root-controlled defense receipt

    public DefenseOutcome onDefenseSuccess(
            SeasonDefenseReceipt receipt,
            DefenseReceiptAuthority authority) {
        if (receipt == null) {
            return defenseDenied("INVALID_DEFENSE_RECEIPT", "缺少站防成功回执。");
        }
        if (authority == null) {
            return defenseDenied("DEFENSE_AUTHORITY_REQUIRED", "缺少 Root 受控站防 authority，拒绝回执。");
        }
        if (!ledger.isChapterOpen(C4_CHAPTER_ID) && !ledger.isChapterCompleted(C4_CHAPTER_ID)) {
            return defenseDenied("CHAPTER_NOT_OPEN", "第 4 章当前未处于开放状态。");
        }
        GoalMetadata goal = goalsById.get(GOAL_DEFENSE_HOLD);
        if (goal == null) {
            return defenseDenied("GOAL_MISSING", "冻结 C4 缺少站防目标。");
        }
        if (ledger.goalCount(C4_CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return defenseDenied("ALREADY_CREDITED", "站防目标已计入成功回执，禁止重复或同一事件叠发。");
        }
        if (!ledger.isChapterOpen(C4_CHAPTER_ID) || !ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
            return defenseDenied("STAGE_NOT_OPEN", "站防目标当前未开放或已完成。");
        }
        if (!goal.goalId().equals(receipt.chapterGoalId())) {
            return defenseDenied("WRONG_GOAL", "回执目标不是第 4 章冻结站防目标：" + receipt.chapterGoalId());
        }
        boolean siteBinding;
        try { siteBinding = authority.verifySiteBinding(receipt, expectedDefenseSiteId, expectedDefenseSiteWorld); }
        catch (RuntimeException ex) { siteBinding = false; }
        if (!siteBinding) {
            return defenseDenied("WRONG_SITE", "回执站点与冻结站防站点不匹配：" + receipt.siteId());
        }
        if (!expectedDefenseSiteWorld.equals(receipt.world())
                || (primaryC4WorldUnchecked() != null && !primaryC4WorldUnchecked().equals(receipt.world()))) {
            return defenseDenied("WRONG_WORLD", "回执世界与冻结站防世界不匹配：" + receipt.world());
        }
        for (UUID participant : receipt.participants()) {
            if (!actorPolicy.allowsSharedContributionIdentity(participant)) {
                return defenseDenied("NON_WHITELISTED_PARTICIPANT", "回执包含非 QA 白名单参与者：" + participant);
            }
        }
        for (UUID killer : receipt.mobKills().values()) {
            if (!receipt.participants().contains(killer)) {
                return defenseDenied("INVALID_KILL_EVIDENCE", "存在不属于回执参与者的击杀证据：" + killer);
            }
        }
        if (ledger.isPaused()
                || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return defenseDenied("LEDGER_BLOCKED", "账本当前暂停或存在待核对事务/时代推进，站防回执暂不可计入。");
        }
        boolean leaseVerified;
        try {
            leaseVerified = authority != null && authority.verifyDefenseLease(receipt);
        } catch (RuntimeException ex) {
            leaseVerified = false;
        }
        if (!leaseVerified) {
            return defenseDenied("DEFENSE_LEASE_UNVERIFIED",
                    "未通过根受控站防租约/真实成功事件核验，显式阻塞且不设置任何进度。");
        }
        UUID optionalActor = topKiller(receipt);
        if (optionalActor == null) {
            return defenseDenied("INVALID_DEFENSE_RECEIPT", "回执没有可归因的真实击杀者。");
        }
        int credited = ledger.creditSharedDefenseContribution(C4_CHAPTER_ID, receipt);
        if (credited <= 0) {
            return defenseDenied("DUPLICATE_OR_BLOCKED", "同一站防成功事件已计入或当前进度写入被阻塞。");
        }
        ActionResult main = new ActionResult(true, ledger.isChapterCompleted(C4_CHAPTER_ID), false,
                "OK", "根受控真实站防成功回执已按真实击杀权重计入（事件 " + receipt.eventId()
                        + "，共享目标 target=1，未丢弃队友击杀成绩）。", goal.goalId(), credited,
                ledger.goalCount(C4_CHAPTER_ID, goal.goalId()), goal.target());

        GoalMetadata optionalGoal = goalsById.get(GOAL_OPT_ZERO_CORE_DAMAGE);
        if (optionalGoal == null) {
            return new DefenseOutcome(main,
                    ActionResult.denied("OPTIONAL_GOAL_ABSENT", "冻结 C4 未包含可选零核心损伤目标。"),
                    false, "");
        }
        if (ledger.goalCount(C4_CHAPTER_ID, optionalGoal.goalId()) >= optionalGoal.target()) {
            return new DefenseOutcome(main,
                    ActionResult.denied("ALREADY_CREDITED", "可选零核心损伤目标已计入。"),
                    false, "");
        }
        if (!ledger.isGoalOpen(C4_CHAPTER_ID, optionalGoal.goalId())) {
            return new DefenseOutcome(main,
                    ActionResult.denied("OPTIONAL_NOT_OPEN", "可选零核心损伤目标当前未开放。"),
                    false, "");
        }
        if (receipt.coreBreached()) {
            return new DefenseOutcome(main,
                    ActionResult.denied("OPTIONAL_CORE_BREACHED", "核心已侵入，可选零损伤条件不计。"),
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
                    ActionResult.denied("OPTIONAL_CORE_NOT_PROVEN",
                            "核心虽未 breach，但缺少根受控可证明的零损伤证据；可选目标显式阻塞，不自动发放。"),
                    true, "OPTIONAL_CORE_NOT_PROVEN");
        }
        String optionalKey = "c4:defopt:" + optionalGoal.goalId() + ":" + receipt.eventId();
        int optionalCredited = ledger.creditObservation(
                C4_CHAPTER_ID, optionalGoal.goalId(), optionalActor, optionalKey, 1);
        if (optionalCredited <= 0) {
            return new DefenseOutcome(main,
                    ActionResult.denied("OPTIONAL_CREDIT_REFUSED", "可选零核心损伤目标写入被阻塞或已计入。"),
                    true, "OPTIONAL_CREDIT_REFUSED");
        }
        ActionResult optional = new ActionResult(true, false, false, "OK",
                "根受控零核心损伤证明通过，可选目标已计入。", optionalGoal.goalId(), optionalCredited,
                ledger.goalCount(C4_CHAPTER_ID, optionalGoal.goalId()), optionalGoal.target());
        return new DefenseOutcome(main, optional, false, "");
    }

    private DefenseOutcome defenseDenied(String code, String message) {
        return new DefenseOutcome(
                ActionResult.denied(code, message),
                ActionResult.denied("NOT_EVALUATED", "主站防未成功，可选核心条件不计。"),
                false, "MAIN_DEFENSE_NOT_SUCCESSFUL");
    }

    /** Optional target (weight 0) attribution still uses a real killer, never a zero-kill participant. */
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

    // ------------------------------------------------------------------ Era confirmation boundary

    /**
     * Cold-restart / crash-gap recovery ONLY for the safe era advance REQUEST. It never applies
     * difficulty, never confirms an era and never opens C5. Idempotent: an existing REQUESTED /
     * APPLYING / RECONCILIATION transition is left untouched.
     */
    public C4Result recoverEraAdvanceRequest(UUID applicant) {
        if (!actorPolicy.allowsSharedContributionIdentity(applicant)) {
            return C4Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 测试白名单内。");
        }
        if (!ledger.isChapterCompleted(C4_CHAPTER_ID)) {
            return C4Result.denied("CHAPTER_NOT_COMPLETED", "第 4 章尚未完成，不得请求时代推进。");
        }
        EraRequestOutcome era = requestEraAdvanceIfPending(applicant);
        GoalMetadata confirm = goalsById.get(GOAL_CONFIRM_OUTPOST);
        return new C4Result(false, true, era.requested(), era.code(), era.message(),
                GOAL_CONFIRM_OUTPOST, 0, ledger.goalCount(C4_CHAPTER_ID, GOAL_CONFIRM_OUTPOST),
                confirm != null ? confirm.target() : 1);
    }

    private C4Result finishCredit(GoalMetadata goal, int delta, String message, UUID applicant) {
        int newCount = ledger.goalCount(C4_CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(C4_CHAPTER_ID);
        boolean eraRequested = false;
        String finalMessage = message;
        if (completed) {
            EraRequestOutcome era = requestEraAdvanceIfPending(applicant);
            eraRequested = era.requested();
            if (!eraRequested) {
                finalMessage = message + " [C4 已完成；时代推进请求未发出：" + era.code() + "；" + era.message() + "]";
            }
        }
        return new C4Result(true, completed, eraRequested, "OK", finalMessage,
                goal.goalId(), delta, newCount, goal.target());
    }

    private EraRequestOutcome requestEraAdvanceIfPending(UUID applicant) {
        if (!ledger.isChapterCompleted(C4_CHAPTER_ID)) {
            return new EraRequestOutcome(false, "CHAPTER_NOT_COMPLETED", "第 4 章尚未完成。");
        }
        if (ledger.currentEra() != 0) {
            return new EraRequestOutcome(false, "ERA_NOT_ELIGIBLE",
                    "当前时代不是 Era I（era=0），拒绝重复请求。");
        }
        if (ledger.eraTransitionState() != EraTransitionState.NONE) {
            return new EraRequestOutcome(false, "ERA_ADVANCE_ALREADY_ACTIVE",
                    "时代推进事务已存在（" + ledger.eraTransitionState() + "），未重复请求。");
        }
        if (ledger.isPaused()
                || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()) {
            return new EraRequestOutcome(false, "LEDGER_BLOCKED", "账本暂停或存在待核对事务。");
        }
        if (!ledger.isEraReadyToAdvance()) {
            return new EraRequestOutcome(false, "ERA_NOT_READY", "Era I 四章尚未全部完成。");
        }
        if (applicant == null) {
            return new EraRequestOutcome(false, "INVALID_APPLICANT", "缺少时代推进申请人。");
        }
        if (eraAdvanceTrigger == null) {
            return new EraRequestOutcome(false, "ERA_ADVANCE_TRIGGER_UNWIRED",
                    "未接入 SeasonEraTransitionAdapter.requestAdvance，显式阻塞等待 Root 安全接线。");
        }
        try {
            TransitionResult result = eraAdvanceTrigger.requestAdvance(applicant);
            boolean requested = result != null && result.code() == TransitionOutcomeCode.REQUESTED;
            return new EraRequestOutcome(requested,
                    requested ? "ERA_ADVANCE_REQUESTED" : "ERA_ADVANCE_NOT_ACCEPTED",
                    requested
                            ? "C4 已完成，已仅发起时代推进 REQUESTED（未应用难度、未开启 C5）。"
                            : ("时代推进请求未被接受：" + (result == null ? "null" : result.code() + " " + result.detail())));
        } catch (RuntimeException ex) {
            return new EraRequestOutcome(false, "ERA_ADVANCE_TRIGGER_ERROR",
                    "时代推进请求桥接异常：" + ex.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ Helpers and UI metadata

    public GoalMetadata resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        GoalMetadata exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == OperationKind.DELIVER) return exact;
        String mapped = switch (norm) {
            case "copper", "copper_ingot" -> GOAL_DELIVER_COPPER_INGOT;
            case "redstone", "redstone_dust" -> GOAL_DELIVER_REDSTONE;
            case "iron", "iron_ingot" -> GOAL_DELIVER_IRON_INGOT;
            case "glass" -> GOAL_DELIVER_GLASS;
            case "torch", "torches" -> GOAL_DELIVER_TORCH;
            default -> null;
        };
        return mapped == null ? null : goalsById.get(mapped);
    }

    public static String shortDonateAlias(String goalId) {
        return switch (goalId) {
            case GOAL_DELIVER_COPPER_INGOT -> "copper";
            case GOAL_DELIVER_REDSTONE -> "redstone";
            case GOAL_DELIVER_IRON_INGOT -> "iron";
            case GOAL_DELIVER_GLASS -> "glass";
            case GOAL_DELIVER_TORCH -> "torches";
            default -> goalId;
        };
    }

    public static String goalDisplayName(String goalId) {
        return switch (goalId) {
            case GOAL_NPC_START -> "向信号站终端领取第一束信号任务";
            case GOAL_RECON_NODES -> "逐个现场勘察三处 P1 故障节点";
            case GOAL_DELIVER_COPPER_INGOT -> "提交中继铜锭";
            case GOAL_DELIVER_REDSTONE -> "提交中继红石粉";
            case GOAL_DELIVER_IRON_INGOT -> "提交中继铁锭";
            case GOAL_DELIVER_GLASS -> "提交中继玻璃";
            case GOAL_DELIVER_TORCH -> "提交中继火把";
            case GOAL_VERIFY_RELAY_FACILITY -> "核验中继设施功能组合";
            case GOAL_TEAM_FURNACE_ORDER -> "提交团队电力熔炉生产订单";
            case GOAL_DEFENSE_HOLD -> "守卫应急信号哨站";
            case GOAL_CONFIRM_OUTPOST -> "向信号站终端确认应急哨站";
            case GOAL_OPT_ZERO_CORE_DAMAGE -> "【可选】核心零损伤守卫";
            default -> goalId;
        };
    }

    public static String siteDisplayName(String siteRefId) {
        return switch (siteRefId == null ? "" : siteRefId) {
            case LANDMARK_DOCK_BARREL -> "既有 P1 码头木桶";
            case LANDMARK_EAST_CAMP_A -> "既有 P1 东营地 A";
            case LANDMARK_EAST_CAMP_B -> "既有 P1 东营地 B";
            default -> siteRefId == null ? "-" : siteRefId;
        };
    }

    public List<GoalMetadata> currentlyOpenC4Goals() {
        if (!ledger.isChapterOpen(C4_CHAPTER_ID)) return List.of();
        List<GoalMetadata> out = new ArrayList<>();
        for (GoalMetadata goal : frozenC4.chapter().goals()) {
            if (ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
                out.add(goal);
            }
        }
        return List.copyOf(out);
    }

    public String primaryC4World() {
        return primaryC4WorldUnchecked();
    }

    private String primaryC4WorldUnchecked() {
        GoalMetadata start = goalsById == null ? null : goalsById.get(GOAL_NPC_START);
        if (start != null && !start.siteRefs().isEmpty()) {
            SiteRef ref = frozenC4.relevantSites().get(start.siteRefs().get(0));
            if (ref != null) return ref.worldName();
        }
        for (GoalMetadata goal : frozenC4.chapter().goals()) {
            if (goal.operationKind() == OperationKind.NPC_INTERACT && !goal.siteRefs().isEmpty()) {
                SiteRef ref = frozenC4.relevantSites().get(goal.siteRefs().get(0));
                if (ref != null) return ref.worldName();
            }
        }
        return null;
    }

    private GoalMetadata findOpenGoalByOp(OperationKind kind) {
        for (GoalMetadata goal : frozenC4.chapter().goals()) {
            if (goal.operationKind() == kind && ledger.isGoalOpen(C4_CHAPTER_ID, goal.goalId())) {
                return goal;
            }
        }
        return null;
    }

    private static GoalMetadata requireGoal(
            Map<String, GoalMetadata> goals,
            String goalId,
            OperationKind expected,
            String description) {
        GoalMetadata goal = goals.get(goalId);
        if (goal == null || goal.operationKind() != expected) {
            throw refused("frozen C4 lacks " + description + " (" + goalId + ")");
        }
        return goal;
    }

    private SiteRef requireFrozenSite(String siteRefId, String description) {
        SiteRef ref = frozenC4.relevantSites().get(siteRefId);
        if (ref == null || ref.worldName() == null || ref.worldName().isBlank()
                || ref.x() == null || ref.y() == null || ref.z() == null) {
            throw refused("frozen C4 " + description + " is missing world/coordinates: " + siteRefId);
        }
        return ref;
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED_PREFIX + detail);
    }

    private static boolean finite(double... values) {
        for (double value : values) {
            if (!Double.isFinite(value)) return false;
        }
        return true;
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2;
        double dy = y1 - y2;
        double dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }
}

