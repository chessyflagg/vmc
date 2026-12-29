package io.wasteland.progression.era3;

import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import io.wasteland.progression.era3.Era3C9Evidence.FacilityComponent;
import io.wasteland.progression.era3.Era3C9Evidence.FacilitySnapshot;
import io.wasteland.progression.era3.Era3C9Evidence.MachineFinishSnapshot;
import io.wasteland.progression.era3.Era3C9Evidence.NpcInteraction;
import io.wasteland.progression.era3.Era3C9Evidence.TeamFacilityRegistration;
import io.wasteland.progression.era3.Era3C9Models.C9Goal;
import io.wasteland.progression.era3.Era3C9Models.C9Site;
import io.wasteland.progression.era3.Era3C9Models.Era3C9Content;
import io.wasteland.progression.era3.Era3C9Models.GoalOperation;
import io.wasteland.progression.era3.Era3C9OpenGate.OpenProof;
import io.wasteland.progression.era3.Era3C9OpenGate.PriorSiteCheck;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/**
 * Deterministic, pure-Java stage engine for the isolated Era III C9 ("工业化生产") slice.
 *
 * <p>The engine consumes ONLY frozen C9 content strictly decoded from the existing {@link SeasonLedger}
 * ({@link Era3C9Catalog#decodeFromLedger(SeasonLedger)}). It never opens chapters, never opens C10, never
 * grants rewards, never invents a second ledger and never reads mutable external JSON. Every action requires
 * the explicit QA / Era III native-difficulty proof produced by callers on the primary thread; a proof
 * object supplied by tests is only a synthetic fixture, never real native proof.
 *
 * <p>Persistent semantics use only existing ledger mechanisms:
 * <ul>
 *   <li>Stage 1: exact injected persisted engineer NPC id + UUID + real player proximity; then a read-only
 *       atomic Slimefun industrial line snapshot ({@code ENERGY_REGULATOR}, {@code ELECTRIC_DUST_WASHER},
 *       {@code ELECTRIC_INGOT_FACTORY} on one energy network inside one authorized hub scope).</li>
 *   <li>Stage 2: four exact two-phase material deliveries (iron 40 / copper 32 / gold 16 / redstone 32)
 *       through the ledger's reserve-debit-resolve transaction; the engine never mutates inventory.</li>
 *   <li>Stage 3: two independent team production orders ({@code ELECTRIC_DUST_WASHER} x6,
 *       {@code ELECTRIC_INGOT_FACTORY} x6). Async Slimefun finish events are copied to immutable snapshots
 *       ({@code AsyncMachineOperationFinishEvent} only) and only queued; main-thread processing must match
 *       a Root-verified concrete recipe (exact input + output multisets) for that exact machine AND an
 *       explicitly registered team facility. The native event has no operator field, so each completed batch
 *       is attributed ONLY to the registered team representative. Optional {@code OIL_PUMP} read-only check
 *       is non-blocking. Missing native recipe configuration is explicitly blocked ({@code RECIPE_NOT_VERIFIED}).</li>
 *   <li>Stage 4: 48 coal delivery, then engineer sign-off ONLY after every mandatory prerequisite is complete
 *       and a fresh read-only snapshot re-confirms the industrial facility chain still exists. The ledger
 *       atomically settles C9; C10 is explicitly NOT opened and no reward is issued.</li>
 * </ul>
 */
public final class Era3C9Engine {
    public static final double NPC_PROXIMITY_RADIUS = Era1C1Engine.NPC_PROXIMITY_RADIUS;
    public static final double HUB_ZONE_RADIUS = Era1C1Engine.PUBLIC_ZONE_RADIUS;
    public static final int MAX_PENDING_MACHINE_SNAPSHOTS = Era3C9Models.MAX_PENDING_MACHINE_SNAPSHOTS;
    public static final String REQUIRED_EVENT_SOURCE = Era3C9Models.EVENT_SOURCE;

    private static final String REFUSED_PREFIX = "ERA3_C9_REFUSED: ";
    private static final int MAX_COORD = 30_000_000;

    public record C9Result(
            boolean credited,
            boolean chapterCompleted,
            String code,
            String message,
            String goalId,
            int delta,
            int newCount,
            int target) {
        public static C9Result denied(String code, String message) {
            return new C9Result(false, false, code, message, "", 0, 0, 0);
        }
    }

    private record Problem(String code, String message) {}

    private final SeasonLedger ledger;
    private final Era3C9Content frozenC9;
    private final Map<String, C9Goal> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final Era3C9RecipePolicy recipePolicy;
    private final BlockingQueue<MachineFinishSnapshot> pendingMachineSnapshots =
            new ArrayBlockingQueue<>(MAX_PENDING_MACHINE_SNAPSHOTS);

    public Era3C9Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, Era3C9RecipePolicy.denyAll());
    }

    public Era3C9Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, Era3C9RecipePolicy recipePolicy) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.recipePolicy = recipePolicy == null ? Era3C9RecipePolicy.denyAll() : recipePolicy;
        this.frozenC9 = Era3C9Catalog.decodeFromLedger(ledger);
        Map<String, C9Goal> mapped = new LinkedHashMap<>();
        for (C9Goal g : frozenC9.goals()) mapped.put(g.goalId(), g);
        this.goalsById = Collections.unmodifiableMap(mapped);
        for (String required : List.of(
                Era3C9Models.GOAL_NPC_BRIEF, Era3C9Models.GOAL_VERIFY_INDUSTRIAL_LINE,
                Era3C9Models.GOAL_DELIVER_IRON_INGOT, Era3C9Models.GOAL_DELIVER_COPPER_INGOT,
                Era3C9Models.GOAL_DELIVER_GOLD_INGOT, Era3C9Models.GOAL_DELIVER_REDSTONE,
                Era3C9Models.GOAL_TEAM_WASHER_ORDER, Era3C9Models.GOAL_TEAM_INGOT_FACTORY_ORDER,
                Era3C9Models.GOAL_DELIVER_COAL_BATCH, Era3C9Models.GOAL_CHAIN_SIGNOFF,
                Era3C9Models.GOAL_OPT_OIL_PUMP_VERIFY)) {
            if (!goalsById.containsKey(required)) {
                throw refused("frozen C9 content is missing required goal: " + required);
            }
        }
        if (engineerSite() == null || hubSite() == null) {
            throw refused("frozen C9 content is missing explicit fixture sites");
        }
        if (!ledger.isChapterCompleted(8) || !ledger.hasFrozenContentBinding(8)) {
            throw refused("C9 engine requires genuine completed C8 with frozen content binding");
        }
        PriorSiteCheck prior = Era3C9OpenGate.checkPriorSites(ledger, frozenC9);
        if (!prior.ok()) {
            throw refused("prior station freeze mismatch: " + prior.code() + " " + prior.message());
        }
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED_PREFIX + detail);
    }

    public SeasonLedger ledger() { return ledger; }
    public Era3C9Content frozenC9() { return frozenC9; }
    public Map<String, C9Goal> c9GoalsById() { return goalsById; }
    public TerritoryPolicy territoryPolicy() { return territoryPolicy; }
    public Era3C9RecipePolicy recipePolicy() { return recipePolicy; }
    public C9Site engineerSite() { return frozenC9.sites().get(Era3C9Models.ENGINEER_SITE_ID); }
    public C9Site hubSite() { return frozenC9.sites().get(Era3C9Models.HUB_SITE_ID); }
    public String primaryWorld() { return frozenC9.worldName(); }
    public String engineerNpcId() { return frozenC9.engineerNpcId(); }
    public UUID engineerNpcUuid() { return frozenC9.engineerNpcUuid(); }

    public List<C9Goal> currentlyOpenC9Goals() {
        if (!ledger.isChapterOpen(Era3C9Models.CHAPTER_ID)) return List.of();
        List<C9Goal> out = new ArrayList<>();
        for (C9Goal g : frozenC9.goals()) {
            if (ledger.isGoalOpen(Era3C9Models.CHAPTER_ID, g.goalId())) out.add(g);
        }
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------ stage 1 / stage 4 NPC

    /** Records the stage-1 engineer brief only. Stage-4 sign-off requires {@link #onChainSignoff}. */
    public C9Result onNpcInteract(UUID player, NpcInteraction evidence, OpenProof proof) {
        C9Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C9Result access = checkAccess(proof);
        if (access != null) return access;

        C9Goal goal = goalsById.get(Era3C9Models.GOAL_NPC_BRIEF);
        if (goal == null || goal.operationKind() != GoalOperation.NPC_INTERACT) {
            return C9Result.denied("GOAL_MISSING", "冻结第 9 章缺少营地工程师报到目标。");
        }
        if (ledger.goalCount(Era3C9Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C9Result.denied("ALREADY_CREDITED", "营地工程师工业化生产报到已登记。");
        }
        if (!ledger.isGoalOpen(Era3C9Models.CHAPTER_ID, goal.goalId())) {
            return C9Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可向营地工程师报到。");
        }
        Problem npcProblem = validateNpc(evidence);
        if (npcProblem != null) return C9Result.denied(npcProblem.code(), npcProblem.message());

        String receipt = npcReceipt(goal.goalId(), Era3C9Models.ENGINEER_SITE_ID);
        if (ledger.hasEventDedupKey(receipt)) {
            return C9Result.denied("ALREADY_CREDITED", "营地工程师报到节点已登记。");
        }
        C9Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("营地工程师报到节点已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已向营地工程师领取工业化生产任务。");
    }

    /**
     * Final sign-off. Requires the persisted engineer NPC (id + UUID), every mandatory prerequisite, and a
     * fresh same-scope/same-network read-only snapshot re-confirming the industrial facility chain still
     * exists. Optional oil pump verification is not required (never blocks completion).
     */
    public C9Result onChainSignoff(
            UUID player,
            NpcInteraction npcEvidence,
            FacilitySnapshot industrialLineSnapshot,
            OpenProof proof) {
        C9Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C9Result access = checkAccess(proof);
        if (access != null) return access;

        C9Goal goal = goalsById.get(Era3C9Models.GOAL_CHAIN_SIGNOFF);
        if (goal == null || goal.operationKind() != GoalOperation.NPC_INTERACT) {
            return C9Result.denied("GOAL_MISSING", "冻结第 9 章缺少工业链签收目标。");
        }
        if (ledger.goalCount(Era3C9Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C9Result.denied("ALREADY_CREDITED", "工业化生产线已签收。");
        }
        if (!ledger.isGoalOpen(Era3C9Models.CHAPTER_ID, goal.goalId())) {
            return C9Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可签收工业化生产线。");
        }
        Problem npcProblem = validateNpc(npcEvidence);
        if (npcProblem != null) return C9Result.denied(npcProblem.code(), npcProblem.message());

        List<String> missing = new ArrayList<>();
        for (C9Goal g : frozenC9.goals()) {
            if (!g.mandatory() || g.goalId().equals(Era3C9Models.GOAL_CHAIN_SIGNOFF)) continue;
            if (ledger.goalCount(Era3C9Models.CHAPTER_ID, g.goalId()) < g.target()) {
                missing.add(goalDisplayName(g.goalId()));
            }
        }
        if (!missing.isEmpty()) {
            return C9Result.denied("PREREQUISITES_INCOMPLETE",
                    "仍有前置目标未真实完成，不能签收：" + String.join("、", missing));
        }
        C9Goal lineGoal = goalsById.get(Era3C9Models.GOAL_VERIFY_INDUSTRIAL_LINE);
        if (lineGoal == null) {
            return C9Result.denied("GOAL_MISSING", "冻结第 9 章缺少工业设施链核验目标。");
        }
        if (industrialLineSnapshot == null) {
            return C9Result.denied("INVALID_ARGUMENT", "缺少签收前工业设施链只读快照。");
        }
        if (!primaryWorld().equals(industrialLineSnapshot.worldName())) {
            return C9Result.denied("WRONG_WORLD", "签收快照世界与第 9 章冻结世界不匹配。");
        }
        Problem facilityProblem = validateFacilitySnapshot(player, lineGoal, industrialLineSnapshot);
        if (facilityProblem != null) {
            return C9Result.denied(facilityProblem.code(),
                    "签收前工业设施链复核未通过：" + facilityProblem.message());
        }

        C9Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String receipt = npcReceipt(goal.goalId(), Era3C9Models.ENGINEER_SITE_ID);
        if (ledger.hasEventDedupKey(receipt)) {
            return C9Result.denied("ALREADY_CREDITED", "工业化生产线签收节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("工业化生产线签收已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已向营地工程师签收工业化生产线（设施链重新确认存在）。");
    }

    private Problem validateNpc(NpcInteraction evidence) {
        if (evidence == null) return new Problem("INVALID_ARGUMENT", "缺少 NPC 交互证据。");
        if (!evidence.registeredInNpcManager()) {
            return new Problem("UNREGISTERED_NPC", "该 NPC 未在 FancyNpcs 管理器中真实登记。");
        }
        if (!engineerNpcId().equals(evidence.npcId())) {
            return new Problem("UNLINKED_NPC", "该 NPC 标识与第 9 章绑定的营地工程师不匹配（禁止同名冒充）。");
        }
        if (evidence.npcUuid() == null || !engineerNpcUuid().equals(evidence.npcUuid())) {
            return new Problem("UNLINKED_NPC_UUID", "该 NPC UUID 与第 9 章绑定的持久营地工程师不匹配（禁止同名冒充）。");
        }
        C9Site site = engineerSite();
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

    // ------------------------------------------------------------------ stage 1 / 3 read-only facility verification

    public C9Result onVerifyFacility(UUID player, String goalId, FacilitySnapshot snapshot, OpenProof proof) {
        C9Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C9Result access = checkAccess(proof);
        if (access != null) return access;

        C9Goal goal = goalId == null ? null : goalsById.get(goalId.trim());
        if (goal == null || goal.operationKind() != GoalOperation.FACILITY_VERIFY
                || (!Era3C9Models.GOAL_VERIFY_INDUSTRIAL_LINE.equals(goal.goalId())
                && !Era3C9Models.GOAL_OPT_OIL_PUMP_VERIFY.equals(goal.goalId()))) {
            return C9Result.denied("UNKNOWN_GOAL", "未知的第 9 章设施只读核验目标：" + goalId);
        }
        if (ledger.goalCount(Era3C9Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C9Result.denied("ALREADY_CREDITED", "该设施核验目标已登记。");
        }
        if (!ledger.isGoalOpen(Era3C9Models.CHAPTER_ID, goal.goalId())) {
            return C9Result.denied("STAGE_NOT_OPEN", "当前阶段未开放该设施只读核验。");
        }
        Problem problem = validateFacilitySnapshot(player, goal, snapshot);
        if (problem != null) return C9Result.denied(problem.code(), problem.message());

        C9Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String siteRef = goal.siteRefs().get(0);
        String receipt = facilityReceipt(goal.goalId(), siteRef);
        if (ledger.hasEventDedupKey(receipt)) {
            return C9Result.denied("ALREADY_CREDITED", "该设施核验节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("该设施核验已登记或当前进度写入被阻塞。");
        String message = Era3C9Models.GOAL_VERIFY_INDUSTRIAL_LINE.equals(goal.goalId())
                ? "工业设施线核验通过：能源调节器、洗矿机与铸锭设备位于同一能源网络与同一许可范围。"
                : "可选核验通过：登记范围内已有油泵（只读，不阻塞主线）。";
        return finishCredit(goal, credited, message);
    }

    private Problem validateFacilitySnapshot(UUID player, C9Goal goal, FacilitySnapshot snapshot) {
        if (snapshot == null) return new Problem("INVALID_ARGUMENT", "缺少设施只读快照。");
        if (goal.siteRefs().isEmpty()) return new Problem("GOAL_MISSING", "冻结设施目标缺少站点引用。");
        String siteRef = goal.siteRefs().get(0);
        C9Site hub = frozenC9.sites().get(siteRef);
        if (hub == null) return new Problem("GOAL_MISSING", "冻结设施目标缺少显式枢纽站点。");
        if (!primaryWorld().equals(snapshot.worldName()) || !hub.worldName().equals(snapshot.worldName())) {
            return new Problem("WRONG_WORLD", "设施快照世界与第 9 章冻结世界不匹配。");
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
            if (component == null || !Era3C9Models.validItemToken(component.machineId())) {
                return new Problem("INVALID_COMPONENT", "设施组件 ID 无效。");
            }
            if (!positions.add(component.blockKey())) {
                return new Problem("DUPLICATE_COMPONENT_POSITION", "同一方块位置不能被重复计为多个设施组件。");
            }
            if (!withinHubZone(snapshot.worldName(), component.x(), component.y(), component.z(), hub)) {
                return new Problem("OUTSIDE_HUB", "设施组件不在已登记的西部公用营地工业区（12 格内）。");
            }
            if (!componentMatchesScope(scope, snapshot.worldName(),
                    component.x(), component.y(), component.z(), player, hub)) {
                return new Problem("LICENSE_UNVERIFIED", "设施组件的许可权属与快照范围不一致，禁止跨领地拼接。");
            }
        }

        if (!goal.slimefunComponents().isEmpty()) {
            boolean requireSingleNetwork = goal.slimefunComponents().size() > 1;
            Set<String> networks = new TreeSet<>();
            for (String required : goal.slimefunComponents()) {
                boolean present = false;
                for (FacilityComponent component : components) {
                    if (!required.equals(component.machineId())) continue;
                    present = true;
                    if (requireSingleNetwork) {
                        if (!component.networkId().matches("[A-Za-z0-9_.:-]{1,64}")) {
                            return new Problem("NETWORK_UNVERIFIED", "工业线设施组件缺少可核验的能源网络标识。");
                        }
                        networks.add(component.networkId());
                    }
                }
                if (!present) {
                    return new Problem("MISSING_FACILITY_COMPONENTS",
                            "同一许可范围内工业设施未齐备，缺少：" + componentDisplayName(required));
                }
            }
            if (requireSingleNetwork && networks.size() != 1) {
                return new Problem("NETWORK_MISMATCH",
                        "能源调节器、洗矿机与铸锭设备不在同一能源网络，拒绝核验。");
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 2 / stage 4 safe donations

    public C9Result onDonate(
            UUID player,
            String goalSelector,
            Integer requestedAmountOrNull,
            DonationInventoryGateway inventory,
            OpenProof proof) {
        C9Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C9Result access = checkAccess(proof);
        if (access != null) return access;
        if (inventory == null) return C9Result.denied("INVALID_ARGUMENT", "缺少安全捐献背包网关。");

        C9Goal goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return C9Result.denied("UNKNOWN_GOAL", "未找到第 9 章可交付目标：" + goalSelector);
        }
        if (!ledger.isGoalOpen(Era3C9Models.CHAPTER_ID, goal.goalId())) {
            return C9Result.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        C9Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;

        int remaining = goal.target() - ledger.goalCount(Era3C9Models.CHAPTER_ID, goal.goalId());
        if (remaining <= 0) return C9Result.denied("GOAL_COMPLETE", "该交付目标已满额。");
        int have = inventory.countPlainMaterial(player, goal.itemMaterial());
        if (have <= 0) {
            return C9Result.denied("INSUFFICIENT_ITEMS",
                    "背包中缺少可提交的原版 " + goal.itemMaterial() + "（忽略带自定义元数据物品）。");
        }
        int requested = requestedAmountOrNull == null ? Math.min(have, remaining) : requestedAmountOrNull;
        if (requested <= 0) return C9Result.denied("INVALID_AMOUNT", "提交数量必须为正整数。");
        int offer = Math.min(Math.min(have, requested), remaining);

        String txId = "c9-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt;
        try {
            reservedOpt = ledger.reserveDonationTx(
                    txId, Era3C9Models.CHAPTER_ID, goal.goalId(), player, offer);
        } catch (RuntimeException ex) {
            return C9Result.denied("LEDGER_FAULT", "交付预留写入异常，未扣除物品，请核对账本。");
        }
        if (reservedOpt.isEmpty()) {
            return C9Result.denied("RESERVE_REFUSED", "无法预留交付事务（目标已满、已暂停或锁定）。");
        }
        PendingDonationTx reserved = reservedOpt.get();
        boolean debited;
        try {
            debited = inventory.debitAndSave(player, goal.itemMaterial(), reserved.amount());
        } catch (UncertainDebitException ex) {
            return C9Result.denied("UNCERTAIN_PENDING",
                    "扣物或保存结果不确定，事务 " + reserved.txId() + " 已保留挂起等待管理员核对，未自动重试。");
        }
        if (!debited) {
            try {
                if (!ledger.resolveDonationTx(reserved.txId(), false)) {
                    return C9Result.denied("LEDGER_FAULT", "取消交付预留时账本状态不一致，请管理员核对。");
                }
            } catch (RuntimeException ex) {
                return C9Result.denied("LEDGER_FAULT", "取消交付预留时账本异常，未计分，请管理员核对。");
            }
            return C9Result.denied("DEBIT_ABORTED", "扣物前背包已变化，已安全取消预留且未扣物。");
        }
        try {
            if (!ledger.resolveDonationTx(reserved.txId(), true)) {
                return C9Result.denied("COMMIT_FAILED", "交付提交核销失败，等待管理员核对。");
            }
        } catch (RuntimeException ex) {
            return C9Result.denied("COMMIT_FAILED", "交付提交写入异常，物品已扣除但计分未确认，等待管理员核对。");
        }
        return finishCredit(goal, reserved.amount(),
                "已交付 " + goalDisplayName(goal.goalId()) + " +" + reserved.amount());
    }

    public C9Result reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return C9Result.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (tx.chapterId() != Era3C9Models.CHAPTER_ID) {
            return C9Result.denied("WRONG_CHAPTER", "该待核对事务不属于第 9 章：" + txId);
        }
        if (!SeasonPluginGate.isQaMutationWhitelistedPlayer(tx.player())) {
            return C9Result.denied("NON_WHITELISTED_PLAYER",
                    "拒绝核销非 QA 合成白名单账号的待核对捐献事务：" + txId);
        }
        C9Goal goal = goalsById.get(tx.goalId());
        if (goal == null || goal.operationKind() != GoalOperation.DELIVER) {
            return C9Result.denied("WRONG_GOAL", "该待核对事务不是第 9 章交付目标：" + txId);
        }
        try {
            if (!ledger.resolveDonationTx(txId, debited)) {
                return C9Result.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return C9Result.denied("LEDGER_FAULT", "捐献事务核销异常，等待管理员核对：" + txId);
        }
        if (debited) {
            return finishCredit(goal, tx.amount(),
                    "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=true");
        }
        return new C9Result(true, ledger.isChapterCompleted(Era3C9Models.CHAPTER_ID), "RECONCILED",
                "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=false",
                tx.goalId(), 0, ledger.goalCount(Era3C9Models.CHAPTER_ID, tx.goalId()), goal.target());
    }

    public C9Goal resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        C9Goal exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == GoalOperation.DELIVER) return exact;
        String mapped = switch (norm) {
            case "iron", "iron_ingot" -> Era3C9Models.GOAL_DELIVER_IRON_INGOT;
            case "copper", "copper_ingot" -> Era3C9Models.GOAL_DELIVER_COPPER_INGOT;
            case "gold", "gold_ingot" -> Era3C9Models.GOAL_DELIVER_GOLD_INGOT;
            case "redstone", "redstone_dust" -> Era3C9Models.GOAL_DELIVER_REDSTONE;
            case "coal", "coal_batch" -> Era3C9Models.GOAL_DELIVER_COAL_BATCH;
            default -> null;
        };
        return mapped == null ? null : goalsById.get(mapped);
    }

    // ------------------------------------------------------------------ stage 3 real Slimefun production

    public static boolean validMachineSnapshotShape(MachineFinishSnapshot snapshot) {
        if (snapshot == null) return false;
        if (snapshot.worldName().isEmpty() || snapshot.worldName().length() > 64) return false;
        String machine = snapshot.machineSlimefunId();
        if (!Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER.equals(machine)
                && !Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY.equals(machine)) return false;
        if (!REQUIRED_EVENT_SOURCE.equals(snapshot.eventSource())) return false;
        if (snapshot.eventToken().isEmpty() || snapshot.eventToken().length() > 64
                || !snapshot.eventToken().matches("[A-Za-z0-9_.:-]{1,64}")) return false;
        if (snapshot.observedEpochMs() <= 0L) return false;
        if (Math.abs((long) snapshot.blockX()) > MAX_COORD
                || Math.abs((long) snapshot.blockY()) > MAX_COORD
                || Math.abs((long) snapshot.blockZ()) > MAX_COORD) return false;
        if (!validRecipeList(snapshot.recipeInputs()) || !validRecipeList(snapshot.recipeOutputs())) return false;
        return true;
    }

    private static boolean validRecipeList(List<RecipeItem> items) {
        if (items == null || items.isEmpty() || items.size() > Era3C9Models.MAX_RECIPE_ITEMS) return false;
        TreeMap<String, Integer> totals = new TreeMap<>();
        for (RecipeItem item : items) {
            if (item == null || !Era3C9Models.validItemToken(item.itemId())
                    || item.amount() <= 0 || item.amount() > Era3C9Models.MAX_ITEM_AMOUNT) return false;
            String id = item.itemId().trim().toUpperCase(Locale.ROOT);
            long sum = (long) totals.getOrDefault(id, 0) + item.amount();
            if (sum > Era3C9Models.MAX_ITEM_AMOUNT) return false;
            totals.put(id, (int) sum);
        }
        return !totals.isEmpty();
    }

    /**
     * Async-safe handoff boundary. Performs NO Bukkit/world/ledger/player access and never guesses an
     * operator; it only validates immutable shape and appends to the bounded queue. A snapshot alone
     * never changes progress.
     */
    public boolean enqueueAsyncMachineSnapshot(MachineFinishSnapshot snapshot) {
        if (!validMachineSnapshotShape(snapshot)) return false;
        return pendingMachineSnapshots.offer(snapshot);
    }

    public int pendingMachineSnapshotCount() {
        return pendingMachineSnapshots.size();
    }

    /** Main-thread processing of queued snapshots against explicit team facility registrations. */
    public List<C9Result> processPendingTeamOrders(
            Map<String, TeamFacilityRegistration> registrationsByFacilityKey,
            OpenProof proof) {
        Map<String, TeamFacilityRegistration> regs = registrationsByFacilityKey == null
                ? Map.of() : registrationsByFacilityKey;
        List<C9Result> results = new ArrayList<>();
        MachineFinishSnapshot snapshot;
        while ((snapshot = pendingMachineSnapshots.poll()) != null) {
            TeamFacilityRegistration registration = regs.get(snapshot.facilityCoordKey());
            results.add(onTeamProductionSnapshot(snapshot, registration, proof));
        }
        return List.copyOf(results);
    }

    /** Direct main-thread entry after the service verified world/chunk/block storage and ownership. */
    public C9Result onTeamProductionSnapshot(
            MachineFinishSnapshot snapshot,
            TeamFacilityRegistration registration,
            OpenProof proof) {
        C9Result access = checkAccess(proof);
        if (access != null) return access;
        if (snapshot == null) {
            return C9Result.denied("INVALID_MACHINE_EVIDENCE", "缺少真实机器完成事件证据，已显式阻塞。");
        }
        C9Goal goal;
        if (Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER.equals(snapshot.machineSlimefunId())) {
            goal = goalsById.get(Era3C9Models.GOAL_TEAM_WASHER_ORDER);
        } else if (Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY.equals(snapshot.machineSlimefunId())) {
            goal = goalsById.get(Era3C9Models.GOAL_TEAM_INGOT_FACTORY_ORDER);
        } else {
            return C9Result.denied("WRONG_MACHINE", "机器 ID 不属于第 9 章工业团队订单。");
        }
        if (goal == null || goal.operationKind() != GoalOperation.TEAM_PRODUCTION_ORDER) {
            return C9Result.denied("GOAL_MISSING", "冻结第 9 章缺少对应的工业团队订单目标。");
        }
        if (ledger.goalCount(Era3C9Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C9Result.denied("ALREADY_CREDITED", "该工业团队订单已计入，禁止重复成功操作。");
        }
        if (!ledger.isGoalOpen(Era3C9Models.CHAPTER_ID, goal.goalId())) {
            return C9Result.denied("STAGE_NOT_OPEN", "该工业团队订单当前未开放或阶段未到。");
        }
        if (!validMachineSnapshotShape(snapshot)) {
            return C9Result.denied("INVALID_MACHINE_EVIDENCE",
                    "机器事件字段不完整/越界或不是合法原生 AsyncMachineOperationFinishEvent 完成事件，已显式阻塞。");
        }
        if (!primaryWorld().equals(snapshot.worldName())) {
            return C9Result.denied("WRONG_WORLD", "机器快照世界与第 9 章冻结世界不匹配。");
        }
        if (goal.slimefunMachineId() == null || !goal.slimefunMachineId().equals(snapshot.machineSlimefunId())) {
            return C9Result.denied("WRONG_MACHINE", "机器 ID 与冻结工业订单不一致：" + snapshot.machineSlimefunId());
        }
        C9Site hub = hubSite();
        if (!withinHubZone(snapshot.worldName(), snapshot.blockX(), snapshot.blockY(), snapshot.blockZ(), hub)) {
            return C9Result.denied("OUTSIDE_HUB", "机器位置不在已登记的西部公用营地工业区（12 格内）。");
        }
        Problem registrationProblem = validateRegistration(snapshot, registration, goal, hub);
        if (registrationProblem != null) {
            return C9Result.denied(registrationProblem.code(), registrationProblem.message());
        }
        if (!recipePolicy.configured(snapshot.machineSlimefunId())) {
            return C9Result.denied("RECIPE_NOT_VERIFIED",
                    "未注入该机器的 Root 已验证具体配方清单，真实事件显式阻塞（不伪造配方 ID）。");
        }
        Optional<Era3C9RecipePolicy.Recipe> matched = recipePolicy.match(
                snapshot.machineSlimefunId(), snapshot.recipeInputs(), snapshot.recipeOutputs());
        if (matched.isEmpty()) {
            return C9Result.denied("RECIPE_MISMATCH",
                    "机器输入的原料与产出不符合已登记的具体配方（禁止空转、低耗材、调换或搬运输出重复计分）。");
        }
        String receipt = productionReceipt(snapshot.eventToken());
        if (ledger.hasEventDedupKey(receipt)
                || ledger.hasEventDedupKey(legacyC5ProductionReceipt(snapshot.eventToken()))
                || ledger.hasEventDedupKey(legacyC6CoalReceipt(snapshot.eventToken()))) {
            return C9Result.denied("DUPLICATE_OPERATION",
                    "该真实机器 operation 已在第 9 章或前置章节登记，禁止重复或跨章复用旧回执。");
        }
        C9Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, registration.teamRepresentative(), receipt, 1);
        if (credited <= 0) return creditDenied("该机器成功证据已计入或当前进度写入被阻塞。");
        return finishCredit(goal, credited,
                "真实工业机器完成事件已计入（机器=" + machineDisplayName(snapshot.machineSlimefunId())
                        + "，配方=" + matched.get().canonicalKey()
                        + "，团队=" + registration.teamId()
                        + "，登记代表=" + registration.teamRepresentative()
                        + "；不猜测异步操作者/在线人数）。");
    }

    private Problem validateRegistration(
            MachineFinishSnapshot snapshot,
            TeamFacilityRegistration registration,
            C9Goal goal,
            C9Site hub) {
        if (registration == null) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED",
                    "未提供与该机器坐标匹配的显式团队登记；禁止从附近玩家、在线人数或异步事件猜测个人归因。");
        }
        if (!primaryWorld().equals(registration.worldName())) {
            return new Problem("WRONG_WORLD", "机器登记世界与第 9 章冻结世界不匹配。");
        }
        if (!registration.facilityKey().equals(snapshot.facilityCoordKey())
                || registration.x() != snapshot.blockX()
                || registration.y() != snapshot.blockY()
                || registration.z() != snapshot.blockZ()
                || !registration.machineSlimefunId().equals(snapshot.machineSlimefunId())
                || goal.slimefunMachineId() == null
                || !goal.slimefunMachineId().equals(registration.machineSlimefunId())) {
            return new Problem("FACILITY_MISMATCH", "机器位置、机器 ID 或团队登记与冻结工业订单不一致，已显式阻塞。");
        }
        if (hub == null || !withinHubZone(registration.worldName(),
                registration.x(), registration.y(), registration.z(), hub)) {
            return new Problem("OUTSIDE_HUB", "机器登记的坐标不在已登记的西部公用营地工业区（12 格内）。");
        }
        if (!registration.teamId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED", "团队标识无效，拒绝无主归因。");
        }
        UUID representative = registration.teamRepresentative();
        Set<UUID> members = registration.teamMembers();
        if (representative == null || members == null || members.isEmpty()
                || members.size() > Era3C9Models.MAX_TEAM_MEMBERS) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED", "团队代表/成员登记不完整，拒绝无主归因。");
        }
        for (UUID member : members) {
            if (member == null) return new Problem("TEAM_OWNERSHIP_UNVERIFIED", "团队成员身份不可为空。");
        }
        if (!members.contains(representative)) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED", "登记代表不在显式团队成员列表中。");
        }
        if (!SeasonPluginGate.isQaMutationWhitelistedPlayer(representative)) {
            return new Problem("NON_WHITELISTED_PARTICIPANT", "团队登记代表不在隔离 QA 白名单内，已显式阻塞。");
        }
        for (UUID member : members) {
            if (!SeasonPluginGate.isQaMutationWhitelistedPlayer(member)) {
                return new Problem("UNAUTHORIZED_TEAM_MEMBER", "团队登记包含不在隔离 QA 白名单内的成员，已显式阻塞。");
            }
        }
        if (!validScope(registration.scope(), Era3C9Models.HUB_SITE_ID)
                || !componentMatchesScope(registration.scope(), registration.worldName(),
                registration.x(), registration.y(), registration.z(), representative, hub)) {
            return new Problem("LICENSE_UNVERIFIED", "机器登记的许可权属与真实领地范围不一致，禁止跨范围拼接。");
        }
        return null;
    }

    // ------------------------------------------------------------------ shared auth / ledger helpers

    private C9Result checkWhitelisted(UUID player) {
        if (!SeasonPluginGate.isQaMutationWhitelistedPlayer(player)) {
            return C9Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。");
        }
        return null;
    }

    private C9Result checkProofAndState(OpenProof proof) {
        if (proof == null) return C9Result.denied("INVALID_ARGUMENT", "缺少隔离 QA 与 Era III 原生难度验证证明。");
        if (!proof.mainThread()) return C9Result.denied("NOT_MAIN_THREAD", "第 9 章动作仅允许在主线程执行。");
        if (!proof.qaC9Authorized()) {
            return C9Result.denied("C9_NOT_AUTHORIZED", "未启用隔离 QA 的第 9 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return C9Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.currentEra() != Era3C9Models.ERA) {
            return C9Result.denied("ERA_NOT_CONFIRMED", "时代尚未确认为第 3 时代（Era III, era=2）。");
        }
        if (ledger.currentDifficulty() != Era3C9Models.ERA) {
            return C9Result.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 Era III 的 2。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era3C9Models.ERA
                || proof.effectiveDifficulty() != Era3C9Models.ERA) {
            return C9Result.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得 Era III 原生难度验证证明（era=2, effectiveDifficulty=2）。");
        }
        if (!ledger.isChapterCompleted(8) || !ledger.hasFrozenContentBinding(8)) {
            return C9Result.denied("C8_NOT_COMPLETED", "第 8 章尚未完整完成或缺少冻结绑定。");
        }
        if (!ledger.isChapterOpen(Era3C9Models.CHAPTER_ID)) {
            return C9Result.denied("CHAPTER_NOT_OPEN", "第 9 章当前未处于开放状态。");
        }
        return null;
    }

    private C9Result checkAccess(OpenProof proof) {
        C9Result basics = checkProofAndState(proof);
        if (basics != null) return basics;
        return ledgerBlocked();
    }

    private C9Result ledgerBlocked() {
        if (ledger.fault().isPresent()) {
            return C9Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C9Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return null;
    }

    private int creditObservationSafe(C9Goal goal, UUID player, String receipt, int amount) {
        try {
            return ledger.creditObservation(Era3C9Models.CHAPTER_ID, goal.goalId(), player, receipt, amount);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private C9Result creditDenied(String message) {
        if (ledger.fault().isPresent()) {
            return C9Result.denied("LEDGER_FAULT", "赛季账本写入异常或处于故障保护状态，未确认计分，请管理员核对。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C9Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return C9Result.denied("DUPLICATE_OR_BLOCKED", message);
    }

    private C9Result finishCredit(C9Goal goal, int delta, String message) {
        int newCount = ledger.goalCount(Era3C9Models.CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(Era3C9Models.CHAPTER_ID);
        String finalMessage = message;
        if (completed) {
            finalMessage = message + " 第 9 章「工业化生产」已完成；不自动开启第 10 章，奖励保持未激活。";
        }
        return new C9Result(true, completed, "OK", finalMessage, goal.goalId(), delta, newCount, goal.target());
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
            FacilityScope scope, String world, int x, int y, int z, UUID player, C9Site hub) {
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

    private static boolean withinHubZone(String world, int x, int y, int z, C9Site hub) {
        if (hub == null || world == null || !hub.worldName().equals(world)) return false;
        return distSq(x + 0.5, y, z + 0.5, hub.x(), hub.y(), hub.z()) <= HUB_ZONE_RADIUS * HUB_ZONE_RADIUS;
    }

    // ------------------------------------------------------------------ stable receipts

    public static String npcReceipt(String goalId, String siteRef) {
        return "c9:npc:" + clean(goalId) + ":" + clean(siteRef);
    }

    public static String facilityReceipt(String goalId, String siteRef) {
        return "c9:facility:" + clean(goalId) + ":" + clean(siteRef);
    }

    public static String productionReceipt(String eventToken) {
        return "c9:prod:" + clean(eventToken);
    }

    /** Prior-chapter receipt keys checked to reject a replayed old C5 production event. */
    public static String legacyC5ProductionReceipt(String eventToken) {
        return "c5:prod:" + clean(eventToken);
    }

    /** Prior-chapter receipt keys checked to reject a replayed old C6 coal operation. */
    public static String legacyC6CoalReceipt(String eventToken) {
        return "c6:coal:" + clean(eventToken);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    // ------------------------------------------------------------------ player-facing concise Chinese labels

    public static String goalDisplayName(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era3C9Models.GOAL_NPC_BRIEF -> "向营地工程师领取工业化生产任务";
            case Era3C9Models.GOAL_VERIFY_INDUSTRIAL_LINE -> "只读核验工业设施线（能源调节器、洗矿机、铸锭设备）";
            case Era3C9Models.GOAL_DELIVER_IRON_INGOT -> "提交铁锭";
            case Era3C9Models.GOAL_DELIVER_COPPER_INGOT -> "提交铜锭";
            case Era3C9Models.GOAL_DELIVER_GOLD_INGOT -> "提交金锭";
            case Era3C9Models.GOAL_DELIVER_REDSTONE -> "提交红石粉";
            case Era3C9Models.GOAL_TEAM_WASHER_ORDER -> "完成洗矿机团队订单";
            case Era3C9Models.GOAL_TEAM_INGOT_FACTORY_ORDER -> "完成铸锭设备团队订单";
            case Era3C9Models.GOAL_DELIVER_COAL_BATCH -> "提交煤炭";
            case Era3C9Models.GOAL_CHAIN_SIGNOFF -> "向营地工程师签收工业化生产线";
            case Era3C9Models.GOAL_OPT_OIL_PUMP_VERIFY -> "【可选】只读核验油泵";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String shortDonateAlias(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era3C9Models.GOAL_DELIVER_IRON_INGOT -> "iron";
            case Era3C9Models.GOAL_DELIVER_COPPER_INGOT -> "copper";
            case Era3C9Models.GOAL_DELIVER_GOLD_INGOT -> "gold";
            case Era3C9Models.GOAL_DELIVER_REDSTONE -> "redstone";
            case Era3C9Models.GOAL_DELIVER_COAL_BATCH -> "coal";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String siteDisplayName(String siteRefId) {
        return switch (siteRefId == null ? "" : siteRefId) {
            case Era3C9Models.ENGINEER_SITE_ID -> Era3C9Models.ENGINEER_DISPLAY;
            case Era3C9Models.HUB_SITE_ID -> Era3C9Models.HUB_DISPLAY;
            default -> siteRefId == null ? "" : siteRefId;
        };
    }

    public static String componentDisplayName(String componentId) {
        return switch (componentId == null ? "" : componentId) {
            case Era3C9Models.MACHINE_ENERGY_REGULATOR -> "能源调节器";
            case Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER -> "洗矿机";
            case Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY -> "铸锭设备";
            case Era3C9Models.MACHINE_OIL_PUMP -> "油泵";
            default -> componentId == null ? "" : componentId;
        };
    }

    public static String machineDisplayName(String machineId) {
        return switch (machineId == null ? "" : machineId) {
            case Era3C9Models.MACHINE_ELECTRIC_DUST_WASHER -> "洗矿机";
            case Era3C9Models.MACHINE_ELECTRIC_INGOT_FACTORY -> "铸锭设备";
            default -> componentDisplayName(machineId);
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
