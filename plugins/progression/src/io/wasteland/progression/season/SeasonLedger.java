package io.wasteland.progression.season;

import static io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenChoiceOption;
import io.wasteland.progression.season.TypedChapterRewardModels.FrozenSlimefunChoice;
import io.wasteland.progression.season.slimefun.SlimefunFrozenChoiceEvidence;
import io.wasteland.progression.season.slimefun.SlimefunFrozenRewardCatalog.FrozenCatalog;
import io.wasteland.progression.season.slimefun.SlimefunRewardApproval.FrozenApproval;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.GroupRequest;
import io.wasteland.progression.season.slimefun.SlimefunRewardEligibility.SettlementContext;
import io.wasteland.progression.later.LaterCombatPolicy;
import io.wasteland.progression.later.LaterEvidence.EliteContributionReceipt;
import java.nio.file.Path;
import java.util.*;

/**
 * Hardened P3 Season Ledger (independent of legacy CampaignLedger).
 * - Full persisted frozen rules per opened chapter (zero external config dependency on reopen)
 * - Strict sequential stageIndex gating; optional goals non-blocking and expire on COMPLETED
 * - Observation-only creditBatch (explicitly rejects side-effect donate/sf/medicine goals)
 * - Explicit two-phase side-effect reservation: reserveDonationTx -> external debit -> resolveDonationTx
 * - Atomic same-transaction chapter completion + exact-rational pool settlement
 * - Compact season-global event deduplication key (e.<rawEventId>) blocking replay & cross-goal reuse
 * - Strict AVAILABLE -> IN_FLIGHT -> DONE claim state machine with manual reconciliation only
 * - Copy-on-Write in-memory commit + sticky fault on disk failure
 */
public final class SeasonLedger implements SeasonCompletionSource, AutoCloseable {
    public static final String HEADER = "P3-SEASON-LEDGER|1";
    public static final int C4_SHARED_DEFENSE_CHAPTER_ID = 4;
    public static final String C4_SHARED_DEFENSE_GOAL_ID = "c4_defense_hold";
    public static final int C8_SHARED_DEFENSE_CHAPTER_ID = 8;
    public static final String C8_SHARED_DEFENSE_GOAL_ID = SeasonDefensePolicy.DEFENSE_GOAL_C8;
    public static final String C8_SHARED_DEFENSE_SITE_ID = "old_signal_station";
    public static final String C8_SHARED_DEFENSE_WORLD = "wasteland";
    private static final String C4_SHARED_DEFENSE_EVENT_PREFIX = "e.c4:defense:" + C4_SHARED_DEFENSE_GOAL_ID + ":";
    private static final String C8_SHARED_DEFENSE_EVENT_PREFIX = "e.c8:defense:" + C8_SHARED_DEFENSE_GOAL_ID + ":";
    private static final int MAX_SHARED_CONTRIBUTION_WEIGHT = SeasonDefenseReceipt.MAX_CONTRIBUTION_WEIGHT;
    private static final int MAX_SHARED_ELITE_WEIGHT = LaterCombatPolicy.MAX_ELITE_DAMAGE_UNITS;
    private final DurableCanonicalStore store;
    private final String seasonId;
    private final int schemaVersion = 1;
    private TreeMap<String, String> state;
    private final Map<Integer, FrozenChapterRules> frozenRules;
    private final Set<Runnable> completionListeners = new LinkedHashSet<>();
    private final SeasonActorPolicy actorPolicy;
    private ApprovedSeasonRewardCatalog activeApprovedCatalog;
    private String activeRewardRevisionId;
    private java.util.function.Supplier<Set<UUID>> p4OrdinaryEligibility = Set::of;
    public synchronized Optional<String> approvedRewardCatalogSha(){
        return activeApprovedCatalog==null?Optional.empty():Optional.of(activeApprovedCatalog.catalogSha256());
    }
    public synchronized Optional<String> rewardRevisionId(){return Optional.ofNullable(activeRewardRevisionId);}
    synchronized void bindRewardRevisionId(String id){
        if(activeApprovedCatalog==null||activeRewardRevisionId!=null)throw new IllegalStateException("reward revision already bound/not loaded");
        activeRewardRevisionId=ApprovedRewardRevision.requireId(id);
    }

    /** Notification only, never an authorization. Owner must remove its exact listener on close. */
    public synchronized void addCompletionListener(Runnable listener) { completionListeners.add(Objects.requireNonNull(listener)); }
    public synchronized void removeCompletionListener(Runnable listener) { completionListeners.remove(listener); }
    private void installCommittedState(TreeMap<String, String> next) {
        boolean completed = false;
        if (!completionListeners.isEmpty()) for (int ch = 1; ch <= 16; ch++) {
            String key = "chapter." + ch + ".state";
            if ("COMPLETED".equals(next.get(key)) && !"COMPLETED".equals(state.get(key))) completed = true;
        }
        state = next;
        if (completed) for (Runnable listener : List.copyOf(completionListeners)) {
            try { listener.run(); }
            catch (RuntimeException | LinkageError ignored) { /* committed mainline must never roll back */ }
        }
    }

    private SeasonLedger(DurableCanonicalStore store, String seasonId,
                         TreeMap<String, String> state, Map<Integer, FrozenChapterRules> frozenRules,
                         SeasonActorPolicy actorPolicy) {
        this.store = store;
        this.seasonId = seasonId;
        this.state = state;
        this.frozenRules = new HashMap<>(frozenRules);
        this.actorPolicy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
    }

    /** Catalog-bound C1 creation: the first chapter is grafted before it is persisted. */
    public static SeasonLedger createNew(Path path, String seasonId, FrozenChapterRules ch1,
                                         ApprovedSeasonRewardCatalog approvedCatalog)
            throws DurableCanonicalStore.StoreException {
        Objects.requireNonNull(approvedCatalog, "approvedCatalog");
        if (!seasonId.equals(approvedCatalog.seasonId())) throw new IllegalArgumentException("catalog seasonId mismatch");
        if (ch1.rewardOverlay() == null) {
            ApprovedSeasonRewardCatalog.ChapterOverlay entry = approvedCatalog.chapter(ch1.chapterId());
            if (!entry.gameplayBindingHash().equals(ch1.gameplayBindingHash())) throw new IllegalArgumentException("catalog gameplay binding mismatch");
            ch1 = ch1.withRewardOverlay(ChapterRewardOverlay.bind(ch1, entry.canonicalOverlayJson()));
        } else approvedCatalog.verifyFrozenChapter(ch1);
        SeasonLedger ledger=createNew(path,seasonId,ch1);ledger.attachApprovedRewardCatalog(approvedCatalog);return ledger;
    }

    public static SeasonLedger createNew(Path path, String seasonId, FrozenChapterRules ch1) throws DurableCanonicalStore.StoreException {
        if (!seasonId.equals(ch1.seasonId())) throw new IllegalArgumentException("chapter1 rules seasonId mismatch");
        if (ch1.chapterId() != 1 || ch1.era() != 0 || !ch1.prerequisites().isEmpty()) {
            throw new IllegalArgumentException("createNew requires chapter 1 in era 0 with no prerequisites");
        }
        TreeMap<String, String> kv = new TreeMap<>();
        kv.put("schema", "1");
        kv.put("seasonId", seasonId);
        kv.put("era", "0");
        kv.put("transition", EraTransitionState.NONE.name());
        kv.put("paused", "false");
        writeFrozenChapterRules(kv, ch1, "OPEN");
        DurableCanonicalStore s = DurableCanonicalStore.createNew(path, CanonicalKV.encode(HEADER, kv));
        Map<Integer, FrozenChapterRules> rulesMap = new HashMap<>();
        rulesMap.put(ch1.chapterId(), ch1);
        return new SeasonLedger(s, seasonId, kv, rulesMap, SeasonActorPolicy.qaOnly());
    }

    /** Existing QA-compatible open: shared-contribution identities stay restricted to the QA whitelist. */
    public static SeasonLedger openExisting(Path path, String expectedSeasonId) throws DurableCanonicalStore.StoreException {
        return openExisting(path, expectedSeasonId, SeasonActorPolicy.qaOnly());
    }

    /** Production startup variant: every tracked chapter must already carry the exact approved catalog overlay. */
    public static SeasonLedger openExisting(Path path, String expectedSeasonId,
                                            SeasonActorPolicy actorPolicy,
                                            ApprovedSeasonRewardCatalog approvedCatalog)
            throws DurableCanonicalStore.StoreException {
        SeasonLedger ledger = openExisting(path, expectedSeasonId, actorPolicy);
        try {
            if (approvedCatalog == null) throw new IllegalArgumentException("approved catalog required");
            ledger.attachApprovedRewardCatalog(approvedCatalog);
            return ledger;
        } catch (RuntimeException ex) {
            ledger.close();
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "approved reward catalog verification failed: " + ex.getMessage(), ex);
        }
    }

    /**
     * P3-103 explicit-policy open. Cold-read shared contribution validation and shared credit both use
     * {@code actorPolicy}, so real production UUIDs are not auto-classified CORRUPT while the QA default
     * remains the strict synthetic whitelist.
     */
    public static SeasonLedger openExisting(Path path, String expectedSeasonId, SeasonActorPolicy actorPolicy)
            throws DurableCanonicalStore.StoreException {
        DurableCanonicalStore s = DurableCanonicalStore.openExisting(path);
        SeasonActorPolicy policy = actorPolicy == null ? SeasonActorPolicy.qaOnly() : actorPolicy;
        boolean ok = false;
        try {
            TreeMap<String, String> kv = CanonicalKV.decode(HEADER, s.currentBody());
            if (!expectedSeasonId.equals(kv.get("seasonId"))) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "seasonId mismatch");
            }
            int schemaVer = Integer.parseInt(kv.getOrDefault("schema", "0"));
            if (schemaVer != 1) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "unsupported schema: " + schemaVer);
            }
            int era = Integer.parseInt(requireKey(kv, "era"));
            if (era < 0 || era > 4) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "era out of range: " + era);
            }
            String pausedRaw = requireKey(kv, "paused");
            if (!"true".equals(pausedRaw) && !"false".equals(pausedRaw)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid paused flag: " + pausedRaw);
            }
            // Validate typed era transition structure
            EraTransitionSnapshot transSnap = parseTransitionSnapshot(kv, era);
            Map<Integer, FrozenChapterRules> restored = loadAndVerifyAllFrozenChapters(kv, expectedSeasonId, schemaVer);
            if (restored.isEmpty() || !restored.containsKey(1)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "no frozen chapters found (missing C1)");
            }
            // Verify strict contiguous chapter numbering 1..max and no chapter beyond currentEra
            int maxChapter = 0;
            int expected = 1;
            for (int ch : new TreeSet<>(restored.keySet())) {
                if (ch != expected) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "non-contiguous chapters: expected " + expected + " got " + ch);
                }
                int chEra = (ch - 1) / 4;
                if (chEra > era) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "chapter " + ch + " exceeds current era " + era);
                }
                maxChapter = ch;
                expected++;
            }
            // All chapters strictly earlier than the last tracked chapter MUST be COMPLETED
            for (int ch = 1; ch < maxChapter; ch++) {
                if (!"COMPLETED".equals(kv.get("chapter." + ch + ".state"))) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                            "earlier chapter " + ch + " is not COMPLETED while chapter " + maxChapter + " is tracked");
                }
            }
            // Every already-passed era (0 .. era - 1) MUST have all 4 chapters present and COMPLETED
            for (int pastEra = 0; pastEra < era; pastEra++) {
                int start = pastEra * 4 + 1;
                for (int c = start; c < start + 4; c++) {
                    if (!restored.containsKey(c) || !"COMPLETED".equals(kv.get("chapter." + c + ".state"))) {
                        throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                                "passed era " + pastEra + " chapter " + c + " is not COMPLETED");
                    }
                }
            }
            // Final completed era (era == 4) MUST have exactly 16 chapters and all 16 COMPLETED
            if (era == 4) {
                if (maxChapter != 16 || !"COMPLETED".equals(kv.get("chapter.16.state"))) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                            "era 4 requires all 16 chapters COMPLETED (maxChapter=" + maxChapter + ")");
                }
            }
            // Active era transition (REQUESTED/APPLYING/RECONCILIATION_REQUIRED) requires all 4 chapters of current era COMPLETED
            if (transSnap.state() != EraTransitionState.NONE) {
                int start = era * 4 + 1;
                for (int c = start; c < start + 4; c++) {
                    if (!restored.containsKey(c) || !"COMPLETED".equals(kv.get("chapter." + c + ".state"))) {
                        throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                                "transition " + transSnap.state() + " requires era " + era + " chapter " + c + " COMPLETED");
                    }
                }
            }
            // Validate pending donation / hybrid medical tx structure if present
            validatePendingTxOnLoad(kv, restored);
            // Validate persisted typed choice & memento child receipts if present
            validateTypedChildReceipts(kv, restored);
            // Validate persisted shared target=1 kill-weight contributions if present
            validateSharedContributionState(kv, restored, policy);
            validateOptionalBountyState(kv,restored);
            P4WorldRewardState.validate(kv,expectedSeasonId);
            ok = true;
            return new SeasonLedger(s, expectedSeasonId, kv, restored, policy);
        } catch (DurableCanonicalStore.StoreException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DurableCanonicalStore.StoreException(
                    DurableCanonicalStore.Reason.CORRUPT, "corrupt season ledger: " + ex.getMessage(), ex);
        } finally {
            if (!ok) s.close();
        }
    }

    private static void writeFrozenChapterRules(TreeMap<String, String> kv, FrozenChapterRules r, String chapterState) {
        String p = "chapter." + r.chapterId() + ".";
        kv.put(p + "state", chapterState);
        kv.put(p + "era", Integer.toString(r.era()));
        kv.put(p + "prereqs", r.prerequisites().isEmpty() ? "-"
                : String.join(",", r.prerequisites().stream().map(Object::toString).toList()));
        kv.put(p + "pool", encodeItems(r.sharedPool()));
        kv.put(p + "goals.count", Integer.toString(r.goals().size()));
        for (int i = 0; i < r.goals().size(); i++) {
            GoalSpec g = r.goals().get(i);
            kv.put(p + "goal." + i, g.goalId() + "," + g.stageIndex() + "," + (g.mandatory() ? "1" : "0")
                    + "," + g.kind() + "," + g.target() + "," + g.weightPct());
        }
        kv.put(p + "rulesHash", r.rulesHash());
        ChapterContentBinding cb = r.contentBinding();
        if (cb != null) {
            kv.put(p + "content.manifest", cb.manifestVersion());
            kv.put(p + "content.format", cb.contentFormat());
            kv.put(p + "content.payloadB64", cb.canonicalPayloadBase64());
            kv.put(p + "content.sha256", cb.contentHash());
            kv.put(p + "content.bindingHash", cb.combinedBindingHash());
        }
        if (r.rewardOverlay()!=null) {
            var rb=r.rewardOverlay().binding();
            kv.put(p+"reward.overlayB64",rb.canonicalPayloadBase64());
            kv.put(p+"reward.sha256",rb.contentHash());
            kv.put(p+"reward.bindingHash",rb.combinedBindingHash());
        }
    }

    private static Map<Integer, FrozenChapterRules> loadAndVerifyAllFrozenChapters(
            TreeMap<String, String> kv, String seasonId, int schemaVer) throws DurableCanonicalStore.StoreException {
        Set<Integer> chapterIds = new TreeSet<>();
        for (String k : kv.keySet()) {
            if (k.startsWith("chapter.") && k.endsWith(".state")) {
                chapterIds.add(Integer.parseInt(k.substring("chapter.".length(), k.length() - ".state".length())));
            }
        }
        Map<Integer, FrozenChapterRules> out = new LinkedHashMap<>();
        for (int ch : chapterIds) {
            String p = "chapter." + ch + ".";
            String st = kv.get(p + "state");
            if (!Set.of("OPEN", "COMPLETED").contains(st)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid chapter state: " + st);
            }
            int era = Integer.parseInt(requireKey(kv, p + "era"));
            String preRaw = requireKey(kv, p + "prereqs");
            List<Integer> prereqs = "-".equals(preRaw) ? List.of()
                    : Arrays.stream(preRaw.split(",", -1)).map(Integer::parseInt).toList();
            Map<String, Integer> pool = decodeItems(requireKey(kv, p + "pool"));
            int gCount = Integer.parseInt(requireKey(kv, p + "goals.count"));
            if (gCount < 1) throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "empty goals");
            List<GoalSpec> goals = new ArrayList<>(gCount);
            for (int i = 0; i < gCount; i++) {
                String[] f = requireKey(kv, p + "goal." + i).split(",", -1);
                if (f.length != 6) throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "malformed goal " + i);
                boolean mandatory = switch (f[2]) {
                    case "1" -> true;
                    case "0" -> false;
                    default -> throw new IllegalArgumentException("bad mandatory flag");
                };
                goals.add(new GoalSpec(f[0], Integer.parseInt(f[1]), mandatory, f[3], Integer.parseInt(f[4]), Integer.parseInt(f[5])));
            }
            FrozenChapterRules rebuilt = FrozenChapterRules.freeze(seasonId, schemaVer, ch, era, prereqs, goals, pool);
            if (!rebuilt.rulesHash().equals(requireKey(kv, p + "rulesHash"))) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "frozen rulesHash tamper detected for chapter " + ch);
            }
            String cManifest = kv.get(p + "content.manifest");
            String cFormat = kv.get(p + "content.format");
            String cPayloadB64 = kv.get(p + "content.payloadB64");
            String cSha256 = kv.get(p + "content.sha256");
            String cBindingHash = kv.get(p + "content.bindingHash");
            int present = (cManifest != null ? 1 : 0) + (cFormat != null ? 1 : 0)
                    + (cPayloadB64 != null ? 1 : 0) + (cSha256 != null ? 1 : 0) + (cBindingHash != null ? 1 : 0);
            if (present != 0 && present != 5) {
                throw new DurableCanonicalStore.StoreException(
                        DurableCanonicalStore.Reason.CORRUPT, "partial frozen content binding for chapter " + ch);
            }
            if (present == 5) {
                try {
                    ChapterContentBinding binding = ChapterContentBinding.decodeAndVerify(
                            rebuilt.rulesHash(), cManifest, cFormat, cPayloadB64, cSha256, cBindingHash);
                    rebuilt = new FrozenChapterRules(
                            rebuilt.seasonId(), rebuilt.schemaVersion(), rebuilt.chapterId(), rebuilt.era(),
                            rebuilt.prerequisites(), rebuilt.goals(), rebuilt.sharedPool(), rebuilt.rulesHash(), binding);
                } catch (RuntimeException ex) {
                    throw new DurableCanonicalStore.StoreException(
                            DurableCanonicalStore.Reason.CORRUPT,
                            "frozen content binding verification failed for chapter " + ch + ": " + ex.getMessage(), ex);
                }
            }
            String rPayload=kv.get(p+"reward.overlayB64");
            String rSha=kv.get(p+"reward.sha256");
            String rBind=kv.get(p+"reward.bindingHash");
            int rewardFields=(rPayload!=null?1:0)+(rSha!=null?1:0)+(rBind!=null?1:0);
            if (rewardFields!=0 && rewardFields!=3)
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,"partial frozen reward overlay");
            if (rewardFields==3) {
                try { rebuilt=rebuilt.withRewardOverlay(ChapterRewardOverlay.restore(rebuilt,rPayload,rSha,rBind)); }
                catch(RuntimeException ex) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,"invalid frozen reward overlay for "+ch,ex);
                }
            }
            out.put(ch, rebuilt);
        }
        return out;
    }

    private static String requireKey(TreeMap<String, String> kv, String key) throws DurableCanonicalStore.StoreException {
        String v = kv.get(key);
        if (v == null) throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "missing key: " + key);
        return v;
    }

    private static EraTransitionSnapshot parseTransitionSnapshot(TreeMap<String, String> kv, int era)
            throws DurableCanonicalStore.StoreException {
        EraTransitionState st;
        try {
            st = EraTransitionState.valueOf(requireKey(kv, "transition"));
        } catch (IllegalArgumentException ex) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid transition state");
        }
        if (st == EraTransitionState.NONE) {
            return EraTransitionSnapshot.none(era);
        }
        if (era >= 4) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "active transition on completed era 4");
        }
        int fromEra = Integer.parseInt(requireKey(kv, "transition.fromEra"));
        int toEra = Integer.parseInt(requireKey(kv, "transition.toEra"));
        if (fromEra != era || toEra != era + 1) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "transition era mismatch: era=" + era + " from=" + fromEra + " to=" + toEra);
        }
        UUID applicant = UUID.fromString(requireKey(kv, "transition.applicant"));
        String reason = kv.getOrDefault("transition.reason", "");
        return new EraTransitionSnapshot(st, fromEra, toEra, applicant, reason);
    }

    private static final String PENDING_LANE_HYBRID_MEDICAL = "hybrid_medical";

    private static void validatePendingTxOnLoad(TreeMap<String, String> kv, Map<Integer, FrozenChapterRules> restored)
            throws DurableCanonicalStore.StoreException {
        String txId = kv.get("pending.tx.id");
        if (txId == null) {
            for (String suffix : List.of("chapter", "goal", "player", "amount", "lane", "sourceId")) {
                if (kv.containsKey("pending.tx." + suffix)) {
                    throw new DurableCanonicalStore.StoreException(
                            DurableCanonicalStore.Reason.CORRUPT, "orphaned pending.tx." + suffix + " without pending.tx.id");
                }
            }
            return;
        }
        if (!txId.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid pending.tx.id");
        }
        int ch = Integer.parseInt(requireKey(kv, "pending.tx.chapter"));
        String goalId = requireKey(kv, "pending.tx.goal");
        UUID.fromString(requireKey(kv, "pending.tx.player"));
        int amount = Integer.parseInt(requireKey(kv, "pending.tx.amount"));
        if (amount < 1) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "non-positive pending.tx.amount");
        }
        FrozenChapterRules rules = restored.get(ch);
        if (rules == null || !"OPEN".equals(kv.get("chapter." + ch + ".state"))) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "pending tx targets non-open chapter " + ch);
        }
        GoalSpec g = rules.goals().stream().filter(x -> x.goalId().equals(goalId)).findFirst().orElse(null);
        if (g == null) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "pending tx targets unknown goal " + goalId);
        }
        int cur = Integer.parseInt(kv.getOrDefault("count.c" + ch + "." + goalId, "0"));
        if (cur + amount > g.target()) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "pending tx exceeds goal target");
        }
        String lane = kv.get("pending.tx.lane");
        if (lane == null) {
            if (!g.requiresSideEffectTx() || kv.containsKey("pending.tx.sourceId")) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid donation pending tx metadata");
            }
        } else if (PENDING_LANE_HYBRID_MEDICAL.equals(lane)) {
            if (!g.isHybridGoal() || amount > HYBRID_RESCUE_MEDICAL_INCREMENT) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "invalid hybrid medical pending tx");
            }
            validateHybridMedicineId(requireKey(kv, "pending.tx.sourceId"));
        } else {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "unknown pending.tx.lane: " + lane);
        }
    }

    private static Optional<PendingDonationTx> parsePendingDonationTx(TreeMap<String, String> kv) {
        String txId = kv.get("pending.tx.id");
        if (txId == null || PENDING_LANE_HYBRID_MEDICAL.equals(kv.get("pending.tx.lane"))) return Optional.empty();
        return Optional.of(new PendingDonationTx(
                txId,
                Integer.parseInt(Objects.requireNonNull(kv.get("pending.tx.chapter"))),
                Objects.requireNonNull(kv.get("pending.tx.goal")),
                UUID.fromString(Objects.requireNonNull(kv.get("pending.tx.player"))),
                Integer.parseInt(Objects.requireNonNull(kv.get("pending.tx.amount")))
        ));
    }

    private static Optional<PendingHybridMedicalTx> parsePendingHybridMedicalTx(TreeMap<String, String> kv) {
        String txId = kv.get("pending.tx.id");
        if (txId == null || !PENDING_LANE_HYBRID_MEDICAL.equals(kv.get("pending.tx.lane"))) return Optional.empty();
        return Optional.of(new PendingHybridMedicalTx(
                txId,
                Integer.parseInt(Objects.requireNonNull(kv.get("pending.tx.chapter"))),
                Objects.requireNonNull(kv.get("pending.tx.goal")),
                UUID.fromString(Objects.requireNonNull(kv.get("pending.tx.player"))),
                Objects.requireNonNull(kv.get("pending.tx.sourceId")),
                Integer.parseInt(Objects.requireNonNull(kv.get("pending.tx.amount")))
        ));
    }

    private boolean hasAnyPendingTx() {
        return state.containsKey("pending.tx.id");
    }

    public synchronized void setFaultHook(DurableCanonicalStore.FaultHook hook) { store.setFaultHook(hook); }
    public synchronized Optional<String> fault() { return store.fault(); }
    @Override public synchronized boolean isPaused() { return Boolean.parseBoolean(state.getOrDefault("paused", "false")); }
    public synchronized Optional<PendingDonationTx> pendingDonationTx() { return parsePendingDonationTx(state); }
    public synchronized Optional<PendingHybridMedicalTx> pendingHybridMedicalTx() { return parsePendingHybridMedicalTx(state); }

    public synchronized void setPaused(boolean paused) {
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("paused", Boolean.toString(paused));
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
    }

    @Override public synchronized String activeSeasonId() { return seasonId; }
    @Override public synchronized int currentEra() { return Integer.parseInt(state.getOrDefault("era", "0")); }
    @Override public synchronized int currentDifficulty() { return Math.min(currentEra(), 3); }
    @Override public synchronized boolean isChapterOpen(int ch) { return "OPEN".equals(state.get("chapter." + ch + ".state")); }
    @Override public synchronized boolean isChapterCompleted(int ch) { return "COMPLETED".equals(state.get("chapter." + ch + ".state")); }

    @Override
    public synchronized EraTransitionState eraTransitionState() {
        return EraTransitionState.valueOf(state.getOrDefault("transition", EraTransitionState.NONE.name()));
    }

    public synchronized EraTransitionSnapshot eraTransitionSnapshot() {
        int era = currentEra();
        EraTransitionState st = eraTransitionState();
        if (st == EraTransitionState.NONE) return EraTransitionSnapshot.none(era);
        return new EraTransitionSnapshot(
                st,
                Integer.parseInt(state.getOrDefault("transition.fromEra", Integer.toString(era))),
                Integer.parseInt(state.getOrDefault("transition.toEra", Integer.toString(era + 1))),
                UUID.fromString(state.get("transition.applicant")),
                state.getOrDefault("transition.reason", ""));
    }

    public synchronized Optional<UUID> eraAdvancedBy(int era) {
        String v = state.get("era." + era + ".advancedBy");
        return v == null ? Optional.empty() : Optional.of(UUID.fromString(v));
    }

    private boolean allEraChaptersCompleted(TreeMap<String, String> kv, int era) {
        if (era < 0 || era > 3) return false;
        int start = era * 4 + 1;
        for (int c = start; c < start + 4; c++) {
            if (!"COMPLETED".equals(kv.get("chapter." + c + ".state"))) return false;
        }
        return true;
    }

    @Override public synchronized boolean isEraReadyToAdvance() {
        int era = currentEra();
        return era >= 0 && era < 4
                && eraTransitionState() == EraTransitionState.NONE
                && allEraChaptersCompleted(state, era);
    }

    @Override
    public synchronized int nextChapterToOpen() {
        int era = currentEra();
        if (era >= 4) return -1;
        int maxTracked = frozenRules.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
        int candidate = maxTracked + 1;
        if (candidate < 1 || candidate > 16) return -1;
        if ((candidate - 1) / 4 != era) return -1;
        if (candidate > 1 && !isChapterCompleted(candidate - 1)) return -1;
        return candidate;
    }

    private boolean isGameplayBlocked() {
        return isPaused() || hasAnyPendingTx() || eraTransitionState() != EraTransitionState.NONE;
    }

    public synchronized Optional<FrozenChapterRules> frozenRules(int ch) { return Optional.ofNullable(frozenRules.get(ch)); }
    public synchronized Optional<ChapterContentBinding> frozenContentBinding(int ch) {
        FrozenChapterRules r = frozenRules.get(ch);
        return r == null ? Optional.empty() : r.contentBindingOpt();
    }
    public synchronized boolean hasFrozenContentBinding(int ch) {
        FrozenChapterRules r = frozenRules.get(ch);
        return r != null && r.hasContentBinding();
    }
    public synchronized int goalCount(int ch, String goalId) { return Integer.parseInt(state.getOrDefault("count.c" + ch + "." + goalId, "0")); }
    public synchronized ReceiptStatus receiptStatus(int ch, UUID player) {
        String v = state.get("receipt.c" + ch + "." + player + ".status");
        return v == null ? ReceiptStatus.EMPTY : ReceiptStatus.valueOf(v);
    }
    public synchronized Map<String, Integer> receiptItems(int ch, UUID player) {
        return decodeItems(state.get("receipt.c" + ch + "." + player + ".items"));
    }

    @Override public synchronized int currentActiveStage(int ch) { return currentActiveStage(state, ch); }

    @Override public synchronized List<Integer> trackedChapters() {
        List<Integer> ids = new ArrayList<>(frozenRules.keySet());
        Collections.sort(ids);
        return List.copyOf(ids);
    }

    private int currentActiveStage(TreeMap<String, String> kv, int ch) {
        if (!"OPEN".equals(kv.get("chapter." + ch + ".state"))) return -1;
        FrozenChapterRules rules = frozenRules.get(ch);
        if (rules == null) return -1;
        int minStage = Integer.MAX_VALUE;
        for (GoalSpec g : rules.goals()) {
            if (!g.mandatory()) continue;
            int cnt = Integer.parseInt(kv.getOrDefault("count.c" + ch + "." + g.goalId(), "0"));
            if (cnt < g.target() && g.stageIndex() < minStage) minStage = g.stageIndex();
        }
        return minStage == Integer.MAX_VALUE ? -1 : minStage;
    }

    public synchronized boolean isGoalOpen(int ch, String goalId) { return isGoalOpen(state, ch, goalId); }

    private boolean isGoalOpen(TreeMap<String, String> kv, int ch, String goalId) {
        int activeStage = currentActiveStage(kv, ch);
        if (activeStage < 1) return false;
        FrozenChapterRules rules = frozenRules.get(ch);
        if (rules == null) return false;
        GoalSpec g = rules.goals().stream().filter(x -> x.goalId().equals(goalId)).findFirst().orElse(null);
        if (g == null) return false;
        int cnt = Integer.parseInt(kv.getOrDefault("count.c" + ch + "." + goalId, "0"));
        if (cnt >= g.target()) return false;
        return g.mandatory() ? (g.stageIndex() == activeStage) : (g.stageIndex() <= activeStage);
    }

    synchronized void attachApprovedRewardCatalog(ApprovedSeasonRewardCatalog catalog) {
        Objects.requireNonNull(catalog,"approved reward catalog");
        if(activeApprovedCatalog!=null&&!activeApprovedCatalog.catalogSha256().equals(catalog.catalogSha256()))
            throw new IllegalStateException("cannot change active approved reward catalog");
        catalog.verifyLedger(this);
        activeApprovedCatalog=catalog;
    }

    /** Opens a chapter through the single catalog graft point. Existing QA/legacy callers keep the old overload. */
    public synchronized void openChapter(FrozenChapterRules rules, ApprovedSeasonRewardCatalog approvedCatalog) {
        Objects.requireNonNull(approvedCatalog, "approvedCatalog");
        if(activeApprovedCatalog!=null&&!activeApprovedCatalog.catalogSha256().equals(approvedCatalog.catalogSha256()))throw new IllegalStateException("wrong active approved catalog");
        Objects.requireNonNull(rules, "rules");
        if (!seasonId.equals(rules.seasonId())) throw new IllegalArgumentException("rules seasonId mismatch");
        ApprovedSeasonRewardCatalog.ChapterOverlay entry = approvedCatalog.chapter(rules.chapterId());
        if (!entry.gameplayBindingHash().equals(rules.gameplayBindingHash()))
            throw new IllegalArgumentException("approved catalog gameplay binding mismatch");
        if (rules.rewardOverlay() != null) {
            approvedCatalog.verifyFrozenChapter(rules);
            openChapter(rules);
            return;
        }
        if (!rules.hasContentBinding()) throw new IllegalArgumentException("approved catalog requires gameplay content binding");
        FrozenChapterRules grafted = rules.withRewardOverlay(ChapterRewardOverlay.bind(rules, entry.canonicalOverlayJson()));
        openChapter(grafted);
    }

    public synchronized void openChapter(FrozenChapterRules rules) {
        Objects.requireNonNull(rules, "rules");
        if(activeApprovedCatalog!=null){if(rules.rewardOverlay()==null){openChapter(rules,activeApprovedCatalog);return;}activeApprovedCatalog.verifyFrozenChapter(rules);}
        if (!seasonId.equals(rules.seasonId())) throw new IllegalArgumentException("rules seasonId mismatch");
        int ch = rules.chapterId();
        FrozenChapterRules existing = frozenRules.get(ch);
        if (existing != null) {
            if (!existing.rulesHash().equals(rules.rulesHash())
                    || !Objects.equals(existing.contentBinding(), rules.contentBinding())
                    || !Objects.equals(existing.rewardOverlay(),rules.rewardOverlay())) {
                throw new IllegalStateException("CHAPTER_RULES_FROZEN: cannot reprice or rebind chapter " + ch);
            }
            return;
        }
        if (isPaused()) throw new IllegalStateException("SEASON_PAUSED: cannot open chapter " + ch);
        if (eraTransitionState() != EraTransitionState.NONE) {
            throw new IllegalStateException("ERA_TRANSITION_ACTIVE: cannot open chapter " + ch + " during " + eraTransitionState());
        }
        if (hasAnyPendingTx()) {
            throw new IllegalStateException("PENDING_DONATION_TX: cannot open chapter " + ch);
        }
        int curEra = currentEra();
        if (curEra >= 4) {
            throw new IllegalStateException("SEASON_COMPLETED: no further chapters beyond era 4");
        }
        int expectedEra = (ch - 1) / 4;
        if (rules.era() != expectedEra) {
            throw new IllegalStateException("INVALID_CHAPTER_ERA: chapter " + ch + " requires era " + expectedEra);
        }
        if (rules.era() != curEra) {
            throw new IllegalStateException("ERA_NOT_OPEN: cannot open chapter " + ch + " (era " + rules.era() + ") while currentEra=" + curEra);
        }
        int maxTracked = frozenRules.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
        int expectedNext = maxTracked + 1;
        if (ch != expectedNext) {
            throw new IllegalStateException("INVALID_NEXT_CHAPTER: expected chapter " + expectedNext + ", got " + ch);
        }
        if (ch > 1 && !isChapterCompleted(ch - 1)) {
            throw new IllegalStateException("PREVIOUS_CHAPTER_NOT_COMPLETED: chapter " + (ch - 1) + " must be COMPLETED before opening " + ch);
        }
        for (int pre : rules.prerequisites()) {
            if (pre < 1 || pre >= ch || !isChapterCompleted(pre)) {
                throw new IllegalStateException("PREREQ_NOT_COMPLETED: " + pre);
            }
        }
        TreeMap<String, String> next = new TreeMap<>(state);
        writeFrozenChapterRules(next, rules, "OPEN");
        P4WorldRewardState.bindAtOpen(next,ch);
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        frozenRules.put(ch, rules);
    }

    // ------------------------------------------------------------------
    // Typed Atomic Era Advancement State Machine
    // (NONE -> REQUESTED -> APPLYING -> verified confirm / abort / RECONCILIATION_REQUIRED)
    // No actual DifficultyProfiles config alteration in P3-A batch 3.
    // ------------------------------------------------------------------

    public synchronized boolean requestEraAdvance(UUID applicant) {
        Objects.requireNonNull(applicant, "applicant");
        if (isGameplayBlocked() || !isEraReadyToAdvance()) return false;
        int curEra = currentEra();
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("transition", EraTransitionState.REQUESTED.name());
        next.put("transition.fromEra", Integer.toString(curEra));
        next.put("transition.toEra", Integer.toString(curEra + 1));
        next.put("transition.applicant", applicant.toString());
        next.remove("transition.reason");
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized boolean beginApplyEraAdvance() {
        if (isPaused() || hasAnyPendingTx() || eraTransitionState() != EraTransitionState.REQUESTED) {
            return false;
        }
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("transition", EraTransitionState.APPLYING.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    /** Marks an uncertain APPLYING transition as pending manual reconciliation. */
    public synchronized boolean markEraAdvanceUncertain(String reason) {
        if (eraTransitionState() != EraTransitionState.APPLYING) return false;
        String token = (reason == null || reason.isBlank()) ? "UNCERTAIN_APPLY" : reason.trim();
        if (!token.matches("[A-Za-z0-9_.:-]{1,64}")) {
            throw new IllegalArgumentException("invalid reconciliation reason token");
        }
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("transition", EraTransitionState.RECONCILIATION_REQUIRED.name());
        next.put("transition.reason", token);
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    /**
     * Atomically confirms era advancement after external verification (or manual reconciliation).
     * Refuses duplicate advance, unverified confirmation, era mismatch, or incomplete era chapters.
     */
    public synchronized boolean confirmEraAdvance(int expectedFromEra, boolean verified) {
        if (!verified) return false;
        EraTransitionState st = eraTransitionState();
        if (st != EraTransitionState.APPLYING && st != EraTransitionState.RECONCILIATION_REQUIRED) return false;
        int curEra = currentEra();
        if (curEra != expectedFromEra || curEra < 0 || curEra >= 4) return false;
        if (!allEraChaptersCompleted(state, curEra)) return false;
        EraTransitionSnapshot snap = eraTransitionSnapshot();
        if (snap.fromEra() != expectedFromEra || snap.toEra() != expectedFromEra + 1) return false;

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("era", Integer.toString(curEra + 1));
        next.put("era." + curEra + ".advancedBy", snap.applicant().toString());
        next.put("transition", EraTransitionState.NONE.name());
        next.remove("transition.fromEra");
        next.remove("transition.toEra");
        next.remove("transition.applicant");
        next.remove("transition.reason");
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    /** Aborts an APPLYING or RECONCILIATION_REQUIRED transition back to REQUESTED after verified rollback. */
    public synchronized boolean abortEraAdvance(boolean verified) {
        if (!verified) return false;
        EraTransitionState st = eraTransitionState();
        if (st != EraTransitionState.APPLYING && st != EraTransitionState.RECONCILIATION_REQUIRED) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("transition", EraTransitionState.REQUESTED.name());
        next.remove("transition.reason");
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    /** Cancels a pending REQUESTED era advance back to NONE. */
    public synchronized boolean cancelEraAdvanceRequest() {
        if (eraTransitionState() != EraTransitionState.REQUESTED) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("transition", EraTransitionState.NONE.name());
        next.remove("transition.fromEra");
        next.remove("transition.toEra");
        next.remove("transition.applicant");
        next.remove("transition.reason");
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    // ------------------------------------------------------------------
    // Two-phase external side-effect donation transaction (donate/sf/medicine)
    // ------------------------------------------------------------------

    /**
     * Phase 1 of external side-effect mutation: durably reserves donation tx BEFORE touching player inventory.
     * Refused if paused, pending tx exists, goal is not side-effect kind, stage not open, or txId already used.
     */
    public synchronized Optional<PendingDonationTx> reserveDonationTx(String txId, int ch, String goalId, UUID player, int offered) {
        if (txId == null || !txId.matches("[A-Za-z0-9_.:-]{1,128}")) throw new IllegalArgumentException("invalid txId");
        Objects.requireNonNull(player, "player");
        if (isGameplayBlocked() || offered <= 0) return Optional.empty();
        if (!isGoalOpen(state, ch, goalId)) return Optional.empty();
        FrozenChapterRules rules = frozenRules.get(ch);
        GoalSpec g = rules.goals().stream().filter(x -> x.goalId().equals(goalId)).findFirst().orElse(null);
        if (g == null || !g.requiresSideEffectTx()) {
            if (g != null && g.isHybridGoal()) {
                throw new IllegalArgumentException("hybrid goal must use reserveHybridMedicalTx, not reserveDonationTx: " + goalId);
            }
            throw new IllegalArgumentException("goal does not use side-effect donation tx: " + goalId);
        }
        if (state.containsKey("e." + txId)) return Optional.empty();
        int remaining = g.target() - goalCount(ch, goalId);
        int amount = Math.min(offered, remaining);
        if (amount <= 0) return Optional.empty();

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("pending.tx.id", txId);
        next.put("pending.tx.chapter", Integer.toString(ch));
        next.put("pending.tx.goal", goalId);
        next.put("pending.tx.player", player.toString());
        next.put("pending.tx.amount", Integer.toString(amount));
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return Optional.of(new PendingDonationTx(txId, ch, goalId, player, amount));
    }

    /**
     * Phase 2 of external side-effect mutation: called AFTER external inventory debit & saveData() (or manual reconciliation).
     * If debited==true, credits progress and atomically settles chapter if last mandatory goal finishes.
     */
    public synchronized boolean resolveDonationTx(String txId, boolean debited) {
        if (pendingHybridMedicalTx().isPresent()) {
            throw new IllegalArgumentException("pending hybrid medical tx must use resolveHybridMedicalTx: " + txId);
        }
        Optional<PendingDonationTx> opt = pendingDonationTx();
        if (opt.isEmpty() || !opt.get().txId().equals(txId)) return false;
        PendingDonationTx tx = opt.get();
        TreeMap<String, String> next = new TreeMap<>(state);
        for (String k : List.of("id", "chapter", "goal", "player", "amount")) next.remove("pending.tx." + k);
        if (debited) {
            FrozenChapterRules rules = frozenRules.get(tx.chapterId());
            String countKey = "count.c" + tx.chapterId() + "." + tx.goalId();
            String contribKey = "contrib.c" + tx.chapterId() + "." + tx.goalId() + "." + tx.player();
            int cur = Integer.parseInt(next.getOrDefault(countKey, "0"));
            int prev = Integer.parseInt(next.getOrDefault(contribKey, "0"));
            next.put(countKey, Integer.toString(cur + tx.amount()));
            next.put(contribKey, Integer.toString(prev + tx.amount()));
            next.put("e." + tx.txId(), "1");
            if (allMandatoryDone(next, tx.chapterId(), rules)) {
                settleChapterIntoMap(next, tx.chapterId(), rules);
            }
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    // ------------------------------------------------------------------
    // C3 Hybrid Rescue Track (explicit hybrid_rescue kind: target=48)
    // - Lane A: two-phase medical effective-use (+16, max 3) via reserveHybridMedicalTx / resolveHybridMedicalTx
    // - Lane B: verified combat kill (+3, max 16) via creditHybridKill / creditHybridKillBatch
    // Both lanes share ONE goalId, ONE target cap (48), ONE contribution table, and ONE global e.<rawEventId> dedup.
    // Generic reserveDonationTx / resolveDonationTx / creditObservation / creditBatch strictly reject hybrid goals.
    // ------------------------------------------------------------------

    /**
     * Phase 1 of C3 hybrid medical effective-use: durably reserves +16 (clamped to target 48)
     * BEFORE external medicine consumption / InfectionManager verification.
     */
    public synchronized Optional<PendingHybridMedicalTx> reserveHybridMedicalTx(
            String rawEventId, int ch, String goalId, UUID player, String medicineId) {
        if (rawEventId == null || !rawEventId.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new IllegalArgumentException("invalid rawEventId");
        }
        Objects.requireNonNull(player, "player");
        validateHybridMedicineId(medicineId);
        FrozenChapterRules rules = frozenRules.get(ch);
        if (rules != null) {
            GoalSpec existingGoal = rules.goals().stream().filter(x -> x.goalId().equals(goalId)).findFirst().orElse(null);
            if (existingGoal != null && !existingGoal.isHybridGoal()) {
                throw new IllegalArgumentException("goal is not a hybrid rescue goal: " + goalId);
            }
        }
        if (isGameplayBlocked()) return Optional.empty();
        if (!isGoalOpen(state, ch, goalId)) return Optional.empty();
        GoalSpec g = rules.goals().stream().filter(x -> x.goalId().equals(goalId)).findFirst().orElse(null);
        if (g == null || !g.isHybridGoal()) {
            throw new IllegalArgumentException("goal is not a hybrid rescue goal: " + goalId);
        }
        if (state.containsKey("e." + rawEventId)) return Optional.empty();
        int remaining = g.target() - goalCount(ch, goalId);
        int amount = Math.min(HYBRID_RESCUE_MEDICAL_INCREMENT, remaining);
        if (amount <= 0) return Optional.empty();

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("pending.tx.id", rawEventId);
        next.put("pending.tx.chapter", Integer.toString(ch));
        next.put("pending.tx.goal", goalId);
        next.put("pending.tx.player", player.toString());
        next.put("pending.tx.amount", Integer.toString(amount));
        next.put("pending.tx.lane", PENDING_LANE_HYBRID_MEDICAL);
        next.put("pending.tx.sourceId", medicineId);
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return Optional.of(new PendingHybridMedicalTx(rawEventId, ch, goalId, player, medicineId, amount));
    }

    /**
     * Phase 2 of C3 hybrid medical effective-use: called ONLY after external medicine consumption
     * and InfectionManager before/after diff is verified (or confirmed no-effect).
     * Uncertain outcomes MUST leave the reservation pending for explicit reconciliation.
     */
    public synchronized boolean resolveHybridMedicalTx(String txId, boolean verifiedEffectiveUse) {
        if (pendingDonationTx().isPresent()) {
            throw new IllegalArgumentException("pending donation tx must use resolveDonationTx: " + txId);
        }
        Optional<PendingHybridMedicalTx> opt = pendingHybridMedicalTx();
        if (opt.isEmpty() || !opt.get().txId().equals(txId)) return false;
        PendingHybridMedicalTx tx = opt.get();
        TreeMap<String, String> next = new TreeMap<>(state);
        for (String k : List.of("id", "chapter", "goal", "player", "amount", "lane", "sourceId")) {
            next.remove("pending.tx." + k);
        }
        if (verifiedEffectiveUse) {
            FrozenChapterRules rules = frozenRules.get(tx.chapterId());
            GoalSpec g = rules.goals().stream().filter(x -> x.goalId().equals(tx.goalId())).findFirst()
                    .orElseThrow(() -> new IllegalStateException("missing hybrid goal " + tx.goalId()));
            String countKey = "count.c" + tx.chapterId() + "." + tx.goalId();
            String contribKey = "contrib.c" + tx.chapterId() + "." + tx.goalId() + "." + tx.player();
            int cur = Integer.parseInt(next.getOrDefault(countKey, "0"));
            if (cur + tx.amount() > g.target()) {
                throw new IllegalStateException("hybrid medical credit would exceed target " + g.target());
            }
            int prev = Integer.parseInt(next.getOrDefault(contribKey, "0"));
            next.put(countKey, Integer.toString(cur + tx.amount()));
            next.put(contribKey, Integer.toString(prev + tx.amount()));
            next.put("e." + tx.txId(), "1");
            if (allMandatoryDone(next, tx.chapterId(), rules)) {
                settleChapterIntoMap(next, tx.chapterId(), rules);
            }
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    /**
     * Observation-lane C3 hybrid combat kill credit (+3 normalized, clamped to target 48).
     * Never accepts caller-chosen arbitrary amounts; uses global e.<rawEventId> deduplication.
     */
    public synchronized int creditHybridKill(
            int chapterId, String goalId, UUID player, String rawEventId, String killSourceId) {
        return creditHybridKillBatch(List.of(new HybridKillCredit(chapterId, goalId, player, rawEventId, killSourceId)));
    }

    public synchronized int creditHybridKillBatch(List<HybridKillCredit> batch) {
        if (batch == null || batch.isEmpty()) return 0;
        for (HybridKillCredit ev : batch) {
            if (ev == null || ev.player() == null || ev.rawEventId() == null
                    || !ev.rawEventId().matches("[A-Za-z0-9_.:-]{1,128}")) {
                throw new IllegalArgumentException("invalid HybridKillCredit");
            }
            validateHybridKillSourceId(ev.killSourceId());
            FrozenChapterRules rules = frozenRules.get(ev.chapterId());
            if (rules != null) {
                GoalSpec g = rules.goals().stream().filter(x -> x.goalId().equals(ev.goalId())).findFirst().orElse(null);
                if (g != null && !g.isHybridGoal()) {
                    throw new IllegalArgumentException("goal is not a hybrid rescue goal: " + g.goalId());
                }
            }
        }
        if (isGameplayBlocked()) return 0;
        TreeMap<String, String> next = new TreeMap<>(state);
        int totalAccepted = 0;

        for (HybridKillCredit ev : batch) {
            int ch = ev.chapterId();
            if (!"OPEN".equals(next.get("chapter." + ch + ".state"))) continue;
            FrozenChapterRules rules = frozenRules.get(ch);
            if (rules == null) continue;
            GoalSpec goal = rules.goals().stream().filter(g -> g.goalId().equals(ev.goalId())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("unknown goal " + ev.goalId()));
            if (!goal.isHybridGoal()) {
                throw new IllegalArgumentException("goal is not a hybrid rescue goal: " + goal.goalId());
            }
            if (!isGoalOpen(next, ch, ev.goalId())) continue;

            String globalEventKey = "e." + ev.rawEventId();
            if (next.containsKey(globalEventKey)) continue;

            String countKey = "count.c" + ch + "." + ev.goalId();
            int current = Integer.parseInt(next.getOrDefault(countKey, "0"));
            int accepted = Math.min(HYBRID_RESCUE_KILL_INCREMENT, goal.target() - current);
            if (accepted <= 0) continue;

            String contribKey = "contrib.c" + ch + "." + ev.goalId() + "." + ev.player();
            int prevContrib = Integer.parseInt(next.getOrDefault(contribKey, "0"));

            next.put(countKey, Integer.toString(current + accepted));
            next.put(contribKey, Integer.toString(prevContrib + accepted));
            next.put(globalEventKey, "1");
            totalAccepted += accepted;

            if (allMandatoryDone(next, ch, rules)) {
                settleChapterIntoMap(next, ch, rules);
            }
        }

        if (totalAccepted == 0) return 0;
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return totalAccepted;
    }

    // ------------------------------------------------------------------
    // Observation-only atomic batch (kill/harvest/voyage/visit/place/sfplace/team_order)
    // ------------------------------------------------------------------

    public synchronized int creditObservation(int chapterId, String goalId, UUID player, String rawEventId, int amount) {
        return creditBatch(List.of(new EventCredit(chapterId, goalId, player, rawEventId, amount)));
    }

    /**
     * Narrow, atomic shared target=1 contribution path for a Root-controlled successful defense
     * receipt. The per-player weights are derived ONLY from the receipt's immutable mob-kill map;
     * no caller-supplied point amount, no arbitrary participant weights and no generic public
     * grant method exists. Zero-kill participants receive no shared weight. The frozen goal
     * target remains exactly 1 and is completed in this same atomic write. Package consumers must
     * never expose this method to an ordinary player command.
     *
     * <p>Strict explicit target allowlist: (chapter 4, {@code c4_defense_hold}, original C4 key
     * format/behaviour), (chapter 8, {@code c8_signal_station_defense}, ONLY real
     * {@code old_signal_station} @ {@code wasteland}, independent C8 event key) and the frozen C13
     * {@code c13_grid_crisis_drill} / C16 {@code c16_dawn_defense_phase} targets (fixed public
     * site @ {@code wasteland}, independent c13/c16 event keys). The same event UUID can never be
     * reused across any shared combat target/chapter, and normal + shared contributions on the same
     * goal are mutually exclusive.
     *
     * @return 1 when the single shared target completed, 0 when closed/blocked/replayed.
     */
    public synchronized int creditSharedDefenseContribution(int chapterId, SeasonDefenseReceipt receipt) {
        // Strict explicit pair allowlist: the frozen C4 target (c4_defense_hold @ chapter 4, original
        // behaviour/keys unchanged), the frozen independent C8 target (c8_signal_station_defense @
        // chapter 8, only real old_signal_station @ wasteland) and the frozen C13/C16 targets
        // (c13_grid_crisis_drill @ the frozen C13 hub site / c16_dawn_defense_phase @
        // TBD_FIELD_SURVEY_C16_DAWN_MONUMENT, wasteland only). Any other chapter/goal/site/world is refused.
        if (receipt == null) return 0;
        String goalId = receipt.chapterGoalId();
        boolean c4Target = chapterId == C4_SHARED_DEFENSE_CHAPTER_ID
                && C4_SHARED_DEFENSE_GOAL_ID.equals(goalId);
        boolean c8Target = chapterId == C8_SHARED_DEFENSE_CHAPTER_ID
                && C8_SHARED_DEFENSE_GOAL_ID.equals(goalId);
        LaterCombatPolicy.DefenseTarget laterTarget = null;
        if (!c4Target && !c8Target) {
            laterTarget = LaterCombatPolicy.defenseTarget(chapterId, goalId);
            if (laterTarget == null) return 0;
        }
        if (c8Target && (!C8_SHARED_DEFENSE_SITE_ID.equals(receipt.siteId())
                || !C8_SHARED_DEFENSE_WORLD.equals(receipt.world()))) return 0;
        if (laterTarget != null && (!laterTarget.siteRef().equals(receipt.siteId())
                || !laterTarget.world().equals(receipt.world()))) return 0;
        FrozenChapterRules rules = frozenRules.get(chapterId);
        if (rules == null) return 0;
        GoalSpec goal = rules.goals().stream()
                .filter(g -> g.goalId().equals(goalId))
                .findFirst().orElse(null);
        if (goal == null || !goal.mandatory() || goal.target() != 1 || !goal.isObservationOnly()) return 0;
        if (isGameplayBlocked()) return 0;
        if (!isChapterOpen(chapterId) || !isGoalOpen(state, chapterId, goal.goalId())) return 0;

        // Valid event evidence: a real receipt shape must independently agree before any weight is trusted.
        if (receipt.eventId() == null
                || receipt.participants().isEmpty() || receipt.mobKills().isEmpty()
                || receipt.waves() < 1 || receipt.perWave() < 1
                || (long) receipt.waves() * (long) receipt.perWave() != receipt.mobKills().size()) {
            return 0;
        }
        if (receipt.siteId() == null || receipt.siteId().isBlank()
                || receipt.world() == null || receipt.world().isBlank()
                || receipt.leaseId() == null || receipt.leaseId().isBlank()) {
            return 0;
        }
        // Every declared participant must pass the ledger's actor policy (ledger-side check; never trust only
        // the engine's pre-check). QA default = synthetic whitelist; production = ordinary real-player UUIDs.
        for (UUID participant : receipt.participants()) {
            if (!actorPolicy.allowsSharedContributionIdentity(participant)) return 0;
        }

        String eventUuid = receipt.eventId().toString();
        String expectedEventId = c4Target
                ? "c4:defense:" + C4_SHARED_DEFENSE_GOAL_ID + ":" + eventUuid
                : c8Target
                        ? "c8:defense:" + C8_SHARED_DEFENSE_GOAL_ID + ":" + eventUuid
                        : laterTarget.eventDedupKey(receipt.eventId());
        String globalEventId = receipt.eventDedupKey();
        if (!expectedEventId.equals(globalEventId)) return 0;
        // The same event UUID may never be reused across ANY shared combat target (C4/C8/C13/C16
        // defense and C11/C15/C16 elite) or across chapters, even when the other chapter's own goal is
        // not currently open (old C4 records stay valid).
        for (String key : LaterCombatPolicy.allSharedEventDedupKeys(receipt.eventId())) {
            if (state.containsKey("e." + key)) return 0;
        }
        if (state.containsKey("e." + globalEventId)) return 0;

        for (UUID killer : receipt.mobKills().values()) {
            if (killer == null || !receipt.participants().contains(killer)) return 0;
            if (!actorPolicy.allowsSharedContributionIdentity(killer)) return 0;
        }
        Map<UUID,Integer> weights=receipt.contributionWeights();
        for(UUID player:weights.keySet())if(!receipt.participants().contains(player)||!actorPolicy.allowsSharedContributionIdentity(player))return 0;
        if (weights.isEmpty()) return 0;
        long total = 0L;
        for (int weight : weights.values()) {
            if (weight <= 0) return 0;
            total += weight;
            if (total > MAX_SHARED_CONTRIBUTION_WEIGHT) return 0;
        }
        if (receipt.effectiveDamageUnits().isEmpty() && total != receipt.mobKills().size()) return 0;

        String prefix = "shared.c" + chapterId + "." + goal.goalId() + ".";
        String normalPrefix = "contrib.c" + chapterId + "." + goal.goalId() + ".";
        for (String key : state.keySet()) {
            if (key.startsWith(prefix)) return 0;
            // Mixed normal + shared contributions on the same goal are forbidden at credit time too.
            if (key.startsWith(normalPrefix)) return 0;
        }

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("count.c" + chapterId + "." + goal.goalId(), Integer.toString(goal.target()));
        for (var entry : weights.entrySet()) {
            next.put(prefix + entry.getKey(), Integer.toString(entry.getValue()));
        }
        next.put("e." + globalEventId, "1");

        if (allMandatoryDone(next, chapterId, rules)) {
            settleChapterIntoMap(next, chapterId, rules);
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return 1;
    }

    /**
     * Narrow, atomic shared target=1 contribution path for one Root-verified completed controlled
     * elite/miniboss event (C11/C15/C16). The per-player weights come ONLY from the immutable
     * receipt's post-mitigation effective-damage units (zero-damage joined participants get no shared
     * weight; bystanders can never appear). No caller-supplied amount, no arbitrary target and no
     * generic grant API exists. The frozen goal target stays exactly 1 and completes in this same
     * atomic write (with existing settleChapterIntoMap shared-weight settlement).
     *
     * <p>Strict explicit pair allowlist: (11, c11_frost_elite_encounter), (15,
     * c15_joint_elite_operation), (16, c16_dawn_boss_phase) with their frozen public site / world /
     * lease-service / PDC tag / variant pool. The same event UUID can never be reused across any
     * shared combat target or chapter, and normal + shared contributions on the same goal are
     * mutually exclusive. Package consumers must never expose this method to a player command.
     *
     * @return 1 when the single shared target completed, 0 when closed/blocked/replayed/invalid.
     */
    public synchronized int creditSharedEliteContribution(int chapterId, EliteContributionReceipt receipt) {
        if (receipt == null) return 0;
        LaterCombatPolicy.EliteTarget target = LaterCombatPolicy.eliteTarget(chapterId, receipt.chapterGoalId());
        if (target == null) return 0;
        if (!LaterCombatPolicy.validEliteReceiptShape(receipt, target)) return 0;
        FrozenChapterRules rules = frozenRules.get(chapterId);
        if (rules == null) return 0;
        GoalSpec goal = rules.goals().stream()
                .filter(g -> g.goalId().equals(target.goalId()))
                .findFirst().orElse(null);
        if (goal == null || !goal.mandatory() || goal.target() != 1 || !goal.isObservationOnly()) return 0;
        if (isGameplayBlocked()) return 0;
        if (!isChapterOpen(chapterId) || !isGoalOpen(state, chapterId, goal.goalId())) return 0;
        for (UUID participant : receipt.participants()) {
            if (!actorPolicy.allowsSharedContributionIdentity(participant)) return 0;
        }
        long total = 0L;
        for (var entry : receipt.effectiveDamageUnits().entrySet()) {
            UUID contributor = entry.getKey();
            Integer units = entry.getValue();
            if (contributor == null || units == null || units <= 0) return 0;
            if (!receipt.participants().contains(contributor)) return 0;
            if (!actorPolicy.allowsSharedContributionIdentity(contributor)) return 0;
            total += units;
            if (total > MAX_SHARED_ELITE_WEIGHT) return 0;
        }
        if (total <= 0L) return 0;
        String globalEventId = target.eventDedupKey(receipt.eventId());
        for (String key : LaterCombatPolicy.allSharedEventDedupKeys(receipt.eventId())) {
            if (state.containsKey("e." + key)) return 0;
        }
        if (state.containsKey("e." + globalEventId)) return 0;

        String prefix = "shared.c" + chapterId + "." + goal.goalId() + ".";
        String normalPrefix = "contrib.c" + chapterId + "." + goal.goalId() + ".";
        for (String key : state.keySet()) {
            if (key.startsWith(prefix)) return 0;
            // Mixed normal + shared contributions on the same goal are forbidden at credit time too.
            if (key.startsWith(normalPrefix)) return 0;
        }

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put("count.c" + chapterId + "." + goal.goalId(), Integer.toString(goal.target()));
        for (var entry : receipt.effectiveDamageUnits().entrySet()) {
            next.put(prefix + entry.getKey(), Integer.toString(entry.getValue()));
        }
        next.put("e." + globalEventId, "1");

        if (allMandatoryDone(next, chapterId, rules)) {
            settleChapterIntoMap(next, chapterId, rules);
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return 1;
    }

    /**
     * Read-only lookup for the compact global event dedup key ({@code e.<rawEventId>}).
     * Enforces the exact same strict raw-event-id field bounds as creditBatch; never writes or grants.
     *
     * @return the consumed canonical dedup key when already persisted, otherwise empty
     */
    public synchronized Optional<String> eventDedupKey(String rawEventId) {
        if (rawEventId == null || rawEventId.length() > 128
                || !rawEventId.matches("[A-Za-z0-9_.:-]{1,128}")) {
            return Optional.empty();
        }
        String key = "e." + rawEventId;
        return state.containsKey(key) ? Optional.of(key) : Optional.empty();
    }

    /** Read-only boolean convenience for {@link #eventDedupKey(String)}. */
    public synchronized boolean hasEventDedupKey(String rawEventId) {
        return eventDedupKey(rawEventId).isPresent();
    }

    /** Read-only audit view of persisted shared kill weights for one goal. */
    public synchronized Map<UUID, Integer> sharedGoalWeights(int chapterId, String goalId) {
        String prefix = "shared.c" + chapterId + "." + goalId + ".";
        TreeMap<UUID, Integer> out = new TreeMap<>(Comparator.comparing(UUID::toString));
        for (var e : state.entrySet()) {
            if (!e.getKey().startsWith(prefix)) continue;
            UUID player = UUID.fromString(e.getKey().substring(prefix.length()));
            int weight = Integer.parseInt(e.getValue());
            if (weight <= 0) throw new IllegalStateException("invalid persisted shared weight: " + e.getKey());
            out.put(player, weight);
        }
        return Collections.unmodifiableMap(out);
    }

    /**
     * Observation-only atomic batch. Strictly rejects side-effect goals (donate/sf/medicine) and hybrid goals.
     * Commits all eligible events + any triggered chapter completion & reward settlement in ONE atomic persist.
     */
    public synchronized int creditBatch(List<EventCredit> batch) {
        if (batch == null || batch.isEmpty() || isGameplayBlocked()) return 0;
        TreeMap<String, String> next = new TreeMap<>(state);
        int totalAccepted = 0;

        for (EventCredit ev : batch) {
            if (ev == null || ev.player() == null || ev.rawEventId() == null
                    || !ev.rawEventId().matches("[A-Za-z0-9_.:-]{1,128}")) {
                throw new IllegalArgumentException("invalid EventCredit");
            }
            if (ev.amount() <= 0) continue;
            int ch = ev.chapterId();
            if (!"OPEN".equals(next.get("chapter." + ch + ".state"))) continue;
            FrozenChapterRules rules = frozenRules.get(ch);
            if (rules == null) continue;
            GoalSpec goal = rules.goals().stream().filter(g -> g.goalId().equals(ev.goalId())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("unknown goal " + ev.goalId()));
            if (goal.requiresSideEffectTx()) {
                throw new IllegalArgumentException("side-effect goal cannot use creditBatch; must use reserveDonationTx: " + goal.goalId());
            }
            if (goal.isHybridGoal()) {
                throw new IllegalArgumentException("hybrid goal cannot use creditBatch; must use creditHybridKill: " + goal.goalId());
            }
            if (!isGoalOpen(next, ch, ev.goalId())) continue;

            String globalEventKey = "e." + ev.rawEventId();
            if (next.containsKey(globalEventKey)) continue;

            String countKey = "count.c" + ch + "." + ev.goalId();
            int current = Integer.parseInt(next.getOrDefault(countKey, "0"));
            int accepted = Math.min(ev.amount(), goal.target() - current);
            if (accepted <= 0) continue;

            String contribKey = "contrib.c" + ch + "." + ev.goalId() + "." + ev.player();
            int prevContrib = Integer.parseInt(next.getOrDefault(contribKey, "0"));

            next.put(countKey, Integer.toString(current + accepted));
            next.put(contribKey, Integer.toString(prevContrib + accepted));
            next.put(globalEventKey, "1");
            totalAccepted += accepted;

            if (allMandatoryDone(next, ch, rules)) {
                settleChapterIntoMap(next, ch, rules);
            }
        }

        if (totalAccepted == 0) return 0;
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return totalAccepted;
    }

    private static boolean allMandatoryDone(TreeMap<String, String> kv, int ch, FrozenChapterRules rules) {
        return rules.goals().stream()
                .filter(GoalSpec::mandatory)
                .allMatch(g -> Integer.parseInt(kv.getOrDefault("count.c" + ch + "." + g.goalId(), "0")) == g.target());
    }

    private static void validateTypedChildReceipts(TreeMap<String, String> kv, Map<Integer, FrozenChapterRules> restored) throws DurableCanonicalStore.StoreException {
        String sfSuffix = "." + SlimefunFrozenChoiceEvidence.ATTACHED_FIELD;
        String boxSuffix = "." + TechBoxRewardModels.FIELD;
        for (var e : kv.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("choice.c") && k.endsWith(sfSuffix)) {
                String prefix = k.substring(0, k.length() - sfSuffix.length());
                if (!kv.containsKey(prefix + ".status")) {
                    throw new DurableCanonicalStore.StoreException(
                            DurableCanonicalStore.Reason.CORRUPT, "orphaned choice sfEvidence without status: " + prefix);
                }
            }
            if (k.startsWith("choice.c") && k.endsWith(boxSuffix)) {
                String prefix = k.substring(0, k.length() - boxSuffix.length());
                if (!kv.containsKey(prefix + ".status")) {
                    throw new DurableCanonicalStore.StoreException(
                            DurableCanonicalStore.Reason.CORRUPT, "orphaned choice boxResult without status: " + prefix);
                }
            }
            if (k.startsWith(TechBoxRewardModels.PITY_KEY_PREFIX)) {
                String raw = k.substring(TechBoxRewardModels.PITY_KEY_PREFIX.length());
                try {
                    UUID u = UUID.fromString(raw);
                    if (!u.toString().equals(raw)) throw new IllegalArgumentException("non-canonical box pity uuid");
                    String v = e.getValue();
                    if (v == null || !v.matches("0|[1-9][0-9]*")) throw new IllegalArgumentException("invalid box pity");
                    int p = Integer.parseInt(v);
                    if (p < 0 || p > TechBoxRewardModels.PITY_THRESHOLD) {
                        throw new IllegalArgumentException("box pity out of range");
                    }
                } catch (RuntimeException ex) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                            "invalid persisted techBox pity state: " + k, ex);
                }
            }
        }
        for (var e : kv.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("choice.c") && k.endsWith(".status")) {
                String prefix = k.substring(0, k.length() - ".status".length());
                ReceiptStatus st = ReceiptStatus.valueOf(e.getValue());
                TypedChapterRewardModels.TierQualification tier =
                        TypedChapterRewardModels.TierQualification.valueOf(requireKey(kv, prefix + ".tier"));
                String receiptId = requireKey(kv, prefix + ".id");
                Map<String, Map<String, Integer>> opts = TypedChapterRewardModels.decodeChoiceOptions(requireKey(kv, prefix + ".options"));
                if (opts.isEmpty()) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "empty choice options: " + prefix);
                }
                String locked = requireKey(kv, prefix + ".locked");
                if (!"-".equals(locked) && !opts.containsKey(locked)) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "locked choice not in options: " + prefix);
                }
                TypedChapterRewardModels.ChildEffectStatus mat = TypedChapterRewardModels.ChildEffectStatus.valueOf(requireKey(kv, prefix + ".matStatus"));
                TypedChapterRewardModels.ChildEffectStatus ent = TypedChapterRewardModels.ChildEffectStatus.valueOf(requireKey(kv, prefix + ".entStatus"));
                if (st == ReceiptStatus.DONE && "-".equals(locked)) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, "DONE choice receipt missing locked choice: " + prefix);
                }
                validateChoiceSlimefunEvidence(kv, prefix, st, tier, receiptId, opts, locked, mat, ent, restored);
                validateChoiceTechBox(kv, prefix, st, tier, receiptId, opts, locked, mat, ent, restored);
            } else if (k.startsWith("memento.c") && k.endsWith(".status")) {
                String prefix = k.substring(0, k.length() - ".status".length());
                ReceiptStatus.valueOf(e.getValue());
                requireKey(kv, prefix + ".id");
                requireKey(kv, prefix + ".mementoId");
                TypedChapterRewardModels.decodeLabelB64(requireKey(kv, prefix + ".labelB64"));
                String catchup=kv.get(prefix+".catchupSource");
                if(catchup!=null){
                    try{
                        String rest=prefix.substring("memento.c".length()); int dot=rest.indexOf('.');
                        int ch=Integer.parseInt(rest.substring(0,dot)); UUID uid=UUID.fromString(rest.substring(dot+1));
                        if(!prefix.equals("memento.c"+ch+"."+uid)||!catchup.matches("[0-9a-f]{32}")||
                                !Integer.toString(ch).equals(kv.get("catchup.used."+uid+"."+catchup))||
                                !"COMPLETED".equals(kv.get("chapter."+ch+".state")))throw new IllegalArgumentException("invalid catchup proof");
                        var rules=restored.get(ch); if(rules==null||rules.contentBinding()==null)throw new IllegalArgumentException("catchup rules absent");
                        var spec=TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8()).orElseThrow();
                        if(!Objects.equals(spec.guaranteedMementoId(),kv.get(prefix+".mementoId"))||
                                !Objects.equals(spec.guaranteedMementoLabel(),TypedChapterRewardModels.decodeLabelB64(requireKey(kv,prefix+".labelB64")))||
                                !Objects.equals(rules.seasonId()+":c"+ch+":"+uid+":memento",kv.get(prefix+".id")))throw new IllegalArgumentException("catchup catalog mismatch");
                    }catch(RuntimeException ex){throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,"invalid catchup memento "+prefix,ex);}
                }
            } else if(k.startsWith("catchup.used.")){
                try{
                    String rest=k.substring("catchup.used.".length());int dot=rest.indexOf('.');
                    UUID uid=UUID.fromString(rest.substring(0,dot));String source=rest.substring(dot+1);int ch=Integer.parseInt(e.getValue());
                    if(ch<1||ch>16||!source.matches("[0-9a-f]{32}")||!k.equals("catchup.used."+uid+"."+source)||
                            !source.equals(kv.get("memento.c"+ch+"."+uid+".catchupSource"))||
                            !kv.containsKey("memento.c"+ch+"."+uid+".status"))throw new IllegalArgumentException("orphan catchup evidence");
                }catch(RuntimeException ex){throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,"invalid catchup receipt "+k,ex);}
            } else if (k.startsWith("bonus.c") && k.endsWith(".status")) {
                String prefix = k.substring(0, k.length() - ".status".length());
                validateBonusReceiptGroup(kv, prefix, restored);
            }
        }
    }

    /**
     * Strict cold-start validation of the optional sfEvidence field on an existing choice receipt.
     * Absent/"-"/empty keeps the legacy receipt format untouched. Present evidence is re-derived
     * exclusively from the frozen chapter content + this receipt's own identity/locked option.
     */
    private static void validateChoiceSlimefunEvidence(
            TreeMap<String, String> kv, String prefix, ReceiptStatus st,
            TypedChapterRewardModels.TierQualification tier, String receiptId,
            Map<String, Map<String, Integer>> opts, String locked,
            TypedChapterRewardModels.ChildEffectStatus mat,
            TypedChapterRewardModels.ChildEffectStatus ent,
            Map<Integer, FrozenChapterRules> restored) throws DurableCanonicalStore.StoreException {
        String sfRaw = kv.get(prefix + "." + SlimefunFrozenChoiceEvidence.ATTACHED_FIELD);
        Optional<SlimefunFrozenChoiceEvidence> evOpt;
        try {
            evOpt = SlimefunFrozenChoiceEvidence.decodeOptional(sfRaw);
        } catch (RuntimeException ex) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "invalid choice sfEvidence encoding at " + prefix + ": " + ex.getMessage(), ex);
        }
        boolean hasRawAbsenceMarker = sfRaw == null || sfRaw.isEmpty() || "-".equals(sfRaw);
        if (evOpt.isEmpty() && !hasRawAbsenceMarker) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "unexpected empty decoded sfEvidence at " + prefix);
        }
        try {
            String mid = prefix.substring("choice.c".length());
            int dot = mid.indexOf('.');
            if (dot <= 0) throw new IllegalArgumentException("malformed choice receipt key");
            int ch = Integer.parseInt(mid.substring(0, dot));
            String playerRaw = mid.substring(dot + 1);
            UUID player = UUID.fromString(playerRaw);
            if (!("choice.c" + ch + "." + player).equals(prefix)) {
                throw new IllegalArgumentException("non-canonical choice receipt key");
            }
            FrozenChapterRules rules = restored.get(ch);
            if (rules == null) throw new IllegalArgumentException("choice receipt for untracked chapter " + ch);

            TypedChapterRewardModels.FrozenChapterRewardSpec spec = null;
            if (rules.contentBinding() != null) {
                spec = TypedChapterRewardModels.parseFrozenRewardSpec(
                        rules.rewardPayloadUtf8()).orElse(null);
            }
            String lockedChoiceId = "-".equals(locked) ? null : locked;
            FrozenChoiceOption frozenOption = null;
            if (lockedChoiceId != null && spec != null) {
                for (FrozenChoiceOption o : spec.optionsForTier(tier)) {
                    if (o.choiceId().equals(lockedChoiceId)) {
                        frozenOption = o;
                        break;
                    }
                }
            }
            boolean frozenIsSf = frozenOption != null && frozenOption.slimefunChoice() != null;
            if (evOpt.isEmpty()) {
                if (frozenIsSf) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                            "locked SF choice receipt is missing sfEvidence: " + prefix);
                }
                return;
            }
            SlimefunFrozenChoiceEvidence ev = evOpt.get();
            if (lockedChoiceId == null) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "sfEvidence present on unlocked choice receipt: " + prefix);
            }
            String expectedReceiptId = rules.seasonId() + ":c" + ch + ":" + player + ":choice";
            if (!expectedReceiptId.equals(receiptId)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "choice receipt sourceId mismatch: expected " + expectedReceiptId + " got " + receiptId);
            }
            Map<String, Integer> chosen = opts.get(lockedChoiceId);
            ev.requireSameExistingChoiceReceipt(rules.seasonId(), ch, player, receiptId, lockedChoiceId);
            if (!ev.matchesFrozenOption(chosen)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "sfEvidence lines do not match locked frozen option: " + prefix);
            }
            if (spec == null || frozenOption == null || frozenOption.slimefunChoice() == null) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "sfEvidence present but locked option is not an SF-frozen option: " + prefix);
            }
            if (!frozenOption.rewards().equals(chosen)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "locked option map drifted from frozen chapter definition: " + prefix);
            }
            FrozenSlimefunChoice sf = frozenOption.slimefunChoice();
            if (!sf.binding().seasonId().equals(rules.seasonId())
                    || sf.binding().chapterId() != ch
                    || !sf.binding().choiceId().equals(lockedChoiceId)
                    || !TypedChapterRewardModels.SF_CHOICE_RECEIPT_KIND.equals(sf.binding().receiptKind())) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "slimefunChoice frozen binding mismatch at " + prefix);
            }
            if (sf.settlement().frozenEra() != rules.era()) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "slimefunChoice frozen settlement era mismatch at " + prefix);
            }
            SlimefunFrozenChoiceEvidence expected = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                    sf.catalog(), sf.approval(), sf.settlement(), rules.seasonId(), ch, player,
                    receiptId, lockedChoiceId, sf.lines());
            if (!expected.equals(ev)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "sfEvidence does not match frozen chapter catalog/approval/lines: " + prefix);
            }
            if (ent != TypedChapterRewardModels.ChildEffectStatus.NONE) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "SF choice receipt must not carry entitlement child status: " + prefix);
            }
            // SF has a single package effect: DONE and package-DONE are installed together.
            // No ambiguous or previously finished effect may be reopened as a fresh package.
            if ((st == ReceiptStatus.DONE && mat != TypedChapterRewardModels.ChildEffectStatus.DONE)
                    || ((st == ReceiptStatus.IN_FLIGHT || st == ReceiptStatus.AVAILABLE)
                        && mat != TypedChapterRewardModels.ChildEffectStatus.PENDING)
                    || (st != ReceiptStatus.DONE && st != ReceiptStatus.IN_FLIGHT && st != ReceiptStatus.AVAILABLE)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "SF choice parent/package state inconsistent: " + prefix);
            }
        } catch (DurableCanonicalStore.StoreException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "invalid sfEvidence binding at " + prefix + ": " + ex.getMessage(), ex);
        }
    }

    /**
     * Strict cold-start validation of the optional boxResult field on an existing choice receipt.
     * Absent keeps legacy/SF receipts untouched. Present must belong to a frozen techBox option,
     * match the existing choice receipt and be fully self-consistent (pool/spec/roll/pity/lines).
     */
    private static void validateChoiceTechBox(
            TreeMap<String, String> kv, String prefix, ReceiptStatus st,
            TypedChapterRewardModels.TierQualification tier, String receiptId,
            Map<String, Map<String, Integer>> opts, String locked,
            TypedChapterRewardModels.ChildEffectStatus mat,
            TypedChapterRewardModels.ChildEffectStatus ent,
            Map<Integer, FrozenChapterRules> restored) throws DurableCanonicalStore.StoreException {
        String raw = kv.get(prefix + "." + TechBoxRewardModels.FIELD);
        try {
            String mid = prefix.substring("choice.c".length());
            int dot = mid.indexOf('.');
            if (dot <= 0) throw new IllegalArgumentException("malformed choice receipt key");
            int ch = Integer.parseInt(mid.substring(0, dot));
            String playerRaw = mid.substring(dot + 1);
            UUID player = UUID.fromString(playerRaw);
            if (!("choice.c" + ch + "." + player).equals(prefix)) {
                throw new IllegalArgumentException("non-canonical choice receipt key");
            }
            FrozenChapterRules rules = restored.get(ch);
            if (rules == null) throw new IllegalArgumentException("choice receipt for untracked chapter " + ch);
            TypedChapterRewardModels.FrozenChapterRewardSpec spec = null;
            if (rules.contentBinding() != null) {
                spec = TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8()).orElse(null);
            }
            String lockedChoiceId = "-".equals(locked) ? null : locked;
            FrozenChoiceOption frozenOption = null;
            if (lockedChoiceId != null && spec != null) {
                for (FrozenChoiceOption o : spec.optionsForTier(tier)) {
                    if (o.choiceId().equals(lockedChoiceId)) { frozenOption = o; break; }
                }
            }
            boolean frozenIsBox = frozenOption != null && frozenOption.techBox() != null;
            if (raw == null) {
                if (frozenIsBox) {
                    throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                            "locked techBox choice receipt is missing boxResult: " + prefix);
                }
                return;
            }
            if (raw.isEmpty() || "-".equals(raw)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "empty choice boxResult at " + prefix);
            }
            if (lockedChoiceId == null) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "boxResult present on unlocked choice receipt: " + prefix);
            }
            if (!frozenIsBox) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "boxResult present but locked option is not a frozen techBox option: " + prefix);
            }
            String expectedReceiptId = rules.seasonId() + ":c" + ch + ":" + player + ":choice";
            if (!expectedReceiptId.equals(receiptId)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "choice receipt sourceId mismatch: expected " + expectedReceiptId + " got " + receiptId);
            }
            Map<String, Integer> chosen = opts.get(lockedChoiceId);
            if (!frozenOption.rewards().equals(chosen)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "locked option map drifted from frozen chapter definition: " + prefix);
            }
            TechBoxRewardModels.FrozenTechBox box = frozenOption.techBox();
            if (!box.binding().seasonId().equals(rules.seasonId())
                    || box.binding().chapterId() != ch
                    || !box.binding().choiceId().equals(lockedChoiceId)
                    || box.settlement().frozenEra() != rules.era()) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "techBox frozen binding mismatch at " + prefix);
            }
            TechBoxRewardModels.TechBoxResult result = TechBoxRewardModels.decodeResult(raw);
            TechBoxRewardModels.validateResult(box, result, receiptId, ch, player, lockedChoiceId);
            if (ent != TypedChapterRewardModels.ChildEffectStatus.NONE) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "techBox choice receipt must not carry entitlement child status: " + prefix);
            }
            if ((st == ReceiptStatus.DONE && mat != TypedChapterRewardModels.ChildEffectStatus.DONE)
                    || ((st == ReceiptStatus.IN_FLIGHT || st == ReceiptStatus.AVAILABLE)
                        && mat != TypedChapterRewardModels.ChildEffectStatus.PENDING)
                    || st == ReceiptStatus.EMPTY) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "techBox choice parent/package state inconsistent: " + prefix);
            }
            if (!kv.containsKey(TechBoxRewardModels.PITY_KEY_PREFIX + player)) {
                throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                        "techBox receipt missing persisted pity state for player: " + prefix);
            }
        } catch (DurableCanonicalStore.StoreException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "invalid choice boxResult binding at " + prefix + ": " + ex.getMessage(), ex);
        }
    }

    private static void validateSharedContributionState(
            TreeMap<String, String> kv, Map<Integer, FrozenChapterRules> restored, SeasonActorPolicy actorPolicy)
            throws DurableCanonicalStore.StoreException {
        Map<String, Long> groupTotals = new LinkedHashMap<>();
        Set<String> sharedGroups = new LinkedHashSet<>();
        for (var entry : kv.entrySet()) {
            String key = entry.getKey();
            if (!key.startsWith("shared.")) continue;
            String prefix = "shared.c";
            int firstDot = key.indexOf('.', prefix.length());
            int secondDot = firstDot < 0 ? -1 : key.indexOf('.', firstDot + 1);
            if (!key.startsWith(prefix) || firstDot < 0 || secondDot < 0) {
                throw corrupt("malformed shared contribution key: " + key);
            }
            String chapterToken = key.substring(prefix.length(), firstDot);
            String goalId = key.substring(firstDot + 1, secondDot);
            String playerToken = key.substring(secondDot + 1);
            if (!chapterToken.matches("[0-9]{1,2}") || !goalId.matches("[a-z0-9_]{1,48}")) {
                throw corrupt("malformed shared contribution key: " + key);
            }
            int chapterId;
            UUID player;
            int weight;
            try {
                chapterId = Integer.parseInt(chapterToken);
                if (!Integer.toString(chapterId).equals(chapterToken)) throw new IllegalArgumentException("noncanonical chapter");
                player = UUID.fromString(playerToken);
                if (!player.toString().equals(playerToken)) throw new IllegalArgumentException("noncanonical UUID");
                weight = Integer.parseInt(entry.getValue());
                if (!Integer.toString(weight).equals(entry.getValue())) throw new IllegalArgumentException("noncanonical weight");
            } catch (RuntimeException ex) {
                throw corrupt("invalid shared contribution value: " + key, ex);
            }
            // Restore is as strict as the writer: only the explicit frozen shared defense/elite targets
            // (legacy C4/C8 defense + C13/C16 defense + C11/C15/C16 elite) may persist.
            boolean c4Target = chapterId == C4_SHARED_DEFENSE_CHAPTER_ID
                    && C4_SHARED_DEFENSE_GOAL_ID.equals(goalId);
            boolean c8Target = chapterId == C8_SHARED_DEFENSE_CHAPTER_ID
                    && C8_SHARED_DEFENSE_GOAL_ID.equals(goalId);
            LaterCombatPolicy.DefenseTarget laterDefense = LaterCombatPolicy.defenseTarget(chapterId, goalId);
            LaterCombatPolicy.EliteTarget laterElite = LaterCombatPolicy.eliteTarget(chapterId, goalId);
            if (!c4Target && !c8Target && laterDefense == null && laterElite == null) {
                throw corrupt("shared contribution for ineligible target: " + key);
            }
            // Identity policy is explicit: QA default still rejects real/non-whitelist UUIDs as tamper, while
            // the production policy accepts legitimate real-player UUIDs instead of auto-classifying CORRUPT.
            if (actorPolicy == null || !actorPolicy.allowsSharedContributionIdentity(player)) {
                throw new DurableCanonicalStore.StoreException(
                        DurableCanonicalStore.Reason.CORRUPT, "shared contribution from disallowed identity: " + key);
            }
            FrozenChapterRules rules = restored.get(chapterId);
            if (rules == null) {
                throw corrupt("shared contribution for unknown chapter: " + key);
            }
            GoalSpec goal = rules.goals().stream().filter(g -> g.goalId().equals(goalId)).findFirst().orElse(null);
            if (goal == null || !goal.mandatory() || goal.target() != 1 || !goal.isObservationOnly()) {
                throw corrupt("shared contribution for ineligible goal: " + key);
            }
            int maxWeight = laterElite != null ? MAX_SHARED_ELITE_WEIGHT : MAX_SHARED_CONTRIBUTION_WEIGHT;
            if (weight <= 0 || weight > maxWeight) {
                throw corrupt("shared contribution weight out of bounds: " + key);
            }
            String groupKey = chapterId + "." + goalId;
            long groupTotal = groupTotals.merge(groupKey, (long) weight, Long::sum);
            if (groupTotal > maxWeight) {
                throw corrupt("shared group weight total out of bounds: " + key);
            }
            int count;
            try {
                count = Integer.parseInt(kv.getOrDefault("count.c" + chapterId + "." + goalId, "0"));
            } catch (RuntimeException ex) {
                throw corrupt("invalid shared goal count: " + key, ex);
            }
            if (count < 1 || count > goal.target()) {
                throw corrupt("shared goal is not completed at target=1: " + key);
            }
            sharedGroups.add(groupKey);
        }

        // Global cross-target/chapter event evidence: every shared combat event key must carry a
        // canonical UUID and value "1", and one event UUID may never appear under two prefixes
        // (C4/C8/C13/C16 defense or C11/C15/C16 elite). Old C4/C8 keys keep their exact namespaces.
        Map<String, String> eventUuidToPrefix = new LinkedHashMap<>();
        for (String rawPrefix : LaterCombatPolicy.allSharedEventKeyPrefixes()) {
            String eventPrefix = "e." + rawPrefix;
            for (String key : kv.keySet()) {
                if (!key.startsWith(eventPrefix)) continue;
                String eventId = key.substring(eventPrefix.length());
                try {
                    if (!UUID.fromString(eventId).toString().equals(eventId) || !"1".equals(kv.get(key))) {
                        throw new IllegalArgumentException("noncanonical event evidence");
                    }
                } catch (RuntimeException ex) {
                    throw corrupt("invalid defense/elite event evidence: " + key, ex);
                }
                String prior = eventUuidToPrefix.putIfAbsent(eventId, eventPrefix);
                if (prior != null && !prior.equals(eventPrefix)) {
                    throw corrupt("shared combat event UUID reused across targets/chapters: " + eventId);
                }
            }
        }

        for (String groupKey : sharedGroups) {
            int dot = groupKey.indexOf('.');
            int chapterId = Integer.parseInt(groupKey.substring(0, dot));
            String goalId = groupKey.substring(dot + 1);
            boolean c4Target = chapterId == C4_SHARED_DEFENSE_CHAPTER_ID
                    && C4_SHARED_DEFENSE_GOAL_ID.equals(goalId);
            boolean c8Target = chapterId == C8_SHARED_DEFENSE_CHAPTER_ID
                    && C8_SHARED_DEFENSE_GOAL_ID.equals(goalId);
            LaterCombatPolicy.DefenseTarget laterDefense = LaterCombatPolicy.defenseTarget(chapterId, goalId);
            LaterCombatPolicy.EliteTarget laterElite = LaterCombatPolicy.eliteTarget(chapterId, goalId);
            String expectedEventPrefix;
            if (c4Target) {
                expectedEventPrefix = C4_SHARED_DEFENSE_EVENT_PREFIX;
            } else if (c8Target) {
                expectedEventPrefix = C8_SHARED_DEFENSE_EVENT_PREFIX;
            } else if (laterDefense != null) {
                expectedEventPrefix = "e." + laterDefense.eventKeyPrefix();
            } else if (laterElite != null) {
                expectedEventPrefix = "e." + laterElite.eventKeyPrefix();
            } else {
                throw corrupt("shared contribution for ineligible target: " + groupKey);
            }
            String normalPrefix = "contrib.c" + chapterId + "." + goalId + ".";
            for (String key : kv.keySet()) {
                if (key.startsWith(normalPrefix)) {
                    throw corrupt("goal has both normal and shared contributions: " + key);
                }
            }
            int eventKeys = 0;
            for (String key : kv.keySet()) {
                if (key.startsWith(expectedEventPrefix)) eventKeys++;
            }
            if (eventKeys != 1) {
                throw corrupt("shared combat group requires exactly one valid event evidence key, got " + eventKeys);
            }
        }
    }

    private static DurableCanonicalStore.StoreException corrupt(String message) {
        return new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, message);
    }

    private static DurableCanonicalStore.StoreException corrupt(String message, Throwable cause) {
        return new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT, message, cause);
    }

    private record ContributionSnapshot(Map<String, Map<UUID,Integer>> normal, Map<String,Map<UUID,Integer>> shared) {}
    private static ContributionSnapshot contributionSnapshot(Map<String,String> next,int ch,FrozenChapterRules rules){
        Map<String, Map<UUID, Integer>> snap = new LinkedHashMap<>();
        Map<String, Map<UUID, Integer>> sharedSnap = new LinkedHashMap<>();
        for (GoalSpec g : rules.goals()) {
            Map<UUID, Integer> m = new LinkedHashMap<>();
            String prefix = "contrib.c" + ch + "." + g.goalId() + ".";
            for (var e : next.entrySet()) {
                if (e.getKey().startsWith(prefix)) {
                    m.put(UUID.fromString(e.getKey().substring(prefix.length())), Integer.parseInt(e.getValue()));
                }
            }
            snap.put(g.goalId(), m);

            Map<UUID, Integer> shared = new LinkedHashMap<>();
            String sharedPrefix = "shared.c" + ch + "." + g.goalId() + ".";
            for (var e : next.entrySet()) {
                if (!e.getKey().startsWith(sharedPrefix)) continue;
                UUID player = UUID.fromString(e.getKey().substring(sharedPrefix.length()));
                int weight = Integer.parseInt(e.getValue());
                if (weight <= 0) {
                    throw new IllegalStateException("invalid shared contribution: " + e.getKey());
                }
                shared.put(player, weight);
            }
            if (!shared.isEmpty()) sharedSnap.put(g.goalId(), shared);
        }
        return new ContributionSnapshot(snap,sharedSnap);
    }

    public record PlayerContributionView(int chapterId,boolean settled,TypedChapterRewardModels.RationalScore score,
        List<SeasonModels.ContributionLine> lines) {}
    /** Pure, player-specific view. No receipt creation, account mutation or settlement. */
    public synchronized Optional<PlayerContributionView> previewContribution(int ch,UUID player){
        Objects.requireNonNull(player,"player");
        FrozenChapterRules rules=frozenRules.get(ch);
        if(rules==null||(!isChapterOpen(ch)&&!isChapterCompleted(ch))||fault().isPresent())return Optional.empty();
        var snap=contributionSnapshot(state,ch,rules);
        var lines=SeasonModels.partialContributionLines(rules,snap.normal(),snap.shared(),player);
        var score=lines.stream().map(SeasonModels.ContributionLine::score).reduce(
            new TypedChapterRewardModels.RationalScore(java.math.BigInteger.ZERO,java.math.BigInteger.ONE),
            TypedChapterRewardModels.RationalScore::add);
        boolean settled=isChapterCompleted(ch);
        if(settled){
            var persisted=settledScoresForChapter(ch).getOrDefault(player,
                new TypedChapterRewardModels.RationalScore(java.math.BigInteger.ZERO,java.math.BigInteger.ONE));
            if(score.compareTo(persisted)!=0)return Optional.empty();
            score=persisted;
        }
        return Optional.of(new PlayerContributionView(ch,settled,score,List.copyOf(lines)));
    }

    /** Read-only chapter-wide view. One contribution snapshot, exact scores, no persistence. */
    public synchronized Optional<Map<UUID,PlayerContributionView>> previewChapterContributions(int ch) {
        FrozenChapterRules rules=frozenRules.get(ch);
        if(rules==null||(!isChapterOpen(ch)&&!isChapterCompleted(ch))||fault().isPresent())return Optional.empty();
        var snap=contributionSnapshot(state,ch,rules);
        Set<UUID> players=new HashSet<>();
        snap.normal().values().forEach(m->players.addAll(m.keySet()));
        snap.shared().values().forEach(m->players.addAll(m.keySet()));
        boolean settled=isChapterCompleted(ch);
        var scores=settled?settledScoresForChapter(ch):Map.<UUID,TypedChapterRewardModels.RationalScore>of();
        players.addAll(scores.keySet());
        Map<UUID,PlayerContributionView> result=new HashMap<>();
        for(UUID id:players){
            var lines=SeasonModels.partialContributionLines(rules,snap.normal(),snap.shared(),id);
            var score=lines.stream().map(SeasonModels.ContributionLine::score).reduce(
                new TypedChapterRewardModels.RationalScore(java.math.BigInteger.ZERO,java.math.BigInteger.ONE),
                TypedChapterRewardModels.RationalScore::add);
            if(settled){
                var actual=scores.getOrDefault(id,new TypedChapterRewardModels.RationalScore(java.math.BigInteger.ZERO,java.math.BigInteger.ONE));
                if(score.compareTo(actual)!=0)return Optional.empty();
                score=actual;
            }
            if(lines.stream().anyMatch(l->l.credited()>0))
                result.put(id,new PlayerContributionView(ch,settled,score,List.copyOf(lines)));
        }
        return Optional.of(Map.copyOf(result));
    }

    /** Enable only future, unopened chapters. Persist the policy pin once, never change it after release. */
    public synchronized int enableOptionalBounties(){
        if(fault().isPresent())throw new IllegalStateException("season ledger fault");
        if(state.containsKey("bounty.policy.v1.start"))return Integer.parseInt(state.get("bounty.policy.v1.start"));
        int start=Math.max(3,frozenRules.keySet().stream().mapToInt(Integer::intValue).max().orElse(0)+1);
        var next=new TreeMap<>(state);next.put("bounty.policy.v1.start",Integer.toString(start));next.put("bounty.policy.v1.sha",OptionalBountyPolicy.hash());
        store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);return start;
    }
    public synchronized boolean optionalBountyEnabled(int ch){
        return state.containsKey("bounty.policy.v1.start")&&ch>=Integer.parseInt(state.get("bounty.policy.v1.start"))&&ch<=16;
    }
    public record OptionalBountyReceipt(int chapter,UUID player,ReceiptStatus status,Map<String,Integer> items,long routeCoupons){
        public String id(){return "bounty-c"+chapter;}
    }
    private static String bountyKey(int ch,UUID p){return "bounty.c"+ch+"."+p+".status";}
    private static List<OptionalBountyReceipt> optionalBountiesForState(TreeMap<String,String> kv,Map<Integer,FrozenChapterRules> frozen){
        if(!kv.containsKey("bounty.policy.v1.start"))return List.of();
        int start=Integer.parseInt(kv.get("bounty.policy.v1.start"));
        List<OptionalBountyReceipt> out=new ArrayList<>();
        for(var spec:OptionalBountyPolicy.specs()){
            if(spec.chapter()<start)continue;var rules=frozen.get(spec.chapter());if(rules==null)continue;
            if(!OptionalBountyPolicy.binds(spec,rules))throw new IllegalStateException("optional bounty frozen goal mismatch");
            int count=Integer.parseInt(kv.getOrDefault("count.c"+spec.chapter()+"."+spec.goal(),"0"));
            boolean done="COMPLETED".equals(kv.get("chapter."+spec.chapter()+".state"));
            if(count<=0||(!done&&count<spec.target()))continue;
            var snap=contributionSnapshot(kv,spec.chapter(),rules);
            var optional=snap.normal().getOrDefault(spec.goal(),Map.of());
            var team=snap.shared().getOrDefault(spec.teamGoal(),Map.of());
            if(optional.values().stream().mapToInt(Integer::intValue).sum()!=count)throw new IllegalStateException("optional contribution count mismatch");
            OptionalBountyPolicy.allocate(spec,optional,team).forEach((id,goods)->{
                String key=bountyKey(spec.chapter(),id);
                var st=ReceiptStatus.valueOf(kv.getOrDefault(key,ReceiptStatus.AVAILABLE.name()));
                if(st==ReceiptStatus.EMPTY)throw new IllegalStateException("optional empty receipt");
                out.add(new OptionalBountyReceipt(spec.chapter(),id,st,goods.items(),goods.routeCoupons()));
            });
        }return List.copyOf(out);
    }
    private static void validateOptionalBountyState(TreeMap<String,String> kv,Map<Integer,FrozenChapterRules> frozen){
        boolean pinned=kv.containsKey("bounty.policy.v1.start");
        if(pinned){int start=Integer.parseInt(kv.get("bounty.policy.v1.start"));
            if(start<3||start>17||!OptionalBountyPolicy.hash().equals(kv.get("bounty.policy.v1.sha")))throw new IllegalStateException("optional bounty policy pin mismatch");
        }else if(kv.keySet().stream().anyMatch(k->k.startsWith("bounty.")))throw new IllegalStateException("missing optional bounty policy pin");
        Set<String> valid=new HashSet<>();
        for(var r:optionalBountiesForState(kv,frozen))valid.add(bountyKey(r.chapter(),r.player()));
        for(var k:kv.keySet())if(k.startsWith("bounty.")&&!k.equals("bounty.policy.v1.start")&&!k.equals("bounty.policy.v1.sha")&&!valid.contains(k))
            throw new IllegalStateException("orphan optional bounty receipt");
    }
    public synchronized List<OptionalBountyReceipt> allOptionalBounties(){return fault().isPresent()?List.of():optionalBountiesForState(state,frozenRules);}
    public synchronized boolean beginOptionalBounty(int ch,UUID id){
        var r=allOptionalBounties().stream().filter(x->x.chapter()==ch&&x.player().equals(id)&&x.status()==ReceiptStatus.AVAILABLE).findFirst();
        if(r.isEmpty())return false;
        var next=new TreeMap<>(state);next.put(bountyKey(ch,id),ReceiptStatus.IN_FLIGHT.name());store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);return true;
    }
    public synchronized boolean reconcileOptionalBounty(int ch,UUID id,boolean delivered){
        if(fault().isPresent()||!ReceiptStatus.IN_FLIGHT.name().equals(state.get(bountyKey(ch,id))))return false;
        var next=new TreeMap<>(state);next.put(bountyKey(ch,id),delivered?ReceiptStatus.DONE.name():ReceiptStatus.AVAILABLE.name());store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);return true;
    }

    private void settleChapterIntoMap(TreeMap<String, String> next, int ch, FrozenChapterRules rules) {
        var snapshot=contributionSnapshot(next,ch,rules);
        Map<UUID, PlayerSettlement> settled = SeasonModels.settleChapterExactWithSharedWeights(rules, snapshot.normal(), snapshot.shared());
        Optional<TypedChapterRewardModels.FrozenChapterRewardSpec> frozenSpec =
                rules.contentBinding() != null
                        ? TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8())
                        : Optional.empty();
        TypedChapterRewardModels.FrozenAttachedEntitlements attachedSpec =
                rules.contentBinding() != null
                        ? TypedChapterRewardModels.parseAttachedEntitlements(rules.rewardPayloadUtf8())
                        : TypedChapterRewardModels.FrozenAttachedEntitlements.EMPTY;

        for (var e : settled.entrySet()) {
            UUID u = e.getKey();
            PlayerSettlement ps = e.getValue();
            next.put("settled.c" + ch + ".score." + u, ps.scoreNum() + "/" + ps.scoreDen());
            next.put("receipt.c" + ch + "." + u + ".items", encodeItems(ps.poolItems()));
            next.put("receipt.c" + ch + "." + u + ".status",
                    ps.poolItems().isEmpty() ? ReceiptStatus.EMPTY.name() : ReceiptStatus.AVAILABLE.name());
            boolean p4Future = P4WorldRewardState.future(next,ch);
            var tier = p4Future?TypedChapterRewardModels.TierQualification.NONE:TypedChapterRewardModels.qualifyTier(ps.scoreNum(), ps.scoreDen());

            // Independent tier-attached bonus receipt: derived ONLY from exact settled score + frozen content.
            // Never derived from old choices and never shares keys with choice/memento/pool receipts.
            if (tier != TypedChapterRewardModels.TierQualification.NONE) {
                Map<AccountEntitlementLedger.EntitlementKind, Long> attached = attachedSpec.forTier(tier);
                if (!attached.isEmpty()) {
                    String bp = "bonus.c" + ch + "." + u + ".";
                    next.put(bp + "id", rules.seasonId() + ":c" + ch + ":" + u + ":bonus");
                    next.put(bp + "tier", tier.name());
                    next.put(bp + "entitlements", AccountEntitlementLedger.encodeEntitlements(attached));
                    next.put(bp + "status", ReceiptStatus.AVAILABLE.name());
                }
            }
            if (frozenSpec.isPresent()) {
                var spec = frozenSpec.get();
                if (tier != TypedChapterRewardModels.TierQualification.NONE) {
                    List<TypedChapterRewardModels.FrozenChoiceOption> opts = spec.optionsForTier(tier);
                    if (!opts.isEmpty()) {
                        String cp = "choice.c" + ch + "." + u + ".";
                        next.put(cp + "id", rules.seasonId() + ":c" + ch + ":" + u + ":choice");
                        next.put(cp + "tier", tier.name());
                        next.put(cp + "options", TypedChapterRewardModels.encodeChoiceOptions(opts));
                        next.put(cp + "status", ReceiptStatus.AVAILABLE.name());
                        next.put(cp + "locked", "-");
                        next.put(cp + "matStatus", TypedChapterRewardModels.ChildEffectStatus.NONE.name());
                        next.put(cp + "entStatus", TypedChapterRewardModels.ChildEffectStatus.NONE.name());
                    }
                }
                if (tier != TypedChapterRewardModels.TierQualification.NONE || (p4Future &&
                        new TypedChapterRewardModels.RationalScore(ps.scoreNum(),ps.scoreDen()).compareTo(
                                new TypedChapterRewardModels.RationalScore(java.math.BigInteger.valueOf(5),java.math.BigInteger.ONE))>=0)) {
                    if (spec.guaranteedMementoId() != null && !spec.guaranteedMementoId().isBlank()) {
                        String mp = "memento.c" + ch + "." + u + ".";
                        next.put(mp + "id", rules.seasonId() + ":c" + ch + ":" + u + ":memento");
                        next.put(mp + "mementoId", spec.guaranteedMementoId());
                        next.put(mp + "labelB64", TypedChapterRewardModels.encodeLabelB64(spec.guaranteedMementoLabel()));
                        next.put(mp + "status", ReceiptStatus.AVAILABLE.name());
                    }
                }
            }
        }
        next.put("chapter." + ch + ".state", "COMPLETED");
        if(P4WorldRewardState.active(next)){
            Set<UUID> eligible=Set.of();
            if(P4WorldRewardState.future(next,ch)){
                try{eligible=Set.copyOf(p4OrdinaryEligibility.get());}catch(RuntimeException ex){eligible=Set.of();}
            }
            P4WorldRewardState.freezeSettlement(next,ch,eligible);
        }
    }

    /** Freeze an independently versioned reward policy after the last already-open chapter. */
    public synchronized int activateP4WorldRewards(P4WorldRewardPolicy policy,java.util.function.Supplier<Set<UUID>> eligibility){
        Objects.requireNonNull(policy);Objects.requireNonNull(eligibility);
        if(fault().isPresent())throw new IllegalStateException("ledger fault");
        if(actorPolicy==SeasonActorPolicy.qaOnly()&&seasonId.startsWith("qa-"))policy=policy.forIsolatedQa(seasonId);
        else if(activeApprovedCatalog==null||!policy.baseCatalogHash().equals(activeApprovedCatalog.catalogSha256()))
            throw new IllegalStateException("P4 baseline reward catalog mismatch");
        TreeMap<String,String> next=new TreeMap<>(state);
        int first=Math.max(policy.firstFullTierChapter(),frozenRules.keySet().stream().mapToInt(Integer::intValue).max().orElse(0)+1);
        P4WorldRewardState.activate(next,policy,first,seasonId);
        for(int c=1;c<first;c++)if("COMPLETED".equals(next.get("chapter."+c+".state")))P4WorldRewardState.freezeSettlement(next,c,Set.of());
        P4WorldRewardState.validate(next,seasonId);
        if(!next.equals(state)){store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);}
        p4OrdinaryEligibility=eligibility;return P4WorldRewardState.boundary(state);
    }
    /** Approve an immutable revision for unopened chapters only. Existing opened chapter records stay bound. */
    public synchronized int activateP4WorldRevision(P4WorldRewardPolicy revision){
        Objects.requireNonNull(revision);if(fault().isPresent()||!P4WorldRewardState.active(state))throw new IllegalStateException("P4 revision requires a healthy active base");
        if(actorPolicy==SeasonActorPolicy.qaOnly()&&seasonId.startsWith("qa-"))revision=revision.forIsolatedQa(seasonId);
        else if(activeApprovedCatalog==null||!revision.baseCatalogHash().equals(activeApprovedCatalog.catalogSha256()))throw new IllegalStateException("P4 revision catalog mismatch");
        var next=new TreeMap<>(state);int first=Math.max(Math.max(4,P4WorldRewardState.boundary(state)),frozenRules.keySet().stream().mapToInt(Integer::intValue).max().orElse(0)+1);
        int start=P4WorldRewardState.activateRevision(next,revision,first,seasonId);P4WorldRewardState.validate(next,seasonId);
        if(!next.equals(state)){store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);}return start;
    }
    /** Explicit compatible rollback: only future openings use the original policy. Never rewrites bound chapters. */
    public synchronized boolean p4BaseForFuture(){
        if(fault().isPresent())throw new IllegalStateException("P4 ledger fault");var next=new TreeMap<>(state);
        if(!P4WorldRewardState.useBaseForFuture(next))return false;P4WorldRewardState.validate(next,seasonId);
        store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);return true;
    }
    public synchronized Optional<String> p4ChapterPolicyHash(int ch){return p4PolicyFor(ch).map(P4WorldRewardPolicy::hash);}
    public synchronized Optional<P4WorldRewardPolicy.GearSpec> p4ChapterGear(int ch,String id){return p4PolicyFor(ch).flatMap(p->p.gear(id));}
    public synchronized Optional<String> p4ChapterExtraHonorJson(int ch){return p4PolicyFor(ch).flatMap(p->p.extraHonorJson(ch));}
    public synchronized Optional<String> p4ChapterExtraDecorJson(int ch){return p4PolicyFor(ch).flatMap(p->p.extraDecorJson(ch));}
    private Optional<P4WorldRewardPolicy> p4PolicyFor(int ch){
        if(ch<1||ch>16||!P4WorldRewardState.active(state)||fault().isPresent())return Optional.empty();return Optional.of(P4WorldRewardState.policyForChapter(state,ch));
    }
    public synchronized boolean isP4WorldRewardsActive(){return P4WorldRewardState.active(state);}
    public synchronized boolean isP4FutureChapter(int ch){return P4WorldRewardState.future(state,ch);}
    public synchronized int p4FirstChapter(){return P4WorldRewardState.active(state)?P4WorldRewardState.boundary(state):17;}
    public synchronized String p4PolicyHash(){return P4WorldRewardState.active(state)?P4WorldRewardState.policy(state).hash():"";}
    public synchronized Optional<String> p4ChapterPolicyJson(int ch){
        if(!isP4FutureChapter(ch)||fault().isPresent())return Optional.empty();return Optional.of(P4WorldRewardState.policyForChapter(state,ch).chapterJson(ch));
    }
    public synchronized Optional<P4WorldRewardPolicy.Threshold> p4Thresholds(int ch){
        if(!isP4FutureChapter(ch)||fault().isPresent())return Optional.empty();
        var plan=P4WorldRewardState.plan(state,ch);if(plan!=null)return Optional.of(plan.thresholds());
        var scores=previewChapterContributions(ch).orElse(Map.of());
        int n=(int)scores.values().stream().filter(x->x.score().num().compareTo(x.score().den().multiply(java.math.BigInteger.valueOf(5)))>=0).count();
        return Optional.of(P4WorldRewardState.policyForChapter(state,ch).nominalThresholds(n>0?n:3));
    }
    public synchronized boolean ensureP4Catchup(UUID player){
        if(fault().isPresent()||!actorPolicy.allowsPlayerAction(player,false)||!P4WorldRewardState.active(state))return false;
        var next=new TreeMap<>(state);if(!P4WorldRewardState.addCatchup(next,player))return false;
        store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);return true;
    }
    public synchronized List<P4WorldRewardState.Claim> p4WorldClaims(UUID player){
        if(fault().isPresent())return List.of();return P4WorldRewardState.claims(state,seasonId,player);
    }
    public synchronized List<P4WorldRewardState.Claim> allP4WorldClaims(){
        if(fault().isPresent()||!P4WorldRewardState.active(state))return List.of();
        Set<UUID> ids=new HashSet<>();
        for(int ch=1;ch<=16;ch++){var p=P4WorldRewardState.plan(state,ch);if(p!=null)ids.addAll(p.players().keySet());}
        return ids.stream().flatMap(u->P4WorldRewardState.claims(state,seasonId,u).stream()).toList();
    }
    public synchronized Optional<P4WorldRewardState.Claim> p4WorldClaim(int ch,UUID player,String kind){
        if(fault().isPresent())return Optional.empty();return P4WorldRewardState.claim(state,seasonId,ch,player,kind);
    }
    public synchronized boolean beginP4WorldClaim(int ch,UUID player,String kind,String choice){
        if(fault().isPresent())return false;var next=new TreeMap<>(state);
        if(!P4WorldRewardState.begin(next,seasonId,ch,player,kind,choice))return false;
        var p4=P4WorldRewardState.claim(next,seasonId,ch,player,kind).orElseThrow();
        if(p4.selected().map(P4WorldRewardPolicy.Choice::box).orElse(false)){
            // Reuse the original frozen native box and its single shared pity ledger.
            // Only a selected P4 box may create this one-option legacy child receipt.
            if(!P4WorldRewardState.future(next,ch)||!kind.equals("tier"))return false;
            String id=p4.selected().orElseThrow().legacyId();
            var rules=frozenRules.get(ch);
            var spec=TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8()).orElseThrow();
            var option=spec.optionsForTier(TypedChapterRewardModels.TierQualification.TIER_35).stream().filter(x->x.choiceId().equals(id)&&x.techBox()!=null).findFirst();
            if(option.isEmpty())return false;
            String cp="choice.c"+ch+"."+player+".";
            if(!next.containsKey(cp+"status")){
                next.put(cp+"id",seasonId+":c"+ch+":"+player+":choice");
                next.put(cp+"tier",TypedChapterRewardModels.TierQualification.TIER_35.name());
                next.put(cp+"options",TypedChapterRewardModels.encodeChoiceOptions(List.of(option.get())));
                next.put(cp+"status",ReceiptStatus.AVAILABLE.name());next.put(cp+"locked","-");
                next.put(cp+"matStatus",TypedChapterRewardModels.ChildEffectStatus.NONE.name());
                next.put(cp+"entStatus",TypedChapterRewardModels.ChildEffectStatus.NONE.name());
            }else if(!TypedChapterRewardModels.decodeChoiceOptions(next.get(cp+"options")).keySet().equals(Set.of(id)))return false;
        }
        store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);return true;
    }
    public synchronized boolean cancelUnopenedP4Box(int ch,UUID player){
        var c=p4WorldClaim(ch,player,"tier").orElse(null);
        if(c==null||c.status()!=ReceiptStatus.IN_FLIGHT||!c.selected().map(P4WorldRewardPolicy.Choice::box).orElse(false))return false;
        String cp="choice.c"+ch+"."+player+".";
        if(!ReceiptStatus.AVAILABLE.name().equals(state.get(cp+"status"))||!"-".equals(state.get(cp+"locked")))return false;
        var next=new TreeMap<>(state);next.keySet().removeIf(k->k.startsWith(cp));
        if(!P4WorldRewardState.finish(next,seasonId,ch,player,"tier",false))return false;
        next.put("p4w.c"+ch+"."+player+".tier.locked","-");
        store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);return true;
    }
    public synchronized boolean finishP4WorldClaim(int ch,UUID player,String kind,boolean delivered){
        if(fault().isPresent())return false;var next=new TreeMap<>(state);
        if(!P4WorldRewardState.finish(next,seasonId,ch,player,kind,delivered))return false;
        store.persistBody(CanonicalKV.encode(HEADER,next));installCommittedState(next);return true;
    }

    // ------------------------------------------------------------------
    // Reward Claim State Machine (AVAILABLE -> IN_FLIGHT -> DONE, manual reconcile)
    // ------------------------------------------------------------------

    /** Strict bonus receipt validation: exact fixed 9/18 TPA grant for the recorded tier, non-empty status. */
    private static void validateBonusReceiptGroup(TreeMap<String, String> kv, String prefix,
                                                  Map<Integer, FrozenChapterRules> restored)
            throws DurableCanonicalStore.StoreException {
        ReceiptStatus st = ReceiptStatus.valueOf(requireKey(kv, prefix + ".status"));
        String receiptId = requireKey(kv, prefix + ".id");
        TypedChapterRewardModels.TierQualification tier = TypedChapterRewardModels.TierQualification.valueOf(
                requireKey(kv, prefix + ".tier"));
        int expectedQty = tier == TypedChapterRewardModels.TierQualification.TIER_35
                ? TypedChapterRewardModels.TIER35_ATTACHED_TPA_COUPONS
                : TypedChapterRewardModels.TIER10_ATTACHED_TPA_COUPONS;
        Map<AccountEntitlementLedger.EntitlementKind, Long> ents =
                AccountEntitlementLedger.decodeEntitlements(requireKey(kv, prefix + ".entitlements"));
        if (tier == TypedChapterRewardModels.TierQualification.NONE || !ents.keySet().stream().allMatch(k -> k==AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON || k==AccountEntitlementLedger.EntitlementKind.PUBLIC_ROUTE_COUPON)
                || !ents.containsKey(AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON)
                || ents.get(AccountEntitlementLedger.EntitlementKind.TPA_COOLDOWN_COUPON) != expectedQty) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "bonus receipt entitlements must be exactly TPA_COOLDOWN_COUPON:" + expectedQty + ": " + prefix);
        }
        if (st == ReceiptStatus.EMPTY) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "bonus receipt must not be EMPTY: " + prefix);
        }
        // Cross-check frozen authorization + exact settled score tier + unique expected sourceId.
        String mid = prefix.substring("bonus.c".length());
        int dot = mid.indexOf('.');
        if (dot <= 0) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "malformed bonus receipt key: " + prefix);
        }
        int ch = Integer.parseInt(mid.substring(0, dot));
        UUID player;
        try {
            player = UUID.fromString(mid.substring(dot + 1));
        } catch (RuntimeException ex) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "invalid bonus player UUID: " + prefix, ex);
        }
        FrozenChapterRules rules = restored.get(ch);
        if (rules == null) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "bonus receipt for untracked chapter: " + prefix);
        }
        String expectedId = rules.seasonId() + ":c" + ch + ":" + player + ":bonus";
        if (!expectedId.equals(receiptId)) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "bonus receipt sourceId mismatch: expected " + expectedId + " got " + receiptId);
        }
        String scoreRaw = kv.get("settled.c" + ch + ".score." + player);
        if (scoreRaw == null) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "bonus receipt without settled exact score: " + prefix);
        }
        var score = TypedChapterRewardModels.RationalScore.parse(scoreRaw);
        if (TypedChapterRewardModels.qualifyTier(score.num(), score.den()) != tier) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "bonus tier does not match exact settled score: " + prefix);
        }
        var frozenAttached = rules.contentBinding() == null
                ? TypedChapterRewardModels.FrozenAttachedEntitlements.EMPTY
                : TypedChapterRewardModels.parseAttachedEntitlements(
                        rules.rewardPayloadUtf8());
        if (!frozenAttached.forTier(tier).equals(ents)) {
            throw new DurableCanonicalStore.StoreException(DurableCanonicalStore.Reason.CORRUPT,
                    "bonus receipt not authorized by frozen attached entitlements: " + prefix);
        }
    }

    public synchronized Optional<TypedChapterRewardModels.PersistedBonusReceipt> bonusReceipt(int chapterId, UUID player) {
        Objects.requireNonNull(player, "player");
        String bp = "bonus.c" + chapterId + "." + player + ".";
        String statusRaw = state.get(bp + "status");
        if (statusRaw == null) return Optional.empty();
        return Optional.of(new TypedChapterRewardModels.PersistedBonusReceipt(
                state.get(bp + "id"),
                chapterId,
                player,
                TypedChapterRewardModels.TierQualification.valueOf(state.get(bp + "tier")),
                AccountEntitlementLedger.decodeEntitlements(state.get(bp + "entitlements")),
                ReceiptStatus.valueOf(statusRaw)));
    }

    public synchronized List<TypedChapterRewardModels.PersistedBonusReceipt> allBonusReceipts() {
        List<TypedChapterRewardModels.PersistedBonusReceipt> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("bonus.c") && k.endsWith(".status")) {
                String mid = k.substring("bonus.c".length(), k.length() - ".status".length());
                int dot = mid.indexOf('.');
                if (dot <= 0) continue;
                int ch = Integer.parseInt(mid.substring(0, dot));
                UUID u = UUID.fromString(mid.substring(dot + 1));
                bonusReceipt(ch, u).ifPresent(out::add);
            }
        }
        return List.copyOf(out);
    }

    /** Durable AVAILABLE -> IN_FLIGHT reservation for the contribution-bonus receipt (idempotent per player). */
    public synchronized boolean beginBonusClaim(int chapterId, UUID player) {
        Objects.requireNonNull(player, "player");
        String k = "bonus.c" + chapterId + "." + player + ".status";
        if (!ReceiptStatus.AVAILABLE.name().equals(state.get(k))) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(k, ReceiptStatus.IN_FLIGHT.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return true;
    }

    /**
     * Reconciles an IN_FLIGHT bonus receipt. delivered=true requires the account ledger to have
     * durably recorded the exact grant (readback-verified, zero re-grant); delivered=false reopens
     * to AVAILABLE preserving the pending claim for retry.
     */
    public synchronized boolean reconcileBonusInFlight(
            int chapterId, UUID player, AccountEntitlementLedger accountLedger, boolean delivered) {
        Objects.requireNonNull(player, "player");
        String k = "bonus.c" + chapterId + "." + player + ".status";
        if (!ReceiptStatus.IN_FLIGHT.name().equals(state.get(k))) return false;
        if (!delivered) {
            TreeMap<String, String> next = new TreeMap<>(state);
            next.put(k, ReceiptStatus.AVAILABLE.name());
            store.persistBody(CanonicalKV.encode(HEADER, next));
            state = next;
            return true;
        }
        Optional<TypedChapterRewardModels.PersistedBonusReceipt> rec = bonusReceipt(chapterId, player);
        if (rec.isEmpty() || rec.get().coupons().isEmpty()) return false;
        String grantId = rec.get().receiptId() + ":ent";
        if (!accountLedger.hasAppliedGrant(grantId, player, rec.get().coupons())) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(k, ReceiptStatus.DONE.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        state = next;
        return true;
    }

    public synchronized boolean beginClaim(int chapterId, UUID player) {
        String k = "receipt.c" + chapterId + "." + player + ".status";
        if (!ReceiptStatus.AVAILABLE.name().equals(state.get(k))) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(k, ReceiptStatus.IN_FLIGHT.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized boolean reconcileInFlight(int chapterId, UUID player, boolean delivered) {
        String k = "receipt.c" + chapterId + "." + player + ".status";
        if (!ReceiptStatus.IN_FLIGHT.name().equals(state.get(k))) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(k, delivered ? ReceiptStatus.DONE.name() : ReceiptStatus.AVAILABLE.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized List<String> listInFlight() {
        List<String> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            if (e.getKey().startsWith("receipt.") && e.getKey().endsWith(".status")
                    && ReceiptStatus.IN_FLIGHT.name().equals(e.getValue())) {
                out.add(e.getKey());
            }
        }
        return List.copyOf(out);
    }

    public record PersistedChapterReceipt(int chapterId, UUID player, ReceiptStatus status, Map<String, Integer> items) {}

    /** Read-only snapshot of all persisted chapter settlement receipts in this ledger. */
    public synchronized List<PersistedChapterReceipt> allPersistedReceipts() {
        List<PersistedChapterReceipt> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("receipt.c") && k.endsWith(".status")) {
                String mid = k.substring("receipt.c".length(), k.length() - ".status".length());
                int dot = mid.indexOf('.');
                if (dot <= 0) continue;
                int ch = Integer.parseInt(mid.substring(0, dot));
                UUID player = UUID.fromString(mid.substring(dot + 1));
                ReceiptStatus st = ReceiptStatus.valueOf(e.getValue());
                Map<String, Integer> items = decodeItems(state.get("receipt.c" + ch + "." + player + ".items"));
                out.add(new PersistedChapterReceipt(ch, player, st, items));
            }
        }
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------
    // Typed Chapter Choice & Memento Child Receipt State Machine (P3-C1)
    // ------------------------------------------------------------------

    /**
     * Immutable, read-only real context derived from one frozen chapter's SF choice definition,
     * this player's real settled tier, and the persisted choice receipt/locked option. It carries
     * the complete frozen catalog and approval snapshot, canonical evidence, option ID and the
     * unique existing choice receipt ID. It is NOT a token, grant or cached authority: claim paths
     * must re-derive it immediately before reservation and never accept a caller-supplied context.
     */
    public record SlimefunChoiceContext(
            String receiptId,
            int chapterId,
            UUID player,
            TypedChapterRewardModels.TierQualification tier,
            String choiceId,
            SettlementContext settlement,
            FrozenCatalog catalog,
            FrozenApproval approval,
            SlimefunFrozenChoiceEvidence evidence) {
        public SlimefunChoiceContext {
            if (receiptId == null || receiptId.isBlank()) throw new IllegalArgumentException("receiptId required");
            if (chapterId < 1 || chapterId > 16) throw new IllegalArgumentException("chapterId must be 1..16");
            Objects.requireNonNull(player, "player");
            Objects.requireNonNull(tier, "tier");
            if (tier == TypedChapterRewardModels.TierQualification.NONE) {
                throw new IllegalArgumentException("tier must not be NONE");
            }
            if (choiceId == null || choiceId.isBlank()) throw new IllegalArgumentException("choiceId required");
            Objects.requireNonNull(settlement, "settlement");
            Objects.requireNonNull(catalog, "catalog");
            Objects.requireNonNull(approval, "approval");
            Objects.requireNonNull(evidence, "evidence");
            evidence.requireFrozenContext(catalog, approval, settlement);
            if (!receiptId.equals(evidence.receiptId())
                    || chapterId != evidence.chapterId()
                    || !player.equals(evidence.player())
                    || !choiceId.equals(evidence.choiceId())) {
                throw new IllegalArgumentException("context/evidence binding mismatch");
            }
        }

        /** Existing resolver request built from the evidence lines; carries no extra authority. */
        public GroupRequest groupRequest() {
            return evidence.toGroupRequest();
        }
    }

    /**
     * Pure read-only derivation shared by preview and actual sign-off. Reads only persisted ledger
     * state + the frozen chapter payload; writes nothing and accepts no caller evidence, catalog,
     * approval, quantities or verdict. Returns empty on any mismatch (fail closed).
     */
    synchronized Optional<SlimefunChoiceContext> deriveSlimefunChoiceContext(int chapterId, UUID player, String choiceId) {
        Objects.requireNonNull(player, "player");
        if (choiceId == null || choiceId.isBlank()) return Optional.empty();
        String cp = "choice.c" + chapterId + "." + player + ".";
        if (!ReceiptStatus.AVAILABLE.name().equals(state.get(cp + "status"))) return Optional.empty();
        if (!"COMPLETED".equals(state.get("chapter." + chapterId + ".state"))) return Optional.empty();

        FrozenChapterRules rules = frozenRules.get(chapterId);
        if (rules == null || rules.contentBinding() == null) return Optional.empty();
        String expectedReceiptId = seasonId + ":c" + chapterId + ":" + player + ":choice";
        if (!expectedReceiptId.equals(state.get(cp + "id"))) return Optional.empty();
        String settledRaw = state.get("settled.c" + chapterId + ".score." + player);
        if (settledRaw == null) return Optional.empty();

        TypedChapterRewardModels.TierQualification settledTier;
        TypedChapterRewardModels.TierQualification receiptTier;
        try {
            var score = TypedChapterRewardModels.RationalScore.parse(settledRaw);
            settledTier = TypedChapterRewardModels.qualifyTier(score.num(), score.den());
            receiptTier = TypedChapterRewardModels.TierQualification.valueOf(state.get(cp + "tier"));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
        if (settledTier == TypedChapterRewardModels.TierQualification.NONE || settledTier != receiptTier) {
            return Optional.empty();
        }

        Map<String, Map<String, Integer>> opts;
        try {
            opts = TypedChapterRewardModels.decodeChoiceOptions(state.get(cp + "options"));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
        Map<String, Integer> chosen = opts.get(choiceId);
        if (chosen == null) return Optional.empty();

        String existingLock = state.getOrDefault(cp + "locked", "-");
        if (!"-".equals(existingLock) && !existingLock.equals(choiceId)) return Optional.empty();

        FrozenSlimefunChoice sf;
        SlimefunFrozenChoiceEvidence evidence;
        try {
            var spec = TypedChapterRewardModels.parseFrozenRewardSpec(
                    rules.rewardPayloadUtf8()).orElse(null);
            if (spec == null) return Optional.empty();
            FrozenChoiceOption frozenOption = null;
            for (FrozenChoiceOption option : spec.optionsForTier(receiptTier)) {
                if (option.choiceId().equals(choiceId)) {
                    frozenOption = option;
                    break;
                }
            }
            if (frozenOption == null || frozenOption.slimefunChoice() == null) return Optional.empty();
            if (!frozenOption.rewards().equals(chosen)) return Optional.empty();
            sf = frozenOption.slimefunChoice();
            if (!sf.binding().seasonId().equals(seasonId)
                    || sf.binding().chapterId() != chapterId
                    || !sf.binding().choiceId().equals(choiceId)
                    || !TypedChapterRewardModels.SF_CHOICE_RECEIPT_KIND.equals(sf.binding().receiptKind())) {
                return Optional.empty();
            }
            if (sf.settlement().frozenEra() != rules.era()) return Optional.empty();
            evidence = SlimefunFrozenChoiceEvidence.freezeForPersonalChoice(
                    sf.catalog(), sf.approval(), sf.settlement(), seasonId, chapterId, player,
                    expectedReceiptId, choiceId, sf.lines());
            if (!evidence.matchesFrozenOption(chosen)) return Optional.empty();
            evidence.requireSameExistingChoiceReceipt(seasonId, chapterId, player, expectedReceiptId, choiceId);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }

        String existingSfRaw = state.get(cp + SlimefunFrozenChoiceEvidence.ATTACHED_FIELD);
        if ("-".equals(existingLock)) {
            if (existingSfRaw != null && !existingSfRaw.isEmpty() && !"-".equals(existingSfRaw)) return Optional.empty();
        } else {
            // Reopened locked SF option (NOT_DELIVERED): evidence and single-package state must be unchanged.
            if (!TypedChapterRewardModels.ChildEffectStatus.PENDING.name().equals(state.get(cp + "matStatus"))
                    || !TypedChapterRewardModels.ChildEffectStatus.NONE.name().equals(state.get(cp + "entStatus"))) {
                return Optional.empty();
            }
            try {
                Optional<SlimefunFrozenChoiceEvidence> existing =
                        SlimefunFrozenChoiceEvidence.decodeOptional(existingSfRaw);
                if (existing.isEmpty() || !existing.get().equals(evidence)) return Optional.empty();
            } catch (RuntimeException ex) {
                return Optional.empty();
            }
        }

        try {
            return Optional.of(new SlimefunChoiceContext(
                    expectedReceiptId, chapterId, player, receiptTier, choiceId,
                    sf.settlement(), sf.catalog(), sf.approval(), evidence));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /** Read-only classification used by the SF coordinator so legacy options are never taken over. */
    synchronized boolean isFrozenSlimefunChoiceOption(int chapterId,
                                                      TypedChapterRewardModels.TierQualification tier,
                                                      String choiceId) {
        if (tier == null || tier == TypedChapterRewardModels.TierQualification.NONE
                || choiceId == null || choiceId.isBlank()) return false;
        try {
            FrozenChoiceOption option = frozenChoiceOption(chapterId, tier, choiceId);
            return option != null && option.slimefunChoice() != null;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private FrozenChoiceOption frozenChoiceOption(int chapterId,
                                                  TypedChapterRewardModels.TierQualification tier,
                                                  String choiceId) {
        FrozenChapterRules rules = frozenRules.get(chapterId);
        if (rules == null || rules.contentBinding() == null) return null;
        var spec = TypedChapterRewardModels.parseFrozenRewardSpec(
                rules.rewardPayloadUtf8()).orElse(null);
        if (spec == null) return null;
        for (FrozenChoiceOption option : spec.optionsForTier(tier)) {
            if (option.choiceId().equals(choiceId)) return option;
        }
        return null;
    }

    /** Read-only classification for the tech-box claim route (never takes over legacy/SF options). */
    public synchronized boolean isFrozenTechBoxOption(int chapterId,
                                               TypedChapterRewardModels.TierQualification tier,
                                               String choiceId) {
        if (tier == null || tier == TypedChapterRewardModels.TierQualification.NONE
                || choiceId == null || choiceId.isBlank()) return false;
        try {
            FrozenChoiceOption option = frozenChoiceOption(chapterId, tier, choiceId);
            return option != null && option.techBox() != null;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    synchronized Optional<TechBoxRewardModels.FrozenTechBox> frozenTechBoxOptionSpec(
            int chapterId, TypedChapterRewardModels.TierQualification tier, String choiceId) {
        if (tier == null || tier == TypedChapterRewardModels.TierQualification.NONE
                || choiceId == null || choiceId.isBlank()) return Optional.empty();
        try {
            FrozenChoiceOption option = frozenChoiceOption(chapterId, tier, choiceId);
            if (option == null || option.techBox() == null) return Optional.empty();
            return Optional.of(option.techBox());
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /** Persisted consecutive-component count for one player (0..3); missing key is the legacy default 0. */
    public synchronized int techBoxPity(UUID player) {
        Objects.requireNonNull(player, "player");
        String raw = state.get(TechBoxRewardModels.PITY_KEY_PREFIX + player);
        if (raw == null) return 0;
        if (!raw.matches("0|[1-9][0-9]*")) throw new IllegalStateException("invalid persisted techBox pity");
        int v = Integer.parseInt(raw);
        if (v < 0 || v > TechBoxRewardModels.PITY_THRESHOLD) {
            throw new IllegalStateException("persisted techBox pity out of range");
        }
        return v;
    }

    /** Read-only persisted result for display/replay checks; empty until reservation persists it. */
    public synchronized Optional<TechBoxRewardModels.TechBoxResult> techBoxResult(int chapterId, UUID player) {
        Objects.requireNonNull(player, "player");
        String raw = state.get("choice.c" + chapterId + "." + player + "." + TechBoxRewardModels.FIELD);
        if (raw == null) return Optional.empty();
        try {
            return Optional.of(TechBoxRewardModels.decodeResult(raw));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("invalid persisted techBox result", ex);
        }
    }

    /**
     * Pure read-only derivation of the real tech-box claim context from frozen chapter content +
     * this player's settled receipt/locked choice/persisted result. No caller-supplied spec,
     * result, eligible pool or roll is accepted.
     */
    public synchronized Optional<TechBoxRewardModels.ClaimContext> deriveTechBoxClaimContext(
            int chapterId, UUID player, String choiceId) {
        Objects.requireNonNull(player, "player");
        if (choiceId == null || choiceId.isBlank()) return Optional.empty();
        String cp = "choice.c" + chapterId + "." + player + ".";
        if (!ReceiptStatus.AVAILABLE.name().equals(state.get(cp + "status"))) return Optional.empty();
        if (!"COMPLETED".equals(state.get("chapter." + chapterId + ".state"))) return Optional.empty();
        FrozenChapterRules rules = frozenRules.get(chapterId);
        if (rules == null || rules.contentBinding() == null) return Optional.empty();
        String expectedReceiptId = seasonId + ":c" + chapterId + ":" + player + ":choice";
        if (!expectedReceiptId.equals(state.get(cp + "id"))) return Optional.empty();
        String settledRaw = state.get("settled.c" + chapterId + ".score." + player);
        if (settledRaw == null) return Optional.empty();
        try {
            var score = TypedChapterRewardModels.RationalScore.parse(settledRaw);
            var settledTier = TypedChapterRewardModels.qualifyTier(score.num(), score.den());
            if(P4WorldRewardState.future(state,chapterId)){
                var p4=P4WorldRewardState.claim(state,seasonId,chapterId,player,"tier").orElse(null);
                if(p4==null||p4.playerPlan().tier()<20||!p4.selected().map(x->x.box()&&x.legacyId().equals(choiceId)).orElse(false))return Optional.empty();
                settledTier=TypedChapterRewardModels.TierQualification.TIER_35;
            }
            var receiptTier = TypedChapterRewardModels.TierQualification.valueOf(state.get(cp + "tier"));
            if (settledTier == TypedChapterRewardModels.TierQualification.NONE || settledTier != receiptTier) {
                return Optional.empty();
            }
            Map<String, Map<String, Integer>> opts =
                    TypedChapterRewardModels.decodeChoiceOptions(state.get(cp + "options"));
            Map<String, Integer> chosen = opts.get(choiceId);
            if (chosen == null) return Optional.empty();
            String existingLock = state.getOrDefault(cp + "locked", "-");
            if (!"-".equals(existingLock) && !existingLock.equals(choiceId)) return Optional.empty();
            String sfRaw = state.get(cp + SlimefunFrozenChoiceEvidence.ATTACHED_FIELD);
            if (sfRaw != null && !sfRaw.isEmpty() && !"-".equals(sfRaw)) return Optional.empty();
            TypedChapterRewardModels.ChildEffectStatus mat =
                    TypedChapterRewardModels.ChildEffectStatus.valueOf(state.get(cp + "matStatus"));
            TypedChapterRewardModels.ChildEffectStatus ent =
                    TypedChapterRewardModels.ChildEffectStatus.valueOf(state.get(cp + "entStatus"));
            if (ent != TypedChapterRewardModels.ChildEffectStatus.NONE) return Optional.empty();
            var spec = TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8()).orElse(null);
            if (spec == null) return Optional.empty();
            FrozenChoiceOption option = null;
            for (FrozenChoiceOption o : spec.optionsForTier(receiptTier)) {
                if (o.choiceId().equals(choiceId)) { option = o; break; }
            }
            if (option == null || option.techBox() == null) return Optional.empty();
            if (!option.rewards().equals(chosen)) return Optional.empty();
            TechBoxRewardModels.FrozenTechBox box = option.techBox();
            if (!box.binding().seasonId().equals(seasonId)
                    || box.binding().chapterId() != chapterId
                    || !box.binding().choiceId().equals(choiceId)
                    || !TechBoxRewardModels.RECEIPT_KIND.equals(box.binding().receiptKind())
                    || box.settlement().frozenEra() != rules.era()) {
                return Optional.empty();
            }
            String boxRaw = state.get(cp + TechBoxRewardModels.FIELD);
            if ("-".equals(existingLock)) {
                if (boxRaw != null && !boxRaw.isEmpty() && !"-".equals(boxRaw)) return Optional.empty();
                if (mat != TypedChapterRewardModels.ChildEffectStatus.NONE) return Optional.empty();
                return Optional.of(new TechBoxRewardModels.ClaimContext(
                        expectedReceiptId, chapterId, player, receiptTier, choiceId, box,
                        Optional.empty(), techBoxPity(player)));
            }
            if (boxRaw == null || boxRaw.isEmpty() || "-".equals(boxRaw)) return Optional.empty();
            if (mat != TypedChapterRewardModels.ChildEffectStatus.PENDING) return Optional.empty();
            TechBoxRewardModels.TechBoxResult result = TechBoxRewardModels.decodeResult(boxRaw);
            TechBoxRewardModels.validateResult(box, result, expectedReceiptId, chapterId, player, choiceId);
            return Optional.of(new TechBoxRewardModels.ClaimContext(
                    expectedReceiptId, chapterId, player, receiptTier, choiceId, box,
                    Optional.of(result), techBoxPity(player)));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /**
     * Package-private pure reservation for a frozen tech-box option. Re-derives the real context;
     * fresh claim persists locked+boxResult+pity atomically in one canonical write before any item
     * write. Replay after NOT_DELIVERED accepts only the exact already-persisted result and never
     * changes pity or rerolls.
     */
    synchronized boolean beginTechBoxClaim(int chapterId, UUID player, String choiceId,
                                           TechBoxRewardModels.TechBoxResult freshResult) {
        Objects.requireNonNull(player, "player");
        Optional<TechBoxRewardModels.ClaimContext> derived =
                deriveTechBoxClaimContext(chapterId, player, choiceId);
        if (derived.isEmpty()) return false;
        TechBoxRewardModels.ClaimContext ctx = derived.get();
        String cp = "choice.c" + chapterId + "." + player + ".";
        if (!ctx.receiptId().equals(state.get(cp + "id")) || !ctx.choiceId().equals(choiceId)) return false;

        TreeMap<String, String> next = new TreeMap<>(state);
        if (ctx.lockedResult().isPresent()) {
            TechBoxRewardModels.TechBoxResult locked = ctx.lockedResult().get();
            if (freshResult != null && !freshResult.equals(locked)) return false;
            String raw = state.get(cp + TechBoxRewardModels.FIELD);
            if (raw == null || !raw.equals(TechBoxRewardModels.encodeResult(locked))) return false;
            next.put(cp + "status", ReceiptStatus.IN_FLIGHT.name());
            next.put(cp + "locked", choiceId);
            next.put(cp + "matStatus", TypedChapterRewardModels.ChildEffectStatus.PENDING.name());
            next.put(cp + "entStatus", TypedChapterRewardModels.ChildEffectStatus.NONE.name());
        } else {
            if (freshResult == null) return false;
            TechBoxRewardModels.validateResult(ctx.spec(), freshResult, ctx.receiptId(),
                    chapterId, player, choiceId);
            if (freshResult.pityBefore() != ctx.currentPity()) return false;
            next.put(cp + "status", ReceiptStatus.IN_FLIGHT.name());
            next.put(cp + "locked", choiceId);
            next.put(cp + "matStatus", TypedChapterRewardModels.ChildEffectStatus.PENDING.name());
            next.put(cp + "entStatus", TypedChapterRewardModels.ChildEffectStatus.NONE.name());
            next.put(cp + TechBoxRewardModels.FIELD, TechBoxRewardModels.encodeResult(freshResult));
            next.put(TechBoxRewardModels.PITY_KEY_PREFIX + player, Integer.toString(freshResult.pityAfter()));
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    /** Explicit audited IN_FLIGHT reconciliation for tech-box receipts; preserves lock/result/pity. */
    synchronized boolean reconcileTechBoxInFlight(int chapterId, UUID player, boolean delivered) {
        Objects.requireNonNull(player, "player");
        String cp = "choice.c" + chapterId + "." + player + ".";
        if (!ReceiptStatus.IN_FLIGHT.name().equals(state.get(cp + "status"))) return false;
        String locked = state.get(cp + "locked");
        String boxRaw = state.get(cp + TechBoxRewardModels.FIELD);
        if (locked == null || "-".equals(locked) || boxRaw == null) return false;
        try {
            TechBoxRewardModels.decodeResult(boxRaw);
        } catch (RuntimeException ex) {
            return false;
        }
        if (!TypedChapterRewardModels.ChildEffectStatus.PENDING.name().equals(state.get(cp + "matStatus"))
                || !TypedChapterRewardModels.ChildEffectStatus.NONE.name().equals(state.get(cp + "entStatus"))) {
            return false;
        }
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(cp + "status", delivered ? ReceiptStatus.DONE.name() : ReceiptStatus.AVAILABLE.name());
        next.put(cp + "matStatus", delivered
                ? TypedChapterRewardModels.ChildEffectStatus.DONE.name()
                : TypedChapterRewardModels.ChildEffectStatus.PENDING.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized boolean beginChoiceClaim(int chapterId, UUID player, String choiceId) {
        Objects.requireNonNull(player, "player");
        if (choiceId == null || choiceId.isBlank()) return false;
        String cp = "choice.c" + chapterId + "." + player + ".";
        if (!ReceiptStatus.AVAILABLE.name().equals(state.get(cp + "status"))) return false;

        // Legacy vanilla/entitlement-only path must fail closed for SF receipts/options.
        String existingSf = state.get(cp + SlimefunFrozenChoiceEvidence.ATTACHED_FIELD);
        if (existingSf != null && !existingSf.isEmpty() && !"-".equals(existingSf)) return false;

        Map<String, Map<String, Integer>> opts = TypedChapterRewardModels.decodeChoiceOptions(state.get(cp + "options"));
        Map<String, Integer> chosen = opts.get(choiceId);
        if (chosen == null) return false;
        try {
            TypedChapterRewardModels.TierQualification tier =
                    TypedChapterRewardModels.TierQualification.valueOf(state.get(cp + "tier"));
            FrozenChoiceOption frozenOption = frozenChoiceOption(chapterId, tier, choiceId);
            if (frozenOption != null && (frozenOption.slimefunChoice() != null || frozenOption.techBox() != null)) return false;
        } catch (RuntimeException ex) {
            return false;
        }

        String existingLock = state.getOrDefault(cp + "locked", "-");
        if (!"-".equals(existingLock) && !existingLock.equals(choiceId)) {
            return false;
        }

        TypedChapterRewardModels.ClassifiedRewardPayload classified = TypedChapterRewardModels.classifyRewardMap(chosen);
        if (classified.hasUnresolvedStubs()) {
            return false;
        }
        if (!classified.hasVanillaMaterials() && !classified.hasAccountEntitlements()) {
            return false;
        }

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(cp + "status", ReceiptStatus.IN_FLIGHT.name());
        next.put(cp + "locked", choiceId);
        if (classified.hasVanillaMaterials()
                && !TypedChapterRewardModels.ChildEffectStatus.DONE.name().equals(next.get(cp + "matStatus"))) {
            next.put(cp + "matStatus", TypedChapterRewardModels.ChildEffectStatus.PENDING.name());
        }
        if (classified.hasAccountEntitlements()
                && !TypedChapterRewardModels.ChildEffectStatus.DONE.name().equals(next.get(cp + "entStatus"))) {
            next.put(cp + "entStatus", TypedChapterRewardModels.ChildEffectStatus.PENDING.name());
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    /**
     * Package-private pure reservation for a frozen SF personal-choice option. Evidence is derived
     * ONLY from the frozen chapter content + this player's real settled receipt + locked option;
     * no caller-supplied evidence/catalog/approval is accepted. Writes status/locked/matStatus/
     * entStatus/sfEvidence atomically in one canonical persist. No delivery/grant happens here.
     */
    synchronized boolean beginSlimefunChoiceClaim(int chapterId, UUID player, String choiceId) {
        Objects.requireNonNull(player, "player");
        // Re-derive the exact real context immediately before atomic reservation; no caller-supplied
        // evidence, quantities, catalog or approval is accepted here.
        Optional<SlimefunChoiceContext> derived = deriveSlimefunChoiceContext(chapterId, player, choiceId);
        if (derived.isEmpty()) return false;
        SlimefunChoiceContext ctx = derived.get();
        String cp = "choice.c" + chapterId + "." + player + ".";
        // State cannot change between derivation and persist inside this synchronized ledger lock.
        if (!ctx.evidence().receiptId().equals(state.get(cp + "id"))
                || !ctx.choiceId().equals(choiceId)) return false;

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(cp + "status", ReceiptStatus.IN_FLIGHT.name());
        next.put(cp + "locked", choiceId);
        next.put(cp + "matStatus", TypedChapterRewardModels.ChildEffectStatus.PENDING.name());
        next.put(cp + "entStatus", TypedChapterRewardModels.ChildEffectStatus.NONE.name());
        next.put(cp + SlimefunFrozenChoiceEvidence.ATTACHED_FIELD, ctx.evidence().encode());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized boolean markChoiceChildEffectDone(int chapterId, UUID player, boolean isMaterialChild) {
        Objects.requireNonNull(player, "player");
        String cp = "choice.c" + chapterId + "." + player + ".";
        if (!ReceiptStatus.IN_FLIGHT.name().equals(state.get(cp + "status"))) return false;

        String childKey = cp + (isMaterialChild ? "matStatus" : "entStatus");
        if (!TypedChapterRewardModels.ChildEffectStatus.PENDING.name().equals(state.get(childKey))) {
            return false;
        }

        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(childKey, TypedChapterRewardModels.ChildEffectStatus.DONE.name());
        boolean matPending = TypedChapterRewardModels.ChildEffectStatus.PENDING.name().equals(next.get(cp + "matStatus"));
        boolean entPending = TypedChapterRewardModels.ChildEffectStatus.PENDING.name().equals(next.get(cp + "entStatus"));
        if (!matPending && !entPending) {
            next.put(cp + "status", ReceiptStatus.DONE.name());
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized boolean reconcileChoiceInFlight(int chapterId, UUID player, boolean forceCompleteAll) {
        Objects.requireNonNull(player, "player");
        String cp = "choice.c" + chapterId + "." + player + ".";
        if (!ReceiptStatus.IN_FLIGHT.name().equals(state.get(cp + "status"))) return false;

        TreeMap<String, String> next = new TreeMap<>(state);
        if (forceCompleteAll) {
            if (TypedChapterRewardModels.ChildEffectStatus.PENDING.name().equals(next.get(cp + "matStatus"))) {
                next.put(cp + "matStatus", TypedChapterRewardModels.ChildEffectStatus.DONE.name());
            }
            if (TypedChapterRewardModels.ChildEffectStatus.PENDING.name().equals(next.get(cp + "entStatus"))) {
                next.put(cp + "entStatus", TypedChapterRewardModels.ChildEffectStatus.DONE.name());
            }
            next.put(cp + "status", ReceiptStatus.DONE.name());
        } else {
            next.put(cp + "status", ReceiptStatus.AVAILABLE.name());
        }
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized Optional<TypedChapterRewardModels.PersistedChoiceReceipt> choiceReceipt(int chapterId, UUID player) {
        Objects.requireNonNull(player, "player");
        String cp = "choice.c" + chapterId + "." + player + ".";
        String statusRaw = state.get(cp + "status");
        if (statusRaw == null) return Optional.empty();
        String lockedRaw = state.getOrDefault(cp + "locked", "-");
        Optional<SlimefunFrozenChoiceEvidence> sfEvidence;
        try {
            sfEvidence = SlimefunFrozenChoiceEvidence.decodeOptional(
                    state.get(cp + SlimefunFrozenChoiceEvidence.ATTACHED_FIELD));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("invalid persisted sfEvidence for " + cp, ex);
        }
        return Optional.of(new TypedChapterRewardModels.PersistedChoiceReceipt(
                state.get(cp + "id"),
                chapterId,
                player,
                TypedChapterRewardModels.TierQualification.valueOf(state.get(cp + "tier")),
                ReceiptStatus.valueOf(statusRaw),
                "-".equals(lockedRaw) ? null : lockedRaw,
                TypedChapterRewardModels.decodeChoiceOptions(state.get(cp + "options")),
                TypedChapterRewardModels.ChildEffectStatus.valueOf(state.get(cp + "matStatus")),
                TypedChapterRewardModels.ChildEffectStatus.valueOf(state.get(cp + "entStatus")),
                sfEvidence));
    }

    public synchronized List<TypedChapterRewardModels.PersistedChoiceReceipt> allChoiceReceipts() {
        List<TypedChapterRewardModels.PersistedChoiceReceipt> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("choice.c") && k.endsWith(".status")) {
                String mid = k.substring("choice.c".length(), k.length() - ".status".length());
                int dot = mid.indexOf('.');
                if (dot <= 0) continue;
                int ch = Integer.parseInt(mid.substring(0, dot));
                UUID u = UUID.fromString(mid.substring(dot + 1));
                choiceReceipt(ch, u).ifPresent(out::add);
            }
        }
        return List.copyOf(out);
    }

    /**
     * Internal bridge for an already verified, newly completed personal activity receipt.
     * Does not modify contributions, settlements, tiers, world rewards, land, rankings or era honors.
     * Each distinct activity proof may restore at most one previously missed ordinary memento.
     */
    /** Reuse immutable ROOT-approved box pools by hash; no fabricated chapter-choice receipt. */
    public synchronized Optional<TechBoxRewardModels.FrozenTechBox> approvedLoopBoxSpec(int era,String expectedSha){
        if(era<0||era>3||fault().isPresent()||activeApprovedCatalog==null)return Optional.empty();
        List<TechBoxRewardModels.FrozenTechBox> specs=new ArrayList<>();
        for(int ch=1;ch<=16;ch++){
            var spec=TypedChapterRewardModels.parseFrozenRewardSpec(activeApprovedCatalog.chapter(ch).canonicalOverlayJson()).orElse(null);
            if(spec==null)continue;
            for(var tier:List.of(TypedChapterRewardModels.TierQualification.TIER_10,TypedChapterRewardModels.TierQualification.TIER_35))
                for(var option:spec.optionsForTier(tier))if(option.techBox()!=null)specs.add(option.techBox());
        }
        if(expectedSha!=null&&!expectedSha.isBlank())return specs.stream().filter(s->s.specSha256().equals(expectedSha)).findFirst();
        // Closest not-greater era; if Era I has no catalog yet, use first approved pool,
        // filtering every SF candidate against the actual receipt era and researched profile.
        return specs.stream().sorted(Comparator.<TechBoxRewardModels.FrozenTechBox>comparingInt(s->s.settlement().frozenEra()<=era?era-s.settlement().frozenEra():10+s.settlement().frozenEra()-era)).findFirst();
    }
    public synchronized int restoreMissedMementoFromActivity(UUID player, String sourceHash) {
        Objects.requireNonNull(player,"player");
        if(sourceHash==null||!sourceHash.matches("[0-9a-f]{32}")||isGameplayBlocked()||!actorPolicy.allowsSharedContributionIdentity(player))return 0;
        String used="catchup.used."+player+"."+sourceHash;
        if(state.containsKey(used))return 0;
        for(int ch=1;ch<=16;ch++){
            if(!isChapterCompleted(ch))continue;
            String prefix="memento.c"+ch+"."+player+".";
            if(state.containsKey(prefix+"status"))continue;
            FrozenChapterRules rules=frozenRules.get(ch);
            if(rules==null||rules.contentBinding()==null)continue;
            var spec=TypedChapterRewardModels.parseFrozenRewardSpec(rules.rewardPayloadUtf8()).orElse(null);
            if(spec==null||spec.guaranteedMementoId()==null||spec.guaranteedMementoId().isBlank())continue;
            TreeMap<String,String> next=new TreeMap<>(state);
            next.put(prefix+"id",rules.seasonId()+":c"+ch+":"+player+":memento");
            next.put(prefix+"mementoId",spec.guaranteedMementoId());
            next.put(prefix+"labelB64",TypedChapterRewardModels.encodeLabelB64(spec.guaranteedMementoLabel()));
            next.put(prefix+"status",ReceiptStatus.AVAILABLE.name());
            next.put(prefix+"catchupSource",sourceHash);
            next.put(used,Integer.toString(ch));
            store.persistBody(CanonicalKV.encode(HEADER,next));
            installCommittedState(next);
            return ch;
        }
        return 0;
    }

    public synchronized boolean beginMementoClaim(int chapterId, UUID player) {
        Objects.requireNonNull(player, "player");
        String k = "memento.c" + chapterId + "." + player + ".status";
        if (!ReceiptStatus.AVAILABLE.name().equals(state.get(k))) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(k, ReceiptStatus.IN_FLIGHT.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized boolean reconcileMementoInFlight(int chapterId, UUID player, boolean delivered) {
        Objects.requireNonNull(player, "player");
        String k = "memento.c" + chapterId + "." + player + ".status";
        if (!ReceiptStatus.IN_FLIGHT.name().equals(state.get(k))) return false;
        TreeMap<String, String> next = new TreeMap<>(state);
        next.put(k, delivered ? ReceiptStatus.DONE.name() : ReceiptStatus.AVAILABLE.name());
        store.persistBody(CanonicalKV.encode(HEADER, next));
        installCommittedState(next);
        return true;
    }

    public synchronized Optional<TypedChapterRewardModels.PersistedMementoReceipt> mementoReceipt(int chapterId, UUID player) {
        Objects.requireNonNull(player, "player");
        String mp = "memento.c" + chapterId + "." + player + ".";
        String statusRaw = state.get(mp + "status");
        if (statusRaw == null) return Optional.empty();
        return Optional.of(new TypedChapterRewardModels.PersistedMementoReceipt(
                state.get(mp + "id"),
                chapterId,
                player,
                state.get(mp + "mementoId"),
                TypedChapterRewardModels.decodeLabelB64(state.get(mp + "labelB64")),
                ReceiptStatus.valueOf(statusRaw)));
    }

    public synchronized List<TypedChapterRewardModels.PersistedMementoReceipt> allMementoReceipts() {
        List<TypedChapterRewardModels.PersistedMementoReceipt> out = new ArrayList<>();
        for (var e : state.entrySet()) {
            String k = e.getKey();
            if (k.startsWith("memento.c") && k.endsWith(".status")) {
                String mid = k.substring("memento.c".length(), k.length() - ".status".length());
                int dot = mid.indexOf('.');
                if (dot <= 0) continue;
                int ch = Integer.parseInt(mid.substring(0, dot));
                UUID u = UUID.fromString(mid.substring(dot + 1));
                mementoReceipt(ch, u).ifPresent(out::add);
            }
        }
        return List.copyOf(out);
    }

    public synchronized Map<UUID, TypedChapterRewardModels.RationalScore> settledScoresForChapter(int chapterId) {
        Map<UUID, TypedChapterRewardModels.RationalScore> out = new LinkedHashMap<>();
        String prefix = "settled.c" + chapterId + ".score.";
        for (var e : state.entrySet()) {
            if (e.getKey().startsWith(prefix)) {
                UUID u = UUID.fromString(e.getKey().substring(prefix.length()));
                out.put(u, TypedChapterRewardModels.RationalScore.parse(e.getValue()));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    @Override public void close() { store.close(); }
}
