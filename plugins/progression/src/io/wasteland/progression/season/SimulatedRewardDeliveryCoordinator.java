package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonModels.ReceiptStatus;
import io.wasteland.progression.season.SeasonModels.RewardSourceKind;
import io.wasteland.progression.season.UnifiedRewardCatalog.EntryResolution;
import io.wasteland.progression.season.UnifiedRewardCatalog.UnifiedRewardEntry;
import java.util.*;

/**
 * Pure-Java simulated reward delivery coordinator for P3-A verification.
 * Demonstrates the durable reservation -> inventory delivery -> saveData -> reconcile -> readback protocol
 * WITHOUT any Bukkit grants or external side effects.
 *
 * Hardened invariants (Batch 4):
 * - Never accepts caller-supplied item maps; ALWAYS derives exact goods from UnifiedRewardCatalog.
 * - Refuses DONE, IN_FLIGHT, EMPTY, or any UNRESOLVED_* entry.
 * - Enforces immutable locked choice/delivery on LegacyClaimOverlay.
 * - NEVER reports DELIVERED if reconcileDurable returns false, throws, or durable readback != DONE!
 */
public final class SimulatedRewardDeliveryCoordinator {

    public interface DeliveryGateway {
        boolean hasInventorySpace(UUID player, Map<String, Integer> items);
        boolean deliverItems(UUID player, Map<String, Integer> items);
        void savePlayerData(UUID player);
    }

    public enum ClaimOutcomeCode {
        DELIVERED,
        NOT_FOUND,
        NOT_PAYABLE,
        CHOICE_REQUIRED,
        INVALID_CHOICE,
        INSUFFICIENT_SPACE,
        BEGIN_CLAIM_FAILED,
        DELIVERY_UNCERTAIN_IN_FLIGHT,
        RECONCILE_FAILED_IN_FLIGHT
    }

    public record ClaimOutcome(ClaimOutcomeCode code, Map<String, Integer> deliveredItems, String detail) {}

    private final SeasonRuntimeFacade facade;
    private final UnifiedRewardCatalog catalog;
    private final DeliveryGateway gateway;

    public SimulatedRewardDeliveryCoordinator(
            SeasonRuntimeFacade facade,
            UnifiedRewardCatalog catalog,
            DeliveryGateway gateway) {
        this.facade = Objects.requireNonNull(facade, "facade");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
    }

    public ClaimOutcome claim(RewardSourceKind sourceKind, String receiptId, UUID player, String optionalChoiceKey) {
        Objects.requireNonNull(sourceKind, "sourceKind");
        Objects.requireNonNull(receiptId, "receiptId");
        Objects.requireNonNull(player, "player");

        Optional<UnifiedRewardEntry> opt = catalog.findEntry(sourceKind, receiptId, player);
        if (opt.isEmpty()) {
            return new ClaimOutcome(ClaimOutcomeCode.NOT_FOUND, Map.of(), "receipt not found for player");
        }
        UnifiedRewardEntry entry = opt.get();
        if (!entry.payable() || entry.originalStatus() == ReceiptStatus.DONE || entry.effectiveStatus() != ReceiptStatus.AVAILABLE) {
            return new ClaimOutcome(ClaimOutcomeCode.NOT_PAYABLE, Map.of(),
                    "status=" + entry.effectiveStatus() + " resolution=" + entry.resolution());
        }

        // Compute exact persisted delivery map (NEVER caller-supplied items)
        TreeMap<String, Integer> delivery = new TreeMap<>(entry.exactItems());
        String choiceToLock = entry.lockedChoice();
        if (entry.resolution() == EntryResolution.RESOLVED_WITH_CHOICE) {
            if (optionalChoiceKey == null || optionalChoiceKey.isBlank()) {
                return new ClaimOutcome(ClaimOutcomeCode.CHOICE_REQUIRED, Map.of(), "persisted choice key required");
            }
            Map<String, Integer> choiceItems = entry.selectableChoices().get(optionalChoiceKey);
            if (choiceItems == null) {
                return new ClaimOutcome(ClaimOutcomeCode.INVALID_CHOICE, Map.of(), "unknown choice: " + optionalChoiceKey);
            }
            choiceToLock = optionalChoiceKey;
            for (var e : choiceItems.entrySet()) {
                delivery.merge(e.getKey(), e.getValue(), Math::addExact);
            }
        } else if (entry.lockedChoice() != null && optionalChoiceKey != null && !optionalChoiceKey.isBlank()
                && !entry.lockedChoice().equals(optionalChoiceKey)) {
            return new ClaimOutcome(ClaimOutcomeCode.INVALID_CHOICE, Map.of(),
                    "choice already locked to " + entry.lockedChoice());
        }

        if (delivery.isEmpty()) {
            return new ClaimOutcome(ClaimOutcomeCode.NOT_PAYABLE, Map.of(), "empty delivery map");
        }

        Map<String, Integer> immutableDelivery = Collections.unmodifiableMap(delivery);
        if (!gateway.hasInventorySpace(player, immutableDelivery)) {
            return new ClaimOutcome(ClaimOutcomeCode.INSUFFICIENT_SPACE, Map.of(), "insufficient inventory space");
        }

        // Phase 1: Durable reservation (AVAILABLE -> IN_FLIGHT)
        try {
            if (!beginClaimDurable(entry, choiceToLock, immutableDelivery)) {
                return new ClaimOutcome(ClaimOutcomeCode.BEGIN_CLAIM_FAILED, Map.of(), "durable beginClaim returned false");
            }
        } catch (RuntimeException ex) {
            return new ClaimOutcome(ClaimOutcomeCode.BEGIN_CLAIM_FAILED, Map.of(),
                    "durable beginClaim threw " + ex.getClass().getSimpleName());
        }

        // Phase 2: External delivery + saveData; any uncertainty leaves IN_FLIGHT for manual reconciliation
        try {
            if (!gateway.deliverItems(player, immutableDelivery)) {
                return new ClaimOutcome(ClaimOutcomeCode.DELIVERY_UNCERTAIN_IN_FLIGHT, Map.of(),
                        "gateway deliverItems returned false; left IN_FLIGHT for manual reconciliation");
            }
            gateway.savePlayerData(player);
        } catch (RuntimeException ex) {
            return new ClaimOutcome(ClaimOutcomeCode.DELIVERY_UNCERTAIN_IN_FLIGHT, Map.of(),
                    "gateway threw " + ex.getClass().getSimpleName() + "; left IN_FLIGHT for manual reconciliation");
        }

        // Phase 3: Durable commit (IN_FLIGHT -> DONE) + mandatory readback verification!
        try {
            boolean reconciled = reconcileDurable(entry, true);
            if (!reconciled) {
                return new ClaimOutcome(ClaimOutcomeCode.RECONCILE_FAILED_IN_FLIGHT, Map.of(),
                        "reconcileDurable returned false; left IN_FLIGHT for manual reconciliation");
            }
        } catch (RuntimeException ex) {
            return new ClaimOutcome(ClaimOutcomeCode.RECONCILE_FAILED_IN_FLIGHT, Map.of(),
                    "reconcileDurable threw " + ex.getClass().getSimpleName() + "; left IN_FLIGHT for manual reconciliation");
        }

        Optional<UnifiedRewardEntry> readback = catalog.findEntry(sourceKind, receiptId, player);
        if (readback.isEmpty() || readback.get().effectiveStatus() != ReceiptStatus.DONE) {
            return new ClaimOutcome(ClaimOutcomeCode.RECONCILE_FAILED_IN_FLIGHT, Map.of(),
                    "durable readback did not confirm DONE; left for manual reconciliation");
        }
        return new ClaimOutcome(ClaimOutcomeCode.DELIVERED, immutableDelivery, "delivered");
    }

    /** Audited reconciliation of an IN_FLIGHT entry (delivered=true -> DONE; delivered=false -> AVAILABLE with choice/delivery still locked). */
    public boolean reconcileInFlight(RewardSourceKind sourceKind, String receiptId, UUID player, boolean delivered) {
        Optional<UnifiedRewardEntry> opt = catalog.findEntry(sourceKind, receiptId, player);
        if (opt.isEmpty() || opt.get().effectiveStatus() != ReceiptStatus.IN_FLIGHT) return false;
        return reconcileDurable(opt.get(), delivered);
    }

    private boolean beginClaimDurable(UnifiedRewardEntry entry, String choiceId, Map<String, Integer> delivery) {
        return switch (entry.sourceKind()) {
            case SEASON_CHAPTER -> {
                int ch = Integer.parseInt(entry.receiptId().substring(1));
                yield facade.seasonLedger().orElseThrow().beginClaim(ch, entry.player());
            }
            case OPTIONAL_BOUNTY -> facade.seasonLedger().orElseThrow().beginOptionalBounty(Integer.parseInt(entry.receiptId().substring(8)),entry.player());
            case MIGRATION_COMPENSATION ->
                    facade.compensationLedger().orElseThrow().beginClaim(entry.player());
            case REVISION_COMPENSATION ->
                    facade.revisionCompensationLedger(entry.receiptId(),entry.player()).beginClaim(entry.player());
            case LEGACY_CAMPAIGN, LEGACY_P2A ->
                    facade.legacyClaimOverlay().orElseThrow().beginClaim(
                            entry.sourceKind(), entry.receiptId(), entry.player(), entry.originalStatus(), choiceId, delivery);
        };
    }

    private boolean reconcileDurable(UnifiedRewardEntry entry, boolean delivered) {
        return switch (entry.sourceKind()) {
            case SEASON_CHAPTER -> {
                int ch = Integer.parseInt(entry.receiptId().substring(1));
                yield facade.seasonLedger().orElseThrow().reconcileInFlight(ch, entry.player(), delivered);
            }
            case OPTIONAL_BOUNTY -> facade.seasonLedger().orElseThrow().reconcileOptionalBounty(Integer.parseInt(entry.receiptId().substring(8)),entry.player(),delivered);
            case MIGRATION_COMPENSATION ->
                    facade.compensationLedger().orElseThrow().reconcileInFlight(entry.player(), delivered);
            case REVISION_COMPENSATION ->
                    facade.revisionCompensationLedger(entry.receiptId(),entry.player()).reconcileInFlight(entry.player(), delivered);
            case LEGACY_CAMPAIGN, LEGACY_P2A ->
                    facade.legacyClaimOverlay().orElseThrow().reconcileInFlight(
                            entry.sourceKind(), entry.receiptId(), entry.player(), delivered);
        };
    }
}
