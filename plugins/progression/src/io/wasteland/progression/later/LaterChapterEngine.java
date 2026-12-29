package io.wasteland.progression.later;

import io.wasteland.progression.era1.Era1C1Engine;
import io.wasteland.progression.era1.Era1C1Engine.DonationInventoryGateway;
import io.wasteland.progression.era1.Era1C1Engine.FacilityScope;
import io.wasteland.progression.era1.Era1C1Engine.ScopeKind;
import io.wasteland.progression.era1.Era1C1Engine.TerritoryPolicy;
import io.wasteland.progression.era1.Era1C1Engine.UncertainDebitException;
import io.wasteland.progression.era1.Era1C3Engine;
import io.wasteland.progression.era1.Era1C4Engine;
import io.wasteland.progression.era2.Era2C5Models;
import io.wasteland.progression.era2.Era2C5Models.RecipeItem;
import io.wasteland.progression.era2.Era2C6Evidence;
import io.wasteland.progression.era2.Era2C6Evidence.FacilityComponent;
import io.wasteland.progression.era2.Era2C6Evidence.FacilitySnapshot;
import io.wasteland.progression.era2.Era2C7Engine;
import io.wasteland.progression.era2.Era2C7Evidence;
import io.wasteland.progression.era2.Era2C7Evidence.CombatKill;
import io.wasteland.progression.era2.Era2C7Evidence.KillOrigin;
import io.wasteland.progression.era2.Era2C7Evidence.MedicalUse;
import io.wasteland.progression.era2.Era2C7Evidence.NpcInteraction;
import io.wasteland.progression.era2.Era2C7Evidence.SiteVisit;
import io.wasteland.progression.era2.Era2C8Models;
import io.wasteland.progression.Era2C8RouteBridge;
import io.wasteland.progression.Era2C8RouteBridge.Outcome;
import io.wasteland.progression.Era2C8RouteBridge.RouteSample;
import io.wasteland.progression.Era2C8RouteBridge.Step;
import io.wasteland.progression.era3.Era3C9Evidence.MachineFinishSnapshot;
import io.wasteland.progression.era3.Era3C9Evidence.TeamFacilityRegistration;
import io.wasteland.progression.era3.Era3C9RecipePolicy;
import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import io.wasteland.progression.later.LaterChapterModels.LaterContent;
import io.wasteland.progression.later.LaterChapterModels.LaterGoal;
import io.wasteland.progression.later.LaterChapterModels.LaterRouteGeometry;
import io.wasteland.progression.later.LaterChapterModels.LaterSite;
import io.wasteland.progression.later.LaterChapterModels.LaterTrack;
import io.wasteland.progression.later.LaterEvidence.EnergyGridLoadAuthority;
import io.wasteland.progression.later.LaterEvidence.EliteContributionAuthority;
import io.wasteland.progression.later.LaterEvidence.EliteContributionReceipt;
import io.wasteland.progression.later.LaterEvidence.EliteMobEvidence;
import io.wasteland.progression.later.LaterEvidence.EnergyGridLoadProof;
import io.wasteland.progression.later.LaterEvidence.NativeProofVerdict;
import io.wasteland.progression.later.LaterEvidence.NetworkIoBatchAuthority;
import io.wasteland.progression.later.LaterEvidence.NetworkIoBatchProof;
import io.wasteland.progression.later.LaterEvidence.NodeSample;
import io.wasteland.progression.later.LaterOpenGate.OpenProof;
import io.wasteland.progression.season.SeasonActorPolicy;
import io.wasteland.progression.season.SeasonDefensePolicy;
import io.wasteland.progression.season.SeasonDefenseReceipt;
import io.wasteland.progression.season.SeasonLedger;
import io.wasteland.progression.season.SeasonModels.EraTransitionState;
import io.wasteland.progression.season.SeasonModels.PendingDonationTx;
import io.wasteland.progression.season.SeasonModels.PendingHybridMedicalTx;
import io.wasteland.progression.season.SeasonModels.FrozenChapterRules;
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
 * Generic pure-Java stage engine for C9-C16. It consumes only frozen content decoded from the existing
 * {@link SeasonLedger}; it never opens chapters, never opens the next chapter, never grants rewards and
 * never creates a second ledger. Every action requires the main-thread QA/native-difficulty {@link OpenProof}.
 *
 * <p>Common mechanisms reuse existing primitives and evidence records:
 * C7 NPC/visit/medical/kill evidence, C6 facility snapshot/scope, C8 route bridge + defense receipt/authority,
 * C9 team production snapshot/registration/recipe policy and the shared ledger observation/donation/hybrid APIs.
 */
public final class LaterChapterEngine {
    public static final double NPC_PROXIMITY_RADIUS = Era2C7Engine.NPC_PROXIMITY_RADIUS;
    public static final double SITE_VISIT_RADIUS = Era2C7Engine.SITE_VISIT_RADIUS;
    public static final double HUB_ZONE_RADIUS = Era2C7Engine.HUB_ZONE_RADIUS;
    public static final long COMBAT_RECENCY_TTL_MS = Era2C7Engine.COMBAT_RECENCY_TTL_MS;
    public static final int MIN_COMBAT_DAMAGE_BASIS_POINTS = Era2C7Engine.MIN_COMBAT_DAMAGE_BASIS_POINTS;
    public static final String CODE_MEDICAL_UNOBSERVABLE_PENDING = Era2C7Engine.CODE_MEDICAL_UNOBSERVABLE_PENDING;
    public static final String CODE_MEDICAL_DIFF_UNCERTAIN_PENDING = Era2C7Engine.CODE_MEDICAL_DIFF_UNCERTAIN_PENDING;
    public static final String HYBRID_KILL_SOURCE_ID = Era2C7Engine.HYBRID_KILL_SOURCE_ID;
    public static final String CODE_MEDICAL_NATIVE_BLOCKED = "MEDICAL_NATIVE_OPERATOR_BLOCKED";
    public static final int MAX_PENDING_MACHINE_SNAPSHOTS = 128;
    public static final int MAX_TEAM_MEMBERS = 64;
    public static final int MAX_RECIPE_ITEMS = 16;
    public static final int MAX_ITEM_AMOUNT = 4096;
    public static final long MAX_ELITE_DURATION_MS = 30L * 60_000L;

    private static final double MAX_COORD = 30_000_000.0;
    private static final String REFUSED_PREFIX = "LATER_ENGINE_REFUSED: ";

    public record LaterResult(
            boolean credited,
            boolean chapterCompleted,
            String code,
            String message,
            String goalId,
            int delta,
            int newCount,
            int target) {
        public static LaterResult denied(String code, String message) {
            return new LaterResult(false, false, code, message, "", 0, 0, 0);
        }
    }

    public record MedicalReservation(boolean reserved, String txId, LaterResult denial) {}

    public record DefenseOutcome(LaterResult main, LaterResult optional) {}

    private record Problem(String code, String message) {}

    private final SeasonLedger ledger;
    private final int chapterId;
    private final int era;
    private final FrozenChapterRules frozenRules;
    private final LaterContent content;
    private final List<LaterGoal> goals;
    private final Map<String, LaterGoal> goalsById;
    private final TerritoryPolicy territoryPolicy;
    private final Era3C9RecipePolicy recipePolicy;
    private final boolean medicalNativeEnabled;
    private final Map<String, Era2C8RouteBridge> routeBridges;
    private volatile NetworkIoBatchAuthority networkIoBatchAuthority;
    private volatile EnergyGridLoadAuthority energyGridLoadAuthority;
    private volatile SeasonActorPolicy actorPolicy = SeasonActorPolicy.qaOnly();
    private final BlockingQueue<MachineFinishSnapshot> pendingMachineSnapshots =
            new ArrayBlockingQueue<>(MAX_PENDING_MACHINE_SNAPSHOTS);
    private final LinkedHashMap<String, MedicalUse> pendingMedicalBefore =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, MedicalUse> eldest) {
                    return size() > 64;
                }
            };

    public LaterChapterEngine(SeasonLedger ledger, int chapterId, TerritoryPolicy territoryPolicy) {
        this(ledger, chapterId, territoryPolicy, Era3C9RecipePolicy.denyAll(), false);
    }

    public LaterChapterEngine(SeasonLedger ledger, int chapterId, TerritoryPolicy territoryPolicy,
                              Era3C9RecipePolicy recipePolicy, boolean medicalNativeEnabled) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        if (chapterId < LaterChapterModels.MIN_CHAPTER_ID || chapterId > LaterChapterModels.MAX_CHAPTER_ID) {
            throw refused("chapterId must be 9..16");
        }
        this.chapterId = chapterId;
        this.era = LaterChapterModels.eraOf(chapterId);
        this.territoryPolicy = territoryPolicy == null ? TerritoryPolicy.NO_LANDCLAIM : territoryPolicy;
        this.recipePolicy = recipePolicy == null ? Era3C9RecipePolicy.denyAll() : recipePolicy;
        this.medicalNativeEnabled = medicalNativeEnabled;
        LaterOpenGate.Decision prior = LaterOpenGate.checkPriorChapter(ledger, chapterId);
        if (!prior.allowed()) throw refused("prior prerequisite: " + prior.code() + " " + prior.message());
        this.frozenRules = ledger.frozenRules(chapterId)
                .orElseThrow(() -> refused("chapter " + chapterId + " is not frozen/tracked in ledger"));
        this.content = LaterCatalog.decodeFrozenRules(frozenRules);
        if (content.chapterId() != chapterId) throw refused("frozen content chapter mismatch");
        this.goals = content.goals();
        LinkedHashMap<String, LaterGoal> mapped = new LinkedHashMap<>();
        for (LaterGoal g : goals) mapped.put(g.goalId(), g);
        this.goalsById = Collections.unmodifiableMap(mapped);
        LinkedHashMap<String, Era2C8RouteBridge> builtRoutes = new LinkedHashMap<>();
        for (LaterGoal g : goals) {
            if (g.operationKind() != OperationKind.BOAT_ROUTE_RUN
                    && g.operationKind() != OperationKind.VOYAGE_WATER_CHUNKS) continue;
            LaterRouteGeometry geom = content.routeGeometry().get(g.goalId());
            if (geom == null) throw refused("missing frozen route geometry for " + g.goalId());
            builtRoutes.put(g.goalId(), new Era2C8RouteBridge(
                    "later_c" + chapterId + "_" + g.goalId(),
                    g.goalId(),
                    g.goalId(),
                    content.worldName(),
                    geom.checkpoints(),
                    true,
                    true,
                    g.allowBlockShips(),
                    g.allowBoatSwap(),
                    true,
                    Era2C8Models.ROUTE_TIMEOUT_SECONDS,
                    Era2C8Models.ROUTE_MIN_INTERVAL_MS,
                    Era2C8Models.ROUTE_MAX_JUMP_BLOCKS,
                    Era2C8Models.ROUTE_CORRIDOR_DEVIATION_BLOCKS,
                    geom.discoverRadius(), geom.activeRadius(), geom.safeRadius(),
                    geom.centerX(), geom.centerY(), geom.centerZ(),
                    geom.minX(), geom.maxX(), geom.minZ(), geom.maxZ(), geom.minY(), geom.maxY()));
        }
        this.routeBridges = Collections.unmodifiableMap(builtRoutes);
    }

    private static IllegalStateException refused(String detail) {
        return new IllegalStateException(REFUSED_PREFIX + detail);
    }

    // ------------------------------------------------------------------ read-only accessors

    public SeasonLedger ledger() { return ledger; }
    public int chapterId() { return chapterId; }
    public int era() { return era; }
    public FrozenChapterRules frozenRules() { return frozenRules; }
    public LaterContent frozenContent() { return content; }
    public String primaryWorld() { return content.worldName(); }
    public List<LaterGoal> goals() { return goals; }
    public Map<String, LaterGoal> goalsById() { return goalsById; }
    public TerritoryPolicy territoryPolicy() { return territoryPolicy; }
    public Era3C9RecipePolicy recipePolicy() { return recipePolicy; }
    public boolean isMedicalNativeEnabled() { return medicalNativeEnabled; }
    public boolean hasNetworkIoBatchAuthority() { return networkIoBatchAuthority != null; }
    public boolean hasEnergyGridLoadAuthority() { return energyGridLoadAuthority != null; }

    /**
     * ROOT-only wiring of the instance actor policy for ordinary participants/operators. Default is the exact
     * historical synthetic QA whitelist ({@link SeasonActorPolicy#qaOnly()}); production callers must pass
     * {@link SeasonActorPolicy#productionRealPlayers()} from the single activation context and still check
     * online/survival/non-OP at their Bukkit entry point. Rebinding to a different policy is refused.
     */
    public void bindActorPolicy(SeasonActorPolicy policy) {
        if (policy == null) throw refused("actor policy is required");
        SeasonActorPolicy existing = actorPolicy;
        if (existing != policy) {
            if (existing != null && existing != SeasonActorPolicy.qaOnly()) {
                throw refused("actor policy already bound");
            }
            actorPolicy = policy;
        }
    }

    public SeasonActorPolicy actorPolicy() { return actorPolicy; }

    private boolean actorAllowed(UUID player) {
        return player != null && actorPolicy.allowsSharedContributionIdentity(player);
    }

    /**
     * ROOT-only wiring for the trusted in-flight C10 native window authority. An engine without this binding
     * keeps returning NATIVE_ADAPTER_PENDING for every proof. Rebinding to a different authority is refused.
     */
    public void bindNetworkIoBatchAuthority(NetworkIoBatchAuthority authority) {
        if (authority == null) throw refused("C10 trusted in-flight native authority is required");
        NetworkIoBatchAuthority existing = networkIoBatchAuthority;
        if (existing != null && existing != authority) throw refused("C10 native authority already bound");
        networkIoBatchAuthority = authority;
    }

    /** ROOT-only wiring for the trusted in-flight C13 native window authority; same fail-closed binding rules. */
    public void bindEnergyGridLoadAuthority(EnergyGridLoadAuthority authority) {
        if (authority == null) throw refused("C13 trusted in-flight native authority is required");
        EnergyGridLoadAuthority existing = energyGridLoadAuthority;
        if (existing != null && existing != authority) throw refused("C13 native authority already bound");
        energyGridLoadAuthority = authority;
    }
    public LaterSite site(String refId) { return refId == null ? null : content.sites().get(refId); }
    public Map<String, LaterSite> sites() { return content.sites(); }
    public Map<String, LaterRouteGeometry> routeGeometry() { return content.routeGeometry(); }

    /** Goals currently open under the shared ledger's stage-window semantics. */
    public List<LaterGoal> currentlyOpenGoals() {
        if (!ledger.isChapterOpen(chapterId)) return List.of();
        List<LaterGoal> out = new ArrayList<>();
        for (LaterGoal g : goals) {
            if (ledger.isGoalOpen(chapterId, g.goalId())) out.add(g);
        }
        return List.copyOf(out);
    }

    public int pendingMachineSnapshotCount() {
        return pendingMachineSnapshots.size();
    }

    // ------------------------------------------------------------------ shared auth / ledger helpers

    private LaterResult checkWhitelisted(UUID player) {
        if (!actorAllowed(player)) {
            return LaterResult.denied("NOT_WHITELISTED", "当前账号不在允许的行动身份策略内。");
        }
        return null;
    }

    private LaterResult checkProofAndState(OpenProof proof) {
        if (proof == null) return LaterResult.denied("INVALID_ARGUMENT", "缺少隔离 QA 与原生难度验证证明。");
        if (!proof.mainThread()) return LaterResult.denied("NOT_MAIN_THREAD", "章节动作仅允许在主线程执行。");
        if (!proof.qaAuthorized() && !proof.productionAuthorized())
            return LaterResult.denied("QA_NOT_AUTHORIZED", "缺少章节接线授权。");
        if (!proof.acceptsMode(content.mode())
                || (proof.productionAuthorized() ? actorPolicy != SeasonActorPolicy.productionRealPlayers()
                                                : actorPolicy != SeasonActorPolicy.qaOnly())) {
            return LaterResult.denied("ACTIVATION_MODE_MISMATCH", "授权来源、冻结内容与实例身份策略不匹配。");
        }
        if (ledger.fault().isPresent()) {
            return LaterResult.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.currentEra() != era) {
            return LaterResult.denied("ERA_NOT_CONFIRMED", "时代尚未确认为 era=" + era + "。");
        }
        if (ledger.currentDifficulty() != era) {
            return LaterResult.denied("DIFFICULTY_NOT_READY", "账本原生难度尚未达到 era=" + era + " 对应难度。");
        }
        if (!proof.nativeDifficultyVerified() || proof.ledgerEra() != era || proof.effectiveDifficulty() != era) {
            return LaterResult.denied("NATIVE_DIFFICULTY_UNVERIFIED",
                    "未取得原生难度验证证明（ledgerEra=" + era + ", effectiveDifficulty=" + era + "）。");
        }
        LaterOpenGate.Decision prior = LaterOpenGate.checkPriorChapter(ledger, chapterId);
        if (!prior.allowed()) return LaterResult.denied(prior.code(), prior.message());
        if (proof.productionAuthorized()) {
            try {
                FrozenChapterRules previous = ledger.frozenRules(chapterId - 1).orElseThrow();
                String previousMode = chapterId == 9
                        ? io.wasteland.progression.era2.Era2C8Catalog.decodeFrozenRules(previous).mode()
                        : LaterCatalog.decodeFrozenRules(previous).mode();
                if (!LaterChapterModels.MODE_PRODUCTION_CANONICAL.equals(previousMode))
                    return LaterResult.denied("PRIOR_MODE_MISMATCH", "生产前置不可使用 QA 内容。");
            } catch (RuntimeException ex) {
                return LaterResult.denied("PRIOR_MODE_MISMATCH", "生产前置冻结内容未确认。");
            }
        }
        if (!ledger.isChapterOpen(chapterId)) {
            return LaterResult.denied("CHAPTER_NOT_OPEN", "第 " + chapterId + " 章当前未处于开放状态。");
        }
        return null;
    }

    private LaterResult checkAccess(OpenProof proof) {
        LaterResult basics = checkProofAndState(proof);
        if (basics != null) return basics;
        return ledgerBlocked();
    }

    private LaterResult ledgerBlocked() {
        if (ledger.fault().isPresent()) {
            return LaterResult.denied("LEDGER_FAULT", "赛季账本处于故障保护状态，暂不可写入。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return LaterResult.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return null;
    }

    private Problem checkGoalReady(LaterGoal goal) {
        if (goal == null) return new Problem("UNKNOWN_GOAL", "未找到匹配的冻结目标。");
        if (ledger.goalCount(chapterId, goal.goalId()) >= goal.target()) {
            return new Problem("ALREADY_CREDITED", "目标已达标或已登记：" + goal.goalId());
        }
        if (!ledger.isGoalOpen(chapterId, goal.goalId())) {
            return new Problem("STAGE_NOT_OPEN", "目标当前阶段窗口未开放或已完成：" + goal.goalId());
        }
        for (String dep : goal.requiresCompletedGoalIds()) {
            LaterGoal dg = goalsById.get(dep);
            if (dg == null) return new Problem("GOAL_MISSING", "依赖目标不存在：" + dep);
            if (ledger.goalCount(chapterId, dep) < dg.target()) {
                return new Problem("PREREQUISITES_INCOMPLETE", "前置目标尚未完成：" + dep);
            }
        }
        for (String forbid : goal.forbidSimultaneousLeaseWith()) {
            LaterGoal fg = goalsById.get(forbid);
            if (fg == null) return new Problem("GOAL_MISSING", "互斥租约目标不存在：" + forbid);
            if (ledger.goalCount(chapterId, forbid) < fg.target()) {
                return new Problem("LEASE_PHASE_NOT_COMPLETED", "前序独占租约阶段尚未完成：" + forbid);
            }
        }
        if (goal.milestoneEffect() != null) {
            for (LaterGoal other : goals) {
                if (other == goal || !other.mandatory() || other.goalId().equals(goal.goalId())) continue;
                if (ledger.goalCount(chapterId, other.goalId()) < other.target()) {
                    return new Problem("PREREQUISITES_INCOMPLETE", "里程碑签收前仍有强制目标未完成：" + other.goalId());
                }
            }
        }
        return null;
    }

    private LaterGoal resolveGoal(String selector, OperationKind expected) {
        if (selector != null && !selector.isBlank()) {
            LaterGoal g = goalsById.get(selector.trim());
            return g != null && g.operationKind() == expected ? g : null;
        }
        for (LaterGoal g : goals) {
            if (g.operationKind() == expected && ledger.isGoalOpen(chapterId, g.goalId())) return g;
        }
        return null;
    }

    private int creditObservationSafe(LaterGoal goal, UUID player, String receipt, int amount) {
        try {
            return ledger.creditObservation(chapterId, goal.goalId(), player, receipt, amount);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private int creditHybridKillSafe(LaterGoal goal, UUID player, String receipt) {
        try {
            return ledger.creditHybridKill(chapterId, goal.goalId(), player, receipt, HYBRID_KILL_SOURCE_ID);
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private LaterResult creditDenied(String message) {
        if (ledger.fault().isPresent()) {
            return LaterResult.denied("LEDGER_FAULT", "赛季账本写入异常或处于故障保护状态，未确认计分。");
        }
        if (ledger.isPaused() || ledger.pendingDonationTx().isPresent()
                || ledger.pendingHybridMedicalTx().isPresent()
                || ledger.eraTransitionState() != EraTransitionState.NONE) {
            return LaterResult.denied("LEDGER_BLOCKED", "账本暂停或存在待核对事务/时代推进，暂不可写入。");
        }
        return LaterResult.denied("DUPLICATE_OR_BLOCKED", message);
    }

    private LaterResult finishCredit(LaterGoal goal, int delta, String message) {
        int newCount = ledger.goalCount(chapterId, goal.goalId());
        boolean completed = ledger.isChapterCompleted(chapterId);
        String finalMessage = message;
        if (completed) {
            finalMessage = message + " 第 " + chapterId + " 章已完成；不自动开启下一章，奖励保持未激活。";
        }
        return new LaterResult(true, completed, "OK", finalMessage, goal.goalId(), delta, newCount, goal.target());
    }

    private static LaterResult denied(Problem p) {
        return LaterResult.denied(p.code(), p.message());
    }

    // ------------------------------------------------------------------ NPC_INTERACT

    public LaterResult onNpcInteract(UUID player, String goalSelector, NpcInteraction evidence, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalSelector, OperationKind.NPC_INTERACT);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        Problem npc = validateNpc(goal, evidence);
        if (npc != null) return denied(npc);
        String siteRef = goal.siteRefs().get(0);
        String receipt = chapterReceipt("npc", goal.goalId() + ":" + siteRef);
        if (receipt == null) return LaterResult.denied("INVALID_RECEIPT", "NPC 回执标识无效。");
        if (ledger.hasEventDedupKey(receipt)) return LaterResult.denied("ALREADY_CREDITED", "该 NPC 交互节点已登记。");
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("NPC 交互节点已登记或写入被阻塞。");
        return finishCredit(goal, credited, "已登记与冻结 NPC 的真实交互（精确标识、UUID、站点与邻近校验通过）。");
    }

    private Problem validateNpc(LaterGoal goal, NpcInteraction evidence) {
        if (evidence == null) return new Problem("INVALID_ARGUMENT", "缺少 NPC 交互证据。");
        if (!evidence.registeredInNpcManager()) return new Problem("UNREGISTERED_NPC", "该 NPC 未在 FancyNpcs 管理器中真实登记。");
        if (goal.siteRefs().size() != 1) return new Problem("MISSING_NPC_REF", "NPC 目标必须引用唯一冻结站点。");
        String refId = goal.siteRefs().get(0);
        LaterSite site = content.sites().get(refId);
        if (site == null) return new Problem("SITE_UNRESOLVED", "NPC 站点未解析：" + refId);
        if (!site.hasNpcBinding()) return new Problem("NPC_BINDING_MISSING", "冻结站点缺少 NPC id+UUID 绑定。");
        if (!site.npcId().equals(evidence.npcId())) {
            return new Problem("UNLINKED_NPC", "NPC 标识与冻结持久 NPC 不匹配（禁止同名冒充）。");
        }
        if (evidence.npcUuid() == null || !site.npcUuid().equals(evidence.npcUuid())) {
            return new Problem("UNLINKED_NPC_UUID", "NPC UUID 与冻结持久 NPC 不匹配。");
        }
        if (!primaryWorld().equals(evidence.worldName()) || !site.worldName().equals(evidence.worldName())) {
            return new Problem("WRONG_WORLD", "NPC 所在世界与冻结世界不匹配。");
        }
        if (!finite(evidence.npcX(), evidence.npcY(), evidence.npcZ(),
                evidence.playerX(), evidence.playerY(), evidence.playerZ())) {
            return new Problem("INVALID_POSITION", "NPC 或玩家坐标不可用。");
        }
        if (distSq(evidence.npcX(), evidence.npcY(), evidence.npcZ(), site.x(), site.y(), site.z())
                > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return new Problem("NPC_OUT_OF_SITE", "NPC 位置偏离冻结站点范围。");
        }
        if (distSq(evidence.playerX(), evidence.playerY(), evidence.playerZ(),
                evidence.npcX(), evidence.npcY(), evidence.npcZ())
                > NPC_PROXIMITY_RADIUS * NPC_PROXIMITY_RADIUS) {
            return new Problem("PLAYER_TOO_FAR", "玩家距离 NPC 过远。");
        }
        return null;
    }

    // ------------------------------------------------------------------ DELIVER (two-phase gateway)

    public LaterResult onDonate(UUID player, String goalSelector, Integer requestedAmountOrNull,
                                DonationInventoryGateway inventory, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        if (inventory == null) return LaterResult.denied("INVALID_ARGUMENT", "缺少安全捐献背包网关。");
        LaterGoal goal = resolveDeliverGoal(goalSelector);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int remaining = goal.target() - ledger.goalCount(chapterId, goal.goalId());
        if (remaining <= 0) return LaterResult.denied("GOAL_COMPLETE", "该交付目标已满额。");
        int have = inventory.countPlainMaterial(player, goal.itemMaterial());
        if (have <= 0) {
            return LaterResult.denied("INSUFFICIENT_ITEMS",
                    "背包中缺少可提交的原版 " + goal.itemMaterial() + "（忽略带自定义元数据物品）。");
        }
        int requested = requestedAmountOrNull == null ? Math.min(have, remaining) : requestedAmountOrNull;
        if (requested <= 0) return LaterResult.denied("INVALID_AMOUNT", "提交数量必须为正整数。");
        int offer = Math.min(Math.min(have, requested), remaining);
        String txId = "later-c" + chapterId + "-don-" + UUID.randomUUID();
        Optional<PendingDonationTx> reservedOpt;
        try {
            reservedOpt = ledger.reserveDonationTx(txId, chapterId, goal.goalId(), player, offer);
        } catch (RuntimeException ex) {
            return LaterResult.denied("LEDGER_FAULT", "交付预留写入异常，未扣除物品，请核对账本。");
        }
        if (reservedOpt.isEmpty()) {
            return LaterResult.denied("RESERVE_REFUSED", "无法预留交付事务（目标已满、已暂停或锁定）。");
        }
        PendingDonationTx reserved = reservedOpt.get();
        boolean debited;
        try {
            debited = inventory.debitAndSave(player, goal.itemMaterial(), reserved.amount());
        } catch (UncertainDebitException ex) {
            return LaterResult.denied("UNCERTAIN_PENDING",
                    "扣物或保存结果不确定，事务 " + reserved.txId() + " 已保留挂起等待管理员核对，未自动重试。");
        }
        if (!debited) {
            try {
                if (!ledger.resolveDonationTx(reserved.txId(), false)) {
                    return LaterResult.denied("LEDGER_FAULT", "取消交付预留时账本状态不一致，请管理员核对。");
                }
            } catch (RuntimeException ex) {
                return LaterResult.denied("LEDGER_FAULT", "取消交付预留时账本异常，未计分。");
            }
            return LaterResult.denied("DEBIT_ABORTED", "扣物前背包已变化，已安全取消预留且未扣物。");
        }
        try {
            if (!ledger.resolveDonationTx(reserved.txId(), true)) {
                return LaterResult.denied("COMMIT_FAILED", "交付提交核销失败，等待管理员核对。");
            }
        } catch (RuntimeException ex) {
            return LaterResult.denied("COMMIT_FAILED", "交付提交写入异常，物品已扣除但计分未确认。");
        }
        return finishCredit(goal, reserved.amount(), "已通过两阶段网关交付 " + goal.itemMaterial()
                + " +" + reserved.amount());
    }

    public LaterGoal resolveDeliverGoal(String selector) {
        if (selector == null || selector.isBlank()) return null;
        String norm = selector.trim();
        LaterGoal exact = goalsById.get(norm);
        if (exact != null && exact.operationKind() == OperationKind.DELIVER) return exact;
        String upper = norm.toUpperCase(Locale.ROOT);
        for (LaterGoal g : goals) {
            if (g.operationKind() == OperationKind.DELIVER && upper.equals(g.itemMaterial())) return g;
        }
        return null;
    }

    public LaterResult reconcilePendingDonation(String txId, boolean debited) {
        Optional<PendingDonationTx> pendingOpt = ledger.pendingDonationTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return LaterResult.denied("NOT_FOUND", "未找到匹配的待核对捐献事务：" + txId);
        }
        PendingDonationTx tx = pendingOpt.get();
        if (tx.chapterId() != chapterId) {
            return LaterResult.denied("WRONG_CHAPTER", "该待核对事务不属于第 " + chapterId + " 章：" + txId);
        }
        if (!actorAllowed(tx.player())) {
            return LaterResult.denied("NON_WHITELISTED_PLAYER", "拒绝核销不在允许行动身份策略内的待核对捐献事务。");
        }
        LaterGoal goal = goalsById.get(tx.goalId());
        if (goal == null || goal.operationKind() != OperationKind.DELIVER) {
            return LaterResult.denied("WRONG_GOAL", "该待核对事务不是交付目标：" + txId);
        }
        try {
            if (!ledger.resolveDonationTx(txId, debited)) {
                return LaterResult.denied("RESOLVE_FAILED", "捐献事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return LaterResult.denied("LEDGER_FAULT", "捐献事务核销异常，等待管理员核对：" + txId);
        }
        if (debited) return finishCredit(goal, tx.amount(), "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=true");
        return new LaterResult(true, ledger.isChapterCompleted(chapterId), "RECONCILED",
                "AUDIT_DONATION_RECONCILE txId=" + txId + " debited=false",
                tx.goalId(), 0, ledger.goalCount(chapterId, tx.goalId()), goal.target());
    }

    // ------------------------------------------------------------------ FACILITY_VERIFY

    public LaterResult onVerifyFacility(UUID player, String goalId, FacilitySnapshot snapshot, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.FACILITY_VERIFY);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        Problem facility = validateFacilitySnapshot(player, goal, snapshot);
        if (facility != null) return denied(facility);
        String siteRef = goal.siteRefs().get(0);
        String receipt = chapterReceipt("facility", goal.goalId() + ":" + siteRef);
        if (receipt == null) return LaterResult.denied("INVALID_RECEIPT", "设施核验回执标识无效。");
        if (ledger.hasEventDedupKey(receipt)) return LaterResult.denied("ALREADY_CREDITED", "该设施核验节点已登记。");
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("设施核验已登记或写入被阻塞。");
        return finishCredit(goal, credited, "只读设施核验通过：组件计数/能源网络/许可范围均满足冻结目标。");
    }

    private Problem validateFacilitySnapshot(UUID player, LaterGoal goal, FacilitySnapshot snapshot) {
        if (snapshot == null) return new Problem("INVALID_ARGUMENT", "缺少设施只读快照。");
        if (goal.siteRefs().size() != 1) return new Problem("GOAL_MISSING", "冻结设施目标必须引用唯一站点。");
        String siteRef = goal.siteRefs().get(0);
        LaterSite site = content.sites().get(siteRef);
        if (site == null) return new Problem("SITE_UNRESOLVED", "冻结设施目标缺少已解析站点。");
        if (!primaryWorld().equals(snapshot.worldName()) || !site.worldName().equals(snapshot.worldName())) {
            return new Problem("WRONG_WORLD", "设施快照世界与冻结世界不匹配。");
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
        TreeMap<String, Integer> counts = new TreeMap<>();
        for (FacilityComponent component : components) {
            if (component == null || !Era2C5Models.validItemToken(component.machineId())) {
                return new Problem("INVALID_COMPONENT", "设施组件 ID 无效。");
            }
            if (!positions.add(component.blockKey())) {
                return new Problem("DUPLICATE_COMPONENT_POSITION", "同一方块位置不能被重复计为多个设施组件。");
            }
            if (!withinZone(snapshot.worldName(), component.x(), component.y(), component.z(), site)) {
                return new Problem("OUTSIDE_HUB", "设施组件不在冻结站点的许可区域内（12 格内）。");
            }
            if (!componentMatchesScope(scope, snapshot.worldName(),
                    component.x(), component.y(), component.z(), player, site)) {
                return new Problem("LICENSE_UNVERIFIED", "设施组件的许可权属与快照范围不一致，禁止跨领地拼接。");
            }
            counts.merge(component.machineId(), 1, Integer::sum);
        }
        for (var e : goal.facilityComponents().entrySet()) {
            if (e.getValue() == null || e.getValue() <= 0) {
                return new Problem("GOAL_MISSING", "冻结设施组件计数无效：" + e.getKey());
            }
            if (counts.getOrDefault(e.getKey(), 0) < e.getValue()) {
                return new Problem("MISSING_FACILITY_COMPONENTS",
                        "设施组件数量不足，缺少：" + e.getKey() + " x" + e.getValue());
            }
        }
        Set<String> requiredSlimefun = new TreeSet<>(goal.slimefunComponents());
        for (String required : requiredSlimefun) {
            if (counts.getOrDefault(required, 0) < 1) {
                return new Problem("MISSING_FACILITY_COMPONENTS", "缺少必需组件：" + required);
            }
        }
        if (!goal.slimefunComponentsAnyOf().isEmpty()) {
            boolean any = false;
            for (String id : goal.slimefunComponentsAnyOf()) if (counts.getOrDefault(id, 0) > 0) any = true;
            if (!any) return new Problem("MISSING_FACILITY_COMPONENTS", "任一可选组件均未出现。");
        }
        if (requiredSlimefun.size() > 1) {
            Set<String> networks = new TreeSet<>();
            for (FacilityComponent c : components) {
                if (!requiredSlimefun.contains(c.machineId())) continue;
                if (!validNetworkId(c.networkId())) {
                    return new Problem("NETWORK_UNVERIFIED", "多组件设施线缺少可核验的能源网络标识。");
                }
                networks.add(c.networkId());
            }
            if (networks.size() != 1) {
                return new Problem("NETWORK_MISMATCH", "必需能源组件不在同一能源网络，拒绝核验。");
            }
        }
        if (!goal.facilityComponents().isEmpty() && !requiredSlimefun.isEmpty()) {
            Set<String> networks = new TreeSet<>();
            for (FacilityComponent c : components) {
                if (!validNetworkId(c.networkId())) {
                    return new Problem("TOPOLOGY_UNVERIFIED", "容器与能源组件缺少可核验的同一拓扑组标识。");
                }
                networks.add(c.networkId());
            }
            if (networks.size() != 1) {
                return new Problem("TOPOLOGY_UNVERIFIED", "容器与能源组件不在同一已观测拓扑组，拒绝核验。");
            }
        }
        return null;
    }

    private static boolean validNetworkId(String networkId) {
        return networkId != null && networkId.matches("[A-Za-z0-9_.:-]{1,64}");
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

    private boolean componentMatchesScope(FacilityScope scope, String world, int x, int y, int z,
                                          UUID player, LaterSite site) {
        if (scope == null || site == null || !site.worldName().equals(world)) return false;
        if (!withinZone(world, x, y, z, site)) return false;
        FacilityScope actual = territoryPolicy.claimScopeAt(world, x, y, z, player);
        if (actual == null) return false;
        if (scope.kind() == ScopeKind.OWN_CLAIM) {
            return actual.kind() == ScopeKind.OWN_CLAIM && Objects.equals(scope.scopeId(), actual.scopeId());
        }
        if (scope.kind() == ScopeKind.PUBLIC_ZONE) {
            return actual.kind() == ScopeKind.UNCLAIMED && site.refId().equals(scope.scopeId());
        }
        return false;
    }

    private static boolean withinZone(String world, int x, int y, int z, LaterSite site) {
        if (site == null || world == null || !site.worldName().equals(world)) return false;
        return distSq(x + 0.5, y, z + 0.5, site.x(), site.y(), site.z()) <= HUB_ZONE_RADIUS * HUB_ZONE_RADIUS;
    }

    // ------------------------------------------------------------------ FIELD_NODE_VISIT

    public LaterResult onVisitSite(UUID player, String goalId, SiteVisit evidence, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.FIELD_NODE_VISIT);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        if (evidence == null) return LaterResult.denied("INVALID_ARGUMENT", "缺少站点到访证据。");
        if (goal.siteRefs().size() != 1) return LaterResult.denied("MISSING_SITE_REF", "站点到访目标必须引用唯一站点。");
        String siteRef = goal.siteRefs().get(0);
        LaterSite site = content.sites().get(siteRef);
        if (site == null) return LaterResult.denied("SITE_UNRESOLVED", "站点未解析：" + siteRef);
        if (!primaryWorld().equals(evidence.worldName()) || !site.worldName().equals(evidence.worldName())) {
            return LaterResult.denied("WRONG_WORLD", "到访世界与冻结世界不匹配。");
        }
        if (!finite(evidence.playerX(), evidence.playerY(), evidence.playerZ())) {
            return LaterResult.denied("INVALID_POSITION", "玩家坐标不可用。");
        }
        if (distSq(evidence.playerX(), evidence.playerY(), evidence.playerZ(), site.x(), site.y(), site.z())
                > SITE_VISIT_RADIUS * SITE_VISIT_RADIUS) {
            return LaterResult.denied("OUT_OF_SITE", "玩家不在冻结站点到访范围内。");
        }
        if (evidence.usedCoordCoupon()) return LaterResult.denied("COORD_COUPON_SHORTCUT", "坐标券捷径不可用于站点到访。");
        if (evidence.teleportOrReconnectShortcut()) {
            return LaterResult.denied("TELEPORT_OR_RECONNECT_SHORTCUT", "传送/重连捷径不可用于站点到访。");
        }
        if (!evidence.naturalWalkObserved()) return LaterResult.denied("NATURAL_WALK_REQUIRED", "缺少自然步行到访观测。");
        if (!evidence.chunkLoaded()) return LaterResult.denied("CHUNK_NOT_LOADED", "站点区块未加载，无法确认到访。");
        if (evidence.observedEpochMs() <= 0L) return LaterResult.denied("INVALID_EVIDENCE", "到访时间戳不可用。");
        String receipt = chapterReceipt("visit", goal.goalId() + ":" + siteRef);
        if (receipt == null) return LaterResult.denied("INVALID_RECEIPT", "到访回执标识无效。");
        if (ledger.hasEventDedupKey(receipt)) return LaterResult.denied("ALREADY_CREDITED", "该站点到访节点已登记。");
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("站点到访已登记或写入被阻塞。");
        return finishCredit(goal, credited, "已登记冻结站点的真实自然步行到访。");
    }

    // ------------------------------------------------------------------ MULTI_NODE_SAMPLE_VERIFY

    public LaterResult onNodeSample(UUID player, String goalId, NodeSample sample, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.MULTI_NODE_SAMPLE_VERIFY);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        if (sample == null) return LaterResult.denied("INVALID_ARGUMENT", "缺少节点样本证据。");
        if (!goal.siteRefs().contains(sample.siteRefId())) {
            return LaterResult.denied("SITE_MISMATCH", "节点样本站点引用不在冻结目标内。");
        }
        LaterSite site = content.sites().get(sample.siteRefId());
        if (site == null) return LaterResult.denied("SITE_UNRESOLVED", "节点站点未解析：" + sample.siteRefId());
        if (!sample.nodeId().matches("[A-Za-z0-9_.:-]{1,64}")) {
            return LaterResult.denied("INVALID_NODE_ID", "节点样本标识无效。");
        }
        if (!primaryWorld().equals(sample.worldName()) || !site.worldName().equals(sample.worldName())) {
            return LaterResult.denied("WRONG_WORLD", "节点样本世界与冻结世界不匹配。");
        }
        if (!finite(sample.playerX(), sample.playerY(), sample.playerZ())) {
            return LaterResult.denied("INVALID_POSITION", "节点样本玩家坐标不可用。");
        }
        if (distSq(sample.playerX(), sample.playerY(), sample.playerZ(), site.x(), site.y(), site.z())
                > SITE_VISIT_RADIUS * SITE_VISIT_RADIUS) {
            return LaterResult.denied("OUT_OF_SITE", "玩家不在冻结节点站点范围内。");
        }
        if (sample.usedCoordCoupon()) return LaterResult.denied("COORD_COUPON_SHORTCUT", "坐标券捷径不可用于节点采样。");
        if (sample.teleportOrReconnectShortcut()) {
            return LaterResult.denied("TELEPORT_OR_RECONNECT_SHORTCUT", "传送/重连捷径不可用于节点采样。");
        }
        if (!sample.naturalWalkObserved()) return LaterResult.denied("NATURAL_WALK_REQUIRED", "缺少自然步行到访观测。");
        if (!sample.chunkLoaded()) return LaterResult.denied("CHUNK_NOT_LOADED", "节点区块未加载。");
        if (!sample.directInteraction()) {
            return LaterResult.denied("DIRECT_INTERACTION_REQUIRED", "节点样本必须来自真实直接交互事件。");
        }
        if (sample.observedEpochMs() <= 0L) return LaterResult.denied("INVALID_EVIDENCE", "节点样本时间戳不可用。");
        String namespace = goal.receiptNamespace() == null || goal.receiptNamespace().isBlank()
                ? ("later:c" + chapterId + ":sample:" + goal.goalId())
                : goal.receiptNamespace();
        String receipt = receiptToken(namespace, sample.siteRefId() + ":" + sample.nodeId());
        if (receipt == null) return LaterResult.denied("INVALID_RECEIPT", "节点样本回执标识无效。");
        if (goal.disallowReusingC8RouteReceipt() || goal.disallowReusingC8OrC12RouteReceipt()) {
            if (reusedLegacyRouteReceipt(sample.nodeId()) || reusedLegacyRouteReceipt(sample.siteRefId())) {
                return LaterResult.denied("ROUTE_RECEIPT_REUSE_FORBIDDEN", "禁止复用 C8/C12 航线回执登记节点样本。");
            }
        }
        if (ledger.hasEventDedupKey(receipt)) return LaterResult.denied("ALREADY_CREDITED", "该节点样本已登记。");
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("节点样本已登记或写入被阻塞。");
        return finishCredit(goal, credited, "已登记真实直接交互节点样本（站点=" + sample.siteRefId()
                + "，节点=" + sample.nodeId() + "）。");
    }

    // ------------------------------------------------------------------ VALID_COMBAT_KILL / hybrid kill

    public LaterResult onValidCombatKill(UUID player, String goalId, CombatKill evidence, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.VALID_COMBAT_KILL);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        Problem kill = validateCombatKill(evidence, true, true,
                goal.excludeDefenseEventMobs(), goal.requirePlayerDamage(), goal.excludeAutomatedDeath());
        if (kill != null) return denied(kill);
        if (!goal.preferredVariants().isEmpty() && !goal.preferredVariants().contains(evidence.zombieVariant())) {
            return LaterResult.denied("UNRECOGNIZED_VARIANT", "该感染者变种不属于冻结偏好样本列表。");
        }
        if (evidence.rawEventId().isEmpty() || evidence.rawEventId().length() > 96) {
            return LaterResult.denied("INVALID_EVIDENCE", "击杀事件身份标识缺失或越界。");
        }
        String receipt = chapterReceipt("kill", goal.goalId() + ":" + evidence.rawEventId());
        if (receipt == null) return LaterResult.denied("INVALID_RECEIPT", "击杀回执标识无效。");
        if (ledger.hasEventDedupKey(receipt)) return LaterResult.denied("DUPLICATE_EVENT", "该击杀事件已登记。");
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, player, receipt, 1);
        if (credited <= 0) return creditDenied("击杀事件已登记或写入被阻塞。");
        return finishCredit(goal, credited, "已登记合格有效战斗击杀。");
    }

    private Problem validateCombatKill(CombatKill evidence, boolean requireManagedZombie,
                                       boolean excludeTurnedZombie, boolean excludeDefenseEventMob,
                                       boolean requirePlayerDamage, boolean excludeAutomatedDeath) {
        if (evidence == null) return new Problem("INVALID_ARGUMENT", "缺少战斗击杀事件证据。");
        if (!primaryWorld().equals(evidence.worldName())) return new Problem("WRONG_WORLD", "击杀事件世界不匹配。");
        if (!evidence.rawEventId().matches("[A-Za-z0-9_.:-]{1,96}")) {
            return new Problem("INVALID_EVIDENCE", "击杀事件身份标识缺失或越界。");
        }
        if (!evidence.victimType().matches("[A-Za-z0-9_.:-]{1,64}") || !"ZOMBIE".equals(evidence.victimType())) {
            return new Problem("INVALID_TARGET", "只登记合格托管僵尸，玩家或非僵尸目标不计分。");
        }
        if (evidence.origin() == null) return new Problem("INVALID_EVIDENCE", "击杀事件缺少生物来源分类。");
        if (evidence.origin() == KillOrigin.DEFENSE_EVENT && excludeDefenseEventMob) {
            return new Problem("DEFENSE_EVENT_MOB", "防御事件生物不计入清障/样本进度。");
        }
        if (evidence.origin() == KillOrigin.SPAWNER_FARM && excludeAutomatedDeath) {
            return new Problem("SPAWNER_FARM_DROP", "刷怪塔/刷怪笼自动掉落击杀不计入进度。");
        }
        if (evidence.origin() != KillOrigin.NATURAL) {
            return new Problem("INVALID_EVIDENCE", "击杀事件来源分类不受支持。");
        }
        if (requireManagedZombie && !evidence.managedZombie()) {
            return new Problem("UNMANAGED_ZOMBIE", "非合格托管僵尸不计入进度。");
        }
        if (excludeTurnedZombie && evidence.turnedZombie()) {
            return new Problem("TURNED_ZOMBIE", "被转化/感染产生的僵尸不计入进度。");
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
            return new Problem("STALE_COMBAT_RECORD", "玩家近期伤害记录已过期。");
        }
        if (evidence.playerDamageBasisPoints() < 0 || evidence.playerDamageBasisPoints() > 10_000) {
            return new Problem("INVALID_EVIDENCE", "玩家伤害占比越界。");
        }
        if (requirePlayerDamage && evidence.playerDamageBasisPoints() < MIN_COMBAT_DAMAGE_BASIS_POINTS) {
            return new Problem("INSUFFICIENT_PLAYER_DAMAGE", "玩家近期直接伤害不足 50%。");
        }
        return null;
    }

    // ------------------------------------------------------------------ ADAPTER_ONE_OF_GROUP (medical + kill)

    public MedicalReservation beginMedicalUse(UUID player, String goalId, String rawEventId,
                                              MedicalUse before, String world, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return new MedicalReservation(false, null, wl);
        LaterResult access = checkAccess(proof);
        if (access != null) return new MedicalReservation(false, null, access);
        if (!medicalNativeEnabled) {
            return new MedicalReservation(false, null, LaterResult.denied(CODE_MEDICAL_NATIVE_BLOCKED,
                    "真实医疗原生算子未启用/未验收，医疗轨已显式阻塞（不以模拟进度代替）。"));
        }
        LaterGoal goal = resolveGoal(goalId, OperationKind.ADAPTER_ONE_OF_GROUP);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return new MedicalReservation(false, null, denied(ready));
        if (!primaryWorld().equals(world)) {
            return new MedicalReservation(false, null, LaterResult.denied("WRONG_WORLD", "医疗使用世界与冻结世界不匹配。"));
        }
        if (rawEventId == null || !rawEventId.trim().matches("[A-Za-z0-9_.:-]{1,96}")) {
            return new MedicalReservation(false, null, LaterResult.denied("INVALID_EVENT_ID", "缺少可核验的真实医疗事件编号。"));
        }
        if (before == null) {
            return new MedicalReservation(false, null, LaterResult.denied("INVALID_ARGUMENT", "缺少医疗使用前原生状态快照。"));
        }
        if (before.selfHarmOrForcedInfection()) {
            return new MedicalReservation(false, null, LaterResult.denied("SELF_HARM_EXCLUDED", "自伤或强制感染不纳入医疗轨计分。"));
        }
        LaterTrack medicalTrack = goal.track(OperationKind.MEDICAL_EFFECTIVE_USE);
        if (medicalTrack == null) {
            return new MedicalReservation(false, null, LaterResult.denied("GOAL_MISSING", "混合目标缺少医疗有效使用轨。"));
        }
        if (!medicalTrack.medicines().contains(before.medicineId())) {
            return new MedicalReservation(false, null, LaterResult.denied("UNKNOWN_MEDICINE",
                    "该物品不是冻结目标认可的医疗药品：" + before.medicineId()));
        }
        if (before.handAmount() < 1) {
            return new MedicalReservation(false, null, LaterResult.denied("NO_MEDICINE_IN_HAND", "主手中没有可使用的药品。"));
        }
        if (!before.infectionObservable()) {
            return new MedicalReservation(false, null, LaterResult.denied(CODE_MEDICAL_UNOBSERVABLE_PENDING,
                    "感染状态读取失败（不可观测），本次药品使用不预留、不计分。"));
        }
        if (!before.infected()) {
            return new MedicalReservation(false, null, LaterResult.denied("NOT_INFECTED_NO_EFFECT",
                    "当前未处于感染态，药品不会生效也不消耗。"));
        }
        String receipt = hybridReceipt(rawEventId.trim());
        if (receipt == null) {
            return new MedicalReservation(false, null, LaterResult.denied("INVALID_EVENT_ID", "医疗事件回执标识无效。"));
        }
        if (ledger.hasEventDedupKey(receipt) || ledger.hasEventDedupKey("c7:hybrid:" + rawEventId.trim())) {
            return new MedicalReservation(false, null, LaterResult.denied("ALREADY_CREDITED", "该真实事件已登记，禁止重复或跨章复用。"));
        }
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return new MedicalReservation(false, null, blocked);
        Optional<PendingHybridMedicalTx> reserved;
        try {
            reserved = ledger.reserveHybridMedicalTx(receipt, chapterId, goal.goalId(), player, before.medicineId());
        } catch (RuntimeException ex) {
            return new MedicalReservation(false, null, LaterResult.denied("LEDGER_FAULT", "医疗事务预留写入异常，未计分。"));
        }
        if (reserved.isEmpty()) {
            return new MedicalReservation(false, null, LaterResult.denied("RESERVE_REFUSED", "无法预留医疗事务（目标已满、已暂停或锁定）。"));
        }
        pendingMedicalBefore.put(reserved.get().txId(), before);
        return new MedicalReservation(true, reserved.get().txId(), null);
    }

    public LaterResult completeMedicalUse(String txId, MedicalUse after, OpenProof proof) {
        if (txId == null || txId.isBlank()) return LaterResult.denied("INVALID_TX", "缺少医疗事务编号。");
        LaterResult state = checkProofAndState(proof);
        if (state != null) return state;
        Optional<PendingHybridMedicalTx> pendingOpt = ledger.pendingHybridMedicalTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return LaterResult.denied("MEDICAL_TX_NOT_FOUND", "医疗事务不存在或已核销：" + txId);
        }
        PendingHybridMedicalTx tx = pendingOpt.get();
        if (tx.chapterId() != chapterId) {
            return LaterResult.denied("WRONG_CHAPTER", "该医疗事务不属于第 " + chapterId + " 章：" + txId);
        }
        LaterGoal goal = goalsById.get(tx.goalId());
        if (goal == null || goal.operationKind() != OperationKind.ADAPTER_ONE_OF_GROUP) {
            return LaterResult.denied("GOAL_MISSING", "混合目标不存在：" + tx.goalId());
        }
        MedicalUse before = pendingMedicalBefore.get(txId);
        if (before == null || after == null || !before.infectionObservable() || !after.infectionObservable()) {
            return new LaterResult(false, false, CODE_MEDICAL_UNOBSERVABLE_PENDING,
                    "药品使用前后状态不可观测，事务 " + txId + " 保持待核对（未记分、未解除预留）。",
                    goal.goalId(), 0, ledger.goalCount(chapterId, goal.goalId()), goal.target());
        }
        if (before.selfHarmOrForcedInfection() || after.selfHarmOrForcedInfection()) {
            try {
                if (!ledger.resolveHybridMedicalTx(txId, false)) {
                    return LaterResult.denied("RESOLVE_FAILED", "医疗事务核销失败：" + txId);
                }
            } catch (RuntimeException ex) {
                return LaterResult.denied("LEDGER_FAULT", "医疗事务核销异常，等待管理员核对：" + txId);
            }
            pendingMedicalBefore.remove(txId);
            return new LaterResult(false, false, "SELF_HARM_EXCLUDED",
                    "自伤或强制感染不纳入医疗轨计分，本次事务已解除且未记分。",
                    goal.goalId(), 0, ledger.goalCount(chapterId, goal.goalId()), goal.target());
        }
        if (!tx.medicineId().equals(before.medicineId()) || !tx.medicineId().equals(after.medicineId())) {
            return new LaterResult(false, false, CODE_MEDICAL_DIFF_UNCERTAIN_PENDING,
                    "药品身份前后不一致，事务 " + txId + " 保持待核对（未记分、未解除预留）。",
                    goal.goalId(), 0, ledger.goalCount(chapterId, goal.goalId()), goal.target());
        }
        int consumed = before.handAmount() - after.handAmount();
        boolean stateChanged = before.infected() != after.infected()
                || before.remainingSeconds() != after.remainingSeconds();
        boolean effective;
        if (consumed == 0 && !stateChanged) {
            effective = false;
        } else if (consumed == 1 && before.infected()) {
            effective = Era1C3Engine.isEffectiveMedicalUse(tx.medicineId(), before.toC3Snapshot(), after.toC3Snapshot());
        } else {
            return new LaterResult(false, false, CODE_MEDICAL_DIFF_UNCERTAIN_PENDING,
                    "药品使用差分不确定，事务 " + txId + " 保持待核对。",
                    goal.goalId(), 0, ledger.goalCount(chapterId, goal.goalId()), goal.target());
        }
        try {
            if (!ledger.resolveHybridMedicalTx(txId, effective)) {
                return LaterResult.denied("RESOLVE_FAILED", "医疗事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return LaterResult.denied("LEDGER_FAULT", "医疗事务核销异常，等待管理员核对：" + txId);
        }
        pendingMedicalBefore.remove(txId);
        if (!effective) {
            return new LaterResult(false, false, "NO_EFFECTIVE_USE",
                    "本次药品使用未产生可验证真实疗效，不计入混合目标进度。",
                    goal.goalId(), 0, ledger.goalCount(chapterId, goal.goalId()), goal.target());
        }
        return finishCredit(goal, tx.amount(), "真实医疗救治已计入混合目标（+16）。");
    }

    public LaterResult reconcilePendingMedical(String txId, boolean verifiedEffectiveUse) {
        Optional<PendingHybridMedicalTx> pendingOpt = ledger.pendingHybridMedicalTx();
        if (pendingOpt.isEmpty() || !pendingOpt.get().txId().equals(txId)) {
            return LaterResult.denied("NOT_FOUND", "未找到匹配的待核对医疗事务：" + txId);
        }
        PendingHybridMedicalTx tx = pendingOpt.get();
        if (tx.chapterId() != chapterId) {
            return LaterResult.denied("WRONG_CHAPTER", "该医疗事务不属于第 " + chapterId + " 章：" + txId);
        }
        if (!actorAllowed(tx.player())) {
            return LaterResult.denied("NON_WHITELISTED_PLAYER", "拒绝核销不在允许行动身份策略内的待核对医疗事务。");
        }
        LaterGoal goal = goalsById.get(tx.goalId());
        if (goal == null || goal.operationKind() != OperationKind.ADAPTER_ONE_OF_GROUP) {
            return LaterResult.denied("WRONG_GOAL", "该待核对事务不是混合目标：" + txId);
        }
        try {
            if (!ledger.resolveHybridMedicalTx(txId, verifiedEffectiveUse)) {
                return LaterResult.denied("RESOLVE_FAILED", "医疗事务核销失败：" + txId);
            }
        } catch (RuntimeException ex) {
            return LaterResult.denied("LEDGER_FAULT", "医疗事务核销异常，等待管理员核对：" + txId);
        }
        pendingMedicalBefore.remove(txId);
        return new LaterResult(true, ledger.isChapterCompleted(chapterId), "RECONCILED",
                "AUDIT_MEDICAL_RECONCILE txId=" + txId + " effective=" + verifiedEffectiveUse,
                goal.goalId(), verifiedEffectiveUse ? tx.amount() : 0,
                ledger.goalCount(chapterId, goal.goalId()), goal.target());
    }

    public LaterResult onHybridKill(UUID player, String goalId, CombatKill evidence, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.ADAPTER_ONE_OF_GROUP);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        LaterTrack killTrack = goal.track(OperationKind.VALID_COMBAT_KILL);
        if (killTrack == null) return LaterResult.denied("GOAL_MISSING", "混合目标缺少合格击杀轨。");
        Problem kill = validateCombatKill(evidence, killTrack.requireManagedZombie(),
                killTrack.excludeTurnedZombie(), killTrack.excludeDefenseEventMobs(),
                killTrack.requirePlayerDamage(), killTrack.excludeAutomatedDeath());
        if (kill != null) return denied(kill);
        String receipt = hybridReceipt(evidence.rawEventId());
        if (receipt == null) return LaterResult.denied("INVALID_EVIDENCE", "混合击杀事件回执标识无效。");
        if (ledger.hasEventDedupKey(receipt) || ledger.hasEventDedupKey("c7:hybrid:" + evidence.rawEventId())) {
            return LaterResult.denied("DUPLICATE_EVENT", "该真实事件已登记，禁止重复或跨章复用。");
        }
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditHybridKillSafe(goal, player, receipt);
        if (credited <= 0) return creditDenied("该击杀事件已计入、目标已满或写入被阻塞。");
        return finishCredit(goal, credited, "已登记合格清障击杀 +" + credited + "（混合目标共享上限）。");
    }

    private String hybridReceipt(String rawEventId) {
        if (rawEventId == null || rawEventId.trim().isEmpty()) return null;
        return chapterReceipt("hybrid", rawEventId.trim());
    }

    // ------------------------------------------------------------------ TEAM_PRODUCTION_ORDER

    public static boolean validMachineSnapshotShape(MachineFinishSnapshot snapshot) {
        if (snapshot == null) return false;
        if (snapshot.worldName().isEmpty() || snapshot.worldName().length() > 64) return false;
        if (!snapshot.machineSlimefunId().matches("[A-Z][A-Z0-9_]{1,63}")) return false;
        if (!LaterChapterModels.EVENT_SOURCE_ASYNC_MACHINE.equals(snapshot.eventSource())) return false;
        if (snapshot.eventToken().isEmpty() || snapshot.eventToken().length() > 64
                || !snapshot.eventToken().matches("[A-Za-z0-9_.:-]{1,64}")) return false;
        if (snapshot.observedEpochMs() <= 0L) return false;
        if (Math.abs((long) snapshot.blockX()) > (long) MAX_COORD
                || Math.abs((long) snapshot.blockY()) > (long) MAX_COORD
                || Math.abs((long) snapshot.blockZ()) > (long) MAX_COORD) return false;
        return validRecipeList(snapshot.recipeInputs()) && validRecipeList(snapshot.recipeOutputs());
    }

    private static boolean validRecipeList(List<RecipeItem> items) {
        if (items == null || items.isEmpty() || items.size() > MAX_RECIPE_ITEMS) return false;
        TreeMap<String, Integer> totals = new TreeMap<>();
        for (RecipeItem item : items) {
            if (item == null || !Era2C5Models.validItemToken(item.itemId())
                    || item.amount() <= 0 || item.amount() > MAX_ITEM_AMOUNT) return false;
            String id = item.itemId().trim().toUpperCase(Locale.ROOT);
            long sum = (long) totals.getOrDefault(id, 0) + item.amount();
            if (sum > MAX_ITEM_AMOUNT) return false;
            totals.put(id, (int) sum);
        }
        return !totals.isEmpty();
    }

    /** Async-safe handoff: shape validation + bounded queue only; never touches world/ledger/player. */
    public boolean enqueueAsyncMachineSnapshot(MachineFinishSnapshot snapshot) {
        if (!validMachineSnapshotShape(snapshot)) return false;
        return pendingMachineSnapshots.offer(snapshot);
    }

    public List<LaterResult> processPendingTeamOrders(Map<String, TeamFacilityRegistration> registrationsByFacilityKey,
                                                      OpenProof proof) {
        Map<String, TeamFacilityRegistration> regs = registrationsByFacilityKey == null
                ? Map.of() : registrationsByFacilityKey;
        List<LaterResult> results = new ArrayList<>();
        MachineFinishSnapshot snapshot;
        while ((snapshot = pendingMachineSnapshots.poll()) != null) {
            TeamFacilityRegistration registration = regs.get(snapshot.facilityCoordKey());
            results.add(onTeamProductionSnapshot(snapshot, registration, proof));
        }
        return List.copyOf(results);
    }

    public LaterResult onTeamProductionSnapshot(MachineFinishSnapshot snapshot,
                                                TeamFacilityRegistration registration,
                                                OpenProof proof) {
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        if (snapshot == null) {
            return LaterResult.denied("INVALID_MACHINE_EVIDENCE", "缺少真实机器完成事件证据，已显式阻塞。");
        }
        LaterGoal goal = null;
        for (LaterGoal g : goals) {
            if (g.operationKind() == OperationKind.TEAM_PRODUCTION_ORDER
                    && snapshot.machineSlimefunId().equals(g.slimefunMachineId())) {
                if (goal != null) return LaterResult.denied("WRONG_MACHINE", "机器 ID 匹配多个冻结订单。");
                goal = g;
            }
        }
        if (goal == null) return LaterResult.denied("WRONG_MACHINE", "机器 ID 不属于第 " + chapterId + " 章团队生产订单。");
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        if (!validMachineSnapshotShape(snapshot)) {
            return LaterResult.denied("INVALID_MACHINE_EVIDENCE",
                    "机器事件字段不完整/越界或不是合法原生 AsyncMachineOperationFinishEvent 完成事件。");
        }
        if (!primaryWorld().equals(snapshot.worldName())) {
            return LaterResult.denied("WRONG_WORLD", "机器快照世界与冻结世界不匹配。");
        }
        LaterSite hub = content.sites().get(LaterChapterModels.HUB_SITE_ID);
        if (hub == null) return LaterResult.denied("HUB_SITE_UNRESOLVED", "冻结内容缺少已解析枢纽站点。");
        if (!withinZone(snapshot.worldName(), snapshot.blockX(), snapshot.blockY(), snapshot.blockZ(), hub)) {
            return LaterResult.denied("OUTSIDE_HUB", "机器位置不在冻结枢纽站点许可区域内。");
        }
        Problem regProblem = validateTeamRegistration(snapshot, registration, goal, hub);
        if (regProblem != null) return denied(regProblem);
        if (!recipePolicy.configured(snapshot.machineSlimefunId())) {
            return LaterResult.denied("RECIPE_NOT_VERIFIED", "未注入该机器的 Root 已验证具体配方清单，真实事件显式阻塞。");
        }
        Optional<Era3C9RecipePolicy.Recipe> matched = recipePolicy.match(
                snapshot.machineSlimefunId(), snapshot.recipeInputs(), snapshot.recipeOutputs());
        if (matched.isEmpty()) {
            return LaterResult.denied("RECIPE_MISMATCH", "机器输入/产出不符合已登记的具体配方。");
        }
        String receipt = chapterReceipt("prod", snapshot.eventToken());
        if (receipt == null) return LaterResult.denied("INVALID_RECEIPT", "生产回执标识无效。");
        String token = snapshot.eventToken();
        if (ledger.hasEventDedupKey(receipt)
                || ledger.hasEventDedupKey("c5:prod:" + token)
                || ledger.hasEventDedupKey("c6:coal:" + token)
                || ledger.hasEventDedupKey("c9:prod:" + token)) {
            return LaterResult.denied("DUPLICATE_OPERATION", "该机器 operation 已在当前或前置章节登记，禁止重复/跨章复用。");
        }
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, registration.teamRepresentative(), receipt, 1);
        if (credited <= 0) return creditDenied("机器成功证据已计入或写入被阻塞。");
        return finishCredit(goal, credited, "真实机器完成事件已计入（机器=" + snapshot.machineSlimefunId()
                + "，配方=" + matched.get().canonicalKey() + "，团队=" + registration.teamId()
                + "，登记代表=" + registration.teamRepresentative() + "）。");
    }

    private Problem validateTeamRegistration(MachineFinishSnapshot snapshot, TeamFacilityRegistration registration,
                                             LaterGoal goal, LaterSite hub) {
        if (registration == null) {
            return new Problem("TEAM_OWNERSHIP_UNVERIFIED",
                    "未提供与机器坐标匹配的显式团队登记；禁止从附近玩家、在线人数或异步事件猜测归因。");
        }
        if (!primaryWorld().equals(registration.worldName())) {
            return new Problem("WRONG_WORLD", "机器登记世界与冻结世界不匹配。");
        }
        if (!registration.facilityKey().equals(snapshot.facilityCoordKey())
                || registration.x() != snapshot.blockX() || registration.y() != snapshot.blockY()
                || registration.z() != snapshot.blockZ()
                || !registration.machineSlimefunId().equals(snapshot.machineSlimefunId())
                || goal.slimefunMachineId() == null
                || !goal.slimefunMachineId().equals(registration.machineSlimefunId())) {
            return new Problem("FACILITY_MISMATCH", "机器位置、机器 ID 或团队登记与冻结订单不一致。");
        }
        if (hub == null || !withinZone(registration.worldName(), registration.x(), registration.y(),
                registration.z(), hub)) {
            return new Problem("OUTSIDE_HUB", "机器登记坐标不在冻结枢纽站点许可区域内。");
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
        if (!actorAllowed(representative)) {
            return new Problem("NON_WHITELISTED_PARTICIPANT", "团队登记代表不符合允许的行动身份策略。");
        }
        for (UUID member : members) {
            if (!actorAllowed(member)) {
                return new Problem("UNAUTHORIZED_TEAM_MEMBER", "团队登记包含不符合允许行动身份策略的成员。");
            }
        }
        if (!validScope(registration.scope(), LaterChapterModels.HUB_SITE_ID)
                || !componentMatchesScope(registration.scope(), registration.worldName(),
                registration.x(), registration.y(), registration.z(), representative, hub)) {
            return new Problem("LICENSE_UNVERIFIED", "机器登记许可范围与真实领地政策不一致。");
        }
        return null;
    }

    // ------------------------------------------------------------------ BOAT_ROUTE_RUN / VOYAGE_WATER_CHUNKS

    public LaterResult onRouteSample(UUID player, String goalId, RouteSample sample,
                                     boolean usedCoordCoupon, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.BOAT_ROUTE_RUN);
        if (goal == null) goal = resolveGoal(goalId, OperationKind.VOYAGE_WATER_CHUNKS);
        if (goal == null) return LaterResult.denied("UNKNOWN_GOAL", "未找到第 " + chapterId + " 章航线/航行目标：" + goalId);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        Era2C8RouteBridge bridge = routeBridges.get(goal.goalId());
        if (bridge == null) return LaterResult.denied("ROUTE_GEOMETRY_NOT_CONFIGURED", "缺少冻结航线几何配置。");
        if (sample == null) return LaterResult.denied("INVALID_ARGUMENT", "缺少航线采样。");
        if (!player.equals(sample.playerId())) {
            bridge.clearPlayer(player);
            return LaterResult.denied("INVALID_ARGUMENT", "采样玩家身份与当前操作者不一致。");
        }
        if (usedCoordCoupon) {
            bridge.clearPlayer(player);
            return LaterResult.denied("COORD_COUPON_SHORTCUT", "坐标券捷径不可用于航线/航行目标。");
        }
        boolean route = goal.operationKind() == OperationKind.BOAT_ROUTE_RUN;
        Step step = route ? bridge.sampleRoute(sample) : bridge.sampleVoyage(sample);
        if (step.outcome() == Outcome.COMPLETED) {
            String eventId = step.eventId();
            if (eventId == null || eventId.isBlank() || eventId.length() > 96
                    || !eventId.matches("[A-Za-z0-9_.:-]{1,96}")) {
                return LaterResult.denied("INVALID_TRACKER_EVENT", "航线完成但缺少真实 tracker 事件号。");
            }
            String base = goal.receiptNamespace() != null && !goal.receiptNamespace().isBlank()
                    ? goal.receiptNamespace()
                    : ("later:c" + chapterId + (route ? ":route" : ":voyage"));
            String receipt = receiptToken(base, eventId);
            if (receipt == null) return LaterResult.denied("INVALID_TRACKER_EVENT", "航线回执标识无效或超过账本上限。");
            if (goal.disallowReusingC8RouteReceipt() || goal.disallowReusingC8OrC12RouteReceipt()) {
                if (reusedLegacyRouteReceipt(eventId)) {
                    return LaterResult.denied("ROUTE_RECEIPT_REUSE_FORBIDDEN", "禁止复用 C8/C12 航线回执。");
                }
            }
            if (ledger.hasEventDedupKey(receipt)) return LaterResult.denied("ALREADY_CREDITED", "该航线完成事件已登记。");
            LaterResult blocked = ledgerBlocked();
            if (blocked != null) return blocked;
            int credited = creditObservationSafe(goal, player, receipt, 1);
            if (credited <= 0) return creditDenied("航线完成事件已登记或写入被阻塞。");
            return finishCredit(goal, credited, route
                    ? "已按真实原版载具/水面与冻结航线完成船只航线。"
                    : "已登记冻结水域走廊内真实乘船跨区块 +1（同区块不重复计分）。");
        }
        if (step.outcome() == Outcome.RESET) {
            return LaterResult.denied(route ? "ROUTE_RESET" : "VOYAGE_RESET", "航线采样已重置：" + step.reason());
        }
        if (step.outcome() == Outcome.IGNORED) {
            return LaterResult.denied(route ? "ROUTE_IGNORED" : "VOYAGE_IGNORED", "航线采样未计入：" + step.reason());
        }
        return new LaterResult(false, false, route ? "ROUTE_IN_PROGRESS" : "VOYAGE_IN_PROGRESS",
                "航线进行中，已通过检查点索引 " + step.checkpointIndex() + "/" + step.totalCheckpoints(),
                goal.goalId(), 0, ledger.goalCount(chapterId, goal.goalId()), goal.target());
    }

    public void clearRouteProgress(UUID player) {
        for (Era2C8RouteBridge bridge : routeBridges.values()) bridge.clearPlayer(player);
    }

    private boolean reusedLegacyRouteReceipt(String token) {
        if (token == null || token.isBlank()) return false;
        for (String key : List.of(
                "c8:route:" + token,
                "c8:voyage:" + token,
                "era3_c12_fleet_route_v1:" + token,
                "later:c12:route:" + token,
                "later:c12:voyage:" + token)) {
            if (ledger.hasEventDedupKey(key)) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ CONTROLLED_DEFENSE_EVENT + bonus

    private static LaterResult notEvaluated(String message) {
        return LaterResult.denied("NOT_EVALUATED", message);
    }

    private boolean sharedCombatEventAlreadyUsed(UUID eventId) {
        if (eventId == null) return false;
        for (String key : LaterCombatPolicy.allSharedEventDedupKeys(eventId)) {
            if (ledger.hasEventDedupKey(key)) return true;
        }
        return false;
    }

    /**
     * C13/C16 controlled defense. A real native in-flight {@link SeasonDefenseReceipt} verified by
     * the Root authority is credited ONLY through the existing shared target=1 ledger path
     * ({@link SeasonLedger#creditSharedDefenseContribution(int, SeasonDefenseReceipt)}) with real
     * multi-participant kill weights. There is NO top-killer single-player main-target fallback and
     * no top-killer fallback at all; the optional weight-0 zero-damage condition keeps its existing
     * evidence-gated observation path.
     */
    public DefenseOutcome onDefenseSuccess(String goalId, SeasonDefenseReceipt receipt,
                                           Era1C4Engine.DefenseReceiptAuthority authority, OpenProof proof) {
        LaterResult access = checkAccess(proof);
        if (access != null) return new DefenseOutcome(access, notEvaluated("主防守未成功。"));
        LaterGoal goal = resolveGoal(goalId, OperationKind.CONTROLLED_DEFENSE_EVENT);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return new DefenseOutcome(denied(ready), notEvaluated("主防守未成功。"));
        if (receipt == null) {
            return new DefenseOutcome(LaterResult.denied("INVALID_DEFENSE_RECEIPT", "缺少站防成功回执。"),
                    notEvaluated("主防守未成功。"));
        }
        if (authority == null) {
            return new DefenseOutcome(LaterResult.denied("DEFENSE_AUTHORITY_REQUIRED", "缺少 Root 受控防守 authority。"),
                    notEvaluated("主防守未成功。"));
        }
        LaterCombatPolicy.DefenseTarget target = LaterCombatPolicy.defenseTarget(chapterId, goal.goalId());
        if (target == null) {
            return new DefenseOutcome(LaterResult.denied("DEFENSE_TARGET_NOT_AUTHORIZED",
                    "冻结防守目标不属于已授权的 C13/C16 共享目标：" + goal.goalId()),
                    notEvaluated("主防守未成功。"));
        }
        if (!goal.goalId().equals(receipt.chapterGoalId())) {
            return new DefenseOutcome(LaterResult.denied("WRONG_GOAL", "回执目标不是当前冻结防守目标。"),
                    notEvaluated("主防守未成功。"));
        }
        if (!primaryWorld().equals(receipt.world()) || !target.world().equals(receipt.world())) {
            return new DefenseOutcome(LaterResult.denied("WRONG_WORLD", "回执世界与冻结世界不匹配。"),
                    notEvaluated("主防守未成功。"));
        }
        if (goal.target() != 1 || !goal.mandatory()
                || !goal.siteRefs().equals(List.of(target.siteRef()))
                || !target.siteRef().equals(receipt.siteId())) {
            return new DefenseOutcome(LaterResult.denied("WRONG_SITE",
                    "冻结目标/回执站点与固定公共防守站点不一致：" + receipt.siteId()),
                    notEvaluated("主防守未成功。"));
        }
        if (goal.leaseServiceRef() == null || !LaterCombatPolicy.LEASE_SERVICE_REF.equals(goal.leaseServiceRef())
                || goal.mobTagPdc() == null || !LaterCombatPolicy.DEFENSE_MOB_TAG_PDC.equals(goal.mobTagPdc())) {
            return new DefenseOutcome(LaterResult.denied("GOAL_CONTRACT_MISMATCH",
                    "冻结防守目标的租约服务或 PDC 标签与已验证契约不一致。"),
                    notEvaluated("主防守未成功。"));
        }
        LaterSite site = content.sites().get(target.siteRef());
        if (site == null || !site.worldName().equals(primaryWorld())) {
            return new DefenseOutcome(LaterResult.denied("SITE_UNRESOLVED", "防守站点未解析：" + target.siteRef()),
                    notEvaluated("主防守未成功。"));
        }
        boolean siteBinding;
        try {
            siteBinding = authority.verifySiteBinding(receipt, target.siteRef(), primaryWorld());
        } catch (RuntimeException ex) {
            siteBinding = false;
        }
        if (!siteBinding) {
            return new DefenseOutcome(LaterResult.denied("WRONG_SITE", "真实防守 authority 拒绝回执站点绑定。"),
                    notEvaluated("主防守未成功。"));
        }
        if (!SeasonDefensePolicy.isValidReceiptShape(receipt.participants().size(), receipt.waves(),
                receipt.perWave(), receipt.startedAtMs(), receipt.completedAtMs())) {
            return new DefenseOutcome(LaterResult.denied("INVALID_DEFENSE_RECEIPT", "站防回执参与者/波次/时长超出契约边界。"),
                    notEvaluated("主防守未成功。"));
        }
        for (UUID participant : receipt.participants()) {
            if (!actorAllowed(participant)) {
                return new DefenseOutcome(LaterResult.denied("NON_WHITELISTED_PARTICIPANT", "回执包含不符合允许行动身份策略的参与者。"),
                        notEvaluated("主防守未成功。"));
            }
        }
        for (UUID killer : receipt.mobKills().values()) {
            if (!receipt.participants().contains(killer)) {
                return new DefenseOutcome(LaterResult.denied("INVALID_KILL_EVIDENCE", "存在不属于回执参与者的击杀证据。"),
                        notEvaluated("主防守未成功。"));
            }
        }
        boolean leaseVerified;
        try {
            leaseVerified = authority.verifyDefenseLease(receipt);
        } catch (RuntimeException ex) {
            leaseVerified = false;
        }
        if (!leaseVerified) {
            return new DefenseOutcome(LaterResult.denied("DEFENSE_LEASE_UNVERIFIED", "未通过真实 RegionSpawnBudget lease 核验。"),
                    notEvaluated("主防守未成功。"));
        }
        String eventId = receipt.eventId().toString();
        String mainReceipt = chapterReceipt("defense", goalId + ":" + eventId);
        if (mainReceipt == null) {
            return new DefenseOutcome(LaterResult.denied("INVALID_DEFENSE_RECEIPT", "防守回执标识无效。"),
                    notEvaluated("主防守未成功。"));
        }
        if (ledger.hasEventDedupKey(mainReceipt)
                || ledger.hasEventDedupKey(receipt.eventDedupKey())
                || ledger.hasEventDedupKey("c8:defense:" + eventId)
                || sharedCombatEventAlreadyUsed(receipt.eventId())) {
            return new DefenseOutcome(LaterResult.denied("ALREADY_CREDITED",
                    "同一站防成功事件已登记，禁止重复/跨目标/跨章复用。"),
                    notEvaluated("主防守未成功。"));
        }
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return new DefenseOutcome(blocked, notEvaluated("账本阻塞。"));
        // Shared target=1 multi-participant kill-weight credit through the existing ledger path.
        // No top-killer single-player fallback and no caller-supplied amount.
        int credited;
        try {
            credited = ledger.creditSharedDefenseContribution(chapterId, receipt);
        } catch (RuntimeException ex) {
            return new DefenseOutcome(LaterResult.denied("LEDGER_FAULT", "站防共享贡献写入异常，等待管理员核对。"),
                    notEvaluated("主防守未成功。"));
        }
        if (credited <= 0) {
            return new DefenseOutcome(LaterResult.denied("DEFENSE_SHARED_CREDIT_REFUSED",
                    "回执已通过真实 authority/lease 核验，但共享账本明确拒绝写入（目标关闭、阻塞、重复、跨目标复用或共享权重无效）；"
                            + "未写入任何进度，不提供 top-killer 回退。"),
                    notEvaluated("主防守未成功。"));
        }
        LaterResult main = new LaterResult(true, ledger.isChapterCompleted(chapterId), "OK",
                "真实受控防守成功回执已按真实参与者击杀权重计入共享目标 target=1（事件 " + eventId + "）。",
                goal.goalId(), credited, ledger.goalCount(chapterId, goal.goalId()), goal.target());

        LaterGoal optionalGoal = resolveGoal(null, OperationKind.DEFENSE_BONUS_CONDITION);
        if (optionalGoal == null) {
            return new DefenseOutcome(main, LaterResult.denied("OPTIONAL_GOAL_ABSENT", "冻结章节未包含可选防守奖励条件。"));
        }
        Problem optionalReady = checkGoalReady(optionalGoal);
        if (optionalReady != null) return new DefenseOutcome(main, denied(optionalReady));
        if (receipt.coreBreached()) {
            return new DefenseOutcome(main, LaterResult.denied("OPTIONAL_CORE_BREACHED", "核心已侵入，可选零损伤条件不计。"));
        }
        boolean zeroProven;
        try {
            zeroProven = authority.verifyZeroCoreDamage(receipt);
        } catch (RuntimeException ex) {
            zeroProven = false;
        }
        if (!zeroProven) {
            return new DefenseOutcome(main, LaterResult.denied("OPTIONAL_CORE_NOT_PROVEN",
                    "缺少 Root 可证明的零核心/信标损伤证据。"));
        }
        UUID actor = topKiller(receipt); // optional weight-0 condition actor only; never the main shared target
        if (actor == null) {
            return new DefenseOutcome(main, LaterResult.denied("INVALID_DEFENSE_RECEIPT", "可选条件没有可归因的真实击杀者。"));
        }
        String optionalReceipt = chapterReceipt("defopt", optionalGoal.goalId() + ":" + eventId);
        if (optionalReceipt == null) {
            return new DefenseOutcome(main, LaterResult.denied("INVALID_RECEIPT", "可选防守回执标识无效。"));
        }
        if (ledger.hasEventDedupKey(optionalReceipt) || ledger.hasEventDedupKey("c8:defopt:" + eventId)) {
            return new DefenseOutcome(main, LaterResult.denied("ALREADY_CREDITED", "可选零损伤条件已登记。"));
        }
        int optionalCredited = creditObservationSafe(optionalGoal, actor, optionalReceipt, 1);
        if (optionalCredited <= 0) {
            return new DefenseOutcome(main, creditDenied("可选零损伤目标写入被阻塞或已计入。"));
        }
        return new DefenseOutcome(main, finishCredit(optionalGoal, optionalCredited,
                "真实防守零核心/信标损伤证明通过，可选条件已计入。"));
    }

    /** Optional weight-0 condition actor selection ONLY; never used for the shared main target. */
    private static UUID topKiller(SeasonDefenseReceipt receipt) {
        if (receipt == null || receipt.mobKills().isEmpty()) return null;
        Map<UUID, Integer> counts = new LinkedHashMap<>();
        for (UUID killer : receipt.mobKills().values()) {
            if (killer != null) counts.merge(killer, 1, Integer::sum);
        }
        return topWeighted(counts);
    }

    private static UUID topWeighted(Map<UUID, Integer> weighted) {
        UUID best = null;
        int bestCount = -1;
        for (var entry : new TreeMap<UUID, Integer>(weighted).entrySet()) {
            int count = entry.getValue();
            if (count > bestCount || (count == bestCount && (best == null
                    || entry.getKey().toString().compareTo(best.toString()) < 0))) {
                best = entry.getKey();
                bestCount = count;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ CONTROLLED_ELITE_OR_MINIBOSS_EVENT

    /**
     * C11/C15/C16 controlled elite/miniboss. A real PDC-tagged multi-phase event receipt carrying
     * real mob UUID/variant/death facts, the single lease and deterministic post-mitigation
     * effective-damage weights is verified by the Root authority and credited ONLY through the
     * existing shared target=1 ledger path ({@link SeasonLedger#creditSharedEliteContribution}).
     * There is NO topWeighted single-player main-target fallback and no caller-supplied amount.
     */
    public LaterResult onEliteEvent(String goalId, EliteContributionReceipt receipt,
                                    EliteContributionAuthority authority, OpenProof proof) {
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.CONTROLLED_ELITE_OR_MINIBOSS_EVENT);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        if (receipt == null) return LaterResult.denied("INVALID_ARGUMENT", "缺少受控精英/小Boss有效伤害回执。");
        if (authority == null) {
            return LaterResult.denied("ELITE_NATIVE_ADAPTER_PENDING",
                    "缺少真实 RegionSpawnBudget lease/PDC 标签/变种/有效伤害核验 authority，原生精英事件适配器待接线。");
        }
        LaterCombatPolicy.EliteTarget target = LaterCombatPolicy.eliteTarget(chapterId, goal.goalId());
        if (target == null) {
            return LaterResult.denied("ELITE_TARGET_NOT_AUTHORIZED",
                    "冻结精英目标不属于已授权的 C11/C15/C16 共享目标：" + goal.goalId());
        }
        Problem evidence = validateEliteReceipt(goal, target, receipt);
        if (evidence != null) return denied(evidence);
        boolean verified;
        try {
            verified = authority.verify(receipt, goal.goalId(), target.siteRef(), primaryWorld());
        } catch (RuntimeException ex) {
            verified = false;
        }
        if (!verified) return LaterResult.denied("ELITE_NATIVE_UNVERIFIED", "真实精英事件 authority 未通过核验。");
        String eventId = receipt.eventId().toString();
        String receiptId = chapterReceipt("elite", goalId + ":" + eventId);
        if (receiptId == null) return LaterResult.denied("INVALID_RECEIPT", "精英事件回执标识无效。");
        if (ledger.hasEventDedupKey(receiptId) || sharedCombatEventAlreadyUsed(receipt.eventId())) {
            return LaterResult.denied("ALREADY_CREDITED", "同一精英/战斗事件已登记，禁止重复或跨目标/跨章复用。");
        }
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        // Shared target=1 effective-damage-weight credit through the existing ledger path.
        // No topWeighted single-player main-target fallback and no caller-supplied amount.
        int credited;
        try {
            credited = ledger.creditSharedEliteContribution(chapterId, receipt);
        } catch (RuntimeException ex) {
            return LaterResult.denied("LEDGER_FAULT", "精英共享贡献写入异常，等待管理员核对。");
        }
        if (credited <= 0) {
            return LaterResult.denied("ELITE_SHARED_CREDIT_REFUSED",
                    "回执已通过真实 authority 核验，但共享账本明确拒绝写入（目标关闭、阻塞、重复、跨目标复用或有效伤害权重无效）；"
                            + "未写入任何进度，不提供 topWeighted 单人主目标回退。");
        }
        return finishCredit(goal, credited, "真实受控精英事件已按有效伤害权重计入共享目标 target=1（事件=" + eventId
                + "，真实阶段目标=" + receipt.mobs().size() + "，贡献者=" + receipt.effectiveDamageUnits().size() + "）。");
    }

    private Problem validateEliteReceipt(LaterGoal goal, LaterCombatPolicy.EliteTarget target,
                                         EliteContributionReceipt r) {
        if (!goal.goalId().equals(target.goalId())) {
            return new Problem("WRONG_GOAL", "精英事件目标与已授权目标不一致。");
        }
        if (!primaryWorld().equals(r.worldName()) || !target.world().equals(r.worldName())) {
            return new Problem("WRONG_WORLD", "精英事件世界不匹配。");
        }
        if (!goal.siteRefs().equals(List.of(target.siteRef())) || !target.siteRef().equals(r.siteId())) {
            return new Problem("SITE_MISMATCH", "精英事件站点与冻结固定公共站点不一致。");
        }
        LaterSite site = content.sites().get(target.siteRef());
        if (site == null || !site.worldName().equals(primaryWorld())) {
            return new Problem("SITE_UNRESOLVED", "精英事件站点未解析：" + target.siteRef());
        }
        if (goal.target() != 1 || !goal.mandatory()) {
            return new Problem("GOAL_MISMATCH", "精英目标契约不是强制 target=1。");
        }
        if (goal.leaseServiceRef() == null || !target.leaseServiceRef().equals(goal.leaseServiceRef())) {
            return new Problem("LEASE_SERVICE_MISMATCH", "精英事件租约服务与冻结契约不一致。");
        }
        if (goal.mobTagPdc() == null || !target.mobTagPdc().equals(goal.mobTagPdc())) {
            return new Problem("MOB_TAG_MISMATCH", "精英事件 PDC 标签与冻结契约不一致。");
        }
        if (!new HashSet<>(goal.variantPool()).equals(new HashSet<>(target.variantPool()))) {
            return new Problem("VARIANT_POOL_MISMATCH", "冻结精英变种池与已验证契约不一致。");
        }
        if (!target.requiresCompletedGoalId().isEmpty()) {
            if (!goal.requiresCompletedGoalIds().contains(target.requiresCompletedGoalId())
                    || !goal.forbidSimultaneousLeaseWith().contains(target.requiresCompletedGoalId())) {
                return new Problem("GOAL_CONTRACT_MISMATCH", "冻结精英目标缺少前序独占租约阶段顺序约束。");
            }
        }
        if (!LaterCombatPolicy.validEliteReceiptShape(r, target)) {
            return new Problem("INVALID_ELITE_RECEIPT",
                    "精英事件回执形状/站点/世界/租约/PDC/变种/真实mob UUID/死亡/有效伤害权重不合法。");
        }
        for (UUID p : r.participants()) {
            if (!actorAllowed(p)) {
                return new Problem("NON_WHITELISTED_PARTICIPANT", "精英事件包含不符合允许行动身份策略的参与者。");
            }
        }
        for (UUID contributor : r.effectiveDamageUnits().keySet()) {
            if (!r.participants().contains(contributor)) {
                return new Problem("INVALID_KILL_EVIDENCE", "精英事件有效伤害贡献不属于参与者。");
            }
            if (!actorAllowed(contributor)) {
                return new Problem("NON_WHITELISTED_PARTICIPANT", "精英事件包含不符合允许行动身份策略的贡献者。");
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ PENDING native proof kinds

    public LaterResult onNetworkIoBatchProof(UUID player, String goalId, NetworkIoBatchProof evidence, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.NETWORK_IO_BATCH_PROOF);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        if (evidence == null) return LaterResult.denied("INVALID_ARGUMENT", "缺少网络 I/O 批次证据。");
        NetworkIoBatchAuthority authority = networkIoBatchAuthority;
        if (authority == null) {
            return LaterResult.denied("NATIVE_ADAPTER_PENDING",
                    "NETWORK_IO_BATCH_PROOF 的 nativeImplStatus=" + goal.nativeImplStatus()
                            + "：未绑定受信原生窗口 authority，明确受阻且未计分。");
        }
        if (!goal.goalId().equals(evidence.goalId())) {
            return LaterResult.denied("WRONG_GOAL", "网络批次证据目标与冻结目标不一致。");
        }
        if (!primaryWorld().equals(evidence.worldName())) {
            return LaterResult.denied("WRONG_WORLD", "网络批次证据世界与冻结世界不匹配。");
        }
        if (goal.siteRefs().size() != 1) {
            return LaterResult.denied("MISSING_SITE_REF", "网络批次目标必须引用唯一冻结站点。");
        }
        String siteRef = goal.siteRefs().get(0);
        LaterSite site = content.sites().get(siteRef);
        if (site == null) return LaterResult.denied("SITE_UNRESOLVED", "网络批次站点未解析：" + siteRef);
        if (!primaryWorld().equals(site.worldName())) {
            return LaterResult.denied("WRONG_WORLD", "网络批次站点世界与冻结世界不匹配。");
        }
        if (!LaterNativeProofPolicy.validWindowToken(evidence.eventToken())) {
            return LaterResult.denied("INVALID_NATIVE_EVIDENCE", "网络批次窗口令牌无效。");
        }
        if (!LaterNativeProofPolicy.EVENT_SOURCE_NETWORK_IO.equals(evidence.eventSource())) {
            return LaterResult.denied("INVALID_NATIVE_EVIDENCE", "网络批次来源不是已观测原生正向输出窗口。");
        }
        if (evidence.observedEpochMs() <= 0L) {
            return LaterResult.denied("INVALID_NATIVE_EVIDENCE", "网络批次观测时间无效。");
        }
        String receipt = chapterReceipt("netio", evidence.eventToken());
        if (receipt == null) return LaterResult.denied("INVALID_RECEIPT", "网络批次回执标识无效。");
        if (ledger.hasEventDedupKey(receipt)) {
            return LaterResult.denied("ALREADY_CREDITED", "该网络批次窗口已登记，禁止重复同回执。");
        }
        NativeProofVerdict verdict;
        try {
            verdict = authority.verifyNetworkIoBatch(evidence, goal.goalId(), primaryWorld(), siteRef);
        } catch (RuntimeException ex) {
            verdict = null;
        }
        if (verdict == null || !verdict.verified()) {
            String code = verdict == null ? "NATIVE_AUTHORITY_FAILED" : verdict.code();
            if (code == null || code.isBlank()) code = "NATIVE_AUTHORITY_FAILED";
            String msg = verdict == null ? "受信原生窗口 authority 核验异常，失败关闭。" : verdict.message();
            return LaterResult.denied(code, msg);
        }
        int units = verdict.units();
        int remaining = goal.target() - ledger.goalCount(chapterId, goal.goalId());
        if (units <= 0 || units > LaterNativeProofPolicy.MAX_NETWORK_BATCHES || units > remaining) {
            return LaterResult.denied("NATIVE_UNITS_OUT_OF_RANGE", "原生窗口核验批次数越界或超过目标余量，拒绝计分。");
        }
        if (!LaterNativeProofPolicy.matchesNetworkItems(evidence.consumed(), evidence.produced(), units)) {
            return LaterResult.denied("NATIVE_ITEMS_MISMATCH", "网络批次输入/产出与完整稳定批次不符。");
        }
        UUID actor = verdict.creditedPlayer();
        if (actor == null || !actor.equals(player) || !actorAllowed(actor)) {
            return LaterResult.denied("NATIVE_ACTOR_MISMATCH", "原生窗口归因代表与调用者不一致或不符合允许行动身份策略。");
        }
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, actor, receipt, units);
        if (credited <= 0) return creditDenied("网络批次已登记、目标已满或写入被阻塞。");
        return finishCredit(goal, credited, "真实原生 Networks 自动合成正向输出窗口已登记 +" + credited
                + "（每批 OAK_PLANKS×2→STICK×4，蓝图/root/record 稳定，窗口内无干扰）。");
    }

    public LaterResult onEnergyGridLoadProof(UUID player, String goalId, EnergyGridLoadProof evidence, OpenProof proof) {
        LaterResult wl = checkWhitelisted(player);
        if (wl != null) return wl;
        LaterResult access = checkAccess(proof);
        if (access != null) return access;
        LaterGoal goal = resolveGoal(goalId, OperationKind.ENERGY_GRID_LOAD_PROOF);
        Problem ready = checkGoalReady(goal);
        if (ready != null) return denied(ready);
        if (evidence == null) return LaterResult.denied("INVALID_ARGUMENT", "缺少电网持续负载证据。");
        EnergyGridLoadAuthority authority = energyGridLoadAuthority;
        if (authority == null) {
            return LaterResult.denied("NATIVE_ADAPTER_PENDING",
                    "ENERGY_GRID_LOAD_PROOF 的 nativeImplStatus=" + goal.nativeImplStatus()
                            + "：未绑定受信原生窗口 authority，明确受阻且未计分。");
        }
        if (!goal.goalId().equals(evidence.goalId())) {
            return LaterResult.denied("WRONG_GOAL", "电网负载证据目标与冻结目标不一致。");
        }
        if (!primaryWorld().equals(evidence.worldName())) {
            return LaterResult.denied("WRONG_WORLD", "电网负载证据世界与冻结世界不匹配。");
        }
        if (goal.siteRefs().size() != 1) {
            return LaterResult.denied("MISSING_SITE_REF", "电网负载目标必须引用唯一冻结站点。");
        }
        String siteRef = goal.siteRefs().get(0);
        LaterSite site = content.sites().get(siteRef);
        if (site == null) return LaterResult.denied("SITE_UNRESOLVED", "电网负载站点未解析：" + siteRef);
        if (!primaryWorld().equals(site.worldName())) {
            return LaterResult.denied("WRONG_WORLD", "电网负载站点世界与冻结世界不匹配。");
        }
        if (!LaterNativeProofPolicy.validWindowToken(evidence.eventToken())) {
            return LaterResult.denied("INVALID_NATIVE_EVIDENCE", "电网负载窗口令牌无效。");
        }
        if (!LaterNativeProofPolicy.validGridId(evidence.gridId())) {
            return LaterResult.denied("INVALID_NATIVE_EVIDENCE", "电网负载原生网络标识无效。");
        }
        if (evidence.observedEpochMs() <= 0L) {
            return LaterResult.denied("INVALID_NATIVE_EVIDENCE", "电网负载观测时间无效。");
        }
        if (!LaterNativeProofPolicy.validLoadTicks(evidence.sustainedLoadTicks())) {
            return LaterResult.denied("INVALID_NATIVE_EVIDENCE", "电网连续负载观测时长越界。");
        }
        if (!LaterNativeProofPolicy.validGridMachines(evidence.machines())) {
            return LaterResult.denied("INVALID_NATIVE_EVIDENCE", "电网负载机器列表无效。");
        }
        String receipt = chapterReceipt("gridload", evidence.eventToken());
        if (receipt == null) return LaterResult.denied("INVALID_RECEIPT", "电网负载回执标识无效。");
        if (ledger.hasEventDedupKey(receipt)) {
            return LaterResult.denied("ALREADY_CREDITED", "该电网负载窗口已登记，禁止重复同回执。");
        }
        NativeProofVerdict verdict;
        try {
            verdict = authority.verifyEnergyGridLoad(evidence, goal.goalId(), primaryWorld(), siteRef);
        } catch (RuntimeException ex) {
            verdict = null;
        }
        if (verdict == null || !verdict.verified()) {
            String code = verdict == null ? "NATIVE_AUTHORITY_FAILED" : verdict.code();
            if (code == null || code.isBlank()) code = "NATIVE_AUTHORITY_FAILED";
            String msg = verdict == null ? "受信原生窗口 authority 核验异常，失败关闭。" : verdict.message();
            return LaterResult.denied(code, msg);
        }
        int units = verdict.units();
        int remaining = goal.target() - ledger.goalCount(chapterId, goal.goalId());
        if (units != LaterNativeProofPolicy.C13_REQUIRED_SEGMENTS || units > remaining) {
            return LaterResult.denied("NATIVE_UNITS_OUT_OF_RANGE", "电网连续负载段数不是完整 6 段或超过目标余量，拒绝计分。");
        }
        if (!LaterNativeProofPolicy.matchesGridMachines(evidence.machines())
                || !evidence.machines().equals(verdict.verifiedMachines())) {
            return LaterResult.denied("NATIVE_MACHINES_MISMATCH", "电网负载机器与受信原生窗口记录不一致。");
        }
        if (evidence.sustainedLoadTicks() != verdict.verifiedTicks()) {
            return LaterResult.denied("NATIVE_TICKS_MISMATCH", "电网连续负载时长与受信原生窗口记录不一致。");
        }
        UUID actor = verdict.creditedPlayer();
        if (actor == null || !actor.equals(player) || !actorAllowed(actor)) {
            return LaterResult.denied("NATIVE_ACTOR_MISMATCH", "原生窗口归因代表与调用者不一致或不符合允许行动身份策略。");
        }
        LaterResult blocked = ledgerBlocked();
        if (blocked != null) return blocked;
        int credited = creditObservationSafe(goal, actor, receipt, units);
        if (credited <= 0) return creditDenied("电网负载已登记、目标已满或写入被阻塞。");
        return finishCredit(goal, credited, "真实原生电网连续负载窗口已登记 +" + credited
                + "（无预充/无外来电源，真实耗能消费者完成事件与可读能量状态差）。");
    }

    // ------------------------------------------------------------------ stable receipts / small helpers

    public static String receiptToken(String namespace, String event) {
        String ns = LaterChapterModels.trim(namespace);
        String ev = LaterChapterModels.trim(event).replace(' ', '_');
        String out = ns + ":" + ev;
        if (out.length() > 128 || !out.matches("[A-Za-z0-9_.:-]{1,128}")) return null;
        return out;
    }

    private String chapterReceipt(String kind, String event) {
        return receiptToken("later:c" + chapterId + ":" + kind, event);
    }

    private static boolean finite(double... values) {
        for (double v : values) if (!Double.isFinite(v) || Math.abs(v) > MAX_COORD) return false;
        return true;
    }

    private static double distSq(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x1 - x2;
        double dy = y1 - y2;
        double dz = z1 - z2;
        return dx * dx + dy * dy + dz * dz;
    }
}
