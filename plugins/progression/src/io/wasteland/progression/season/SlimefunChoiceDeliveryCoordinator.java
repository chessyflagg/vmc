package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonLedger.SlimefunChoiceContext;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.ChildEffectStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedChoiceReceipt;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Pure-Java transaction coordinator for frozen Slimefun (and mixed vanilla+Slimefun) personal
 * tier-choice delivery. It reuses the ONLY existing choice receipt ({@code choice.c<ch>.<uuid>}),
 * unique receipt ID and {@code sc-c<ch>} claim token; it has no second ledger, receipt, token,
 * account entitlement or public grant API. All live Bukkit/Slimefun work is delegated to the
 * injected {@link NativePackageGateway} contract, which Root implements in NativeTypedRewardService.
 *
 * <p>Claim sequence (one synchronous call, no automatic retry):</p>
 * <ol>
 *   <li>Read the real {@link SeasonLedger} receipt; reject missing/IN_FLIGHT/DONE/wrong player/
 *       locked-other-choice/legacy-or-unfrozen options BEFORE any gateway call.</li>
 *   <li>Re-derive the immutable real {@link SlimefunChoiceContext} from frozen chapter content +
 *       this player's settled tier + locked/persisted option (never from caller input or preview).</li>
 *   <li>Call {@link NativePackageGateway#prepare} once for live research/template/full mixed
 *       package inventory precheck. Anything short of an exact prepared context + temporary plan
 *       leaves the receipt untouched and unlocked.</li>
 *   <li>Re-check the real ledger/context is still identical, then call the existing
 *       {@code SeasonLedger.beginSlimefunChoiceClaim} (which re-derives again) and strictly read
 *       back IN_FLIGHT + locked + PENDING/NONE + exact evidence matching this precheck.</li>
 *   <li>Only then hand the same temporary plan to {@link NativePackageGateway#commitOnce} exactly
 *       once. SAVED means the complete package was written once and saveData finished; NOT_WRITTEN
 *       and UNCERTAIN keep the receipt IN_FLIGHT for explicit manual reconciliation (never retry,
 *       never infer from inventory contents).</li>
 *   <li>Only after SAVED call the existing {@code markChoiceChildEffectDone(ch, player, true)} and
 *       strictly read back DONE + material DONE + entitlement NONE + unchanged evidence with no
 *       sticky fault before reporting COMPLETED.</li>
 * </ol>
 *
 * <p>Explicit manual reconciliation stays in {@link TypedRewardCoordinator#reconcileInFlightChoice}
 * (UNKNOWN/NOT_DELIVERED/DELIVERED). NOT_DELIVERED reopens AVAILABLE while keeping lock+evidence;
 * this coordinator then accepts only that same locked choice/evidence. Preview is read-only and
 * never authorizes a claim: {@link #claimSlimefunChoice} accepts no context/evidence/plan from the
 * caller and always re-reads the real ledger.</p>
 */
public final class SlimefunChoiceDeliveryCoordinator {

    public enum ClaimCode {
        COMPLETED,
        NOT_FOUND,
        NOT_AVAILABLE,
        INVALID_OR_LOCKED_CHOICE,
        NOT_SLIMEFUN_OPTION,
        PREFLIGHT_FAILED,
        LEDGER_CHANGED,
        LEDGER_FAULT,
        BEGIN_FAILED,
        IN_FLIGHT_READBACK_MISMATCH,
        NOT_WRITTEN_IN_FLIGHT,
        UNCERTAIN_IN_FLIGHT,
        CONFIRM_FAILED_IN_FLIGHT,
        REENTERED,
        INTERNAL_ERROR
    }

    public record ClaimOutcome(
            ClaimCode code,
            String receiptId,
            String choiceId,
            ChildEffectStatus materialStatus,
            ChildEffectStatus entitlementStatus,
            String detail) {
        public ClaimOutcome {
            receiptId = receiptId == null ? "" : receiptId;
            detail = detail == null ? "" : detail;
        }
    }

    /** Explicit gateway outcome. No other value may be returned. */
    public enum PackageResult {
        /** Complete mixed package written once and saveData() completed. */
        SAVED,
        /** Verified that no inventory mutation happened and nothing was saved. */
        NOT_WRITTEN,
        /** Write/save state is uncertain (or an exception occurred); never retried. */
        UNCERTAIN
    }

    /**
     * Opaque temporary plan returned by {@link NativePackageGateway#prepare} for ONE synchronous
     * commit call only. It must not be persisted, serialized, reused as a claim token, or accepted
     * from clients; {@link #commitOnce} must reject reuse without writing.
     */
    public interface PreparedPlan {}

    /**
     * Result of the live precheck. {@code context} must be the exact real context passed to
     * {@code prepare}; the coordinator rejects any mismatch/forgery before reserving.
     */
    public record Preparation(
            boolean prepared,
            PreparedPlan plan,
            SlimefunChoiceContext context,
            String detail) {
        public Preparation {
            detail = detail == null ? "" : detail;
        }

        public static Preparation notPrepared(String detail) {
            return new Preparation(false, null, null, detail);
        }
    }

    /**
     * Internal package gateway contract implemented by Root on Bukkit main thread.
     *
     * <p>{@code prepare(realContext)} must run the live personal research/native template check
     * through the existing {@code SlimefunReadOnlyAdapter.prepareGroup(player, groupRequest)},
     * require {@code prepared.prepared()}, require evidence
     * {@code acceptsGroupVerdict(prepared.verdict())}, require clone stacks count/order/exact
     * slimefun ID/exact quantity to equal evidence SF lines, build the vanilla lines from evidence
     * at exact IDs/quantities, precheck the complete mixed package capacity and capture the current
     * inventory snapshot + staged full-package contents. It writes nothing and returns
     * {@code Preparation(true, plan, realContext, detail)} only when everything passed; otherwise
     * {@code Preparation.notPrepared(detail)}. The plan is bound to that exact evidence/snapshot
     * and valid only for the immediate synchronous commit call.</p>
     *
     * <p>{@code commitOnce(plan, reservedContext)} must verify single use + exact context/evidence
     * binding, compare the actual current storage snapshot and live state (the same research/
     * template/clone verification) again, and only if all still match perform ONE
     * setStorageContents of the complete mixed package followed by saveData(). It returns SAVED
     * only after saveData completed, NOT_WRITTEN only when no inventory mutation happened, and
     * UNCERTAIN whenever write/save/readback is uncertain or anything throws. It must never write
     * partially, split vanilla and SF writes, retry, update any ledger/receipt/account, grant an
     * entitlement, or call markChoiceChildEffectDone.</p>
     */
    public interface NativePackageGateway {
        Preparation prepare(SlimefunChoiceContext realContext);

        PackageResult commitOnce(PreparedPlan plan, SlimefunChoiceContext reservedContext);
    }

    private final SeasonLedger seasonLedger;
    private final Set<String> inProgressReceiptKeys = new HashSet<>();

    public SlimefunChoiceDeliveryCoordinator(SeasonLedger seasonLedger) {
        this.seasonLedger = Objects.requireNonNull(seasonLedger, "seasonLedger");
    }

    /**
     * Read-only preview for native service UI. Derived from the real ledger/frozen chapter only,
     * writes nothing and carries no grant/token; the returned context must never be passed back as
     * authority (there is no such claim parameter). Returns empty on any mismatch or sticky fault.
     */
    public Optional<SlimefunChoiceContext> previewChoice(int chapterId, UUID player, String choiceId) {
        Objects.requireNonNull(player, "player");
        if (seasonLedger.fault().isPresent()) return Optional.empty();
        try {
            return seasonLedger.deriveSlimefunChoiceContext(chapterId, player, choiceId);
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    /**
     * Actual SF personal-choice claim/sign-off. Accepts only chapter/player/choice + gateway; no
     * caller evidence, catalog, approval, quantities, preview or plan. Serialized and re-entry guarded
     * per receipt; any sticky fault stops before gateway writes.
     */
    public synchronized ClaimOutcome claimSlimefunChoice(
            int chapterId, UUID player, String choiceId, NativePackageGateway gateway) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(gateway, "gateway");
        String guardKey = chapterId + ":" + player;
        if (!inProgressReceiptKeys.add(guardKey)) {
            return new ClaimOutcome(ClaimCode.REENTERED, "", choiceId,
                    ChildEffectStatus.NONE, ChildEffectStatus.NONE,
                    "same choice receipt already in progress; re-entry/duplicate refused before gateway");
        }
        try {
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, "", choiceId,
                        ChildEffectStatus.NONE, ChildEffectStatus.NONE,
                        "SeasonLedger sticky fault active; no gateway call");
            }

            Optional<PersistedChoiceReceipt> recOpt;
            try {
                recOpt = seasonLedger.choiceReceipt(chapterId, player);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, "", choiceId,
                        ChildEffectStatus.NONE, ChildEffectStatus.NONE,
                        "choice receipt read failed: " + ex.getClass().getSimpleName() + "; no gateway call");
            }
            if (recOpt.isEmpty()) {
                return new ClaimOutcome(ClaimCode.NOT_FOUND, "", choiceId,
                        ChildEffectStatus.NONE, ChildEffectStatus.NONE,
                        "no choice receipt for this player/chapter");
            }
            PersistedChoiceReceipt rec = recOpt.get();
            if (rec.status() != ReceiptStatus.AVAILABLE) {
                return rejected(ClaimCode.NOT_AVAILABLE, rec, choiceId,
                        "status=" + rec.status() + "; no gateway call");
            }

            String effectiveChoice = (choiceId != null && !choiceId.isBlank()) ? choiceId : rec.lockedChoiceId();
            if (effectiveChoice == null || !rec.options().containsKey(effectiveChoice)) {
                return rejected(ClaimCode.INVALID_OR_LOCKED_CHOICE, rec, effectiveChoice,
                        "invalid choiceId for this receipt; no gateway call");
            }
            if (rec.lockedChoiceId() != null && !rec.lockedChoiceId().equals(effectiveChoice)) {
                return rejected(ClaimCode.INVALID_OR_LOCKED_CHOICE, rec, effectiveChoice,
                        "choice permanently locked to " + rec.lockedChoiceId() + "; no gateway call");
            }
            if (!seasonLedger.isFrozenSlimefunChoiceOption(chapterId, rec.tier(), effectiveChoice)) {
                return rejected(ClaimCode.NOT_SLIMEFUN_OPTION, rec, effectiveChoice,
                        "option is not a frozen slimefunChoice option; legacy/old path is unchanged");
            }

            Optional<SlimefunChoiceContext> ctxOpt;
            try {
                ctxOpt = seasonLedger.deriveSlimefunChoiceContext(chapterId, player, effectiveChoice);
            } catch (RuntimeException ex) {
                return rejected(ClaimCode.INVALID_OR_LOCKED_CHOICE, rec, effectiveChoice,
                        "real context derivation threw " + ex.getClass().getSimpleName() + "; no gateway call");
            }
            if (ctxOpt.isEmpty()) {
                return rejected(ClaimCode.INVALID_OR_LOCKED_CHOICE, rec, effectiveChoice,
                        "real ledger/frozen evidence derivation returned empty; no gateway call");
            }
            SlimefunChoiceContext precheckContext = ctxOpt.get();
            if (!precheckContext.receiptId().equals(rec.receiptId())
                    || (rec.slimefunEvidence().isPresent()
                        && !precheckContext.evidence().equals(rec.slimefunEvidence().get()))) {
                return rejected(ClaimCode.LEDGER_CHANGED, rec, effectiveChoice,
                        "observed receipt does not match freshly derived context; no gateway call");
            }

            // 1) Live personal research/template/full mixed package precheck (temporary plan only).
            Preparation preparation;
            try {
                preparation = gateway.prepare(precheckContext);
            } catch (RuntimeException ex) {
                return rejected(ClaimCode.PREFLIGHT_FAILED, rec, effectiveChoice,
                        "gateway prepare threw " + ex.getClass().getSimpleName() + "; no reservation");
            }
            if (preparation == null || !preparation.prepared() || preparation.plan() == null
                    || preparation.context() == null
                    || !precheckContext.equals(preparation.context())
                    || !precheckContext.evidence().equals(preparation.context().evidence())) {
                String detail = preparation == null ? "null preparation" : preparation.detail();
                return rejected(ClaimCode.PREFLIGHT_FAILED, rec, effectiveChoice,
                        "gateway prepare did not confirm exact real context; no reservation"
                                + (detail.isBlank() ? "" : ": " + detail));
            }
            if (seasonLedger.fault().isPresent()) {
                return rejected(ClaimCode.LEDGER_FAULT, rec, effectiveChoice,
                        "SeasonLedger sticky fault after preflight; no reservation and no gateway commit");
            }

            // 2) Real ledger must still be the same AVAILABLE receipt/context before reservation.
            Optional<SlimefunChoiceContext> recheckOpt;
            Optional<PersistedChoiceReceipt> liveRecOpt;
            try {
                recheckOpt = seasonLedger.deriveSlimefunChoiceContext(chapterId, player, effectiveChoice);
                liveRecOpt = seasonLedger.choiceReceipt(chapterId, player);
            } catch (RuntimeException ex) {
                return rejected(ClaimCode.LEDGER_CHANGED, rec, effectiveChoice,
                        "post-preflight ledger recheck threw " + ex.getClass().getSimpleName() + "; no reservation");
            }
            if (recheckOpt.isEmpty() || !recheckOpt.get().equals(precheckContext) || liveRecOpt.isEmpty()) {
                return rejected(ClaimCode.LEDGER_CHANGED, rec, effectiveChoice,
                        "ledger/frozen context changed after preflight; no reservation and no gateway commit");
            }
            PersistedChoiceReceipt liveRec = liveRecOpt.get();
            if (liveRec.status() != ReceiptStatus.AVAILABLE
                    || !precheckContext.receiptId().equals(liveRec.receiptId())
                    || (liveRec.lockedChoiceId() != null && !liveRec.lockedChoiceId().equals(effectiveChoice))
                    || (liveRec.slimefunEvidence().isPresent()
                        && !precheckContext.evidence().equals(liveRec.slimefunEvidence().get()))) {
                return rejected(ClaimCode.LEDGER_CHANGED, liveRec, effectiveChoice,
                        "real ledger receipt changed after preflight; no reservation and no gateway commit");
            }
            if (seasonLedger.fault().isPresent()) {
                return rejected(ClaimCode.LEDGER_FAULT, liveRec, effectiveChoice,
                        "SeasonLedger sticky fault before reservation; no gateway commit");
            }

            // 3) Existing atomic reservation (re-derives real evidence internally; package-private).
            boolean began;
            try {
                began = seasonLedger.beginSlimefunChoiceClaim(chapterId, player, effectiveChoice);
            } catch (RuntimeException ex) {
                ClaimCode code = seasonLedger.fault().isPresent() ? ClaimCode.LEDGER_FAULT : ClaimCode.BEGIN_FAILED;
                return rejected(code, liveRec, effectiveChoice,
                        "beginSlimefunChoiceClaim threw " + ex.getClass().getSimpleName() + "; no gateway commit");
            }
            if (!began) {
                return rejected(ClaimCode.BEGIN_FAILED, liveRec, effectiveChoice,
                        "beginSlimefunChoiceClaim returned false; no gateway commit");
            }

            // 4) Strict readback: IN_FLIGHT/locked/PENDING/NONE + exact precheck evidence, fault-free.
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "sticky fault immediately after reservation; no gateway commit; receipt left IN_FLIGHT");
            }
            Optional<PersistedChoiceReceipt> inFlightOpt;
            try {
                inFlightOpt = seasonLedger.choiceReceipt(chapterId, player);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.IN_FLIGHT_READBACK_MISMATCH,
                        precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "IN_FLIGHT readback threw " + ex.getClass().getSimpleName()
                                + "; no gateway commit; manual reconciliation required");
            }
            if (inFlightOpt.isEmpty()) {
                return new ClaimOutcome(ClaimCode.IN_FLIGHT_READBACK_MISMATCH,
                        precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "IN_FLIGHT readback empty; no gateway commit; manual reconciliation required");
            }
            PersistedChoiceReceipt inFlight = inFlightOpt.get();
            boolean exactInFlight = inFlight.status() == ReceiptStatus.IN_FLIGHT
                    && effectiveChoice.equals(inFlight.lockedChoiceId())
                    && inFlight.materialEffectStatus() == ChildEffectStatus.PENDING
                    && inFlight.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && inFlight.slimefunEvidence().isPresent()
                    && precheckContext.evidence().equals(inFlight.slimefunEvidence().get())
                    && precheckContext.receiptId().equals(inFlight.receiptId());
            if (!exactInFlight) {
                return new ClaimOutcome(ClaimCode.IN_FLIGHT_READBACK_MISMATCH,
                        precheckContext.receiptId(), effectiveChoice,
                        inFlight.materialEffectStatus(), inFlight.entitlementEffectStatus(),
                        "reservation readback did not match preflight IN_FLIGHT/locked/evidence; "
                                + "no gateway commit; manual reconciliation required");
            }

            // 5) Same temporary plan, single synchronous gateway commit call, no retry.
            PackageResult result;
            try {
                result = gateway.commitOnce(preparation.plan(), precheckContext);
            } catch (RuntimeException ex) {
                result = PackageResult.UNCERTAIN;
            }
            if (result == null) result = PackageResult.UNCERTAIN;
            if (result != PackageResult.SAVED) {
                ClaimCode code = result == PackageResult.NOT_WRITTEN
                        ? ClaimCode.NOT_WRITTEN_IN_FLIGHT : ClaimCode.UNCERTAIN_IN_FLIGHT;
                return new ClaimOutcome(code, precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "gateway result=" + result + "; no retry; receipt kept IN_FLIGHT for manual reconciliation");
            }

            // 6) Only confirmed SAVED advances the existing single-package child state.
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "package reported SAVED but ledger sticky fault active; completion not claimed; "
                                + "manual reconciliation required");
            }
            boolean marked;
            try {
                marked = seasonLedger.markChoiceChildEffectDone(chapterId, player, true);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT,
                        precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "package reported SAVED but markChoiceChildEffectDone threw "
                                + ex.getClass().getSimpleName() + "; completion not claimed");
            }
            if (!marked) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT,
                        precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "package reported SAVED but markChoiceChildEffectDone returned false; completion not claimed");
            }

            // 7) Strict final readback: DONE + material DONE + entitlement NONE + unchanged evidence, no fault.
            Optional<PersistedChoiceReceipt> finalOpt;
            try {
                finalOpt = seasonLedger.choiceReceipt(chapterId, player);
            } catch (RuntimeException ex) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT,
                        precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.DONE, ChildEffectStatus.NONE,
                        "final DONE readback threw " + ex.getClass().getSimpleName() + "; completion not claimed");
            }
            if (seasonLedger.fault().isPresent()) {
                return new ClaimOutcome(ClaimCode.LEDGER_FAULT, precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "sticky fault during final confirmation; completion not claimed (fail closed)");
            }
            if (finalOpt.isEmpty()) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT,
                        precheckContext.receiptId(), effectiveChoice,
                        ChildEffectStatus.PENDING, ChildEffectStatus.NONE,
                        "final receipt readback empty; completion not claimed");
            }
            PersistedChoiceReceipt done = finalOpt.get();
            boolean exactDone = done.status() == ReceiptStatus.DONE
                    && done.materialEffectStatus() == ChildEffectStatus.DONE
                    && done.entitlementEffectStatus() == ChildEffectStatus.NONE
                    && effectiveChoice.equals(done.lockedChoiceId())
                    && done.slimefunEvidence().isPresent()
                    && precheckContext.evidence().equals(done.slimefunEvidence().get())
                    && precheckContext.receiptId().equals(done.receiptId());
            if (!exactDone) {
                return new ClaimOutcome(ClaimCode.CONFIRM_FAILED_IN_FLIGHT,
                        done.receiptId(), effectiveChoice,
                        done.materialEffectStatus(), done.entitlementEffectStatus(),
                        "final readback was not DONE/material DONE/entitlement NONE with unchanged evidence; "
                                + "completion not claimed");
            }
            return new ClaimOutcome(ClaimCode.COMPLETED, done.receiptId(), done.lockedChoiceId(),
                    done.materialEffectStatus(), done.entitlementEffectStatus(),
                    "complete frozen package saved and receipt confirmed DONE");
        } catch (RuntimeException ex) {
            return new ClaimOutcome(ClaimCode.INTERNAL_ERROR, "", choiceId,
                    ChildEffectStatus.NONE, ChildEffectStatus.NONE,
                    "unexpected coordinator error " + ex.getClass().getSimpleName()
                            + "; no completion reported; manual reconciliation required");
        } finally {
            inProgressReceiptKeys.remove(guardKey);
        }
    }

    private static ClaimOutcome rejected(ClaimCode code, PersistedChoiceReceipt rec,
                                         String choiceId, String detail) {
        return new ClaimOutcome(code,
                rec == null ? "" : rec.receiptId(),
                choiceId != null ? choiceId : (rec == null ? null : rec.lockedChoiceId()),
                rec == null || rec.materialEffectStatus() == null
                        ? ChildEffectStatus.NONE : rec.materialEffectStatus(),
                rec == null || rec.entitlementEffectStatus() == null
                        ? ChildEffectStatus.NONE : rec.entitlementEffectStatus(),
                detail);
    }
}
