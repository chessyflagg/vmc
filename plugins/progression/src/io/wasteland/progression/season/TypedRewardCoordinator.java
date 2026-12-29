package io.wasteland.progression.season;

import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SimulatedRewardDeliveryCoordinator.DeliveryGateway;
import io.wasteland.progression.season.TypedChapterRewardModels.ChildEffectStatus;
import io.wasteland.progression.season.TypedChapterRewardModels.ClassifiedRewardPayload;
import io.wasteland.progression.season.TypedChapterRewardModels.PersistedChoiceReceipt;
import java.util.*;

/**
 * Pure-Java P3-C1 Typed Chapter Choice Coordinator (zero Bukkit dependency).
 *
 * Manages immutable parent chapter choice plans with independent idempotent child effects:
 * - Child A: Vanilla material delivery (`matStatus`) via DeliveryGateway
 * - Child B: Permanent account entitlement grant (`entStatus`) via AccountEntitlementLedger
 *
 * Explicitly does NOT promise impossible cross-system atomicity between Bukkit inventory and
 * AccountEntitlementLedger; instead enforces:
 * 1. Permanent choice lock on first reservation (`beginChoiceClaim`).
 * 2. Independent child state tracking (`matStatus`, `entStatus`): a completed child is NEVER
 *    re-executed on retry/reconcile; a failed child remains visibly PENDING.
 * 3. Idempotent account-grant recovery: if `AccountEntitlementLedger` persisted the grant under
 *    `<receiptId>:ent` but `SeasonLedger` crashed before marking `entStatus=DONE`, reconciliation
 *    reads back `hasAppliedGrant(...)` and advances `entStatus -> DONE` without re-granting!
 * 4. Refuses unresolved typed stubs (`MEMENTO_*`, `PET_*`, `TECH_BOX_*`), DONE, IN_FLIGHT,
 *    and any caller-invented choice/material/recipient.
 */
public final class TypedRewardCoordinator {

    public enum ChoiceClaimCode {
        COMPLETED,
        NOT_FOUND,
        NOT_AVAILABLE,
        INVALID_OR_LOCKED_CHOICE,
        UNRESOLVED_TYPED_STUB,
        INSUFFICIENT_SPACE,
        BEGIN_FAILED,
        PARTIAL_PENDING_IN_FLIGHT
    }

    /**
     * Explicit operator/audit verdict for an IN_FLIGHT material child effect during reconciliation.
     * - DELIVERED: verified items were delivered to the player -> advance matStatus to DONE.
     * - NOT_DELIVERED: verified NO items were delivered -> reopen parent to AVAILABLE (preserving locked choice & completed entStatus).
     * - UNKNOWN: delivery outcome uncertain -> MUST keep parent IN_FLIGHT (never auto-reopen and never auto-complete!).
     */
    public enum MaterialReconcileVerdict {
        DELIVERED,
        NOT_DELIVERED,
        UNKNOWN
    }

    public record ChoiceClaimOutcome(
            ChoiceClaimCode code,
            String receiptId,
            String lockedChoiceId,
            ChildEffectStatus materialStatus,
            ChildEffectStatus entitlementStatus,
            String detail) {}

    private final SeasonLedger seasonLedger;
    private final AccountEntitlementLedger accountLedger;
    private final DeliveryGateway materialGateway;

    public TypedRewardCoordinator(
            SeasonLedger seasonLedger,
            AccountEntitlementLedger accountLedger,
            DeliveryGateway materialGateway) {
        this.seasonLedger = Objects.requireNonNull(seasonLedger, "seasonLedger");
        this.accountLedger = Objects.requireNonNull(accountLedger, "accountLedger");
        this.materialGateway = Objects.requireNonNull(materialGateway, "materialGateway");
    }

    public ChoiceClaimOutcome claimChapterChoice(int chapterId, UUID player, String choiceId) {
        Objects.requireNonNull(player, "player");
        Optional<PersistedChoiceReceipt> opt = seasonLedger.choiceReceipt(chapterId, player);
        if (opt.isEmpty()) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.NOT_FOUND, "", null,
                    ChildEffectStatus.NONE, ChildEffectStatus.NONE, "no choice receipt for player in chapter " + chapterId);
        }
        PersistedChoiceReceipt rec = opt.get();
        if (rec.status() != ReceiptStatus.AVAILABLE) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.NOT_AVAILABLE, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(), "status=" + rec.status());
        }
        String effectiveChoice = (choiceId != null && !choiceId.isBlank()) ? choiceId : rec.lockedChoiceId();
        if (effectiveChoice == null || !rec.options().containsKey(effectiveChoice)) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.INVALID_OR_LOCKED_CHOICE, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(), "invalid choiceId: " + choiceId);
        }
        if (rec.lockedChoiceId() != null && !rec.lockedChoiceId().equals(effectiveChoice)) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.INVALID_OR_LOCKED_CHOICE, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(),
                    "choice permanently locked to " + rec.lockedChoiceId());
        }

        ClassifiedRewardPayload payload = TypedChapterRewardModels.classifyRewardMap(rec.options().get(effectiveChoice));
        if (payload.hasUnresolvedStubs()) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.UNRESOLVED_TYPED_STUB, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(),
                    "contains unresolved typed stubs (never flattened to Material): " + payload.unresolvedTypedStubs().keySet());
        }

        // Preflight material space only if material child is not yet DONE.
        // Display collectibles use the same atomic material child map (PDC stacks, never vanilla Material).
        Map<String, Integer> materialItems = payload.materialDeliveryItems();
        boolean needsMaterial = !materialItems.isEmpty() && rec.materialEffectStatus() != ChildEffectStatus.DONE;
        if (needsMaterial && !materialGateway.hasInventorySpace(player, materialItems)) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.INSUFFICIENT_SPACE, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(), "insufficient inventory space");
        }

        if (seasonLedger.fault().isPresent() || accountLedger.fault().isPresent()) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.BEGIN_FAILED, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(),
                    "ledger sticky fault active; refusing claim");
        }

        // Phase 1: Durable parent reservation + permanent choice lock
        try {
            if (!seasonLedger.beginChoiceClaim(chapterId, player, effectiveChoice)) {
                return new ChoiceClaimOutcome(ChoiceClaimCode.BEGIN_FAILED, rec.receiptId(), rec.lockedChoiceId(),
                        rec.materialEffectStatus(), rec.entitlementEffectStatus(), "beginChoiceClaim returned false");
            }
        } catch (RuntimeException ex) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.BEGIN_FAILED, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(),
                    "beginChoiceClaim threw " + ex.getClass().getSimpleName());
        }

        PersistedChoiceReceipt inFlight = seasonLedger.choiceReceipt(chapterId, player).orElseThrow();

        // Child A: Account entitlement grant (idempotent by receiptId + ":ent", verified readback before advancing)
        if (inFlight.entitlementEffectStatus() == ChildEffectStatus.PENDING && payload.hasAccountEntitlements()) {
            String entReceiptId = inFlight.receiptId() + ":ent";
            try {
                accountLedger.grantFromVerifiedReceipt(entReceiptId, player, payload.accountEntitlements());
                if (accountLedger.fault().isPresent()
                        || !accountLedger.hasAppliedGrant(entReceiptId, player, payload.accountEntitlements())) {
                    PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(inFlight);
                    return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                            cur.materialEffectStatus(), cur.entitlementEffectStatus(),
                            "account ledger readback did not verify grant; left IN_FLIGHT");
                }
                if (!seasonLedger.markChoiceChildEffectDone(chapterId, player, false)) {
                    PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(inFlight);
                    return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                            cur.materialEffectStatus(), cur.entitlementEffectStatus(),
                            "account grant applied, but SeasonLedger markChoiceChildEffectDone(ent) returned false");
                }
            } catch (RuntimeException ex) {
                PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(inFlight);
                return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                        cur.materialEffectStatus(), cur.entitlementEffectStatus(),
                        "entitlement child failed/uncertain (" + ex.getClass().getSimpleName() + "); left IN_FLIGHT");
            }
        }

        inFlight = seasonLedger.choiceReceipt(chapterId, player).orElseThrow();

        // Child B: Vanilla/display material delivery (only if PENDING; never re-executes DONE child)
        if (inFlight.materialEffectStatus() == ChildEffectStatus.PENDING && !materialItems.isEmpty()) {
            try {
                if (!materialGateway.deliverItems(player, materialItems)) {
                    PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(inFlight);
                    return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                            cur.materialEffectStatus(), cur.entitlementEffectStatus(),
                            "material child delivery returned false; left IN_FLIGHT (completed entitlement child preserved)");
                }
                materialGateway.savePlayerData(player);
                if (!seasonLedger.markChoiceChildEffectDone(chapterId, player, true)) {
                    PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(inFlight);
                    return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                            cur.materialEffectStatus(), cur.entitlementEffectStatus(),
                            "material delivered, but SeasonLedger markChoiceChildEffectDone(mat) returned false");
                }
            } catch (RuntimeException ex) {
                PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(inFlight);
                return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                        cur.materialEffectStatus(), cur.entitlementEffectStatus(),
                        "material child threw " + ex.getClass().getSimpleName() + "; left IN_FLIGHT");
            }
        }

        PersistedChoiceReceipt finalSnap = seasonLedger.choiceReceipt(chapterId, player).orElseThrow();
        if (finalSnap.status() == ReceiptStatus.DONE
                && seasonLedger.fault().isEmpty()
                && accountLedger.fault().isEmpty()) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.COMPLETED, finalSnap.receiptId(), finalSnap.lockedChoiceId(),
                    finalSnap.materialEffectStatus(), finalSnap.entitlementEffectStatus(), "completed");
        }
        return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, finalSnap.receiptId(), finalSnap.lockedChoiceId(),
                finalSnap.materialEffectStatus(), finalSnap.entitlementEffectStatus(),
                "parent not yet verified DONE (status=" + finalSnap.status() + ")");
    }

    /**
     * Audited reconciliation for an IN_FLIGHT choice receipt using explicit MaterialReconcileVerdict:
     * - Checks durable AccountEntitlementLedger readback first; if grant already applied (and no fault),
     *   advances `entStatus -> DONE` without re-granting.
     * - For pending `matStatus`:
     *   - DELIVERED: marks `matStatus -> DONE`.
     *   - NOT_DELIVERED: reopens parent to AVAILABLE (preserving locked choice & completed `entStatus`).
     *   - UNKNOWN: MUST keep parent IN_FLIGHT (never auto-reopens uncertain material delivery!).
     * - Any ledger write failure or sticky fault NEVER reports COMPLETED.
     */
    public ChoiceClaimOutcome reconcileInFlightChoice(
            int chapterId, UUID player, MaterialReconcileVerdict materialVerdict) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(materialVerdict, "materialVerdict");
        Optional<PersistedChoiceReceipt> opt = seasonLedger.choiceReceipt(chapterId, player);
        if (opt.isEmpty()) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.NOT_FOUND, "", null,
                    ChildEffectStatus.NONE, ChildEffectStatus.NONE, "choice receipt not found");
        }
        PersistedChoiceReceipt rec = opt.get();
        if (rec.status() != ReceiptStatus.IN_FLIGHT || rec.lockedChoiceId() == null) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.NOT_AVAILABLE, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(), "not IN_FLIGHT");
        }
        if (seasonLedger.fault().isPresent() || accountLedger.fault().isPresent()) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(),
                    "ledger sticky fault active; cannot confirm reconciliation");
        }

        ClassifiedRewardPayload payload = TypedChapterRewardModels.classifyRewardMap(rec.options().get(rec.lockedChoiceId()));

        try {
            // Idempotent readback check against AccountEntitlementLedger: only advance entStatus after verified durable readback
            if (rec.entitlementEffectStatus() == ChildEffectStatus.PENDING && payload.hasAccountEntitlements()) {
                String entReceiptId = rec.receiptId() + ":ent";
                if (accountLedger.hasAppliedGrant(entReceiptId, player, payload.accountEntitlements())) {
                    if (!seasonLedger.markChoiceChildEffectDone(chapterId, player, false)) {
                        PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(rec);
                        return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                                cur.materialEffectStatus(), cur.entitlementEffectStatus(), "failed to mark entStatus DONE");
                    }
                }
            }

            rec = seasonLedger.choiceReceipt(chapterId, player).orElseThrow();
            if (rec.status() == ReceiptStatus.IN_FLIGHT && rec.materialEffectStatus() == ChildEffectStatus.PENDING) {
                switch (materialVerdict) {
                    case DELIVERED -> {
                        if (!seasonLedger.markChoiceChildEffectDone(chapterId, player, true)) {
                            PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(rec);
                            return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                                    cur.materialEffectStatus(), cur.entitlementEffectStatus(), "failed to mark matStatus DONE");
                        }
                    }
                    case NOT_DELIVERED -> {
                        if (!seasonLedger.reconcileChoiceInFlight(chapterId, player, false)) {
                            PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(rec);
                            return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                                    cur.materialEffectStatus(), cur.entitlementEffectStatus(), "failed to reopen to AVAILABLE");
                        }
                    }
                    case UNKNOWN -> {
                        // Explicitly keep IN_FLIGHT — never auto-reopen uncertain material delivery!
                    }
                }
            }
        } catch (RuntimeException ex) {
            PersistedChoiceReceipt cur = seasonLedger.choiceReceipt(chapterId, player).orElse(rec);
            return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, cur.receiptId(), cur.lockedChoiceId(),
                    cur.materialEffectStatus(), cur.entitlementEffectStatus(),
                    "reconcile threw " + ex.getClass().getSimpleName() + "; kept IN_FLIGHT");
        }

        rec = seasonLedger.choiceReceipt(chapterId, player).orElseThrow();
        if (rec.status() == ReceiptStatus.DONE
                && seasonLedger.fault().isEmpty()
                && accountLedger.fault().isEmpty()) {
            return new ChoiceClaimOutcome(ChoiceClaimCode.COMPLETED, rec.receiptId(), rec.lockedChoiceId(),
                    rec.materialEffectStatus(), rec.entitlementEffectStatus(), "reconciled to DONE via verified readback");
        }
        return new ChoiceClaimOutcome(ChoiceClaimCode.PARTIAL_PENDING_IN_FLIGHT, rec.receiptId(), rec.lockedChoiceId(),
                rec.materialEffectStatus(), rec.entitlementEffectStatus(),
                "state=" + rec.status() + " mat=" + rec.materialEffectStatus() + " ent=" + rec.entitlementEffectStatus()
                        + " verdict=" + materialVerdict);
    }
}
