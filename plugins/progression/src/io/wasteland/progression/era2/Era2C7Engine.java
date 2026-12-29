package io.wasteland.progression.era2;

import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C3Engine;
import io.wasteland.progression.era2.Era2C7Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C7Evidence.FacilityBlock;
import io.wasteland.progression.era2.Era2C7Evidence.FacilitySnapshot;
import io.wasteland.progression.era2.Era2C7Evidence.KillOrigin;
import io.wasteland.progression.era2.Era2C7Evidence.MedicalUse;
import io.wasteland.progression.era2.Era2C7Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C7Evidence.SignoffSnapshot;
import io.wasteland.progression.era2.Era2C7Evidence.SiteVisit;
import io.wasteland.progression.era2.Era2C7Models.C7Goal;
import io.wasteland.progression.era2.Era2C7Models.C7Site;
import io.wasteland.progression.era2.Era2C7Models.C7Track;
import io.wasteland.progression.era2.Era2C7Models.Era2C7Content;
import io.wasteland.progression.era2.Era2C7Models.GoalOperation;
import io.wasteland.progression.era2.Era2C7Models.TrackOperation;
import io.wasteland.progression.era2.Era2C7OpenGate.OpenProof;
import io.wasteland.progression.era2.Era2C7OpenGate.PriorSiteCheck;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonModels.PendingHybridMedicalTx;
import io.wasteland.progression.season.SeasonPluginGate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Deterministic, pure-Java stage engine for the isolated Era II C7 ("工匠与医疗队") slice.
 *
 * <p>The engine consumes ONLY frozen C7 content strictly decoded from the existing {@link SeasonLedger}
 * ({@link Era2C7Catalog#decodeFromLedger(SeasonLedger)}). It never opens chapters, never opens C8, never
 * grants rewards, never invents a second ledger and never reads mutable external JSON. Every action requires
 * the explicit QA/native-difficulty proof produced by callers on the primary thread; a proof object supplied by
 * tests is only a synthetic fixture, never real native proof.
 *
 * <p>Persistent semantics reuse only existing ledger mechanisms:
 * <ul>
 *   <li>Stage 1/4 observations and optional variant sample: {@code creditObservation} with deterministic
 *       receipts and global {@code e.<rawEventId>} deduplication.</li>
 *   <li>Stage 2 deliveries: {@code reserveDonationTx -> gateway debit -> resolveDonationTx}, never direct
 *       inventory mutation by the pure engine and never {@code creditObservation} for donate goals.</li>
 *   <li>Stage 3 hybrid rescue group (target 48): existing two-phase
 *       {@code reserveHybridMedicalTx -> resolveHybridMedicalTx} for medical effective-use (+16) and
 *       {@code creditHybridKill} for verified managed-zombie kills (+3); both lanes share one goal, one cap,
 *       one contribution table and one global event receipt so no event can be double-credited across lanes.</li>
 *   <li>Stage 4 vanilla station: one atomic read-only snapshot with all four vanilla blocks in the same
 *       authorized scope and frozen hub zone; sign-off re-validates a fresh snapshot and the same trusted
 *       MEDIC NPC (exact frozen id + UUID + role), never matching by name.</li>
 * </ul>
 *
 * <p>Native event capture, real NPC/UUID/coordinate binding, read-only world scans and live entry points
 * remain the future Bukkit bridge's responsibility.
 */
public final class Era2C7Engine {
    public static final double NPC_PROXIMITY_RADIUS = Era1C1Engine.NPC_PROXIMITY_RADIUS;
    public static final double SITE_VISIT_RADIUS = Era1C1Engine.OPTIONAL_VISIT_RADIUS;
    public static final double HUB_ZONE_RADIUS = Era1C1Engine.PUBLIC_ZONE_RADIUS;
    public static final long TELEPORT_VISIT_GUARD_MS = Era1C1Engine.TELEPORT_VISIT_GUARD_MS;
    public static final long RECONNECT_VISIT_GUARD_MS = Era1C1Engine.TELEPORT_VISIT_GUARD_MS;
    public static final long COMBAT_RECENCY_TTL_MS = Era1C1Engine.COMBAT_RECENCY_TTL_MS;
    public static final int MIN_COMBAT_DAMAGE_BASIS_POINTS = 5_000;
    public static final int MAX_PENDING_MEDICAL_SNAPSHOTS = 64;
    public static final String HYBRID_KILL_SOURCE_ID = "entity_attack";
    public static final String CODE_MEDICAL_UNOBSERVABLE_PENDING = "MEDICAL_UNOBSERVABLE_PENDING";
    public static final String CODE_MEDICAL_DIFF_UNCERTAIN_PENDING = "MEDICAL_DIFF_UNCERTAIN_PENDING";

    private static final String REFUSED_PREFIX = "ERA2_C7_REFUSED: ";
    private static final int MAX_COORD = 30_000_000;

    public record C7Result(
            boolean credited,
            boolean chapterCompleted,
            String code,
            String message,
            String goalId,
            int delta,
            int newCount,
            int target) {
        public static C7Result denied(String code, String message) {
            return new C7Result(false, false, code, message, "", 0, 0, 0);
        }
    }

    /** Result of phase 1 (durable reservation) of one medical use. */
    public record MedicalUseReservation(boolean reserved, String txId, C7Result denial) {}

    /** Frozen mixed-track contract derived strictly from the frozen C7 JSON. */
    public record HybridTrackContract(int target, int medicalCredit, int medicalMaxEvents,
                                      int killCredit, int killMaxEvents, int current, int remaining,
                                      int medicalEventsStillCreditable, int killEventsStillCreditable) {}

    private record Problem(String code, String message) {}

    private final SeasonLedger ledger;
    private final Era2C7Content frozenC7;
    private final Map<String, C7Goal> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final boolean medicalNativeEnabled;
    private final SeasonActorPolicy actorPolicy;
    private final Map<UUID, Long> lastTeleportEpochMs = new HashMap<>();
    private final Set<UUID> teleportArrivalGuarded = new HashSet<>();
    private final Map<UUID, Long> lastReconnectEpochMs = new HashMap<>();
    private final Set<UUID> reconnectArrivalGuarded = new HashSet<>();
    private final LinkedHashMap<String, MedicalUse> pendingMedicalBefore = new LinkedHashMap<>(16, 0.75f, true);

    public Era2C7Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy) {
        this(ledger, territoryPolicy, false, SeasonActorPolicy.qaOnly());
    }

    public Era2C7Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, boolean medicalNativeEnabled) {
        this(ledger, territoryPolicy, medicalNativeEnabled, SeasonActorPolicy.qaOnly());
    }

    /** P3-109 explicit actor policy constructor; QA callers keep the historical constructors unchanged. */
    public Era2C7Engine(SeasonLedger ledger, TerritoryPolicy territoryPolicy, boolean medicalNativeEnabled,
                        SeasonActorPolicy actorPolicy) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.medicalNativeEnabled = medicalNativeEnabled;
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        this.frozenC7 = Era2C7Catalog.decodeFromLedger(ledger);
        Map<String, C7Goal> mapped = new LinkedHashMap<>();
        for (C7Goal g : frozenC7.goals()) mapped.put(g.goalId(), g);
        this.goalsById = Collections.unmodifiableMap(mapped);
        if (!goalsById.containsKey(Era2C7Models.GOAL_NPC_BRIEF)
                || !goalsById.containsKey(Era2C7Models.GOAL_VISIT_EAST_CAMP_A)
                || !goalsById.containsKey(Era2C7Models.GOAL_JOINT_RESCUE_GROUP)
                || !goalsById.containsKey(Era2C7Models.GOAL_VERIFY_MEDIC_STATION)
                || !goalsById.containsKey(Era2C7Models.GOAL_JOINT_SIGNOFF)
                || !goalsById.containsKey(Era2C7Models.GOAL_OPT_VARIANT_SAMPLE)) {
            throw refused("frozen C7 content is missing required goals");
        }
        if (medicSite() == null || hubSite() == null || eastCampSite() == null) {
            throw refused("frozen C7 content is missing explicit fixture sites");
        }
        if (!ledger.isChapterCompleted(6) || !ledger.hasFrozenContentBinding(6)) {
            throw refused("C7 engine requires genuine completed C6 with frozen content binding");
        }
        PriorSiteCheck prior = Era2C7OpenGate.checkPriorSites(ledger, frozenC7);
        if (!prior.ok()) {
            throw refused("prior station freeze mismatch: " + prior.code() + " " + prior.message());
        }
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED_PREFIX + detail);
    }

    public SeasonLedger ledger() { return ledger; }
    public Era2C7Content frozenC7() { return frozenC7; }
    public Map<String, C7Goal> c7GoalsById() { return goalsById; }
    public TerritoryPolicy territoryPolicy() { return territoryPolicy; }
    public boolean isMedicalNativeEnabled() { return medicalNativeEnabled; }
    public C7Site medicSite() { return frozenC7.sites().get(Era2C7Models.MEDIC_SITE_ID); }
    public C7Site hubSite() { return frozenC7.sites().get(Era2C7Models.HUB_SITE_ID); }
    public C7Site eastCampSite() { return frozenC7.sites().get(Era2C7Models.EAST_CAMP_A_SITE_ID); }
    public String primaryWorld() { return frozenC7.worldName(); }
    public String medicNpcId() { return frozenC7.medicNpcId(); }
    public UUID medicNpcUuid() { return frozenC7.medicNpcUuid(); }

    public List<C7Goal> currentlyOpenC7Goals() {
        if (!ledger.isChapterOpen(Era2C7Models.CHAPTER_ID)) return List.of();
        List<C7Goal> out = new ArrayList<>();
        for (C7Goal g : frozenC7.goals()) {
            if (ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, g.goalId())) out.add(g);
        }
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------ teleport / reconnect guards

    public void recordTeleport(UUID player, long epochMs) {
        if (player != null) lastTeleportEpochMs.put(player, epochMs);
    }

    public void recordTeleportDestination(UUID player, long epochMs, String world, double x, double y, double z) {
        if (player == null) return;
        lastTeleportEpochMs.put(player, epochMs);
        if (withinEastCampVisit(world, x, y, z)) teleportArrivalGuarded.add(player);
        else teleportArrivalGuarded.remove(player);
    }

    public void clearTeleportArrivalIfOutside(UUID player, String world, double x, double y, double z) {
        if (player == null || !teleportArrivalGuarded.contains(player)) return;
        if (!withinEastCampVisit(world, x, y, z)) teleportArrivalGuarded.remove(player);
    }

    public boolean isTeleportArrivalGuarded(UUID player) {
        return player != null && teleportArrivalGuarded.contains(player);
    }

    public void recordReconnect(UUID player, long epochMs) {
        if (player != null) lastReconnectEpochMs.put(player, epochMs);
    }

    public void recordReconnectDestination(UUID player, long epochMs, String world, double x, double y, double z) {
        if (player == null) return;
        lastReconnectEpochMs.put(player, epochMs);
        if (withinEastCampVisit(world, x, y, z)) reconnectArrivalGuarded.add(player);
        else reconnectArrivalGuarded.remove(player);
    }

    public void clearReconnectArrivalIfOutside(UUID player, String world, double x, double y, double z) {
        if (player == null || !reconnectArrivalGuarded.contains(player)) return;
        if (!withinEastCampVisit(world, x, y, z)) reconnectArrivalGuarded.remove(player);
    }

    public boolean isReconnectArrivalGuarded(UUID player) {
        return player != null && reconnectArrivalGuarded.contains(player);
    }

    private boolean withinEastCampVisit(String world, double x, double y, double z) {
        C7Site site = eastCampSite();
        if (site == null || world == null || !site.worldName().equals(world)) return false;
        return finite(x, y, z) && distSq(x, y, z, site.x(), site.y(), site.z()) <= SITE_VISIT_RADIUS * SITE_VISIT_RADIUS;
    }

    // ------------------------------------------------------------------ stage 1 / stage 4 NPC

    /** Records the stage-1 medic brief only. Stage-4 sign-off requires {@link #onJointSignoff}. */
    public C7Result onNpcInteract(UUID player, NpcInteraction evidence, OpenProof proof) {
        C7Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C7Result access = checkAccess(proof);
        if (access != null) return access;

        C7Goal goal = goalsById.get(Era2C7Models.GOAL_NPC_BRIEF);
        if (goal == null || goal.operationKind() != GoalOperation.NPC_INTERACT) {
            return C7Result.denied("GOAL_MISSING", "冻结第 7 章缺少战地医官报到目标。");
        }
        if (ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C7Result.denied("ALREADY_CREDITED", "战地医官报到已登记。");
        }
        if (!ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, goal.goalId())) {
            return C7Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可向战地医官报到。");
        }
        Problem npcProblem = validateNpc(evidence);
        if (npcProblem != null) return C7Result.denied(npcProblem.code(), npcProblem.message());

        String receipt = npcReceipt(goal.goalId(), Era2C7Models.MEDIC_SITE_ID);
        if (ledger.hasEventDedupKey(receipt)) {
            return C7Result.denied("ALREADY_CREDITED", "战地医官报到节点已登记。");
        }
        C7Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("战地医官报到节点已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已向战地医官完成联合任务报到：工匠与医疗队。");
    }

    /**
     * Final sign-off. Requires the SAME trusted MEDIC NPC (exact frozen id + UUID + role), every mandatory
     * prerequisite (including the stage-4 station verification) and a fresh valid station facility snapshot.
     */
    public C7Result onJointSignoff(
            UUID player,
            NpcInteraction npcEvidence,
            SignoffSnapshot signoff,
            OpenProof proof) {
        C7Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C7Result access = checkAccess(proof);
        if (access != null) return access;

        C7Goal goal = goalsById.get(Era2C7Models.GOAL_JOINT_SIGNOFF);
        if (goal == null || goal.operationKind() != GoalOperation.NPC_INTERACT) {
            return C7Result.denied("GOAL_MISSING", "冻结第 7 章缺少战地医官联合签收目标。");
        }
        if (ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C7Result.denied("ALREADY_CREDITED", "工匠与医疗队联合签收已登记。");
        }
        if (!ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, goal.goalId())) {
            return C7Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可完成联合签收。");
        }
        Problem npcProblem = validateNpc(npcEvidence);
        if (npcProblem != null) return C7Result.denied(npcProblem.code(), npcProblem.message());

        List<String> missing = new ArrayList<>();
        for (C7Goal g : frozenC7.goals()) {
            if (!g.mandatory() || g.goalId().equals(Era2C7Models.GOAL_JOINT_SIGNOFF)) continue;
            if (ledger.goalCount(Era2C7Models.CHAPTER_ID, g.goalId()) < g.target()) {
                missing.add(goalDisplayName(g.goalId()));
            }
        }
        if (!missing.isEmpty()) {
            return C7Result.denied("PREREQUISITES_INCOMPLETE",
                    "仍有前置目标未真实完成，不能签收：" + String.join("、", missing));
        }
        if (signoff == null) return C7Result.denied("INVALID_ARGUMENT", "缺少签收前战地医疗站真实只读快照。");
        if (!primaryWorld().equals(signoff.worldName())) {
            return C7Result.denied("WRONG_WORLD", "签收快照世界与第 7 章冻结世界不匹配。");
        }
        C7Goal stationGoal = goalsById.get(Era2C7Models.GOAL_VERIFY_MEDIC_STATION);
        if (stationGoal == null) {
            return C7Result.denied("GOAL_MISSING", "冻结第 7 章缺少战地医疗站核验目标。");
        }
        Problem facilityProblem = validateFacilitySnapshot(player, stationGoal, signoff.facility());
        if (facilityProblem != null) {
            return C7Result.denied(facilityProblem.code(),
                    "签收前战地医疗站复核未通过：" + facilityProblem.message());
        }

        C7Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String receipt = npcReceipt(goal.goalId(), Era2C7Models.MEDIC_SITE_ID);
        if (ledger.hasEventDedupKey(receipt)) {
            return C7Result.denied("ALREADY_CREDITED", "工匠与医疗队联合签收节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("联合签收已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已向同一名可信战地医官完成联合签收：工匠与医疗队。");
    }

    private Problem validateNpc(NpcInteraction evidence) {
        if (evidence == null) return new Problem("INVALID_ARGUMENT", "缺少 NPC 交互证据。");
        if (!evidence.registeredInNpcManager()) {
            return new Problem("UNREGISTERED_NPC", "该 NPC 未在 FancyNpcs 管理器中真实登记。");
        }
        if (!medicNpcId().equals(evidence.npcId())) {
            return new Problem("UNLINKED_NPC", "该 NPC 标识与第 7 章绑定的战地医官不匹配（禁止同名冒充）。");
        }
        if (evidence.npcUuid() == null || !medicNpcUuid().equals(evidence.npcUuid())) {
            return new Problem("UNLINKED_NPC_UUID", "该 NPC UUID 与第 7 章绑定的战地医官不匹配（禁止同名冒充）。");
        }
        if (!Era2C7Models.NPC_ROLE_MEDIC.equals(evidence.npcRole())) {
            return new Problem("INVALID_NPC_ROLE", "该 NPC 角色不是第 7 章要求的 MEDIC 战地医官。");
        }
        C7Site site = medicSite();
        if (site == null || !site.worldName().equals(evidence.worldName())) {
            return new Problem("WRONG_WORLD", "NPC 所在世界与冻结医官站点不匹配。");
        }
        if (!finite(evidence.npcX(), evidence.npcY(), evidence.npcZ(),
                evidence.playerX(), evidence.playerY(), evidence.playerZ())) {
            return new Problem("INVALID_POSITION", "NPC 或玩家坐标不可用。");
        }
        if (distSq(evidence.npcX(), evidence.npcY(), evidence.npcZ(), site.x(), site.y(), site.z())
                > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return new Problem("NPC_OUT_OF_SITE", "战地医官位置偏离已登记站点范围。");
        }
        if (distSq(evidence.playerX(), evidence.playerY(), evidence.playerZ(),
                evidence.npcX(), evidence.npcY(), evidence.npcZ())
                > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return new Problem("PLAYER_TOO_FAR", "请靠近战地医官后再交互。");
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 1 natural-walk East Camp A

    public C7Result onVisitEastCampA(UUID player, SiteVisit evidence, OpenProof proof) {
        C7Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C7Result access = checkAccess(proof);
        if (access != null) return access;

        C7Goal goal = goalsById.get(Era2C7Models.GOAL_VISIT_EAST_CAMP_A);
        if (goal == null || goal.operationKind() != GoalOperation.FIELD_NODE_VISIT) {
            return C7Result.denied("GOAL_MISSING", "冻结第 7 章缺少东营地A到访目标。");
        }
        if (ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C7Result.denied("ALREADY_CREDITED", "既有P1东营地A到访已登记。");
        }
        if (!ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, goal.goalId())) {
            return C7Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可登记既有P1东营地A到访。");
        }
        if (evidence == null) return C7Result.denied("INVALID_ARGUMENT", "缺少东营地A到访现场证据。");

        C7Site site = eastCampSite();
        if (site == null || !site.worldName().equals(evidence.worldName())) {
            return C7Result.denied("WRONG_WORLD", "当前世界与冻结既有P1东营地A地标不匹配。");
        }
        if (!finite(evidence.playerX(), evidence.playerY(), evidence.playerZ())) {
            return C7Result.denied("INVALID_POSITION", "玩家坐标不可用。");
        }
        if (evidence.observedEpochMs() <= 0L) {
            return C7Result.denied("INVALID_TIME", "到访时间不可用。");
        }
        if (!evidence.chunkLoaded()) {
            return C7Result.denied("CHUNK_NOT_LOADED", "东营地A区块尚未加载；请步行接近后重试。");
        }
        if (distSq(evidence.playerX(), evidence.playerY(), evidence.playerZ(), site.x(), site.y(), site.z())
                > SITE_VISIT_RADIUS * SITE_VISIT_RADIUS) {
            return C7Result.denied("TOO_FAR", "请实际步行抵达既有P1东营地A现场（6 格内）后再登记。");
        }
        if (evidence.usedCoordCoupon() && goal.restrictions().disallowCoordCouponShortcut()) {
            return C7Result.denied("COORD_COUPON_SHORTCUT", "坐标券捷径不可用于东营地A现场到访。");
        }
        if (evidence.teleportOrReconnectShortcut()) {
            return C7Result.denied("SHORTCUT_REJECTED", "传送或重连直达不能替代自然步行到访东营地A。");
        }
        if (!evidence.naturalWalkObserved()) {
            return C7Result.denied("NATURAL_WALK_UNVERIFIED", "未观察到自然步行到访过程，禁止纸面或捷径登记。");
        }
        if (teleportArrivalGuarded.contains(player)) {
            return C7Result.denied("TELEPORT_ARRIVAL_GUARD",
                    "传送落点不能直接登记东营地A；请步行离开 6 格范围后重新接近。");
        }
        if (reconnectArrivalGuarded.contains(player)) {
            return C7Result.denied("RECONNECT_ARRIVAL_GUARD",
                    "重连落点不能直接登记东营地A；请步行离开 6 格范围后重新接近。");
        }
        Long lastTp = lastTeleportEpochMs.get(player);
        if (lastTp != null && (evidence.observedEpochMs() - lastTp) < TELEPORT_VISIT_GUARD_MS) {
            return C7Result.denied("TELEPORT_SHORTCUT",
                    "刚执行传送后 5 秒内不可直接登记东营地A，请现场步行接近。");
        }
        Long lastReconnect = lastReconnectEpochMs.get(player);
        if (lastReconnect != null && (evidence.observedEpochMs() - lastReconnect) < RECONNECT_VISIT_GUARD_MS) {
            return C7Result.denied("RECONNECT_SHORTCUT",
                    "刚重连后 5 秒内不可直接登记东营地A，请现场步行接近。");
        }
        String receipt = "c7:visit:" + goal.goalId() + ":" + site.refId();
        if (ledger.hasEventDedupKey(receipt)) {
            return C7Result.denied("ALREADY_CREDITED", "既有P1东营地A到访节点已登记。");
        }
        C7Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("东营地A到访节点已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已现场自然步行登记既有P1东营地A：东营地到访 +1。");
    }

    // ------------------------------------------------------------------ stage 2 safe vanilla deliveries

    public C7Result onDonate(
            UUID player,
            String goalSelector,
            Integer requestedAmountOrNull,
            DonationInventoryGateway inventory,
            OpenProof proof) {
        C7Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C7Result access = checkAccess(proof);
        if (access != null) return access;
        if (inventory == null) return C7Result.denied("INVALID_ARGUMENT", "缺少安全捐献背包网关。");

        C7Goal goal = resolveDeliverGoal(goalSelector);
        if (goal == null) {
            return C7Result.denied("UNKNOWN_GOAL", "未找到第 7 章可交付目标：" + goalSelector);
        }
        if (!ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, goal.goalId())) {
            return C7Result.denied("STAGE_NOT_OPEN", "目标 " + goalDisplayName(goal.goalId()) + " 当前未开放或已完成。");
        }
        C7Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;

        int remaining = goal.target() - ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId());
        if (remaining <= 0) return C7Result.denied("GOAL_COMPLETE", "该交付目标已满额。");
        int have = inventory.countPlainMaterial(player, goal.itemMaterial());
        if (have <= 0) {
            return C7Result.denied("INSUFFICIENT_ITEMS",
                    "背包中缺少可提交的原版 " + goal.itemMaterial() + "（忽略带自定义元数据物品）。");
        }
        int requested = requestedAmountOrNull == null ? Math.min(have, remaining) : requestedAmountOrNull;
        if (requested <= 0) return C7Result.denied("INVALID_AMOUNT", "提交数量必须为正整数。");
        int offer = Math.min(Math.min(have, requested), remaining);

        String txId = "c7-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt;
        try {
            reservedOpt = ledger.reserveDonationTx(
                    txId, Era2C7Models.CHAPTER_ID, goal.goalId(), player, offer);
        } catch (RuntimeException ex) {
            return C7Result.denied("LEDGER_FAULT", "交付预留写入异常，未扣除物品，请核对账本。");
        }
        if (reservedOpt.isEmpty()) {
            return C7Result.denied("RESERVE_REFUSED", "无法预留交付事务（目标已满、已暂停或锁定）。");
        }
        PendingDonationTx reserved = reservedOpt.get();
        boolean debited;
        try {
            debited = inventory.debitAndSave(player, goal.itemMaterial(), reserved.amount());
        } catch (UncertainDebitException ex) {
            return C7Result.denied("UNCERTAIN_PENDING",
                    "扣物或保存结果不确定，事务 " + reserved.txId() + " 已保留挂起等待管理员核对，未自动重试。");
        }
        if (!debited) {
            try {
                if (!ledger.resolveDonationTx(reserved.txId(), false)) {
                    return C7Result.denied("LEDGER_FAULT", "取消交付预留时账本状态不一致，请管理员核对。");
                }
            } catch (RuntimeException ex) {
                return C7Result.denied("LEDGER_FAULT", "取消交付预留时账本异常，未计分，请管理员核对。");
            }
            return C7Result.denied("DEBIT_ABORTED", "扣物前背包已变化，已安全取消预留且未扣物。");
        }
        try {
            if (!ledger.resolveDonationTx(reserved.txId(), true)) {
                return C7Result.denied("COMMIT_FAILED", "交付提交核销失败，等待管理员核对。");
            }
        } catch (RuntimeException ex) {
            return C7Result.denied("COMMIT_FAILED", "交付提交写入异常，物品已扣除但计分未确认，等待管理员核对。");
        }
        return finishCredit(goal, reserved.amount(),
                "已交付 " + goalDisplayName(goal.goalId()) + " +" + reserved.amount());
    }

    public C7Result reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return C7Result.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (tx.chapterId() != Era2C7Models.CHAPTER_ID) {
            return C7Result.denied("WRONG_CHAPTER", "该待核对事务不属于第 7 章：" + txId);
        }
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return C7Result.denied("NON_WHITELISTED_PLAYER",
                    "拒绝核销非 QA 合成白名单账号的待核对捐献事务：" + txId);
        }
        C7Goal goal = goalsById.get(tx.goalId());
        if (goal == null || goal.operationKind() != GoalOperation.DELIVER) {
            return C7Result.denied("WRONG_GOAL", "该待核对事务不是第 7 章交付目标：" + txId);
        }
        try {
            if (!ledger.resolveDonationTx(txId, debited)) {
                return C7Result.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return C7Result.denied("LEDGER_FAULT", "捐献事务核销异常，等待管理员核对：" + txId);
        }
        if (debited) {
            return finishCredit(goal, tx.amount(),
                    "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=true");
        }
        return new C7Result(true, ledger.isChapterCompleted(Era2C7Models.CHAPTER_ID), "RECONCILED",
                "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=false",
                tx.goalId(), 0, ledger.goalCount(Era2C7Models.CHAPTER_ID, tx.goalId()), goal.target());
    }

    public C7Goal resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim().toLowerCase(Locale.ROOT);
        C7Goal exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == GoalOperation.DELIVER) return exact;
        String mapped = switch (norm) {
            case "paper" -> Era2C7Models.GOAL_DELIVER_PAPER;
            case "glass_bottle", "glassbottle" -> Era2C7Models.GOAL_DELIVER_GLASS_BOTTLE;
            case "glistering_melon", "glistering_melon_slice", "melon" -> Era2C7Models.GOAL_DELIVER_GLISTERING_MELON;
            case "honey_bottle", "honey" -> Era2C7Models.GOAL_DELIVER_HONEY_BOTTLE;
            case "iron", "iron_ingot" -> Era2C7Models.GOAL_DELIVER_IRON_INGOT;
            default -> null;
        };
        return mapped == null ? null : goalsById.get(mapped);
    }

    // ------------------------------------------------------------------ stage 3 hybrid rescue / clear group

    public HybridTrackContract hybridContract() {
        C7Goal goal = goalsById.get(Era2C7Models.GOAL_JOINT_RESCUE_GROUP);
        int medCredit = 0;
        int killCredit = 0;
        int medMax = 0;
        int killMax = 0;
        for (C7Track t : goal.oneOfTracks()) {
            if (t.operationKind() == TrackOperation.MEDICAL_EFFECTIVE_USE) {
                medCredit = t.creditPerEvent();
                medMax = t.maxEvents();
            } else if (t.operationKind() == TrackOperation.VALID_COMBAT_KILL) {
                killCredit = t.creditPerEvent();
                killMax = t.maxEvents();
            }
        }
        int current = ledger.goalCount(Era2C7Models.CHAPTER_ID, Era2C7Models.GOAL_JOINT_RESCUE_GROUP);
        int remaining = Math.max(0, goal.target() - current);
        return new HybridTrackContract(goal.target(), medCredit, medMax, killCredit, killMax,
                current, remaining,
                medCredit > 0 ? Math.min(medMax, (remaining + medCredit - 1) / medCredit) : 0,
                killCredit > 0 ? Math.min(killMax, (remaining + killCredit - 1) / killCredit) : 0);
    }

    /**
     * Phase 1 of a real medicine use: durably reserves +16 ONLY when the native operator is enabled, the raw
     * native event id is fresh, the evidence is not self-harm/forced infection and the player is verifiably
     * infected before the use.
     */
    public MedicalUseReservation beginMedicalUse(
            UUID player,
            String rawEventId,
            MedicalUse before,
            String world,
            long nowEpochMs,
            OpenProof proof) {
        C7Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return new MedicalUseReservation(false, null, whitelist);
        C7Result access = checkAccess(proof);
        if (access != null) return new MedicalUseReservation(false, null, access);
        if (!medicalNativeEnabled) {
            return new MedicalUseReservation(false, null, C7Result.denied("MEDICAL_NATIVE_OPERATOR_BLOCKED",
                    "真实医疗原生算子未启用/未验收，医疗轨已显式阻塞（不以模拟进度代替）；可通过真实击杀完成联合目标。"));
        }
        C7Goal goal = goalsById.get(Era2C7Models.GOAL_JOINT_RESCUE_GROUP);
        if (goal == null || goal.operationKind() != GoalOperation.ADAPTER_ONE_OF_GROUP) {
            return new MedicalUseReservation(false, null, C7Result.denied("GOAL_MISSING",
                    "冻结第 7 章缺少联合救援/清障混合目标。"));
        }
        if (!ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, goal.goalId())) {
            return new MedicalUseReservation(false, null, C7Result.denied("STAGE_NOT_OPEN",
                    "联合救援/清障混合目标当前未开放或已满额。"));
        }
        if (!primaryWorld().equals(world)) {
            return new MedicalUseReservation(false, null, C7Result.denied("WRONG_WORLD",
                    "医疗使用所在世界与第 7 章冻结世界不匹配。"));
        }
        if (!validRawEventId(rawEventId)) {
            return new MedicalUseReservation(false, null, C7Result.denied("INVALID_EVENT_ID",
                    "缺少可核验的真实医疗事件编号。"));
        }
        if (before == null) {
            return new MedicalUseReservation(false, null, C7Result.denied("INVALID_ARGUMENT",
                    "缺少医疗使用前原生状态快照。"));
        }
        if (before.selfHarmOrForcedInfection()) {
            return new MedicalUseReservation(false, null, C7Result.denied("SELF_HARM_EXCLUDED",
                    "自伤或强制感染不纳入医疗轨计分。"));
        }
        C7Track medicalTrack = goal.track(TrackOperation.MEDICAL_EFFECTIVE_USE);
        if (medicalTrack == null) {
            return new MedicalUseReservation(false, null, C7Result.denied("GOAL_MISSING",
                    "冻结第 7 章混合目标缺少医疗有效使用轨。"));
        }
        if (!medicalTrack.medicines().contains(before.medicineId())) {
            return new MedicalUseReservation(false, null, C7Result.denied("UNKNOWN_MEDICINE",
                    "该物品不是第 7 章认可的医疗药品：" + before.medicineId()));
        }
        if (before.handAmount() < 1) {
            return new MedicalUseReservation(false, null, C7Result.denied("NO_MEDICINE_IN_HAND",
                    "主手中没有可使用的药品。"));
        }
        if (!before.infectionObservable()) {
            return new MedicalUseReservation(false, null, C7Result.denied(CODE_MEDICAL_UNOBSERVABLE_PENDING,
                    "感染状态读取失败（不可观测），本次药品使用不预留、不计分；请稍后重试或联系管理员检查 xApocalypse。"));
        }
        if (!before.infected()) {
            return new MedicalUseReservation(false, null, C7Result.denied("NOT_INFECTED_NO_EFFECT",
                    "当前未处于感染态，药品不会生效也不消耗（满血空刷不计）。"));
        }
        String receipt = hybridEventReceipt(rawEventId);
        if (ledger.hasEventDedupKey(receipt)) {
            return new MedicalUseReservation(false, null, C7Result.denied("ALREADY_CREDITED",
                    "该真实事件已登记，禁止重复或跨轨复用计分。"));
        }
        C7Result blocked = ledgerBlocked();
        if (blocked != null) return new MedicalUseReservation(false, null, blocked);
        Optional<PendingHybridMedicalTx> reserved;
        try {
            reserved = ledger.reserveHybridMedicalTx(
                    receipt, Era2C7Models.CHAPTER_ID, goal.goalId(), player, before.medicineId());
        } catch (RuntimeException ex) {
            return new MedicalUseReservation(false, null, C7Result.denied("LEDGER_FAULT",
                    "医疗事务预留写入异常，未计分，请核对账本。"));
        }
        if (reserved.isEmpty()) {
            return new MedicalUseReservation(false, null, C7Result.denied("RESERVE_REFUSED",
                    "无法预留医疗事务（目标已满、已暂停或锁定）。"));
        }
        rememberPendingBefore(reserved.get().txId(), before);
        return new MedicalUseReservation(true, reserved.get().txId(), null);
    }

    /**
     * Phase 2 of a real medicine use: evaluated purely from the before/after differential of the SAME native
     * event. Event cancellation is irrelevant. Uncertain/unobservable outcomes KEEP the durable reservation
     * pending for explicit reconciliation; confirmed unused/ineffective/self-harm outcomes release without credit.
     */
    public C7Result completeMedicalUse(String txId, MedicalUse after, OpenProof proof) {
        if (txId == null || txId.isBlank()) return C7Result.denied("INVALID_TX", "缺少医疗事务编号。");
        C7Result state = checkProofAndState(proof);
        if (state != null) return state;
        Optional<PendingHybridMedicalTx> pendingOpt = ledger.pendingHybridMedicalTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return C7Result.denied("MEDICAL_TX_NOT_FOUND", "医疗事务不存在或已核销（禁止重复提交）：" + txId);
        }
        PendingHybridMedicalTx tx = pendingOpt.get();
        if (tx.chapterId() != Era2C7Models.CHAPTER_ID) {
            return C7Result.denied("WRONG_CHAPTER", "该医疗事务不属于第 7 章：" + txId);
        }
        MedicalUse before = pendingMedicalBefore.get(txId);
        C7Goal goal = goalsById.get(Era2C7Models.GOAL_JOINT_RESCUE_GROUP);
        if (goal == null) return C7Result.denied("GOAL_MISSING", "冻结第 7 章缺少联合救援/清障混合目标。");
        if (before == null || after == null || !before.infectionObservable() || !after.infectionObservable()) {
            return pendingResult(CODE_MEDICAL_UNOBSERVABLE_PENDING, goal,
                    "药品使用前后状态不可观测，事务 " + txId + " 保持待核对（未记分、未解除预留）。");
        }
        if (before.selfHarmOrForcedInfection() || after.selfHarmOrForcedInfection()) {
            try {
                if (!ledger.resolveHybridMedicalTx(txId, false)) {
                    return C7Result.denied("RESOLVE_FAILED", "医疗事务核销失败：" + txId);
                }
            } catch (RuntimeException ex) {
                return C7Result.denied("LEDGER_FAULT", "医疗事务核销异常，等待管理员核对：" + txId);
            }
            pendingMedicalBefore.remove(txId);
            return new C7Result(false, false, "SELF_HARM_EXCLUDED",
                    "自伤或强制感染不纳入医疗轨计分，本次事务已解除且未记分。",
                    goal.goalId(), 0, ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()), goal.target());
        }
        if (!tx.medicineId().equals(before.medicineId()) || !tx.medicineId().equals(after.medicineId())) {
            return pendingResult(CODE_MEDICAL_DIFF_UNCERTAIN_PENDING, goal,
                    "药品身份前后不一致，事务 " + txId + " 保持待核对（未记分、未解除预留）。");
        }
        int consumed = before.handAmount() - after.handAmount();
        boolean stateChanged = before.infected() != after.infected()
                || before.remainingSeconds() != after.remainingSeconds();
        boolean effective;
        if (consumed == 0 && !stateChanged) {
            effective = false; // confirmed unused: safe release without credit
        } else if (consumed == 1 && before.infected()) {
            effective = Era1C3Engine.isEffectiveMedicalUse(
                    tx.medicineId(), before.toC3Snapshot(), after.toC3Snapshot());
        } else {
            return pendingResult(CODE_MEDICAL_DIFF_UNCERTAIN_PENDING, goal,
                    "药品使用差分不确定（消耗 " + consumed + " / 感染状态变化 " + stateChanged
                            + "），事务 " + txId + " 保持待核对。");
        }
        try {
            if (!ledger.resolveHybridMedicalTx(txId, effective)) {
                return C7Result.denied("RESOLVE_FAILED", "医疗事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return C7Result.denied("LEDGER_FAULT", "医疗事务核销异常，等待管理员核对：" + txId);
        }
        pendingMedicalBefore.remove(txId);
        if (!effective) {
            return new C7Result(false, false, "NO_EFFECTIVE_USE",
                    consumed == 0
                            ? "本次交互未真正使用药品（未消耗、感染状态未变化），不计入联合救援进度。"
                            : "药品已消耗但未产生可验证的真实疗效，不计入联合救援进度。",
                    goal.goalId(), 0, ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()), goal.target());
        }
        return finishCredit(goal, tx.amount(), "真实医疗救治已计入联合救援（+16，单轨最多3次）。");
    }

    private C7Result pendingResult(String code, C7Goal goal, String msg) {
        return new C7Result(false, false, code, msg, goal.goalId(), 0,
                ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()), goal.target());
    }

    /** Audited console reconciliation of a pending hybrid medical tx (QA whitelist only). */
    public C7Result reconcilePendingMedical(String txId, boolean verifiedEffectiveUse) {
        Optional<PendingHybridMedicalTx> pendingOpt = ledger.pendingHybridMedicalTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return C7Result.denied("NOT_FOUND", "未找到匹配的待核对医疗事务：" + txId);
        }
        PendingHybridMedicalTx tx = pendingOpt.get();
        if (tx.chapterId() != Era2C7Models.CHAPTER_ID) {
            return C7Result.denied("WRONG_CHAPTER", "该医疗事务不属于第 7 章：" + txId);
        }
        if (!actorPolicy.allowsSharedContributionIdentity(tx.player())) {
            return C7Result.denied("NON_WHITELISTED_PLAYER",
                    "拒绝核销非 QA 合成白名单账号的待核对医疗事务：" + txId);
        }
        C7Goal goal = goalsById.get(tx.goalId());
        if (goal == null || goal.operationKind() != GoalOperation.ADAPTER_ONE_OF_GROUP) {
            return C7Result.denied("WRONG_GOAL", "该待核对事务不是第 7 章联合救援/清障混合目标：" + txId);
        }
        try {
            if (!ledger.resolveHybridMedicalTx(txId, verifiedEffectiveUse)) {
                return C7Result.denied("RESOLVE_FAILED", "医疗事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return C7Result.denied("LEDGER_FAULT", "医疗事务核销异常，等待管理员核对：" + txId);
        }
        pendingMedicalBefore.remove(txId);
        return new C7Result(true, ledger.isChapterCompleted(Era2C7Models.CHAPTER_ID), "RECONCILED",
                "AUDIT_MEDICAL_RECONCILE txId=" + txId + " effective=" + verifiedEffectiveUse,
                goal.goalId(), verifiedEffectiveUse ? tx.amount() : 0,
                ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()), goal.target());
    }

    /** Observation lane of the hybrid group: one verified direct managed-zombie kill (+3, shared cap 48). */
    public C7Result onHybridKill(UUID directKiller, CombatKill evidence, OpenProof proof) {
        C7Result whitelist = checkWhitelisted(directKiller);
        if (whitelist != null) return whitelist;
        C7Result access = checkAccess(proof);
        if (access != null) return access;

        C7Goal goal = goalsById.get(Era2C7Models.GOAL_JOINT_RESCUE_GROUP);
        if (goal == null || goal.operationKind() != GoalOperation.ADAPTER_ONE_OF_GROUP) {
            return C7Result.denied("GOAL_MISSING", "冻结第 7 章缺少联合救援/清障混合目标。");
        }
        if (ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C7Result.denied("ALREADY_CREDITED", "联合救援/清障 48 点已完成，不再计分。");
        }
        if (!ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, goal.goalId())) {
            return C7Result.denied("STAGE_NOT_OPEN", "当前阶段未开放联合救援/清障混合目标。");
        }
        C7Track killTrack = goal.track(TrackOperation.VALID_COMBAT_KILL);
        if (killTrack == null) {
            return C7Result.denied("GOAL_MISSING", "冻结第 7 章混合目标缺少合格清障击杀轨。");
        }
        Problem problem = validateCombatKill(evidence, killTrack.requireManagedZombie(), killTrack.excludeTurnedZombie(),
                killTrack.excludeDefenseEventMobs(), killTrack.requirePlayerDamage(), killTrack.excludeAutomatedDeath());
        if (problem != null) return C7Result.denied(problem.code(), problem.message());

        String receipt = hybridEventReceipt(evidence.rawEventId());
        if (ledger.hasEventDedupKey(receipt)) {
            return C7Result.denied("DUPLICATE_EVENT", "该真实事件已登记，禁止重复或跨轨复用计分。");
        }
        C7Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditHybridKillSafe(directKiller, receipt);
        if (credited <= 0) return creditDenied("该击杀事件已计入、目标已满或当前进度写入被阻塞。");
        return finishCredit(goal, credited,
                "已登记合格托管僵尸清障击杀 +" + credited + "（排除自伤、刷怪塔掉落、转化/防御事件、自动死亡）。");
    }

    /** Optional variant sample: NURSE / SPITTER / FROST, never requires a blood moon and never blocks the chapter. */
    public C7Result onOptionalVariantKill(UUID directKiller, CombatKill evidence, OpenProof proof) {
        C7Result whitelist = checkWhitelisted(directKiller);
        if (whitelist != null) return whitelist;
        C7Result access = checkAccess(proof);
        if (access != null) return access;

        C7Goal goal = goalsById.get(Era2C7Models.GOAL_OPT_VARIANT_SAMPLE);
        if (goal == null || goal.operationKind() != GoalOperation.VALID_COMBAT_KILL) {
            return C7Result.denied("GOAL_MISSING", "冻结第 7 章缺少可选变种样本目标。");
        }
        if (ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C7Result.denied("ALREADY_CREDITED", "可选变种样本已登记满 2 个。");
        }
        if (!ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, goal.goalId())) {
            return C7Result.denied("STAGE_NOT_OPEN", "当前阶段暂不可登记可选变种样本。");
        }
        Problem problem = validateCombatKill(evidence, true, true,
                goal.restrictions().excludeDefenseEventMobs(), goal.restrictions().requirePlayerDamage(),
                goal.restrictions().excludeAutomatedDeath());
        if (problem != null) return C7Result.denied(problem.code(), problem.message());
        if (!goal.preferredVariants().contains(evidence.zombieVariant())) {
            return C7Result.denied("UNRECOGNIZED_VARIANT",
                    "该感染者变种不属于护士/喷吐者/霜冻样本。");
        }
        String receipt = variantReceipt(evidence.rawEventId());
        if (ledger.hasEventDedupKey(receipt)) {
            return C7Result.denied("DUPLICATE_EVENT", "该变种样本事件已登记，禁止重复计分。");
        }
        C7Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, directKiller, receipt, 1);
        if (credited <= 0) return creditDenied("变种样本已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited, "已回收可选变种样本（不要求血月，不阻塞主线）。");
    }

    private Problem validateCombatKill(
            CombatKill evidence,
            boolean requireManagedZombie,
            boolean excludeTurnedZombie,
            boolean excludeDefenseEventMob,
            boolean requirePlayerDamage,
            boolean excludeAutomatedDeath) {
        if (evidence == null) return new Problem("INVALID_ARGUMENT", "缺少战斗击杀事件证据。");
        if (!primaryWorld().equals(evidence.worldName())) {
            return new Problem("WRONG_WORLD", "击杀事件世界与第 7 章冻结世界不匹配。");
        }
        if (!validRawEventId(evidence.rawEventId())) {
            return new Problem("INVALID_EVIDENCE", "击杀事件身份标识缺失或越界。");
        }
        if (!evidence.victimType().matches("[A-Za-z0-9_.:-]{1,64}")) {
            return new Problem("INVALID_EVIDENCE", "击杀事件目标类型缺失或越界。");
        }
        if (!"ZOMBIE".equals(evidence.victimType())) {
            return new Problem("INVALID_TARGET", "只登记合格托管僵尸，玩家或非僵尸目标不计分（排除自伤）。");
        }
        if (evidence.origin() == null) {
            return new Problem("INVALID_EVIDENCE", "击杀事件缺少生物来源分类。");
        }
        if (evidence.origin() == KillOrigin.DEFENSE_EVENT && excludeDefenseEventMob) {
            return new Problem("DEFENSE_EVENT_MOB", "防御事件生物不计入第 7 章清障/样本进度。");
        }
        if (evidence.origin() == KillOrigin.SPAWNER_FARM && excludeAutomatedDeath) {
            return new Problem("SPAWNER_FARM_DROP", "刷怪塔/刷怪笼自动掉落击杀不计入第 7 章清障/样本进度。");
        }
        if (evidence.origin() != KillOrigin.NATURAL) {
            return new Problem("INVALID_EVIDENCE", "击杀事件来源分类不受支持。");
        }
        if (requireManagedZombie && !evidence.managedZombie()) {
            return new Problem("UNMANAGED_ZOMBIE", "非合格托管僵尸不计入第 7 章清障/样本进度。");
        }
        if (excludeTurnedZombie && evidence.turnedZombie()) {
            return new Problem("TURNED_ZOMBIE", "被转化/感染产生的僵尸不计入第 7 章清障/样本进度。");
        }
        String cause = evidence.deathCause();
        if (cause.isEmpty()) return new Problem("INVALID_EVIDENCE", "击杀事件缺少死亡原因。");
        if (excludeAutomatedDeath && Era1C1Engine.AUTOMATED_DEATH_CAUSES.contains(cause)) {
            return new Problem("AUTOMATED_DEATH", "自动/环境死亡不计入有效战斗击杀。");
        }
        if (!Era1C1Engine.DIRECT_PLAYER_KILL_CAUSES.contains(cause)) {
            return new Problem("INVALID_KILL_CAUSE", "死亡原因不是合法玩家直接战斗击杀。");
        }
        long observed = evidence.observedEpochMs();
        long lastDamage = evidence.lastPlayerDamageEpochMs();
        if (observed <= 0L || lastDamage <= 0L || lastDamage > observed) {
            return new Problem("INVALID_EVIDENCE", "击杀或玩家伤害时间戳不可用。");
        }
        if (observed - lastDamage > COMBAT_RECENCY_TTL_MS) {
            return new Problem("STALE_COMBAT_RECORD", "玩家近期伤害记录已过期，不计入有效击杀。");
        }
        if (evidence.playerDamageBasisPoints() < 0 || evidence.playerDamageBasisPoints() > 10_000) {
            return new Problem("INVALID_EVIDENCE", "玩家伤害占比越界。");
        }
        if (requirePlayerDamage && evidence.playerDamageBasisPoints() < MIN_COMBAT_DAMAGE_BASIS_POINTS) {
            return new Problem("INSUFFICIENT_PLAYER_DAMAGE", "玩家近期直接伤害不足 50%，不计入有效击杀。");
        }
        return null;
    }

    // ------------------------------------------------------------------ stage 4 atomic read-only station verify

    public C7Result onVerifyMedicStation(UUID player, FacilitySnapshot snapshot, OpenProof proof) {
        return onVerifyFacility(player, Era2C7Models.GOAL_VERIFY_MEDIC_STATION, snapshot, proof);
    }

    public C7Result onVerifyFacility(UUID player, String goalId, FacilitySnapshot snapshot, OpenProof proof) {
        C7Result whitelist = checkWhitelisted(player);
        if (whitelist != null) return whitelist;
        C7Result access = checkAccess(proof);
        if (access != null) return access;

        C7Goal goal = goalId == null ? null : goalsById.get(goalId.trim());
        if (goal == null || goal.operationKind() != GoalOperation.FACILITY_VERIFY
                || !Era2C7Models.GOAL_VERIFY_MEDIC_STATION.equals(goal.goalId())) {
            return C7Result.denied("UNKNOWN_GOAL", "未知的第 7 章设施只读核验目标：" + goalId);
        }
        if (ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId()) >= goal.target()) {
            return C7Result.denied("ALREADY_CREDITED", "战地医疗站设施核验已登记。");
        }
        if (!ledger.isGoalOpen(Era2C7Models.CHAPTER_ID, goal.goalId())) {
            return C7Result.denied("STAGE_NOT_OPEN", "当前阶段未开放战地医疗站只读核验。");
        }
        Problem problem = validateFacilitySnapshot(player, goal, snapshot);
        if (problem != null) return C7Result.denied(problem.code(), problem.message());

        C7Result blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        String siteRef = goal.siteRefs().get(0);
        String receipt = "c7:facility:" + goal.goalId() + ":" + siteRef;
        if (ledger.hasEventDedupKey(receipt)) {
            return C7Result.denied("ALREADY_CREDITED", "战地医疗站设施核验节点已登记。");
        }
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("战地医疗站设施核验已登记或当前进度写入被阻塞。");
        return finishCredit(goal, credited,
                "战地医疗站核验通过：木桶、工作台、熔炉、白色床全部位于同一现场范围（一次只读核验）。");
    }

    private Problem validateFacilitySnapshot(UUID player, C7Goal goal, FacilitySnapshot snapshot) {
        if (snapshot == null) return new Problem("INVALID_ARGUMENT", "缺少设施只读快照。");
        if (goal.siteRefs().isEmpty()) return new Problem("GOAL_MISSING", "冻结设施目标缺少站点引用。");
        String siteRef = goal.siteRefs().get(0);
        C7Site hub = frozenC7.sites().get(siteRef);
        if (hub == null) return new Problem("GOAL_MISSING", "冻结设施目标缺少显式枢纽站点。");
        if (!primaryWorld().equals(snapshot.worldName()) || !hub.worldName().equals(snapshot.worldName())) {
            return new Problem("WRONG_WORLD", "设施快照世界与第 7 章冻结世界不匹配。");
        }
        if (!siteRef.equals(snapshot.siteRefId())) {
            return new Problem("SITE_MISMATCH", "设施快照站点引用与冻结目标不一致。");
        }
        FacilityScope scope = snapshot.scope();
        if (!validScope(scope, siteRef)) {
            return new Problem("INVALID_SCOPE", "设施核验仅接受同一公共登记区域或本人许可领地范围。");
        }
        List<FacilityBlock> blocks = snapshot.blocks();
        if (blocks == null || blocks.isEmpty()) {
            return new Problem("MISSING_FACILITY_COMPONENTS", "只读快照未发现登记范围内的战地医疗站设施方块。");
        }
        Set<String> positions = new HashSet<>();
        for (FacilityBlock block : blocks) {
            if (block == null || !Era2C7Models.validVanillaToken(block.blockId())) {
                return new Problem("INVALID_COMPONENT", "设施组件不是可核验的原版方块 ID（禁止自定义方块冒充）。");
            }
            if (!positions.add(block.blockKey())) {
                return new Problem("DUPLICATE_COMPONENT_POSITION", "同一方块位置不能被重复计为多个设施组件。");
            }
            if (!withinHubZone(snapshot.worldName(), block.x(), block.y(), block.z(), hub)) {
                return new Problem("OUTSIDE_HUB", "设施组件不在已登记的西部公用营地区域（12 格内）。");
            }
            if (!componentMatchesScope(scope, snapshot.worldName(),
                    block.x(), block.y(), block.z(), player, hub)) {
                return new Problem("LICENSE_UNVERIFIED", "设施方块的许可权属与快照范围不一致，禁止跨领地拼接。");
            }
        }
        for (var required : goal.facilityComponents().entrySet()) {
            int count = 0;
            for (FacilityBlock block : blocks) {
                if (required.getKey().equals(block.blockId())) count++;
            }
            if (count < required.getValue()) {
                return new Problem("MISSING_FACILITY_COMPONENTS",
                        "同一现场范围内" + blockDisplayName(required.getKey()) + "不足 "
                                + required.getValue() + " 个（当前 " + count + " 个）。");
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ shared auth / ledger helpers

    private C7Result checkWhitelisted(UUID player) {
        if (!actorPolicy.allowsSharedContributionIdentity(player)) {
            return C7Result.denied("NOT_WHITELISTED", "当前账号不在隔离 QA 白名单内。");
        }
        return null;
    }

    private C7Result checkProofAndState(OpenProof proof) {
        if (proof == null) return C7Result.denied("INVALID_ARGUMENT", "缺少隔离 QA 与原生难度验证证明。");
        if (!proof.mainThread()) return C7Result.denied("NOT_MAIN_THREAD", "第 7 章动作仅允许在主线程执行。");
        if (!proof.qaC7Authorized()) {
            return C7Result.denied("C7_NOT_AUTHORIZED", "未启用隔离 QA 的第 7 章原生接线授权。");
        }
        if (ledger.fault().isPresent()) {
            return C7Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.currentEra() != Era2C7Models.ERA) {
            return C7Result.denied("ERA_NOT_CONFIRMED", "时代尚未确认为第 2 时代（era=1）。");
        }
        if (ledger.currentDifficulty() != Era2C7Models.ERA) {
            return C7Result.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 1。");
        }
        if (!proof.nativeDifficultyVerified()
                || proof.ledgerEra() != Era2C7Models.ERA
                || proof.effectiveDifficulty() != Era2C7Models.ERA) {
            return C7Result.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（era=1, effectiveDifficulty=1）。");
        }
        if (!ledger.isChapterCompleted(6) || !ledger.hasFrozenContentBinding(6)) {
            return C7Result.denied("C6_NOT_COMPLETED", "第 6 章尚未完整完成或缺少冻结绑定。");
        }
        if (!ledger.isChapterOpen(Era2C7Models.CHAPTER_ID)) {
            return C7Result.denied("CHAPTER_NOT_OPEN", "第 7 章当前未处于开放状态。");
        }
        return null;
    }

    private C7Result checkAccess(OpenProof proof) {
        C7Result basics = checkProofAndState(proof);
        if (basics != null) return basics;
        return ledgerBlocked();
    }

    private C7Result ledgerBlocked() {
        if (ledger.fault().isPresent()) {
            return C7Result.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C7Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return null;
    }

    private int creditObservationSafe(C7Goal goal, UUID player, String receipt, int amount) {
        try {
            return ledger.creditObservation(Era2C7Models.CHAPTER_ID, goal.goalId(), player, receipt, amount);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private int creditHybridKillSafe(UUID player, String receipt) {
        try {
            return ledger.creditHybridKill(
                    Era2C7Models.CHAPTER_ID, Era2C7Models.GOAL_JOINT_RESCUE_GROUP, player,
                    receipt, HYBRID_KILL_SOURCE_ID);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private C7Result creditDenied(String message) {
        if (ledger.fault().isPresent()) {
            return C7Result.denied("LEDGER_FAULT", "赛季账本写入异常或处于故障保护状态，未确认计分，请管理员核对。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return C7Result.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return C7Result.denied("DUPLICATE_OR_BLOCKED", message);
    }

    private C7Result finishCredit(C7Goal goal, int delta, String message) {
        int newCount = ledger.goalCount(Era2C7Models.CHAPTER_ID, goal.goalId());
        boolean completed = ledger.isChapterCompleted(Era2C7Models.CHAPTER_ID);
        String finalMessage = message;
        if (completed) {
            finalMessage = message + " 第 7 章「工匠与医疗队」已完成；不自动开启第 8 章，奖励保持未激活。";
        }
        return new C7Result(true, completed, "OK", finalMessage, goal.goalId(), delta, newCount, goal.target());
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
            FacilityScope scope, String world, int x, int y, int z, UUID player, C7Site hub) {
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

    private boolean withinHubZone(String world, int x, int y, int z, C7Site hub) {
        if (hub == null || world == null || !hub.worldName().equals(world)) return false;
        return distSq(x + 0.5, y, z + 0.5, hub.x(), hub.y(), hub.z()) <= HUB_ZONE_RADIUS * HUB_ZONE_RADIUS;
    }

    private void rememberPendingBefore(String txId, MedicalUse before) {
        if (pendingMedicalBefore.size() >= MAX_PENDING_MEDICAL_SNAPSHOTS) {
            Iterator<String> it = pendingMedicalBefore.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        pendingMedicalBefore.put(txId, before);
    }

    private static boolean validRawEventId(String rawEventId) {
        return rawEventId != null && rawEventId.matches("[A-Za-z0-9_.:-]{1,96}");
    }

    // ------------------------------------------------------------------ stable receipts

    public static String npcReceipt(String goalId, String siteRef) {
        String g = goalId == null ? "" : goalId.trim();
        String s = siteRef == null ? "" : siteRef.trim();
        return "c7:npc:" + g + ":" + s;
    }

    /** Shared receipt for both hybrid lanes: the same native event id can never be credited twice or cross-lane. */
    public static String hybridEventReceipt(String rawEventId) {
        String id = rawEventId == null ? "" : rawEventId.trim();
        return "c7:hybrid:" + id;
    }

    public static String variantReceipt(String rawEventId) {
        String id = rawEventId == null ? "" : rawEventId.trim();
        return "c7:variant:" + id;
    }

    public static String facilityReceipt(String goalId, String siteRef) {
        String g = goalId == null ? "" : goalId.trim();
        String s = siteRef == null ? "" : siteRef.trim();
        return "c7:facility:" + g + ":" + s;
    }

    // ------------------------------------------------------------------ player-facing concise Chinese labels

    public static String goalDisplayName(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era2C7Models.GOAL_NPC_BRIEF -> "向战地医官领取工匠医疗联合任务";
            case Era2C7Models.GOAL_VISIT_EAST_CAMP_A -> "自然步行到访既有P1东营地A";
            case Era2C7Models.GOAL_DELIVER_PAPER -> "提交纸张";
            case Era2C7Models.GOAL_DELIVER_GLASS_BOTTLE -> "提交玻璃瓶";
            case Era2C7Models.GOAL_DELIVER_GLISTERING_MELON -> "提交闪烁的西瓜片";
            case Era2C7Models.GOAL_DELIVER_HONEY_BOTTLE -> "提交蜂蜜瓶";
            case Era2C7Models.GOAL_DELIVER_IRON_INGOT -> "提交铁锭";
            case Era2C7Models.GOAL_JOINT_RESCUE_GROUP -> "联合救援（真实医疗×16/最多3次 或 合格清障×3/最多16次，合计48）";
            case Era2C7Models.GOAL_VERIFY_MEDIC_STATION -> "核验战地医疗站（木桶/工作台/熔炉/白色床）";
            case Era2C7Models.GOAL_JOINT_SIGNOFF -> "向战地医官完成联合签收";
            case Era2C7Models.GOAL_OPT_VARIANT_SAMPLE -> "【可选】回收护士/喷吐者/霜冻变种样本（不要求血月）";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String shortDonateAlias(String goalId) {
        return switch (goalId == null ? "" : goalId) {
            case Era2C7Models.GOAL_DELIVER_PAPER -> "paper";
            case Era2C7Models.GOAL_DELIVER_GLASS_BOTTLE -> "glass_bottle";
            case Era2C7Models.GOAL_DELIVER_GLISTERING_MELON -> "glistering_melon";
            case Era2C7Models.GOAL_DELIVER_HONEY_BOTTLE -> "honey_bottle";
            case Era2C7Models.GOAL_DELIVER_IRON_INGOT -> "iron";
            default -> goalId == null ? "" : goalId;
        };
    }

    public static String siteDisplayName(String siteRefId) {
        return switch (siteRefId == null ? "" : siteRefId) {
            case Era2C7Models.MEDIC_SITE_ID -> Era2C7Models.MEDIC_DISPLAY;
            case Era2C7Models.HUB_SITE_ID -> Era2C7Models.HUB_DISPLAY;
            case Era2C7Models.EAST_CAMP_A_SITE_ID -> Era2C7Models.EAST_CAMP_A_DISPLAY;
            default -> siteRefId == null ? "" : siteRefId;
        };
    }

    public static String blockDisplayName(String blockId) {
        return switch (blockId == null ? "" : blockId) {
            case "BARREL" -> "木桶";
            case "CRAFTING_TABLE" -> "工作台";
            case "FURNACE" -> "熔炉";
            case "WHITE_BED" -> "白色床";
            default -> blockId == null ? "" : blockId;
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
