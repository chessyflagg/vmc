package io.wasteland.progression.later;

import io.wasteland.progression.fullseason.FullSeasonModels.OperationKind;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Declarative operationKind matrix for review/RESULT output (metadata only, never scoring logic). */
public final class LaterOperationStatus {
    private LaterOperationStatus() {}

    public enum Support {
        /** Reuses an existing native primitive/record and the shared ledger path. */
        REUSED_EXISTING_PRIMITIVE,
        /** Typed evidence interface/adapter is ready here; Root still owns the real native bridge. */
        TYPED_ADAPTER_READY,
        /** No verified native adapter exists yet; the engine always blocks without crediting. */
        PENDING_NATIVE_WIRING
    }

    public record Entry(OperationKind kind, Support support, List<String> reusedInterfaces, String gap) {
        public Entry {
            reusedInterfaces = reusedInterfaces == null ? List.of() : List.copyOf(reusedInterfaces);
            gap = gap == null ? "" : gap;
        }
    }

    private static final List<Entry> ALL = List.of(
            new Entry(OperationKind.NPC_INTERACT, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era2C7Evidence.NpcInteraction",
                            "LaterChapterEngine.onNpcInteract",
                            "SeasonLedger.creditObservation"),
                    "ROOT must bind real FancyNpcs npcId+UUID+position in LaterSiteFixture and wire the player interact event."),
            new Entry(OperationKind.DELIVER, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era1C1Engine.DonationInventoryGateway",
                            "LaterChapterEngine.onDonate",
                            "SeasonLedger.reserveDonationTx/resolveDonationTx"),
                    "ROOT must wire the real inventory count/debitAndSave gateway; no direct inventory mutation in pure layer."),
            new Entry(OperationKind.FACILITY_VERIFY, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era2C6Evidence.FacilitySnapshot",
                            "Era1C1Engine.FacilityScope/TerritoryPolicy",
                            "LaterChapterEngine.onVerifyFacility",
                            "SeasonLedger.creditObservation"),
                    "ROOT must wire the read-only block/Slimefun/network-topology scanner; C10 connected container topology still needs that real scanner."),
            new Entry(OperationKind.FIELD_NODE_VISIT, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era2C7Evidence.SiteVisit",
                            "LaterChapterEngine.onVisitSite",
                            "SeasonLedger.creditObservation"),
                    "ROOT must wire real natural-walk/chunk-loaded observation and teleport/reconnect guard flags."),
            new Entry(OperationKind.MULTI_NODE_SAMPLE_VERIFY, Support.TYPED_ADAPTER_READY,
                    List.of("LaterEvidence.NodeSample",
                            "LaterChapterEngine.onNodeSample",
                            "SeasonLedger.creditObservation"),
                    "ROOT must wire the direct node-interaction event and stable nodeId; no C8/C12 route receipt reuse is accepted."),
            new Entry(OperationKind.VALID_COMBAT_KILL, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era2C7Evidence.CombatKill",
                            "Era1C1Engine.DIRECT_PLAYER_KILL_CAUSES/AUTOMATED_DEATH_CAUSES",
                            "LaterChapterEngine.onValidCombatKill",
                            "SeasonLedger.creditObservation"),
                    "ROOT must wire the death event with victim/origin/managed/turned/recent-player-damage facts."),
            new Entry(OperationKind.ADAPTER_ONE_OF_GROUP, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era2C7Evidence.MedicalUse/CombatKill",
                            "Era1C3Engine.isEffectiveMedicalUse",
                            "Era2C7Engine.HYBRID_KILL_SOURCE_ID",
                            "LaterChapterEngine.beginMedicalUse/completeMedicalUse/onHybridKill",
                            "SeasonLedger.reserveHybridMedicalTx/resolveHybridMedicalTx/creditHybridKill"),
                    "ROOT must enable the real medical native operator and wire C12/C14 medical + kill events; default medicalNativeEnabled=false blocks medical lane."),
            new Entry(OperationKind.TEAM_PRODUCTION_ORDER, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era3C9Evidence.MachineFinishSnapshot/TeamFacilityRegistration",
                            "Era3C9RecipePolicy",
                            "LaterChapterEngine.enqueueAsyncMachineSnapshot/processPendingTeamOrders/onTeamProductionSnapshot",
                            "SeasonLedger.creditObservation"),
                    "ROOT must wire AsyncMachineOperationFinishEvent for C9 machines, inject Root-verified recipe allow-list (denyAll default blocks) and explicit team registration."),
            new Entry(OperationKind.BOAT_ROUTE_RUN, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era2C8RouteBridge/RouteSample",
                            "BoatRouteTracker (via Era2C8RouteBridge)",
                            "LaterChapterEngine.onRouteSample",
                            "SeasonLedger.creditObservation"),
                    "ROOT must provide Root-confirmed LaterRouteGeometry and sample real vessel/water/coupon events; C12 namespace receipt is used."),
            new Entry(OperationKind.VOYAGE_WATER_CHUNKS, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("Era2C8RouteBridge/RouteSample",
                            "BoatRouteTracker.sampleVoyage (via Era2C8RouteBridge)",
                            "LaterChapterEngine.onRouteSample",
                            "SeasonLedger.creditObservation"),
                    "ROOT must provide bounded route geometry/samples and reject reused C8/C12 receipt tokens."),
            new Entry(OperationKind.CONTROLLED_DEFENSE_EVENT, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("SeasonDefenseReceipt",
                            "Era1C4Engine.DefenseReceiptAuthority",
                            "SeasonDefensePolicy.isValidReceiptShape",
                            "SeasonDefenseRuntime.tryStartLater (same DefenseEvent/RegionSpawnBudget lease)",
                            "LaterCombatPolicy.defenseTarget",
                            "LaterChapterEngine.onDefenseSuccess",
                            "SeasonLedger.creditSharedDefenseContribution"),
                    "Shared target=1 multi-participant kill-weight path is wired for frozen C13 c13_grid_crisis_drill / C16 c16_dawn_defense_phase; ROOT must bind the real registered public region under the frozen siteRef id and the shared C4/C8 runtime (LaterCombatRuntimeSupport)."),
            new Entry(OperationKind.DEFENSE_BONUS_CONDITION, Support.REUSED_EXISTING_PRIMITIVE,
                    List.of("SeasonDefenseReceipt.coreBreached",
                            "Era1C4Engine.DefenseReceiptAuthority.verifyZeroCoreDamage",
                            "LaterChapterEngine.onDefenseSuccess optional result"),
                    "ROOT authority must prove zero core/beacon damage from the real in-flight defense runtime; default authority method returns false."),
            new Entry(OperationKind.CONTROLLED_ELITE_OR_MINIBOSS_EVENT, Support.TYPED_ADAPTER_READY,
                    List.of("LaterEvidence.EliteContributionReceipt",
                            "LaterEvidence.EliteContributionAuthority",
                            "LaterCombatPolicy.eliteTarget",
                            "LaterChapterEngine.onEliteEvent",
                            "SeasonLedger.creditSharedEliteContribution",
                            "LaterEliteEvent / LaterCombatRuntimeSupport"),
                    "Adapter reuses the single RegionSpawnBudget lease + real xApocalypse variants/own PDC and feeds shared target=1 effective-damage weights for frozen C11/C15/C16 targets; ROOT must wire LaterCombatRuntimeSupport commands and xApocalypse native variant selection/verification on the isolated QA server."),
            new Entry(OperationKind.NETWORK_IO_BATCH_PROOF, Support.TYPED_ADAPTER_READY,
                    List.of("LaterEvidence.NetworkIoBatchProof/NetworkIoBatchAuthority",
                            "LaterNativeProofPolicy",
                            "LaterNativeProofRegistry",
                            "LaterNativeNetworkProofAdapter",
                            "LaterChapterEngine.bindNetworkIoBatchAuthority/onNetworkIoBatchProof",
                            "SeasonLedger.creditObservation"),
                    "ROOT must construct/bind LaterNativeNetworkProofAdapter on the main thread with an explicit QA 4-block registration. Unbound engine still returns NATIVE_ADAPTER_PENDING and arbitrary proofs are rejected; the real native boundary still requires ROOT targeted QA acceptance."),
            new Entry(OperationKind.ENERGY_GRID_LOAD_PROOF, Support.TYPED_ADAPTER_READY,
                    List.of("LaterEvidence.EnergyGridLoadProof/EnergyGridLoadAuthority",
                            "LaterNativeProofPolicy",
                            "LaterNativeProofRegistry",
                            "LaterNativeEnergyGridProofAdapter",
                            "LaterChapterEngine.bindEnergyGridLoadAuthority/onEnergyGridLoadProof",
                            "SeasonLedger.creditObservation"),
                    "ROOT must construct/bind LaterNativeEnergyGridProofAdapter on the main thread with an explicit QA grid registration (coal+solar+regulator+consumer+1..4 capacitors). No solar-only output claim; six consecutive real consumer finishes with readable negative charge delta are required. Unbound engine still returns NATIVE_ADAPTER_PENDING; the real native boundary still requires ROOT targeted QA acceptance.")
    );

    public static List<Entry> all() {
        return ALL;
    }

    public static Map<OperationKind, Entry> byKind() {
        LinkedHashMap<OperationKind, Entry> out = new LinkedHashMap<>();
        for (Entry e : ALL) out.put(e.kind(), e);
        return Collections.unmodifiableMap(out);
    }
}
