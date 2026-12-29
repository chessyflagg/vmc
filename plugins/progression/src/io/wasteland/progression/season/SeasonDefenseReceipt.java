package io.wasteland.progression.season;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Pure immutable receipt for one genuinely completed native public-core defense.
 *
 * <p>Contract with the season-3 pure core: a receipt is emitted only after all spawned,
 * PDC-tagged defense mobs of every configured wave have been killed by currently valid
 * participating players. {@code mobKills} maps each actual tagged mob UUID to its attributed
 * participant killer. Partial, aborted, out-of-bound, stale-lease, unattributed or duplicate
 * callbacks must never be treated as success.</p>
 *
 * <p>All collections are defensively copied and unmodifiable. Implementations must reject
 * malformed evidence (missing ids, mismatched wave/kill count, or a killer who is not one of
 * the participants) at construction rather than allowing a partial success path.</p>
 */
public record SeasonDefenseReceipt(
        UUID eventId,
        String chapterGoalId,
        String siteId,
        String world,
        String leaseId,
        long startedAtMs,
        long completedAtMs,
        Set<UUID> participants,
        Map<UUID, UUID> mobKills,
        int waves,
        int perWave,
        boolean coreBreached,
        Map<UUID, Integer> effectiveDamageUnits
) {
    public static final int MAX_PARTICIPANTS = SeasonDefensePolicy.MAX_PARTICIPANTS;
    public static final int MAX_WAVES = SeasonDefensePolicy.MAX_WAVES;
    public static final int MAX_PER_WAVE = SeasonDefensePolicy.MAX_PER_WAVE;
    public static final int MAX_MOB_KILLS = SeasonDefensePolicy.MAX_MOBS;
    public static final int MAX_DAMAGE_PER_MOB=4000, KILL_BONUS=200;
    public static final int MAX_CONTRIBUTION_WEIGHT=MAX_MOB_KILLS*(MAX_DAMAGE_PER_MOB+KILL_BONUS);
    // Legacy synthetic receipts keep their kill-only evidence; real new-season adapter supplies damage.
    public SeasonDefenseReceipt(UUID eventId,String chapterGoalId,String siteId,String world,String leaseId,long startedAtMs,long completedAtMs,Set<UUID> participants,Map<UUID,UUID> mobKills,int waves,int perWave,boolean coreBreached){
        this(eventId,chapterGoalId,siteId,world,leaseId,startedAtMs,completedAtMs,participants,mobKills,waves,perWave,coreBreached,Map.of());
    }
    public static final long MAX_DURATION_MS = SeasonDefensePolicy.MAX_DEFENSE_DURATION_MS;
    public SeasonDefenseReceipt {
        if (eventId == null) throw new IllegalArgumentException("eventId");
        if (!SeasonDefensePolicy.isValidGoalToken(chapterGoalId)) throw new IllegalArgumentException("chapterGoalId");
        if (!SeasonDefensePolicy.isValidReceiptToken(siteId)) throw new IllegalArgumentException("siteId");
        if (!SeasonDefensePolicy.isValidReceiptToken(world) || world.length() > 64) throw new IllegalArgumentException("world");
        if (!SeasonDefensePolicy.isValidReceiptToken(leaseId)) throw new IllegalArgumentException("leaseId");
        if (startedAtMs <= 0L) throw new IllegalArgumentException("startedAtMs");
        if (completedAtMs < startedAtMs
                || completedAtMs - startedAtMs > SeasonDefensePolicy.MAX_DEFENSE_DURATION_MS) {
            throw new IllegalArgumentException("completedAtMs");
        }
        if (waves < SeasonDefensePolicy.MIN_WAVES || waves > SeasonDefensePolicy.MAX_WAVES
                || perWave < SeasonDefensePolicy.MIN_PER_WAVE || perWave > SeasonDefensePolicy.MAX_PER_WAVE) {
            throw new IllegalArgumentException("waves/perWave");
        }
        long totalMobs = (long) waves * (long) perWave;
        if (totalMobs > SeasonDefensePolicy.MAX_MOBS) {
            throw new IllegalArgumentException("waves*perWave exceeds max");
        }

        if (participants == null || participants.isEmpty()
                || participants.size() > SeasonDefensePolicy.MAX_PARTICIPANTS) {
            throw new IllegalArgumentException("participants");
        }
        LinkedHashSet<UUID> participantsCopy = new LinkedHashSet<>();
        for (UUID participant : participants) {
            if (participant == null) throw new IllegalArgumentException("null participant");
            participantsCopy.add(participant);
        }
        if (participantsCopy.isEmpty() || participantsCopy.size() > SeasonDefensePolicy.MAX_PARTICIPANTS) {
            throw new IllegalArgumentException("participants");
        }

        long expectedKills = totalMobs;
        if (mobKills == null || mobKills.size() != expectedKills) {
            throw new IllegalArgumentException("mobKills must contain exactly waves*perWave entries");
        }
        LinkedHashMap<UUID, UUID> killsCopy = new LinkedHashMap<>();
        for (Map.Entry<UUID, UUID> entry : mobKills.entrySet()) {
            UUID mob = entry.getKey();
            UUID killer = entry.getValue();
            if (mob == null || killer == null) throw new IllegalArgumentException("null mob/killer");
            if (!participantsCopy.contains(killer)) {
                throw new IllegalArgumentException("killer is not a participant");
            }
            killsCopy.put(mob, killer);
        }
        if (killsCopy.size() != expectedKills) {
            throw new IllegalArgumentException("duplicate mob evidence");
        }

        participants = Collections.unmodifiableSet(participantsCopy);
        mobKills = Collections.unmodifiableMap(killsCopy);
        if(effectiveDamageUnits==null)throw new IllegalArgumentException("missing damage evidence");
        LinkedHashMap<UUID,Integer> damage=new LinkedHashMap<>(); long total=0;
        for(var entry:effectiveDamageUnits.entrySet()){
            if(!participantsCopy.contains(entry.getKey())||entry.getValue()==null||entry.getValue()<=0)throw new IllegalArgumentException("invalid damage contributor");
            total+=entry.getValue();
            if(total>totalMobs*MAX_DAMAGE_PER_MOB)throw new IllegalArgumentException("damage evidence exceeds wave bounds");
            damage.put(entry.getKey(),entry.getValue());
        }
        effectiveDamageUnits=Collections.unmodifiableMap(damage);
    }

    /** Damage-dominant score with a small finishing-hit credit, legacy kill-only receipts remain compatible. */
    public Map<UUID,Integer> contributionWeights(){
        LinkedHashMap<UUID,Integer> weights=new LinkedHashMap<>(effectiveDamageUnits);
        int bonus=effectiveDamageUnits.isEmpty()?1:KILL_BONUS;
        for(UUID killer:mobKills.values())weights.merge(killer,bonus,Integer::sum);
        return Collections.unmodifiableMap(weights);
    }
    public static SeasonDefenseReceipt validate(SeasonDefenseReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
        return receipt;
    }

    /**
     * Stable event key usable by the pure core's existing e.&lt;rawEventId&gt; deduplication.
     * C4 keeps the original {@code c4:defense:<goal>:<eventId>} namespace verbatim (old C4 history
     * compatible). C8 uses its own independent {@code c8:defense:...} namespace and C13/C16 use their
     * own independent {@code c13:defense:...}/{@code c16:defense:...} namespaces so the targets can
     * never collapse into one accounting receipt.
     */
    public String eventDedupKey() {
        if (SeasonDefensePolicy.DEFENSE_GOAL_C8.equals(chapterGoalId)) {
            return "c8:defense:" + chapterGoalId + ":" + eventId;
        }
        if (SeasonDefensePolicy.DEFENSE_GOAL_C13.equals(chapterGoalId)) {
            return "c13:defense:" + chapterGoalId + ":" + eventId;
        }
        if (SeasonDefensePolicy.DEFENSE_GOAL_C16.equals(chapterGoalId)) {
            return "c16:defense:" + chapterGoalId + ":" + eventId;
        }
        return "c4:defense:" + chapterGoalId + ":" + eventId;
    }
}

