package io.wasteland.progression;
import java.util.Set;
import java.util.UUID;
/** A1-compatible pure constructor; all arithmetic now uses the common scene round. */
final class SupplyInvestigationRound extends SceneCombatRound {
    SupplyInvestigationRound(Set<UUID> members){super(members,SupplyInvestigationPolicy.MOB_COUNT);}
}
