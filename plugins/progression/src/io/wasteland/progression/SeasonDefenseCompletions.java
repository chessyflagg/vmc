package io.wasteland.progression;

import io.wasteland.progression.season.SeasonDefenseReceipt;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Pure evidence-to-receipt bridge. It accepts only a fully completed DefensePlan.Round and
 * preserves the exact actual participant set and per-mob killer attribution collected by
 * DefenseEvent; it never invents kills, participants, waves or progress.
 */
final class SeasonDefenseCompletions {
    private SeasonDefenseCompletions() {}

    static SeasonDefenseReceipt build(UUID eventId, String chapterGoalId, String siteId, String world,
                                      String leaseId, long startedAtMs, long completedAtMs,
                                      DefensePlan.Round round, boolean coreBreached) {
        Objects.requireNonNull(round, "round");
        if (!round.complete()) {
            throw new IllegalArgumentException("defense round is incomplete or aborted");
        }
        DefensePlan.Plan plan = round.plan;
        if (plan.era() < 0 || plan.era() > 3) {
            throw new IllegalArgumentException("defense difficulty out of range");
        }
        int expected = plan.waves() * plan.perWave();
        if (round.wave != plan.waves() || expected != plan.total() || round.kills.size() != expected) {
            throw new IllegalArgumentException("wave/kill evidence mismatch");
        }
        Set<UUID> participants = round.players;
        Map<UUID, UUID> kills = round.kills;
        if (participants == null || participants.isEmpty() || kills == null) {
            throw new IllegalArgumentException("missing participants/kills");
        }
        return new SeasonDefenseReceipt(
                eventId,
                chapterGoalId,
                siteId,
                world,
                leaseId,
                startedAtMs,
                completedAtMs,
                participants,
                kills,
                plan.waves(),
                plan.perWave(),
                coreBreached,
                round.damageUnits
        );
    }
}
