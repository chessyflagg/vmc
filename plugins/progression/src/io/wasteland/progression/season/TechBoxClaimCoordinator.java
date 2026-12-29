package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonLedger.SlimefunChoiceContext;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PackageResult;
import io.wasteland.progression.season.SlimefunChoiceDeliveryCoordinator.PreparedPlan;
import io.wasteland.progression.season.TechBoxRewardModels.BoxItem;
import io.wasteland.progression.season.TechBoxRewardModels.BoxLine;
import io.wasteland.progression.season.TechBoxRewardModels.Category;
import io.wasteland.progression.season.TechBoxRewardModels.ClaimContext;
import io.wasteland.progression.season.TechBoxRewardModels.DeliveryContext;
import io.wasteland.progression.season.TechBoxRewardModels.FrozenTechBox;
import io.wasteland.progression.season.TechBoxRewardModels.TechBoxResult;
import io.wasteland.progression.season.TypedChapterRewardModels.ChildEffectStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedChoiceReceipt;
import io.wasteland.progression.season.TypedChapterRewardModels.TierQualification;
import io.wasteland.progression.season.TypedRewardCoordinator.MaterialReconcileVerdict;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Pure-Java transaction coordinator for one frozen technology loot-box choice.
 *
 * <p>It reuses ONLY the existing {@code choice.c<ch>.<uuid>} receipt and {@code sc-c<ch>} claim
 * route. There is no second ledger/receipt/database and no public grant API. The frozen box spec
 * binds real safe candidates + quantities; live eligibility uses the injected server gateway
 * (slimefun research/approval/era + real material validation) on the Bukkit main thread. The
 * server-side roll is drawn once, persisted with the result and pity state before any item write,
 * and is never recomputed on retry/restart/manual NOT_DELIVERED replay.</p>
 */
public final class TechBoxClaimCoordinator {

    public enum ClaimCode {
        COMPLETED,
        NOT_FOUND,
        NOT_AVAILABLE,
        INVALID_OR_LOCKED_CHOICE,
        NOT_TECH_BOX_OPTION,
        PREFLIGHT_FAILED,
        LEDGER_CHANGED,
        LEDGER_FAULT,
        BEGIN_FAILED,
        IN_FLIGHT_READBACK_MISMATCH,
        NOT_WRITTEN_IN_FLIGHT,
        UNCERTAIN_IN_FLIGHT,
        CONFIRM_FAILED_IN_FLIGHT,
        REENTERED,
        INTERNAL_ERROR,
        NOT_IN_FLIGHT,
        RECONCILED_AVAILABLE,
        RECONCILED_DONE,
        UNKNOWN_KEPT_IN_FLIGHT
    }

    public record ClaimOutcome(
            ClaimCode code,
            String receiptId,
            String choiceId,
            TechBoxResult result,
            String detail) {
        public ClaimOutcome {
            receiptId = receiptId == null ? "" : receiptId;
            choiceId = choiceId == null ? "" : choiceId;
            detail = detail == null ? "" : detail;
        }
    }

    /** Server-only roll source; must return 0 <= roll < bound. Never derived from client input/UUID alone. */
    public interface RollSource {
        long nextRoll(long bound);
    }

    /** Read-only live eligibility probe result; eligible list may be empty -> deterministic fallback. */
    public record Eligibility(boolean ok, List<BoxItem> eligible, String detail) {
        public Eligibility {
            eligible = eligible == null ? List.of() : List.copyOf(eligible);
            detail = detail == null ? "" : detail;
        }
        public static Eligibility failure(String detail) { return new Eligibility(false, List.of(), detail); }
        public static Eligibility of(List<BoxItem> items) { return new Eligibility(true, items, "ok"); }
    }

    /** Read-only preflight result for the chosen result. Carries a single-use temporary plan. */
    public record Preparation(boolean prepared, PreparedPlan plan, DeliveryContext context, String detail) {
        public Preparation {
            detail = detail == null ? "" : detail;
        }
        public static Preparation notPrepared(String detail) {
            return new Preparation(false, null, null, detail);
        }
    }

    /** Native gateway contract implemented on Bukkit main thread; pure tests use a fake. */
    public interface BoxGateway {
        /** Live personal research/era/registry probe for every frozen SF candidate (read-only). */
        Eligibility probeEligibility(ClaimContext context);

        /** Read-only delivery preflight (research recheck, clone/staging, inventory capacity). */
        Preparation prepare(DeliveryContext context);

        /** Single-use atomic write+saveData+readback for the exact prepared result. */
        PackageResult commitOnce(PreparedPlan plan, DeliveryContext reservedContext);
    }

    /** Read-only player UI preview: selected box, pity progress and fallback contents. */
    public record Preview(
            String boxId,
            String choiceId,
            TierQualification tier,
            int pityThreshold,
            int currentPity,
            Map<Category, List<BoxItem>> categories,
            Map<String, Integer> fallbackVanilla,
            Optional<TechBoxResult> lockedResult) {
        public Preview {
            lockedResult = lockedResult == null ? Optional.empty() : lockedResult;
        }
    }

    private final SeasonLedger seasonLedger;
    private final Set<String> inProgressKeys = new HashSet<>();

    public TechBoxClaimCoordinator(SeasonLedger seasonLedger) {
        this.seasonLedger = Objects.requireNonNull(seasonLedger, "seasonLedger");
    }

    /** Read-only preview derived from the real ledger/frozen chapter; writes nothing. */
    public synchronized Optional<Preview> previewBox(int chapterId, UUID player, String choiceId) {
        Objects.requireNonNull(player, "player");
        if (seasonLedger.fault().isPresent()) return Optional.empty();
        try {
            Optional<PersistedChoiceReceipt> recOpt = seasonLedger.choiceReceipt(chapterId, player);
            if (recOpt.isEmpty()) return Optional.empty();
            PersistedChoiceReceipt rec = recOpt.get();
            String effective = (choiceId != null && !choiceId.isBlank()) ? choiceId : rec.lockedChoiceId();
            if (effective == null || !rec.options().containsKey(effective)) return Optional.empty();
            if (rec.lockedChoiceId() != null && !rec.lockedChoiceId().equals(effective)) return Optional.empty();
            Optional<FrozenTechBox> specOpt = seasonLedger.frozenTechBoxOptionSpec(chapterId, rec.tier(), effective);
            if (specOpt.isEmpty()) return Optional.empty();
            FrozenTechBox spec = specOpt.get();
            Optional<TechBoxResult> locked = Optional.empty();
            if (rec.lockedChoiceId() != null && rec.lockedChoiceId().equals(effective)) {
                locked = seasonLedger.techBoxResult(chapterId, player);
            }
            return Optional.of(new Preview(spec.binding().boxId(), effective, rec.tier(),
                    TechBoxRewardModels.PITY_THRESHOLD, seasonLedger.techBoxPity(player),
                    spec.categories(), spec.fallbackVanilla(), locked));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /**
     * Actual box claim/open. Accepts only chapter/player/choice + native gateway + server roll
     * source; no caller spec/result/pool/roll/snapshot is accepted. Serialized and re-entry guarded.
     */
    public synchronized ClaimOutcome claimTechBox(
            int chapterId, UUID player, String choiceId, BoxGateway gateway, RollSource rollSource) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(gateway, "gateway");
        Objects.requireNonNull(rollSource, "rollSource");
        String guardKey = "box:" + chapterId + ":" + player;
        if (!inProgressKeys.add(guardKey)) {
            return new ClaimOutcome(ClaimCode.REENTERED, "", choiceId, null,
                    "same techBox receipt already in progress; re-entry refused before gateway");
        }
        try {
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, "", choiceId, null,
                        "SeasonLedger sticky fault active; no gateway call");
            }
            Optional<PersistedChoiceReceipt> recOpt;
            try {
                recOpt = seasonLedger.choiceReceipt(chapterId, player);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, "", choiceId, null,
                        "choice receipt read failed: " + ex.getClass().getSimpleName());
            }
            if (recOpt.isEmpty()) {
                return new ClaimOutcome(ClaimCode.NOT_FOUND, "", choiceId, null,
                        "no choice receipt for this player/chapter");
            }
            PersistedChoiceReceipt rec = recOpt.get();
            if (rec.status() != ReceiptStatus.AVAILABLE) {
                return new ClaimOutcome(ClaimCode.NOT_AVAILABLE, rec.receiptId(), choiceId, null,
                        "status=" + rec.status() + "; no reroll/no delivery");
            }
            String effectiveChoice = (choiceId != null && !choiceId.isBlank()) ? choiceId : rec.lockedChoiceId();
            if (effectiveChoice == null || !rec.options().containsKey(effectiveChoice)) {
                return new ClaimOutcome(ClaimCode.INVALID_OR_LOCKED_CHOICE, rec.receiptId(), effectiveChoice, null,
                        "invalid choiceId for this receipt");
            }
            if (rec.lockedChoiceId() != null && !rec.lockedChoiceId().equals(effectiveChoice)) {
                return new ClaimOutcome(ClaimCode.INVALID_OR_LOCKED_CHOICE, rec.receiptId(), effectiveChoice, null,
                        "choice permanently locked to " + rec.lockedChoiceId());
            }
            if (!seasonLedger.isFrozenTechBoxOption(chapterId, rec.tier(), effectiveChoice)) {
                return new ClaimOutcome(ClaimCode.NOT_TECH_BOX_OPTION, rec.receiptId(), effectiveChoice, null,
                        "option is not a frozen techBox option; legacy/SF paths unchanged");
            }
            Optional<ClaimContext> ctxOpt;
            try {
                ctxOpt = seasonLedger.deriveTechBoxClaimContext(chapterId, player, effectiveChoice);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.INVALID_OR_LOCKED_CHOICE, rec.receiptId(), effectiveChoice, null,
                        "techBox context derivation threw " + ex.getClass().getSimpleName());
            }
            if (ctxOpt.isEmpty()) {
                return new ClaimOutcome(ClaimCode.INVALID_OR_LOCKED_CHOICE, rec.receiptId(), effectiveChoice, null,
                        "real ledger/frozen techBox context derivation returned empty");
            }
            ClaimContext ctx = ctxOpt.get();
            if (!ctx.receiptId().equals(rec.receiptId())) {
                return new ClaimOutcome(ClaimCode.LEDGER_CHANGED, rec.receiptId(), effectiveChoice, null,
                        "receipt id mismatch with derived context");
            }

            TechBoxResult outcome;
            if (ctx.lockedResult().isPresent()) {
                // Explicit NOT_DELIVERED replay: exact persisted result, zero new roll/eligibility draw.
                outcome = ctx.lockedResult().get();
            } else {
                Eligibility eligible;
                try {
                    eligible = gateway.probeEligibility(ctx);
                } catch (RuntimeException ex) {
                    return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, null,
                            "eligibility probe threw " + ex.getClass().getSimpleName() + "; no reservation");
                }
                if (eligible == null || !eligible.ok()) {
                    String detail = eligible == null ? "null eligibility" : eligible.detail();
                    return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, null,
                            "live eligibility probe failed; no reservation"
                                    + (detail.isBlank() ? "" : ": " + detail));
                }
                List<BoxItem> pool;
                try {
                    pool = TechBoxRewardModels.sortPool(eligible.eligible());
                    for (BoxItem item : pool) {
                        if (!ctx.spec().items(item.category()).contains(item)) {
                            return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, null,
                                    "eligibility returned candidate outside frozen box spec: " + item.token());
                        }
                    }
                } catch (RuntimeException ex) {
                    return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, null,
                            "invalid eligibility pool: " + ex.getMessage());
                }
                int bound;
                long roll = 0;
                try {
                    bound = TechBoxRewardModels.selectionBound(pool, ctx.currentPity());
                    if (bound > 0) {
                        roll = rollSource.nextRoll(bound);
                        if (roll < 0 || roll >= bound) {
                            return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, null,
                                    "server roll out of bounds " + roll + "/" + bound + "; no reservation");
                        }
                    }
                    outcome = TechBoxRewardModels.rollResult(ctx, pool, roll);
                    TechBoxRewardModels.validateResult(ctx.spec(), outcome, ctx.receiptId(),
                            chapterId, player, effectiveChoice);
                } catch (RuntimeException ex) {
                    return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, null,
                            "deterministic techBox selection failed: " + ex.getMessage() + "; no reservation");
                }
            }

            DeliveryContext deliveryContext;
            try {
                deliveryContext = ctx.withResult(outcome);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, outcome,
                        "rolled result failed frozen spec validation: " + ex.getMessage());
            }

            // 1) Read-only delivery preflight (live research/template/clone/staging/inventory space).
            Preparation preparation;
            try {
                preparation = gateway.prepare(deliveryContext);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, outcome,
                        "gateway prepare threw " + ex.getClass().getSimpleName() + "; no reservation");
            }
            if (preparation == null || !preparation.prepared() || preparation.plan() == null
                    || preparation.context() == null || !sameDeliveryContext(preparation.context(), deliveryContext)) {
                String detail = preparation == null ? "null preparation" : preparation.detail();
                return new ClaimOutcome(ClaimCode.PREFLIGHT_FAILED, ctx.receiptId(), effectiveChoice, outcome,
                        "gateway prepare did not confirm exact delivery context; no reservation"
                                + (detail.isBlank() ? "" : ": " + detail));
            }
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, ctx.receiptId(), effectiveChoice, outcome,
                        "SeasonLedger sticky fault after preflight; no reservation/commit");
            }

            // 2) Real ledger must still be the same AVAILABLE receipt/context before reservation.
            Optional<ClaimContext> recheckOpt;
            Optional<PersistedChoiceReceipt> liveRecOpt;
            try {
                recheckOpt = seasonLedger.deriveTechBoxClaimContext(chapterId, player, effectiveChoice);
                liveRecOpt = seasonLedger.choiceReceipt(chapterId, player);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.LEDGER_CHANGED, ctx.receiptId(), effectiveChoice, outcome,
                        "post-preflight ledger recheck threw; no reservation");
            }
            if (recheckOpt.isEmpty() || liveRecOpt.isEmpty() || !recheckOpt.get().equals(ctx)) {
                return new ClaimOutcome(ClaimCode.LEDGER_CHANGED, ctx.receiptId(), effectiveChoice, outcome,
                        "ledger/frozen context changed after preflight; no reservation/commit");
            }
            PersistedChoiceReceipt liveRec = liveRecOpt.get();
            if (liveRec.status() != ReceiptStatus.AVAILABLE
                    || !ctx.receiptId().equals(liveRec.receiptId())
                    || (liveRec.lockedChoiceId() != null && !liveRec.lockedChoiceId().equals(effectiveChoice))) {
                return new ClaimOutcome(ClaimCode.LEDGER_CHANGED, liveRec.receiptId(), effectiveChoice, outcome,
                        "real ledger receipt changed after preflight; no reservation/commit");
            }
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, liveRec.receiptId(), effectiveChoice, outcome,
                        "SeasonLedger sticky fault before reservation; no commit");
            }

            // 3) Atomic reservation writes lock + boxResult + pity before any item write.
            boolean began;
            try {
                began = seasonLedger.beginTechBoxClaim(chapterId, player, effectiveChoice, outcome);
            } catch (RuntimeException ex) {
                ClaimCode code = seasonLedger.fault().isPresent() ? ClaimCode.LEDGER_FAULT : ClaimCode.BEGIN_FAILED;
                return new ClaimOutcome(code, liveRec.receiptId(), effectiveChoice, outcome,
                        "beginTechBoxClaim threw " + ex.getClass().getSimpleName() + "; no item write");
            }
            if (!began) {
                return new ClaimOutcome(ClaimCode.BEGIN_FAILED, liveRec.receiptId(), effectiveChoice, outcome,
                        "beginTechBoxClaim returned false; no item write");
            }

            // 4) Strict readback: IN_FLIGHT + locked + PENDING/NONE + exact persisted result, fault-free.
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, ctx.receiptId(), effectiveChoice, outcome,
                        "sticky fault immediately after reservation; no commit; receipt left IN_FLIGHT");
            }
            Optional<PersistedChoiceReceipt> inFlightOpt;
            Optional<TechBoxResult> inFlightResult;
            try {
                inFlightOpt = seasonLedger.choiceReceipt(chapterId, player);
                inFlightResult = seasonLedger.techBoxResult(chapterId, player);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.IN_FLIGHT_READBACK_MISMATCH, ctx.receiptId(), effectiveChoice,
                        outcome, "IN_FLIGHT readback threw; no commit; manual reconciliation required");
            }
            if (inFlightOpt.isEmpty() || inFlightResult.isEmpty()) {
                return new ClaimOutcome(ClaimCode.IN_FLIGHT_READBACK_MISMATCH, ctx.receiptId(), effectiveChoice,
                        outcome, "IN_FLIGHT/result readback empty; no commit; manual reconciliation required");
            }
            PersistedChoiceReceipt inFlight = inFlightOpt.get();
            boolean exactInFlight = inFlight.status() == ReceiptStatus.IN_FLIGHT
                    && effectiveChoice.equals(inFlight.lockedChoiceId())
                    && inFlight.materialEffectStatus() == ChildEffectStatus.PENDING
                    && inFlight.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && ctx.receiptId().equals(inFlight.receiptId())
                    && outcome.equals(inFlightResult.get())
                    && TechBoxRewardModels.encodeResult(outcome).equals(TechBoxRewardModels.encodeResult(inFlightResult.get()));
            if (!exactInFlight) {
                return new ClaimOutcome(ClaimCode.IN_FLIGHT_READBACK_MISMATCH, ctx.receiptId(), effectiveChoice,
                        outcome, "reservation readback mismatch; no commit; manual reconciliation required");
            }

            // 5) Same temporary plan, single synchronous commit call, no retry.
            PackageResult commitResult;
            try {
                commitResult = gateway.commitOnce(preparation.plan(), deliveryContext);
            } catch (RuntimeException ex) {
                commitResult = PackageResult.UNCERTAIN;
            }
            if (commitResult == null) commitResult = PackageResult.UNCERTAIN;
            if (commitResult != PackageResult.SAVED) {
                ClaimCode code = commitResult == PackageResult.NOT_WRITTEN
                        ? ClaimCode.NOT_WRITTEN_IN_FLIGHT : ClaimCode.UNCERTAIN_IN_FLIGHT;
                return new ClaimOutcome(code, ctx.receiptId(), effectiveChoice, outcome,
                        "gateway result=" + commitResult + "; no retry; receipt kept IN_FLIGHT for manual reconciliation");
            }

            // 6) Only confirmed SAVED advances the existing single material child state.
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, ctx.receiptId(), effectiveChoice, outcome,
                        "package SAVED but sticky fault active; completion not claimed; manual reconciliation required");
            }
            boolean marked;
            try {
                marked = seasonLedger.markChoiceChildEffectDone(chapterId, player, true);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT, ctx.receiptId(), effectiveChoice, outcome,
                        "package SAVED but markChoiceChildEffectDone threw; completion not claimed");
            }
            if (!marked) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT, ctx.receiptId(), effectiveChoice, outcome,
                        "package SAVED but markChoiceChildEffectDone returned false; completion not claimed");
            }

            // 7) Strict final readback: DONE + mat DONE + ent NONE + exact persisted result, fault-free.
            Optional<PersistedChoiceReceipt> finalOpt;
            Optional<TechBoxResult> finalResult;
            try {
                finalOpt = seasonLedger.choiceReceipt(chapterId, player);
                finalResult = seasonLedger.techBoxResult(chapterId, player);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT, ctx.receiptId(), effectiveChoice, outcome,
                        "final DONE readback threw; completion not claimed");
            }
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, ctx.receiptId(), effectiveChoice, outcome,
                        "sticky fault during final confirmation; completion not claimed");
            }
            if (finalOpt.isEmpty() || finalResult.isEmpty()) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT, ctx.receiptId(), effectiveChoice, outcome,
                        "final receipt/result readback empty; completion not claimed");
            }
            PersistedChoiceReceipt done = finalOpt.get();
            boolean exactDone = done.status() == ReceiptStatus.DONE
                    && done.materialEffectStatus() == ChildEffectStatus.DONE
                    && done.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && effectiveChoice.equals(done.lockedChoiceId())
                    && ctx.receiptId().equals(done.receiptId())
                    && outcome.equals(finalResult.get());
            if (!exactDone) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT, done.receiptId(), effectiveChoice, outcome,
                        "final readback was not DONE/material DONE/entitlement NONE with exact result");
            }
            return new ClaimOutcome(ClaimCode.COMPLETED, done.receiptId(), effectiveChoice, outcome,
                    "complete frozen techBox result saved once and receipt confirmed DONE");
        } catch (RuntimeException ex) {
            return new ClaimOutcome(ClaimCode.INTERNAL_ERROR, "", choiceId, null,
                    "unexpected coordinator error " + ex.getClass().getSimpleName()
                            + "; no completion reported; manual reconciliation required");
        } finally {
            inProgressKeys.remove(guardKey);
        }
    }

    /** Explicit audited 3-state reconciliation; NOT_DELIVERED replays the exact locked result. */
    public synchronized ClaimOutcome reconcileInFlight(
            int chapterId, UUID player, MaterialReconcileVerdict verdict) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(verdict, "verdict");
        if (seasonLedger.fault().isPresent()) {
            return new ClaimOutcome(ClaimCode.LEDGER_FAULT, "", "", null, "ledger sticky fault; no reconcile");
        }
        Optional<PersistedChoiceReceipt> recOpt = seasonLedger.choiceReceipt(chapterId, player);
        if (recOpt.isEmpty() || recOpt.get().status() != ReceiptStatus.IN_FLIGHT) {
            return new ClaimOutcome(ClaimCode.NOT_IN_FLIGHT,
                    recOpt.map(PersistedChoiceReceipt::receiptId).orElse(" ").trim(),
                    recOpt.map(PersistedChoiceReceipt::lockedChoiceId).orElse(null), null,
                    "receipt not IN_FLIGHT");
        }
        PersistedChoiceReceipt rec = recOpt.get();
        if (rec.lockedChoiceId() == null
                || !seasonLedger.isFrozenTechBoxOption(chapterId, rec.tier(), rec.lockedChoiceId())) {
            return new ClaimOutcome(ClaimCode.NOT_IN_FLIGHT, rec.receiptId(), rec.lockedChoiceId(), null,
                    "IN_FLIGHT receipt is not a techBox option");
        }
        Optional<TechBoxResult> resultOpt = seasonLedger.techBoxResult(chapterId, player);
        if (resultOpt.isEmpty()) {
            return new ClaimOutcome(ClaimCode.NOT_IN_FLIGHT, rec.receiptId(), rec.lockedChoiceId(), null,
                    "IN_FLIGHT techBox receipt missing persisted result");
        }
        TechBoxResult result = resultOpt.get();
        if (verdict == MaterialReconcileVerdict.UNKNOWN) {
            return new ClaimOutcome(ClaimCode.UNKNOWN_KEPT_IN_FLIGHT, rec.receiptId(), rec.lockedChoiceId(), result,
                    "explicit UNKNOWN keeps IN_FLIGHT; result/lock/pity unchanged");
        }
        boolean delivered = verdict == MaterialReconcileVerdict.DELIVERED;
        boolean ok = seasonLedger.reconcileTechBoxInFlight(chapterId, player, delivered);
        if (!ok) {
            return new ClaimOutcome(ClaimCode.NOT_IN_FLIGHT, rec.receiptId(), rec.lockedChoiceId(), result,
                    "reconcile write rejected or ledger fault");
        }
        if (seasonLedger.fault().isPresent()) {
            return new ClaimOutcome(ClaimCode.LEDGER_FAULT, rec.receiptId(), rec.lockedChoiceId(), result,
                    "sticky fault during reconcile; not confirmed");
        }
        return new ClaimOutcome(delivered ? ClaimCode.RECONCILED_DONE : ClaimCode.RECONCILED_AVAILABLE,
                rec.receiptId(), rec.lockedChoiceId(), result,
                delivered ? "explicit DELIVERED -> DONE"
                        : "explicit NOT_DELIVERED -> AVAILABLE with same locked result (no reroll)");
    }

    private static boolean sameDeliveryContext(DeliveryContext a, DeliveryContext b) {
        if (a == null || b == null) return false;
        if (!a.result().equals(b.result())) return false;
        if (!a.code().equals(b.code())) return false;
        ClaimContext ca = a.claim();
        ClaimContext cb = b.claim();
        return ca.receiptId().equals(cb.receiptId())
                && ca.chapterId() == cb.chapterId()
                && ca.player().equals(cb.player())
                && ca.tier() == cb.tier()
                && ca.choiceId().equals(cb.choiceId())
                && ca.currentPity() == cb.currentPity()
                && ca.spec().equals(cb.spec());
    }
}
