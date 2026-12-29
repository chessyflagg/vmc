package io.wasteland.progression;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Independent pure-policy tests for {@link SeasonC7NaturalInfectionGuard}.
 *
 * <p>NO Bukkit/Paper server, xApocalypse infection manager, zombie, player, event bus, ledger, medicine
 * consumption or reward is created, mocked or executed here. The test supplies only observed facts to the
 * guard's pure policy state machine; the real xApocalypse API adapter, listener ordering and Paper event
 * pipeline still require Root's live isolated QA verification. This test does NOT claim those checks ran.
 *
 * <p>Entry: {@code SeasonC7NaturalInfectionGuardPolicyTest} (no arguments, no files written).
 */
public final class SeasonC7NaturalInfectionGuardPolicyTest {
    private static final String WORLD = "wasteland";
    private static final UUID ZOMBIE_A = UUID.fromString("00000000-0000-4000-8000-00000000a701");
    private static final UUID ZOMBIE_B = UUID.fromString("00000000-0000-4000-8000-00000000a702");
    private static final UUID PLAYER_A = UUID.fromString("00000000-0000-4000-8000-00000000b701");
    private static final UUID PLAYER_B = UUID.fromString("00000000-0000-4000-8000-00000000b702");
    private static int checks;

    private SeasonC7NaturalInfectionGuardPolicyTest() {
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("FAIL: " + message);
        checks++;
    }

    public static void main(String[] args) {
        testObservedHitIdentityCancellationAndDamage();
        testSingleEpisodeAndPrechecksDoNotConsume();
        testClaimConfirmReleaseAndForfeit();
        testCureReinfectionWindowAndStaleSource();
        testBoundsCleanupAndInvalidInputs();
        System.out.println("SEASON_C7_NATURAL_INFECTION_GUARD_POLICY_TEST PASS=" + checks);
    }

    // ------------------------------------------------------------------ observed false -> true facts

    private static void testObservedHitIdentityCancellationAndDamage() {
        SeasonC7NaturalInfectionGuard.Policy policy = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        Object eventA = new Object();
        Object eventB = new Object();

        check(policy.rememberBefore(eventA, ZOMBIE_A, PLAYER_A, WORLD, 1_000L),
                "LOWEST before-state false observation is retained");
        check(policy.pendingCount() == 1, "one pending observation retained");
        check(policy.takeAfter(eventB, ZOMBIE_A, PLAYER_A, WORLD, false, 4.0, 1_010L) == null,
                "a different event object cannot consume eventA's pending observation");
        check(policy.pendingCount() == 1, "different event object leaves eventA pending");
        SeasonC7NaturalInfectionGuard.Policy.Pending matched =
                policy.takeAfter(eventA, ZOMBIE_A, PLAYER_A, WORLD, false, 4.0, 1_010L);
        check(matched != null && PLAYER_A.equals(matched.playerId) && ZOMBIE_A.equals(matched.zombieId)
                        && WORLD.equals(matched.worldName),
                "same event object + same attacker/zombie/world yields a provable hit observation");
        check(policy.pendingCount() == 0, "same-event observation is removed at MONITOR");
        check(policy.takeAfter(eventA, ZOMBIE_A, PLAYER_A, WORLD, false, 4.0, 1_010L) == null,
                "replayed MONITOR for the same event object cannot record twice");

        String equalLookingA = new String("same-text-event");
        String equalLookingB = new String("same-text-event");
        check(equalLookingA.equals(equalLookingB) && equalLookingA != equalLookingB, "fixture strings are equals but distinct");
        check(policy.rememberBefore(equalLookingA, ZOMBIE_A, PLAYER_A, WORLD, 1_100L), "identity fixture retained");
        check(policy.takeAfter(equalLookingB, ZOMBIE_A, PLAYER_A, WORLD, false, 4.0, 1_110L) == null,
                "equals()-only event object is never merged by identity");
        check(policy.takeAfter(equalLookingA, ZOMBIE_A, PLAYER_A, WORLD, false, 4.0, 1_110L) != null,
                "the actual original event object still matches itself");

        assertAfterRejected(policy, true, 4.0, ZOMBIE_A, PLAYER_A, WORLD, 2_010L, 2_000L,
                "cancelled event is rejected");
        assertAfterRejected(policy, false, 0.0, ZOMBIE_A, PLAYER_A, WORLD, 2_010L, 2_000L,
                "zero final damage is rejected");
        assertAfterRejected(policy, false, -1.0, ZOMBIE_A, PLAYER_A, WORLD, 2_010L, 2_000L,
                "negative final damage is rejected");
        assertAfterRejected(policy, false, Double.NaN, ZOMBIE_A, PLAYER_A, WORLD, 2_010L, 2_000L,
                "NaN final damage is rejected");
        assertAfterRejected(policy, false, Double.POSITIVE_INFINITY, ZOMBIE_A, PLAYER_A, WORLD, 2_010L, 2_000L,
                "non-finite final damage is rejected");
        assertAfterRejected(policy, false, 4.0, ZOMBIE_B, PLAYER_A, WORLD, 2_010L, 2_000L,
                "same event with another zombie identity is rejected");
        assertAfterRejected(policy, false, 4.0, ZOMBIE_A, PLAYER_B, WORLD, 2_010L, 2_000L,
                "same event with another player identity is rejected");
        assertAfterRejected(policy, false, 4.0, ZOMBIE_A, PLAYER_A, "other_world", 2_010L, 2_000L,
                "same event in another world is rejected");
        assertAfterRejected(policy, false, 4.0, null, PLAYER_A, WORLD, 2_010L, 2_000L,
                "missing zombie identity is rejected");
        assertAfterRejected(policy, false, 4.0, ZOMBIE_A, null, WORLD, 2_010L, 2_000L,
                "missing player identity is rejected");
        assertAfterRejected(policy, false, 4.0, ZOMBIE_A, PLAYER_A, WORLD,
                2_000L + SeasonC7NaturalInfectionGuard.PENDING_TTL_MS + 1L, 2_000L,
                "stale pending event beyond TTL is rejected");
        assertAfterRejected(policy, false, 4.0, ZOMBIE_A, PLAYER_A, WORLD, 1_999L, 2_000L,
                "backwards MONITOR timestamp is rejected");

        Object exactTtl = new Object();
        check(policy.rememberBefore(exactTtl, ZOMBIE_A, PLAYER_A, WORLD, 3_000L), "TTL boundary fixture retained");
        check(policy.takeAfter(exactTtl, ZOMBIE_A, PLAYER_A, WORLD, false, 1.0,
                        3_000L + SeasonC7NaturalInfectionGuard.PENDING_TTL_MS) != null,
                "observation exactly at pending TTL boundary is still accepted");

        check(!policy.rememberBefore(null, ZOMBIE_A, PLAYER_A, WORLD, 4_000L), "null event cannot be remembered");
        check(!policy.rememberBefore(new Object(), null, PLAYER_A, WORLD, 4_000L), "null zombie cannot be remembered");
        check(!policy.rememberBefore(new Object(), ZOMBIE_A, null, WORLD, 4_000L), "null player cannot be remembered");
        check(!policy.rememberBefore(new Object(), ZOMBIE_A, PLAYER_A, "other_world", 4_000L),
                "wrong world cannot be remembered");
        check(!policy.rememberBefore(new Object(), ZOMBIE_A, PLAYER_A, WORLD, -1L),
                "negative timestamp cannot be remembered");

        Object discard = new Object();
        check(policy.rememberBefore(discard, ZOMBIE_A, PLAYER_A, WORLD, 4_100L), "discard fixture retained");
        policy.discardPending(discard);
        check(policy.pendingCount() == 0 && policy.takeAfter(discard, ZOMBIE_A, PLAYER_A, WORLD,
                false, 4.0, 4_110L) == null, "discard removes only the pending observation");

        SeasonC7NaturalInfectionGuard.Policy bounded = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        List<Object> retainedEvents = new ArrayList<>();
        long base = 5_000L;
        for (int i = 0; i < SeasonC7NaturalInfectionGuard.MAX_PENDING_EVENTS + 20; i++) {
            Object event = new Object();
            retainedEvents.add(event);
            check(bounded.rememberBefore(event, ZOMBIE_A, PLAYER_A, WORLD, base + i),
                    "bounded pending fixture " + i + " retained");
        }
        check(bounded.pendingCount() == SeasonC7NaturalInfectionGuard.MAX_PENDING_EVENTS,
                "pending event map never grows beyond its small cap");
        check(bounded.takeAfter(retainedEvents.get(0), ZOMBIE_A, PLAYER_A, WORLD, false, 4.0,
                        base + SeasonC7NaturalInfectionGuard.MAX_PENDING_EVENTS + 20L) == null,
                "oldest pending observation was evicted under pressure");
        bounded.clearAll();
        check(bounded.pendingCount() == 0, "clearAll releases pending observations");
    }

    private static void assertAfterRejected(SeasonC7NaturalInfectionGuard.Policy policy,
                                            boolean cancelled, double damage, UUID zombieId, UUID playerId,
                                            String world, long afterAt, long beforeAt, String message) {
        Object event = new Object();
        check(policy.rememberBefore(event, ZOMBIE_A, PLAYER_A, WORLD, beforeAt), message + " fixture pending");
        check(policy.takeAfter(event, zombieId, playerId, world, cancelled, damage, afterAt) == null, message);
        check(policy.pendingCount() == 0, message + " also clears pending observation");
    }

    // ------------------------------------------------------------------ one-time episode / prechecks

    private static void testSingleEpisodeAndPrechecksDoNotConsume() {
        SeasonC7NaturalInfectionGuard.Policy policy = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        long observedAt = 1_000_000L;
        observe(policy, PLAYER_A, ZOMBIE_A, 100L, observedAt);
        check(policy.episodeCount() == 1 && policy.hasEpisode(PLAYER_A), "observed infection creates one episode");
        check(!policy.episodeConsumed(PLAYER_A), "fresh observed episode is not consumed");

        long now = observedAt + 2_000L;
        check(!policy.authorizeTreatment(PLAYER_A, false, 98L, true, 98L, now),
                "infectedBefore=false precheck fails");
        check(policy.hasEpisode(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "infectedBefore=false precheck does not consume episode");
        check(!policy.authorizeTreatment(PLAYER_A, true, 0L, true, 98L, now),
                "zero remainingSecondsBefore precheck fails");
        check(policy.hasEpisode(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "zero snapshot remaining does not consume episode");
        check(!policy.authorizeTreatment(PLAYER_A, true, -5L, true, 98L, now),
                "negative remainingSecondsBefore precheck fails");
        check(policy.hasEpisode(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "negative snapshot remaining does not consume episode");
        check(!policy.authorizeTreatment(PLAYER_A, true, 96L, true, 98L, now),
                "snapshot/current remaining mismatch beyond tolerance fails");
        check(policy.hasEpisode(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "snapshot mismatch does not consume episode");
        check(!policy.authorizeTreatment(PLAYER_A, true, 98L, true, 0L, now),
                "non-positive actual remaining precheck fails");
        check(policy.hasEpisode(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "non-positive actual remaining does not consume episode");
        check(!policy.authorizeTreatment(null, true, 98L, true, 98L, now), "null player rejected");

        check(policy.authorizeTreatment(PLAYER_A, true, 98L, true, 98L, now),
                "all prechecks pass -> natural episode authorizes one claimed treatment");
        check(policy.episodeClaimed(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "passing treatment creates a live claim, not yet a confirmed consumption");
        check(!policy.authorizeTreatment(PLAYER_A, true, 98L, true, 98L, now),
                "same episode cannot start a second claim while the first claim is live");
        check(policy.episodeClaimed(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "duplicate attempt does not consume or replace the live claim");
        check(!policy.authorizeTreatment(PLAYER_A, true, 98L, true, 98L,
                        now + SeasonC7NaturalInfectionGuard.TREATMENT_CLAIM_TTL_MS + 1L),
                "unconfirmed claim past TTL cannot authorize another treatment");
        check(policy.episodeConsumed(PLAYER_A) && !policy.episodeClaimed(PLAYER_A),
                "unconfirmed expired claim is conservatively forfeited (no second award)");
        check(!policy.authorizeTreatment(PLAYER_A, true, 97L, true, 97L,
                        now + SeasonC7NaturalInfectionGuard.TREATMENT_CLAIM_TTL_MS + 2L),
                "forfeited episode stays blocked");

        // A new observed episode replaces the old consumed marker only after clearing the old live state.
        policy.clearPlayer(PLAYER_A);
        observe(policy, PLAYER_A, ZOMBIE_B, 40L, observedAt + 10_000L);
        check(policy.hasEpisode(PLAYER_A) && !policy.episodeClaimed(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "new observed infection gets a fresh unconsumed, unclaimed episode");
        check(policy.authorizeTreatment(PLAYER_A, true, 39L, true, 39L, observedAt + 11_000L),
                "fresh episode can create one claim");
        check(policy.episodeClaimed(PLAYER_A), "fresh episode then has a live claim");
        check(!policy.authorizeTreatment(PLAYER_A, true, 38L, true, 38L, observedAt + 12_000L),
                "fresh episode is also limited to one treatment");
    }

    // ------------------------------------------------------------------ claim confirmation / release

    private static void testClaimConfirmReleaseAndForfeit() {
        SeasonC7NaturalInfectionGuard.Policy policy = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        long t = 9_000_000L;
        observe(policy, PLAYER_A, ZOMBIE_A, 100L, t);
        long now = t + 1_000L;
        check(policy.authorizeTreatment(PLAYER_A, true, 99L, true, 99L, now),
                "first valid precheck creates a claim");
        check(policy.episodeClaimed(PLAYER_A) && !policy.episodeConsumed(PLAYER_A), "claim is live before Root callback");
        check(!policy.confirmTreatment(PLAYER_A, 98L), "confirm with wrong remaining-seconds token is rejected");
        check(!policy.releaseUnconfirmedTreatment(PLAYER_A, 98L), "release with wrong token is rejected");
        check(policy.episodeClaimed(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "wrong tokens do not mutate the live claim");
        check(policy.releaseUnconfirmedTreatment(PLAYER_A, 99L),
                "Root may release a claim when bridge/engine rejected before effective treatment");
        check(policy.hasEpisode(PLAYER_A) && !policy.episodeClaimed(PLAYER_A) && !policy.episodeConsumed(PLAYER_A),
                "released claim keeps the observed episode available for retry");
        check(policy.authorizeTreatment(PLAYER_A, true, 98L, true, 98L, now + 500L),
                "retry after release can create a new claim while still infected and in window");
        check(policy.episodeClaimed(PLAYER_A), "retry claim is live");
        check(policy.confirmTreatment(PLAYER_A, 98L),
                "Root confirmation with matching token consumes the credited treatment episode");
        check(policy.episodeConsumed(PLAYER_A) && !policy.episodeClaimed(PLAYER_A), "confirmed episode is consumed");
        check(!policy.authorizeTreatment(PLAYER_A, true, 98L, true, 98L, now + 600L),
                "confirmed episode cannot authorize another treatment");
        check(!policy.confirmTreatment(PLAYER_A, 98L), "double confirmation is rejected");
        check(!policy.releaseUnconfirmedTreatment(PLAYER_A, 98L), "a confirmed episode cannot be released");

        check(!policy.confirmTreatment(null, 98L), "null confirmation rejected");
        check(!policy.confirmTreatment(PLAYER_B, 98L), "confirmation for another player has no effect");
        check(!policy.releaseUnconfirmedTreatment(null, 98L), "null release rejected");
        check(!policy.releaseUnconfirmedTreatment(PLAYER_B, 98L), "release for another player has no effect");
        check(!policy.confirmTreatment(PLAYER_A, 0L), "non-positive confirmation token rejected");
        check(!policy.releaseUnconfirmedTreatment(PLAYER_A, -1L), "negative release token rejected");

        SeasonC7NaturalInfectionGuard.Policy forfeited = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        long u = 10_000_000L;
        UUID playerC = new UUID(0x8700L, 99L);
        observe(forfeited, playerC, ZOMBIE_A, 100L, u);
        check(forfeited.authorizeTreatment(playerC, true, 100L, true, 100L, u + 100L), "forfeit fixture claim");
        long late = u + 100L + SeasonC7NaturalInfectionGuard.TREATMENT_CLAIM_TTL_MS + 1L;
        check(!forfeited.authorizeTreatment(playerC, true, 94L, true, 94L, late),
                "late unconfirmed claim attempt is denied");
        check(forfeited.episodeConsumed(playerC), "late attempt forfeits episode");
        check(!forfeited.confirmTreatment(playerC, 100L), "a forfeited claim cannot be confirmed later");
        check(!forfeited.releaseUnconfirmedTreatment(playerC, 100L), "a forfeited claim cannot be released later");
    }

    // ------------------------------------------------------------------ cure / reinfection / time window

    private static void testCureReinfectionWindowAndStaleSource() {
        SeasonC7NaturalInfectionGuard.Policy policy = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        long t = 2_000_000L;
        observe(policy, PLAYER_A, ZOMBIE_A, 100L, t);
        check(!policy.authorizeTreatment(PLAYER_A, true, 90L, false, 90L, t + 10_000L),
                "real still-infected=false exposes a cure and rejects treatment");
        check(!policy.hasEpisode(PLAYER_A) && policy.episodeCount() == 0,
                "observed cure clears the old provenance episode");
        check(!policy.authorizeTreatment(PLAYER_A, true, 90L, true, 90L, t + 11_000L),
                "after cure, still-infected=true without a new observed hit has unknown provenance");
        observe(policy, PLAYER_A, ZOMBIE_A, 100L, t + 12_000L);
        check(policy.authorizeTreatment(PLAYER_A, true, 100L, true, 100L, t + 12_500L),
                "new observed natural episode is accepted within the first second");

        SeasonC7NaturalInfectionGuard.Policy stale = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        long s = 3_000_000L;
        observe(stale, PLAYER_A, ZOMBIE_A, 100L, s);
        check(!stale.authorizeTreatment(PLAYER_A, true, 100L, true, 100L, s + 5_000L),
                "old source cannot be reused after unobserved cure + full reset timer (stale 100s at +5s)");
        check(!stale.hasEpisode(PLAYER_A),
                "remaining-time reset discards the stale source instead of leaving it reusable");
        check(!stale.authorizeTreatment(PLAYER_A, true, 96L, true, 96L, s + 5_001L),
                "after stale source discarded, no treatment without a new observed hit");
        observe(stale, PLAYER_A, ZOMBIE_A, 100L, s + 6_000L);
        check(stale.authorizeTreatment(PLAYER_A, true, 100L, true, 100L, s + 6_200L),
                "a fresh observed episode after reset is accepted");

        SeasonC7NaturalInfectionGuard.Policy increased = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        long i = 4_000_000L;
        observe(increased, PLAYER_A, ZOMBIE_A, 50L, i);
        check(!increased.authorizeTreatment(PLAYER_A, true, 60L, true, 60L, i + 500L),
                "remaining time above the observed value is rejected");
        check(!increased.hasEpisode(PLAYER_A), "increased remaining time discards the mismatched episode");

        SeasonC7NaturalInfectionGuard.Policy decay = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        observe(decay, PLAYER_A, ZOMBIE_A, 100L, i + 10_000L);
        check(!decay.authorizeTreatment(PLAYER_A, true, 100L, true, 100L, i + 12_000L),
                "remaining timer not decaying with wall clock (paused/reset suspicion) fails closed");
        check(!decay.hasEpisode(PLAYER_A), "wall-clock mismatch discards stale episode");

        SeasonC7NaturalInfectionGuard.Policy expired = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        long e = 5_000_000L;
        observe(expired, PLAYER_A, ZOMBIE_A, 10L, e);
        expired.prune(e + 10_001L);
        check(!expired.hasEpisode(PLAYER_A), "episode past remaining-time deadline is pruned");
        check(!expired.authorizeTreatment(PLAYER_A, true, 1L, true, 1L, e + 10_001L),
                "expired episode cannot authorize treatment");

        SeasonC7NaturalInfectionGuard.Policy capped = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        long c = 6_000_000L;
        observe(capped, PLAYER_A, ZOMBIE_A, 999_999L, c);
        check(capped.episodeExpiresAtMs(PLAYER_A) == c + SeasonC7NaturalInfectionGuard.MAX_EPISODE_WINDOW_MS,
                "large native remaining value is capped to the small maximum episode window");
        capped.prune(c + SeasonC7NaturalInfectionGuard.MAX_EPISODE_WINDOW_MS + 1L);
        check(!capped.hasEpisode(PLAYER_A), "maximum-window episode expires and is pruned");

        SeasonC7NaturalInfectionGuard.Policy backwards = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        observe(backwards, PLAYER_A, ZOMBIE_A, 100L, 7_000_000L);
        backwards.prune(6_999_999L);
        check(!backwards.hasEpisode(PLAYER_A), "clock rollback removes non-verifiable episode");
    }

    // ------------------------------------------------------------------ bounded episodes / cleanup / inputs

    private static void testBoundsCleanupAndInvalidInputs() {
        SeasonC7NaturalInfectionGuard.Policy policy = new SeasonC7NaturalInfectionGuard.Policy(WORLD);
        List<UUID> players = new ArrayList<>();
        long base = 8_000_000L;
        for (int i = 0; i < SeasonC7NaturalInfectionGuard.MAX_EPISODES + 10; i++) {
            UUID id = new UUID(0x8700L, i + 1L);
            players.add(id);
            check(policy.recordEpisode(id, ZOMBIE_A, WORLD, 100L, base + i), "episode fixture " + i);
        }
        check(policy.episodeCount() == SeasonC7NaturalInfectionGuard.MAX_EPISODES,
                "episode map never exceeds its small cap");
        check(!policy.hasEpisode(players.get(0)), "oldest episode evicted under episode pressure");
        check(policy.hasEpisode(players.get(players.size() - 1)), "newest episode retained");

        UUID newest = players.get(players.size() - 1);
        check(policy.recordEpisode(newest, ZOMBIE_B, WORLD, 80L, base + 200L),
                "existing player's episode can be replaced by a fresh observed hit");
        check(policy.episodeCount() == SeasonC7NaturalInfectionGuard.MAX_EPISODES,
                "replacing an existing player episode does not grow the map");
        check(policy.episodeExpiresAtMs(newest) == base + 200L + 80_000L,
                "replaced episode gets the new observed window");

        Object pendingEvent = new Object();
        check(policy.rememberBefore(pendingEvent, ZOMBIE_A, newest, WORLD, base + 300L), "cleanup pending fixture");
        policy.clearPlayer(newest);
        check(!policy.hasEpisode(newest) && policy.pendingCount() == 0,
                "clearPlayer removes both episodes and in-flight observations for that player");

        Object otherPending = new Object();
        check(policy.rememberBefore(otherPending, ZOMBIE_A, PLAYER_A, WORLD, base + 400L), "clearAll pending fixture");
        policy.clearAll();
        check(policy.episodeCount() == 0 && policy.pendingCount() == 0, "clearAll empties both bounded maps");

        check(!policy.recordEpisode(null, ZOMBIE_A, WORLD, 100L, base), "null player episode rejected");
        check(!policy.recordEpisode(PLAYER_A, null, WORLD, 100L, base), "null zombie episode rejected");
        check(!policy.recordEpisode(PLAYER_A, ZOMBIE_A, "other_world", 100L, base), "wrong-world episode rejected");
        check(!policy.recordEpisode(PLAYER_A, ZOMBIE_A, WORLD, 0L, base), "zero remaining episode rejected");
        check(!policy.recordEpisode(PLAYER_A, ZOMBIE_A, WORLD, -1L, base), "negative remaining episode rejected");
        check(!policy.recordEpisode(PLAYER_A, ZOMBIE_A, WORLD, 100L, -1L), "negative episode timestamp rejected");
        check(policy.episodeCount() == 0, "invalid episode facts never create state");

        boolean rejected = false;
        try {
            new SeasonC7NaturalInfectionGuard.Policy(" ");
        } catch (IllegalArgumentException expected) {
            rejected = true;
        }
        check(rejected, "blank expected world is refused");
    }

    private static void observe(SeasonC7NaturalInfectionGuard.Policy policy, UUID playerId, UUID zombieId,
                                long remainingSeconds, long atMs) {
        Object event = new Object();
        check(policy.rememberBefore(event, zombieId, playerId, WORLD, atMs - 1L),
                "observed-hit fixture records LOWEST pending");
        check(policy.takeAfter(event, zombieId, playerId, WORLD, false, 4.0, atMs) != null,
                "observed-hit fixture matches same event at MONITOR");
        check(policy.recordEpisode(playerId, zombieId, WORLD, remainingSeconds, atMs),
                "observed-hit fixture records false->true episode");
    }
}
